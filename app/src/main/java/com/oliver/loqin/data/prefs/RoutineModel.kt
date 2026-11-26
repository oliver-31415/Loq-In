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

import org.json.JSONArray
import org.json.JSONObject

/**
 * Data model for v2 routines: multiple conditions (with negation and All/Any across all condition
 * types, including time), ordered start steps (including Wait, Do nothing, Notify, Phone modes,
 * Switch profile, Protection on/off), configurable end behaviour (Undo / Run steps / Do nothing),
 * and cooldown.
 *
 * IMPORTANT: Never use `"enabled"` as a JSON property name anywhere inside [RoutineSpecJson],
 * because `LocalBackupPayload.forceDisableAllSchedules()` rewrites `"enabled":true` on the raw
 * schedules JSON string.
 */
sealed class RoutineCondition {
    abstract val id: String
    abstract val negated: Boolean

    data class Time(
        override val id: String,
        val daysMask: Int,
        val startMinutes: Int,
        val endMinutes: Int,
        override val negated: Boolean = false,
    ) : RoutineCondition()

    data class Place(
        override val id: String,
        val label: String?,
        val lat: Double,
        val lng: Double,
        val radiusMeters: Int = 250,
        override val negated: Boolean = false,
    ) : RoutineCondition()

    data class Wifi(
        override val id: String,
        val ssid: String,
        override val negated: Boolean = false,
    ) : RoutineCondition()

    data class Bluetooth(
        override val id: String,
        val deviceName: String?,
        val deviceAddress: String?,
        override val negated: Boolean = false,
    ) : RoutineCondition()

    data class Charging(
        override val id: String,
        override val negated: Boolean = false,
    ) : RoutineCondition()

    data class BatteryBelow(
        override val id: String,
        val percent: Int,
        override val negated: Boolean = false,
    ) : RoutineCondition()
}

sealed class RoutineStep {
    data class SetProtection(
        val turnOn: Boolean,
        val profile: String? = null,
    ) : RoutineStep()

    data class SwitchProfile(
        val profile: String,
    ) : RoutineStep()

    data class SetPhoneMode(
        val mode: PhoneMode,
        val turnOn: Boolean,
    ) : RoutineStep()

    data class Wait(
        val minutes: Int,
    ) : RoutineStep()

    data object DoNothing : RoutineStep()

    data class Notify(
        val message: String,
    ) : RoutineStep()
}

enum class RoutineEndMode {
    UNDO,
    RUN_STEPS,
    DO_NOTHING,
}

data class RoutineSpec(
    val version: Int = CURRENT_VERSION,
    val matchAny: Boolean = false,
    /**
     * Legacy v1 routines (saved before [RoutineSpec] existed) treated a time window as an outer
     * filter rather than an input to the All/Any gate. Kept true for automatic migration so
     * untouched legacy routines behave identically; v2 routines set this false so time joins the
     * All/Any gate like every other condition.
     */
    val legacyTimeFilter: Boolean = false,
    val conditions: List<RoutineCondition> = emptyList(),
    val startSteps: List<RoutineStep> = emptyList(),
    val endMode: RoutineEndMode = RoutineEndMode.UNDO,
    val endSteps: List<RoutineStep> = emptyList(),
    val cooldownMinutes: Int = 0,
) {
    companion object {
        const val LEGACY_VERSION = 1
        const val CURRENT_VERSION = 2
    }
}

enum class RoutinePhase {
    IDLE,
    RUNNING_START,
    RUNNING_END,
}

/** Records only what a routine's start steps actually changed, so Undo reverses nothing more. */
data class RoutineUndoSnapshot(
    val changedProtection: Boolean = false,
    val previousEnabled: Boolean? = null,
    val changedProfile: Boolean = false,
    val previousProfile: String? = null,
    val modesTurnedOn: Set<PhoneMode> = emptySet(),
    val modesTurnedOff: Set<PhoneMode> = emptySet(),
) {
    val isEmpty: Boolean
        get() = !changedProtection && !changedProfile && modesTurnedOn.isEmpty() && modesTurnedOff.isEmpty()
}

/**
 * Persisted runtime execution cursor for one routine. Survives process death and reboot so Wait
 * steps resume cleanly via AlarmManager and partial-run Undo knows what already ran.
 */
data class RoutineExecutionState(
    val phase: RoutinePhase = RoutinePhase.IDLE,
    val nextStepIndex: Int = 0,
    val waitUntilMs: Long = 0L,
    val active: Boolean = false,
    val startedAtMs: Long = 0L,
    val undo: RoutineUndoSnapshot = RoutineUndoSnapshot(),
    val lastRunMs: Long = 0L,
    val lastRunWasManual: Boolean = false,
) {
    val isWaiting: Boolean
        get() = phase != RoutinePhase.IDLE && waitUntilMs > 0L
}

object RoutineSpecJson {

