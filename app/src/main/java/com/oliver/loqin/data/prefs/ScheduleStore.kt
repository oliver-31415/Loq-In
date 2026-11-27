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

package com.oliver.loqin.data.prefs

import android.content.Context
import androidx.core.content.edit
import java.util.Calendar
import org.json.JSONArray
import org.json.JSONObject

// Persists and retrieves schedule state.
object ScheduleStore {

    private const val PREFS = "loqin_prefs_schedules"
    private const val KEY_SCHEDULES = "items"

    // Derived flags to avoid repeatedly parsing JSON in hot paths.
    private const val KEY_HAS_WIFI_SCHEDULES = "has_enabled_wifi_schedules"
    private const val KEY_HAS_BT_SCHEDULES = "has_enabled_bt_schedules"
    private const val KEY_HAS_LOCATION_SCHEDULES = "has_enabled_location_schedules"
    private const val KEY_HAS_POWER_ROUTINES = "has_enabled_power_routines"

    private val cacheLock = Any()
    @Volatile private var cachedJson: String? = null
    @Volatile private var cachedList: List<Schedule> = emptyList()

    enum class Type { WEEKLY, ONE_TIME }

    enum class Action {
        ENABLE,
        DISABLE,
        ENABLE_AND_DISABLE,
        DISABLE_AND_ENABLE,
        TOGGLE,
        DISCONNECT_ENABLE,
        DISCONNECT_DISABLE
    }

    enum class LocationTrigger {
        ENTER,
        EXIT,
        ENTER_EXIT
    }

    object Days {
        const val MON = 1
        const val TUE = 2
        const val WED = 4
        const val THU = 8
        const val FRI = 16
        const val SAT = 32
        const val SUN = 64

        fun fromCalendarDay(day: Int): Int = when (day) {
            Calendar.MONDAY -> MON
            Calendar.TUESDAY -> TUE
            Calendar.WEDNESDAY -> WED
            Calendar.THURSDAY -> THU
            Calendar.FRIDAY -> FRI
            Calendar.SATURDAY -> SAT
            Calendar.SUNDAY -> SUN
            else -> 0
        }
    }

    data class Schedule(
        val id: Int,
        val enabled: Boolean,
        val profile: String,
        val title: String,
        val note: String,
        val type: Type,
        val daysMask: Int,
        val startMinutes: Int,
        val endMinutes: Int,
        val startDate: Int,
        val endDate: Int,
        val wifiSsid: String? = null,
        val btDeviceName: String? = null,
        val btDeviceAddress: String? = null,
        val locationLabel: String? = null,
        val locationLat: Double? = null,
        val locationLng: Double? = null,
        val locationRadiusMeters: Int = 250,
        val locationTrigger: LocationTrigger? = null,
        val locationCooldownMinutes: Int = 15,
        val action: Action = Action.ENABLE,
        // User-defined priority: lower value = higher priority (shown first, wins on overlap).
        // List order in storage is kept in priority order; this field makes the rank
        // explicit so filtering/re-sorting elsewhere cannot silently change the winner.
        val priority: Int = 0,
        // Android Modes (Do Not Disturb, black and white…) switched on while this schedule has
        // turned protection on. See PhoneModeController.
        val phoneModes: Set<PhoneMode> = emptySet(),
        // A routine combines several conditions (see RoutineLogic): its time window, place,
        // Wi-Fi and Bluetooth fields are each one condition, joined by All or Any. It holds its
        // action while the conditions match and undoes it when they stop.
        val routine: Boolean = false,
        val matchAny: Boolean = false,
        // Whether the days/hours window is one of the routine's conditions. Without it the
        // window fields cover every minute of every day.
        val routineTime: Boolean = false,
        // The place condition is "away from" rather than "at".
        val placeAway: Boolean = false,
        // v2 routine definition (multi-condition with negation, ordered steps incl. Wait/DoNothing,
        // end mode, cooldown). Null on legacy v1 routines; see RoutineLogic.effectiveSpec().
        val routineSpec: RoutineSpec? = null,
    ) {
        fun isLocationSchedule(): Boolean =
            if (routine && routineSpec != null) {
                RoutineLogic.hasPlaceCondition(routineSpec)
            } else {
                locationLat != null && locationLng != null && locationTrigger != null
            }

        fun hasWifiCondition(): Boolean =
            if (routine && routineSpec != null) {
                RoutineLogic.hasWifiCondition(routineSpec)
            } else {
                !wifiSsid.isNullOrBlank()
            }

        fun hasBtCondition(): Boolean =
            if (routine && routineSpec != null) {
                RoutineLogic.hasBluetoothCondition(routineSpec)
            } else {
                !btDeviceName.isNullOrBlank() || !btDeviceAddress.isNullOrBlank()
            }

        fun hasTimeCondition(): Boolean =
            if (routine) {
                routineSpec?.let { RoutineLogic.hasTimeCondition(it) } ?: routineTime
            } else {
                !isLocationSchedule()
            }

        fun hasPowerOrBatteryCondition(): Boolean =
            routine && routineSpec != null && RoutineLogic.hasPowerOrBatteryCondition(routineSpec)

        fun referencedProfiles(): Set<String> = buildSet {
            if (profile.isNotBlank()) add(profile)
            if (routine && routineSpec != null) addAll(RoutineLogic.referencedProfiles(routineSpec))
        }
    }

