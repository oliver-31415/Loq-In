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
package com.oliver.loqin.feature.schedule

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.PhoneMode

@StringRes
internal fun phoneModeLabelRes(mode: PhoneMode): Int = when (mode) {
    PhoneMode.DND -> R.string.phone_modes_dnd
    PhoneMode.GRAYSCALE -> R.string.phone_modes_grayscale
    PhoneMode.DARK_THEME -> R.string.phone_modes_dark
    PhoneMode.DIM_WALLPAPER -> R.string.phone_modes_dim_wallpaper
    PhoneMode.HIDE_AOD -> R.string.phone_modes_hide_aod
}

@DrawableRes
internal fun phoneModeIconRes(mode: PhoneMode): Int = when (mode) {
    PhoneMode.DND -> R.drawable.do_not_disturb_24
    PhoneMode.GRAYSCALE -> R.drawable.contrast_24
    PhoneMode.DARK_THEME -> R.drawable.dark_mode_24
    PhoneMode.DIM_WALLPAPER -> R.drawable.wallpaper_24
    PhoneMode.HIDE_AOD -> R.drawable.mobile_24
}
