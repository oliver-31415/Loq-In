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

package com.oliver.loqin.platform.receiver.schedule

import android.content.Context
import com.oliver.loqin.blocking.BlockingRuntime
import com.oliver.loqin.data.prefs.AppLogStore
import com.oliver.loqin.data.prefs.AutomationModeStore
import com.oliver.loqin.data.prefs.EmergencyBypassStore
import com.oliver.loqin.data.prefs.PhoneMode
import com.oliver.loqin.data.prefs.ProfileStore
import com.oliver.loqin.data.prefs.RoutineStepRunner
import com.oliver.loqin.data.prefs.ScheduleInsights
import com.oliver.loqin.data.prefs.ScheduleRuntimeStore
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.oliver.loqin.platform.phonemode.PhoneModeController
import com.oliver.loqin.util.ProtectionChangeGate
import com.oliver.loqin.util.ProtectionChangePolicy

/**
 * Platform adapter for [RoutineStepRunner.StepExecutor].
 *
 * Every step that turns protection off or switches profiles while active passes through the exact
 * same safety gates as standard schedules ([AutomationModeStore.isScheduleAllowed],
 * [EmergencyBypassStore], [SwitchModeStore.setEnabledBySchedule] NFC lock, temporary override
 * protection, manual pause respect, and [ProtectionChangeGate] for manual "Run now" weakening).
 */