    /** Priority order: lower [Schedule.priority] first, stable by id. */
    fun sortedByPriority(list: List<Schedule>): List<Schedule> =
        list.sortedWith(compareBy<Schedule> { it.priority }.thenBy { it.id })

    /** Reassign compact priorities 0..n-1 following the given order. */
    fun withCompactPriorities(ordered: List<Schedule>): List<Schedule> =
        ordered.mapIndexed { index, s -> if (s.priority == index) s else s.copy(priority = index) }

    /**
     * Move one schedule to a new position within priority order.
     * [ordered] must already be in priority order (see [sortedByPriority]).
     */
    fun moveToPosition(
        ordered: List<Schedule>,
        scheduleId: Int,
        toPosition: Int
    ): List<Schedule> {
        val fromIndex = ordered.indexOfFirst { it.id == scheduleId }
        if (fromIndex < 0) return ordered
        val clampedTo = toPosition.coerceIn(0, ordered.size - 1)
        if (fromIndex == clampedTo) return withCompactPriorities(ordered)
        val mutable = ordered.toMutableList()
        val item = mutable.removeAt(fromIndex)
        mutable.add(clampedTo, item)
        return withCompactPriorities(mutable)
    }

    fun todayYmd(): Int {
        val c = Calendar.getInstance()
        val y = c.get(Calendar.YEAR)
        val m = c.get(Calendar.MONTH) + 1
        val d = c.get(Calendar.DAY_OF_MONTH)
        return y * 10000 + m * 100 + d
    }

    fun nextId(items: List<Schedule>): Int {
        var max = 0
        for (s in items) {
            if (s.id > max) max = s.id
        }
        return max + 1
    }

    /** Keeps schedules pointing at the right profile when a profile is renamed. */
    fun onProfileRenamed(ctx: Context, oldProfile: String, newProfile: String) {
        if (oldProfile.isBlank() || oldProfile == newProfile) return
        val all = getAll(ctx)
        if (all.none { oldProfile in it.referencedProfiles() }) return
        saveAll(
            ctx,
            all.map { s ->
                val updatedSpec = s.routineSpec?.let { RoutineLogic.renameProfile(it, oldProfile, newProfile) }
                val updatedProfile = if (s.profile == oldProfile) newProfile else s.profile
                if (updatedProfile == s.profile && updatedSpec == s.routineSpec) s
                else s.copy(profile = updatedProfile, routineSpec = updatedSpec)
            }
        )
    }

