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
import android.os.Build
import androidx.core.content.edit
import org.json.JSONArray

/**
 * Phone-wide modes a schedule can switch on through Android's own Do Not Disturb / Modes system,
 * and which schedule currently owns them.
 *
 * Before Android 15 only Do Not Disturb works (from Android 10); the display effects need the
 * Modes API.
 */
enum class PhoneMode(val key: String) {
    DND("dnd"),
    GRAYSCALE("grayscale"),
    DARK_THEME("dark_theme"),
    DIM_WALLPAPER("dim_wallpaper"),
    HIDE_AOD("hide_aod");

    fun isSupported(): Boolean = when (this) {
        DND -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
    }

    companion object {
        fun fromKey(key: String?): PhoneMode? = entries.firstOrNull { it.key == key }

        fun supported(): List<PhoneMode> = entries.filter { it.isSupported() }

        fun toJson(modes: Set<PhoneMode>): JSONArray = JSONArray().apply {
            for (m in entries) if (m in modes) put(m.key)
        }

        fun fromJson(arr: JSONArray?): Set<PhoneMode> {
            if (arr == null) return emptySet()
            val out = LinkedHashSet<PhoneMode>()
            for (i in 0 until arr.length()) fromKey(arr.optString(i))?.let(out::add)
            return out
        }
    }
}

object PhoneModeStore {

    private const val PREFS = "loqin_prefs_phone_modes"
    private const val KEY_OWNER_SCHEDULE_ID = "owner_schedule_id"
    private const val KEY_RULE_ID = "rule_id"
    private const val KEY_CONDITION_ID = "condition_id"
    private const val KEY_ACTIVE_MODES = "active_modes"
    private const val KEY_REASSERT_WINDOW_START = "reassert_window_start"
    private const val KEY_REASSERT_COUNT = "reassert_count"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getOwnerScheduleId(ctx: Context): Int = prefs(ctx).getInt(KEY_OWNER_SCHEDULE_ID, -1)

    fun setOwnerScheduleId(ctx: Context, scheduleId: Int) {
        if (getOwnerScheduleId(ctx) == scheduleId) return
        prefs(ctx).edit { putInt(KEY_OWNER_SCHEDULE_ID, scheduleId) }
    }

    fun clearOwner(ctx: Context) {
        if (getOwnerScheduleId(ctx) < 0) return
        prefs(ctx).edit { remove(KEY_OWNER_SCHEDULE_ID) }
    }

    fun getRuleId(ctx: Context): String? = prefs(ctx).getString(KEY_RULE_ID, null)

    fun getConditionId(ctx: Context): String? = prefs(ctx).getString(KEY_CONDITION_ID, null)

    fun setRule(ctx: Context, ruleId: String, conditionId: String) {
        prefs(ctx).edit {
            putString(KEY_RULE_ID, ruleId)
            putString(KEY_CONDITION_ID, conditionId)
        }
    }

    fun clearRule(ctx: Context) {
        prefs(ctx).edit {
            remove(KEY_RULE_ID)
            remove(KEY_CONDITION_ID)
            remove(KEY_ACTIVE_MODES)
        }
    }

    /** The modes Loq In last switched on, empty when none are on. Read by Home and the notification. */
    fun getActiveModes(ctx: Context): Set<PhoneMode> =
        runCatching { PhoneMode.fromJson(JSONArray(prefs(ctx).getString(KEY_ACTIVE_MODES, "[]"))) }
            .getOrDefault(emptySet())

    fun setActiveModes(ctx: Context, modes: Set<PhoneMode>) {
        prefs(ctx).edit { putString(KEY_ACTIVE_MODES, PhoneMode.toJson(modes).toString()) }
    }

    // Per-routine phone modes explicitly switched on by routine SetPhoneMode steps.
    private const val KEY_ROUTINE_MODES_PREFIX = "routine_modes_"

    fun getRoutineModes(ctx: Context, scheduleId: Int): Set<PhoneMode> =
        runCatching {
            PhoneMode.fromJson(JSONArray(prefs(ctx).getString(KEY_ROUTINE_MODES_PREFIX + scheduleId, "[]")))
        }.getOrDefault(emptySet())

    fun setRoutineModes(ctx: Context, scheduleId: Int, modes: Set<PhoneMode>) {
        prefs(ctx).edit {
            if (modes.isEmpty()) remove(KEY_ROUTINE_MODES_PREFIX + scheduleId)
            else putString(KEY_ROUTINE_MODES_PREFIX + scheduleId, PhoneMode.toJson(modes).toString())
        }
    }

    fun clearRoutineModes(ctx: Context, scheduleId: Int) {
        prefs(ctx).edit { remove(KEY_ROUTINE_MODES_PREFIX + scheduleId) }
    }

    fun getAllRoutineModes(ctx: Context): Map<Int, Set<PhoneMode>> {
        val out = LinkedHashMap<Int, Set<PhoneMode>>()
        for ((k, v) in prefs(ctx).all) {
            if (!k.startsWith(KEY_ROUTINE_MODES_PREFIX)) continue
            val id = k.removePrefix(KEY_ROUTINE_MODES_PREFIX).toIntOrNull() ?: continue
            val raw = v as? String ?: continue
            val modes = runCatching { PhoneMode.fromJson(JSONArray(raw)) }.getOrDefault(emptySet())
            if (modes.isNotEmpty()) out[id] = modes
        }
        return out
    }

    /**
     * Rate limit for turning a mode back on after it was switched off from outside Loq In, so a
     * device that keeps refusing never turns into a tight loop. Returns false once the budget for
     * the current minute is spent.
     */
    fun tryConsumeReassert(ctx: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val sp = prefs(ctx)
        val windowStart = sp.getLong(KEY_REASSERT_WINDOW_START, 0L)
        val inWindow = nowMs - windowStart in 0 until REASSERT_WINDOW_MS
        val count = if (inWindow) sp.getInt(KEY_REASSERT_COUNT, 0) else 0
        if (count >= MAX_REASSERTS_PER_WINDOW) return false
        sp.edit {
            if (!inWindow) putLong(KEY_REASSERT_WINDOW_START, nowMs)
            putInt(KEY_REASSERT_COUNT, count + 1)
        }
        return true
    }

    private const val REASSERT_WINDOW_MS = 60_000L
    private const val MAX_REASSERTS_PER_WINDOW = 6
}
