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
import android.text.format.DateFormat
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.RoutineCondition
import com.oliver.loqin.data.prefs.RoutineLogic
import com.oliver.loqin.data.prefs.RoutineLogic.Condition
import com.oliver.loqin.data.prefs.RoutineStep
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.data.prefs.ScheduleStore.Days
import com.oliver.loqin.util.TimeFormatPrefs
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Short, plain-English text for routines: conditions, steps, time windows, last run, and list summaries. */
object RoutineText {

    private const val WEEKDAYS = 31
    private const val WEEKEND = 96
    private const val LONG_WINDOW_MINUTES = 12 * 60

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

    /** Formats a time range, calling out overnight spans ("next day") and long (≥12h) windows. */
    fun timeRange(ctx: Context, start: Int, end: Int, showLongDuration: Boolean = true): String {
        val from = TimeFormatPrefs.formatMinutesOfDay(ctx, start)
        val to = TimeFormatPrefs.formatMinutesOfDay(ctx, end)
        val overnight = RoutineLogic.isOvernightWindow(start, end)
        val base = if (overnight) {
            ctx.getString(R.string.routine_time_next_day_fmt, from, to)
        } else {
            ctx.getString(R.string.schedules_time_range_fmt, from, to)
        }
        if (!showLongDuration) return base
        val duration = RoutineLogic.windowDurationMinutes(start, end)
        if (duration >= LONG_WINDOW_MINUTES) {
            val h = duration / 60
            val m = duration % 60
            val durStr = if (m == 0) {
                ctx.getString(R.string.routine_time_duration_hours_fmt, h)
            } else {
                ctx.getString(R.string.routine_time_duration_hm_fmt, h, m)
            }
            return "$base ($durStr)"
        }
        return base
    }

    fun timeWindow(ctx: Context, mask: Int, start: Int, end: Int, showLongDuration: Boolean = true): String =
        days(ctx, mask) + " · " + timeRange(ctx, start, end, showLongDuration)

    fun placeName(label: String?, lat: Double?, lng: Double?): String =
        label?.takeIf { it.isNotBlank() }
            ?: String.format(Locale.US, "%.4f, %.4f", lat ?: 0.0, lng ?: 0.0)

    fun placeName(s: ScheduleStore.Schedule): String =
        placeName(s.locationLabel, s.locationLat, s.locationLng)

    /** Legacy helper kept for any existing callers. */
    fun condition(ctx: Context, s: ScheduleStore.Schedule, c: Condition): String = when (c) {
        Condition.TIME -> timeWindow(ctx, s.daysMask, s.startMinutes, s.endMinutes, showLongDuration = false)
        Condition.PLACE -> ctx.getString(
            if (s.placeAway) R.string.routine_place_away_fmt else R.string.routine_place_at_fmt,
            placeName(s),
        )
        Condition.WIFI -> ctx.getString(R.string.schedules_conn_wifi_fmt, s.wifiSsid.orEmpty())
        Condition.BLUETOOTH -> ctx.getString(R.string.schedules_conn_bt_fmt, (s.btDeviceName ?: s.btDeviceAddress).orEmpty())
    }

    /** Short one-line description of a v2 [RoutineCondition] for lists and summaries. */
    fun conditionShort(ctx: Context, c: RoutineCondition): String = when (c) {
        is RoutineCondition.Time -> {
            val base = timeWindow(ctx, c.daysMask, c.startMinutes, c.endMinutes, showLongDuration = false)
            if (c.negated) ctx.getString(R.string.routine_cond_time_outside) + ": " + base else base
        }
        is RoutineCondition.Place -> ctx.getString(
            if (c.negated) R.string.routine_place_away_fmt else R.string.routine_place_at_fmt,
            placeName(c.label, c.lat, c.lng),
        )
        is RoutineCondition.Wifi -> ctx.getString(
            if (c.negated) R.string.routine_cond_wifi_not_fmt else R.string.schedules_conn_wifi_fmt,
            c.ssid,
        )
        is RoutineCondition.Bluetooth -> {
            val label = c.deviceName?.takeIf { it.isNotBlank() } ?: c.deviceAddress.orEmpty()
            ctx.getString(
                if (c.negated) R.string.routine_cond_bt_not_fmt else R.string.schedules_conn_bt_fmt,
                label,
            )
        }
        is RoutineCondition.Charging -> ctx.getString(
            if (c.negated) R.string.routine_cond_charging_no else R.string.routine_cond_charging_yes
        )
        is RoutineCondition.BatteryBelow -> ctx.getString(
            if (c.negated) R.string.routine_cond_battery_at_least_fmt else R.string.routine_cond_battery_below_fmt,
            c.percent,
        )
    }

