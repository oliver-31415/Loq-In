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
 * Control channels and active-state exceptions are scoped per profile so every profile behaves
 * independently. Switching to another or newly created profile gives it its own fresh controls.
 *
 * Older versions stored a single global mode or global channel switches; on first read those are
 * migrated onto the currently active profile only, leaving other profiles at clean defaults.
 */
object AutomationModeStore {
    @Volatile
    private var nfcSupportedCache: Boolean? = null

    @Volatile
    private var cameraSupportedCache: Boolean? = null

    private const val PREFS = "loqin_prefs"
    private const val KEY_AUTOMATION_MODE = "automation_mode"
    private const val KEY_PER_PROFILE_MIGRATED_V1 = "automation_per_profile_migrated_v1"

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

    private val PROFILE_SCOPED_KEYS = listOf(
        KEY_MIXED_ALLOW_NFC,
        KEY_MIXED_ALLOW_QR,
        KEY_MIXED_ALLOW_BARCODE,
        KEY_MIXED_ALLOW_PARTNER,
        KEY_MIXED_ALLOW_SCHEDULE,
        KEY_MIXED_ALLOW_BUTTON,
        KEY_ALLOW_BUTTON_ENABLE,
        KEY_MIXED_ALLOW_APP_PICKING,
        KEY_MIXED_ALLOW_PROFILE_SWITCHING,
        KEY_MIXED_ALLOW_SCHEDULE_EDITING,
        KEY_MIXED_ALLOW_NFC_TAG_WRITING,
    )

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

    private fun currentProfile(context: Context): String =
        ProfileStore.getCurrent(context).orEmpty().ifBlank { "Default" }

    private fun ensureMigrated(context: Context) {
        val sp = prefs(context)
        val storedMode = Mode.fromRaw(sp.getString(KEY_AUTOMATION_MODE, Mode.MIXED.raw))
        val alreadyMigrated = sp.getBoolean(KEY_PER_PROFILE_MIGRATED_V1, false)
        if (storedMode == Mode.MIXED && alreadyMigrated) return

        val activeProfile = currentProfile(context)
        if (storedMode != Mode.MIXED) {
            migrateLegacySingleMode(context, activeProfile, storedMode)
        }
        if (!sp.getBoolean(KEY_PER_PROFILE_MIGRATED_V1, false)) {
            val writes = PerProfilePrefKeys.planLegacyBooleanMigration(
                activeProfile = activeProfile,
                legacyKeys = PROFILE_SCOPED_KEYS,
                hasKey = { sp.contains(it) },
                readBool = { k, d -> sp.getBoolean(k, d) },
                scopedKeyFor = PerProfilePrefKeys::automationKey,
            )
            sp.edit(commit = true) {
                writes.forEach { (key, value) -> putBoolean(key, value) }
                putBoolean(KEY_PER_PROFILE_MIGRATED_V1, true)
            }
        }
    }

