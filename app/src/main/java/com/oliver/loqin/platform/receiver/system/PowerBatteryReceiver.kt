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
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.platform.receiver.schedule.ScheduleReceiver

/**
 * Triggers routine evaluation when charging or low-battery state changes.
 * Only dispatches a tick if at least one enabled routine uses a Charging or Battery condition.
 */
class PowerBatteryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val supported = action == Intent.ACTION_POWER_CONNECTED ||
            action == Intent.ACTION_POWER_DISCONNECTED ||
            action == Intent.ACTION_BATTERY_LOW ||
            action == Intent.ACTION_BATTERY_OKAY
        if (!supported) return

        val ctx = context.applicationContext
        if (!ScheduleStore.hasEnabledPowerOrBatteryRoutines(ctx)) return

        ctx.sendBroadcast(
            Intent(ctx, ScheduleReceiver::class.java).apply {
                this.action = ScheduleReceiver.ACTION_TICK
                putExtra("alarm_reason", "power_battery")
                putExtra("power_action", action)
            }
        )
    }
}
