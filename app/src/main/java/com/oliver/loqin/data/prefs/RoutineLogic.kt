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

/**
 * Evaluation and migration logic for routines (a [ScheduleStore.Schedule] with `routine = true`).
 *
 * v2 routines carry a [RoutineSpec] with any number of conditions (multiple per type allowed, each
 * negatable, all joined by All or Any — including time), ordered start steps, end mode, and cooldown.
 *
 * Legacy v1 routines (`routine = true`, `routineSpec == null`) are transparently converted by
 * [effectiveSpec] with `legacyTimeFilter = true` so existing user routines keep their exact old
 * behaviour (time as an outer filter, single action + phone modes, undo on end).
 */
object RoutineLogic {

    enum class Condition { TIME, PLACE, WIFI, BLUETOOTH }

    /** Legacy cap kept for existing callers/tests. v2 routines use [MAX_V2_CONDITIONS]. */
    const val MAX_CONDITIONS = 4
    const val MAX_V2_CONDITIONS = 12
    const val MAX_V2_STEPS = 20

    /** Window fields for a routine without a time condition: every minute of every day. */
    const val ALL_DAYS_MASK = 127
    const val LAST_MINUTE = 24 * 60 - 1

    const val LEGACY_TIME_ID = "legacy_time"
    const val LEGACY_PLACE_ID = "legacy_place"
    const val LEGACY_WIFI_ID = "legacy_wifi"
    const val LEGACY_BT_ID = "legacy_bt"

    // ------------------------------------------------------------------ legacy v1 API (preserved)

    fun conditions(s: ScheduleStore.Schedule): List<Condition> = buildList {
        if (s.routineTime) add(Condition.TIME)
        if (s.isLocationSchedule()) add(Condition.PLACE)
        if (s.hasWifiCondition()) add(Condition.WIFI)
        if (s.hasBtCondition()) add(Condition.BLUETOOTH)
    }

    /** Current state of each legacy input. A legacy routine reads only the ones it has. */
    data class Inputs(
        val inTimeWindow: Boolean,
        val insidePlace: Boolean,
        val onWifi: Boolean,
        val onBluetooth: Boolean,
    )

    fun matches(s: ScheduleStore.Schedule, inputs: Inputs): Boolean {
        val conditions = conditions(s)
        if (conditions.isEmpty()) return false
        if (Condition.TIME in conditions && !inputs.inTimeWindow) return false
        val values = conditions.mapNotNull { condition ->
            when (condition) {
                Condition.TIME -> null
                Condition.PLACE -> inputs.insidePlace != s.placeAway
                Condition.WIFI -> inputs.onWifi
                Condition.BLUETOOTH -> inputs.onBluetooth
            }
        }
        if (values.isEmpty()) return true
        return if (s.matchAny) values.any { it } else values.all { it }
    }

    /** Conditions joined by the legacy All/Any gate; time is not one of them. */
    fun gated(s: ScheduleStore.Schedule): List<Condition> = conditions(s).filter { it != Condition.TIME }

    // ------------------------------------------------------------------ v2 model, migration & matching

