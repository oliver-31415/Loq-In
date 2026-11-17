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

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.oliver.loqin.platform.phonemode.PhoneModeController

/**
 * Hears when Loq In's mode, or Do Not Disturb as a whole, is changed outside the app (Quick
 * Settings, the Modes screen) so phone modes a schedule switched on stay on until protection is
 * turned off. Android only sends these to apps with Do Not Disturb access.
 */
class PhoneModeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            NotificationManager.ACTION_AUTOMATIC_ZEN_RULE_STATUS_CHANGED -> {
                val ruleId = intent.getStringExtra(NotificationManager.EXTRA_AUTOMATIC_ZEN_RULE_ID)
                val status = intent.getIntExtra(
                    NotificationManager.EXTRA_AUTOMATIC_ZEN_RULE_STATUS,
                    NotificationManager.AUTOMATIC_RULE_STATUS_UNKNOWN
                )
                PhoneModeController.onSystemChanged(context, ruleId, status)
            }

            NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED ->
                PhoneModeController.onSystemChanged(context, null, null)

            PhoneModeController.ACTION_RECHECK -> PhoneModeController.sync(context)
        }
    }
}
