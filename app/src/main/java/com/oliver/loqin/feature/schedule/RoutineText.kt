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

package com.oliver.loqin.feature.schedule

import android.content.Context
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.RoutineLogic
import com.oliver.loqin.data.prefs.RoutineLogic.Condition
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.data.prefs.ScheduleStore.Days
import com.oliver.loqin.util.TimeFormatPrefs
import java.util.Locale

/** Short text for routines: one line per condition, and a one-line summary for the list. */
object RoutineText {

    private const val WEEKDAYS = 31
    private const val WEEKEND = 96

    fun days(ctx: Context, mask: Int): String = when (mask and RoutineLogic.ALL_DAYS_MASK) {
        RoutineLogic.ALL_DAYS_MASK -> ctx.getString(R.string.schedules_group_all)
        WEEKDAYS -> ctx.getString(R.string.schedules_group_weekdays)
        WEEKEND -> ctx.getString(R.string.schedules_group_weekend)
        else -> listOf(
            Days.MON to R.string.day_short_mon,
            Days.TUE to R.string.day_short_tue,
            Days.WED to R.string.day_short_wed,
            Days.THU to R.string.day_short_thu,
            Days.FRI to R.string.day_short_fri,
            Days.SAT to R.string.day_short_sat,
            Days.SUN to R.string.day_short_sun,
        ).filter { (bit, _) -> mask and bit != 0 }.joinToString(" ") { (_, res) -> ctx.getString(res) }
    }

    fun timeWindow(ctx: Context, mask: Int, start: Int, end: Int): String =
        days(ctx, mask) + " · " + ctx.getString(
            R.string.schedules_time_range_fmt,
            TimeFormatPrefs.formatMinutesOfDay(ctx, start),
            TimeFormatPrefs.formatMinutesOfDay(ctx, end),
        )

    fun placeName(s: ScheduleStore.Schedule): String =
        s.locationLabel?.takeIf { it.isNotBlank() }
            ?: String.format(Locale.US, "%.4f, %.4f", s.locationLat ?: 0.0, s.locationLng ?: 0.0)

    fun condition(ctx: Context, s: ScheduleStore.Schedule, c: Condition): String = when (c) {
        Condition.TIME -> timeWindow(ctx, s.daysMask, s.startMinutes, s.endMinutes)
        Condition.PLACE -> ctx.getString(
            if (s.placeAway) R.string.routine_place_away_fmt else R.string.routine_place_at_fmt,
            placeName(s),
        )
        Condition.WIFI -> ctx.getString(R.string.schedules_conn_wifi_fmt, s.wifiSsid.orEmpty())
        Condition.BLUETOOTH -> ctx.getString(R.string.schedules_conn_bt_fmt, (s.btDeviceName ?: s.btDeviceAddress).orEmpty())
    }

    /**
     * "Weekdays · 9:00–17:00 · Any of: At Home · Wi-Fi: Home +1": the time window, then the gated
     * conditions, two at most so the row never clips.
     */
    fun summary(ctx: Context, s: ScheduleStore.Schedule): String {
        val gated = RoutineLogic.gated(s)
        val shown = gated.take(2).joinToString(" · ") { condition(ctx, s, it) }
        val more = if (gated.size > 2) ctx.getString(R.string.routine_summary_more_fmt, shown, gated.size - 2) else shown
        val gate = when {
            gated.size < 2 -> more
            s.matchAny -> ctx.getString(R.string.routine_summary_any_fmt, more)
            else -> ctx.getString(R.string.routine_summary_all_fmt, more)
        }
        return listOfNotNull(
            condition(ctx, s, Condition.TIME).takeIf { s.routineTime },
            gate.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
    }
}
