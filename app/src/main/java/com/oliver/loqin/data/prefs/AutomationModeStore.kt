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
import android.content.pm.PackageManager
import androidx.core.content.edit
import com.oliver.loqin.security.PartnerCodeStore
import com.oliver.loqin.util.ManagedDevicePolicyHelper

/**
 * Which channels may change Loq In: the Home button and tile, schedules, NFC, QR, barcodes and a
 * partner's code. Each is its own switch and any mix can be on.
 *
 * Older versions also had single-channel modes (SCHEDULE, NFC, QR, BARCODE, PARTNER) beside
 * MIXED. A stored single mode is migrated on first read to MIXED with only that channel on, which
 * allows exactly what the single mode allowed, so [getMode] now always returns MIXED.
 */
object AutomationModeStore {
    @Volatile
    private var nfcSupportedCache: Boolean? = null

    @Volatile
    private var cameraSupportedCache: Boolean? = null

    private const val PREFS = "loqin_prefs"
    private const val KEY_AUTOMATION_MODE = "automation_mode"
    private const val KEY_MIXED_ALLOW_NFC = "automation_mixed_allow_nfc"
    private const val KEY_MIXED_ALLOW_QR = "automation_mixed_allow_qr"
    private const val KEY_MIXED_ALLOW_BARCODE = "automation_mixed_allow_barcode"
    private const val KEY_MIXED_ALLOW_PARTNER = "automation_mixed_allow_partner"
    private const val KEY_MIXED_ALLOW_SCHEDULE = "automation_mixed_allow_schedule"
    private const val KEY_MIXED_ALLOW_BUTTON = "automation_mixed_allow_button"
    private const val KEY_MIXED_ALLOW_APP_PICKING = "automation_mixed_allow_app_picking"
    private const val KEY_MIXED_ALLOW_PROFILE_SWITCHING = "automation_mixed_allow_profile_switching"
    private const val KEY_ALLOW_BUTTON_ENABLE = "automation_allow_button_enable"
    private const val KEY_MIXED_ALLOW_SCHEDULE_EDITING = "automation_mixed_allow_schedule_editing"
    private const val KEY_MIXED_ALLOW_NFC_TAG_WRITING = "automation_mixed_allow_nfc_tag_writing"
    private const val KEY_UNINSTALL_FRICTION = "pref_uninstall_friction"
    private const val KEY_QR_DISABLE_CODE_READY = "qr_disable_code_ready"

    enum class Mode(val raw: String) {
        SCHEDULE("schedule"),
        NFC("nfc"),
        QR("qr"),
        BARCODE("barcode"),
        PARTNER("partner"),
        MIXED("mixed");

        companion object {
            fun fromRaw(raw: String?): Mode {
                return entries.firstOrNull { it.raw.equals(raw, ignoreCase = true) } ?: MIXED
            }
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isNfcSupported(context: Context): Boolean {
        nfcSupportedCache?.let { return it }
        return runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC)
        }.getOrDefault(false).also { nfcSupportedCache = it }
    }

