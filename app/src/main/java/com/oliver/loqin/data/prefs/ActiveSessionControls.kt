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
 * Pure-JVM safety rules for per-profile Controls, Emergency Unlock, and Notification Blocking
 * while a protection session is active.
 *
 * Design:
 * - While protection is OFF, each profile is completely independent — switching profiles applies
 *   the newly selected profile's own Controls, Emergency Unlock toggle, and Notification Blocking.
 * - While protection is ON (including active breaks/temporary overrides), the session latches a
 *   strictest-controls floor from the starting profile. Whenever the profile switches during that
 *   session (via Home picker, NFC/QR/barcode tag, schedule, or routine), the floor tightens to the
 *   strictest combination of the existing floor and the newly selected profile:
 *   - Control channels: intersected (`floor && next`). If two profiles have disjoint channels
 *     (e.g. NFC-only -> Button-only), the intersection would leave zero exit channels; in that
 *     case the existing floor's channels are retained so protection NEVER weakens AND the user is
 *     NEVER locked out.
 *   - Active-state exceptions (`allowAppPicking`, `allowProfileSwitching`, `allowScheduleEditing`,
 *     `allowNfcTagWriting`) and `allowButtonEnable`: `floor && next` (false is stricter).
 *   - Emergency Unlock feature toggle: `floor && next` (disabled is stricter).
 *   - Notification Blocking toggle: `floor || next` (enabled is stricter).
 * - When protection turns fully OFF, the floor is cleared and the current profile's own settings
 *   apply again.
 */
object ActiveSessionControls {

    data class Snapshot(
        val allowButton: Boolean,
        val allowSchedule: Boolean,
        val allowNfc: Boolean,
        val allowQr: Boolean,
        val allowBarcode: Boolean,
        val allowPartner: Boolean,
        val allowButtonEnable: Boolean,
        val allowAppPicking: Boolean,
        val allowProfileSwitching: Boolean,
        val allowScheduleEditing: Boolean,
        val allowNfcTagWriting: Boolean,
        val emergencyFeatureEnabled: Boolean,
        val notificationBlockEnabled: Boolean,
    ) {
        val hasAnyChannel: Boolean
            get() = allowButton || allowSchedule || allowNfc || allowQr || allowBarcode || allowPartner
    }

    /**
     * Combines the existing active-session [floor] with a newly switched-to profile's [candidate]
     * snapshot so switching profiles while protection is active can never weaken protection.
     */
    fun tighten(floor: Snapshot, candidate: Snapshot): Snapshot {
        val intButton = floor.allowButton && candidate.allowButton
        val intSchedule = floor.allowSchedule && candidate.allowSchedule
        val intNfc = floor.allowNfc && candidate.allowNfc
        val intQr = floor.allowQr && candidate.allowQr
        val intBarcode = floor.allowBarcode && candidate.allowBarcode
        val intPartner = floor.allowPartner && candidate.allowPartner
        val intersectedNonEmpty =
            intButton || intSchedule || intNfc || intQr || intBarcode || intPartner

        return Snapshot(
            allowButton = if (intersectedNonEmpty) intButton else floor.allowButton,
            allowSchedule = if (intersectedNonEmpty) intSchedule else floor.allowSchedule,
            allowNfc = if (intersectedNonEmpty) intNfc else floor.allowNfc,
            allowQr = if (intersectedNonEmpty) intQr else floor.allowQr,
            allowBarcode = if (intersectedNonEmpty) intBarcode else floor.allowBarcode,
            allowPartner = if (intersectedNonEmpty) intPartner else floor.allowPartner,
            allowButtonEnable = floor.allowButtonEnable && candidate.allowButtonEnable,
            allowAppPicking = floor.allowAppPicking && candidate.allowAppPicking,
            allowProfileSwitching = floor.allowProfileSwitching && candidate.allowProfileSwitching,
            allowScheduleEditing = floor.allowScheduleEditing && candidate.allowScheduleEditing,
            allowNfcTagWriting = floor.allowNfcTagWriting && candidate.allowNfcTagWriting,
            emergencyFeatureEnabled = floor.emergencyFeatureEnabled && candidate.emergencyFeatureEnabled,
            notificationBlockEnabled = floor.notificationBlockEnabled || candidate.notificationBlockEnabled,
        )
    }

