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
package com.oliver.loqin.platform.phonemode

import com.oliver.loqin.data.prefs.PhoneMode
import com.oliver.loqin.data.prefs.ScheduleStore.Action
import com.oliver.loqin.platform.phonemode.PhoneModeController.OwnerChange
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneModeControllerTest {

    @Test
    fun onlyActionsThatTurnProtectionOnCanOwnModes() {
        assertTrue(PhoneModeController.actionCanOwnModes(Action.ENABLE))
        assertTrue(PhoneModeController.actionCanOwnModes(Action.ENABLE_AND_DISABLE))
        assertTrue(PhoneModeController.actionCanOwnModes(Action.DISCONNECT_ENABLE))
        assertTrue(PhoneModeController.actionCanOwnModes(Action.TOGGLE))
        assertFalse(PhoneModeController.actionCanOwnModes(Action.DISABLE))
        assertFalse(PhoneModeController.actionCanOwnModes(Action.DISABLE_AND_ENABLE))
        assertFalse(PhoneModeController.actionCanOwnModes(Action.DISCONNECT_DISABLE))
    }

    @Test
    fun scheduleWithModesThatTurnsProtectionOnClaimsThem() {
        assertEquals(OwnerChange.CLAIM, PhoneModeController.ownerChange(Action.ENABLE_AND_DISABLE, hasModes = true, enabledAfter = true))
        assertEquals(OwnerChange.CLAIM, PhoneModeController.ownerChange(Action.TOGGLE, hasModes = true, enabledAfter = true))
    }

    @Test
    fun scheduleWithoutModesLeavesAnotherSchedulesModesAlone() {
        assertEquals(OwnerChange.KEEP, PhoneModeController.ownerChange(Action.ENABLE, hasModes = false, enabledAfter = true))
    }

    @Test
    fun enableBlockedByManualPauseDoesNotClaim() {
        assertEquals(OwnerChange.KEEP, PhoneModeController.ownerChange(Action.ENABLE, hasModes = true, enabledAfter = false))
    }

    @Test
    fun turningProtectionOffReleasesModesEvenWhenTheWriteIsBlocked() {
        // An NFC lock can keep protection on; the schedule still ends its phone modes.
        assertEquals(OwnerChange.RELEASE, PhoneModeController.ownerChange(Action.DISABLE, hasModes = true, enabledAfter = true))
        assertEquals(OwnerChange.RELEASE, PhoneModeController.ownerChange(Action.DISCONNECT_DISABLE, hasModes = false, enabledAfter = true))
        assertEquals(OwnerChange.RELEASE, PhoneModeController.ownerChange(Action.TOGGLE, hasModes = true, enabledAfter = false))
    }

    @Test
    fun modesRoundTripThroughJsonAndSkipUnknownKeys() {
        val modes = setOf(PhoneMode.GRAYSCALE, PhoneMode.DND)
        val json = PhoneMode.toJson(modes)
        assertEquals(listOf("dnd", "grayscale"), (0 until json.length()).map { json.getString(it) })
        assertEquals(modes, PhoneMode.fromJson(JSONArray(json.toString())))
        assertEquals(setOf(PhoneMode.HIDE_AOD), PhoneMode.fromJson(JSONArray("[\"hide_aod\",\"bedtime_future\"]")))
        assertEquals(emptySet<PhoneMode>(), PhoneMode.fromJson(null))
    }
}