    /** Removes schedules that belonged to a deleted profile so they can never fire again. */
    fun onProfileRemoved(ctx: Context, profile: String) {
        if (profile.isBlank()) return
        val all = getAll(ctx)
        if (all.none { profile in it.referencedProfiles() }) return
        val updated = all.mapNotNull { s ->
            if (s.routine && s.routineSpec != null) {
                val cleanStart = s.routineSpec.startSteps.filterNot { step ->
                    (step is RoutineStep.SwitchProfile && step.profile == profile) ||
                        (step is RoutineStep.SetProtection && step.profile == profile)
                }
                val cleanEnd = s.routineSpec.endSteps.filterNot { step ->
                    (step is RoutineStep.SwitchProfile && step.profile == profile) ||
                        (step is RoutineStep.SetProtection && step.profile == profile)
                }
                if (cleanStart.isEmpty()) {
                    null
                } else {
                    val newSpec = s.routineSpec.copy(startSteps = cleanStart, endSteps = cleanEnd)
                    val newTopProfile = if (s.profile == profile) {
                        RoutineLogic.referencedProfiles(newSpec).firstOrNull().orEmpty()
                    } else {
                        s.profile
                    }
                    s.copy(profile = newTopProfile, routineSpec = newSpec)
                }
            } else {
                if (s.profile == profile) null else s
            }
        }
        saveAll(ctx, updated)
    }

    fun getAll(context: Context): List<Schedule> {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arrStr = sp.getString(KEY_SCHEDULES, "[]") ?: "[]"

        val cached = cachedJson
        if (cached != null && cached == arrStr) {
            return cachedList
        }

        // Corrupt data (e.g. a damaged restore) must not crash the schedule receiver on every tick.
        val arr = runCatching { JSONArray(arrStr) }.getOrElse { return emptyList() }
        val out = ArrayList<Schedule>()

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!o.has("id")) continue

            val actionStr = o.optString("action", "ENABLE")
            val action = runCatching { Action.valueOf(actionStr) }.getOrElse { Action.ENABLE }

            val locationTrigger = runCatching {
                o.optString("locationTrigger")
                    .takeIf { it.isNotBlank() }
                    ?.let(LocationTrigger::valueOf)
            }.getOrNull()

            val isRoutine = o.optBoolean("routine", false)
            val routineSpec = if (isRoutine) RoutineSpecJson.fromJson(o.optJSONObject("routineSpec")) else null

