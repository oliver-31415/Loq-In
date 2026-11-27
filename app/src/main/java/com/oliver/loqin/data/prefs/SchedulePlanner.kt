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

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.edit
import com.oliver.loqin.util.getLongCompat
import com.oliver.loqin.platform.receiver.schedule.ScheduleReceiver
import java.util.Calendar
import kotlin.math.max

/**
 * Calculates upcoming schedule boundaries and manages the alarm that triggers schedule re-evaluation.
 * NOTE:
 * Inexact alarms can be deferred heavily in Doze, so time schedules may only apply when the device wakes/user opens the app.
 * We therefore prefer exact alarms *when allowed*, otherwise fall back to inexact.
 */
object SchedulePlanner {

    private const val PREFS = "loqin_prefs"
    private const val KEY_NEXT_BOUNDARY_MS = "schedule_next_boundary_ms"

    // Broadcast action used to notify the UI about changes to the next schedule boundary
    const val ACTION_NEXT_CHANGED = "com.oliver.loqin.schedule.NEXT_CHANGED"

    // Fire at the exact boundary.
    // Using an "early" window can cause off-by-one-minute behavior when schedules are defined in whole minutes.
    private const val EARLY_WINDOW_MS = 0L

    // Keep a stable requestCode for the regular one-off tick PendingIntent.
    // Some refactors referenced this as PI_TICK but forgot to define it.
    private const val PI_TICK = 42

    // Fallback: if exact alarms are not allowed (Android 12+ without permission), keep a lightweight inexact repeating tick.
    // This prevents schedules from \"never\" applying on devices that heavily defer one-off inexact alarms in Doze.
    private const val FALLBACK_TICK_RC = 43
    private const val FALLBACK_INTERVAL_MS = 15 * 60 * 1000L

    // Daily watchdog re-check around 00:05.
    // Helps recover from OEM alarm delays/background restrictions by re-asserting the desired schedule state shortly after day rollover.
    private const val DAILY_WATCHDOG_RC = 44

    // Dedicated alarm for routine Wait steps so waits and time boundaries never overwrite each other.
    // Request code 45 is used by ScheduleReceiver.GRACE_RECHECK_RC.
    private const val ROUTINE_WAIT_RC = 46