    fun isCameraSupported(context: Context): Boolean {
        cameraSupportedCache?.let { return it }
        return runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
        }.getOrDefault(false).also { cameraSupportedCache = it }
    }

    fun isModeSupported(context: Context, mode: Mode): Boolean {
        return when (mode) {
            Mode.NFC -> isNfcSupported(context)
            Mode.QR, Mode.BARCODE -> isCameraSupported(context)
            Mode.SCHEDULE, Mode.PARTNER, Mode.MIXED -> true
        }
    }

    fun getMode(context: Context): Mode {
        val stored = Mode.fromRaw(prefs(context).getString(KEY_AUTOMATION_MODE, Mode.MIXED.raw))
        if (stored != Mode.MIXED) migrateToChannels(context, stored)
        return Mode.MIXED
    }

    /** Applies [mode] as channel switches: a single mode turns on that channel and only that one. */
    fun setMode(context: Context, mode: Mode) {
        if (mode == Mode.MIXED) {
            prefs(context).edit(commit = true) { putString(KEY_AUTOMATION_MODE, Mode.MIXED.raw) }
        } else {
            migrateToChannels(context, mode)
        }
    }

    /**
     * A single mode meant "only this channel can change protection": the same as Mixed with that
     * channel on and every other one, the Home button included, off. A mode the device can't run
     * (NFC without NFC) already behaved as Mixed with the stored switches, so those are kept.
     */
    private fun migrateToChannels(context: Context, single: Mode) {
        val supported = isModeSupported(context, single)
        prefs(context).edit(commit = true) {
            putString(KEY_AUTOMATION_MODE, Mode.MIXED.raw)
            if (supported) {
                putBoolean(KEY_MIXED_ALLOW_BUTTON, false)
                putBoolean(KEY_MIXED_ALLOW_SCHEDULE, single == Mode.SCHEDULE)
                putBoolean(KEY_MIXED_ALLOW_NFC, single == Mode.NFC)
                putBoolean(KEY_MIXED_ALLOW_QR, single == Mode.QR)
                putBoolean(KEY_MIXED_ALLOW_BARCODE, single == Mode.BARCODE)
                putBoolean(KEY_MIXED_ALLOW_PARTNER, single == Mode.PARTNER)
            }
        }
    }

    /** The channels that are on, in the order the Controls list shows them. */
    enum class Channel { BUTTON, SCHEDULE, NFC, QR, BARCODE, PARTNER }

    fun enabledChannels(context: Context): List<Channel> = buildList {
        if (isButtonAllowed(context)) add(Channel.BUTTON)
        if (isScheduleAllowed(context)) add(Channel.SCHEDULE)
        if (isNfcAllowed(context)) add(Channel.NFC)
        if (isQrChannelAllowed(context)) add(Channel.QR)
        if (isBarcodeChannelAllowed(context)) add(Channel.BARCODE)
        if (isPartnerAllowed(context)) add(Channel.PARTNER)
    }

    /**
     * Turns a channel switch on or off, unless that would leave nothing that can turn protection
     * off (only Emergency unlock). Returns false, with nothing changed, when it refused.
     */
    fun setChannelAllowed(context: Context, channel: Channel, enabled: Boolean): Boolean {
        val before = isChannelStored(context, channel)
        storeChannel(context, channel, enabled)
        if (!enabled && enabledChannels(context).isEmpty()) {
            storeChannel(context, channel, before)
            return false
        }
        return true
    }

    private fun isChannelStored(context: Context, channel: Channel): Boolean = when (channel) {
        Channel.BUTTON -> isMixedAllowButton(context)
        Channel.SCHEDULE -> isMixedAllowSchedule(context)
        Channel.NFC -> isMixedAllowNfc(context)
        Channel.QR -> isMixedAllowQr(context)
        Channel.BARCODE -> isMixedAllowBarcode(context)
        Channel.PARTNER -> isMixedAllowPartner(context)
    }

    private fun storeChannel(context: Context, channel: Channel, enabled: Boolean) = when (channel) {
        Channel.BUTTON -> setMixedAllowButton(context, enabled)
        Channel.SCHEDULE -> setMixedAllowSchedule(context, enabled)
        Channel.NFC -> setMixedAllowNfc(context, enabled)
        Channel.QR -> setMixedAllowQr(context, enabled)
        Channel.BARCODE -> setMixedAllowBarcode(context, enabled)
        Channel.PARTNER -> setMixedAllowPartner(context, enabled)
    }

    fun isMixedMode(context: Context): Boolean = getMode(context) == Mode.MIXED

    fun isMixedAllowNfc(context: Context): Boolean =
        isNfcSupported(context) && getBool(context, KEY_MIXED_ALLOW_NFC, true)

    fun setMixedAllowNfc(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_NFC, enabled && isNfcSupported(context))
    }

    fun isMixedAllowQr(context: Context): Boolean =
        isCameraSupported(context) && getBool(context, KEY_MIXED_ALLOW_QR, true)

    fun setMixedAllowQr(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_QR, enabled && isCameraSupported(context))
    }

    fun isMixedAllowBarcode(context: Context): Boolean =
        isCameraSupported(context) && getBool(context, KEY_MIXED_ALLOW_BARCODE, true)

    fun setMixedAllowBarcode(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_BARCODE, enabled && isCameraSupported(context))
    }

    fun isMixedAllowPartner(context: Context): Boolean =
        getBool(context, KEY_MIXED_ALLOW_PARTNER, false)

    fun setMixedAllowPartner(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_PARTNER, enabled)
    }

    fun isMixedAllowSchedule(context: Context): Boolean =
        getBool(context, KEY_MIXED_ALLOW_SCHEDULE, true)

    fun setMixedAllowSchedule(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_SCHEDULE, enabled)
    }

    fun isMixedAllowTile(context: Context): Boolean = isMixedAllowButton(context)

    fun setMixedAllowTile(context: Context, enabled: Boolean) {
        setMixedAllowButton(context, enabled)
    }

    fun isMixedAllowButton(context: Context): Boolean =
        getBool(context, KEY_MIXED_ALLOW_BUTTON, true)

    fun setMixedAllowButton(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_BUTTON, enabled)
    }

    fun isButtonEnableAllowed(context: Context): Boolean =
        getBool(context, KEY_ALLOW_BUTTON_ENABLE, true)

    fun setButtonEnableAllowed(context: Context, enabled: Boolean) {
        putBool(context, KEY_ALLOW_BUTTON_ENABLE, enabled)
    }

    fun isMixedAllowAppPicking(context: Context): Boolean =
        getBool(context, KEY_MIXED_ALLOW_APP_PICKING, true)

    fun setMixedAllowAppPicking(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_APP_PICKING, enabled)
    }

    fun isMixedAllowProfileSwitching(context: Context): Boolean =
        getBool(context, KEY_MIXED_ALLOW_PROFILE_SWITCHING, true)

    fun setMixedAllowProfileSwitching(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_PROFILE_SWITCHING, enabled)
    }

    fun isMixedAllowScheduleEditing(context: Context): Boolean =
        getBool(context, KEY_MIXED_ALLOW_SCHEDULE_EDITING, true)

    fun setMixedAllowScheduleEditing(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_SCHEDULE_EDITING, enabled)
    }

    fun isMixedAllowNfcTagWriting(context: Context): Boolean =
        isNfcSupported(context) && getBool(context, KEY_MIXED_ALLOW_NFC_TAG_WRITING, true)

    fun setMixedAllowNfcTagWriting(context: Context, enabled: Boolean) {
        putBool(context, KEY_MIXED_ALLOW_NFC_TAG_WRITING, enabled && isNfcSupported(context))
    }

    fun isScheduleAllowed(context: Context): Boolean {
        return when (getMode(context)) {
            Mode.SCHEDULE -> true
            Mode.MIXED -> isMixedAllowSchedule(context)
            Mode.NFC, Mode.QR, Mode.BARCODE, Mode.PARTNER -> false
        }
    }

    fun isNfcAllowed(context: Context): Boolean {
        if (!isNfcSupported(context)) {
            return false
        }
        return when (getMode(context)) {
            Mode.NFC -> true
            Mode.MIXED -> isMixedAllowNfc(context)
            Mode.SCHEDULE, Mode.QR, Mode.BARCODE, Mode.PARTNER -> false
        }
    }

    // Pure capability check for QR based only on the selected control mode.
    fun isQrChannelAllowed(context: Context): Boolean {
        if (!isCameraSupported(context)) {
            return false
        }
        return when (getMode(context)) {
            Mode.QR -> true
            Mode.MIXED -> isMixedAllowQr(context)
            Mode.SCHEDULE, Mode.NFC, Mode.BARCODE, Mode.PARTNER -> false
        }
    }

    fun isQrAllowed(context: Context): Boolean = isQrChannelAllowed(context)

    fun shouldShowQrTools(context: Context): Boolean = isQrChannelAllowed(context)

    fun isBarcodeChannelAllowed(context: Context): Boolean {
        if (!isCameraSupported(context)) {
            return false
        }
        return when (getMode(context)) {
            Mode.BARCODE -> true
            Mode.MIXED -> isMixedAllowBarcode(context)
            Mode.SCHEDULE, Mode.NFC, Mode.QR, Mode.PARTNER -> false
        }
    }

    fun isBarcodeAllowed(context: Context): Boolean = isBarcodeChannelAllowed(context)

    /** A code from the partner's authenticator app may turn protection off. Works offline. */
    fun isPartnerAllowed(context: Context): Boolean = when (getMode(context)) {
        Mode.PARTNER -> true
        Mode.MIXED -> isMixedAllowPartner(context)
        Mode.SCHEDULE, Mode.NFC, Mode.QR, Mode.BARCODE -> false
    }

    /** Setup helper: the partner method is on, but no partner has scanned and confirmed a code. */
    fun isPartnerSetupMissing(context: Context): Boolean =
        isPartnerAllowed(context) && !PartnerCodeStore.isSetUp(context)

    fun shouldShowBarcodeTools(context: Context): Boolean = isBarcodeChannelAllowed(context)

    /**
     * Setup helper: barcode control is enabled, but no managed barcode exists yet.
     * This is used to keep the barcode setup screen reachable while editing is locked.
     * Do not use this directly as a manual-disable bypass: users may still have other valid disable channels such as NFC, QR, or schedules.
     */
    fun isBarcodeSetupMissing(context: Context): Boolean {
        return isBarcodeChannelAllowed(context) && !ScanCodeStore.hasEntries(context, ScanCodeStore.Kind.BARCODE)
    }

    /**
     * QR is "set up" once the user has kept a code that can turn protection off: copied or shared
     * a signed code from the generator, or linked a managed QR code. Codes from earlier versions
     * carry no install secret and no longer work, so past scans don't count.
     */
    fun hasQrDisableCode(context: Context): Boolean =
        getBool(context, KEY_QR_DISABLE_CODE_READY, false) ||
            ScanCodeStore.hasEntries(context, ScanCodeStore.Kind.QR)

    fun markQrDisableCodeReady(context: Context) {
        putBool(context, KEY_QR_DISABLE_CODE_READY, true)
    }

    /** Setup helper: QR control is enabled, but the user has never kept a disabling QR code. */
    fun isQrSetupMissing(context: Context): Boolean =
        isQrChannelAllowed(context) && !hasQrDisableCode(context)

    /**
     * Lockout safety fallback for manual disabling.
     *
     * Only allow the manual button to disable LoqIn when a scan channel (QR or barcode) is the only
     * configured disable channel, the manual button itself is disabled, and that scan channel has
     * no code yet. If NFC, schedules, a usable scan channel, or the manual button are available,
     * there is no need to relax the disable restriction.
     */
    fun shouldAllowManualDisableForMissingScanSetup(context: Context): Boolean {
        val qrMissing = isQrSetupMissing(context)
        val barcodeMissing = isBarcodeSetupMissing(context)
        val partnerMissing = isPartnerSetupMissing(context)
        if (!qrMissing && !barcodeMissing && !partnerMissing) {
            return false
        }
        if (isButtonAllowed(context)) {
            return false
        }

        val hasOtherDisableChannel =
            isScheduleAllowed(context) ||
                isNfcAllowed(context) ||
                (isQrAllowed(context) && !qrMissing) ||
                (isBarcodeChannelAllowed(context) && !barcodeMissing) ||
                (isPartnerAllowed(context) && !partnerMissing)

        return !hasOtherDisableChannel
    }

    fun isAnyScanFeatureEnabled(context: Context): Boolean =
        isQrChannelAllowed(context) || isBarcodeChannelAllowed(context)

    // Tile control follows the same full-control channel as the manual button.
    fun isTileAllowed(context: Context): Boolean = isButtonAllowed(context)

    /**
     * Manual dashboard button/Quick Settings tile full-control channel.
     *
     * The older key name is kept for migration compatibility.
     */
    fun isButtonAllowed(context: Context): Boolean {
        getMode(context) // migrates a stored single mode, which turns the button off
        return isMixedAllowButton(context)
    }

    fun canButtonEnable(context: Context): Boolean {
        return isButtonAllowed(context) || isButtonEnableAllowed(context)
    }

    fun isNfcExclusiveControlActive(context: Context): Boolean {
        return when (getMode(context)) {
            Mode.NFC -> true
            Mode.MIXED ->
                isMixedAllowNfc(context) &&
                    !isMixedAllowSchedule(context) &&
                    !isMixedAllowQr(context) &&
                    !isMixedAllowBarcode(context) &&
                    !isMixedAllowPartner(context) &&
                    !isMixedAllowButton(context)
            Mode.SCHEDULE, Mode.QR, Mode.BARCODE, Mode.PARTNER -> false
        }
    }

    /**
     * Optional exception while LoqIn is enabled.
     * Locked by default; can be enabled regardless of the active control mode.
     */
    fun isAppPickerAllowedWhileEnabled(context: Context): Boolean =
        isMixedAllowAppPicking(context)

    /**
     * Optional exception while LoqIn is enabled.
     *
     * Switching to a laxer (or empty) profile is equivalent to turning protection off, so the
     * exception only applies while the manual button could disable Loq In anyway. In a
     * single-channel mode (QR, barcode, NFC, schedule) switching stays locked.
     */
    fun isProfileSwitchingAllowedWhileEnabled(context: Context): Boolean =
        isMixedAllowProfileSwitching(context) && isButtonAllowed(context)

    /**
     * Optional exception while LoqIn is enabled.
     * Locked by default; can be enabled regardless of the active control mode.
     */
    fun isScheduleEditingAllowedWhileEnabled(context: Context): Boolean =
        isMixedAllowScheduleEditing(context)

    /**
     * Optional exception while LoqIn is enabled.
     * Locked by default; can be enabled regardless of the active control mode.
     */
    fun isNfcTagWritingAllowedWhileEnabled(context: Context): Boolean =
        isMixedAllowNfcTagWriting(context)

    fun isUninstallFrictionEnabled(context: Context): Boolean =
        getBool(context, KEY_UNINSTALL_FRICTION, false)

    fun setUninstallFrictionEnabled(context: Context, enabled: Boolean) {
        putBool(context, KEY_UNINSTALL_FRICTION, enabled)
        ManagedDevicePolicyHelper.syncSelfUninstallBlock(context)
    }

    private fun getBool(context: Context, key: String, defaultValue: Boolean): Boolean {
        return prefs(context).getBoolean(key, defaultValue)
    }

    private fun putBool(context: Context, key: String, value: Boolean) {
        prefs(context).edit(commit = true) { putBoolean(key, value) }
    }
}