    /** Editor row title (value) for a [RoutineCondition]. */
    fun conditionTitle(ctx: Context, c: RoutineCondition): String = when (c) {
        is RoutineCondition.Time -> timeWindow(ctx, c.daysMask, c.startMinutes, c.endMinutes, showLongDuration = true)
        is RoutineCondition.Place -> ctx.getString(
            R.string.routine_place_value_fmt,
            placeName(c.label, c.lat, c.lng),
            c.radiusMeters,
        )
        is RoutineCondition.Wifi -> c.ssid
        is RoutineCondition.Bluetooth -> c.deviceName?.takeIf { it.isNotBlank() } ?: c.deviceAddress.orEmpty()
        is RoutineCondition.Charging -> ctx.getString(
            if (c.negated) R.string.routine_cond_charging_no else R.string.routine_cond_charging_yes
        )
        is RoutineCondition.BatteryBelow -> ctx.getString(
            if (c.negated) R.string.routine_cond_battery_at_least_fmt else R.string.routine_cond_battery_below_fmt,
            c.percent,
        )
    }

    /** Editor row subtitle (label) for a [RoutineCondition]. */
    fun conditionSubtitle(ctx: Context, c: RoutineCondition): String = when (c) {
        is RoutineCondition.Time -> ctx.getString(
            if (c.negated) R.string.routine_cond_time_outside else R.string.routine_cond_time
        )
        is RoutineCondition.Place -> ctx.getString(
            if (c.negated) R.string.routine_cond_place_away else R.string.routine_cond_place_at
        )
        is RoutineCondition.Wifi -> ctx.getString(
            if (c.negated) R.string.routine_cond_wifi_not else R.string.routine_cond_wifi
        )
        is RoutineCondition.Bluetooth -> ctx.getString(
            if (c.negated) R.string.routine_cond_bt_not else R.string.routine_cond_bt
        )
        is RoutineCondition.Charging -> ctx.getString(R.string.routine_cond_charging)
        is RoutineCondition.BatteryBelow -> ctx.getString(R.string.routine_cond_battery)
    }

    /** Human-readable title for a [RoutineStep]. */
    fun stepTitle(ctx: Context, step: RoutineStep): String = when (step) {
        is RoutineStep.SetProtection -> if (step.turnOn) {
            val p = step.profile?.takeIf { it.isNotBlank() }
            if (p != null) ctx.getString(R.string.routine_step_protection_on_profile_fmt, p)
            else ctx.getString(R.string.routine_step_protection_on)
        } else {
            ctx.getString(R.string.routine_step_protection_off)
        }
        is RoutineStep.SwitchProfile -> ctx.getString(R.string.routine_step_switch_profile_fmt, step.profile)
        is RoutineStep.SetPhoneMode -> {
            val modeName = ctx.getString(phoneModeLabelRes(step.mode))
            ctx.getString(
                if (step.turnOn) R.string.routine_step_phone_mode_on_fmt else R.string.routine_step_phone_mode_off_fmt,
                modeName,
            )
        }
        is RoutineStep.Wait -> formatWait(ctx, step.minutes)
        RoutineStep.DoNothing -> ctx.getString(R.string.routine_step_do_nothing)
        is RoutineStep.Notify -> ctx.getString(R.string.routine_step_notify_fmt, step.message)
    }

