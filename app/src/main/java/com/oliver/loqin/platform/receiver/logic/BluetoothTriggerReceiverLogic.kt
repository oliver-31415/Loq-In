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

package com.oliver.loqin.platform.receiver.logic

import com.oliver.loqin.data.prefs.ScheduleStore

/**
 * Pure Bluetooth trigger evaluation logic (no Android dependencies).
 * In LoqIn, Bluetooth triggers are part of schedules.
 * Device address is preferred when available; name remains the fallback.
 */
object BluetoothTriggerReceiverLogic {

    enum class Event { CONNECTED, DISCONNECTED }

    data class Match(
        val scheduleId: Int,
        val profile: String
    )

    /**
     * Current behavior:
     * - On CONNECTED: match the Bluetooth address first when a schedule stores one.
     * - Fall back to the device name for older schedules and devices where Android does not expose the address/name consistently.
     * - On DISCONNECTED: no direct profile change (return null). The schedule engine may still re-evaluate via tick.
     */
    fun matchProfile(
        event: Event,
        deviceName: String?,
        deviceAddress: String?,
        schedules: List<ScheduleStore.Schedule>
    ): Match? {
        if (event != Event.CONNECTED) {
            return null
        }

        val name = deviceName?.trim().orEmpty()
        val address = normalizeAddress(deviceAddress)
        if (name.isEmpty() && address.isEmpty()) {
            return null
        }

        val s = schedules
            .asSequence()
            .filter { it.enabled }
            .firstOrNull { schedule ->
                if (schedule.routine && schedule.routineSpec != null) {
                    schedule.routineSpec.conditions
                        .filterIsInstance<com.oliver.loqin.data.prefs.RoutineCondition.Bluetooth>()
                        .any { cond ->
                            matchesSingle(cond.deviceName, cond.deviceAddress, name, address)
                        }
                } else {
                    matchesSingle(schedule.btDeviceName, schedule.btDeviceAddress, name, address)
                }
            }
            ?: return null

        return Match(scheduleId = s.id, profile = s.profile)
    }

    private fun matchesSingle(
        configuredName: String?,
        configuredAddress: String?,
        currentName: String,
        currentAddress: String,
    ): Boolean {
        val cfgAddr = normalizeAddress(configuredAddress)
        val cfgName = configuredName?.trim().orEmpty()
        val cfgNameAsAddr = normalizeAddress(cfgName)
        return when {
            cfgAddr.isNotEmpty() && currentAddress.isNotEmpty() -> cfgAddr == currentAddress
            cfgNameAsAddr.isNotEmpty() && currentAddress.isNotEmpty() -> cfgNameAsAddr == currentAddress
            cfgName.isNotEmpty() && currentName.isNotEmpty() -> cfgName.equals(currentName, ignoreCase = true)
            else -> false
        }
    }

    fun hasActiveBluetoothSchedules(schedules: List<ScheduleStore.Schedule>): Boolean =
        schedules.any { it.enabled && it.hasBtCondition() }

    private fun normalizeAddress(value: String?): String =
        value
            ?.trim()
            ?.takeIf { it.matches(Regex("""(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}""")) }
            ?.uppercase()
            .orEmpty()
}