    fun updateNextAlarm(context: Context) {
        val ctx = context.applicationContext

        ScheduleStore.pruneExpired(ctx)

        val all = ScheduleStore.getAll(ctx).filter { it.enabled }
        val enabledIds = all.mapTo(HashSet()) { it.id }

        // Always sync the routine wait alarm independently of schedule time boundaries.
        val nextWaitMs = ScheduleRuntimeStore.earliestRoutineWaitMs(ctx, enabledIds)
        val nowMsForWait = System.currentTimeMillis()
        if (nextWaitMs != null) {
            val fireWaitAt = max(nowMsForWait + 1_000L, nextWaitMs)
            scheduleRoutineWaitAlarm(ctx, fireWaitAt, nextWaitMs)
        } else {
            cancelRoutineWaitAlarm(ctx)
        }

        // Location schedules are transition-driven and do not have a predictable "next" boundary, so exclude them from the next-schedule preview/alarm planner entirely.
        // Wi-Fi/Bluetooth schedules may still contribute a next boundary when they have an actual time window.
        // A routine needs its windows' boundaries whenever it has at least one time condition.
        val timeBased = all.filter { s ->
            if (s.routine) s.hasTimeCondition() else !s.isLocationSchedule()
        }.filterNot { s ->
            if (s.routine) {
                false
            } else {
                val isConn = s.hasWifiCondition() || s.hasBtCondition()
                isConn && s.startMinutes == 0 && s.endMinutes >= 1439
            }
        }

        val hasBatteryThreshold = all.any { it.hasPowerOrBatteryCondition() }

        if (timeBased.isEmpty()) {
            saveNextBoundary(ctx, -1L)
            cancelAlarm(ctx)
            ensureFallbackAlarm(ctx, enabled = nextWaitMs != null || hasBatteryThreshold)
            ensureDailyWatchdog(ctx, enabled = all.isNotEmpty())
            return
        }

        val now = Calendar.getInstance()
        val nowMs = now.timeInMillis
        var best: Long? = null

        fun consider(t: Long) {
            if (t > nowMs && (best == null || t < best!!)) best = t
        }

        fun atMinutes(baseDay: Calendar, minutes: Int): Long {
            return (baseDay.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, minutes / 60)
                set(Calendar.MINUTE, minutes % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }

        fun isRangeAction(action: ScheduleStore.Action): Boolean {
            return when (action) {
                ScheduleStore.Action.ENABLE_AND_DISABLE,
                ScheduleStore.Action.DISABLE_AND_ENABLE -> true
                else -> false
            }
        }

        for (s in timeBased) {
            if (s.routine) {
                val spec = RoutineLogic.effectiveSpec(s)
                val timeConds = spec.conditions.filterIsInstance<RoutineCondition.Time>()
                for (tc in timeConds) {
                    if (tc.startMinutes == tc.endMinutes) continue
                    for (offset in -1 until 14) {
                        val day = Calendar.getInstance().apply {
                            timeInMillis = nowMs
                            add(Calendar.DAY_OF_YEAR, offset)
                        }
                        val bit = ScheduleStore.Days.fromCalendarDay(day.get(Calendar.DAY_OF_WEEK))
                        if (tc.daysMask and bit == 0) continue
                        consider(atMinutes(day, tc.startMinutes))
                        consider(ScheduleWindow.endOfWindow(tc.startMinutes, tc.endMinutes, day).timeInMillis)
                    }
                }
                continue
            }

            val horizonDays = when (s.type) {
                ScheduleStore.Type.WEEKLY -> 14
                ScheduleStore.Type.ONE_TIME -> if (s.startDate <= 0 || s.endDate <= 0) continue else 30
            }
            // Start at yesterday: an overnight window that began then still ends this morning.
            for (offset in -1 until horizonDays) {
                val day = Calendar.getInstance().apply {
                    timeInMillis = nowMs
                    add(Calendar.DAY_OF_YEAR, offset)
                }
                if (!ScheduleWindow.appliesOn(s, day)) continue

                // Always consider start
                consider(atMinutes(day, s.startMinutes))

                // Only consider end for range schedules
                if (isRangeAction(s.action)) {
                    consider(ScheduleWindow.endOfWindowStartingOn(s, day).timeInMillis)
                }
            }
        }

        if (best != null) {
            // NOTE:
            // We store and forward the *real boundary timestamp* to the receiver.
            // This prevents off-by-one-minute behavior when schedules are defined in whole minutes.
            val boundaryMs = best!!

            saveNextBoundary(ctx, boundaryMs)
            val fireAt = max(nowMs + 1_000L, boundaryMs - EARLY_WINDOW_MS)
            scheduleAlarm(ctx, fireAt, boundaryMs)
            ensureFallbackAlarm(ctx, enabled = true)
            ensureDailyWatchdog(ctx, enabled = true)
        } else {
            saveNextBoundary(ctx, -1L)
            cancelAlarm(ctx)
            ensureFallbackAlarm(ctx, enabled = nextWaitMs != null || hasBatteryThreshold)
            ensureDailyWatchdog(ctx, enabled = all.isNotEmpty())
        }
    }

    fun getNextBoundaryMillis(context: Context): Long {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLongCompat(KEY_NEXT_BOUNDARY_MS, -1L)
    }

    private fun saveNextBoundary(ctx: Context, t: Long) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putLong(KEY_NEXT_BOUNDARY_MS, t)
        }
    }

    /**
     * Prefer exact alarms when allowed; otherwise fall back to inexact.
     * API notes:
     * - AlarmManager.canScheduleExactAlarms() exists on API 31+
     * - On <31 there isn't the same user-toggle mechanism; setExactAndAllowWhileIdle is usable without that check.
     */
    private fun scheduleAlarm(ctx: Context, t: Long, boundaryMs: Long) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingTickIntent(ctx, boundaryMs)

        // Cancel first to avoid duplicates drifting around
        am.cancel(pi)

        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
        } else {
            // On <31 there's no user-toggle for exact alarms like on S+
            true
        }

        if (canExact) {
            // Most reliable for time schedules in Doze
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi)
        } else {
            // Best-effort fallback: may be deferred in Doze
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi)
        }
    }

    private fun scheduleRoutineWaitAlarm(ctx: Context, triggerAtMs: Long, waitDueMs: Long) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingRoutineWaitIntent(ctx, waitDueMs)
        am.cancel(pi)

        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
        } else {
            true
        }

        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        }
    }

    private fun cancelRoutineWaitAlarm(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingRoutineWaitIntent(ctx, 0L))
    }

    private fun ensureFallbackAlarm(ctx: Context, enabled: Boolean) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        if (!enabled) {
            am.cancel(pendingFallbackIntent(ctx))
            return
        }

        // Only keep the fallback when exact alarms are NOT allowed.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
            val first = System.currentTimeMillis() + 60_000L
            am.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                first,
                FALLBACK_INTERVAL_MS,
                pendingFallbackIntent(ctx)
            )
        } else {
            am.cancel(pendingFallbackIntent(ctx))
        }
    }

    private fun ensureDailyWatchdog(ctx: Context, enabled: Boolean) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingDailyWatchdogIntent(ctx)

        if (!enabled) {
            am.cancel(pi)
            return
        }

        val now = Calendar.getInstance()
        val next = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 5)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= now.timeInMillis) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }

        // Cancel first so we keep only one watchdog alarm.
        am.cancel(pi)

        val triggerAt = next.timeInMillis
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
        } else {
            true
        }

        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    private fun cancelAlarm(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingTickIntent(ctx, 0L))
        am.cancel(pendingFallbackIntent(ctx))
        am.cancel(pendingDailyWatchdogIntent(ctx))
    }

    private fun pendingTickIntent(ctx: Context, boundaryMs: Long) =
        PendingIntent.getBroadcast(
            ctx,
            PI_TICK,
            Intent(ctx, ScheduleReceiver::class.java).apply {
                action = ScheduleReceiver.ACTION_TICK
                putExtra("alarm_reason", "time_boundary")
                putExtra("boundary_ms", boundaryMs)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun pendingRoutineWaitIntent(ctx: Context, waitDueMs: Long) =
        PendingIntent.getBroadcast(
            ctx,
            ROUTINE_WAIT_RC,
            Intent(ctx, ScheduleReceiver::class.java).apply {
                action = ScheduleReceiver.ACTION_TICK
                putExtra("alarm_reason", "routine_wait")
                putExtra("wait_due_ms", waitDueMs)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun pendingFallbackIntent(ctx: Context) =
        PendingIntent.getBroadcast(
            ctx,
            FALLBACK_TICK_RC,
            Intent(ctx, ScheduleReceiver::class.java).apply {
                action = ScheduleReceiver.ACTION_TICK
                putExtra("alarm_reason", "fallback_repeat")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun pendingDailyWatchdogIntent(ctx: Context) =
        PendingIntent.getBroadcast(
            ctx,
            DAILY_WATCHDOG_RC,
            Intent(ctx, ScheduleReceiver::class.java).apply {
                action = ScheduleReceiver.ACTION_TICK
                putExtra("alarm_reason", "daily_watchdog")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun notifyNextChanged(ctx: Context) {
        val intent = Intent(ACTION_NEXT_CHANGED).apply {
            setPackage(ctx.packageName)
        }
        ctx.sendBroadcast(intent)
    }
}