    fun formatWait(ctx: Context, minutes: Int): String {
        val m = minutes.coerceAtLeast(1)
        if (m < 60) return ctx.getString(R.string.routine_step_wait_fmt, m)
        val hours = m / 60
        val rem = m % 60
        return if (rem == 0) {
            ctx.getString(R.string.routine_step_wait_hours_fmt, hours)
        } else {
            ctx.getString(R.string.routine_step_wait_hm_fmt, hours, rem)
        }
    }

    fun cooldownLabel(ctx: Context, minutes: Int): String {
        if (minutes <= 0) return ctx.getString(R.string.routine_option_cooldown_off)
        if (minutes % 60 == 0 && minutes >= 60) {
            return ctx.getString(R.string.routine_option_cooldown_hours_fmt, minutes / 60)
        }
        return ctx.getString(R.string.routine_option_cooldown_fmt, minutes)
    }

    /** Formats a routine's last-run timestamp as "Last ran 9:41 pm", "Last ran yesterday, ...", or date. */
    fun lastRan(ctx: Context, lastRunMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val timeText = formatWallTime(ctx, lastRunMs)
        val runCal = Calendar.getInstance().apply { timeInMillis = lastRunMs }
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val sameDay = runCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR) &&
            runCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
        if (sameDay) {
            return ctx.getString(R.string.routine_last_ran_today_fmt, timeText)
        }
        val yesterday = (nowCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = runCal.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
            runCal.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR)
        if (isYesterday) {
            return ctx.getString(R.string.routine_last_ran_yesterday_fmt, timeText)
        }
        val dateText = SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(lastRunMs))
        return ctx.getString(R.string.routine_last_ran_date_fmt, dateText, timeText)
    }

    fun waitingUntil(ctx: Context, waitUntilMs: Long): String =
        ctx.getString(R.string.routine_waiting_fmt, formatWallTime(ctx, waitUntilMs))

    private fun formatWallTime(ctx: Context, millis: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return TimeFormatPrefs.formatMinutesOfDay(ctx, mins)
    }

    /** One-line summary of the routine's conditions for the Schedules list. */
    fun summary(ctx: Context, s: ScheduleStore.Schedule): String {
        val spec = RoutineLogic.effectiveSpec(s)
        val conds = spec.conditions
        if (conds.isEmpty()) return ""

        if (spec.legacyTimeFilter) {
            val timeCond = conds.firstOrNull { it is RoutineCondition.Time }
            val others = conds.filterNot { it is RoutineCondition.Time }
            val shown = others.take(2).joinToString(" · ") { conditionShort(ctx, it) }
            val more = if (others.size > 2) ctx.getString(R.string.routine_summary_more_fmt, shown, others.size - 2) else shown
            val gate = when {
                others.size < 2 -> more
                spec.matchAny -> ctx.getString(R.string.routine_summary_any_fmt, more)
                else -> ctx.getString(R.string.routine_summary_all_fmt, more)
            }
            return listOfNotNull(
                timeCond?.let { conditionShort(ctx, it) },
                gate.takeIf { it.isNotEmpty() },
            ).joinToString(" · ")
        }

        val shown = conds.take(2).joinToString(" · ") { conditionShort(ctx, it) }
        val more = if (conds.size > 2) ctx.getString(R.string.routine_summary_more_fmt, shown, conds.size - 2) else shown
        return when {
            conds.size < 2 -> more
            spec.matchAny -> ctx.getString(R.string.routine_summary_any_fmt, more)
            else -> ctx.getString(R.string.routine_summary_all_fmt, more)
        }
    }

    /** Short one-line action summary for the Schedules list. */
    fun actionSummary(ctx: Context, s: ScheduleStore.Schedule): String {
        val spec = RoutineLogic.effectiveSpec(s)
        val steps = spec.startSteps
        if (steps.isEmpty()) return ""
        val first = stepTitle(ctx, steps.first())
        return if (steps.size == 1) {
            first
        } else {
            ctx.getString(R.string.routine_summary_more_fmt, first, steps.size - 1)
        }
    }
}
