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

package com.oliver.loqin.feature.qr

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.data.prefs.ProfileStore
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.oliver.loqin.data.prefs.ScanCodeStore
import com.oliver.loqin.feature.settings.ControlModeGuidance
import com.oliver.loqin.nfc.InternalScanDispatchGuard
import com.oliver.loqin.nfc.LoqInCodeSecret
import com.oliver.loqin.nfc.NfcEntryActivity
import com.oliver.loqin.nfc.NfcSchema
import com.oliver.loqin.ui.ThemeUtils
import com.oliver.loqin.ui.dialog.showAccented
import com.oliver.loqin.ui.EdgeToEdgeUtils

/**
 * Public, browsable entry point for loqin:// QR links opened by external scanners.
 * The actual action execution stays in NfcEntryActivity, but external scanners do not get the internal QR scanner extra.
 * This small trampoline validates the URI, asks for an explicit user confirmation, then forwards it as a QR-sourced action.
 */
class ExternalQrActionActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeUtils.applyAccentTheme(this)
        super.onCreate(savedInstanceState)
        EdgeToEdgeUtils.enableEdgeToEdgeOnly(this)

        val uri = intent?.data
        if (!NfcSchema.isSupportedCommandUri(uri)) {
            Toast.makeText(this, R.string.invalid_qr_code, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // Web links and third-party scanners must carry this install's code secret.
        if (!LoqInCodeSecret.isSigned(this, uri)) {
            Toast.makeText(this, R.string.scan_error_code_not_from_this_install, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val targetProfile = (NfcSchema.parseCommandUri(uri) as? NfcSchema.ProfileCommand)?.profile
        val qrAllowed = if (!SwitchModeStore.isEnabled(this) &&
            !SwitchModeStore.isBaseEnabled(this) &&
            !targetProfile.isNullOrBlank() &&
            ProfileStore.profileExists(this, targetProfile)
        ) {
            AutomationModeStore.isQrAllowed(this, targetProfile)
        } else {
            AutomationModeStore.isQrAllowed(this)
        }
        if (!qrAllowed) {
            ControlModeGuidance.show(
                activity = this,
                source = "QR",
                blockedMessageRes = R.string.mode_blocked_qr_action,
                finishOnDismiss = true,
            )
            return
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.external_qr_confirm_title)
            .setMessage(R.string.external_qr_confirm_message)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setPositiveButton(R.string.external_qr_confirm_action) { _, _ ->
                val source = ScanCodeStore.Kind.QR.raw
                val token = InternalScanDispatchGuard.issue(this, source)
                startActivity(
                    Intent(Intent.ACTION_VIEW, uri)
                        .setClass(this, NfcEntryActivity::class.java)
                        .putExtra(QrScanActivity.EXTRA_SCAN_SOURCE, source)
                        .putExtra(InternalScanDispatchGuard.EXTRA_TOKEN, token)
                )
                finish()
            }
            .setOnCancelListener { finish() }
            .showAccented()
    }

}
