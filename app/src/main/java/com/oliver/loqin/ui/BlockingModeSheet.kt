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

package com.oliver.loqin.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.oliver.loqin.R
import com.oliver.loqin.theme.CustomAccentApplier
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.data.prefs.ProfileStore
import com.oliver.loqin.feature.partner.PartnerSetupActivity
import com.oliver.loqin.feature.qr.QrGenerateActivity
import com.oliver.loqin.feature.schedule.SchedulesActivity
import com.oliver.loqin.feature.settings.ManageBarcodesActivity
import com.oliver.loqin.nfc.NfcWriterActivity
import com.oliver.loqin.security.PartnerCodeStore
import com.oliver.loqin.ui.dialog.padForNavigationBar
import com.oliver.loqin.ui.dialog.showAccented
import com.oliver.loqin.util.EditingLockGuard
import com.oliver.loqin.util.LoqInAppAccessGuard
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Controls: which channels may turn Loq In on and off. One switch each, any mix can be on.
 *
 * Shared by the Home hero card and the onboarding "Controls" page so both show the same list.
 * [onChanged] lets the host refresh its own summary (e.g. the Home hero badge).
 */
object BlockingModeSheet {

    fun show(
        activity: Activity,
        onChanged: () -> Unit = {},
    ) {
        val sheet = BottomSheetDialog(activity)
        // Taller than most screens: scroll inside the expanded sheet.
        sheet.setContentView(
            androidx.core.widget.NestedScrollView(activity).apply {
                setBackgroundResource(R.drawable.sheet_profile_bg)
                addView(
                    buildContent(
                        activity = activity,
                        includeHeader = true,
                        onClose = { sheet.dismiss() },
                        onChanged = onChanged,
                    )
                )
            }
        )
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        sheet.padForNavigationBar()
        sheet.show()
    }

    /** Full-page variant (onboarding) with the same rows but no sheet chrome. */
    fun buildPageContent(
        activity: Activity,
        onChanged: () -> Unit = {},
    ): LinearLayout {
        val content = buildContent(
            activity = activity,
            includeHeader = false,
            onClose = null,
            onChanged = onChanged,
        )
        // The page layout already applies the horizontal page padding; without
        // this the rows would be inset twice and not fill the page width.
        content.setPadding(0, content.paddingTop, 0, content.paddingBottom)
        return content
    }