    fun toJson(spec: RoutineSpec): JSONObject = JSONObject().apply {
        put("version", spec.version)
        put("matchAny", spec.matchAny)
        if (spec.legacyTimeFilter) put("legacyTimeFilter", true)
        put("conditions", JSONArray().apply { spec.conditions.forEach { put(conditionToJson(it)) } })
        put("startSteps", JSONArray().apply { spec.startSteps.forEach { put(stepToJson(it)) } })
        put("endMode", spec.endMode.name)
        if (spec.endSteps.isNotEmpty()) {
            put("endSteps", JSONArray().apply { spec.endSteps.forEach { put(stepToJson(it)) } })
        }
        if (spec.cooldownMinutes > 0) {
            put("cooldownMinutes", spec.cooldownMinutes)
        }
    }

    fun fromJson(o: JSONObject?): RoutineSpec? {
        if (o == null) return null
        val version = o.optInt("version", RoutineSpec.CURRENT_VERSION)
        val matchAny = o.optBoolean("matchAny", false)
        val legacyTimeFilter = o.optBoolean("legacyTimeFilter", false)
        val conditions = parseConditions(o.optJSONArray("conditions"))
        val startSteps = parseSteps(o.optJSONArray("startSteps"))
        val endMode = runCatching {
            RoutineEndMode.valueOf(o.optString("endMode", RoutineEndMode.UNDO.name))
        }.getOrDefault(RoutineEndMode.UNDO)
        val endSteps = parseSteps(o.optJSONArray("endSteps"))
        val cooldownMinutes = o.optInt("cooldownMinutes", 0).coerceAtLeast(0)
        return RoutineSpec(
            version = version,
            matchAny = matchAny,
            legacyTimeFilter = legacyTimeFilter,
            conditions = conditions,
            startSteps = startSteps,
            endMode = endMode,
            endSteps = endSteps,
            cooldownMinutes = cooldownMinutes,
        )
    }

    private fun conditionToJson(c: RoutineCondition): JSONObject = JSONObject().apply {
        put("id", c.id)
        if (c.negated) put("negated", true)
        when (c) {
            is RoutineCondition.Time -> {
                put("type", "time")
                put("daysMask", c.daysMask)
                put("startMinutes", c.startMinutes)
                put("endMinutes", c.endMinutes)
            }
            is RoutineCondition.Place -> {
                put("type", "place")
                put("label", c.label ?: "")
                put("lat", c.lat)
                put("lng", c.lng)
                put("radiusMeters", c.radiusMeters)
            }
            is RoutineCondition.Wifi -> {
                put("type", "wifi")
                put("ssid", c.ssid)
            }
            is RoutineCondition.Bluetooth -> {
                put("type", "bluetooth")
                put("deviceName", c.deviceName ?: "")
                put("deviceAddress", c.deviceAddress ?: "")
            }
            is RoutineCondition.Charging -> {
                put("type", "charging")
            }
            is RoutineCondition.BatteryBelow -> {
                put("type", "battery_below")
                put("percent", c.percent)
            }
        }
    }

