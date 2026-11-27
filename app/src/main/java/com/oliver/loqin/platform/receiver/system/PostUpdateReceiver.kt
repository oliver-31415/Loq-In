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
import com.oliver.loqin.blocking.BlockingRuntime
import com.oliver.loqin.data.prefs.SchedulePlanner
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.oliver.loqin.platform.receiver.location.LocationTriggerMonitor
import com.oliver.loqin.platform.receiver.schedule.ScheduleReceiver
import com.oliver.loqin.util.ProtectionChangeGate
import com.oliver.loqin.util.PersistentStatusNotifier
import com.oliver.loqin.util.ProtectionStatusNotifier

/**
 * Triggered after an app update (ACTION_MY_PACKAGE_REPLACED).
 * Android may need a moment to reconnect Accessibility after replacing the package, so use the shared verified/grace-period warning flow instead of showing an immediate notification.
 */
class PostUpdateReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val appContext = ctx.applicationContext
        runCatching { LocationTriggerMonitor.ensureStarted(appContext) }
        runCatching { PowerBatteryMonitor.ensureStarted(appContext) }
        // Alarms do not survive an app update; apply overdue changes and re-arm schedule/wait alarms.
        runCatching { ProtectionChangeGate.applyDueChanges(appContext) }
        runCatching { SchedulePlanner.updateNextAlarm(appContext) }
        runCatching { SchedulePlanner.notifyNextChanged(appContext) }
        runCatching {
            appContext.sendBroadcast(
                Intent(appContext, ScheduleReceiver::class.java).apply {
                    action = ScheduleReceiver.ACTION_TICK
                    putExtra("alarm_reason", "app_updated")
                }
            )
        }
        if (SwitchModeStore.isEnabled(appContext)) {
            runCatching { BlockingRuntime.ensureRunning(appContext) }
        }
        runCatching { ProtectionStatusNotifier.refresh(appContext) }
        runCatching { PersistentStatusNotifier.refresh(appContext) }
    }
}