    private fun buildContent(
        activity: Activity,
        includeHeader: Boolean,
        onClose: (() -> Unit)?,
        onChanged: () -> Unit,
    ): LinearLayout {
        val accent = PageUi.readableAccent(activity)

        fun dp(value: Float): Int = SheetRows.dp(activity, value)

        fun isNfcTagWritingLocked(): Boolean =
            EditingLockGuard.isLocked(activity) &&
                !AutomationModeStore.isNfcTagWritingAllowedWhileEnabled(activity)

        fun editNfc() {
            if (isNfcTagWritingLocked()) {
                EditingLockGuard.showLockedDialog(activity, R.string.edit_locked_write_nfc_tags)
            } else {
                activity.startActivity(Intent(activity, NfcWriterActivity::class.java))
            }
        }

        fun editBarcode() {
            if (EditingLockGuard.isLocked(activity)) {
                EditingLockGuard.showLockedDialog(activity, R.string.edit_locked_manage_barcodes)
            } else {
                activity.startActivity(
                    Intent(activity, ManageBarcodesActivity::class.java)
                        .putExtra(ManageBarcodesActivity.EXTRA_FORCE_ALLOW, true)
                )
            }
        }

        // The setup page guards changes itself: while Loq In is on it asks for a partner code.
        fun editPartner() {
            activity.startActivity(PartnerSetupActivity.intent(activity))
        }

        fun editQr() {
            if (EditingLockGuard.isLocked(activity)) {
                EditingLockGuard.showLockedDialog(activity, R.string.edit_locked_manage_qr_codes)
            } else {
                activity.startActivity(
                    Intent(activity, QrGenerateActivity::class.java)
                        .putExtra(QrGenerateActivity.EXTRA_FORCE_ALLOW, true)
                )
            }
        }

        fun editSchedule() {
            openRulesDestination(activity, Intent(activity, SchedulesActivity::class.java))
        }

        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16f)
            setPadding(pad, if (includeHeader) dp(8f) else dp(4f), pad, dp(22f))
            if (includeHeader) setBackgroundResource(R.drawable.sheet_profile_bg)
        }

        if (includeHeader) {
            val activeProfile = ProfileStore.getCurrent(activity).orEmpty().trim()
            val headerTitle = if (activeProfile.isNotEmpty()) {
                "${activity.getString(R.string.blocking_mode_title)} · $activeProfile"
            } else {
                activity.getString(R.string.blocking_mode_title)
            }
            list.addView(
                SheetRows.header(activity, list, headerTitle) {
                    onClose?.invoke()
                }
            )
        }
        list.addView(TextView(activity).apply {
            setTextAppearance(R.style.TextAppearance_LoqIn_RowSummary)
            text = activity.getString(R.string.toggle_section_mixed_channels_summary)
            setPaddingRelative(dp(4f), 0, dp(4f), dp(12f))
        })
        // Sheets get tonal segments; the onboarding page sits on the page background.
        val group = SheetRows.group(activity, list, onSurface = includeHeader)

        // Rows shown only while another switch is off (enable-only, under the Home button).
        val conditionalRows = mutableListOf<Pair<View, () -> Boolean>>()
        fun applyConditionalRows() {
            conditionalRows.forEach { (row, visible) -> row.isVisible = visible() }
        }

        fun switchRow(
            iconRes: Int,
            titleRes: Int,
            summaryRes: Int,
            supported: Boolean,
            getter: () -> Boolean,
            setter: (Boolean) -> Boolean,
            onTurnedOn: (() -> Unit)? = null,
            indent: Boolean = false,
            onEdit: (() -> Unit)? = null,
        ): View {
            val switch = MaterialSwitch(activity).apply {
                isChecked = getter()
                isEnabled = supported
                thumbIconDrawable = ContextCompat.getDrawable(activity, R.drawable.loqin_switch_thumb_icon)
                CustomAccentApplier.tintSwitch(this)
            }
            val row = SheetRows.row(
                activity,
                group,
                iconRes,
                activity.getString(titleRes),
                activity.getString(if (supported) summaryRes else R.string.blocking_mode_unsupported),
                accent,
            )
            PageUi.setRowDimmed(row.root, !supported)
            row.root.isClickable = supported
            if (indent) row.root.setPaddingRelative(dp(44f), row.root.paddingTop, row.root.paddingEnd, row.root.paddingBottom)
            row.root.setOnClickListener { switch.toggle() }
            var suppress = false
            fun revert(checked: Boolean) {
                suppress = true
                switch.isChecked = !checked
                suppress = false
            }
            switch.setOnCheckedChangeListener { _, checked ->
                if (suppress) return@setOnCheckedChangeListener
                if (checked && !supported) {
                    revert(checked)
                    return@setOnCheckedChangeListener
                }
                // Controls are protection-sensitive; keep them locked while protection is on.
                if (LoqInAppAccessGuard.isControlSettingsLocked(activity)) {
                    revert(checked)
                    row.root.showWarnPill(R.string.mixed_channels_locked_while_loqin_enabled)
                    return@setOnCheckedChangeListener
                }
                if (!setter(checked)) {
                    revert(checked)
                    row.root.showWarnPill(R.string.controls_keep_one)
                    return@setOnCheckedChangeListener
                }
                if (checked) onTurnedOn?.invoke()
                applyConditionalRows()
                onChanged()
            }
            if (onEdit != null && supported) {
                row.trailing.addView(SheetRows.editButton(activity, accent, onEdit))
            }
            row.trailing.addView(switch)
            group.addView(row.root)
            return row.root
        }

        fun channelRow(
            channel: AutomationModeStore.Channel,
            iconRes: Int,
            titleRes: Int,
            summaryRes: Int,
            supported: Boolean = true,
            getter: () -> Boolean,
            onTurnedOn: (() -> Unit)? = null,
            onEdit: (() -> Unit)? = null,
        ): View = switchRow(
            iconRes,
            titleRes,
            summaryRes,
            supported,
            getter,
            setter = { AutomationModeStore.setChannelAllowed(activity, channel, it) },
            onTurnedOn = onTurnedOn,
            onEdit = onEdit,
        )

        channelRow(
            AutomationModeStore.Channel.BUTTON,
            R.drawable.security_24,
            R.string.pref_mixed_allow_button_title,
            R.string.pref_mixed_allow_button_summary,
            getter = { AutomationModeStore.isMixedAllowButton(activity) },
        )
        // With the Home button off, it can still be allowed to turn protection on.
        switchRow(
            R.drawable.lock_24,
            R.string.pref_allow_button_enable_title,
            R.string.pref_allow_button_enable_summary,
            supported = true,
            getter = { AutomationModeStore.isButtonEnableAllowed(activity) },
            setter = { AutomationModeStore.setButtonEnableAllowed(activity, it); true },
            indent = true,
        ).also { row -> conditionalRows += row to { !AutomationModeStore.isMixedAllowButton(activity) } }
        channelRow(
            AutomationModeStore.Channel.SCHEDULE,
            R.drawable.schedule_24,
            R.string.pref_mixed_allow_schedule_title,
            R.string.pref_mixed_allow_schedule_summary,
            getter = { AutomationModeStore.isMixedAllowSchedule(activity) },
            onEdit = ::editSchedule,
        )
        channelRow(
            AutomationModeStore.Channel.NFC,
            R.drawable.nfc_24,
            R.string.pref_mixed_allow_nfc_title,
            R.string.pref_mixed_allow_nfc_summary,
            supported = AutomationModeStore.isNfcSupported(activity),
            getter = { AutomationModeStore.isMixedAllowNfc(activity) },
            onEdit = ::editNfc,
        )
        channelRow(
            AutomationModeStore.Channel.QR,
            R.drawable.qr_code_24,
            R.string.pref_mixed_allow_qr_title,
            R.string.pref_mixed_allow_qr_summary,
            supported = AutomationModeStore.isCameraSupported(activity),
            getter = { AutomationModeStore.isMixedAllowQr(activity) },
            onEdit = ::editQr,
        )
        channelRow(
            AutomationModeStore.Channel.BARCODE,
            R.drawable.barcode_24,
            R.string.pref_mixed_allow_barcode_title,
            R.string.pref_mixed_allow_barcode_summary,
            supported = AutomationModeStore.isCameraSupported(activity),
            getter = { AutomationModeStore.isMixedAllowBarcode(activity) },
            onEdit = ::editBarcode,
        )
        channelRow(
            AutomationModeStore.Channel.PARTNER,
            R.drawable.partner_24,
            R.string.pref_mixed_allow_partner_title,
            R.string.pref_mixed_allow_partner_summary,
            getter = { AutomationModeStore.isMixedAllowPartner(activity) },
            onTurnedOn = { if (!PartnerCodeStore.isSetUp(activity)) editPartner() },
            onEdit = ::editPartner,
        )
        list.addView(group)
        applyConditionalRows()

        return list
    }

    private fun openRulesDestination(activity: Activity, intent: Intent) {
        if (!EditingLockGuard.isLocked(activity) || EditingLockGuard.isSuppressed(activity)) {
            activity.startActivity(intent)
            return
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.loqin_rules_locked_title)
            .setMessage(R.string.rules_restricted_open_message)
        val persistChoice = EditingLockGuard.addDontShowAgain(builder, activity)
        builder.setPositiveButton(R.string.rules_open_restricted) { _, _ ->
                persistChoice()
                activity.startActivity(intent)
            }
            .setNegativeButton(R.string.cancel, null)
            .showAccented()
    }

    private fun Int.resId(ctx: Context): Int {
        val tv = TypedValue()
        ctx.theme.resolveAttribute(this, tv, true)
        return tv.resourceId
    }
}
