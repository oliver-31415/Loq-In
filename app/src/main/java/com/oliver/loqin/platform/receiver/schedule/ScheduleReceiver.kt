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

package com.oliver.loqin.platform.receiver.schedule

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.oliver.loqin.BuildConfig
import com.oliver.loqin.blocking.BlockingRuntime
import com.oliver.loqin.data.prefs.ActiveSessionControlStore
import com.oliver.loqin.data.prefs.ActiveSessionControls
import com.oliver.loqin.data.prefs.AppLogStore
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.data.prefs.EmergencyBypassStore
import com.oliver.loqin.data.prefs.PhoneModeStore
import com.oliver.loqin.data.prefs.ProfileStore
import com.oliver.loqin.data.prefs.PauseUntilStore
import com.oliver.loqin.data.prefs.RoutineCondition
import com.oliver.loqin.data.prefs.RoutineLogic
import com.oliver.loqin.data.prefs.RoutinePhase
import com.oliver.loqin.data.prefs.RoutineSpec
import com.oliver.loqin.data.prefs.RoutineStepRunner
import com.oliver.loqin.data.prefs.ScheduleExecutionCountStore
import com.oliver.loqin.data.prefs.ScheduleInsights
import com.oliver.loqin.data.prefs.SchedulePlanner
import com.oliver.loqin.data.prefs.ScheduleRuntimeStore
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.data.prefs.ScheduleWindow
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.google.android.gms.location.Geofence
import com.oliver.loqin.platform.phonemode.PhoneModeController
import com.oliver.loqin.platform.receiver.system.PowerBatteryMonitor
import com.oliver.loqin.security.PartnerCodeStore
import java.util.Calendar
import kotlin.math.abs

