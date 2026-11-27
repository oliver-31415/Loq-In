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

import android.content.Context
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.data.prefs.AutomationModeStore.Channel

/** Short names and icons for the Controls that are on, for badges, hints and the widget. */
object ControlChannelsText {

    fun name(ctx: Context, channel: Channel): String = ctx.getString(
        when (channel) {
            Channel.BUTTON -> R.string.control_short_button
            Channel.SCHEDULE -> R.string.dashboard_control_method_schedule
            Channel.NFC -> R.string.dashboard_control_method_nfc
            Channel.QR -> R.string.dashboard_control_method_qr
            Channel.BARCODE -> R.string.dashboard_control_method_barcode
            Channel.PARTNER -> R.string.control_short_partner
        }
    )

    fun icon(channel: Channel): Int = when (channel) {
        Channel.BUTTON -> R.drawable.security_24
        Channel.SCHEDULE -> R.drawable.schedule_24
        Channel.NFC -> R.drawable.nfc_24
        Channel.QR -> R.drawable.qr_code_24
        Channel.BARCODE -> R.drawable.barcode_24
        Channel.PARTNER -> R.drawable.partner_24
    }

    /** "Button · QR +2": the first two that are on, then how many more, so a badge never clips. */
    fun summary(ctx: Context): String {
        val on = AutomationModeStore.enabledChannels(ctx)
        if (on.isEmpty()) return ctx.getString(R.string.controls_none)
        val shown = on.take(2).joinToString(" · ") { name(ctx, it) }
        return if (on.size > 2) ctx.getString(R.string.controls_more_fmt, shown, on.size - 2) else shown
    }

    /** Every control that is on, for longer hints. */
    fun all(ctx: Context): String {
        val on = AutomationModeStore.enabledChannels(ctx)
        if (on.isEmpty()) return ctx.getString(R.string.controls_none)
        return on.joinToString(", ") { name(ctx, it) }
    }

    /** The lone control's icon, or the shield when several are on. */
    fun icon(ctx: Context): Int =
        AutomationModeStore.enabledChannels(ctx).singleOrNull()?.let(::icon) ?: R.drawable.security_24
}