class RoutineStepExecutor(
    private val ctx: Context,
    private val schedule: ScheduleStore.Schedule,
    private val manualTest: Boolean = false,
) : RoutineStepRunner.StepExecutor {

    var anyBlocked: Boolean = false
        private set

    var anyApplied: Boolean = false
        private set

    override fun setProtection(turnOn: Boolean, profile: String?): RoutineStepRunner.ProtectionOutcome {
        val targetProfile = profile?.trim()?.takeIf { it.isNotBlank() }
        if (!ScheduleReceiver.isScheduleAllowedForTarget(ctx, targetProfile)) {
            anyBlocked = true
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=routine_${if (turnOn) "enable" else "disable"} result=blocked reason=control_mode id=${schedule.id}"
            )
            return RoutineStepRunner.ProtectionOutcome(blocked = true)
        }
        if (EmergencyBypassStore.isActive(ctx)) {
            anyBlocked = true
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=routine_${if (turnOn) "enable" else "disable"} result=blocked reason=emergency_active id=${schedule.id}"
            )
            return RoutineStepRunner.ProtectionOutcome(blocked = true)
        }

        val baseEnabledBefore = SwitchModeStore.isBaseEnabled(ctx)
        val currentProfile = ProfileStore.getCurrent(ctx)

        // Manual "Run now" must never bypass protection-change gates to weaken active protection.
        if (manualTest && !turnOn && baseEnabledBefore) {
            val decision = ProtectionChangeGate.decision(ctx, ProtectionChangePolicy.Direction.WEAKER)
            if (decision != ProtectionChangePolicy.Decision.APPLY_NOW) {
                anyBlocked = true
                AppLogStore.append(
                    ctx,
                    "Schedule",
                    "action_result action=routine_disable result=blocked reason=protection_change_gate id=${schedule.id} manual=true"
                )
                return RoutineStepRunner.ProtectionOutcome(blocked = true)
            }
        }

        if (!manualTest && turnOn && ScheduleRuntimeStore.isManualSchedulePausedFor(ctx, schedule.id)) {
            anyBlocked = true
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=routine_enable result=blocked reason=manual_paused id=${schedule.id}"
            )
            return RoutineStepRunner.ProtectionOutcome(blocked = true)
        }

        var changedProfile = false
        var prevProfile: String? = null
        var preSwitchedProfile = false
        val shouldWriteEnabled = baseEnabledBefore != turnOn
        if (shouldWriteEnabled) {
            // When starting protection from OFF for a specific target profile, switch to it first
            // so setEnabledBySchedule checks and latches the target profile's own Controls.
            if (!baseEnabledBefore &&
                turnOn &&
                targetProfile != null &&
                targetProfile != currentProfile &&
                !SwitchModeStore.hasActiveTemporaryOverride(ctx) &&
                ProfileStore.profileExists(ctx, targetProfile)
            ) {
                val applied = ProfileStore.setCurrent(ctx, targetProfile)
                if (applied) {
                    preSwitchedProfile = true
                    changedProfile = true
                    prevProfile = currentProfile
                    anyApplied = true
                    AppLogStore.append(
                        ctx,
                        "Schedule",
                        "routine_step_profile id=${schedule.id} from=$currentProfile to=$targetProfile manual=$manualTest"
                    )
                }
            }
            SwitchModeStore.setEnabledBySchedule(ctx, turnOn)
        }

        val baseEnabledAfter = SwitchModeStore.isBaseEnabled(ctx)
        val changedProtection = baseEnabledAfter != baseEnabledBefore
        val writeBlocked = shouldWriteEnabled && baseEnabledAfter != turnOn

        if (writeBlocked && !turnOn && SwitchModeStore.isNfcRequiredForDisable(ctx)) {
            anyBlocked = true
            ScheduleRuntimeStore.markDisableBlockedByNfc(ctx)
            AppLogStore.append(ctx, "Schedule", "Match failed reason=disable_blocked_by_nfc")
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=routine_disable result=blocked reason=nfc_required id=${schedule.id}"
            )
            return RoutineStepRunner.ProtectionOutcome(blocked = true)
        }

        // Update legacy ownership flags consistently with ScheduleReceiver.applySchedule.
        if (changedProtection) {
            if (baseEnabledAfter) {
                ScheduleRuntimeStore.setEnabledBySchedule(ctx, true)
                ScheduleRuntimeStore.setDisabledBySchedule(ctx, false)
            } else {
                ScheduleRuntimeStore.setDisabledBySchedule(ctx, true)
                ScheduleRuntimeStore.setEnabledBySchedule(ctx, false)
            }
        }

        if (!preSwitchedProfile && targetProfile != null && targetProfile != currentProfile) {
            val profOutcome = applyProfileSwitch(targetProfile)
            changedProfile = profOutcome.changedProfile
            prevProfile = profOutcome.previousProfile
        }

        if (changedProfile || (changedProtection && baseEnabledAfter)) {
            BlockingRuntime.ensureRunning(ctx)
        }

        if (changedProtection || changedProfile) {
            anyApplied = true
            AppLogStore.append(
                ctx,
                "Schedule",
                "routine_step_protection id=${schedule.id} name=${ScheduleInsights.scheduleDisplayName(schedule)} turnOn=$turnOn profile=${targetProfile ?: "-"} enabledBefore=$baseEnabledBefore enabledAfter=$baseEnabledAfter profileChanged=$changedProfile manual=$manualTest"
            )
        }

        return RoutineStepRunner.ProtectionOutcome(
            changedProtection = changedProtection,
            previousEnabled = if (changedProtection) baseEnabledBefore else null,
            changedProfile = changedProfile,
            previousProfile = prevProfile,
            blocked = writeBlocked,
        )
    }

    override fun switchProfile(profile: String): RoutineStepRunner.ProfileOutcome {
        val targetProfile = profile.trim()
        if (!ScheduleReceiver.isScheduleAllowedForTarget(ctx, targetProfile.takeIf { it.isNotBlank() })) {
            anyBlocked = true
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=routine_profile result=blocked reason=control_mode id=${schedule.id}"
            )
            return RoutineStepRunner.ProfileOutcome(blocked = true)
        }
        if (EmergencyBypassStore.isActive(ctx)) {
            anyBlocked = true
            AppLogStore.append(
                ctx,
                "Schedule",
                "action_result action=routine_profile result=blocked reason=emergency_active id=${schedule.id}"
            )
            return RoutineStepRunner.ProfileOutcome(blocked = true)
        }
        return applyProfileSwitch(targetProfile)
    }

    private fun applyProfileSwitch(targetProfile: String): RoutineStepRunner.ProfileOutcome {
        if (targetProfile.isBlank() || !ProfileStore.profileExists(ctx, targetProfile)) {
            AppLogStore.append(
                ctx,
                "Schedule",
                "Match failed reason=profile_missing id=${schedule.id} name=${ScheduleInsights.scheduleDisplayName(schedule)} profile=$targetProfile"
            )
            return RoutineStepRunner.ProfileOutcome(changedProfile = false)
        }
        val currentProfile = ProfileStore.getCurrent(ctx)
        if (currentProfile == targetProfile) {
            return RoutineStepRunner.ProfileOutcome(changedProfile = false)
        }
        // Manual "Run now" must not switch away from an active profile while protection changes are gated.
        if (manualTest && SwitchModeStore.isBaseEnabled(ctx)) {
            val decision = ProtectionChangeGate.decision(ctx, ProtectionChangePolicy.Direction.WEAKER)
            if (decision != ProtectionChangePolicy.Decision.APPLY_NOW) {
                anyBlocked = true
                AppLogStore.append(
                    ctx,
                    "Schedule",
                    "action_result action=routine_profile result=blocked reason=protection_change_gate id=${schedule.id} manual=true"
                )
                return RoutineStepRunner.ProfileOutcome(blocked = true)
            }
        }
        val tempOverrideActive = SwitchModeStore.hasActiveTemporaryOverride(ctx)
        if (tempOverrideActive) {
            if (SwitchModeStore.hasActiveTemporaryEnable(ctx)) {
                SwitchModeStore.setTemporaryEnableRestoreProfileFromSchedule(ctx, targetProfile)
            }
            return RoutineStepRunner.ProfileOutcome(changedProfile = false)
        }
        val applied = ProfileStore.setCurrent(ctx, targetProfile)
        if (applied) {
            anyApplied = true
            if (SwitchModeStore.isBaseEnabled(ctx)) {
                BlockingRuntime.ensureRunning(ctx)
            }
            AppLogStore.append(
                ctx,
                "Schedule",
                "routine_step_profile id=${schedule.id} from=$currentProfile to=$targetProfile manual=$manualTest"
            )
        }
        return RoutineStepRunner.ProfileOutcome(
            changedProfile = applied,
            previousProfile = if (applied) currentProfile else null,
        )
    }

    override fun setPhoneMode(mode: PhoneMode, turnOn: Boolean): Boolean {
        if (!AutomationModeStore.isScheduleAllowed(ctx) || EmergencyBypassStore.isActive(ctx)) {
            anyBlocked = true
            return false
        }
        val changed = PhoneModeController.applyRoutineModeStep(ctx, schedule.id, mode, turnOn)
        if (changed) {
            anyApplied = true
        }
        AppLogStore.append(
            ctx,
            "Routine",
            "routine_step_phone_mode id=${schedule.id} mode=${mode.name} turnOn=$turnOn changed=$changed manual=$manualTest"
        )
        return changed
    }

    override fun notify(message: String) {
        anyApplied = true
        RoutineNotifier.show(ctx, schedule, message)
    }

    override fun doNothing() {
        AppLogStore.append(
            ctx,
            "Routine",
            "routine_step_noop id=${schedule.id} manual=$manualTest"
        )
    }
}