    /**
     * Consistent per-profile Schedule control gate shared by plain schedules and routines:
     * - While protection is active: the active session's Schedule control MUST be allowed. If the
     *   action also switches to a different [targetProfile], that target profile must also allow
     *   Schedules (matching 833d80e7's plain-schedule rule).
     * - While protection is inactive: checks [targetProfile] if non-blank, otherwise [currentProfile].
     */
    fun isScheduleAllowedForTarget(
        protectionActive: Boolean,
        activeSessionScheduleAllowed: Boolean,
        currentProfile: String,
        targetProfile: String?,
        profileScheduleAllowed: (String) -> Boolean,
    ): Boolean {
        val cleanCurrent = PerProfilePrefKeys.sanitizeProfile(currentProfile)
        val cleanTarget = targetProfile?.trim()?.takeIf { it.isNotBlank() }
        if (protectionActive) {
            if (!activeSessionScheduleAllowed) return false
            if (cleanTarget == null) return true
            if (PerProfilePrefKeys.sanitizeProfile(cleanTarget) == cleanCurrent) return true
            return profileScheduleAllowed(cleanTarget)
        }
        val effectiveProfile = cleanTarget ?: cleanCurrent
        return profileScheduleAllowed(effectiveProfile)
    }

    /** Collects every non-blank profile targeted by a routine's top-level profile or steps. */
    fun routineTargetProfiles(scheduleProfile: String, spec: RoutineSpec): Set<String> {
        val profiles = linkedSetOf<String>()
        scheduleProfile.trim().takeIf { it.isNotBlank() }?.let { profiles += it }
        fun collectSteps(steps: List<RoutineStep>) {
            for (step in steps) {
                when (step) {
                    is RoutineStep.SetProtection ->
                        step.profile?.trim()?.takeIf { it.isNotBlank() }?.let { profiles += it }
                    is RoutineStep.SwitchProfile ->
                        step.profile.trim().takeIf { it.isNotBlank() }?.let { profiles += it }
                    else -> Unit
                }
            }
        }
        collectSteps(spec.startSteps)
        collectSteps(spec.endSteps)
        return profiles
    }

    /**
     * Gate for whether a tick or manual run has any eligible schedule/routine channel:
     * - While protection is active: strictly gated by [activeSessionScheduleAllowed].
     * - While protection is inactive: allowed if current profile allows Schedules, OR any candidate
     *   target profile allows Schedules.
     */
    fun isAnyScheduleOrRoutineAllowed(
        protectionActive: Boolean,
        activeSessionScheduleAllowed: Boolean,
        candidateTargetProfiles: Collection<String>,
        profileScheduleAllowed: (String) -> Boolean,
    ): Boolean {
        if (protectionActive) return activeSessionScheduleAllowed
        if (activeSessionScheduleAllowed) return true
        return candidateTargetProfiles.any { profile ->
            profile.isNotBlank() && profileScheduleAllowed(profile)
        }
    }

    /**
     * Returns true when a routine's start steps contain any weakening action relative to the
     * current protection state (turning protection off, or switching profile while base protection
     * is already enabled).
     */
    fun startStepsWeakenProtection(
        startSteps: List<RoutineStep>,
        baseProtectionEnabled: Boolean,
    ): Boolean {
        return startSteps.any { step ->
            when (step) {
                is RoutineStep.SetProtection ->
                    !step.turnOn || (baseProtectionEnabled && !step.profile.isNullOrBlank())
                is RoutineStep.SwitchProfile -> baseProtectionEnabled
                else -> false
            }
        }
    }
}
