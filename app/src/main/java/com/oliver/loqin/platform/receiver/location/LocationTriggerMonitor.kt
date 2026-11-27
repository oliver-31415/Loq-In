/*
 * Loq In
 * Copyright (C) 2026 Loq In Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.oliver.loqin.platform.receiver.location

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.oliver.loqin.data.prefs.AppLogStore
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.platform.receiver.schedule.ScheduleReceiver
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.GeofencingClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object LocationTriggerMonitor {

    private const val PREFS_SCHEDULES = "loqin_prefs_schedules"
    private const val KEY_SCHEDULES = "items"
    private const val TAG = "LocationTriggerMonitor"
    private const val REQUEST_PREFIX = "loqin_loc_"
    private const val REGISTRATION_REFRESH_MS = 10 * 60 * 1000L
    private const val REGISTRATION_IN_FLIGHT_DEBOUNCE_MS = 5_000L
    private const val GEOFENCE_TASK_TIMEOUT_SECONDS = 15L

    @Volatile private var listening = false
    @Volatile private var lastRegistrationSignature: String? = null
    @Volatile private var lastRegistrationSuccessMs: Long = 0L
    @Volatile private var inFlightRegistrationSignature: String? = null
    @Volatile private var lastRegistrationAttemptMs: Long = 0L
    private var schedulesListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val syncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LoqInLocationMonitor").apply { isDaemon = true }
    }
    private val syncScheduled = AtomicBoolean(false)
    private val syncRequested = AtomicBoolean(false)
    private val registrationLock = Any()

    @Synchronized
    fun ensureStarted(context: Context) {
        val ctx = context.applicationContext
        if (!listening) {
            listening = true
            val schedulePrefs = ctx.getSharedPreferences(PREFS_SCHEDULES, Context.MODE_PRIVATE)
            val scheduleL = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == KEY_SCHEDULES) syncAsync(ctx)
            }
            schedulesListener = scheduleL
            schedulePrefs.registerOnSharedPreferenceChangeListener(scheduleL)
        }
        syncAsync(ctx)
    }

    fun syncAsync(context: Context) {
        val ctx = context.applicationContext
        syncRequested.set(true)
        if (!syncScheduled.compareAndSet(false, true)) {
            return
        }

        val submitted = runCatching {
            syncExecutor.execute {
                try {
                    do {
                        syncRequested.set(false)
                        syncNow(ctx)
                    } while (syncRequested.get())
                } finally {
                    syncScheduled.set(false)
                    if (syncRequested.get()) {
                        syncAsync(ctx)
                    }
                }
            }
        }.isSuccess

        if (!submitted) {
            syncScheduled.set(false)
        }
    }

    fun syncNow(context: Context) {
        val ctx = context.applicationContext
        synchronized(registrationLock) {
            syncNowLocked(ctx)
        }
    }

    private fun syncNowLocked(ctx: Context) {
        val client = LocationServices.getGeofencingClient(ctx)
        val pendingIntent = geofencePendingIntent(ctx)

        if (!hasForegroundLocationPermission(ctx) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !hasBackgroundLocationPermission(ctx))
        ) {
            clearRegistrationCache()
            removeGeofencesBlocking(client, pendingIntent)
            return
        }

        val schedules = ScheduleStore.getAll(ctx)
            .filter { it.enabled && it.isLocationSchedule() }
            .take(100)

        if (schedules.isEmpty()) {
            clearRegistrationCache()
            removeGeofencesBlocking(client, pendingIntent)
            return
        }

        val signature = schedules.registrationSignature()
        val nowMs = System.currentTimeMillis()
        if (signature == lastRegistrationSignature && nowMs - lastRegistrationSuccessMs < REGISTRATION_REFRESH_MS) {
            return
        }
        if (signature == inFlightRegistrationSignature && nowMs - lastRegistrationAttemptMs < REGISTRATION_IN_FLIGHT_DEBOUNCE_MS) {
            return
        }

        inFlightRegistrationSignature = signature
        lastRegistrationAttemptMs = nowMs

        val geofences = buildList {
            for (s in schedules) {
                if (s.routine) {
                    val places = com.oliver.loqin.data.prefs.RoutineLogic.effectiveSpec(s)
                        .conditions
                        .filterIsInstance<com.oliver.loqin.data.prefs.RoutineCondition.Place>()
                    for (place in places) {
                        val reqId = if (s.routineSpec == null) {
                            REQUEST_PREFIX + s.id
                        } else {
                            requestIdForRoutinePlace(s.id, place.id)
                        }
                        add(
                            Geofence.Builder()
                                .setRequestId(reqId)
                                .setCircularRegion(place.lat, place.lng, place.radiusMeters.toFloat().coerceAtLeast(100f))
                                .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
                                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                                .build()
                        )
                    }
                    continue
                }
                val lat = s.locationLat ?: continue
                val lng = s.locationLng ?: continue
                val trigger = s.locationTrigger ?: continue
                val transitionTypes = when (trigger) {
                    ScheduleStore.LocationTrigger.ENTER -> Geofence.GEOFENCE_TRANSITION_ENTER
                    ScheduleStore.LocationTrigger.EXIT -> Geofence.GEOFENCE_TRANSITION_EXIT
                    ScheduleStore.LocationTrigger.ENTER_EXIT ->
                        Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT
                }

                add(
                    Geofence.Builder()
                        .setRequestId(REQUEST_PREFIX + s.id)
                        .setCircularRegion(lat, lng, s.locationRadiusMeters.toFloat().coerceAtLeast(100f))
                        .setTransitionTypes(transitionTypes)
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .build()
                )
            }
        }.take(100)

        if (geofences.isEmpty()) {
            clearRegistrationCache()
            inFlightRegistrationSignature = null
            return
        }

        val request = GeofencingRequest.Builder()
            // Important: fire ENTER immediately when a schedule is created while the user is already inside the radius.
            // Without this, location schedules can look broken until the user leaves and enters the area again.
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
            .addGeofences(geofences)
            .build()

        if (
            ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            if (inFlightRegistrationSignature == signature) {
                inFlightRegistrationSignature = null
            }
            return
        }
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            if (inFlightRegistrationSignature == signature) {
                inFlightRegistrationSignature = null
            }
            return
        }

        try {
            // Wait for removal before adding the replacement set. Starting both tasks at once can
            // let a late remove completion delete the newly registered geofences.
            val removed = removeGeofencesBlocking(client, pendingIntent)
            if (!removed) {
                if (inFlightRegistrationSignature == signature) {
                    inFlightRegistrationSignature = null
                }
                AppLogStore.append(ctx, "Location", "Geofence registration failed: previous registration could not be removed")
                return
            }

            Tasks.await(
                client.addGeofences(request, pendingIntent),
                GEOFENCE_TASK_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )

            lastRegistrationSignature = signature
            lastRegistrationSuccessMs = System.currentTimeMillis()
            if (inFlightRegistrationSignature == signature) {
                inFlightRegistrationSignature = null
            }
            AppLogStore.append(ctx, "Location", "Geofences registered count=${geofences.size}")
            checkCurrentLocationForInitialEnter(ctx, schedules)
        } catch (t: Throwable) {
            if (inFlightRegistrationSignature == signature) {
                inFlightRegistrationSignature = null
            }
            val cause = t.cause ?: t
            if (cause is InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val message = cause.message ?: cause.javaClass.simpleName
            AppLogStore.append(ctx, "Location", "Geofence registration failed: $message")
            Log.w(TAG, "addGeofences failed: $message")
        }
    }

    private fun removeGeofencesBlocking(
        client: GeofencingClient,
        pendingIntent: PendingIntent,
    ): Boolean {
        return runCatching {
            Tasks.await(
                client.removeGeofences(pendingIntent),
                GEOFENCE_TASK_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )
            true
        }.getOrElse { error ->
            val cause = error.cause ?: error
            if (cause is InterruptedException) {
                Thread.currentThread().interrupt()
            }
            Log.w(TAG, "removeGeofences failed: ${cause.message ?: cause.javaClass.simpleName}")
            false
        }
    }

    private fun List<ScheduleStore.Schedule>.registrationSignature(): String =
        sortedBy { it.id }.joinToString("|") { s ->
            if (s.routine) {
                val places = com.oliver.loqin.data.prefs.RoutineLogic.effectiveSpec(s)
                    .conditions
                    .filterIsInstance<com.oliver.loqin.data.prefs.RoutineCondition.Place>()
                    .joinToString(",") { p -> "${p.id}:${p.lat}:${p.lng}:${p.radiusMeters}" }
                "R:${s.id}:$places"
            } else {
                listOf(
                    s.id,
                    s.profile,
                    s.daysMask,
                    s.startMinutes,
                    s.endMinutes,
                    s.startDate,
                    s.endDate,
                    s.locationLat,
                    s.locationLng,
                    s.locationRadiusMeters,
                    s.locationTrigger,
                    s.locationCooldownMinutes,
                    s.action
                ).joinToString(":")
            }
        }

    private fun clearRegistrationCache() {
        lastRegistrationSignature = null
        lastRegistrationSuccessMs = 0L
        inFlightRegistrationSignature = null
        lastRegistrationAttemptMs = 0L
    }

    private fun checkCurrentLocationForInitialEnter(
        context: Context,
        schedules: List<ScheduleStore.Schedule>
    ) {
        if (!hasForegroundLocationPermission(context)) {
            return
        }

        try {
            LocationServices.getFusedLocationProviderClient(context)
                .lastLocation
                .addOnSuccessListener { location ->
                    if (location == null) return@addOnSuccessListener
                    val accuracyBuffer = if (location.hasAccuracy()) location.accuracy.coerceAtMost(75f) else 25f
                    val distance = FloatArray(1)

                    for (s in schedules) {
                        if (s.routine) {
                            val places = com.oliver.loqin.data.prefs.RoutineLogic.effectiveSpec(s)
                                .conditions
                                .filterIsInstance<com.oliver.loqin.data.prefs.RoutineCondition.Place>()
                            for (place in places) {
                                val configuredRadius = place.radiusMeters.toFloat().coerceAtLeast(100f)
                                val radius = configuredRadius + accuracyBuffer
                                Location.distanceBetween(
                                    location.latitude,
                                    location.longitude,
                                    place.lat,
                                    place.lng,
                                    distance
                                )
                                val transition = when {
                                    distance[0] <= radius -> Geofence.GEOFENCE_TRANSITION_ENTER
                                    distance[0] > configuredRadius -> Geofence.GEOFENCE_TRANSITION_EXIT
                                    else -> continue
                                }
                                AppLogStore.append(
                                    context,
                                    "Location",
                                    "Initial location ${if (transition == Geofence.GEOFENCE_TRANSITION_ENTER) "inside" else "outside"} geofence id=${s.id} place=${place.id} distance=${distance[0].toInt()}m radius=${radius.toInt()}m"
                                )
                                context.sendBroadcast(
                                    Intent(context, ScheduleReceiver::class.java).apply {
                                        action = ScheduleReceiver.ACTION_TICK
                                        putExtra(ScheduleReceiver.EXTRA_LOCATION_SCHEDULE_ID, s.id)
                                        putExtra(ScheduleReceiver.EXTRA_LOCATION_CONDITION_ID, place.id)
                                        putExtra(ScheduleReceiver.EXTRA_LOCATION_TRANSITION, transition)
                                        putExtra("location_initial_check", true)
                                    }
                                )
                            }
                            continue
                        }

                        val lat = s.locationLat ?: continue
                        val lng = s.locationLng ?: continue
                        val trigger = s.locationTrigger ?: continue
                        if (trigger != ScheduleStore.LocationTrigger.ENTER &&
                            trigger != ScheduleStore.LocationTrigger.ENTER_EXIT
                        ) continue

                        val configuredRadius = s.locationRadiusMeters.toFloat().coerceAtLeast(100f)
                        val radius = configuredRadius + accuracyBuffer
                        Location.distanceBetween(
                            location.latitude,
                            location.longitude,
                            lat,
                            lng,
                            distance
                        )

                        if (distance[0] > radius) continue
                        val transition = Geofence.GEOFENCE_TRANSITION_ENTER
                        AppLogStore.append(
                            context,
                            "Location",
                            "Initial location inside geofence id=${s.id} distance=${distance[0].toInt()}m radius=${radius.toInt()}m accuracyBuffer=${accuracyBuffer.toInt()}m"
                        )
                        context.sendBroadcast(
                            Intent(context, ScheduleReceiver::class.java).apply {
                                action = ScheduleReceiver.ACTION_TICK
                                putExtra(ScheduleReceiver.EXTRA_LOCATION_SCHEDULE_ID, s.id)
                                putExtra(ScheduleReceiver.EXTRA_LOCATION_TRANSITION, transition)
                                putExtra("location_initial_check", true)
                            }
                        )
                    }
                }
                .addOnFailureListener { t ->
                    AppLogStore.append(context, "Location", "Initial location check failed: ${t.message ?: t.javaClass.simpleName}")
                }
        } catch (se: SecurityException) {
            AppLogStore.append(context, "Location", "Initial location check failed: missing permission")
        } catch (t: Throwable) {
            AppLogStore.append(context, "Location", "Initial location check failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun requestIdForSchedule(scheduleId: Int): String = REQUEST_PREFIX + scheduleId

    fun requestIdForRoutinePlace(scheduleId: Int, condId: String): String =
        "${REQUEST_PREFIX}${scheduleId}_p_$condId"

    /** Returns (scheduleId, optional routine Place conditionId) from a geofence request ID. */
    fun parseRequestId(requestId: String?): Pair<Int, String?>? {
        if (requestId.isNullOrBlank() || !requestId.startsWith(REQUEST_PREFIX)) {
            return null
        }
        val body = requestId.removePrefix(REQUEST_PREFIX)
        val sep = body.indexOf("_p_")
        if (sep > 0) {
            val id = body.substring(0, sep).toIntOrNull() ?: return null
            val condId = body.substring(sep + 3).takeIf { it.isNotBlank() }
            return id to condId
        }
        val id = body.toIntOrNull() ?: return null
        return id to null
    }

    fun scheduleIdFromRequestId(requestId: String?): Int? = parseRequestId(requestId)?.first

    private fun geofencePendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, LocationGeofenceReceiver::class.java)
        val mutabilityFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Google Play services fills geofence transition/result extras into this PendingIntent.
            // On Android 12+ that requires a mutable PendingIntent; immutable fails registration on some devices.
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or mutabilityFlag
        return PendingIntent.getBroadcast(context, 23006, intent, flags)
    }

    private fun hasForegroundLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasBackgroundLocationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return true
        }
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }
}
