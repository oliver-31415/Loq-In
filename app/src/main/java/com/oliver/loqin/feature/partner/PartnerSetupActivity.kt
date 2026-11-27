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
package com.oliver.loqin.feature.partner

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.StyleSpan
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.view.isVisible
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.security.PartnerCodeStore
import com.oliver.loqin.security.PartnerTotp
import com.oliver.loqin.theme.AccentColor
import com.oliver.loqin.theme.CustomAccentApplier
import com.oliver.loqin.ui.EdgeToEdgeUtils
import com.oliver.loqin.ui.ThemeUtils
import com.oliver.loqin.ui.dialog.PinEntryDialog
import com.oliver.loqin.ui.dialog.showAccented
import com.oliver.loqin.ui.dialog.showDestructiveAccented
import com.oliver.loqin.ui.showLoqInStatus
import com.oliver.loqin.util.EditingLockGuard
import com.oliver.loqin.util.LocaleHelper
import com.oliver.loqin.util.LoqInAppAccessGuard

/**
 * Sets up the offline partner method: shows the authenticator QR code for the partner to scan on
 * their own phone, then asks for the code their app shows to confirm it. Once confirmed the code
 * is never shown again; changing or removing the partner while Loq In is on needs one of their
 * codes. The window is FLAG_SECURE so the QR code can't be screenshotted or recorded.
 */
class PartnerSetupActivity : AppCompatActivity() {

    companion object {
        private const val STATE_REPLACING = "replacing"
        private const val STATE_KEY_SHOWN = "key_shown"
        private const val ISSUER = "Loq In"

        fun intent(context: Context): Intent = Intent(context, PartnerSetupActivity::class.java)
    }

    private lateinit var groupReady: View
    private lateinit var groupSetup: View
    private lateinit var tvReadySummary: TextView
    private lateinit var tvLockedHint: TextView
    private lateinit var editName: TextInputEditText
    private lateinit var ivQr: ImageView
    private lateinit var tvKey: TextView
    private lateinit var btnShowKey: MaterialButton

