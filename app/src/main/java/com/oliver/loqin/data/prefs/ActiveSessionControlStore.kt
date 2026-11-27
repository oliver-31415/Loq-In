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
import com.oliver.loqin.util.LoqInAppAccessGuard

/**
 * Persists the active protection session's strictest-controls floor in `loqin_prefs` so switching
 * profiles while protection is active can never weaken Controls, active-state exceptions,
 * Emergency Unlock, or Notification Blocking — even across process death or reboots.
 */
object ActiveSessionControlStore {

    private const val PREFS = "loqin_prefs"
    const val KEY_PREFIX = "session_control_floor__"

    private const val KEY_ACTIVE = "${KEY_PREFIX}active"
    private const val KEY_BUTTON = "${KEY_PREFIX}button"
    private const val KEY_SCHEDULE = "${KEY_PREFIX}schedule"
    private const val KEY_NFC = "${KEY_PREFIX}nfc"
    private const val KEY_QR = "${KEY_PREFIX}qr"
    private const val KEY_BARCODE = "${KEY_PREFIX}barcode"
    private const val KEY_PARTNER = "${KEY_PREFIX}partner"
    private const val KEY_BUTTON_ENABLE = "${KEY_PREFIX}button_enable"
    private const val KEY_APP_PICKING = "${KEY_PREFIX}app_picking"
    private const val KEY_PROFILE_SWITCHING = "${KEY_PREFIX}profile_switching"
    private const val KEY_SCHEDULE_EDITING = "${KEY_PREFIX}schedule_editing"
    private const val KEY_NFC_TAG_WRITING = "${KEY_PREFIX}nfc_tag_writing"
    private const val KEY_EMERGENCY = "${KEY_PREFIX}emergency"
    private const val KEY_NOTIFICATION_BLOCK = "${KEY_PREFIX}notification_block"

