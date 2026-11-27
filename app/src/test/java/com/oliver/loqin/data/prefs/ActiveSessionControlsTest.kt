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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveSessionControlsTest {

    private fun snapshot(
        allowButton: Boolean = false,
        allowSchedule: Boolean = false,
        allowNfc: Boolean = false,
        allowQr: Boolean = false,
        allowBarcode: Boolean = false,
        allowPartner: Boolean = false,
        allowButtonEnable: Boolean = false,
        allowAppPicking: Boolean = false,
        allowProfileSwitching: Boolean = false,
        allowScheduleEditing: Boolean = false,
        allowNfcTagWriting: Boolean = false,
        emergencyFeatureEnabled: Boolean = false,
        notificationBlockEnabled: Boolean = false,
    ) = ActiveSessionControls.Snapshot(
        allowButton = allowButton,
        allowSchedule = allowSchedule,
        allowNfc = allowNfc,
        allowQr = allowQr,
        allowBarcode = allowBarcode,
        allowPartner = allowPartner,
        allowButtonEnable = allowButtonEnable,
        allowAppPicking = allowAppPicking,
        allowProfileSwitching = allowProfileSwitching,
        allowScheduleEditing = allowScheduleEditing,
        allowNfcTagWriting = allowNfcTagWriting,
        emergencyFeatureEnabled = emergencyFeatureEnabled,
        notificationBlockEnabled = notificationBlockEnabled,
    )

    @Test
    fun tighten_strictToLenient_keepsStrictChannelsAndLocks() {
        val strictA = snapshot(
            allowNfc = true,
            allowProfileSwitching = true,
            emergencyFeatureEnabled = false,
            notificationBlockEnabled = true,
        )
        val lenientB = snapshot(
            allowButton = true,
            allowSchedule = true,
            allowNfc = true,
            allowQr = true,
            allowBarcode = true,
            allowPartner = true,
            allowButtonEnable = true,
            allowAppPicking = true,
            allowProfileSwitching = true,
            allowScheduleEditing = true,
            allowNfcTagWriting = true,
            emergencyFeatureEnabled = true,
            notificationBlockEnabled = false,
        )

        val result = ActiveSessionControls.tighten(strictA, lenientB)

        assertFalse(result.allowButton)
        assertFalse(result.allowSchedule)
        assertTrue(result.allowNfc)
        assertFalse(result.allowQr)
        assertFalse(result.allowBarcode)
        assertFalse(result.allowPartner)
        assertFalse(result.allowButtonEnable)
        assertFalse(result.allowAppPicking)
        assertTrue(result.allowProfileSwitching)
        assertFalse(result.allowScheduleEditing)
        assertFalse(result.allowNfcTagWriting)
        assertFalse(result.emergencyFeatureEnabled)
        assertTrue(result.notificationBlockEnabled)
    }

    @Test
    fun tighten_lenientToStrictThenBackToLenient_neverReopensWeakControls() {
        val lenient = snapshot(
            allowButton = true,
            allowSchedule = true,
            allowNfc = true,
            allowButtonEnable = true,
            allowAppPicking = true,
            allowProfileSwitching = true,
            allowScheduleEditing = true,
            allowNfcTagWriting = true,
            emergencyFeatureEnabled = true,
            notificationBlockEnabled = false,
        )
        val strict = snapshot(
            allowNfc = true,
            allowButtonEnable = false,
            allowAppPicking = false,
            allowProfileSwitching = true,
            allowScheduleEditing = false,
            allowNfcTagWriting = false,
            emergencyFeatureEnabled = false,
            notificationBlockEnabled = true,
        )

        val afterSwitchToStrict = ActiveSessionControls.tighten(lenient, strict)
        val afterSwitchBackToLenient = ActiveSessionControls.tighten(afterSwitchToStrict, lenient)

        assertFalse(afterSwitchBackToLenient.allowButton)
        assertFalse(afterSwitchBackToLenient.allowSchedule)
        assertTrue(afterSwitchBackToLenient.allowNfc)
        assertFalse(afterSwitchBackToLenient.allowButtonEnable)
        assertFalse(afterSwitchBackToLenient.allowAppPicking)
        assertFalse(afterSwitchBackToLenient.allowScheduleEditing)
        assertFalse(afterSwitchBackToLenient.allowNfcTagWriting)
        assertFalse(afterSwitchBackToLenient.emergencyFeatureEnabled)
        assertTrue(afterSwitchBackToLenient.notificationBlockEnabled)
    }

    @Test
    fun tighten_disjointChannels_retainsFloorChannelsWithoutLockoutOrWeakening() {
        val nfcOnly = snapshot(
            allowNfc = true,
            allowProfileSwitching = true,
            emergencyFeatureEnabled = false,
            notificationBlockEnabled = true,
        )
        val buttonOnly = snapshot(
            allowButton = true,
            allowButtonEnable = true,
            allowProfileSwitching = true,
            emergencyFeatureEnabled = true,
            notificationBlockEnabled = false,
        )

        val result = ActiveSessionControls.tighten(nfcOnly, buttonOnly)

        assertTrue(result.hasAnyChannel)
        assertTrue(result.allowNfc)
        assertFalse(result.allowButton)
        assertFalse(result.allowButtonEnable)
        assertFalse(result.emergencyFeatureEnabled)
        assertTrue(result.notificationBlockEnabled)
    }

    @Test
    fun tighten_emergencyAndNotifications_alwaysTightenMonotonically() {
        val floor = snapshot(
            allowButton = true,
            emergencyFeatureEnabled = true,
            notificationBlockEnabled = false,
        )
        val candidateDisablesEmergencyAndBlocksNotifs = snapshot(
            allowButton = true,
            emergencyFeatureEnabled = false,
            notificationBlockEnabled = true,
        )

        val step1 = ActiveSessionControls.tighten(floor, candidateDisablesEmergencyAndBlocksNotifs)
        assertFalse(step1.emergencyFeatureEnabled)
        assertTrue(step1.notificationBlockEnabled)

        val step2 = ActiveSessionControls.tighten(step1, floor)
        assertFalse(step2.emergencyFeatureEnabled)
        assertTrue(step2.notificationBlockEnabled)
    }

    @Test
    fun isScheduleAllowedForTarget_whenProtectionOff_checksTargetProfileOrCurrent() {
        val allowedProfiles = setOf("Work")
        val check: (String) -> Boolean = { it in allowedProfiles }

        // Current is Default (Schedules OFF), target is Work (Schedules ON) -> allowed
        assertTrue(
            ActiveSessionControls.isScheduleAllowedForTarget(
                protectionActive = false,
                activeSessionScheduleAllowed = false,
                currentProfile = "Default",
                targetProfile = "Work",
                profileScheduleAllowed = check,
            )
        )

        // Current is Default (Schedules OFF), target is blank -> checks Default -> blocked
        assertFalse(
            ActiveSessionControls.isScheduleAllowedForTarget(
                protectionActive = false,
                activeSessionScheduleAllowed = false,
                currentProfile = "Default",
                targetProfile = "",
                profileScheduleAllowed = check,
            )
        )

        // Current is Work (Schedules ON), target is Home (Schedules OFF) -> blocked
        assertFalse(
            ActiveSessionControls.isScheduleAllowedForTarget(
                protectionActive = false,
                activeSessionScheduleAllowed = true,
                currentProfile = "Work",
                targetProfile = "Home",
                profileScheduleAllowed = check,
            )
        )
    }

    @Test
    fun isScheduleAllowedForTarget_whenProtectionActive_enforcesActiveFloorAndTargetProfile() {
        val allowedProfiles = setOf("Work")
        val check: (String) -> Boolean = { it in allowedProfiles }

        // Active floor disallows schedules -> even targeting Work (Schedules ON) is blocked
        assertFalse(
            ActiveSessionControls.isScheduleAllowedForTarget(
                protectionActive = true,
                activeSessionScheduleAllowed = false,
                currentProfile = "Default",
                targetProfile = "Work",
                profileScheduleAllowed = check,
            )
        )

        // Active floor allows schedules, targeting same profile -> allowed
        assertTrue(
            ActiveSessionControls.isScheduleAllowedForTarget(
                protectionActive = true,
                activeSessionScheduleAllowed = true,
                currentProfile = "Work",
                targetProfile = "Work",
                profileScheduleAllowed = check,
            )
        )

        // Active floor allows schedules, targeting different profile with Schedules OFF -> blocked
        assertFalse(
            ActiveSessionControls.isScheduleAllowedForTarget(
                protectionActive = true,
                activeSessionScheduleAllowed = true,
                currentProfile = "Work",
                targetProfile = "Home",
                profileScheduleAllowed = check,
            )
        )

        // Active floor allows schedules, no target profile -> allowed
        assertTrue(
            ActiveSessionControls.isScheduleAllowedForTarget(
                protectionActive = true,
                activeSessionScheduleAllowed = true,
                currentProfile = "Work",
                targetProfile = null,
                profileScheduleAllowed = check,
            )
        )
    }

    @Test
    fun routineTargetProfiles_collectsAllNonBlankStartEndAndTopLevelProfiles() {
        val spec = RoutineSpec(
            startSteps = listOf(
                RoutineStep.SetProtection(turnOn = true, profile = " Work "),
                RoutineStep.Wait(minutes = 5),
                RoutineStep.SwitchProfile(profile = "Focus"),
                RoutineStep.SetProtection(turnOn = false, profile = "   "),
            ),
            endSteps = listOf(
                RoutineStep.SwitchProfile(profile = "Evening"),
                RoutineStep.SetProtection(turnOn = false, profile = "Work"),
            ),
        )

        val profiles = ActiveSessionControls.routineTargetProfiles("Default", spec)

        assertEquals(linkedSetOf("Default", "Work", "Focus", "Evening"), profiles)
    }

    @Test
    fun isAnyScheduleOrRoutineAllowed_respectsActiveFloorVsInactiveTargets() {
        val allowedProfiles = setOf("Work")
        val check: (String) -> Boolean = { it in allowedProfiles }

        // Protection OFF, current profile disallows schedules, but a routine targets Work -> allowed
        assertTrue(
            ActiveSessionControls.isAnyScheduleOrRoutineAllowed(
                protectionActive = false,
                activeSessionScheduleAllowed = false,
                candidateTargetProfiles = listOf("Home", "Work"),
                profileScheduleAllowed = check,
            )
        )

        // Protection ON, active floor disallows schedules -> blocked even if Work allows schedules
        assertFalse(
            ActiveSessionControls.isAnyScheduleOrRoutineAllowed(
                protectionActive = true,
                activeSessionScheduleAllowed = false,
                candidateTargetProfiles = listOf("Work"),
                profileScheduleAllowed = check,
            )
        )
    }

    @Test
    fun startStepsWeakenProtection_detectsDisableAndActiveProfileSwitches() {
        val enableWithProfile = listOf(RoutineStep.SetProtection(turnOn = true, profile = "Lenient"))
        val switchProfile = listOf(RoutineStep.SwitchProfile(profile = "Lenient"))
        val disableProtection = listOf(RoutineStep.SetProtection(turnOn = false, profile = null))
        val enableCurrent = listOf(RoutineStep.SetProtection(turnOn = true, profile = null))

        assertTrue(ActiveSessionControls.startStepsWeakenProtection(enableWithProfile, baseProtectionEnabled = true))
        assertFalse(ActiveSessionControls.startStepsWeakenProtection(enableWithProfile, baseProtectionEnabled = false))

        assertTrue(ActiveSessionControls.startStepsWeakenProtection(switchProfile, baseProtectionEnabled = true))
        assertFalse(ActiveSessionControls.startStepsWeakenProtection(switchProfile, baseProtectionEnabled = false))

        assertTrue(ActiveSessionControls.startStepsWeakenProtection(disableProtection, baseProtectionEnabled = false))
        assertTrue(ActiveSessionControls.startStepsWeakenProtection(disableProtection, baseProtectionEnabled = true))

        assertFalse(ActiveSessionControls.startStepsWeakenProtection(enableCurrent, baseProtectionEnabled = true))
        assertFalse(ActiveSessionControls.startStepsWeakenProtection(enableCurrent, baseProtectionEnabled = false))
    }
}
