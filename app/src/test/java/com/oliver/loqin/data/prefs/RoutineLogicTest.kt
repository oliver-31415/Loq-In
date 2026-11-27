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

import com.oliver.loqin.data.prefs.RoutineLogic.Condition
import com.oliver.loqin.data.prefs.RoutineLogic.Inputs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutineLogicTest {

    private fun routine(
        time: Boolean = false,
        place: Boolean = false,
        wifi: Boolean = false,
        bt: Boolean = false,
        any: Boolean = false,
        away: Boolean = false,
    ) = ScheduleStore.Schedule(
        id = 1, enabled = true, profile = "Focus", title = "", note = "",
        type = ScheduleStore.Type.WEEKLY, daysMask = 127, startMinutes = 9 * 60, endMinutes = 17 * 60,
        startDate = 0, endDate = 0,
        wifiSsid = "Home".takeIf { wifi },
        btDeviceName = "Car".takeIf { bt },
        locationLat = 51.5.takeIf { place },
        locationLng = (-0.1).takeIf { place },
        locationTrigger = ScheduleStore.LocationTrigger.ENTER_EXIT.takeIf { place },
        action = ScheduleStore.Action.ENABLE_AND_DISABLE,
        routine = true, matchAny = any, routineTime = time, placeAway = away,
    )

    private val none = Inputs(inTimeWindow = false, insidePlace = false, onWifi = false, onBluetooth = false)

    @Test
    fun listsOnlyTheConditionsItHas() {
        assertEquals(listOf(Condition.TIME, Condition.PLACE, Condition.WIFI), RoutineLogic.conditions(routine(time = true, place = true, wifi = true)))
        assertEquals(listOf(Condition.BLUETOOTH), RoutineLogic.conditions(routine(bt = true)))
    }

    @Test
    fun allNeedsEveryCondition() {
        // "Between these hours, when at home and on the home Wi-Fi".
        val r = routine(time = true, place = true, wifi = true)
        assertTrue(RoutineLogic.matches(r, Inputs(inTimeWindow = true, insidePlace = true, onWifi = true, onBluetooth = false)))
        assertFalse(RoutineLogic.matches(r, Inputs(inTimeWindow = true, insidePlace = true, onWifi = false, onBluetooth = false)))
        assertFalse(RoutineLogic.matches(r, Inputs(inTimeWindow = false, insidePlace = true, onWifi = true, onBluetooth = false)))
    }

    @Test
    fun anyNeedsOneCondition() {
        val r = routine(wifi = true, bt = true, any = true)
        assertTrue(RoutineLogic.matches(r, none.copy(onBluetooth = true)))
        assertTrue(RoutineLogic.matches(r, none.copy(onWifi = true)))
        assertFalse(RoutineLogic.matches(r, none))
    }

    @Test
    fun timeIsAFilterEvenWithAny() {
        // "During 9-5, at home or on the home Wi-Fi": at home at 3 am does not count.
        val r = routine(time = true, place = true, wifi = true, any = true)
        assertFalse(RoutineLogic.matches(r, none.copy(insidePlace = true)))
        assertTrue(RoutineLogic.matches(r, none.copy(inTimeWindow = true, insidePlace = true)))
        assertFalse(RoutineLogic.matches(r, none.copy(inTimeWindow = true)))
        // Time alone is the window.
        assertTrue(RoutineLogic.matches(routine(time = true), none.copy(inTimeWindow = true)))
        assertEquals(listOf(Condition.PLACE, Condition.WIFI), RoutineLogic.gated(r))
    }

    @Test
    fun inputsTheRoutineDoesNotHaveAreIgnored() {
        // Without a time condition the window fields do not matter, even with All.
        val r = routine(wifi = true)
        assertTrue(RoutineLogic.matches(r, none.copy(onWifi = true)))
        // Any with one condition behaves like that condition alone.
        assertFalse(RoutineLogic.matches(routine(wifi = true, any = true), none.copy(onBluetooth = true, inTimeWindow = true)))
    }

    @Test
    fun awayFromAPlaceIsTheOpposite() {
        val r = routine(place = true, away = true)
        assertTrue(RoutineLogic.matches(r, none))
        assertFalse(RoutineLogic.matches(r, none.copy(insidePlace = true)))
    }

    @Test
    fun aRoutineWithNoConditionsNeverRuns() {
        assertFalse(RoutineLogic.matches(routine(), none.copy(inTimeWindow = true, onWifi = true)))
        assertFalse(RoutineLogic.matches(routine(any = true), none.copy(inTimeWindow = true)))
    }
}
