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
import com.oliver.loqin.util.getIntCompat
import com.oliver.loqin.util.getLongCompat

/**
 * Runtime helper for schedule behavior:
 * - tracks whether LoqIn was enabled by a schedule (used for disable-on-exit)
 * - tracks whether LoqIn was disabled by a schedule (used for enable-on-exit)
 * - tracks whether an ENABLE_AND_DISABLE/DISABLE_AND_ENABLE schedule was active
 * - stores "last fired token" per schedule id (debounce for single-time/connection one-shot actions)
 */
object ScheduleRuntimeStore {

    private const val PREFS = "loqin_schedule_runtime"

    private const val KEY_ENABLED_BY_SCHEDULE = "enabled_by_schedule"
    private const val KEY_DISABLED_BY_SCHEDULE = "disabled_by_schedule"

    private const val KEY_HAD_ENABLE_AND_DISABLE = "had_enable_and_disable"
    private const val KEY_HAD_DISABLE_AND_ENABLE = "had_disable_and_enable"

    // When the user manually changes the enabled state while a RANGE schedule is active, we mark a manual override so schedules won't immediately re-assert their state.
    // The override is cleared automatically once no schedule matches anymore.
    private const val KEY_MANUAL_OVERRIDE_ACTIVE = "manual_override_active"
    private const val KEY_MANUAL_OVERRIDE_SCHEDULE_ID = "manual_override_schedule_id"
    private const val KEY_ACTIVE_RANGE_SCHEDULE_ID = "active_range_schedule_id"
    private const val KEY_MANUAL_SCHEDULE_PAUSE_ACTIVE = "manual_schedule_pause_active"
    private const val KEY_MANUAL_SCHEDULE_PAUSE_SCHEDULE_ID = "manual_schedule_pause_schedule_id"
    private const val KEY_LAST_TICK_MS = "last_tick_ms"
    private const val KEY_LAST_EXECUTION_MS = "last_execution_ms"
    private const val KEY_LAST_DISABLE_BLOCKED_NFC_MS = "last_disable_blocked_nfc_ms"

    private const val KEY_LAST_FIRED_PREFIX = "last_fired_" // + scheduleId -> token
    private const val KEY_LAST_CONN_ACTIVE_PREFIX = "last_conn_active_" // + scheduleId -> ms of last active Wi-Fi/BT evaluation
    private const val KEY_CONN_ACTIVE_SINCE_PREFIX = "conn_active_since_" // + scheduleId -> ms this continuous active period began
    private const val KEY_MANUAL_DISABLE_MS = "manual_disable_ms" // last manual turn-off wall time
    private const val KEY_LAST_LOCATION_TRANSITION_PREFIX = "last_location_transition_" // + scheduleId + _enter/_exit -> ms
    private const val KEY_LOCATION_ARMED_PREFIX = "location_armed_" // + scheduleId -> bool