    private fun parseConditions(arr: JSONArray?): List<RoutineCondition> {
        if (arr == null) return emptyList()
        val out = ArrayList<RoutineCondition>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").ifBlank { "c$i" }
            val negated = o.optBoolean("negated", false)
            val cond: RoutineCondition? = when (o.optString("type")) {
                "time" -> RoutineCondition.Time(
                    id = id,
                    daysMask = o.optInt("daysMask", RoutineLogic.ALL_DAYS_MASK),
                    startMinutes = o.optInt("startMinutes", 0).coerceIn(0, 1439),
                    endMinutes = o.optInt("endMinutes", RoutineLogic.LAST_MINUTE).coerceIn(0, 1439),
                    negated = negated,
                )
                "place" -> {
                    val lat = o.optDouble("lat", Double.NaN)
                    val lng = o.optDouble("lng", Double.NaN)
                    if (lat.isNaN() || lng.isNaN()) null
                    else RoutineCondition.Place(
                        id = id,
                        label = o.optString("label").ifBlank { null },
                        lat = lat,
                        lng = lng,
                        radiusMeters = o.optInt("radiusMeters", 250).coerceIn(50, 1000),
                        negated = negated,
                    )
                }
                "wifi" -> {
                    val ssid = o.optString("ssid").trim()
                    if (ssid.isEmpty()) null else RoutineCondition.Wifi(id = id, ssid = ssid, negated = negated)
                }
                "bluetooth" -> {
                    val name = o.optString("deviceName").ifBlank { null }
                    val addr = o.optString("deviceAddress").ifBlank { null }
                    if (name == null && addr == null) null
                    else RoutineCondition.Bluetooth(id = id, deviceName = name, deviceAddress = addr, negated = negated)
                }
                "charging" -> RoutineCondition.Charging(id = id, negated = negated)
                "battery_below" -> RoutineCondition.BatteryBelow(
                    id = id,
                    percent = o.optInt("percent", 20).coerceIn(1, 100),
                    negated = negated,
                )
                else -> null
            }
            if (cond != null) out += cond
        }
        return out
    }

    private fun stepToJson(step: RoutineStep): JSONObject = JSONObject().apply {
        when (step) {
            is RoutineStep.SetProtection -> {
                put("type", "set_protection")
                put("turnOn", step.turnOn)
                if (!step.profile.isNullOrBlank()) put("profile", step.profile)
            }
            is RoutineStep.SwitchProfile -> {
                put("type", "switch_profile")
                put("profile", step.profile)
            }
            is RoutineStep.SetPhoneMode -> {
                put("type", "set_phone_mode")
                put("mode", step.mode.key)
                put("turnOn", step.turnOn)
            }
            is RoutineStep.Wait -> {
                put("type", "wait")
                put("minutes", step.minutes)
            }
            RoutineStep.DoNothing -> {
                put("type", "do_nothing")
            }
            is RoutineStep.Notify -> {
                put("type", "notify")
                put("message", step.message)
            }
        }
    }

    private fun parseSteps(arr: JSONArray?): List<RoutineStep> {
        if (arr == null) return emptyList()
        val out = ArrayList<RoutineStep>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val step: RoutineStep? = when (o.optString("type")) {
                "set_protection" -> RoutineStep.SetProtection(
                    turnOn = o.optBoolean("turnOn", true),
                    profile = o.optString("profile").ifBlank { null },
                )
                "switch_profile" -> {
                    val prof = o.optString("profile").trim()
                    if (prof.isEmpty()) null else RoutineStep.SwitchProfile(profile = prof)
                }
                "set_phone_mode" -> {
                    val mode = PhoneMode.fromKey(o.optString("mode"))
                    if (mode == null) null else RoutineStep.SetPhoneMode(mode = mode, turnOn = o.optBoolean("turnOn", true))
                }
                "wait" -> RoutineStep.Wait(minutes = o.optInt("minutes", 1).coerceIn(1, 1440))
                "do_nothing" -> RoutineStep.DoNothing
                "notify" -> RoutineStep.Notify(message = o.optString("message").trim())
                else -> null
            }
            if (step != null) out += step
        }
        return out
    }

    fun execStateToJson(state: RoutineExecutionState): String = JSONObject().apply {
        put("phase", state.phase.name)
        put("nextStepIndex", state.nextStepIndex)
        put("waitUntilMs", state.waitUntilMs)
        put("active", state.active)
        put("startedAtMs", state.startedAtMs)
        put("lastRunMs", state.lastRunMs)
        if (state.lastRunWasManual) put("lastRunWasManual", true)
        if (!state.undo.isEmpty) {
            put("undo", JSONObject().apply {
                if (state.undo.changedProtection) put("changedProtection", true)
                state.undo.previousEnabled?.let { put("previousEnabled", it) }
                if (state.undo.changedProfile) put("changedProfile", true)
                state.undo.previousProfile?.let { put("previousProfile", it) }
                if (state.undo.modesTurnedOn.isNotEmpty()) {
                    put("modesTurnedOn", PhoneMode.toJson(state.undo.modesTurnedOn))
                }
                if (state.undo.modesTurnedOff.isNotEmpty()) {
                    put("modesTurnedOff", PhoneMode.toJson(state.undo.modesTurnedOff))
                }
            })
        }
    }.toString()

    fun execStateFromJson(raw: String?): RoutineExecutionState {
        if (raw.isNullOrBlank()) return RoutineExecutionState()
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return RoutineExecutionState()
        val phase = runCatching {
            RoutinePhase.valueOf(o.optString("phase", RoutinePhase.IDLE.name))
        }.getOrDefault(RoutinePhase.IDLE)
        val undoObj = o.optJSONObject("undo")
        val undo = if (undoObj == null) {
            RoutineUndoSnapshot()
        } else {
            RoutineUndoSnapshot(
                changedProtection = undoObj.optBoolean("changedProtection", false),
                previousEnabled = if (undoObj.has("previousEnabled")) undoObj.optBoolean("previousEnabled") else null,
                changedProfile = undoObj.optBoolean("changedProfile", false),
                previousProfile = undoObj.optString("previousProfile").ifBlank { null },
                modesTurnedOn = PhoneMode.fromJson(undoObj.optJSONArray("modesTurnedOn")),
                modesTurnedOff = PhoneMode.fromJson(undoObj.optJSONArray("modesTurnedOff")),
            )
        }
        return RoutineExecutionState(
            phase = phase,
            nextStepIndex = o.optInt("nextStepIndex", 0).coerceAtLeast(0),
            waitUntilMs = o.optLong("waitUntilMs", 0L).coerceAtLeast(0L),
            active = o.optBoolean("active", false),
            startedAtMs = o.optLong("startedAtMs", 0L).coerceAtLeast(0L),
            undo = undo,
            lastRunMs = o.optLong("lastRunMs", 0L).coerceAtLeast(0L),
            lastRunWasManual = o.optBoolean("lastRunWasManual", false),
        )
    }
}
