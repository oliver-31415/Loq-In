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

package com.oliver.loqin.nfc

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.tech.Ndef
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import com.oliver.loqin.R
import com.oliver.loqin.blocking.BlockingRuntime
import com.oliver.loqin.data.prefs.AppLogStore
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.data.prefs.BlockingToggleKeys
import com.oliver.loqin.data.prefs.NfcDiagnosticsStore
import com.oliver.loqin.data.prefs.NfcScanCountStore
import com.oliver.loqin.data.prefs.NfcTempDisableLimiterStore
import com.oliver.loqin.data.prefs.NfcUidPairingStore
import com.oliver.loqin.data.prefs.QrTempActionLimiterStore
import com.oliver.loqin.data.prefs.ScanCodeStore
import com.oliver.loqin.data.prefs.ScanActionHistoryStore
import com.oliver.loqin.data.prefs.ProfileStore
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.oliver.loqin.data.prefs.TempEnableCountStore
import com.oliver.loqin.data.prefs.TempPauseStore
import com.oliver.loqin.feature.qr.QrScanActivity
import com.oliver.loqin.feature.settings.ControlModeGuidance
import com.oliver.loqin.ui.ThemeUtils
import com.oliver.loqin.ui.dialog.ClockDurationDialSheet
import com.oliver.loqin.util.ScanFeedback
import com.oliver.loqin.ui.EdgeToEdgeUtils

/**
 * NFC/deep-link entry point.
 * Supported formats:
 *   Canonical: loqin://action?type=<action>[&duration=<minutes|ask>][&profile=<Profile>]
 *   Legacy: loqin://switch/<action> and loqin://profile/<Profile>/<action>
 */
class NfcEntryActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeUtils.applyAccentTheme(this)
        super.onCreate(savedInstanceState)
        EdgeToEdgeUtils.enableEdgeToEdgeOnly(this)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val tag = intent?.let {
            IntentCompat.getParcelableExtra(it, NfcAdapter.EXTRA_TAG, android.nfc.Tag::class.java)
        }

        // If an NFC tag parcelable exists, this came from NFC.
        // QR scanner routes here via deep-link without EXTRA_TAG.
        val fromNfc = tag != null

        // A foreground NFC writer owns NFC while its waiting screen is alive.
        // If Android delivers a manifest-dispatch intent during the tiny resume/reader-mode handoff window, swallow it here instead of treating the tag as a normal LoqIn action and showing "not linked".
        if (fromNfc && NfcWriteWaitingActivity.isWriteSessionActive()) {
            AppLogStore.append(this, "NFC", "Ignored normal NFC dispatch while writer session is active")
            finish()
            return
        }

        val rawScanSource = intent?.getStringExtra(QrScanActivity.EXTRA_SCAN_SOURCE)
        val trustedScanSource = if (!fromNfc && isTrustedInternalScanDispatch(intent, rawScanSource)) {
            rawScanSource
        } else {
            null
        }
        val fromBarcode = trustedScanSource == "barcode"
        val fromQr = trustedScanSource == "qr"

        if (fromNfc) {
            NfcDiagnosticsStore.recordIntentReceived(
                context = this,
                intentAction = intent.action,
                uidHex = NfcTagUid.uidHex(tag),
                techList = tag?.techList?.toList().orEmpty(),
                uri = intent.data?.toString(),
            )
            if (NfcRecentWriteGuard.shouldIgnore(this, tag)) {
                NfcDiagnosticsStore.recordFailure(this, "post_write_rebound_ignored")
                AppLogStore.append(this, "NFC", "Ignored immediate post-write tag rebound")
                finish()
                return
            }
        }

        // NfcEntryActivity is exported for Android's NFC dispatch system.
        // Do not treat arbitrary non-NFC ACTION_VIEW launches as trusted QR/barcode scans.
        // In-app QR/barcode dispatches must carry a one-time token created by LoqIn.
        if (!fromNfc && !fromQr && !fromBarcode) {
            toast(
                getString(
                    R.string.nfc_action_error_fmt,
                    getString(R.string.nfc_error_invalid_or_missing_uri)
                )
            )
            finish()
            return
        }

        // QR/barcode are trusted internal scans, so their control-mode gate can run immediately.
        // NFC is different: Android may dispatch unrelated contactless cards and other tags to this activity.
        // Resolve a real Loq In action or paired UID first so those foreign tags stay silent instead of producing a misleading control-mode warning.
        val incomingTargetProfile = (NfcSchema.parseCommandUri(intent?.data) as? NfcSchema.ProfileCommand)?.profile
        val scanTargetProfile = resolveInactiveTargetGateProfile(incomingTargetProfile)
        val barcodeAllowed = scanTargetProfile?.let { AutomationModeStore.isBarcodeAllowed(this, it) }
            ?: AutomationModeStore.isBarcodeAllowed(this)
        if (fromBarcode && !barcodeAllowed) {
            ControlModeGuidance.show(
                activity = this,
                source = "Barcode",
                blockedMessageRes = R.string.mode_blocked_barcode_action,
                finishOnDismiss = true,
            )
            return
        }
        val qrAllowed = scanTargetProfile?.let { AutomationModeStore.isQrAllowed(this, it) }
            ?: AutomationModeStore.isQrAllowed(this)
        if (fromQr && !qrAllowed) {
            ControlModeGuidance.show(
                activity = this,
                source = "QR",
                blockedMessageRes = R.string.mode_blocked_qr_action,
                finishOnDismiss = true,
            )
            return
        }

        val writtenData = extractLoqInUri(intent)
        val pairedOverrideData = if (fromNfc) resolvePairedWritableTagAction(tag) else null
        val data: Uri? = pairedOverrideData ?: writtenData
        if (fromNfc && data != null) {
            NfcDiagnosticsStore.recordResolvedUri(this, data.toString())
            if (pairedOverrideData != null) {
                AppLogStore.append(
                    this,
                    "NFC",
                    "Paired writable tag action override uri=$pairedOverrideData",
                )
            }
        }
        val command = NfcSchema.parseCommandUri(data)
        if (data == null || command == null) {
            if (fromNfc) {
                // UID-only paired tags are only used as a fallback for tags without a written LoqIn action.
                // Written loqin:// NFC action tags work without pairing as long as NFC control is allowed.
                val sp = PreferenceManager.getDefaultSharedPreferences(this)
                val pairedUidsEnabled = sp.getBoolean(BlockingToggleKeys.KEY_ENABLE_PAIRED_UIDS, false)
                val pairedUids = if (pairedUidsEnabled) NfcUidPairingStore.getEnabledPairedUidsHex(this) else emptySet()
                val seenUid = NfcTagUid.normalizeUidHex(NfcTagUid.uidHex(tag))
                if (pairedUidsEnabled && pairedUids.isNotEmpty() && seenUid.isNotBlank() &&
                    pairedUids.any { it.equals(seenUid, ignoreCase = true) } &&
                    NfcUidPairingStore.supportsUidOnlyAction(this, seenUid)) {
                    if (!AutomationModeStore.isNfcAllowed(this)) {
                        NfcDiagnosticsStore.recordFailure(this, "nfc_channel_disabled")
                        ControlModeGuidance.show(
                            activity = this,
                            source = "NFC",
                            blockedMessageRes = R.string.mode_blocked_nfc_action,
                            finishOnDismiss = true,
                        )
                        return
                    }
                    NfcScanCountStore.incrementToday(this)
                    val finishAfterHandling = handlePairedUidAction(tag, seenUid)
                    if (finishAfterHandling) {
                        finish()
                    }
                    return
                }

                val reason = when {
                    !pairedUidsEnabled -> "no_loqin_action_paired_tags_disabled"
                    pairedUids.isEmpty() -> "no_loqin_action_no_paired_tags"
                    seenUid.isBlank() -> "no_loqin_action_no_uid"
                    pairedUids.none { it.equals(seenUid, ignoreCase = true) } -> "no_loqin_action_uid_not_paired"
                    else -> "no_loqin_action_uid_action_disabled"
                }
                NfcDiagnosticsStore.recordIgnoredTag(this, reason)
                AppLogStore.append(this, "NFC", "Ignored unrelated/unpaired NFC tag: $reason")
                finish()
                return
            }

            val source = if (fromBarcode) "Barcode" else "QR"
            val incomingUri = intent?.data
            val incomingLoqInUri = incomingUri?.scheme?.equals("loqin", ignoreCase = true) == true
            val reason = when {
                incomingLoqInUri -> "unsupported_action"
                incomingUri != null -> "invalid_payload"
                else -> "not_linked"
            }
            val message = when {
                incomingLoqInUri -> getString(R.string.scan_error_unsupported_action)
                incomingUri != null -> getString(R.string.scan_error_invalid_payload)
                fromBarcode -> getString(R.string.scan_error_barcode_not_linked)
                else -> getString(R.string.scan_error_qr_not_linked)
            }
            ScanFeedback.error(this, source, reason, message)
            finish()
            return
        }

        // loqin:// links are public: an unmanaged QR/barcode (or external link) must carry this
        // install's secret, otherwise any QR generator could produce a working "disable" code.
        if (!fromNfc && !isManagedScanDispatch(fromBarcode) && !LoqInCodeSecret.isSigned(this, data)) {
            ScanFeedback.error(
                this,
                if (fromBarcode) "Barcode" else "QR",
                "unsigned_code",
                getString(R.string.scan_error_code_not_from_this_install),
                long = true,
            )
            finish()
            return
        }

        if (fromNfc) {
            // At this point NFC has been positively identified as a Loq In action.
            // Only now should the selected control mode be allowed to reject it with user-visible feedback.
            val nfcTargetProfile = resolveInactiveTargetGateProfile((command as? NfcSchema.ProfileCommand)?.profile)
            val nfcAllowed = nfcTargetProfile?.let { AutomationModeStore.isNfcAllowed(this, it) }
                ?: AutomationModeStore.isNfcAllowed(this)
            if (!nfcAllowed) {
                NfcDiagnosticsStore.recordFailure(this, "nfc_channel_disabled")
                ControlModeGuidance.show(
                    activity = this,
                    source = "NFC",
                    blockedMessageRes = R.string.mode_blocked_nfc_action,
                    finishOnDismiss = true,
                )
                return
            }
            NfcScanCountStore.incrementToday(this)
        }

        when (command) {
            is NfcSchema.GlobalCommand -> NfcDiagnosticsStore.recordResolvedAction(this, command.action)
            is NfcSchema.ProfileCommand -> NfcDiagnosticsStore.recordResolvedAction(this, command.action, command.profile)
        }

        val finishAfterHandling = when (command) {
            is NfcSchema.GlobalCommand -> handleGlobalAction(command.action, tag, fromNfc, fromBarcode, data.toString())
            is NfcSchema.ProfileCommand -> handleProfileAction(command.profile, command.action, tag, fromNfc, fromBarcode, data.toString())
        }

        if (finishAfterHandling) finish()
    }

    /** A code the user linked in My keys and codes; its stored action is trusted as-is. */
    private fun isManagedScanDispatch(fromBarcode: Boolean): Boolean {
        val raw = intent?.getStringExtra(EXTRA_MANAGED_SCAN_RAW_VALUE)?.takeIf { it.isNotBlank() } ?: return false
        val kind = if (fromBarcode) ScanCodeStore.Kind.BARCODE else ScanCodeStore.Kind.QR
        return ScanCodeStore.findEntry(this, kind, raw) != null
    }

    private fun resolvePairedWritableTagAction(tag: android.nfc.Tag?): Uri? {
        tag ?: return null
        val sp = PreferenceManager.getDefaultSharedPreferences(this)
        if (!sp.getBoolean(BlockingToggleKeys.KEY_ENABLE_PAIRED_UIDS, false)) {
            return null
        }

        val uidHex = NfcTagUid.normalizeUidHex(NfcTagUid.uidHex(tag))
        if (uidHex.isBlank() || uidHex !in NfcUidPairingStore.getEnabledPairedUidsHex(this)) {
            return null
        }

        val meta = NfcUidPairingStore.getTagMeta(this, uidHex)
        if (meta.tagKind != NfcUidPairingStore.TagKind.WRITABLE) {
            return null
        }

        return buildPairedTagActionUri(meta)
    }

    private fun isTrustedInternalScanDispatch(intent: Intent?, source: String?): Boolean {
        if (source != "qr" && source != "barcode") {
            return false
        }
        val token = intent?.getStringExtra(InternalScanDispatchGuard.EXTRA_TOKEN)
        return InternalScanDispatchGuard.consume(this, source, token)
    }

    private fun extractLoqInUri(intent: Intent?): Uri? {
        val direct = intent?.data
        if (
            NfcSchema.isSupportedCommandUri(direct)
        ) {
            return direct
        }

        val rawMessages: Array<NdefMessage>? = intent?.let { src ->
            IntentCompat.getParcelableArrayExtra(
                src,
                NfcAdapter.EXTRA_NDEF_MESSAGES,
                NdefMessage::class.java
            )?.filterIsInstance<NdefMessage>()?.toTypedArray()
        }

        rawMessages
            ?.asSequence()
            ?.flatMap { message -> message.records.asSequence() }
            ?.mapNotNull { record ->
                try {
                    record.toUri()
                } catch (_: Throwable) {
                    null
                }
            }
            ?.firstOrNull { uri ->
                NfcSchema.isSupportedCommandUri(uri)
            }
            ?.let { return it }

        val tag = intent?.let {
            IntentCompat.getParcelableExtra(it, NfcAdapter.EXTRA_TAG, android.nfc.Tag::class.java)
        }

        val ndef = tag?.let { Ndef.get(it) } ?: return null
        return try {
            ndef.connect()
            val message = ndef.cachedNdefMessage ?: ndef.ndefMessage
            message
                ?.records
                ?.asSequence()
                ?.mapNotNull { record ->
                    try {
                        record.toUri()
                    } catch (_: Throwable) {
                        null
                    }
                }
                ?.firstOrNull { uri ->
                    NfcSchema.isSupportedCommandUri(uri)
                }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { ndef.close() }
        }
    }

    private fun buildPairedTagActionUri(meta: NfcUidPairingStore.TagMeta): Uri? {
        val action = when (meta.action) {
            NfcUidPairingStore.PairedTagAction.USE_WRITTEN -> return null
            NfcUidPairingStore.PairedTagAction.TOGGLE -> "toggle"
            NfcUidPairingStore.PairedTagAction.DISABLE -> "disable"
            NfcUidPairingStore.PairedTagAction.ENABLE -> "enable"
            NfcUidPairingStore.PairedTagAction.TEMP_DISABLE -> {
                if (meta.askDurationWhenScanned) {
                    "temp_disable"
                } else {
                    "temp_disable${meta.durationMinutes}"
                }
            }
            NfcUidPairingStore.PairedTagAction.TEMP_ENABLE -> {
                if (meta.askDurationWhenScanned) {
                    "temp_enable"
                } else {
                    "temp_enable${meta.durationMinutes}"
                }
            }
        }
        val rawUri = if (meta.actionProfile.isNullOrBlank()) {
            NfcSchema.uriForGlobalAction(action)
        } else {
            NfcSchema.uriForProfileAction(meta.actionProfile, action)
        }
        return rawUri.toUri()
    }

    private fun handlePairedUidAction(
        tag: android.nfc.Tag?,
        uidHex: String,
    ): Boolean {
        val data = buildPairedTagActionUri(NfcUidPairingStore.getTagMeta(this, uidHex))
            ?: return true
        val command = NfcSchema.parseCommandUri(data) ?: return true

        when (command) {
            is NfcSchema.GlobalCommand -> {
                NfcDiagnosticsStore.recordResolvedAction(this, command.action)
            }
            is NfcSchema.ProfileCommand -> {
                NfcDiagnosticsStore.recordResolvedAction(this, command.action, command.profile)
            }
        }

        return when (command) {
            is NfcSchema.GlobalCommand -> {
                handleGlobalAction(
                    action = command.action,
                    tag = tag,
                    fromNfc = true,
                    fromBarcode = false,
                    rawActionUri = data.toString(),
                )
            }
            is NfcSchema.ProfileCommand -> {
                handleProfileAction(
                    profile = command.profile,
                    action = command.action,
                    tag = tag,
                    fromNfc = true,
                    fromBarcode = false,
                    rawActionUri = data.toString(),
                )
            }
        }
    }

    private fun handleGlobalAction(
        action: String,
        tag: android.nfc.Tag?,
        fromNfc: Boolean,
        fromBarcode: Boolean,
        rawActionUri: String,
    ): Boolean {
        val sourceLogTag = scanSourceLogTag(fromNfc, fromBarcode)
        AppLogStore.append(this, sourceLogTag, "Tag scanned")
        AppLogStore.append(this, sourceLogTag, "Tag resolved action=$action profile=-")

        when {
            action in listOf("start", "enable", "on", "activate") -> {
                if (SwitchModeStore.isEnabled(this)) {
                    ScanFeedback.noop(
                        this,
                        sourceLogTag,
                        "already_enabled",
                        getString(R.string.nfc_feedback_already_started, getString(R.string.app_name)),
                    )
                    return true
                }
                SwitchModeStore.setEnabled(this, true)
                BlockingRuntime.ensureRunning(this)
                appendScanActionApplied(sourceLogTag, "enable")
                toast(getString(R.string.nfc_feedback_started, getString(R.string.app_name)))
            }

            action in listOf("stop", "disable", "off") -> {
                if (!SwitchModeStore.isEnabled(this)) {
                    ScanFeedback.noop(
                        this,
                        sourceLogTag,
                        "already_disabled",
                        getString(R.string.nfc_feedback_already_stopped, getString(R.string.app_name)),
                    )
                    return true
                }
                if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) {
                    return true
                }
                SwitchModeStore.setEnabled(this, false, allowNfcBypass = true)
                BlockingRuntime.stop(this)
                appendScanActionApplied(sourceLogTag, "disable")
                toast(getString(R.string.nfc_feedback_stopped, getString(R.string.app_name)))
            }

            action == "toggle" -> {
                val enabled = SwitchModeStore.isEnabled(this)
                if (enabled) {
                    if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) {
                        return true
                    }
                    SwitchModeStore.setEnabled(this, false, allowNfcBypass = true)
                    BlockingRuntime.stop(this)
                    appendScanActionApplied(sourceLogTag, "disable", request = "toggle")
                    toast(getString(R.string.nfc_feedback_stopped, getString(R.string.app_name)))
                } else {
                    SwitchModeStore.setEnabled(this, true)
                    BlockingRuntime.ensureRunning(this)
                    appendScanActionApplied(sourceLogTag, "enable", request = "toggle")
                    toast(getString(R.string.nfc_feedback_started, getString(R.string.app_name)))
                }
            }

            action.startsWith("temp_enable") -> {
                if (action == "temp_enable") {
                    showTempEnableDurationDialog(getString(R.string.app_name)) { durationMs ->
                        SwitchModeStore.setTemporarilyEnabled(this, durationMs)
                        BlockingRuntime.ensureRunning(this)
                        TempEnableCountStore.incrementToday(this)
                        appendScanActionApplied(sourceLogTag, "temp_enable", durationMs = durationMs, request = "ask")
                        toast(getString(R.string.nfc_feedback_started, getString(R.string.app_name)))
                    }
                    return false
                }

                val durationMs = resolveTempDurationMs(action, prefix = "temp_enable")
                SwitchModeStore.setTemporarilyEnabled(this, durationMs)
                BlockingRuntime.ensureRunning(this)
                TempEnableCountStore.incrementToday(this)
                appendScanActionApplied(sourceLogTag, "temp_enable", durationMs = durationMs)
                toast(getString(R.string.nfc_feedback_started, getString(R.string.app_name)))
            }

            action.startsWith("temp_disable") -> {
                if (action == "temp_disable") {
                    val profileName = ProfileStore.getCurrent(this).orEmpty().trim().ifEmpty { "Default" }
                    val maxMinutes = tempDisableMaxMinutes(profileName)
                    if (maxMinutes <= 0) {
                        showNoBreakAllowance(profileName)
                        finish()
                        return false
                    }
                    showTempDurationDialog(
                        label = getString(R.string.app_name),
                        messageRes = R.string.temp_disable_duration_message,
                        maxMinutes = maxMinutes
                    ) { durationMs ->
                        if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) return@showTempDurationDialog
                        SwitchModeStore.setTemporarilyDisabled(this, durationMs)
                        BlockingRuntime.ensureRunning(this)
                        appendScanActionApplied(sourceLogTag, "temp_disable", durationMs = durationMs, request = "ask")
                        toast(getString(R.string.nfc_feedback_stopped, getString(R.string.app_name)))
                    }
                    return false
                }
                if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) {
                    return true
                }
                val durationMs = resolveTempDurationMs(action, prefix = "temp_disable")
                SwitchModeStore.setTemporarilyDisabled(this, durationMs)
                BlockingRuntime.ensureRunning(this)
                appendScanActionApplied(sourceLogTag, "temp_disable", durationMs = durationMs)
                toast(getString(R.string.nfc_feedback_stopped, getString(R.string.app_name)))
            }

            action.startsWith("reentry") -> {
                if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) {
                    return true
                }
                val durationMs = resolveTempDurationMs(action, prefix = "reentry")
                SwitchModeStore.setTemporarilyDisabled(this, durationMs)
                BlockingRuntime.ensureRunning(this)
                appendScanActionApplied(sourceLogTag, "temp_disable", durationMs = durationMs, request = action)
                toast(getString(R.string.nfc_feedback_stopped, getString(R.string.app_name)))
            }

            action.startsWith("emergency_disable") -> {
                appendScanActionApplied(sourceLogTag, "emergency_disable")
                toast(getString(R.string.nfc_action_emergency_tag_removed))
            }

            else -> {
                if (fromNfc) {
                    NfcDiagnosticsStore.recordFailure(this, "unknown_action")
                }
                ScanFeedback.error(
                    this,
                    scanSourceLogTag(fromNfc, fromBarcode),
                    "unsupported_action",
                    getString(R.string.scan_error_unsupported_action),
                )
            }
        }
        return true
    }

    private fun handleProfileAction(
        profile: String,
        action: String,
        tag: android.nfc.Tag?,
        fromNfc: Boolean,
        fromBarcode: Boolean,
        rawActionUri: String,
    ): Boolean {
        val sourceLogTag = scanSourceLogTag(fromNfc, fromBarcode)
        AppLogStore.append(this, sourceLogTag, "Tag scanned")

        if (profile.isBlank()) {
            if (fromNfc) {
                NfcDiagnosticsStore.recordFailure(this, "missing_profile")
            }
            ScanFeedback.error(
                this,
                sourceLogTag,
                "profile_missing",
                getString(R.string.nfc_action_error_fmt, getString(R.string.nfc_error_missing_profile)),
            )
            return true
        }

        val allProfiles = ProfileStore.getProfiles(this)
        if (!allProfiles.contains(profile)) {
            if (fromNfc) {
                NfcDiagnosticsStore.recordFailure(this, "unknown_profile")
            }
            ScanFeedback.error(
                this,
                sourceLogTag,
                "profile_not_found",
                getString(R.string.nfc_action_error_fmt, getString(R.string.nfc_error_unknown_profile_fmt, profile)),
            )
            return true
        }

        AppLogStore.append(this, sourceLogTag, "Tag resolved action=$action profile=$profile")

        when {
            action in listOf("start", "enable", "on", "activate") -> {
                if (SwitchModeStore.isEnabled(this) && ProfileStore.getCurrent(this) == profile) {
                    ScanFeedback.noop(
                        this,
                        sourceLogTag,
                        "already_enabled",
                        getString(R.string.nfc_feedback_already_started, profile),
                    )
                    return true
                }
                ProfileStore.setCurrent(this, profile)
                SwitchModeStore.setEnabled(this, true)
                BlockingRuntime.ensureRunning(this)
                appendScanActionApplied(sourceLogTag, action, profile)
                toast(getString(R.string.nfc_feedback_started, profile))
            }

            // Profile disable should NOT disable LoqIn globally unless that profile is currently active.
            action in listOf("stop", "disable", "off") -> {
                val current = ProfileStore.getCurrent(this)
                if (current == profile) {
                    if (SwitchModeStore.isEnabled(this) && !consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) {
                        return true
                    }
                    SwitchModeStore.setEnabled(this, false, allowNfcBypass = true)
                    BlockingRuntime.stop(this)
                    appendScanActionApplied(sourceLogTag, action, profile)
                    toast(getString(R.string.nfc_feedback_stopped, profile))
                } else {
                    ScanFeedback.noop(
                        this,
                        sourceLogTag,
                        "profile_not_active",
                        getString(R.string.nfc_error_profile_not_active_nothing_to_disable_fmt, profile),
                    )
                }
            }

            /**
             * Improved toggle semantics:
             * - If LoqIn is off -> enable and select this profile
             * - If LoqIn is on and this profile is active -> disable
             * - If LoqIn is on and another profile is active -> switch profile (keep enabled)
             */
            action == "toggle" -> {
                val enabled = SwitchModeStore.isEnabled(this)
                val current = ProfileStore.getCurrent(this)

                if (!enabled) {
                    ProfileStore.setCurrent(this, profile)
                    SwitchModeStore.setEnabled(this, true)
                    BlockingRuntime.ensureRunning(this)
                    appendScanActionApplied(sourceLogTag, "enable", profile, request = "toggle")
                    toast(getString(R.string.nfc_feedback_started, profile))
                    return true
                }

                if (current == profile) {
                    if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) {
                        return true
                    }
                    SwitchModeStore.setEnabled(this, false, allowNfcBypass = true)
                    BlockingRuntime.stop(this)
                    appendScanActionApplied(sourceLogTag, "disable", profile, request = "toggle")
                    toast(getString(R.string.nfc_feedback_stopped, profile))
                } else {
                    ProfileStore.setCurrent(this, profile)
                    BlockingRuntime.ensureRunning(this)
                    appendScanActionApplied(sourceLogTag, "toggle", profile, request = "switch_profile")
                    toast(getString(R.string.nfc_feedback_started, profile))
                }
            }

            action.startsWith("temp_enable") -> {
                val previousProfile = ProfileStore.getCurrent(this)
                if (action == "temp_enable") {
                    showTempEnableDurationDialog(profile) { durationMs ->
                        ProfileStore.setCurrent(this, profile)
                        SwitchModeStore.setTemporarilyEnabled(
                            this,
                            durationMs,
                            previousProfileOverride = previousProfile,
                            targetProfileForLog = profile
                        )
                        BlockingRuntime.ensureRunning(this)
                        TempEnableCountStore.incrementToday(this)
                        appendScanActionApplied(sourceLogTag, action, profile, durationMs = durationMs, request = "ask")
                        toast(getString(R.string.nfc_feedback_started, profile))
                    }
                    return false
                }

                val durationMs = resolveTempDurationMs(action, prefix = "temp_enable")
                ProfileStore.setCurrent(this, profile)
                SwitchModeStore.setTemporarilyEnabled(
                    this,
                    durationMs,
                    previousProfileOverride = previousProfile,
                    targetProfileForLog = profile
                )
                BlockingRuntime.ensureRunning(this)
                TempEnableCountStore.incrementToday(this)
                appendScanActionApplied(sourceLogTag, action, profile, durationMs = durationMs)
                toast(getString(R.string.nfc_feedback_started, profile))
            }

            action.startsWith("temp_disable") -> {
                val current = ProfileStore.getCurrent(this)
                if (current == profile) {
                    if (action == "temp_disable") {
                        val maxMinutes = tempDisableMaxMinutes(profile)
                        if (maxMinutes <= 0) {
                            showNoBreakAllowance(profile)
                            finish()
                            return false
                        }
                        showTempDurationDialog(
                            label = profile,
                            messageRes = R.string.temp_disable_duration_message,
                            maxMinutes = maxMinutes
                        ) { durationMs ->
                            if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) return@showTempDurationDialog
                            SwitchModeStore.setTemporarilyDisabled(this, durationMs)
                            BlockingRuntime.ensureRunning(this)
                            appendScanActionApplied(sourceLogTag, action, profile, durationMs = durationMs, request = "ask")
                            toast(getString(R.string.nfc_feedback_stopped, profile))
                        }
                        return false
                    }
                    if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) {
                        return true
                    }
                    val durationMs = resolveTempDurationMs(action, prefix = "temp_disable")
                    SwitchModeStore.setTemporarilyDisabled(this, durationMs)
                    BlockingRuntime.ensureRunning(this)
                    appendScanActionApplied(sourceLogTag, "temp_disable", profile, durationMs = durationMs)
                    toast(getString(R.string.nfc_feedback_stopped, profile))
                } else {
                    ScanFeedback.noop(
                        this,
                        sourceLogTag,
                        "profile_not_active",
                        getString(R.string.nfc_error_profile_not_active_nothing_to_disable_fmt, profile),
                    )
                }
            }

            action.startsWith("reentry") -> {
                val current = ProfileStore.getCurrent(this)
                if (current == profile) {
                    if (!consumeScanUnlockQuotaIfNeeded(tag, fromNfc, fromBarcode, rawActionUri)) {
                        return true
                    }
                    val durationMs = resolveTempDurationMs(action, prefix = "reentry")
                    SwitchModeStore.setTemporarilyDisabled(this, durationMs)
                    BlockingRuntime.ensureRunning(this)
                    appendScanActionApplied(sourceLogTag, "temp_disable", profile, durationMs = durationMs, request = action)
                    toast(getString(R.string.nfc_feedback_stopped, profile))
                } else {
                    ScanFeedback.noop(
                        this,
                        sourceLogTag,
                        "profile_not_active",
                        getString(R.string.nfc_error_profile_not_active_nothing_to_disable_fmt, profile),
                    )
                }
            }

            action.startsWith("emergency_disable") -> {
                appendScanActionApplied(sourceLogTag, "emergency_disable", profile)
                toast(getString(R.string.nfc_action_emergency_tag_removed))
            }

            else -> ScanFeedback.error(
                this,
                sourceLogTag,
                "unsupported_action",
                getString(R.string.scan_error_unsupported_action),
            )
        }
        return true
    }

    private fun showTempEnableDurationDialog(label: String, applyDuration: (Long) -> Unit) {
        showTempDurationDialog(
            label = label,
            messageRes = R.string.temp_enable_duration_message,
            maxMinutes = MAX_TEMP_DURATION_MINUTES,
            applyDuration = applyDuration
        )
    }

    private fun showTempDurationDialog(
        label: String,
        messageRes: Int,
        maxMinutes: Int = MAX_TEMP_DURATION_MINUTES,
        applyDuration: (Long) -> Unit
    ) {
        // Universal temporary actions are meant to be flexible.
        // Fixed durations already exist as explicit actions such as temp_enable15/temp_disable15, so bare temp_enable/temp_disable opens the custom duration input directly.
        showCustomTempDurationDialog(label, messageRes, maxMinutes, applyDuration)
    }

    private fun showCustomTempDurationDialog(
        label: String,
        messageRes: Int,
        maxMinutes: Int,
        applyDuration: (Long) -> Unit
    ) {
        ClockDurationDialSheet.show(
            activity = this,
            title = getString(R.string.temp_enable_duration_custom_title),
            subtitle = getString(messageRes, label),
            maxMinutes = maxMinutes,
            initialMinutes = 25,
            applyLabel = { minutes ->
                val durLabel = if (minutes < 60) {
                    "$minutes min"
                } else {
                    val h = minutes / 60
                    val m = minutes % 60
                    if (m == 0) "${h}h" else "${h}h ${m}m"
                }
                getString(R.string.temp_duration_apply, durLabel)
            },
            onPicked = { minutes ->
                applyDuration(minutes * 60_000L)
                finish()
            },
            onDismissed = { finish() },
        )
    }

    /** Minutes allowed for a temporary disable under the profile's break caps (capped to 24h). */
    private fun tempDisableMaxMinutes(profile: String): Int =
        TempPauseStore.maxAllowedDurationMinutes(this, profile)
            .coerceAtMost(MAX_TEMP_DURATION_MINUTES)

    /** Explains why no break duration can be offered (daily count or daily minutes exhausted). */
    private fun showNoBreakAllowance(profile: String) {
        val message = if (TempPauseStore.remainingPauses(this, profile) <= 0) {
            getString(R.string.temp_pause_exhausted_pauses, TempPauseStore.usedCountToday(this, profile))
        } else {
            getString(R.string.temp_pause_exhausted_minutes, TempPauseStore.usedMinutesToday(this, profile))
        }
        toast(message)
    }

    private fun appendScanActionApplied(
        sourceLogTag: String,
        action: String,
        profile: String? = null,
        durationMs: Long? = null,
        request: String? = null
    ) {
        val parts = mutableListOf("Action applied", "action=$action")
        if (!profile.isNullOrBlank()) parts += "profile=$profile"
        durationMs?.let { parts += "duration=${it}ms" }
        if (!request.isNullOrBlank()) parts += "request=$request"
        AppLogStore.append(this, sourceLogTag, parts.joinToString(" "))
        ScanActionHistoryStore.Source.fromLogTag(sourceLogTag)?.let { source ->
            ScanActionHistoryStore.record(
                context = this,
                source = source,
                action = action,
                profile = profile,
                durationMs = durationMs,
                resultingEnabled = SwitchModeStore.isEnabled(this),
            )
        }
    }

    private fun scanSourceLogTag(fromNfc: Boolean, fromBarcode: Boolean): String {
        return when {
            fromNfc -> "NFC"
            fromBarcode -> "Barcode"
            else -> "QR"
        }
    }

    private fun consumeScanUnlockQuotaIfNeeded(
        tag: android.nfc.Tag?,
        fromNfc: Boolean,
        fromBarcode: Boolean,
        rawActionUri: String,
    ): Boolean {
        if (!SwitchModeStore.isEnabled(this)) {
            return true
        }

        if (fromNfc) {
            return consumeWrittenNfcTagQuotaIfNeeded(tag, rawActionUri)
        }

        val kind = if (fromBarcode) ScanCodeStore.Kind.BARCODE else ScanCodeStore.Kind.QR
        val managedRawValue = intent?.getStringExtra(EXTRA_MANAGED_SCAN_RAW_VALUE)
        val managedEntry = managedRawValue
            ?.takeIf { it.isNotBlank() }
            ?.let { ScanCodeStore.findEntry(this, kind, it) }
            ?.takeIf { it.dailyLimit != null || it.cooldownMinutes != null }

        val sourceLogTag = if (fromBarcode) "Barcode" else "QR"
        val managedLimitError = managedEntry?.let { ScanCodeStore.checkLimits(this, it) }
        if (managedLimitError != null) {
            AppLogStore.append(this, sourceLogTag, "Unlock limit blocked type=managed reason=$managedLimitError")
            ScanFeedback.error(this, sourceLogTag, "limit_reached", managedLimitError)
            return false
        }

        val usesQrTemporaryLimit = !fromBarcode &&
            QrTempActionLimiterStore.isEnabled(this) &&
            QrTempActionLimiterStore.isLimitedTemporaryAction(rawActionUri)
        val qrLimitResult = if (usesQrTemporaryLimit) {
            QrTempActionLimiterStore.check(rawActionUri, this)
        } else {
            null
        }
        when (qrLimitResult) {
            is QrTempActionLimiterStore.CheckResult.Cooldown -> {
                AppLogStore.append(
                    this,
                    sourceLogTag,
                    "Unlock limit blocked type=qr_temp reason=cooldown remainingMin=${qrLimitResult.minutesRemaining}",
                )
                ScanFeedback.error(
                    this,
                    sourceLogTag,
                    "cooldown_active",
                    getString(R.string.qr_temp_limiter_cooldown, qrLimitResult.minutesRemaining),
                )
                return false
            }

            is QrTempActionLimiterStore.CheckResult.DailyLimitReached -> {
                AppLogStore.append(
                    this,
                    sourceLogTag,
                    "Unlock limit blocked type=qr_temp reason=daily used=${qrLimitResult.usedToday} limit=${qrLimitResult.limit}",
                )
                ScanFeedback.error(
                    this,
                    sourceLogTag,
                    "daily_limit_reached",
                    resources.getQuantityString(
                        R.plurals.qr_temp_limiter_daily_limit,
                        qrLimitResult.limit,
                        qrLimitResult.limit,
                    ),
                )
                return false
            }

            QrTempActionLimiterStore.CheckResult.Allowed,
            null -> Unit
        }

        managedEntry?.let { ScanCodeStore.consume(this, it) }
        if (usesQrTemporaryLimit) {
            QrTempActionLimiterStore.consume(rawActionUri, this)
        }
        if (managedEntry != null || usesQrTemporaryLimit) {
            AppLogStore.append(
                this,
                sourceLogTag,
                "Unlock limit consumed managed=${managedEntry != null} qrTemp=$usesQrTemporaryLimit",
            )
        }
        return true
    }

    private fun consumeWrittenNfcTagQuotaIfNeeded(
        tag: android.nfc.Tag?,
        rawActionUri: String,
    ): Boolean {
        if (tag == null) {
            return true
        }

        val sp = PreferenceManager.getDefaultSharedPreferences(this)
        val pairedUidsEnabled = sp.getBoolean(BlockingToggleKeys.KEY_ENABLE_PAIRED_UIDS, false)
        if (!pairedUidsEnabled) {
            return true
        }

        val uidHex = NfcTagUid.normalizeUidHex(NfcTagUid.uidHex(tag))
        if (uidHex.isBlank()) {
            return true
        }
        val pairedTagEnabled = uidHex in NfcUidPairingStore.getEnabledPairedUidsHex(this)
        val bucket = NfcTempDisableLimiterStore.bucketForUid(uidHex)
        val action = runCatching {
            NfcSchema.parseCommandUri(rawActionUri.toUri())?.action
        }.getOrNull().orEmpty()
        val globalLimiterEnabled =
            sp.getBoolean(BlockingToggleKeys.KEY_LIMIT_TEMP_DISABLE_TAGS, false) &&
                (action.startsWith("temp_disable") || action.startsWith("reentry"))
        val hasTagConfig = pairedTagEnabled && NfcTempDisableLimiterStore.hasTagConfig(bucket, this)
        if (!globalLimiterEnabled && !hasTagConfig) {
            return true
        }

        return consumeTempActionQuotaBucket(bucket, configuredOnly = !globalLimiterEnabled)
    }

    private fun consumeTempActionQuotaBucket(bucket: String, configuredOnly: Boolean = false): Boolean {
        return when (val result = NfcTempDisableLimiterStore.check(bucket, this, configuredOnly)) {
            NfcTempDisableLimiterStore.CheckResult.Allowed -> {
                NfcTempDisableLimiterStore.consume(bucket, this)
                AppLogStore.append(this, "NFC", "Unlock limit consumed uid=$bucket")
                true
            }

            is NfcTempDisableLimiterStore.CheckResult.Cooldown -> {
                AppLogStore.append(
                    this,
                    "NFC",
                    "Unlock limit blocked uid=$bucket reason=cooldown remainingMin=${result.minutesRemaining}",
                )
                ScanFeedback.error(
                    this,
                    "NFC",
                    "cooldown_active",
                    getString(R.string.nfc_temp_disable_limiter_cooldown, result.minutesRemaining),
                )
                false
            }

            is NfcTempDisableLimiterStore.CheckResult.DailyLimitReached -> {
                AppLogStore.append(
                    this,
                    "NFC",
                    "Unlock limit blocked uid=$bucket reason=daily used=${result.usedToday} limit=${result.limit}",
                )
                ScanFeedback.error(
                    this,
                    "NFC",
                    "daily_limit_reached",
                    resources.getQuantityString(R.plurals.nfc_temp_disable_limiter_daily_limit, result.limit, result.limit),
                )
                false
            }
        }
    }

    /**
     * Parses:
     *  - temp_disable     -> ask user when scanned
     *  - temp_disable10   -> 10 min
     *  - temp_enable      -> ask user when scanned
     *  - temp_enable10    -> 10 min
     *  - reentry          -> default
     *  - reentry10        -> 10 min
     */
    private fun resolveTempDurationMs(action: String, prefix: String): Long {
        val base = NfcSchema.DEFAULT_TEMP_DISABLE_MS
        if (action == prefix) {
            return base
        }

        val suffix = action.removePrefix(prefix).removePrefix("_")
        val minutes = suffix.toLongOrNull() ?: return base
        val clampedMinutes = minutes.coerceIn(1L, 1440L)
        return clampedMinutes * 60_000L
    }

    private fun toast(msg: String) {
        Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
    }

    private fun resolveInactiveTargetGateProfile(targetProfile: String?): String? {
        if (SwitchModeStore.isEnabled(this) || SwitchModeStore.isBaseEnabled(this)) return null
        return targetProfile?.takeIf { it.isNotBlank() && ProfileStore.profileExists(this, it) }
    }

    companion object {
        const val EXTRA_MANAGED_SCAN_RAW_VALUE = "extra_managed_scan_raw_value"
        private const val MAX_TEMP_DURATION_MINUTES = 1440
    }

}