    private var replacing = false
    private var keyShown = false
    private var renderedUri: String? = null
    private val renderQrRunnable = Runnable { renderQr() }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeUtils.applyAccentTheme(this)
        super.onCreate(savedInstanceState)
        // Before any content exists, so the QR code and key never reach a screenshot or recording.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_partner_setup)
        CustomAccentApplier.applyIfNeeded(this)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        EdgeToEdgeUtils.setupClassic(activity = this, toolbar = toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.setBackgroundColor(AccentColor.getToolbarBackgroundColor(this))

        replacing = savedInstanceState?.getBoolean(STATE_REPLACING) ?: false
        keyShown = savedInstanceState?.getBoolean(STATE_KEY_SHOWN) ?: false
        // A fresh secret on every visit: a QR code seen or photographed earlier never becomes
        // the one the partner holds.
        if (savedInstanceState == null) PartnerCodeStore.cancelSetup(this)

        // First setup while Loq In is on would let someone scan their own code and unlock, unless
        // the Disable button already works because no other way off is set up.
        if (!PartnerCodeStore.isSetUp(this) &&
            LoqInAppAccessGuard.isControlSettingsLocked(this) &&
            !AutomationModeStore.shouldAllowManualDisableForMissingScanSetup(this)
        ) {
            EditingLockGuard.blockWithDialog(this, R.string.settings_restricted_action_unavailable)
            return
        }

        groupReady = findViewById(R.id.groupReady)
        groupSetup = findViewById(R.id.groupSetup)
        tvReadySummary = findViewById(R.id.tvReadySummary)
        tvLockedHint = findViewById(R.id.tvLockedHint)
        editName = findViewById(R.id.editName)
        ivQr = findViewById(R.id.ivQr)
        tvKey = findViewById(R.id.tvKey)
        btnShowKey = findViewById(R.id.btnShowKey)

        val accent = AccentColor.getAccentColorInt(this)
        findViewById<FrameLayout>(R.id.readyBadge).background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ColorUtils.setAlphaComponent(accent, 0x26))
        }
        findViewById<ImageView>(R.id.ivReadyIcon).imageTintList =
            android.content.res.ColorStateList.valueOf(accent)

        numberStep(R.id.tvStep1, 1)
        numberStep(R.id.tvStep2, 2)
        numberStep(R.id.tvStep3, 3)

        editName.setText(PartnerCodeStore.accountName(this))
        editName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                ivQr.removeCallbacks(renderQrRunnable)
                ivQr.postDelayed(renderQrRunnable, 300L)
            }
        })

        btnShowKey.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.partner_setup_show_key_title)
                .setMessage(R.string.partner_setup_show_key_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.partner_setup_show_key_confirm) { _, _ ->
                    keyShown = true
                    render()
                }
                .showAccented()
        }
        findViewById<View>(R.id.btnEnterCode).setOnClickListener { askForSetupCode() }
        findViewById<View>(R.id.rowReplace).setOnClickListener {
            requirePartnerIfLocked {
                replacing = true
                keyShown = false
                render()
            }
        }
        findViewById<View>(R.id.rowRemove).setOnClickListener { confirmRemove() }

        render()
    }

    override fun onResume() {
        super.onResume()
        if (::groupReady.isInitialized && !isFinishing) render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_REPLACING, replacing)
        outState.putBoolean(STATE_KEY_SHOWN, keyShown)
    }

    /** What the partner's app will show: the typed name while setting up, the saved one after. */
    private fun accountLabel(): String {
        val name = if (groupSetup.isVisible) editName.text?.toString().orEmpty() else PartnerCodeStore.accountName(this)
        return name.trim().ifBlank { getString(R.string.partner_default_account) }
    }

    private fun render() {
        val ready = PartnerCodeStore.isSetUp(this) && !replacing
        groupReady.isVisible = ready
        groupSetup.isVisible = !ready
        if (ready) {
            editName.setText(PartnerCodeStore.accountName(this))
            tvReadySummary.text = getString(R.string.partner_status_summary_fmt, "$ISSUER: ${accountLabel()}")
            tvLockedHint.isVisible = LoqInAppAccessGuard.isControlSettingsLocked(this)
            ivQr.setImageDrawable(null)
            renderedUri = null
            return
        }
        renderQr()
        tvKey.isVisible = keyShown
        btnShowKey.isVisible = !keyShown
        if (keyShown) tvKey.text = PartnerTotp.groupedKey(PartnerCodeStore.pendingSecret(this))
    }

    private fun renderQr() {
        if (!groupSetup.isVisible) return
        val uri = PartnerTotp.otpauthUri(PartnerCodeStore.pendingSecret(this), ISSUER, accountLabel())
        if (uri == renderedUri) return
        renderedUri = uri
        // One pixel per module, scaled up without smoothing so the edges stay sharp.
        ivQr.setImageDrawable(BitmapDrawable(resources, qrBitmap(uri)).apply { isFilterBitmap = false })
    }

    /** Pure black on white with a four-module quiet zone, medium error correction. */
    private fun qrBitmap(text: String): Bitmap {
        val hints = mapOf(
            EncodeHintType.MARGIN to 4,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            val row = y * matrix.width
            for (x in 0 until matrix.width) {
                pixels[row + x] = if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        return createBitmap(matrix.width, matrix.height).apply {
            setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height)
        }
    }

    private fun numberStep(id: Int, number: Int) {
        val view = findViewById<TextView>(id)
        val prefix = "$number  "
        view.text = SpannableStringBuilder(prefix).apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, prefix.length, 0)
            append(view.text)
        }
    }

    private fun askForSetupCode() {
        PinEntryDialog.showVerify(
            activity = this,
            titleRes = R.string.partner_setup_confirm_title,
            subtitleRes = R.string.partner_setup_confirm_message,
            incorrectRes = R.string.partner_setup_wrong,
            verifyLength = PartnerTotp.DIGITS,
            validator = { code ->
                PartnerCodeStore.confirmSetup(this, code, editName.text?.toString().orEmpty()) ==
                    PartnerCodeStore.Result.Accepted
            },
            lockoutMessage = { getString(R.string.partner_setup_wrong) },
            masked = false,
            iconRes = R.drawable.partner_24,
        ) {
            replacing = false
            keyShown = false
            render()
            findViewById<View>(android.R.id.content).showLoqInStatus(R.string.partner_setup_done, long = true)
            setResult(RESULT_OK)
        }
    }

    private fun confirmRemove() {
        requirePartnerIfLocked {
            AlertDialog.Builder(this)
                .setTitle(R.string.partner_remove_title)
                .setMessage(R.string.partner_remove_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.partner_remove) { _, _ ->
                    PartnerCodeStore.remove(this)
                    replacing = false
                    keyShown = false
                    editName.setText("")
                    render()
                }
                .showDestructiveAccented()
        }
    }

    /** While Loq In is on, the current partner's code is what allows changing who holds the codes. */
    private fun requirePartnerIfLocked(action: () -> Unit) {
        if (!LoqInAppAccessGuard.isControlSettingsLocked(this)) {
            action()
            return
        }
        PartnerCodePrompt.show(
            activity = this,
            titleRes = R.string.partner_change_title,
            messageRes = R.string.partner_change_message,
            onAccepted = action,
        )
    }
}