            out += Schedule(
                id = o.optInt("id"),
                enabled = o.optBoolean("enabled", true),
                profile = o.optString("profile"),
                title = o.optString("title"),
                note = o.optString("note"),
                type = runCatching { Type.valueOf(o.optString("type", "WEEKLY")) }.getOrElse { Type.WEEKLY },
                daysMask = o.optInt("daysMask"),
                startMinutes = o.optInt("startMinutes"),
                endMinutes = o.optInt("endMinutes"),
                startDate = o.optInt("startDate"),
                endDate = o.optInt("endDate"),
                wifiSsid = o.optString("wifiSsid").ifBlank { null },
                btDeviceName = o.optString("btDeviceName").ifBlank { null },
                btDeviceAddress = o.optString("btDeviceAddress").ifBlank { null },
                locationLabel = o.optString("locationLabel").ifBlank { null },
                locationLat = if (o.has("locationLat") && !o.isNull("locationLat")) o.optDouble("locationLat") else null,
                locationLng = if (o.has("locationLng") && !o.isNull("locationLng")) o.optDouble("locationLng") else null,
                locationRadiusMeters = o.optInt("locationRadiusMeters", 250).coerceIn(50, 1000),
                locationTrigger = locationTrigger,
                locationCooldownMinutes = o.optInt("locationCooldownMinutes", 15).coerceAtLeast(0),
                action = action,
                // Legacy installs have no "priority" key: keep storage order as priority order.
                priority = if (o.has("priority")) o.optInt("priority", i) else i,
                phoneModes = PhoneMode.fromJson(o.optJSONArray("phoneModes")),
                routine = isRoutine,
                matchAny = o.optBoolean("matchAny", false),
                routineTime = o.optBoolean("routineTime", false),
                placeAway = o.optBoolean("placeAway", false),
                routineSpec = routineSpec,
            )
        }

        synchronized(cacheLock) {
            cachedJson = arrStr
            cachedList = out
        }

        return out
    }

    fun hasEnabledWifiSchedules(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.contains(KEY_HAS_WIFI_SCHEDULES)) {
            return sp.getBoolean(KEY_HAS_WIFI_SCHEDULES, false)
        }
        val has = getAll(context).any { it.enabled && it.hasWifiCondition() }
        sp.edit { putBoolean(KEY_HAS_WIFI_SCHEDULES, has) }
        return has
    }

    fun hasEnabledBluetoothSchedules(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.contains(KEY_HAS_BT_SCHEDULES)) {
            return sp.getBoolean(KEY_HAS_BT_SCHEDULES, false)
        }
        val has = getAll(context).any { it.enabled && it.hasBtCondition() }
        sp.edit { putBoolean(KEY_HAS_BT_SCHEDULES, has) }
        return has
    }

    fun hasEnabledLocationSchedules(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.contains(KEY_HAS_LOCATION_SCHEDULES)) {
            return sp.getBoolean(KEY_HAS_LOCATION_SCHEDULES, false)
        }
        val has = getAll(context).any { it.enabled && it.isLocationSchedule() }
        sp.edit { putBoolean(KEY_HAS_LOCATION_SCHEDULES, has) }
        return has
    }

    fun hasEnabledPowerOrBatteryRoutines(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.contains(KEY_HAS_POWER_ROUTINES)) {
            return sp.getBoolean(KEY_HAS_POWER_ROUTINES, false)
        }
        val has = getAll(context).any { it.enabled && it.hasPowerOrBatteryCondition() }
        sp.edit { putBoolean(KEY_HAS_POWER_ROUTINES, has) }
        return has
    }

    fun saveAll(context: Context, list: List<Schedule>) {
        val arr = JSONArray()
        for (s in list) {
            val o = JSONObject()
            o.put("id", s.id)
            o.put("enabled", s.enabled)
            o.put("profile", s.profile)
            o.put("title", s.title)
            o.put("note", s.note)
            o.put("type", s.type.name)
            o.put("daysMask", s.daysMask)
            o.put("startMinutes", s.startMinutes)
            o.put("endMinutes", s.endMinutes)
            o.put("startDate", s.startDate)
            o.put("endDate", s.endDate)
            o.put("wifiSsid", s.wifiSsid ?: "")
            o.put("btDeviceName", s.btDeviceName ?: "")
            o.put("btDeviceAddress", s.btDeviceAddress ?: "")
            o.put("locationLabel", s.locationLabel ?: "")
            if (s.locationLat != null) o.put("locationLat", s.locationLat) else o.put("locationLat", JSONObject.NULL)
            if (s.locationLng != null) o.put("locationLng", s.locationLng) else o.put("locationLng", JSONObject.NULL)
            o.put("locationRadiusMeters", s.locationRadiusMeters)
            o.put("locationTrigger", s.locationTrigger?.name ?: "")
            o.put("locationCooldownMinutes", s.locationCooldownMinutes)
            o.put("action", s.action.name)
            o.put("priority", s.priority)
            if (s.phoneModes.isNotEmpty()) o.put("phoneModes", PhoneMode.toJson(s.phoneModes))
            if (s.routine) {
                o.put("routine", true)
                o.put("matchAny", s.matchAny)
                o.put("routineTime", s.routineTime)
                o.put("placeAway", s.placeAway)
                if (s.routineSpec != null) {
                    o.put("routineSpec", RoutineSpecJson.toJson(s.routineSpec))
                }
            }
            arr.put(o)
        }

        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val json = arr.toString()
        val hasWifi = list.any { it.enabled && it.hasWifiCondition() }
        val hasBt = list.any { it.enabled && it.hasBtCondition() }
        val hasLocation = list.any { it.enabled && it.isLocationSchedule() }
        val hasPower = list.any { it.enabled && it.hasPowerOrBatteryCondition() }

        sp.edit {
            putString(KEY_SCHEDULES, json)
            putBoolean(KEY_HAS_WIFI_SCHEDULES, hasWifi)
            putBoolean(KEY_HAS_BT_SCHEDULES, hasBt)
            putBoolean(KEY_HAS_LOCATION_SCHEDULES, hasLocation)
            putBoolean(KEY_HAS_POWER_ROUTINES, hasPower)
        }

        synchronized(cacheLock) {
            cachedJson = json
            cachedList = list
        }
    }

    fun pruneExpired(context: Context) {
        val today = todayYmd()
        val all = getAll(context)
        val filtered = all.filter {
            !(it.type == Type.ONE_TIME && it.endDate < today)
        }
        saveAll(context, filtered)
    }
}