    /**
     * Returns the routine's [RoutineSpec]. For legacy v1 routines (`routineSpec == null`), builds
     * an equivalent spec with `legacyTimeFilter = true` and `endMode = UNDO`.
     */
    fun effectiveSpec(s: ScheduleStore.Schedule): RoutineSpec {
        s.routineSpec?.let { return it }

        val conds = buildList<RoutineCondition> {
            if (s.routineTime) {
                add(
                    RoutineCondition.Time(
                        id = LEGACY_TIME_ID,
                        daysMask = s.daysMask,
                        startMinutes = s.startMinutes,
                        endMinutes = s.endMinutes,
                        negated = false,
                    )
                )
            }
            val lat = s.locationLat
            val lng = s.locationLng
            if (lat != null && lng != null && s.locationTrigger != null) {
                add(
                    RoutineCondition.Place(
                        id = LEGACY_PLACE_ID,
                        label = s.locationLabel,
                        lat = lat,
                        lng = lng,
                        radiusMeters = s.locationRadiusMeters,
                        negated = s.placeAway,
                    )
                )
            }
            if (!s.wifiSsid.isNullOrBlank()) {
                add(RoutineCondition.Wifi(id = LEGACY_WIFI_ID, ssid = s.wifiSsid.trim(), negated = false))
            }
            if (!s.btDeviceName.isNullOrBlank() || !s.btDeviceAddress.isNullOrBlank()) {
                add(
                    RoutineCondition.Bluetooth(
                        id = LEGACY_BT_ID,
                        deviceName = s.btDeviceName?.takeIf { it.isNotBlank() },
                        deviceAddress = s.btDeviceAddress?.takeIf { it.isNotBlank() },
                        negated = false,
                    )
                )
            }
        }

        val turnOn = s.action != ScheduleStore.Action.DISABLE_AND_ENABLE
        val steps = buildList<RoutineStep> {
            add(RoutineStep.SetProtection(turnOn = turnOn, profile = s.profile.takeIf { it.isNotBlank() }))
            if (turnOn) {
                for (mode in s.phoneModes) {
                    add(RoutineStep.SetPhoneMode(mode = mode, turnOn = true))
                }
            }
        }

        return RoutineSpec(
            version = RoutineSpec.LEGACY_VERSION,
            matchAny = s.matchAny,
            legacyTimeFilter = true,
            conditions = conds,
            startSteps = steps,
            endMode = RoutineEndMode.UNDO,
            endSteps = emptyList(),
            cooldownMinutes = 0,
        )
    }

    /**
     * Builds the initial v2 [RoutineExecutionState] when upgrading from a pre-v2 build while a
     * legacy routine (`routine = true`, `routineSpec == null`) was already active. Preserves its
     * active status and reconstructs its [RoutineUndoSnapshot] so protection and phone modes still
     * revert cleanly when the routine ends.
     */
    fun migrateLegacyActiveState(
        s: ScheduleStore.Schedule,
        wasEnabledBySchedule: Boolean,
        wasDisabledBySchedule: Boolean,
        ownsPhoneModes: Boolean,
        nowMs: Long,
    ): RoutineExecutionState {
        val undo = when (s.action) {
            ScheduleStore.Action.ENABLE_AND_DISABLE -> RoutineUndoSnapshot(
                changedProtection = wasEnabledBySchedule,
                previousEnabled = if (wasEnabledBySchedule) false else null,
                modesTurnedOn = if (ownsPhoneModes) s.phoneModes else emptySet(),
            )
            ScheduleStore.Action.DISABLE_AND_ENABLE -> RoutineUndoSnapshot(
                changedProtection = wasDisabledBySchedule,
                previousEnabled = if (wasDisabledBySchedule) true else null,
            )
            else -> RoutineUndoSnapshot(
                modesTurnedOn = if (ownsPhoneModes) s.phoneModes else emptySet(),
            )
        }
        return RoutineExecutionState(
            phase = RoutinePhase.IDLE,
            nextStepIndex = 0,
            waitUntilMs = 0L,
            active = true,
            startedAtMs = nowMs,
            undo = undo,
            lastRunMs = nowMs,
            lastRunWasManual = false,
        )
    }

    /** Live inputs for evaluating a v2 [RoutineSpec]. */
    data class EvalContext(
        val inTimeWindow: (RoutineCondition.Time) -> Boolean = { false },
        val isInsidePlace: (RoutineCondition.Place) -> Boolean = { false },
        val wifiConnected: Boolean = false,
        val wifiSsid: String? = null,
        /**
         * False when connected to Wi-Fi but Android redacted/didn't return the SSID (e.g. missing
         * permission). Negated Wi-Fi conditions return false in that unknown state rather than
         * falsely triggering "not on Wi-Fi X".
         */
        val wifiSsidKnown: Boolean = true,
        val btConnected: Boolean = false,
        val btDeviceName: String? = null,
        val btDeviceAddress: String? = null,
        val isCharging: Boolean = false,
        val batteryPercent: Int? = null,
    )