class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TICK) {
            return
        }
        val ctx = context.applicationContext
        try {
            handleTick(ctx, intent)
        } finally {
            // Window ends and schedule switches can start or end a schedule's phone modes.
            runCatching { PhoneModeController.sync(ctx) }
            runCatching { PartnerCodeStore.noteTime(ctx) }
        }
    }

    private fun handleTick(ctx: Context, intent: Intent) {

        // Heartbeat for schedule health diagnostics in UI.
        ScheduleRuntimeStore.markTickNow(ctx)

        val runRoutineId = intent.getIntExtra(EXTRA_RUN_ROUTINE_ID, -1)
        if (!isAnyScheduleChannelAllowed(ctx, runRoutineId)) {
            AppLogStore.append(ctx, "Schedule", "action_result action=schedule result=blocked reason=control_mode")
            return
        }

        val locationScheduleId = intent.getIntExtra(EXTRA_LOCATION_SCHEDULE_ID, -1)
        val locationTransition = intent.getIntExtra(EXTRA_LOCATION_TRANSITION, -1)
        val locationConditionId = intent.getStringExtra(EXTRA_LOCATION_CONDITION_ID)
        if (locationScheduleId > 0 && locationTransition > 0) {
            val routine = ScheduleStore.getAll(ctx).firstOrNull { it.id == locationScheduleId && it.routine }
            if (routine == null) {
                handleLocationTransition(ctx, locationScheduleId, locationTransition)
                return
            }
            // A routine's place is a state (inside or not) that joins its other conditions, so
            // record it and evaluate everything like any other tick.
            val inside = locationTransition == Geofence.GEOFENCE_TRANSITION_ENTER
            if (ScheduleRuntimeStore.isPlaceInside(ctx, routine.id, locationConditionId) != inside) {
                AppLogStore.append(
                    ctx,
                    "Schedule",
                    "routine_place id=${routine.id} cond=${locationConditionId ?: "legacy"} inside=$inside"
                )
            }
            ScheduleRuntimeStore.setPlaceInside(ctx, routine.id, inside, locationConditionId)
        }

        if (EmergencyBypassStore.isActive(ctx)) {
            AppLogStore.append(ctx, "Schedule", "schedule_skipped reason=emergency_active")
            updateNextAlarmAndNotifyIfChanged(ctx)
            return
        }

        // Manual "Run now / Test" trigger from the routine editor.
        if (runRoutineId > 0) {
            handleManualRoutineRun(ctx, runRoutineId, System.currentTimeMillis())
            updateNextAlarmAndNotifyIfChanged(ctx)
            return
        }

        val wifiReason = intent.getStringExtra("wifi_reason")
        val alarmReason = intent.getStringExtra("alarm_reason")
        val isTimeBoundaryTick = alarmReason == "time_boundary" || alarmReason == "fallback_repeat"

        // Bluetooth events forwarded by BluetoothConnectionReceiver
        val eventBtName = intent.getStringExtra("eventBtName")
        val eventBtAddr = intent.getStringExtra("eventBtAddr")
        val hasBtStateEvent = intent.hasExtra("eventBtConnected")
        val hasBtIdentityEvent = intent.hasExtra("eventBtName") || intent.hasExtra("eventBtAddr")
        val hasBtEvent = hasBtStateEvent || hasBtIdentityEvent
        val eventBtConnected = intent.getBooleanExtra("eventBtConnected", false)

        if (hasBtStateEvent) {
            // A real connect/disconnect event owns the connected state.
            cacheBtEvent(ctx, eventBtName, eventBtAddr, eventBtConnected)
            setBtTsNow(ctx)
        } else if (hasBtIdentityEvent) {
            // Service start/retry ticks may only carry the last known device identity.
            // Do not treat those as "disconnected" just because eventBtConnected is absent.
            cacheBtIdentity(ctx, eventBtName, eventBtAddr)
        }

        val allSchedules = ScheduleStore.getAll(ctx)
        val schedules = allSchedules.filter { it.enabled }
        if (schedules.isNotEmpty()) {
            logScheduleEvaluationIfNeeded(
                ctx = ctx,
                scheduleCount = schedules.size,
                profile = ProfileStore.getCurrent(ctx),
                reason = alarmReason ?: wifiReason ?: if (hasBtEvent) "bluetooth_event" else "tick"
            )
        }

        val plainSchedules = schedules.filter { !it.routine }
        val enabledRoutines = schedules.filter { it.routine }
        // Disabled routines that still have a pending Wait from a manual "Run now" or end-step list
        // must still be checked so their alarms complete cleanly.
        val waitingDisabledRoutines = allSchedules.filter { r ->
            r.routine && !r.enabled && ScheduleRuntimeStore.getRoutineExecState(ctx, r.id).let { st ->
                st.isWaiting && (st.lastRunWasManual || st.phase == RoutinePhase.RUNNING_END)
            }
        }

        val anyWifiCondition = schedules.any { it.hasWifiCondition() }
        val plainNeedsWifiSsid = plainSchedules.any { !it.wifiSsid.isNullOrBlank() }
        val anyBtCondition = schedules.any { it.hasBtCondition() }
        // Routines read missing Bluetooth info as "not connected" instead of waiting for it, so
        // their other conditions still count.
        val plainNeedsBtInfo = plainSchedules.any { it.hasBtCondition() }

        var ssid = cachedSsid(ctx)

        val btName = cachedBtName(ctx)
        val btAddr = cachedBtAddr(ctx)
        val btConnected = cachedBtConnected(ctx)
        val btAgeMs = btAgeMs(ctx)

        if (anyBtCondition && btConnected && btAgeMs > BT_FRESHNESS_MS && !hasBtStateEvent) {
            val actuallyConnected = isAnyBtProfileConnected(ctx)
            if (actuallyConnected == true) {
                setBtTsNow(ctx)
            } else {
                Log.w(TAG, "BT cache stale (${btAgeMs}ms), but no explicit disconnect event; keeping cached connection")
            }
        }

        // WifiTriggerService keeps the SSID cache current from a TRANSPORT_WIFI NetworkCallback, including cases where VPN/cellular is the default network.
        // The active network is only a synchronous fallback for the short window before that cache is populated.
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiCaps = currentDefaultWifiCaps(cm)
        val wifiConnected = !ssid.isNullOrBlank() || wifiCaps != null

        // If Wi-Fi is connected but SSID hasn't been cached yet (or was unavailable during service start), attempt to read it directly here.
        if (anyWifiCondition && wifiConnected && ssid.isNullOrBlank()) {
            ssid = tryReadCurrentSsid(ctx, wifiCaps)
            if (!ssid.isNullOrBlank()) {
                ctx.getSharedPreferences(PREFS_WIFI, Context.MODE_PRIVATE).edit {
                    putString(KEY_LAST_SSID, ssid)
                }
            }
        }
        val wifiSsidKnown = !wifiConnected || !ssid.isNullOrBlank()

        val (isCharging, batteryPercent) = readBatteryState(ctx)

        // IMPORTANT:
        // SchedulePlanner fires alarms slightly early (EARLY_WINDOW_MS) for reliability.
        // We therefore use the real boundary timestamp when available.
        val boundaryMs = intent.getLongExtra("boundary_ms", -1L)
        val now = if (boundaryMs > 0 && alarmReason == "time_boundary") {
            Calendar.getInstance().apply { timeInMillis = boundaryMs }
        } else {
            Calendar.getInstance()
        }
        val nowMs = now.timeInMillis
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val todayYmd = run {
            val y = now.get(Calendar.YEAR)
            val m = now.get(Calendar.MONTH) + 1
            val d = now.get(Calendar.DAY_OF_MONTH)
            y * 10000 + m * 100 + d
        }
        val todayBit = ScheduleStore.Days.fromCalendarDay(now.get(Calendar.DAY_OF_WEEK))

        dbg("tick: ssid=$ssid btName=$btName btAddr=$btAddr btConnected=$btConnected btAgeMs=$btAgeMs charging=$isCharging batt=$batteryPercent now=$nowMinutes today=$todayYmd wifiReason=$wifiReason hasBtEvent=$hasBtEvent stateEvent=$hasBtStateEvent/$eventBtConnected")

        val lastSource = getLastActivationSource(ctx)
        val hardWifiDisconnect = (wifiReason == "lost") || !wifiConnected

        // Evaluate all enabled routines first (independent of plain schedule SSID/BT early-return guards).
        data class RoutineEval(
            val schedule: ScheduleStore.Schedule,
            val spec: RoutineSpec,
            val matching: Boolean,
            val wasMatching: Boolean,
        )

        val routineEvals = mutableListOf<RoutineEval>()
        for (r in enabledRoutines) {
            if (r.routineSpec == null && r.profile.isNotBlank() && !ProfileStore.profileExists(ctx, r.profile)) {
                dbg("Skipping legacy routine with missing profile id=${r.id} profile=${r.profile}")
                continue
            }
            val spec = RoutineLogic.effectiveSpec(r)
            val evalCtx = RoutineLogic.EvalContext(
                inTimeWindow = { cond ->
                    ScheduleWindow.coversWindow(cond.daysMask, cond.startMinutes, cond.endMinutes, now)
                },
                isInsidePlace = { cond ->
                    ScheduleRuntimeStore.isPlaceInside(ctx, r.id, cond.id)
                },
                wifiConnected = wifiConnected,
                wifiSsid = ssid,
                wifiSsidKnown = wifiSsidKnown,
                btConnected = btConnected,
                btDeviceName = btName,
                btDeviceAddress = btAddr,
                isCharging = isCharging,
                batteryPercent = batteryPercent,
            )
            val rawMatching = RoutineLogic.matches(spec, evalCtx)
            val wasMatching = ScheduleRuntimeStore.isRoutineMatching(ctx, r.id)
            val hasConn = RoutineLogic.hasWifiCondition(spec) || RoutineLogic.hasBluetoothCondition(spec)
            var effectiveMatching = rawMatching
            if (rawMatching && hasConn) {
                trackConnActivePeriod(ctx, r.id, nowMs)
            } else if (!rawMatching && hasConn) {
                val prevState = ScheduleRuntimeStore.getRoutineExecState(ctx, r.id)
                val timeConds = spec.conditions.filterIsInstance<RoutineCondition.Time>()
                val timeStillOk = timeConds.isEmpty() || timeConds.all { RoutineLogic.matchesCondition(it, evalCtx) }
                val lastConnActive = ScheduleRuntimeStore.getLastConnActiveMs(ctx, r.id)
                if (
                    (wasMatching || prevState.active) &&
                    timeStillOk &&
                    lastConnActive > 0L &&
                    nowMs - lastConnActive < CONN_EXIT_GRACE_MS
                ) {
                    effectiveMatching = true
                    scheduleGraceRecheck(ctx, lastConnActive + CONN_EXIT_GRACE_MS + 2_000L)
                }
            }
            ScheduleRuntimeStore.setRoutineMatching(ctx, r.id, effectiveMatching)
            routineEvals += RoutineEval(
                schedule = r,
                spec = spec,
                matching = effectiveMatching,
                wasMatching = wasMatching,
            )
        }

        // Plain schedule SSID/BT guards (preserved exactly for non-routine schedules, without blocking routines).
        var skipPlainSchedules = false
        if (plainNeedsWifiSsid && ssid.isNullOrBlank()) {
            if (hardWifiDisconnect) {
                dbg("SSID null and Wi-Fi hard-disconnected -> allow disconnect evaluation")
                logWifiScheduleStateIfNeeded(ctx, "disconnected", "Wi-Fi schedule waiting for disconnect evaluation")
            } else {
                dbg("Wi-Fi schedules exist but ssid is null while connected -> wait for SSID (reason=$wifiReason)")
                logWifiScheduleStateIfNeeded(
                    ctx,
                    "waiting_for_ssid:${wifiReason ?: alarmReason ?: "tick"}",
                    "Wi-Fi schedule waiting for SSID. Check Location permission/services if this repeats."
                )
                skipPlainSchedules = true
            }
        }
        if (!skipPlainSchedules && plainNeedsBtInfo && btName.isNullOrBlank() && btAddr.isNullOrBlank() && !hasBtEvent) {
            AppLogStore.append(ctx, "Schedule", "Match failed reason=no_active_schedule")
            skipPlainSchedules = true
        }

        fun isRangeAction(action: ScheduleStore.Action) =
            action in setOf(
                ScheduleStore.Action.ENABLE_AND_DISABLE,
                ScheduleStore.Action.DISABLE_AND_ENABLE
            )

        val plainMatches = mutableListOf<ScheduleStore.Schedule>()

        if (!skipPlainSchedules) {
            for (s in plainSchedules) {
                val ok = when {
                    s.isLocationSchedule() -> false

                    !s.wifiSsid.isNullOrBlank() -> {
                        val inWindow = ScheduleWindow.covers(s, now)

                        val active = inWindow && wifiConnected && ssidMatches(ssid, s.wifiSsid)
                        if (active) {
                            trackConnActivePeriod(ctx, s.id, nowMs)
                        }
                        if (s.action == ScheduleStore.Action.DISCONNECT_ENABLE || s.action == ScheduleStore.Action.DISCONNECT_DISABLE) {
                            if (active) {
                                ScheduleRuntimeStore.setConnArmed(ctx, s.id, true)
                            }
                            false
                        } else if (active) {
                            if (isRangeAction(s.action)) true
                            else shouldFireOneShotConn(ctx, s, token = "WIFI:${s.wifiSsid}:${s.action.name}")
                        } else {
                            val briefBlip = connScheduleTimeValid(s, now) &&
                                nowMs - ScheduleRuntimeStore.getLastConnActiveMs(ctx, s.id) < CONN_EXIT_GRACE_MS
                            if (!briefBlip) {
                                ScheduleRuntimeStore.clearLastFiredToken(ctx, s.id)
                            }
                            false
                        }
                    }

                    !s.btDeviceName.isNullOrBlank() || !s.btDeviceAddress.isNullOrBlank() -> {
                        val inWindow = ScheduleWindow.covers(s, now)

                        val active = inWindow && btConnected && bluetoothScheduleMatches(
                            scheduleName = s.btDeviceName,
                            scheduleAddress = s.btDeviceAddress,
                            currentName = btName,
                            currentAddress = btAddr
                        )
                        if (active) {
                            trackConnActivePeriod(ctx, s.id, nowMs)
                        }
                        if (s.action == ScheduleStore.Action.DISCONNECT_ENABLE || s.action == ScheduleStore.Action.DISCONNECT_DISABLE) {
                            if (active) {
                                ScheduleRuntimeStore.setConnArmed(ctx, s.id, true)
                            }
                            false
                        } else if (active) {
                            if (isRangeAction(s.action)) true
                            else shouldFireOneShotConn(ctx, s, token = "BT:${s.btDeviceAddress ?: s.btDeviceName}:${s.action.name}")
                        } else {
                            val briefBlip = connScheduleTimeValid(s, now) &&
                                nowMs - ScheduleRuntimeStore.getLastConnActiveMs(ctx, s.id) < CONN_EXIT_GRACE_MS
                            if (!briefBlip) {
                                ScheduleRuntimeStore.clearLastFiredToken(ctx, s.id)
                            }
                            false
                        }
                    }

                    else -> {
                        val appliesToday = ScheduleWindow.appliesOn(s, now)

                        if (isRangeAction(s.action)) {
                            ScheduleWindow.covers(s, now).also { covered ->
                                if (!covered) ScheduleRuntimeStore.clearLastFiredToken(ctx, s.id)
                            }
                        } else if (!appliesToday) {
                            ScheduleRuntimeStore.clearLastFiredToken(ctx, s.id)
                            false
                        } else {
                            run {
                                val targetMs = atMinutesToday(now, s.startMinutes)
                                val due = abs(nowMs - targetMs) <= SINGLE_FIRE_WINDOW_MS
                                if (!due) {
                                    false
                                } else {
                                    val token = "TIME:${todayYmd}:${s.startMinutes}:${s.action.name}"
                                    shouldFireOneShotTime(ctx, s, token)
                                }
                            }
                        }
                    }
                }

                // A schedule whose profile no longer exists is a leftover — never let it drive enable/disable.
                if (s.profile.isNotBlank() && !ProfileStore.profileExists(ctx, s.profile)) {
                    dbg("Skipping schedule with missing profile id=${s.id} profile=${s.profile}")
                    continue
                }
                if (ok) plainMatches += s
            }
        }

        // Priority arbitration across plain schedules and protection-affecting routines.
        val matchingProtRoutines = routineEvals
            .filter { it.matching && RoutineLogic.affectsProtection(it.spec) }
            .map { it.schedule }
        val allProtMatches = plainMatches + matchingProtRoutines
        val protWinner = if (allProtMatches.isEmpty()) null else pickWinningMatch(allProtMatches, nowMinutes)

        if (!skipPlainSchedules) {
            val hadEnableAndDisable = ScheduleRuntimeStore.hadEnableAndDisable(ctx)
            val hadDisableAndEnable = ScheduleRuntimeStore.hadDisableAndEnable(ctx)
            val plainWon = protWinner != null && !protWinner.routine
            val hasEnableAndDisableNow = plainWon && plainMatches.any { it.action == ScheduleStore.Action.ENABLE_AND_DISABLE }
            val hasDisableAndEnableNow = plainWon && plainMatches.any { it.action == ScheduleStore.Action.DISABLE_AND_ENABLE }

            if (!plainWon) {
                // Plain range schedules have no winner: handle exit actions for plain range schedules.
                val previousActiveRangeId = ScheduleRuntimeStore.getActiveRangeScheduleId(ctx)
                val previousLegacyRoutine = allSchedules.firstOrNull { it.id == previousActiveRangeId && it.routine }
                if (previousLegacyRoutine != null) {
                    // Upgrade handoff: pre-v2 routines tracked active state via activeRangeScheduleId.
                    // Seed v2 RoutineExecutionState + routine phone modes so the routine stays active
                    // while its conditions match and cleanly reverts when they end, instead of letting
                    // plain-schedule exit logic turn protection off mid-window.
                    migrateLegacyActiveRoutineIfNeeded(ctx, previousLegacyRoutine, nowMs)
                    ScheduleRuntimeStore.clearActiveRangeScheduleId(ctx)
                    if (hadEnableAndDisable) ScheduleRuntimeStore.setHadEnableAndDisable(ctx, false)
                    if (hadDisableAndEnable) ScheduleRuntimeStore.setHadDisableAndEnable(ctx, false)
                } else {
                val previousActiveRange = plainSchedules.firstOrNull { it.id == previousActiveRangeId }
                val prevConnBlip = previousActiveRange != null &&
                    isConnSchedule(previousActiveRange) &&
                    connScheduleTimeValid(previousActiveRange, now) &&
                    nowMs - ScheduleRuntimeStore.getLastConnActiveMs(ctx, previousActiveRange.id) < CONN_EXIT_GRACE_MS
                if (prevConnBlip) {
                    dbg("Previous conn schedule briefly inactive -> keep override/ownership (id=${previousActiveRange?.id})")
                    previousActiveRange?.let { prev ->
                        scheduleGraceRecheck(ctx, ScheduleRuntimeStore.getLastConnActiveMs(ctx, prev.id) + CONN_EXIT_GRACE_MS + 2_000L)
                    }
                } else {
                    val manualOverrideWasActive = ScheduleRuntimeStore.isManualOverrideActive(ctx)
                    if (manualOverrideWasActive) {
                        ScheduleRuntimeStore.setManualOverrideActive(ctx, false)
                        ScheduleRuntimeStore.clearManualOverrideScheduleId(ctx)
                    }
                    val manualSchedulePauseWasActive = ScheduleRuntimeStore.isManualSchedulePauseActive(ctx)
                    val manualSchedulePauseScheduleId = ScheduleRuntimeStore.getManualSchedulePauseScheduleId(ctx)
                    val manualSchedulePauseAppliesToPrevious = manualSchedulePauseWasActive && manualSchedulePauseScheduleId == previousActiveRangeId
                    ScheduleRuntimeStore.clearActiveRangeScheduleId(ctx)

                    val effectiveLastSource = when {
                        previousActiveRange?.wifiSsid?.isNotBlank() == true -> SOURCE_WIFI
                        (previousActiveRange?.btDeviceName?.isNotBlank() == true || previousActiveRange?.btDeviceAddress?.isNotBlank() == true) -> SOURCE_BT
                        previousActiveRange != null -> SOURCE_TIME
                        else -> lastSource
                    }

                    val shouldExitOnce = when (effectiveLastSource) {
                        SOURCE_WIFI -> hardWifiDisconnect || isTimeBoundaryTick || alarmReason == "boot_watchdog" || alarmReason == "unlock_watchdog"
                        SOURCE_BT -> (hasBtStateEvent && !eventBtConnected) || isTimeBoundaryTick || alarmReason == "boot_watchdog" || alarmReason == "unlock_watchdog"
                        SOURCE_TIME -> true
                        else -> false
                    }

                    for (s in plainSchedules) {
                        if (!s.enabled) continue
                        if (s.action == ScheduleStore.Action.DISCONNECT_ENABLE || s.action == ScheduleStore.Action.DISCONNECT_DISABLE) {
                            val appliesDisconnect = when {
                                !s.wifiSsid.isNullOrBlank() -> hardWifiDisconnect && ScheduleRuntimeStore.isConnArmed(ctx, s.id)
                                (!s.btDeviceName.isNullOrBlank() || !s.btDeviceAddress.isNullOrBlank()) -> (hasBtStateEvent && !eventBtConnected) && ScheduleRuntimeStore.isConnArmed(ctx, s.id)
                                else -> false
                            }
                            if (appliesDisconnect) {
                                ScheduleRuntimeStore.setConnArmed(ctx, s.id, false)
                                val fireAction = if (s.action == ScheduleStore.Action.DISCONNECT_ENABLE) ScheduleStore.Action.ENABLE else ScheduleStore.Action.DISABLE
                                applySchedule(ctx, s.copy(action = fireAction), if (!s.wifiSsid.isNullOrBlank()) SOURCE_WIFI else SOURCE_BT)
                            }
                        }
                    }

                    if (shouldExitOnce) {
                        if (
                            hadEnableAndDisable &&
                                (ScheduleRuntimeStore.wasEnabledBySchedule(ctx) || manualOverrideWasActive)
                        ) {
                            if (SwitchModeStore.isBaseEnabled(ctx) && AutomationModeStore.isScheduleAllowed(ctx)) {
                                SwitchModeStore.setEnabledBySchedule(ctx, false)
                                ScheduleRuntimeStore.setEnabledBySchedule(ctx, false)
                            }
                        }

                        if (
                            hadDisableAndEnable &&
                                !manualSchedulePauseAppliesToPrevious &&
                                (ScheduleRuntimeStore.wasDisabledBySchedule(ctx) || manualOverrideWasActive)
                        ) {
                            if (!SwitchModeStore.isBaseEnabled(ctx) && AutomationModeStore.isScheduleAllowed(ctx)) {
                                SwitchModeStore.setEnabledBySchedule(ctx, true)
                                ScheduleRuntimeStore.setDisabledBySchedule(ctx, false)
                            }
                        } else if (hadDisableAndEnable && manualSchedulePauseAppliesToPrevious) {
                            AppLogStore.append(
                                ctx,
                                "Schedule",
                                "schedule_skipped id=$manualSchedulePauseScheduleId action=exit_enable source=$effectiveLastSource reason=manual_disabled"
                            )
                        }
                    }

                    if (manualSchedulePauseWasActive) {
                        ScheduleRuntimeStore.setManualSchedulePauseActive(ctx, false)
                        AppLogStore.append(
                            ctx,
                            "Schedule",
                            "schedule_manual_pause_cleared id=$manualSchedulePauseScheduleId reason=no_active_match"
                        )
                    }

                    if (hadEnableAndDisable) ScheduleRuntimeStore.setHadEnableAndDisable(ctx, false)
                    if (hadDisableAndEnable) ScheduleRuntimeStore.setHadDisableAndEnable(ctx, false)
                }
                }
            } else {
                // A plain schedule won protection priority.
                val target = protWinner!!
                if (hadEnableAndDisable != hasEnableAndDisableNow) {
                    ScheduleRuntimeStore.setHadEnableAndDisable(ctx, hasEnableAndDisableNow)
                }
                if (hadDisableAndEnable != hasDisableAndEnableNow) {
                    ScheduleRuntimeStore.setHadDisableAndEnable(ctx, hasDisableAndEnableNow)
                }

                if (allProtMatches.size > 1) {
                    val overwritten = allProtMatches
                        .filter { it.id != target.id }
                        .joinToString(separator = ",") { "#${it.id}:${ScheduleInsights.scheduleDisplayName(it)}:p${it.priority}" }
                    AppLogStore.append(
                        ctx,
                        "Schedule",
                        "schedule_conflict active=#${target.id}:${ScheduleInsights.scheduleDisplayName(target)}:p${target.priority} overwritten=$overwritten"
                    )
                }
                val source = when {
                    !target.wifiSsid.isNullOrBlank() -> SOURCE_WIFI
                    !target.btDeviceName.isNullOrBlank() || !target.btDeviceAddress.isNullOrBlank() -> SOURCE_BT
                    else -> SOURCE_TIME
                }

                dbg("matches=${plainMatches.size} -> winner id=${target.id} profile=${target.profile} start=${target.startMinutes} end=${target.endMinutes} action=${target.action}")

                val manualOverride = ScheduleRuntimeStore.isManualOverrideActive(ctx)
                val isRangeTarget = isRangeAction(target.action)
                var skipPlainApply = false
                if (manualOverride && isRangeTarget) {
                    val manualOverrideScheduleId = ScheduleRuntimeStore.getManualOverrideScheduleId(ctx)
                    if (manualOverrideScheduleId == target.id) {
                        dbg("Manual override active for current range -> skip schedule apply (id=${target.id}, source=$source)")
                        skipPlainApply = true
                    } else {
                        dbg("Manual override owner changed ($manualOverrideScheduleId -> ${target.id}) -> clear override and apply winner")
                        ScheduleRuntimeStore.setManualOverrideActive(ctx, false)
                        ScheduleRuntimeStore.clearManualOverrideScheduleId(ctx)
                        if (ScheduleRuntimeStore.getManualSchedulePauseScheduleId(ctx) == manualOverrideScheduleId) {
                            ScheduleRuntimeStore.setManualSchedulePauseActive(ctx, false)
                        }
                    }
                }

                if (!skipPlainApply && isConnSchedule(target)) {
                    val vetoed = ScheduleRuntimeStore.getManualDisableMs(ctx) >
                        ScheduleRuntimeStore.getConnActiveSinceMs(ctx, target.id)
                    if (vetoed) {
                        dbg("Manual disable during current conn active period -> skip (id=${target.id}, source=$source)")
                        AppLogStore.append(
                            ctx,
                            "Schedule",
                            "schedule_skipped id=${target.id} name=${ScheduleInsights.scheduleDisplayName(target)} action=${target.action.name} source=$source reason=manual_disabled_period"
                        )
                        skipPlainApply = true
                    }
                }

                if (!skipPlainApply) {
                    val isRange = isRangeAction(target.action)
                    val executedNow = if (!isRange) {
                        true
                    } else {
                        val wifi = target.wifiSsid ?: ""
                        val bt = target.btDeviceAddress ?: target.btDeviceName ?: ""
                        val token = "RANGE_${todayYmd}_${target.startMinutes}_${target.endMinutes}_${target.action}_${target.profile}_${wifi}_${bt}"
                        shouldFireOneShotTime(ctx, target, token)
                    }

                    if (executedNow) {
                        AppLogStore.append(
                            ctx,
                            "Schedule",
                            "schedule_match id=${target.id} name=${ScheduleInsights.scheduleDisplayName(target)} action=${target.action.name} profile=${target.profile.ifBlank { "-" }} day=$todayBit time=$nowMinutes"
                        )
                    }

                    val applied = applySchedule(ctx, target, source)
                    if (applied || executedNow) {
                        if (executedNow) {
                            ScheduleExecutionCountStore.incrementToday(ctx)
                        }
                        ScheduleRuntimeStore.markExecutedNow(ctx)
                    }
                }
            }
        }

        // Execute routines (enabled ones, plus any disabled routine with an in-flight manual/end wait).
        if (allProtMatches.size > 1 && protWinner?.routine == true) {
            val overwritten = allProtMatches
                .filter { it.id != protWinner.id }
                .joinToString(separator = ",") { "#${it.id}:${ScheduleInsights.scheduleDisplayName(it)}:p${it.priority}" }
            AppLogStore.append(
                ctx,
                "Schedule",
                "schedule_conflict active=#${protWinner.id}:${ScheduleInsights.scheduleDisplayName(protWinner)}:p${protWinner.priority} overwritten=$overwritten"
            )
        }

        for (eval in routineEvals.sortedBy { it.schedule.priority }) {
            val r = eval.schedule
            val spec = eval.spec
            var state = ScheduleRuntimeStore.getRoutineExecState(ctx, r.id)
            if (r.routineSpec == null && eval.wasMatching && !state.active && state.lastRunMs == 0L) {
                state = migrateLegacyActiveRoutineIfNeeded(ctx, r, nowMs)
            }
            val affectsProt = RoutineLogic.affectsProtection(spec)

            // If another schedule/routine with higher priority owns protection, defer starting this one.
            val overriddenByPriority = eval.matching && affectsProt && protWinner != null && protWinner.id != r.id
            if (overriddenByPriority && !state.lastRunWasManual) {
                continue
            }

            // Connection manual-disable veto: if user manually disabled during this Wi-Fi/BT session,
            // do not start a protection-affecting connection routine until a fresh connect edge.
            val hasConn = RoutineLogic.hasWifiCondition(spec) || RoutineLogic.hasBluetoothCondition(spec)
            if (!state.active && eval.matching && hasConn && affectsProt && !state.lastRunWasManual) {
                if (ScheduleRuntimeStore.getManualDisableMs(ctx) > ScheduleRuntimeStore.getConnActiveSinceMs(ctx, r.id)) {
                    AppLogStore.append(
                        ctx,
                        "Schedule",
                        "schedule_skipped id=${r.id} name=${ScheduleInsights.scheduleDisplayName(r)} action=routine source=$SOURCE_ROUTINE reason=manual_disabled_period"
                    )
                    continue
                }
            }

            val executor = RoutineStepExecutor(ctx, r, manualTest = state.lastRunWasManual)
            val res = RoutineStepRunner.evaluate(
                spec = spec,
                state = state,
                nowMatching = eval.matching,
                wasMatching = eval.wasMatching,
                nowMs = nowMs,
                executor = executor,
            )
            if (res.state != state) {
                ScheduleRuntimeStore.setRoutineExecState(ctx, r.id, res.state)
            }
            if (res.outcome != RoutineStepRunner.Outcome.UNCHANGED) {
                AppLogStore.append(
                    ctx,
                    "Routine",
                    "routine_eval id=${r.id} name=${ScheduleInsights.scheduleDisplayName(r)} outcome=${res.outcome.name} steps=${res.stepsExecuted} phase=${res.state.phase.name} waiting=${res.state.isWaiting}"
                )
            }
            if (res.outcome == RoutineStepRunner.Outcome.STARTED && res.stepsExecuted > 0) {
                ScheduleExecutionCountStore.incrementToday(ctx)
                ScheduleRuntimeStore.markExecutedNow(ctx)
            } else if (executor.anyApplied) {
                ScheduleRuntimeStore.markExecutedNow(ctx)
            }
        }

        for (r in waitingDisabledRoutines) {
            val spec = RoutineLogic.effectiveSpec(r)
            val state = ScheduleRuntimeStore.getRoutineExecState(ctx, r.id)
            val executor = RoutineStepExecutor(ctx, r, manualTest = state.lastRunWasManual)
            val res = RoutineStepRunner.evaluate(
                spec = spec,
                state = state,
                nowMatching = false,
                wasMatching = false,
                nowMs = nowMs,
                executor = executor,
            )
            if (res.state != state) {
                ScheduleRuntimeStore.setRoutineExecState(ctx, r.id, res.state)
            }
            if (res.outcome != RoutineStepRunner.Outcome.UNCHANGED) {
                AppLogStore.append(
                    ctx,
                    "Routine",
                    "routine_eval_disabled id=${r.id} outcome=${res.outcome.name} steps=${res.stepsExecuted} waiting=${res.state.isWaiting}"
                )
            }
        }

        updateNextAlarmAndNotifyIfChanged(ctx)
    }

    private fun migrateLegacyActiveRoutineIfNeeded(
        ctx: Context,
        routine: ScheduleStore.Schedule,
        nowMs: Long,
    ): com.oliver.loqin.data.prefs.RoutineExecutionState {
        val current = ScheduleRuntimeStore.getRoutineExecState(ctx, routine.id)
        if (current.active || current.lastRunMs > 0L) return current
        val ownsPhoneModes = routine.phoneModes.isNotEmpty() &&
            PhoneModeStore.getOwnerScheduleId(ctx) == routine.id
        if (ownsPhoneModes) {
            PhoneModeStore.setRoutineModes(ctx, routine.id, routine.phoneModes)
            PhoneModeStore.clearOwner(ctx)
        }
        val migrated = RoutineLogic.migrateLegacyActiveState(
            s = routine,
            wasEnabledBySchedule = ScheduleRuntimeStore.wasEnabledBySchedule(ctx),
            wasDisabledBySchedule = ScheduleRuntimeStore.wasDisabledBySchedule(ctx),
            ownsPhoneModes = ownsPhoneModes,
            nowMs = nowMs,
        )
        ScheduleRuntimeStore.setRoutineExecState(ctx, routine.id, migrated)
        AppLogStore.append(
            ctx,
            "Routine",
            "routine_legacy_migrated id=${routine.id} name=${ScheduleInsights.scheduleDisplayName(routine)} undoProt=${migrated.undo.changedProtection} undoModes=${migrated.undo.modesTurnedOn.size}"
        )
        return migrated
    }

    private fun handleManualRoutineRun(ctx: Context, routineId: Int, nowMs: Long) {
        val routine = ScheduleStore.getAll(ctx).firstOrNull { it.id == routineId && it.routine } ?: return
        val spec = RoutineLogic.effectiveSpec(routine)
        val state = ScheduleRuntimeStore.getRoutineExecState(ctx, routine.id)
        val executor = RoutineStepExecutor(ctx, routine, manualTest = true)
        val res = RoutineStepRunner.runNow(spec, state, nowMs, executor)
        ScheduleRuntimeStore.setRoutineExecState(ctx, routine.id, res.state)
        AppLogStore.append(
            ctx,
            "Routine",
            "routine_run_now id=${routine.id} name=${ScheduleInsights.scheduleDisplayName(routine)} steps=${res.stepsExecuted} waiting=${res.state.isWaiting} blocked=${executor.anyBlocked}"
        )
        if (res.stepsExecuted > 0) {
            ScheduleExecutionCountStore.incrementToday(ctx)
            ScheduleRuntimeStore.markExecutedNow(ctx)
        }
    }

    private fun readBatteryState(ctx: Context): Pair<Boolean, Int?> {
        val intent = runCatching {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        return PowerBatteryMonitor.parseBatteryIntent(intent)
    }

    /**
     * Apply schedule action + profile.
     * For range schedules we must set "ownership" even if the baseEnabled state did not change.
     * Otherwise exit-revert can't happen reliably.
     */
    private fun handleLocationTransition(ctx: Context, scheduleId: Int, transition: Int) {

        val schedule = ScheduleStore.getAll(ctx).firstOrNull {
            it.id == scheduleId && it.enabled && it.isLocationSchedule() &&
                (it.profile.isBlank() || ProfileStore.profileExists(ctx, it.profile))
        } ?: return

        val transitionKey = when (transition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> "enter"
            Geofence.GEOFENCE_TRANSITION_EXIT -> "exit"
            else -> return
        }

        val now = Calendar.getInstance()
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val todayBit = ScheduleStore.Days.fromCalendarDay(now.get(Calendar.DAY_OF_WEEK))

        val wantsEnter = schedule.locationTrigger == ScheduleStore.LocationTrigger.ENTER ||
            schedule.locationTrigger == ScheduleStore.LocationTrigger.ENTER_EXIT
        val wantsExit = schedule.locationTrigger == ScheduleStore.LocationTrigger.EXIT ||
            schedule.locationTrigger == ScheduleStore.LocationTrigger.ENTER_EXIT

        val isEnter = transition == Geofence.GEOFENCE_TRANSITION_ENTER
        val isExit = transition == Geofence.GEOFENCE_TRANSITION_EXIT
        if ((isEnter && !wantsEnter) || (isExit && !wantsExit)) {
            return
        }

        val pairedMode = schedule.locationTrigger == ScheduleStore.LocationTrigger.ENTER_EXIT && (
            schedule.action == ScheduleStore.Action.ENABLE_AND_DISABLE ||
                schedule.action == ScheduleStore.Action.DISABLE_AND_ENABLE
            )

        if (isExit && pairedMode && !ScheduleRuntimeStore.isLocationArmed(ctx, schedule.id)) {
            return
        }

        val withinDayAndTime = ScheduleWindow.covers(schedule, now)

        if (isEnter && !withinDayAndTime) {
            return
        }
        if (isExit && !withinDayAndTime && !pairedMode) {
            return
        }

        val effectiveAction = when (schedule.locationTrigger) {
            ScheduleStore.LocationTrigger.ENTER -> if (isEnter) schedule.action else null
            ScheduleStore.LocationTrigger.EXIT -> if (isExit) schedule.action else null
            ScheduleStore.LocationTrigger.ENTER_EXIT -> when (schedule.action) {
                ScheduleStore.Action.ENABLE_AND_DISABLE ->
                    if (isEnter) ScheduleStore.Action.ENABLE else if (isExit) ScheduleStore.Action.DISABLE else null
                ScheduleStore.Action.DISABLE_AND_ENABLE ->
                    if (isEnter) ScheduleStore.Action.DISABLE else if (isExit) ScheduleStore.Action.ENABLE else null
                else -> if (isEnter || isExit) schedule.action else null
            }
            null -> null
        } ?: return

        val lastMs = ScheduleRuntimeStore.getLastLocationTransitionMs(ctx, schedule.id, transitionKey)
        val cooldownMs = schedule.locationCooldownMinutes.coerceAtLeast(0) * 60_000L
        val repeatGuardMs = maxOf(cooldownMs, LOCATION_DUPLICATE_TRANSITION_WINDOW_MS)
        val nowMs = System.currentTimeMillis()
        if (lastMs > 0L && nowMs - lastMs < repeatGuardMs) {
            return
        }
        ScheduleRuntimeStore.setLastLocationTransitionMs(ctx, schedule.id, transitionKey, nowMs)

        val applied = applySchedule(ctx, schedule.copy(action = effectiveAction), SOURCE_LOCATION, countNoopAsApplied = true)
        if (!applied) {
            if (isExit && ScheduleRuntimeStore.isManualSchedulePausedFor(ctx, schedule.id)) {
                ScheduleRuntimeStore.setManualSchedulePauseActive(ctx, false)
                AppLogStore.append(
                    ctx,
                    "Schedule",
                    "schedule_manual_pause_cleared reason=location_exit id=${schedule.id}"
                )
            }
            if (isExit && PauseUntilStore.shouldEndOnLocationExit(ctx, schedule.id)) {
                SwitchModeStore.cancelTemporaryDisable(ctx)
                PauseUntilStore.clearLocationPause(ctx)
                AppLogStore.append(ctx, "Schedule", "pause_until_location_exit_completed id=${schedule.id}")
            }
            return
        }
        ScheduleRuntimeStore.markExecutedNow(ctx)

        if (isExit && PauseUntilStore.shouldEndOnLocationExit(ctx, schedule.id)) {
            SwitchModeStore.cancelTemporaryDisable(ctx)
            PauseUntilStore.clearLocationPause(ctx)
            AppLogStore.append(ctx, "Schedule", "pause_until_location_exit_completed id=${schedule.id}")
        }

        if (pairedMode) {
            if (isEnter) {
                ScheduleRuntimeStore.setLocationArmed(ctx, schedule.id, true)
            } else if (isExit) {
                ScheduleRuntimeStore.setLocationArmed(ctx, schedule.id, false)
            }
        }

        ScheduleExecutionCountStore.incrementToday(ctx)
        AppLogStore.append(
            ctx,
            "Schedule",
            "Applied location schedule id=${schedule.id} transition=$transitionKey action=${effectiveAction.name}"
        )
    }

    private fun dbg(msg: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, msg)
    }

    private fun logScheduleEvaluationIfNeeded(
        ctx: Context,
        scheduleCount: Int,
        profile: String?,
        reason: String
    ) {
        val nowMs = System.currentTimeMillis()
        val cleanProfile = profile ?: "-"
        val cleanReason = reason.ifBlank { "tick" }
        val signature = "$cleanProfile|$scheduleCount|$cleanReason"
        val prefs = ctx.getSharedPreferences(PREFS_RUNTIME, Context.MODE_PRIVATE)
        val lastTs = prefs.getLong(KEY_LAST_EVAL_LOG_TS, 0L)
        val lastSignature = prefs.getString(KEY_LAST_EVAL_LOG_SIGNATURE, null)

        if (lastSignature == signature && nowMs - lastTs < SCHEDULE_EVAL_LOG_THROTTLE_MS) {
            return
        }

        prefs.edit {
            putLong(KEY_LAST_EVAL_LOG_TS, nowMs)
            putString(KEY_LAST_EVAL_LOG_SIGNATURE, signature)
        }
        AppLogStore.append(
            ctx,
            "Schedule",
            "Evaluating schedules profile=$cleanProfile count=$scheduleCount reason=$cleanReason"
        )
    }

    private fun logScheduleNoopIfNeeded(
        ctx: Context,
        schedule: ScheduleStore.Schedule,
        source: String,
        enabled: Boolean,
        reason: String,
    ) {
        val nowMs = System.currentTimeMillis()
        val signature = "${schedule.id}|${schedule.action.name}|${schedule.profile}|$source|$enabled|$reason"
        val prefs = ctx.getSharedPreferences(PREFS_RUNTIME, Context.MODE_PRIVATE)
        val lastTs = prefs.getLong(KEY_LAST_NOOP_LOG_TS, 0L)
        val lastSignature = prefs.getString(KEY_LAST_NOOP_LOG_SIGNATURE, null)

        if (lastSignature == signature && nowMs - lastTs < SCHEDULE_NOOP_LOG_THROTTLE_MS) {
            return
        }

        prefs.edit {
            putLong(KEY_LAST_NOOP_LOG_TS, nowMs)
            putString(KEY_LAST_NOOP_LOG_SIGNATURE, signature)
        }
        AppLogStore.append(
            ctx,
            "Schedule",
            "action_result action=${schedule.action.name.lowercase()} result=noop reason=$reason id=${schedule.id} name=${ScheduleInsights.scheduleDisplayName(schedule)} profile=${schedule.profile.ifBlank { "-" }} source=$source enabled=$enabled"
        )
    }

    private fun isAnyScheduleChannelAllowed(ctx: Context, runRoutineId: Int): Boolean {
        val all = ScheduleStore.getAll(ctx)
        val candidateProfiles = linkedSetOf<String>()
        for (s in all) {
            if (s.routine) {
                if (s.enabled || s.id == runRoutineId || ScheduleRuntimeStore.getRoutineExecState(ctx, s.id).isWaiting) {
                    candidateProfiles += ActiveSessionControls.routineTargetProfiles(
                        s.profile,
                        RoutineLogic.effectiveSpec(s),
                    )
                }
            } else if (s.enabled && s.profile.isNotBlank()) {
                candidateProfiles += s.profile
            }
        }
        return ActiveSessionControls.isAnyScheduleOrRoutineAllowed(
            protectionActive = ActiveSessionControlStore.isSessionActive(ctx),
            activeSessionScheduleAllowed = AutomationModeStore.isScheduleAllowed(ctx),
            candidateTargetProfiles = candidateProfiles,
            profileScheduleAllowed = { profile -> AutomationModeStore.isScheduleAllowed(ctx, profile) },
        )
    }

    private fun applySchedule(
        ctx: Context,
        s: ScheduleStore.Schedule,
        source: String,
        countNoopAsApplied: Boolean = false
    ): Boolean {
        if (!isScheduleAllowedForTarget(ctx, s.profile)) {
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=${s.action.name.lowercase()} result=blocked reason=control_mode id=${s.id} source=$source"
            )
            return false
        }
        if (EmergencyBypassStore.isActive(ctx)) {
            AppLogStore.append(
                ctx,
                "Schedule",
                "schedule_skipped id=${s.id} name=${ScheduleInsights.scheduleDisplayName(s)} action=${s.action.name} source=$source reason=emergency_active"
            )
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=${s.action.name.lowercase()} result=blocked reason=emergency_active id=${s.id} source=$source"
            )
            updateNextAlarmAndNotifyIfChanged(ctx)
            return false
        }

        val currentProfile = ProfileStore.getCurrent(ctx)
        val tempOverrideActive = SwitchModeStore.hasActiveTemporaryOverride(ctx)
        val profileChanged = !tempOverrideActive && currentProfile != s.profile

        val baseEnabledBefore = SwitchModeStore.isBaseEnabled(ctx)

        val isRangeEnableDisable = s.action == ScheduleStore.Action.ENABLE_AND_DISABLE
        val isRangeDisableEnable = s.action == ScheduleStore.Action.DISABLE_AND_ENABLE

        val (shouldWriteEnabled, newEnabled) = when (s.action) {
            ScheduleStore.Action.ENABLE_AND_DISABLE -> {
                if (!baseEnabledBefore) true to true else false to baseEnabledBefore
            }

            ScheduleStore.Action.DISABLE_AND_ENABLE -> {
                if (baseEnabledBefore) true to false else false to baseEnabledBefore
            }

            ScheduleStore.Action.ENABLE -> {
                if (!baseEnabledBefore) true to true else false to baseEnabledBefore
            }

            ScheduleStore.Action.DISABLE -> {
                if (baseEnabledBefore) true to false else false to baseEnabledBefore
            }

            ScheduleStore.Action.DISCONNECT_ENABLE -> {
                if (!baseEnabledBefore) true to true else false to baseEnabledBefore
            }

            ScheduleStore.Action.DISCONNECT_DISABLE -> {
                if (baseEnabledBefore) true to false else false to baseEnabledBefore
            }

            ScheduleStore.Action.TOGGLE -> {
                true to !baseEnabledBefore
            }
        }

        var preSwitchedProfile = false
        if (shouldWriteEnabled) {
            if (newEnabled && ScheduleRuntimeStore.isManualSchedulePausedFor(ctx, s.id)) {
                AppLogStore.append(
                    ctx,
                    "Schedule",
                    "schedule_skipped id=${s.id} name=${ScheduleInsights.scheduleDisplayName(s)} action=${s.action.name} source=$source reason=manual_disabled"
                )
                AppLogStore.append(
                    ctx,
                    "Schedule",
                    "action_result action=${s.action.name.lowercase()} result=blocked reason=manual_paused id=${s.id} source=$source"
                )
                dbg("Schedule enable skipped by manual disable pause (id=${s.id}, source=$source)")
                updateNextAlarmAndNotifyIfChanged(ctx)
                return false
            }
            if (!baseEnabledBefore && newEnabled && profileChanged && s.profile.isNotBlank() && ProfileStore.profileExists(ctx, s.profile)) {
                preSwitchedProfile = ProfileStore.setCurrent(ctx, s.profile)
            }
            SwitchModeStore.setEnabledBySchedule(ctx, newEnabled)
        }

        val baseEnabledAfter = SwitchModeStore.isBaseEnabled(ctx)
        val stateActuallyChanged = baseEnabledAfter != baseEnabledBefore
        val stateWriteBlocked = shouldWriteEnabled && baseEnabledAfter != newEnabled

        // Before the NFC-lock early return: a schedule that ends or hands over still ends its phone modes.
        PhoneModeController.onScheduleApplied(ctx, s, baseEnabledAfter)

        // Ownership flags
        // Range schedules: claim ownership while active only if the target state is currently true.
        // This prevents false ownership when a DISABLE write is blocked by NFC lock.
        // A window only owns the state it caused: if Loq In was already on when an "on during"
        // window started (turned on by hand, say), its end must not turn Loq In off, and the
        // same for "off during" windows. Ownership already held carries over between ticks.
        if (isRangeEnableDisable) {
            val ownsEnable = baseEnabledAfter &&
                (stateActuallyChanged || ScheduleRuntimeStore.wasEnabledBySchedule(ctx))
            ScheduleRuntimeStore.setEnabledBySchedule(ctx, ownsEnable)
            if (ownsEnable) {
                ScheduleRuntimeStore.setDisabledBySchedule(ctx, false)
            }
        } else if (isRangeDisableEnable) {
            val ownsDisable = !baseEnabledAfter &&
                (stateActuallyChanged || ScheduleRuntimeStore.wasDisabledBySchedule(ctx))
            ScheduleRuntimeStore.setDisabledBySchedule(ctx, ownsDisable)
            if (ownsDisable) {
                ScheduleRuntimeStore.setEnabledBySchedule(ctx, false)
            }
        } else {
            // One-shot schedules: only set ownership when we actually changed state.
            if (stateActuallyChanged) {
                when (s.action) {
                    ScheduleStore.Action.ENABLE, ScheduleStore.Action.DISCONNECT_ENABLE -> {
                        if (baseEnabledAfter) {
                            ScheduleRuntimeStore.setEnabledBySchedule(ctx, true)
                            ScheduleRuntimeStore.setDisabledBySchedule(ctx, false)
                        }
                    }

                    ScheduleStore.Action.DISABLE, ScheduleStore.Action.DISCONNECT_DISABLE -> {
                        if (!baseEnabledAfter) {
                            ScheduleRuntimeStore.setDisabledBySchedule(ctx, true)
                            ScheduleRuntimeStore.setEnabledBySchedule(ctx, false)
                        }
                    }

                    ScheduleStore.Action.TOGGLE -> {
                        if (baseEnabledAfter) {
                            ScheduleRuntimeStore.setEnabledBySchedule(ctx, true)
                            ScheduleRuntimeStore.setDisabledBySchedule(ctx, false)
                        } else {
                            ScheduleRuntimeStore.setDisabledBySchedule(ctx, true)
                            ScheduleRuntimeStore.setEnabledBySchedule(ctx, false)
                        }
                    }

                    else -> Unit
                }
            }
        }

        if (stateWriteBlocked && !newEnabled && SwitchModeStore.isNfcRequiredForDisable(ctx)) {
            // Visible in schedules screen banner so users understand why end-times may not disable.
            ScheduleRuntimeStore.markDisableBlockedByNfc(ctx)
            AppLogStore.append(ctx, "Schedule", "Match failed reason=disable_blocked_by_nfc")
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=${s.action.name.lowercase()} result=blocked reason=nfc_required id=${s.id} source=$source"
            )
            dbg("Schedule disable blocked by NFC lock (id=${s.id}, source=$source)")
            updateNextAlarmAndNotifyIfChanged(ctx)
            return false
        }

        // setCurrent is a no-op for unknown profile names: only count the switch when it really
        // happened, otherwise a schedule pointing at a missing profile would re-"apply" forever.
        var profileApplied = preSwitchedProfile
        if (!preSwitchedProfile && profileChanged) {
            profileApplied = ProfileStore.setCurrent(ctx, s.profile)
            if (!profileApplied) {
                AppLogStore.append(
                    ctx,
                    "Schedule",
                    "Match failed reason=profile_missing id=${s.id} name=${ScheduleInsights.scheduleDisplayName(s)} profile=${s.profile}"
                )
            }
        } else if (!preSwitchedProfile && tempOverrideActive && currentProfile != s.profile) {
            if (SwitchModeStore.hasActiveTemporaryEnable(ctx)) {
                SwitchModeStore.setTemporaryEnableRestoreProfileFromSchedule(ctx, s.profile)
                dbg("Temporary enable active -> queue schedule profile restore (id=${s.id}, source=$source, target=${s.profile})")
            } else {
                dbg("Temporary override active -> skip schedule profile switch (id=${s.id}, source=$source, target=${s.profile})")
            }
        }

        if (profileApplied || (stateActuallyChanged && baseEnabledAfter)) {
            BlockingRuntime.ensureRunning(ctx)
        }

        if (isRangeEnableDisable || isRangeDisableEnable) {
            ScheduleRuntimeStore.setActiveRangeScheduleId(ctx, s.id)
        } else {
            ScheduleRuntimeStore.clearActiveRangeScheduleId(ctx)
        }

        val prevSource = getLastActivationSource(ctx)
        if (prevSource != source) {
            setLastActivationSource(ctx, source)
        }

        // Range flags: set based on the current applied schedule.
        if (ScheduleRuntimeStore.hadEnableAndDisable(ctx) != isRangeEnableDisable) {
            ScheduleRuntimeStore.setHadEnableAndDisable(ctx, isRangeEnableDisable)
        }
        if (ScheduleRuntimeStore.hadDisableAndEnable(ctx) != isRangeDisableEnable) {
            ScheduleRuntimeStore.setHadDisableAndEnable(ctx, isRangeDisableEnable)
        }

        if (!stateActuallyChanged && !profileApplied) {
            val noopReason = when (s.action) {
                ScheduleStore.Action.ENABLE, ScheduleStore.Action.ENABLE_AND_DISABLE, ScheduleStore.Action.DISCONNECT_ENABLE ->
                    if (baseEnabledAfter) "already_enabled" else "unchanged"
                ScheduleStore.Action.DISABLE, ScheduleStore.Action.DISABLE_AND_ENABLE, ScheduleStore.Action.DISCONNECT_DISABLE ->
                    if (!baseEnabledAfter) "already_disabled" else "unchanged"
                ScheduleStore.Action.TOGGLE -> "unchanged"
            }
            logScheduleNoopIfNeeded(ctx, s, source, baseEnabledAfter, noopReason)
            updateNextAlarmAndNotifyIfChanged(ctx)
            return countNoopAsApplied
        }

        AppLogStore.append(
            ctx,
            "Schedule",
            "schedule_apply id=${s.id} name=${ScheduleInsights.scheduleDisplayName(s)} action=${s.action.name} profile=${s.profile.ifBlank { "-" }} source=$source enabledBefore=$baseEnabledBefore enabledAfter=$baseEnabledAfter profileChanged=$profileApplied"
        )
        AppLogStore.append(
            ctx,
            "Schedule",
            "action_result action=${s.action.name.lowercase()} result=changed reason=applied id=${s.id} profile=${s.profile.ifBlank { "-" }} source=$source enabledBefore=$baseEnabledBefore enabledAfter=$baseEnabledAfter profileChanged=$profileApplied"
        )

        updateNextAlarmAndNotifyIfChanged(ctx)
        return true
    }

    private fun shouldFireOneShotTime(ctx: Context, s: ScheduleStore.Schedule, token: String): Boolean {
        val last = ScheduleRuntimeStore.getLastFiredToken(ctx, s.id)
        if (last == token) {
            return false
        }
        ScheduleRuntimeStore.setLastFiredToken(ctx, s.id, token)
        return true
    }

    private fun shouldFireOneShotConn(ctx: Context, s: ScheduleStore.Schedule, token: String): Boolean {
        val last = ScheduleRuntimeStore.getLastFiredToken(ctx, s.id)
        if (last == token) {
            return false
        }
        ScheduleRuntimeStore.setLastFiredToken(ctx, s.id, token)
        return true
    }

    private fun pickWinningMatch(
        matches: List<ScheduleStore.Schedule>,
        nowMin: Int
    ): ScheduleStore.Schedule {
        // User-defined priority wins first (lower Schedule.priority = shown higher in the list).
        // Previous implicit rules (source > start time > one-shot vs range) are kept
        // as deterministic tie-breakers when priorities are equal (e.g. legacy data).
        return matches.minWithOrNull(
            compareBy<ScheduleStore.Schedule> { it.priority }
                .thenByDescending { scheduleSourcePriority(it) }
                .thenByDescending { activeStartSortKey(it, nowMin) }
                .thenByDescending { actionPriority(it.action) }
                .thenBy { it.id }
        ) ?: matches.first()
    }

    private fun scheduleSourcePriority(s: ScheduleStore.Schedule): Int = when {
        // A routine is the most specific: it names several conditions at once.
        s.routine -> 4
        s.isLocationSchedule() -> 3
        !s.wifiSsid.isNullOrBlank() || !s.btDeviceName.isNullOrBlank() || !s.btDeviceAddress.isNullOrBlank() -> 2
        else -> 1
    }

    private fun activeStartSortKey(s: ScheduleStore.Schedule, nowMin: Int): Int {
        if (ScheduleWindow.isAllDay(s)) return s.startMinutes
        if (!inTimeRange(nowMin, s.startMinutes, s.endMinutes)) {
            return Int.MIN_VALUE
        }

        return if (s.endMinutes > s.startMinutes || nowMin >= s.startMinutes) {
            s.startMinutes
        } else {
            // Overnight range that started yesterday (e.g. 22:00-06:00 while now is 01:00).
            s.startMinutes - (24 * 60)
        }
    }

    private fun actionPriority(action: ScheduleStore.Action): Int = when (action) {
        ScheduleStore.Action.ENABLE,
        ScheduleStore.Action.DISABLE,
        ScheduleStore.Action.TOGGLE,
        ScheduleStore.Action.DISCONNECT_ENABLE,
        ScheduleStore.Action.DISCONNECT_DISABLE -> 1
        ScheduleStore.Action.ENABLE_AND_DISABLE,
        ScheduleStore.Action.DISABLE_AND_ENABLE -> 0
    }

    private fun bluetoothScheduleMatches(
        scheduleName: String?,
        scheduleAddress: String?,
        currentName: String?,
        currentAddress: String?
    ): Boolean {
        val configuredAddress = normalizeBtAddress(scheduleAddress)
        val configuredName = scheduleName?.trim().orEmpty()
        val configuredNameAsAddress = normalizeBtAddress(configuredName)
        val activeAddress = normalizeBtAddress(currentAddress)
        val activeName = currentName?.trim().orEmpty()

        return when {
            configuredAddress.isNotEmpty() && activeAddress.isNotEmpty() -> configuredAddress == activeAddress
            configuredNameAsAddress.isNotEmpty() && activeAddress.isNotEmpty() -> configuredNameAsAddress == activeAddress
            configuredName.isNotEmpty() && activeName.isNotEmpty() -> configuredName.equals(activeName, ignoreCase = true)
            else -> false
        }
    }

    private fun normalizeBtAddress(value: String?): String =
        value
            ?.trim()
            ?.takeIf { it.matches(Regex("""(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}""")) }
            ?.uppercase()
            .orEmpty()

    private fun isConnSchedule(s: ScheduleStore.Schedule): Boolean {
        return !s.wifiSsid.isNullOrBlank() ||
            !s.btDeviceName.isNullOrBlank() ||
            !s.btDeviceAddress.isNullOrBlank()
    }

    /** One tick at [atMs], replacing any earlier one; inexact is fine, it only ends a grace period. */
    private fun scheduleGraceRecheck(ctx: Context, atMs: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx,
            GRACE_RECHECK_RC,
            Intent(ctx, ScheduleReceiver::class.java).apply {
                action = ACTION_TICK
                putExtra("alarm_reason", "conn_grace_recheck")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi) }
    }

    private fun trackConnActivePeriod(ctx: Context, scheduleId: Int, nowMs: Long) {
        val lastActive = ScheduleRuntimeStore.getLastConnActiveMs(ctx, scheduleId)
        if (lastActive <= 0L || nowMs - lastActive > CONN_EXIT_GRACE_MS) {
            // Fresh connect edge (or first sighting): a new continuous active period begins.
            ScheduleRuntimeStore.setConnActiveSinceMs(ctx, scheduleId, nowMs)
        }
        ScheduleRuntimeStore.setLastConnActiveMs(ctx, scheduleId, nowMs)
    }

    private fun connScheduleTimeValid(s: ScheduleStore.Schedule, now: Calendar): Boolean =
        ScheduleWindow.covers(s, now)

    private fun inTimeRange(nowMin: Int, startMin: Int, endMin: Int): Boolean {
        if (endMin == startMin) {
            return false
        }

        if (endMin > startMin) {
            return nowMin in startMin until endMin
        }

        // Overnight (e.g., 22:00 - 06:00)
        return nowMin >= startMin || nowMin < endMin
    }

    private fun atMinutesToday(base: Calendar, minutes: Int): Long {
        return (base.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, minutes/60)
            set(Calendar.MINUTE, minutes % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun updateNextAlarmAndNotifyIfChanged(ctx: Context) {
        val before = SchedulePlanner.getNextBoundaryMillis(ctx)
        SchedulePlanner.updateNextAlarm(ctx)
        val after = SchedulePlanner.getNextBoundaryMillis(ctx)
        if (before != after) {
            SchedulePlanner.notifyNextChanged(ctx)
        }
    }

    private fun isAnyBtProfileConnected(ctx: Context): Boolean? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                return null
            }
        }

        val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
        val adapter = bm.adapter ?: return null

        return try {
            val a2dp = adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothAdapter.STATE_CONNECTED
            val hsp = adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothAdapter.STATE_CONNECTED
            a2dp || hsp
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun cachedSsid(ctx: Context) =
        ctx.getSharedPreferences(PREFS_WIFI, Context.MODE_PRIVATE).getString(KEY_LAST_SSID, null)

    /** Legacy SSID source for Android 8.1/9 only (API 27/28). */
    private fun wifiConnectionInfoLegacyApi27To28(wifiManager: WifiManager): WifiInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return null
        return runCatching {
            wifiManager.javaClass.getMethod("getConnectionInfo").invoke(wifiManager) as? WifiInfo
        }.getOrNull()
    }
    /**
     * Synchronous fallback for the currently active/default Wi-Fi network.
     * Non-default Wi-Fi is tracked by WifiTriggerService's NetworkCallback and represented by the shared SSID cache, avoiding deprecated ConnectivityManager.getAllNetworks().
     */
    private fun currentDefaultWifiCaps(cm: ConnectivityManager): NetworkCapabilities? {
        return try {
            val network = cm.activeNetwork ?: return null
            cm.getNetworkCapabilities(network)
                ?.takeIf { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Best-effort SSID read for devices where the Wi-Fi trigger service hasn't cached it yet.
     * Returns null if unavailable (e.g., Location permission missing/Location OFF).
     */
    private fun tryReadCurrentSsid(ctx: Context, wifiCaps: NetworkCapabilities?): String? {
        return try {
            val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // API 29+: use NetworkCapabilities/WifiInfo only.
                (wifiCaps?.transportInfo as? WifiInfo)?.ssid
            } else {
                // API 27/28: NetworkCapabilities does not expose WifiInfo transportInfo yet.
                val wifiManager = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiConnectionInfoLegacyApi27To28(wifiManager)?.ssid
            } ?: return null

            normalizeSsid(raw)
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun ssidMatches(current: String?, expected: String?): Boolean {
        val cleanCurrent = normalizeSsid(current) ?: return false
        val cleanExpected = normalizeSsid(expected) ?: return false
        return cleanCurrent.equals(cleanExpected, ignoreCase = true)
    }

    private fun normalizeSsid(raw: String?): String? {
        val value = raw
            ?.trim()
            ?.removePrefix(""")
            ?.removeSuffix(""")
            ?.trim()
            ?: return null

        return value.takeIf {
            it.isNotBlank() &&
                !it.equals("<unknown ssid>", ignoreCase = true) &&
                !it.equals("unknown ssid", ignoreCase = true)
        }
    }

    private fun logWifiScheduleStateIfNeeded(ctx: Context, key: String, message: String) {
        val now = System.currentTimeMillis()
        val prefs = ctx.getSharedPreferences(PREFS_WIFI, Context.MODE_PRIVATE)
        val lastKey = prefs.getString(KEY_WIFI_LOG_STATE, null)
        val lastAt = prefs.getLong(KEY_WIFI_LOG_AT, 0L)
        if (lastKey == key && now - lastAt < WIFI_LOG_THROTTLE_MS) {
            return
        }

        prefs.edit {
            putString(KEY_WIFI_LOG_STATE, key)
            putLong(KEY_WIFI_LOG_AT, now)
        }
        AppLogStore.append(ctx, "Schedule", message)
    }

    private fun cacheBtEvent(ctx: Context, name: String?, addr: String?, connected: Boolean) {
        ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).edit {
            putString(KEY_BT_NAME, name?.trim()?.takeIf { it.isNotBlank() })
            putString(KEY_BT_ADDR, addr?.trim()?.takeIf { it.isNotBlank() })
            putBoolean(KEY_BT_CONNECTED, connected)
        }
    }

    private fun cacheBtIdentity(ctx: Context, name: String?, addr: String?) {
        val cleanName = name?.trim()?.takeIf { it.isNotBlank() }
        val cleanAddr = addr?.trim()?.takeIf { it.isNotBlank() }
        if (cleanName == null && cleanAddr == null) {
            return
        }

        ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).edit {
            if (cleanName != null) putString(KEY_BT_NAME, cleanName)
            if (cleanAddr != null) putString(KEY_BT_ADDR, cleanAddr)
        }
    }

    private fun setBtTsNow(ctx: Context) {
        ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).edit {
            putLong(KEY_BT_TS, System.currentTimeMillis())
        }
    }

    private fun btAgeMs(ctx: Context): Long {
        val ts = ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).getLong(KEY_BT_TS, 0L)
        return if (ts <= 0L) {
            Long.MAX_VALUE
        } else {
            System.currentTimeMillis() - ts
        }
    }

    private fun cachedBtName(ctx: Context) =
        ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).getString(KEY_BT_NAME, null)

    private fun cachedBtAddr(ctx: Context) =
        ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).getString(KEY_BT_ADDR, null)

    private fun cachedBtConnected(ctx: Context) =
        ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).getBoolean(KEY_BT_CONNECTED, false)

    private fun setLastActivationSource(ctx: Context, source: String) {
        ctx.getSharedPreferences(PREFS_RUNTIME, Context.MODE_PRIVATE).edit {
            putString(KEY_LAST_SOURCE, source)
        }
    }

    private fun getLastActivationSource(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS_RUNTIME, Context.MODE_PRIVATE).getString(KEY_LAST_SOURCE, null)

    companion object {
        const val ACTION_TICK = "com.oliver.loqin.schedule.TICK"
        private const val TAG = "ScheduleReceiver"
        private const val PREFS_WIFI = "loqin_wifi_cache"
        private const val KEY_LAST_SSID = "last_ssid"
        private const val KEY_WIFI_LOG_STATE = "wifi_log_state"
        private const val KEY_WIFI_LOG_AT = "wifi_log_at"
        private const val WIFI_LOG_THROTTLE_MS = 5 * 60 * 1000L
        private const val PREFS_BT = "loqin_bt_cache"
        private const val KEY_BT_NAME = "last_bt_name"
        private const val KEY_BT_ADDR = "last_bt_addr"
        private const val KEY_BT_CONNECTED = "last_bt_connected"
        private const val KEY_BT_TS = "bt_ts"
        private const val BT_FRESHNESS_MS = 90_000L
        private const val PREFS_RUNTIME = "loqin_runtime"
        private const val KEY_LAST_SOURCE = "last_activation_source"
        private const val KEY_LAST_EVAL_LOG_TS = "schedule_eval_log_ts"
        private const val KEY_LAST_EVAL_LOG_SIGNATURE = "schedule_eval_log_signature"
        private const val KEY_LAST_NOOP_LOG_TS = "schedule_noop_log_ts"
        private const val KEY_LAST_NOOP_LOG_SIGNATURE = "schedule_noop_log_signature"
        private const val SCHEDULE_EVAL_LOG_THROTTLE_MS = 15 * 60 * 1000L
        private const val SCHEDULE_NOOP_LOG_THROTTLE_MS = 15 * 60 * 1000L
        const val EXTRA_LOCATION_SCHEDULE_ID = "locationScheduleId"
        const val EXTRA_LOCATION_TRANSITION = "locationTransition"
        const val EXTRA_LOCATION_CONDITION_ID = "locationConditionId"
        const val EXTRA_RUN_ROUTINE_ID = "runRoutineId"
        private const val SOURCE_WIFI = "wifi"
        private const val SOURCE_BT = "bt"
        private const val SOURCE_TIME = "time"
        private const val SOURCE_LOCATION = "location"
        private const val SOURCE_ROUTINE = "routine"
        private const val LOCATION_DUPLICATE_TRANSITION_WINDOW_MS = 60_000L
        private const val SINGLE_FIRE_WINDOW_MS = 90_000L
        // Connection schedules (Wi-Fi/BT) re-evaluate on every tick. Brief connectivity
        // blips (roaming, DHCP renew, momentarily redacted SSID) must not wipe steady-state
        // memory (fired tokens, manual override, ownership) or the next tick re-applies
        // the schedule as if it were a fresh connect. Exits only count after sustained
        // inactivity; real day/time-window ends still exit immediately.
        private const val CONN_EXIT_GRACE_MS = 60_000L
        // SchedulePlanner uses 42-44.
        private const val GRACE_RECHECK_RC = 45

        internal fun isScheduleAllowedForTarget(ctx: Context, targetProfile: String?): Boolean {
            return ActiveSessionControls.isScheduleAllowedForTarget(
                protectionActive = ActiveSessionControlStore.isSessionActive(ctx),
                activeSessionScheduleAllowed = AutomationModeStore.isScheduleAllowed(ctx),
                currentProfile = ProfileStore.getCurrent(ctx).orEmpty(),
                targetProfile = targetProfile,
                profileScheduleAllowed = { profile -> AutomationModeStore.isScheduleAllowed(ctx, profile) },
            )
        }
    }
}
