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

package com.oliver.loqin.platform.tile

import com.oliver.loqin.util.TimeFormatPrefs
import android.os.Build
import android.app.PendingIntent
import android.content.Intent
import com.oliver.loqin.widget.QuickActionReceiver
import com.oliver.loqin.security.AppLockStore
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.AppLogStore
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.data.prefs.EmergencyBypassStore
import com.oliver.loqin.data.prefs.ProfileStore
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.oliver.loqin.feature.entry.QuickActionIconFactory
import com.oliver.loqin.security.PartnerCodeStore

class LoqInTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { toggleAndRefresh() }
        } else {
            toggleAndRefresh()
        }
    }

    private fun toggleAndRefresh() {
        val ctx = this
        val currentlyEnabled = SwitchModeStore.isEnabled(ctx)
        val canChange = if (currentlyEnabled) {
            // Same lockout safety as Home: no usable way off has been set up yet.
            AutomationModeStore.isTileAllowed(ctx) ||
                AutomationModeStore.shouldAllowManualDisableForMissingScanSetup(ctx)
        } else {
            AutomationModeStore.isTileAllowed(ctx) || AutomationModeStore.isButtonEnableAllowed(ctx)
        }

        if (!canChange && currentlyEnabled &&
            AutomationModeStore.isPartnerAllowed(ctx) && PartnerCodeStore.isSetUp(ctx)
        ) {
            // The partner's code is typed in the app: open Home, which asks for it.
            AppLogStore.append(ctx, "QuickSettings", "action_result action=disable result=deferred reason=partner_code")
            launchAndCollapse(
                QuickActionReceiver.openAppForAction(ctx) {
                    putExtra(QuickActionReceiver.EXTRA_PENDING_DISABLE, true)
                }
            )
            return
        }

        if (!canChange) {
            AppLogStore.append(ctx, "QuickSettings", "action_result action=toggle result=blocked reason=control_mode enabled=$currentlyEnabled")
            val messageRes = if (currentlyEnabled && AutomationModeStore.isButtonEnableAllowed(ctx)) {
                R.string.mode_blocked_button_disable_enable_only
            } else {
                R.string.mode_blocked_tile_action
            }
            Toast.makeText(
                applicationContext,
                getString(messageRes),
                Toast.LENGTH_SHORT
            ).show()
            refreshTile()
            return
        }

        val requireNfc = SwitchModeStore.isNfcRequiredForDisable(ctx)

        // Disable only via NFC, when lock is enabled
        val emergencyActive = EmergencyBypassStore.isActive(ctx)

        // Disable only via NFC, when lock is enabled (unless Emergency Bypass is active)
        if (currentlyEnabled && requireNfc && !emergencyActive) {
            AppLogStore.append(ctx, "QuickSettings", "action_result action=disable result=blocked reason=nfc_required")
            Toast.makeText(
                applicationContext,
                getString(R.string.toast_disable_requires_nfc),
                Toast.LENGTH_SHORT
            ).show()
            refreshTile()
            return
        }

        if (currentlyEnabled && AppLockStore.isEnabled(ctx)) {
            AppLogStore.append(ctx, "QuickSettings", "action_result action=disable result=deferred reason=app_lock")
            launchAndCollapse(
                QuickActionReceiver.openAppForAction(ctx) {
                    putExtra(QuickActionReceiver.EXTRA_PENDING_DISABLE, true)
                }
            )
            return
        }

        val target = !currentlyEnabled
        val before = SwitchModeStore.isEnabled(ctx)
        val accepted = SwitchModeStore.setEnabled(ctx, target, allowNfcBypass = false)
        val after = SwitchModeStore.isEnabled(ctx)
        if (accepted && before != after) {
            AppLogStore.append(
                ctx,
                "Profiles",
                "Manual toggle action=${if (target) "enable" else "disable"} profile=${ProfileStore.getCurrent(ctx)}"
            )
            AppLogStore.append(ctx, "QuickSettings", "action_result action=${if (target) "enable" else "disable"} result=changed reason=applied")
        } else if (accepted) {
            AppLogStore.append(
                ctx,
                "QuickSettings",
                "action_result action=${if (target) "enable" else "disable"} result=noop reason=${if (after) "already_enabled" else "already_disabled"}"
            )
            Toast.makeText(
                applicationContext,
                getString(if (after) R.string.widget_focus_already_active else R.string.widget_pause_already_disabled),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            AppLogStore.append(ctx, "QuickSettings", "action_result action=${if (target) "enable" else "disable"} result=blocked reason=state_change_rejected")
        }
        refreshTile()
    }

    private fun launchAndCollapse(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    TILE_OPEN_APP_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        } else {
            runCatching {
                TileService::class.java
                    .getMethod("startActivityAndCollapse", Intent::class.java)
                    .invoke(this, intent)
            }.getOrElse { startActivity(intent) }
        }
    }

    private fun refreshTile() {
        val enabled = SwitchModeStore.isEnabled(this)
        qsTile?.apply {
            // State
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE

            // Label
            label = if (enabled) {
                getString(R.string.qs_label_on)
            } else {
                getString(R.string.qs_label_off)
            }

            // A break or Emergency Unlock is not the same as off: say so, like Home does.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val breakRemaining = SwitchModeStore.getTemporaryRemainingMillis(this@LoqInTileService)
                subtitle = when {
                    EmergencyBypassStore.isActive(this@LoqInTileService) -> getString(R.string.qs_subtitle_emergency)
                    breakRemaining > 0L -> {
                        val end = java.util.Calendar.getInstance().apply {
                            timeInMillis = System.currentTimeMillis() + breakRemaining
                        }
                        getString(
                            R.string.widget_breaks_ends_at_fmt,
                            TimeFormatPrefs.formatMinutesOfDay(
                                this@LoqInTileService,
                                end.get(java.util.Calendar.HOUR_OF_DAY) * 60 + end.get(java.util.Calendar.MINUTE),
                            ),
                        )
                    }
                    else -> null
                }
            }

            // Use a rendered monochrome bitmap so System UI does not need to resolve app-theme colors.
            icon = QuickActionIconFactory.createTileIcon(
                this@LoqInTileService,
                R.drawable.qs_loqin_24
            )
            updateTile()
        }
    }

    private companion object {
        const val TILE_OPEN_APP_REQUEST_CODE = 1003
    }
}
