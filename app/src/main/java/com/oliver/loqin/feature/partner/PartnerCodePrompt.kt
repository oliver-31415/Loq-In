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

import android.app.Activity
import android.content.Context
import android.view.View
import androidx.annotation.StringRes
import com.oliver.loqin.R
import com.oliver.loqin.security.PartnerCodeStore
import com.oliver.loqin.security.PartnerTotp
import com.oliver.loqin.ui.dialog.PinEntryDialog
import com.oliver.loqin.ui.showWarnPill

/** Asks for the partner's current code; [onAccepted] runs once a valid, unused one is typed. */
object PartnerCodePrompt {

    fun show(
        activity: Activity,
        @StringRes titleRes: Int = R.string.partner_disable_title,
        @StringRes messageRes: Int = R.string.partner_disable_message,
        onAccepted: () -> Unit,
    ) {
        val locked = PartnerCodeStore.lockoutRemainingMs(activity)
        if (locked > 0L) {
            activity.findViewById<View>(android.R.id.content).showWarnPill(lockedMessage(activity, locked))
            return
        }
        var last: PartnerCodeStore.Result? = null
        var dialog: androidx.appcompat.app.AlertDialog? = null
        dialog = PinEntryDialog.showVerify(
            activity = activity,
            titleRes = titleRes,
            subtitleRes = messageRes,
            incorrectRes = R.string.partner_code_wrong,
            verifyLength = PartnerTotp.DIGITS,
            validator = { code ->
                val result = PartnerCodeStore.verify(activity, code)
                last = result
                // Locked out: show why for a moment, then close instead of inviting more tries.
                if (PartnerCodeStore.lockoutRemainingMs(activity) > 0L) {
                    activity.window.decorView.postDelayed({ dialog?.dismiss() }, 2_500L)
                }
                result == PartnerCodeStore.Result.Accepted
            },
            lockoutMessage = {
                when (val result = last) {
                    PartnerCodeStore.Result.Reused -> activity.getString(R.string.partner_code_reused)
                    is PartnerCodeStore.Result.LockedOut -> lockedMessage(activity, result.remainingMs)
                    else -> PartnerCodeStore.lockoutRemainingMs(activity).takeIf { it > 0L }
                        ?.let { lockedMessage(activity, it) }
                }
            },
            masked = false,
            iconRes = R.drawable.partner_24,
            onSuccess = onAccepted,
        )
    }

    fun lockedMessage(ctx: Context, remainingMs: Long): String {
        val seconds = ((remainingMs + 999) / 1000).toInt()
        val wait = if (seconds >= 60) {
            ctx.getString(R.string.partner_wait_minutes_fmt, (seconds + 59) / 60)
        } else {
            ctx.getString(R.string.partner_wait_seconds_fmt, seconds)
        }
        return ctx.getString(R.string.partner_code_locked_fmt, wait)
    }
}
