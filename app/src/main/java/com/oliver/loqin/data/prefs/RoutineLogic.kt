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

/**
 * The gate of a routine (a [ScheduleStore.Schedule] with `routine = true`). A time condition is a
 * filter: the routine only runs inside its window. The place, Wi-Fi and Bluetooth conditions are
 * joined by All (AND) or Any (OR). Time inside the OR would read "9–5 or at home", which fires at
 * home at 3 am; two routines say that better.
 */
object RoutineLogic {

    enum class Condition { TIME, PLACE, WIFI, BLUETOOTH }

    /** Most conditions a routine can hold: one of each kind. */
    const val MAX_CONDITIONS = 4

    fun conditions(s: ScheduleStore.Schedule): List<Condition> = buildList {
        if (s.routineTime) add(Condition.TIME)
        if (s.isLocationSchedule()) add(Condition.PLACE)
        if (s.hasWifiCondition()) add(Condition.WIFI)
        if (s.hasBtCondition()) add(Condition.BLUETOOTH)
    }

    /** Current state of each input. A routine reads only the ones it has. */
    data class Inputs(
        val inTimeWindow: Boolean,
        val insidePlace: Boolean,
        val onWifi: Boolean,
        val onBluetooth: Boolean,
    )

    fun matches(s: ScheduleStore.Schedule, inputs: Inputs): Boolean {
        val conditions = conditions(s)
        if (conditions.isEmpty()) return false
        if (Condition.TIME in conditions && !inputs.inTimeWindow) return false
        val values = conditions.mapNotNull { condition ->
            when (condition) {
                Condition.TIME -> null
                Condition.PLACE -> inputs.insidePlace != s.placeAway
                Condition.WIFI -> inputs.onWifi
                Condition.BLUETOOTH -> inputs.onBluetooth
            }
        }
        if (values.isEmpty()) return true
        return if (s.matchAny) values.any { it } else values.all { it }
    }

    /** Conditions joined by the All/Any gate; time is not one of them. */
    fun gated(s: ScheduleStore.Schedule): List<Condition> = conditions(s).filter { it != Condition.TIME }

    /** Window fields for a routine without a time condition: every minute of every day. */
    const val ALL_DAYS_MASK = 127
    const val LAST_MINUTE = 24 * 60 - 1
}
