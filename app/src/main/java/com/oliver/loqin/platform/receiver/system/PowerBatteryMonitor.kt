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

package com.oliver.loqin.platform.receiver.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.oliver.loqin.data.prefs.RoutineCondition
import com.oliver.loqin.data.prefs.RoutineLogic
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.platform.receiver.schedule.ScheduleReceiver
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dynamically watches charging and battery-level broadcasts while at least one enabled routine
 * uses a [RoutineCondition.Charging] or [RoutineCondition.BatteryBelow] condition.
 *
 * On Android 8+ (API 26+), implicit broadcasts such as `ACTION_POWER_CONNECTED`,
 * `ACTION_POWER_DISCONNECTED`, `ACTION_BATTERY_LOW`, and `ACTION_BATTERY_OKAY` are blocked for
 * manifest-declared receivers, and `ACTION_BATTERY_CHANGED` can only ever be received via a
 * context-registered receiver. This monitor registers a lightweight process-level receiver only
 * when needed and deduplicates `ACTION_BATTERY_CHANGED` events so ticks are only dispatched when
 * charging state or a configured battery threshold is actually crossed.
 */
object PowerBatteryMonitor {

    private const val PREFS_SCHEDULES = "loqin_prefs_schedules"
    private const val KEY_SCHEDULES = "items"

    data class WatchConfig(
        val watchCharging: Boolean,
        val batteryThresholds: List<Int>,
    ) {
        val isActive: Boolean get() = watchCharging || batteryThresholds.isNotEmpty()
    }

    data class SignalSignature(
        val charging: Boolean?,
        val belowThresholds: List<Boolean?>,
    )

    @Volatile private var listening = false
    @Volatile private var registered = false
    @Volatile private var currentConfig = WatchConfig(watchCharging = false, batteryThresholds = emptyList())
    @Volatile private var lastSignature: SignalSignature? = null

    private var schedulesListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var receiver: BroadcastReceiver? = null
    private val lock = Any()

    private val syncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LoqInPowerBatteryMonitor").apply { isDaemon = true }
    }
    private val syncScheduled = AtomicBoolean(false)
    private val syncRequested = AtomicBoolean(false)

    /** Pure helper: extracts the charging flag and sorted distinct battery thresholds from enabled routines. */
    fun extractWatchConfig(schedules: List<ScheduleStore.Schedule>): WatchConfig {
        var watchCharging = false
        val thresholds = sortedSetOf<Int>()
        for (s in schedules) {
            if (!s.enabled || !s.routine) continue
            val spec = RoutineLogic.effectiveSpec(s)
            for (c in spec.conditions) {
                when (c) {
                    is RoutineCondition.Charging -> watchCharging = true
                    is RoutineCondition.BatteryBelow -> thresholds += c.percent
                    else -> Unit
                }
            }
        }
        return WatchConfig(watchCharging = watchCharging, batteryThresholds = thresholds.toList())
    }

    /** Pure helper: computes a threshold-crossing signature so 1% battery ticks don't spam evaluations. */
    fun computeSignature(
        config: WatchConfig,
        isCharging: Boolean,
        batteryPercent: Int?,
    ): SignalSignature {
        val chargingPart = if (config.watchCharging) isCharging else null
        val thresholdPart = config.batteryThresholds.map { threshold ->
            batteryPercent?.let { it < threshold }
        }
        return SignalSignature(charging = chargingPart, belowThresholds = thresholdPart)
    }

    /** Parses charging state and battery percentage from an [Intent.ACTION_BATTERY_CHANGED] intent. */
    fun parseBatteryIntent(intent: Intent?): Pair<Boolean, Int?> {
        if (intent == null) return false to null
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val isCharging = plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else null
        return isCharging to pct
    }

    @Synchronized
    fun ensureStarted(context: Context) {
        val ctx = context.applicationContext
        if (!listening) {
            listening = true
            val sp = ctx.getSharedPreferences(PREFS_SCHEDULES, Context.MODE_PRIVATE)
            val l = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == KEY_SCHEDULES) syncAsync(ctx)
            }
            schedulesListener = l
            sp.registerOnSharedPreferenceChangeListener(l)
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
        val config = runCatching { extractWatchConfig(ScheduleStore.getAll(ctx)) }
            .getOrDefault(WatchConfig(watchCharging = false, batteryThresholds = emptyList()))

        synchronized(lock) {
            val prevConfig = currentConfig
            currentConfig = config
            if (!config.isActive) {
                unregisterLocked(ctx)
                lastSignature = null
                return
            }

            if (!registered) {
                val br = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, intent: Intent?) {
                        handleBroadcast(c.applicationContext, intent)
                    }
                }
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                    addAction(Intent.ACTION_BATTERY_LOW)
                    addAction(Intent.ACTION_BATTERY_OKAY)
                }
                val sticky = runCatching {
                    ContextCompat.registerReceiver(ctx, br, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                }.getOrNull()
                receiver = br
                registered = true
                // Seed signature from the current sticky battery state so registering doesn't double-fire
                // alongside the immediate schedule_edit / boot / startup tick.
                val (charging, pct) = parseBatteryIntent(sticky ?: readStickyBattery(ctx))
                lastSignature = computeSignature(config, charging, pct)
            } else if (prevConfig != config) {
                val (charging, pct) = parseBatteryIntent(readStickyBattery(ctx))
                lastSignature = computeSignature(config, charging, pct)
            }
        }
    }

    private fun handleBroadcast(ctx: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val shouldDispatch = synchronized(lock) {
            val config = currentConfig
            if (!config.isActive) return@synchronized false

            val sourceIntent = if (action == Intent.ACTION_BATTERY_CHANGED) {
                intent
            } else {
                readStickyBattery(ctx)
            }
            var (isCharging, pct) = parseBatteryIntent(sourceIntent)
            if (action == Intent.ACTION_POWER_CONNECTED) isCharging = true
            else if (action == Intent.ACTION_POWER_DISCONNECTED) isCharging = false

            val sig = computeSignature(config, isCharging, pct)
            val prev = lastSignature
            if (sig == prev) {
                false
            } else {
                lastSignature = sig
                true
            }
        }

        if (shouldDispatch) {
            ctx.sendBroadcast(
                Intent(ctx, ScheduleReceiver::class.java).apply {
                    this.action = ScheduleReceiver.ACTION_TICK
                    putExtra("alarm_reason", "power_battery")
                    putExtra("power_action", action)
                }
            )
        }
    }

    private fun readStickyBattery(ctx: Context): Intent? =
        runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()

    private fun unregisterLocked(ctx: Context) {
        if (!registered) return
        receiver?.let { runCatching { ctx.unregisterReceiver(it) } }
        receiver = null
        registered = false
    }
}