    fun matchesCondition(cond: RoutineCondition, ctx: EvalContext): Boolean {
        val raw: Boolean = when (cond) {
            is RoutineCondition.Time -> ctx.inTimeWindow(cond)
            is RoutineCondition.Place -> ctx.isInsidePlace(cond)
            is RoutineCondition.Wifi -> {
                if (cond.negated && ctx.wifiConnected && !ctx.wifiSsidKnown) {
                    return false
                }
                ctx.wifiConnected && ssidMatches(ctx.wifiSsid, cond.ssid)
            }
            is RoutineCondition.Bluetooth -> {
                ctx.btConnected && bluetoothMatches(
                    configuredName = cond.deviceName,
                    configuredAddress = cond.deviceAddress,
                    currentName = ctx.btDeviceName,
                    currentAddress = ctx.btDeviceAddress,
                )
            }
            is RoutineCondition.Charging -> ctx.isCharging
            is RoutineCondition.BatteryBelow -> {
                val pct = ctx.batteryPercent ?: return false
                pct < cond.percent
            }
        }
        return if (cond.negated) !raw else raw
    }

    fun matches(spec: RoutineSpec, ctx: EvalContext): Boolean {
        if (spec.conditions.isEmpty()) return false
        if (spec.legacyTimeFilter) {
            val timeConds = spec.conditions.filterIsInstance<RoutineCondition.Time>()
            if (timeConds.isNotEmpty() && timeConds.any { !matchesCondition(it, ctx) }) {
                return false
            }
            val others = spec.conditions.filterNot { it is RoutineCondition.Time }
            if (others.isEmpty()) return true
            return if (spec.matchAny) {
                others.any { matchesCondition(it, ctx) }
            } else {
                others.all { matchesCondition(it, ctx) }
            }
        }
        return if (spec.matchAny) {
            spec.conditions.any { matchesCondition(it, ctx) }
        } else {
            spec.conditions.all { matchesCondition(it, ctx) }
        }
    }

    fun isCooldownActive(spec: RoutineSpec, lastRunMs: Long, nowMs: Long): Boolean {
        if (spec.cooldownMinutes <= 0 || lastRunMs <= 0L) return false
        val elapsed = nowMs - lastRunMs
        // Clock moved backwards below lastRunMs -> don't trap the routine forever.
        if (elapsed < 0L) return false
        return elapsed < spec.cooldownMinutes * 60_000L
    }

    fun affectsProtection(spec: RoutineSpec): Boolean =
        spec.startSteps.any { it is RoutineStep.SetProtection || it is RoutineStep.SwitchProfile } ||
            (spec.endMode == RoutineEndMode.RUN_STEPS &&
                spec.endSteps.any { it is RoutineStep.SetProtection || it is RoutineStep.SwitchProfile })

    fun referencedProfiles(spec: RoutineSpec): Set<String> = buildSet {
        fun collect(steps: List<RoutineStep>) {
            for (step in steps) {
                when (step) {
                    is RoutineStep.SetProtection -> step.profile?.takeIf { it.isNotBlank() }?.let(::add)
                    is RoutineStep.SwitchProfile -> step.profile.takeIf { it.isNotBlank() }?.let(::add)
                    else -> Unit
                }
            }
        }
        collect(spec.startSteps)
        collect(spec.endSteps)
    }

    fun hasWifiCondition(spec: RoutineSpec): Boolean =
        spec.conditions.any { it is RoutineCondition.Wifi }

    fun hasBluetoothCondition(spec: RoutineSpec): Boolean =
        spec.conditions.any { it is RoutineCondition.Bluetooth }