    private val ALL_KEYS = listOf(
        KEY_ACTIVE,
        KEY_BUTTON,
        KEY_SCHEDULE,
        KEY_NFC,
        KEY_QR,
        KEY_BARCODE,
        KEY_PARTNER,
        KEY_BUTTON_ENABLE,
        KEY_APP_PICKING,
        KEY_PROFILE_SWITCHING,
        KEY_SCHEDULE_EDITING,
        KEY_NFC_TAG_WRITING,
        KEY_EMERGENCY,
        KEY_NOTIFICATION_BLOCK,
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun currentProfile(context: Context): String =
        ProfileStore.getCurrent(context).orEmpty().ifBlank { "Default" }

    fun isSessionActive(context: Context): Boolean =
        SwitchModeStore.isEnabled(context) ||
            SwitchModeStore.isBaseEnabled(context) ||
            SwitchModeStore.hasActiveTemporaryOverride(context)

    /**
     * Returns the effective active-session snapshot if protection is currently active, or `null`
     * when protection is completely off (so callers use the active profile's own settings).
     */
    fun effectiveSnapshot(context: Context): ActiveSessionControls.Snapshot? {
        if (!isSessionActive(context)) {
            if (prefs(context).getBoolean(KEY_ACTIVE, false)) {
                clear(context)
            }
            return null
        }
        val existing = readStoredSnapshot(context)
        if (existing != null) return existing

        // Self-heal if protection was already active before an upgrade introduced the session floor.
        val initial = readRawProfileSnapshot(context, currentProfile(context))
        writeSnapshot(context, initial)
        return initial
    }

    /** Latches a fresh session floor from [profile] when a protection session starts. */
    fun onSessionStarted(context: Context, profile: String = currentProfile(context)) {
        val snapshot = readRawProfileSnapshot(context, profile)
        writeSnapshot(context, snapshot)
    }

    /**
     * Tightens the active session floor when switching from [oldProfile] to [newProfile] while
     * protection is active. No-op when protection is off.
     */
    fun onProfileSwitched(context: Context, oldProfile: String?, newProfile: String) {
        if (!isSessionActive(context)) return
        val baseFloor = readStoredSnapshot(context)
            ?: readRawProfileSnapshot(context, oldProfile?.takeIf { it.isNotBlank() } ?: newProfile)
        val candidate = readRawProfileSnapshot(context, newProfile)
        val tightened = ActiveSessionControls.tighten(baseFloor, candidate)
        writeSnapshot(context, tightened)
    }

    /** Clears the active session floor once protection is fully turned off. */
    fun onSessionEnded(context: Context) {
        if (!isSessionActive(context)) {
            clear(context)
        }
    }

    /**
     * When the user legitimately edits a control/feature toggle during unlocked recovery
     * (e.g. Emergency Unlock or non-partner temporary disable recovery), sync the active floor so
     * their intentional repair takes effect immediately. Ignored whenever control settings are locked.
     */
    fun onRecoverySettingChanged(context: Context) {
        if (!isSessionActive(context)) return
        if (LoqInAppAccessGuard.isControlSettingsLocked(context)) return
        val updated = readRawProfileSnapshot(context, currentProfile(context))
        writeSnapshot(context, updated)
    }

    fun clear(context: Context) {
        val sp = prefs(context)
        if (!sp.contains(KEY_ACTIVE)) return
        sp.edit(commit = true) {
            ALL_KEYS.forEach { remove(it) }
        }
    }

    private fun readRawProfileSnapshot(
        context: Context,
        profile: String,
    ): ActiveSessionControls.Snapshot = ActiveSessionControls.Snapshot(
        allowButton = AutomationModeStore.isMixedAllowButton(context, profile),
        allowSchedule = AutomationModeStore.isMixedAllowSchedule(context, profile),
        allowNfc = AutomationModeStore.isMixedAllowNfc(context, profile),
        allowQr = AutomationModeStore.isMixedAllowQr(context, profile),
        allowBarcode = AutomationModeStore.isMixedAllowBarcode(context, profile),
        allowPartner = AutomationModeStore.isMixedAllowPartner(context, profile),
        allowButtonEnable = AutomationModeStore.isButtonEnableAllowed(context, profile),
        allowAppPicking = AutomationModeStore.isMixedAllowAppPicking(context, profile),
        allowProfileSwitching = AutomationModeStore.isMixedAllowProfileSwitching(context, profile),
        allowScheduleEditing = AutomationModeStore.isMixedAllowScheduleEditing(context, profile),
        allowNfcTagWriting = AutomationModeStore.isMixedAllowNfcTagWriting(context, profile),
        emergencyFeatureEnabled = EmergencyBypassStore.isFeatureEnabled(context, profile),
        notificationBlockEnabled = NotificationBlockStore.isEnabled(context, profile),
    )

    private fun readStoredSnapshot(context: Context): ActiveSessionControls.Snapshot? {
        val sp = prefs(context)
        if (!sp.getBoolean(KEY_ACTIVE, false)) return null
        return ActiveSessionControls.Snapshot(
            allowButton = sp.getBoolean(KEY_BUTTON, true),
            allowSchedule = sp.getBoolean(KEY_SCHEDULE, true),
            allowNfc = sp.getBoolean(KEY_NFC, true) && AutomationModeStore.isNfcSupported(context),
            allowQr = sp.getBoolean(KEY_QR, true) && AutomationModeStore.isCameraSupported(context),
            allowBarcode = sp.getBoolean(KEY_BARCODE, true) && AutomationModeStore.isCameraSupported(context),
            allowPartner = sp.getBoolean(KEY_PARTNER, false),
            allowButtonEnable = sp.getBoolean(KEY_BUTTON_ENABLE, true),
            allowAppPicking = sp.getBoolean(KEY_APP_PICKING, true),
            allowProfileSwitching = sp.getBoolean(KEY_PROFILE_SWITCHING, true),
            allowScheduleEditing = sp.getBoolean(KEY_SCHEDULE_EDITING, true),
            allowNfcTagWriting = sp.getBoolean(KEY_NFC_TAG_WRITING, true) && AutomationModeStore.isNfcSupported(context),
            emergencyFeatureEnabled = sp.getBoolean(KEY_EMERGENCY, true),
            notificationBlockEnabled = sp.getBoolean(KEY_NOTIFICATION_BLOCK, true),
        )
    }

    private fun writeSnapshot(context: Context, snapshot: ActiveSessionControls.Snapshot) {
        prefs(context).edit(commit = true) {
            putBoolean(KEY_ACTIVE, true)
            putBoolean(KEY_BUTTON, snapshot.allowButton)
            putBoolean(KEY_SCHEDULE, snapshot.allowSchedule)
            putBoolean(KEY_NFC, snapshot.allowNfc)
            putBoolean(KEY_QR, snapshot.allowQr)
            putBoolean(KEY_BARCODE, snapshot.allowBarcode)
            putBoolean(KEY_PARTNER, snapshot.allowPartner)
            putBoolean(KEY_BUTTON_ENABLE, snapshot.allowButtonEnable)
            putBoolean(KEY_APP_PICKING, snapshot.allowAppPicking)
            putBoolean(KEY_PROFILE_SWITCHING, snapshot.allowProfileSwitching)
            putBoolean(KEY_SCHEDULE_EDITING, snapshot.allowScheduleEditing)
            putBoolean(KEY_NFC_TAG_WRITING, snapshot.allowNfcTagWriting)
            putBoolean(KEY_EMERGENCY, snapshot.emergencyFeatureEnabled)
            putBoolean(KEY_NOTIFICATION_BLOCK, snapshot.notificationBlockEnabled)
        }
    }
}