    fun wasEnabledBySchedule(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_ENABLED_BY_SCHEDULE, false)
    }

    fun setEnabledBySchedule(ctx: Context, value: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putBoolean(KEY_ENABLED_BY_SCHEDULE, value) }
    }

    fun wasDisabledBySchedule(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_DISABLED_BY_SCHEDULE, false)
    }

    fun setDisabledBySchedule(ctx: Context, value: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putBoolean(KEY_DISABLED_BY_SCHEDULE, value) }
    }

    fun hadEnableAndDisable(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_HAD_ENABLE_AND_DISABLE, false)
    }

    fun setHadEnableAndDisable(ctx: Context, value: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putBoolean(KEY_HAD_ENABLE_AND_DISABLE, value) }
    }

    fun hadDisableAndEnable(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_HAD_DISABLE_AND_ENABLE, false)
    }

    fun setHadDisableAndEnable(ctx: Context, value: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putBoolean(KEY_HAD_DISABLE_AND_ENABLE, value) }
    }

    fun isManualOverrideActive(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_MANUAL_OVERRIDE_ACTIVE, false)
    }

    fun setManualOverrideActive(ctx: Context, value: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putBoolean(KEY_MANUAL_OVERRIDE_ACTIVE, value) }
    }

    fun getManualOverrideScheduleId(ctx: Context): Int {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getIntCompat(KEY_MANUAL_OVERRIDE_SCHEDULE_ID, -1)
    }

    fun setManualOverrideScheduleId(ctx: Context, scheduleId: Int) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putInt(KEY_MANUAL_OVERRIDE_SCHEDULE_ID, scheduleId) }
    }

    fun clearManualOverrideScheduleId(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { remove(KEY_MANUAL_OVERRIDE_SCHEDULE_ID) }
    }

    fun getActiveRangeScheduleId(ctx: Context): Int {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getIntCompat(KEY_ACTIVE_RANGE_SCHEDULE_ID, -1)
    }

    fun setActiveRangeScheduleId(ctx: Context, scheduleId: Int) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putInt(KEY_ACTIVE_RANGE_SCHEDULE_ID, scheduleId) }
    }

    fun clearActiveRangeScheduleId(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { remove(KEY_ACTIVE_RANGE_SCHEDULE_ID) }
    }

    fun isManualSchedulePauseActive(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_MANUAL_SCHEDULE_PAUSE_ACTIVE, false)
    }

    fun getManualSchedulePauseScheduleId(ctx: Context): Int {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getIntCompat(KEY_MANUAL_SCHEDULE_PAUSE_SCHEDULE_ID, -1)
    }

    fun isManualSchedulePausedFor(ctx: Context, scheduleId: Int): Boolean {
        return isManualSchedulePauseActive(ctx) && getManualSchedulePauseScheduleId(ctx) == scheduleId
    }

    fun setManualSchedulePauseActive(ctx: Context, value: Boolean, scheduleId: Int = -1) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit {
            if (value && scheduleId > 0) {
                putBoolean(KEY_MANUAL_SCHEDULE_PAUSE_ACTIVE, true)
                putInt(KEY_MANUAL_SCHEDULE_PAUSE_SCHEDULE_ID, scheduleId)
            } else {
                remove(KEY_MANUAL_SCHEDULE_PAUSE_ACTIVE)
                remove(KEY_MANUAL_SCHEDULE_PAUSE_SCHEDULE_ID)
            }
        }
    }

    fun getLastFiredToken(ctx: Context, scheduleId: Int): String? {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getString(KEY_LAST_FIRED_PREFIX + scheduleId, null)?.takeIf { it.isNotBlank() }
    }

    fun setLastFiredToken(ctx: Context, scheduleId: Int, token: String) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putString(KEY_LAST_FIRED_PREFIX + scheduleId, token) }
    }

    fun clearLastFiredToken(ctx: Context, scheduleId: Int) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { remove(KEY_LAST_FIRED_PREFIX + scheduleId) }
    }

    fun getLastConnActiveMs(ctx: Context, scheduleId: Int): Long {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getLongCompat(KEY_LAST_CONN_ACTIVE_PREFIX + scheduleId, 0L)
    }

    fun setLastConnActiveMs(ctx: Context, scheduleId: Int, value: Long) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putLong(KEY_LAST_CONN_ACTIVE_PREFIX + scheduleId, value) }
    }

    fun getConnActiveSinceMs(ctx: Context, scheduleId: Int): Long {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getLongCompat(KEY_CONN_ACTIVE_SINCE_PREFIX + scheduleId, 0L)
    }

    fun setConnActiveSinceMs(ctx: Context, scheduleId: Int, value: Long) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putLong(KEY_CONN_ACTIVE_SINCE_PREFIX + scheduleId, value) }
    }

    fun getManualDisableMs(ctx: Context): Long {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getLongCompat(KEY_MANUAL_DISABLE_MS, 0L)
    }

    fun setManualDisableMs(ctx: Context, value: Long) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putLong(KEY_MANUAL_DISABLE_MS, value) }
    }

    fun markTickNow(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putLong(KEY_LAST_TICK_MS, System.currentTimeMillis()) }
    }

    fun getLastTickMs(ctx: Context): Long {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getLongCompat(KEY_LAST_TICK_MS, 0L)
    }

    fun markExecutedNow(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putLong(KEY_LAST_EXECUTION_MS, System.currentTimeMillis()) }
    }

    fun getLastExecutionMs(ctx: Context): Long {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getLongCompat(KEY_LAST_EXECUTION_MS, 0L)
    }

    fun markDisableBlockedByNfc(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putLong(KEY_LAST_DISABLE_BLOCKED_NFC_MS, System.currentTimeMillis()) }
    }

    fun getLastDisableBlockedByNfcMs(ctx: Context): Long {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getLongCompat(KEY_LAST_DISABLE_BLOCKED_NFC_MS, 0L)
    }

    fun clearDisableBlockedByNfc(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { remove(KEY_LAST_DISABLE_BLOCKED_NFC_MS) }
    }

    fun getLastLocationTransitionMs(ctx: Context, scheduleId: Int, transitionKey: String): Long {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getLongCompat(KEY_LAST_LOCATION_TRANSITION_PREFIX + scheduleId + "_" + transitionKey, 0L)
    }

    fun setLastLocationTransitionMs(ctx: Context, scheduleId: Int, transitionKey: String, value: Long) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit { putLong(KEY_LAST_LOCATION_TRANSITION_PREFIX + scheduleId + "_" + transitionKey, value) }
    }

    fun isLocationArmed(ctx: Context, scheduleId: Int): Boolean {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_LOCATION_ARMED_PREFIX + scheduleId, false)
    }

    fun setLocationArmed(ctx: Context, scheduleId: Int, armed: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit {
            if (armed) putBoolean(KEY_LOCATION_ARMED_PREFIX + scheduleId, true)
            else remove(KEY_LOCATION_ARMED_PREFIX + scheduleId)
        }
    }

    // Routines: whether the phone was last seen inside the routine's place (geofence state), and
    // whether the routine's conditions matched on the last evaluation.
    private const val KEY_PLACE_INSIDE_PREFIX = "routine_place_inside_" // + scheduleId -> bool
    private const val KEY_ROUTINE_MATCHING_PREFIX = "routine_matching_" // + scheduleId -> bool

    fun isPlaceInside(ctx: Context, scheduleId: Int): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PLACE_INSIDE_PREFIX + scheduleId, false)

    fun setPlaceInside(ctx: Context, scheduleId: Int, inside: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            if (inside) putBoolean(KEY_PLACE_INSIDE_PREFIX + scheduleId, true)
            else remove(KEY_PLACE_INSIDE_PREFIX + scheduleId)
        }
    }

    fun isRoutineMatching(ctx: Context, scheduleId: Int): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ROUTINE_MATCHING_PREFIX + scheduleId, false)

    fun setRoutineMatching(ctx: Context, scheduleId: Int, matching: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_ROUTINE_MATCHING_PREFIX + scheduleId, false) == matching) return
        sp.edit {
            if (matching) putBoolean(KEY_ROUTINE_MATCHING_PREFIX + scheduleId, true)
            else remove(KEY_ROUTINE_MATCHING_PREFIX + scheduleId)
        }
    }

    private const val KEY_CONN_ARMED_PREFIX = "conn_armed_"

    fun isConnArmed(ctx: Context, scheduleId: Int): Boolean {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_CONN_ARMED_PREFIX + scheduleId, false)
    }

    fun setConnArmed(ctx: Context, scheduleId: Int, armed: Boolean) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit {
            if (armed) putBoolean(KEY_CONN_ARMED_PREFIX + scheduleId, true)
            else remove(KEY_CONN_ARMED_PREFIX + scheduleId)
        }
    }

    /**
     * After schedule [editedScheduleId] is edited or toggled: forget which one-shot schedules
     * already fired so the new settings apply now. A manual "off" during a running window is kept
     * unless that window's own schedule was edited: editing an unrelated schedule must not turn
     * protection back on, while editing the running one brings it back into effect. Which window
     * turned Loq In on or off is always kept, so the window can still end what it started.
     */
    fun onScheduleEdited(ctx: Context, editedScheduleId: Int?) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val firedKeys = sp.all.keys.filter { it.startsWith(KEY_LAST_FIRED_PREFIX) }
        val manualOffActive = sp.getBoolean(KEY_MANUAL_OVERRIDE_ACTIVE, false) ||
            sp.getBoolean(KEY_MANUAL_SCHEDULE_PAUSE_ACTIVE, false)
        val manualOffOwner = sp.getIntCompat(KEY_MANUAL_SCHEDULE_PAUSE_SCHEDULE_ID, -1).takeIf { it >= 0 }
            ?: sp.getIntCompat(KEY_MANUAL_OVERRIDE_SCHEDULE_ID, -1).takeIf { it >= 0 }
            ?: sp.getIntCompat(KEY_ACTIVE_RANGE_SCHEDULE_ID, -1).takeIf { it >= 0 }
        val clearManualOff = manualOffActive && editedScheduleId != null && editedScheduleId == manualOffOwner
        if (firedKeys.isEmpty() && !clearManualOff) return
        sp.edit {
            for (k in firedKeys) remove(k)
            if (clearManualOff) {
                putBoolean(KEY_MANUAL_OVERRIDE_ACTIVE, false)
                remove(KEY_MANUAL_OVERRIDE_SCHEDULE_ID)
                remove(KEY_MANUAL_SCHEDULE_PAUSE_ACTIVE)
                remove(KEY_MANUAL_SCHEDULE_PAUSE_SCHEDULE_ID)
                remove(KEY_MANUAL_DISABLE_MS)
            }
        }
    }

}