    fun hasPlaceCondition(spec: RoutineSpec): Boolean =
        spec.conditions.any { it is RoutineCondition.Place }

    fun hasTimeCondition(spec: RoutineSpec): Boolean =
        spec.conditions.any { it is RoutineCondition.Time }

    fun hasPowerOrBatteryCondition(spec: RoutineSpec): Boolean =
        spec.conditions.any { it is RoutineCondition.Charging || it is RoutineCondition.BatteryBelow }

    fun hasPhoneModeStep(spec: RoutineSpec): Boolean =
        spec.startSteps.any { it is RoutineStep.SetPhoneMode } ||
            (spec.endMode == RoutineEndMode.RUN_STEPS && spec.endSteps.any { it is RoutineStep.SetPhoneMode })

    fun hasNotifyStep(spec: RoutineSpec): Boolean =
        spec.startSteps.any { it is RoutineStep.Notify } ||
            (spec.endMode == RoutineEndMode.RUN_STEPS && spec.endSteps.any { it is RoutineStep.Notify })

    fun renameProfile(spec: RoutineSpec, oldProfile: String, newProfile: String): RoutineSpec {
        fun mapSteps(steps: List<RoutineStep>): List<RoutineStep> = steps.map { step ->
            when (step) {
                is RoutineStep.SetProtection ->
                    if (step.profile == oldProfile) step.copy(profile = newProfile) else step
                is RoutineStep.SwitchProfile ->
                    if (step.profile == oldProfile) step.copy(profile = newProfile) else step
                else -> step
            }
        }
        return spec.copy(
            startSteps = mapSteps(spec.startSteps),
            endSteps = mapSteps(spec.endSteps),
        )
    }

    /** Duration of a time window in minutes (handles overnight wrap). */
    fun windowDurationMinutes(startMinutes: Int, endMinutes: Int): Int {
        if (startMinutes == 0 && endMinutes >= LAST_MINUTE) return 24 * 60
        if (endMinutes == startMinutes) return 0
        return if (endMinutes > startMinutes) endMinutes - startMinutes else (24 * 60 - startMinutes) + endMinutes
    }

    fun isOvernightWindow(startMinutes: Int, endMinutes: Int): Boolean =
        !(startMinutes == 0 && endMinutes >= LAST_MINUTE) && endMinutes < startMinutes

    fun ssidMatches(currentSsid: String?, targetSsid: String?): Boolean {
        val cur = currentSsid?.trim()?.removePrefix("\"")?.removeSuffix("\"")?.takeIf { it.isNotBlank() } ?: return false
        val tgt = targetSsid?.trim()?.removePrefix("\"")?.removeSuffix("\"")?.takeIf { it.isNotBlank() } ?: return false
        return cur.equals(tgt, ignoreCase = true)
    }

    fun bluetoothMatches(
        configuredName: String?,
        configuredAddress: String?,
        currentName: String?,
        currentAddress: String?,
    ): Boolean {
        val cfgAddr = normalizeBtAddress(configuredAddress)
        val cfgName = configuredName?.trim().orEmpty()
        val cfgNameAsAddr = normalizeBtAddress(cfgName)
        val curAddr = normalizeBtAddress(currentAddress)
        val curName = currentName?.trim().orEmpty()
        return when {
            cfgAddr.isNotEmpty() && curAddr.isNotEmpty() -> cfgAddr == curAddr
            cfgNameAsAddr.isNotEmpty() && curAddr.isNotEmpty() -> cfgNameAsAddr == curAddr
            cfgName.isNotEmpty() && curName.isNotEmpty() -> cfgName.equals(curName, ignoreCase = true)
            else -> false
        }
    }

    private fun normalizeBtAddress(value: String?): String =
        value
            ?.trim()
            ?.takeIf { it.matches(Regex("""(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}""")) }
            ?.uppercase()
            .orEmpty()
}