    private fun migrateLegacySingleMode(context: Context, profile: String, single: Mode) {
        val supported = isModeSupported(context, single)
        prefs(context).edit(commit = true) {
            putString(KEY_AUTOMATION_MODE, Mode.MIXED.raw)
            if (supported) {
                putBoolean(PerProfilePrefKeys.automationKey(profile, KEY_MIXED_ALLOW_BUTTON), false)
                putBoolean(PerProfilePrefKeys.automationKey(profile, KEY_MIXED_ALLOW_SCHEDULE), single == Mode.SCHEDULE)
                putBoolean(PerProfilePrefKeys.automationKey(profile, KEY_MIXED_ALLOW_NFC), single == Mode.NFC)
                putBoolean(PerProfilePrefKeys.automationKey(profile, KEY_MIXED_ALLOW_QR), single == Mode.QR)
                putBoolean(PerProfilePrefKeys.automationKey(profile, KEY_MIXED_ALLOW_BARCODE), single == Mode.BARCODE)
                putBoolean(PerProfilePrefKeys.automationKey(profile, KEY_MIXED_ALLOW_PARTNER), single == Mode.PARTNER)
            }
        }
    }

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
        ensureMigrated(context)
        return Mode.MIXED
    }

    /** Applies [mode] as channel switches on the active profile. */
    fun setMode(context: Context, mode: Mode) {
        ensureMigrated(context)
        if (mode == Mode.MIXED) {
            prefs(context).edit(commit = true) { putString(KEY_AUTOMATION_MODE, Mode.MIXED.raw) }
        } else {
            migrateLegacySingleMode(context, currentProfile(context), mode)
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

    fun enabledChannels(context: Context, profile: String): List<Channel> = buildList {
        if (isButtonAllowed(context, profile)) add(Channel.BUTTON)
        if (isScheduleAllowed(context, profile)) add(Channel.SCHEDULE)
        if (isNfcAllowed(context, profile)) add(Channel.NFC)
        if (isQrChannelAllowed(context, profile)) add(Channel.QR)
        if (isBarcodeChannelAllowed(context, profile)) add(Channel.BARCODE)
        if (isPartnerAllowed(context, profile)) add(Channel.PARTNER)
    }

    /**
     * Turns a channel switch on or off for the active profile, unless that would leave nothing
     * that can turn protection off (only Emergency unlock). Returns false, with nothing changed,
     * when it refused.
     */
    fun setChannelAllowed(context: Context, channel: Channel, enabled: Boolean): Boolean =
        setChannelAllowed(context, currentProfile(context), channel, enabled)

    fun setChannelAllowed(
        context: Context,
        profile: String,
        channel: Channel,
        enabled: Boolean,
    ): Boolean {
        ensureMigrated(context)
        val before = isChannelStored(context, profile, channel)
        storeChannel(context, profile, channel, enabled)
        if (!enabled && enabledChannels(context, profile).isEmpty()) {
            storeChannel(context, profile, channel, before)
            return false
        }
        return true
    }

    private fun isChannelStored(context: Context, profile: String, channel: Channel): Boolean = when (channel) {
        Channel.BUTTON -> isMixedAllowButton(context, profile)
        Channel.SCHEDULE -> isMixedAllowSchedule(context, profile)
        Channel.NFC -> isMixedAllowNfc(context, profile)
        Channel.QR -> isMixedAllowQr(context, profile)
        Channel.BARCODE -> isMixedAllowBarcode(context, profile)
        Channel.PARTNER -> isMixedAllowPartner(context, profile)
    }

    private fun storeChannel(context: Context, profile: String, channel: Channel, enabled: Boolean) = when (channel) {
        Channel.BUTTON -> setMixedAllowButton(context, profile, enabled)
        Channel.SCHEDULE -> setMixedAllowSchedule(context, profile, enabled)
        Channel.NFC -> setMixedAllowNfc(context, profile, enabled)
        Channel.QR -> setMixedAllowQr(context, profile, enabled)
        Channel.BARCODE -> setMixedAllowBarcode(context, profile, enabled)
        Channel.PARTNER -> setMixedAllowPartner(context, profile, enabled)
    }

    fun isMixedMode(context: Context): Boolean = getMode(context) == Mode.MIXED

    fun isMixedAllowNfc(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowNfc }
        return isMixedAllowNfc(context, currentProfile(context))
    }

    fun isMixedAllowNfc(context: Context, profile: String): Boolean =
        isNfcSupported(context) && getProfileBool(context, profile, KEY_MIXED_ALLOW_NFC, true)

    fun setMixedAllowNfc(context: Context, enabled: Boolean) =
        setMixedAllowNfc(context, currentProfile(context), enabled)

    fun setMixedAllowNfc(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_NFC, enabled && isNfcSupported(context))
    }

    fun isMixedAllowQr(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowQr }
        return isMixedAllowQr(context, currentProfile(context))
    }

    fun isMixedAllowQr(context: Context, profile: String): Boolean =
        isCameraSupported(context) && getProfileBool(context, profile, KEY_MIXED_ALLOW_QR, true)

    fun setMixedAllowQr(context: Context, enabled: Boolean) =
        setMixedAllowQr(context, currentProfile(context), enabled)

    fun setMixedAllowQr(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_QR, enabled && isCameraSupported(context))
    }

    fun isMixedAllowBarcode(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowBarcode }
        return isMixedAllowBarcode(context, currentProfile(context))
    }

    fun isMixedAllowBarcode(context: Context, profile: String): Boolean =
        isCameraSupported(context) && getProfileBool(context, profile, KEY_MIXED_ALLOW_BARCODE, true)

    fun setMixedAllowBarcode(context: Context, enabled: Boolean) =
        setMixedAllowBarcode(context, currentProfile(context), enabled)

    fun setMixedAllowBarcode(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_BARCODE, enabled && isCameraSupported(context))
    }

    fun isMixedAllowPartner(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowPartner }
        return isMixedAllowPartner(context, currentProfile(context))
    }

    fun isMixedAllowPartner(context: Context, profile: String): Boolean =
        getProfileBool(context, profile, KEY_MIXED_ALLOW_PARTNER, false)

    fun setMixedAllowPartner(context: Context, enabled: Boolean) =
        setMixedAllowPartner(context, currentProfile(context), enabled)

    fun setMixedAllowPartner(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_PARTNER, enabled)
    }

    fun isMixedAllowSchedule(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowSchedule }
        return isMixedAllowSchedule(context, currentProfile(context))
    }

    fun isMixedAllowSchedule(context: Context, profile: String): Boolean =
        getProfileBool(context, profile, KEY_MIXED_ALLOW_SCHEDULE, true)

    fun setMixedAllowSchedule(context: Context, enabled: Boolean) =
        setMixedAllowSchedule(context, currentProfile(context), enabled)

    fun setMixedAllowSchedule(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_SCHEDULE, enabled)
    }

    fun isMixedAllowTile(context: Context): Boolean = isMixedAllowButton(context)

    fun setMixedAllowTile(context: Context, enabled: Boolean) {
        setMixedAllowButton(context, enabled)
    }

    fun isMixedAllowButton(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowButton }
        return isMixedAllowButton(context, currentProfile(context))
    }

    fun isMixedAllowButton(context: Context, profile: String): Boolean =
        getProfileBool(context, profile, KEY_MIXED_ALLOW_BUTTON, true)

    fun setMixedAllowButton(context: Context, enabled: Boolean) =
        setMixedAllowButton(context, currentProfile(context), enabled)

    fun setMixedAllowButton(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_BUTTON, enabled)
    }

    fun isButtonEnableAllowed(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowButtonEnable }
        return isButtonEnableAllowed(context, currentProfile(context))
    }

    fun isButtonEnableAllowed(context: Context, profile: String): Boolean =
        getProfileBool(context, profile, KEY_ALLOW_BUTTON_ENABLE, true)

    fun setButtonEnableAllowed(context: Context, enabled: Boolean) =
        setButtonEnableAllowed(context, currentProfile(context), enabled)

    fun setButtonEnableAllowed(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_ALLOW_BUTTON_ENABLE, enabled)
    }

    fun isMixedAllowAppPicking(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowAppPicking }
        return isMixedAllowAppPicking(context, currentProfile(context))
    }

    fun isMixedAllowAppPicking(context: Context, profile: String): Boolean =
        getProfileBool(context, profile, KEY_MIXED_ALLOW_APP_PICKING, true)

    fun setMixedAllowAppPicking(context: Context, enabled: Boolean) =
        setMixedAllowAppPicking(context, currentProfile(context), enabled)

    fun setMixedAllowAppPicking(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_APP_PICKING, enabled)
    }

    fun isMixedAllowProfileSwitching(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowProfileSwitching }
        return isMixedAllowProfileSwitching(context, currentProfile(context))
    }

    fun isMixedAllowProfileSwitching(context: Context, profile: String): Boolean =
        getProfileBool(context, profile, KEY_MIXED_ALLOW_PROFILE_SWITCHING, true)

    fun setMixedAllowProfileSwitching(context: Context, enabled: Boolean) =
        setMixedAllowProfileSwitching(context, currentProfile(context), enabled)

    fun setMixedAllowProfileSwitching(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_PROFILE_SWITCHING, enabled)
    }

    fun isMixedAllowScheduleEditing(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowScheduleEditing }
        return isMixedAllowScheduleEditing(context, currentProfile(context))
    }

    fun isMixedAllowScheduleEditing(context: Context, profile: String): Boolean =
        getProfileBool(context, profile, KEY_MIXED_ALLOW_SCHEDULE_EDITING, true)

    fun setMixedAllowScheduleEditing(context: Context, enabled: Boolean) =
        setMixedAllowScheduleEditing(context, currentProfile(context), enabled)

    fun setMixedAllowScheduleEditing(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_SCHEDULE_EDITING, enabled)
    }

    fun isMixedAllowNfcTagWriting(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.allowNfcTagWriting }
        return isMixedAllowNfcTagWriting(context, currentProfile(context))
    }

    fun isMixedAllowNfcTagWriting(context: Context, profile: String): Boolean =
        isNfcSupported(context) && getProfileBool(context, profile, KEY_MIXED_ALLOW_NFC_TAG_WRITING, true)

    fun setMixedAllowNfcTagWriting(context: Context, enabled: Boolean) =
        setMixedAllowNfcTagWriting(context, currentProfile(context), enabled)

    fun setMixedAllowNfcTagWriting(context: Context, profile: String, enabled: Boolean) {
        putProfileBool(context, profile, KEY_MIXED_ALLOW_NFC_TAG_WRITING, enabled && isNfcSupported(context))
    }

    fun isScheduleAllowed(context: Context): Boolean {
        ensureMigrated(context)
        return isMixedAllowSchedule(context)
    }

    fun isScheduleAllowed(context: Context, profile: String): Boolean {
        ensureMigrated(context)
        return isMixedAllowSchedule(context, profile)
    }

    fun isNfcAllowed(context: Context): Boolean {
        if (!isNfcSupported(context)) return false
        ensureMigrated(context)
        return isMixedAllowNfc(context)
    }

    fun isNfcAllowed(context: Context, profile: String): Boolean {
        if (!isNfcSupported(context)) return false
        ensureMigrated(context)
        return isMixedAllowNfc(context, profile)
    }

    // Pure capability check for QR based only on the selected control mode.
    fun isQrChannelAllowed(context: Context): Boolean {
        if (!isCameraSupported(context)) return false
        ensureMigrated(context)
        return isMixedAllowQr(context)
    }

    fun isQrChannelAllowed(context: Context, profile: String): Boolean {
        if (!isCameraSupported(context)) return false
        ensureMigrated(context)
        return isMixedAllowQr(context, profile)
    }

    fun isQrAllowed(context: Context): Boolean = isQrChannelAllowed(context)

    fun isQrAllowed(context: Context, profile: String): Boolean = isQrChannelAllowed(context, profile)

    fun shouldShowQrTools(context: Context): Boolean = isQrChannelAllowed(context)

    fun isBarcodeChannelAllowed(context: Context): Boolean {
        if (!isCameraSupported(context)) return false
        ensureMigrated(context)
        return isMixedAllowBarcode(context)
    }

    fun isBarcodeChannelAllowed(context: Context, profile: String): Boolean {
        if (!isCameraSupported(context)) return false
        ensureMigrated(context)
        return isMixedAllowBarcode(context, profile)
    }

    fun isBarcodeAllowed(context: Context): Boolean = isBarcodeChannelAllowed(context)

    fun isBarcodeAllowed(context: Context, profile: String): Boolean = isBarcodeChannelAllowed(context, profile)

    /** A code from the partner's authenticator app may turn protection off. Works offline. */
    fun isPartnerAllowed(context: Context): Boolean {
        ensureMigrated(context)
        return isMixedAllowPartner(context)
    }

    fun isPartnerAllowed(context: Context, profile: String): Boolean {
        ensureMigrated(context)
        return isMixedAllowPartner(context, profile)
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
     */
    fun isButtonAllowed(context: Context): Boolean {
        ensureMigrated(context)
        return isMixedAllowButton(context)
    }

    fun isButtonAllowed(context: Context, profile: String): Boolean {
        ensureMigrated(context)
        return isMixedAllowButton(context, profile)
    }

    fun canButtonEnable(context: Context): Boolean =
        isButtonAllowed(context) || isButtonEnableAllowed(context)

    fun canButtonEnable(context: Context, profile: String): Boolean =
        isButtonAllowed(context, profile) || isButtonEnableAllowed(context, profile)

    fun isNfcExclusiveControlActive(context: Context): Boolean {
        ensureMigrated(context)
        return isMixedAllowNfc(context) &&
            !isMixedAllowSchedule(context) &&
            !isMixedAllowQr(context) &&
            !isMixedAllowBarcode(context) &&
            !isMixedAllowPartner(context) &&
            !isMixedAllowButton(context)
    }

    fun isNfcExclusiveControlActive(context: Context, profile: String): Boolean {
        ensureMigrated(context)
        return isMixedAllowNfc(context, profile) &&
            !isMixedAllowSchedule(context, profile) &&
            !isMixedAllowQr(context, profile) &&
            !isMixedAllowBarcode(context, profile) &&
            !isMixedAllowPartner(context, profile) &&
            !isMixedAllowButton(context, profile)
    }

    /**
     * Optional exception while LoqIn is enabled.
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
     */
    fun isScheduleEditingAllowedWhileEnabled(context: Context): Boolean =
        isMixedAllowScheduleEditing(context)

    /**
     * Optional exception while LoqIn is enabled.
     */
    fun isNfcTagWritingAllowedWhileEnabled(context: Context): Boolean =
        isMixedAllowNfcTagWriting(context)

    fun isUninstallFrictionEnabled(context: Context): Boolean =
        getBool(context, KEY_UNINSTALL_FRICTION, false)

    fun setUninstallFrictionEnabled(context: Context, enabled: Boolean) {
        putBool(context, KEY_UNINSTALL_FRICTION, enabled)
        ManagedDevicePolicyHelper.syncSelfUninstallBlock(context)
    }

    fun onProfileRemoved(context: Context, profile: String) {
        ensureMigrated(context)
        prefs(context).edit(commit = true) {
            PROFILE_SCOPED_KEYS.forEach { baseKey ->
                remove(PerProfilePrefKeys.automationKey(profile, baseKey))
            }
        }
    }

    fun onProfileRenamed(context: Context, oldProfile: String, newProfile: String) {
        ensureMigrated(context)
        val sp = prefs(context)
        val (writes, removals) = PerProfilePrefKeys.planProfileRename(
            oldProfile = oldProfile,
            newProfile = newProfile,
            baseKeys = PROFILE_SCOPED_KEYS,
            hasKey = { sp.contains(it) },
            readBool = { k, d -> sp.getBoolean(k, d) },
            scopedKeyFor = PerProfilePrefKeys::automationKey,
        )
        if (writes.isEmpty() && removals.isEmpty()) return
        sp.edit(commit = true) {
            writes.forEach { (k, v) -> putBoolean(k, v) }
            removals.forEach { remove(it) }
        }
    }

    fun copyProfile(context: Context, fromProfile: String, toProfile: String) {
        ensureMigrated(context)
        val sp = prefs(context)
        val writes = PerProfilePrefKeys.planProfileCopy(
            fromProfile = fromProfile,
            toProfile = toProfile,
            baseKeys = PROFILE_SCOPED_KEYS,
            hasKey = { sp.contains(it) },
            readBool = { k, d -> sp.getBoolean(k, d) },
            scopedKeyFor = PerProfilePrefKeys::automationKey,
        )
        if (writes.isEmpty()) return
        sp.edit(commit = true) {
            writes.forEach { (k, v) -> putBoolean(k, v) }
        }
    }

    private fun getProfileBool(
        context: Context,
        profile: String,
        baseKey: String,
        defaultValue: Boolean,
    ): Boolean {
        ensureMigrated(context)
        return prefs(context).getBoolean(PerProfilePrefKeys.automationKey(profile, baseKey), defaultValue)
    }

    private fun putProfileBool(
        context: Context,
        profile: String,
        baseKey: String,
        value: Boolean,
    ) {
        ensureMigrated(context)
        prefs(context).edit(commit = true) {
            putBoolean(PerProfilePrefKeys.automationKey(profile, baseKey), value)
        }
        if (PerProfilePrefKeys.sanitizeProfile(profile) == PerProfilePrefKeys.sanitizeProfile(currentProfile(context))) {
            ActiveSessionControlStore.onRecoverySettingChanged(context)
        }
    }

    private fun getBool(context: Context, key: String, defaultValue: Boolean): Boolean {
        return prefs(context).getBoolean(key, defaultValue)
    }

    private fun putBool(context: Context, key: String, value: Boolean) {
        prefs(context).edit(commit = true) { putBoolean(key, value) }
    }
}
