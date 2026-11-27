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
 * Pure state machine for executing a routine's ordered start/end steps, pausing on [RoutineStep.Wait],
 * resuming after process death/reboot, cancelling remaining steps when conditions stop matching
 * mid-wait, applying [RoutineEndMode], and enforcing cooldown.
 *
 * Zero Android dependencies so every transition can be covered by JUnit tests.
 */
object RoutineStepRunner {

    /** Small grace so alarms firing a few milliseconds early still resume a due Wait. */
    const val DEFAULT_WAIT_TOLERANCE_MS = 1_500L

    data class ProtectionOutcome(
        val changedProtection: Boolean = false,
        val previousEnabled: Boolean? = null,
        val changedProfile: Boolean = false,
        val previousProfile: String? = null,
        val blocked: Boolean = false,
    )

    data class ProfileOutcome(
        val changedProfile: Boolean = false,
        val previousProfile: String? = null,
        val blocked: Boolean = false,
    )

    interface StepExecutor {
        fun setProtection(turnOn: Boolean, profile: String?): ProtectionOutcome
        fun switchProfile(profile: String): ProfileOutcome
        fun setPhoneMode(mode: PhoneMode, turnOn: Boolean): Boolean
        fun notify(message: String)
        fun doNothing()
    }

    enum class Outcome {
        UNCHANGED,
        STARTED,
        RESUMED,
        WAITING,
        ENDED,
        CANCELLED_AND_ENDED,
        COOLDOWN_SKIPPED,
    }

    data class Result(
        val state: RoutineExecutionState,
        val outcome: Outcome,
        val stepsExecuted: Int = 0,
    )

    /**
     * Advance a routine based on its current condition evaluation.
     *
     * @param spec Routine definition.
     * @param state Persisted execution state prior to this tick.
     * @param nowMatching Whether [spec]'s conditions currently match.
     * @param wasMatching Whether conditions matched on the previous evaluation.
     * @param nowMs Current wall-clock timestamp in milliseconds.
     * @param executor Platform adapter executing each step through all safety gates.
     */
    fun evaluate(
        spec: RoutineSpec,
        state: RoutineExecutionState,
        nowMatching: Boolean,
        wasMatching: Boolean,
        nowMs: Long,
        executor: StepExecutor,
        waitToleranceMs: Long = DEFAULT_WAIT_TOLERANCE_MS,
    ): Result {
        // 1. A manual "Run now" test with a Wait step must finish its start steps even if
        //    the routine's conditions are not currently matching.
        if (state.lastRunWasManual && state.phase == RoutinePhase.RUNNING_START) {
            if (state.waitUntilMs > 0L && nowMs < state.waitUntilMs - waitToleranceMs) {
                return Result(state, Outcome.WAITING)
            }
            val (nextState, count) = runStepList(
                steps = spec.startSteps,
                startIndex = state.nextStepIndex,
                phase = RoutinePhase.RUNNING_START,
                nowMs = nowMs,
                baseState = state.copy(waitUntilMs = 0L),
                recordUndo = false,
                executor = executor,
            )
            val finalState = if (nextState.phase == RoutinePhase.IDLE) {
                nextState.copy(active = false, lastRunWasManual = false)
            } else {
                nextState
            }
            return Result(
                state = finalState,
                outcome = if (finalState.isWaiting) Outcome.WAITING else Outcome.RESUMED,
                stepsExecuted = count,
            )
        }

        // 2. Conditions currently match.
        if (nowMatching) {
            // Already active and paused on a start-phase Wait -> check if due.
            if (state.active && state.phase == RoutinePhase.RUNNING_START) {
                if (state.waitUntilMs > 0L && nowMs < state.waitUntilMs - waitToleranceMs) {
                    return Result(state, Outcome.WAITING)
                }
                val (nextState, count) = runStepList(
                    steps = spec.startSteps,
                    startIndex = state.nextStepIndex,
                    phase = RoutinePhase.RUNNING_START,
                    nowMs = nowMs,
                    baseState = state.copy(waitUntilMs = 0L),
                    recordUndo = spec.endMode == RoutineEndMode.UNDO,
                    executor = executor,
                )
                return Result(
                    state = nextState,
                    outcome = if (nextState.isWaiting) Outcome.WAITING else Outcome.RESUMED,
                    stepsExecuted = count,
                )
            }

            // Already active and start steps already finished -> stay active, nothing to do.
            if (state.active) {
                return Result(state, Outcome.UNCHANGED)
            }

            // Conditions were already matching on the previous tick (e.g. suppressed by cooldown
            // on entry) -> do not re-trigger on every minute tick until a fresh entry edge.
            if (wasMatching && state.phase != RoutinePhase.RUNNING_END) {
                return Result(state, Outcome.UNCHANGED)
            }

            // If we were waiting in RUNNING_END, re-matching cancels the remaining end steps.
            val clearedEnd = state.copy(phase = RoutinePhase.IDLE, nextStepIndex = 0, waitUntilMs = 0L)

            if (RoutineLogic.isCooldownActive(spec, clearedEnd.lastRunMs, nowMs)) {
                return Result(clearedEnd, Outcome.COOLDOWN_SKIPPED)
            }

            val starting = clearedEnd.copy(
                phase = RoutinePhase.RUNNING_START,
                nextStepIndex = 0,
                waitUntilMs = 0L,
                active = true,
                startedAtMs = nowMs,
                undo = RoutineUndoSnapshot(),
                lastRunMs = nowMs,
                lastRunWasManual = false,
            )
            val (nextState, count) = runStepList(
                steps = spec.startSteps,
                startIndex = 0,
                phase = RoutinePhase.RUNNING_START,
                nowMs = nowMs,
                baseState = starting,
                recordUndo = spec.endMode == RoutineEndMode.UNDO,
                executor = executor,
            )
            return Result(
                state = nextState,
                outcome = Outcome.STARTED,
                stepsExecuted = count,
            )
        }

        // 3. Conditions do NOT match.
        // If routine was active (either completed start steps OR waiting mid-start), end it now!
        if (state.active) {
            val wasWaitingStart = state.phase == RoutinePhase.RUNNING_START && state.isWaiting
            return runEnd(spec, state, nowMs, wasWaitingStart, executor)
        }

        // Not active, but paused on an end-phase Wait -> check if due.
        if (state.phase == RoutinePhase.RUNNING_END) {
            if (state.waitUntilMs > 0L && nowMs < state.waitUntilMs - waitToleranceMs) {
                return Result(state, Outcome.WAITING)
            }
            val (nextState, count) = runStepList(
                steps = spec.endSteps,
                startIndex = state.nextStepIndex,
                phase = RoutinePhase.RUNNING_END,
                nowMs = nowMs,
                baseState = state.copy(waitUntilMs = 0L),
                recordUndo = false,
                executor = executor,
            )
            return Result(
                state = nextState,
                outcome = if (nextState.isWaiting) Outcome.WAITING else Outcome.RESUMED,
                stepsExecuted = count,
            )
        }

        return Result(state, Outcome.UNCHANGED)
    }

    /**
     * Runs the routine's start steps once immediately ("Run now / Test" button).
     * Bypasses cooldown (user explicitly asked to test), does not arm end-mode undo on later ticks,
     * and still supports Wait steps resuming via AlarmManager.
     */
    fun runNow(
        spec: RoutineSpec,
        state: RoutineExecutionState,
        nowMs: Long,
        executor: StepExecutor,
    ): Result {
        val starting = state.copy(
            phase = RoutinePhase.RUNNING_START,
            nextStepIndex = 0,
            waitUntilMs = 0L,
            active = false,
            startedAtMs = nowMs,
            undo = RoutineUndoSnapshot(),
            lastRunMs = nowMs,
            lastRunWasManual = true,
        )
        val (nextState, count) = runStepList(
            steps = spec.startSteps,
            startIndex = 0,
            phase = RoutinePhase.RUNNING_START,
            nowMs = nowMs,
            baseState = starting,
            recordUndo = false,
            executor = executor,
        )
        val finalState = if (nextState.phase == RoutinePhase.IDLE) {
            nextState.copy(lastRunWasManual = false)
        } else {
            nextState
        }
        return Result(
            state = finalState,
            outcome = Outcome.STARTED,
            stepsExecuted = count,
        )
    }

    private fun runEnd(
        spec: RoutineSpec,
        state: RoutineExecutionState,
        nowMs: Long,
        wasWaitingStart: Boolean,
        executor: StepExecutor,
    ): Result {
        val outcome = if (wasWaitingStart) Outcome.CANCELLED_AND_ENDED else Outcome.ENDED
        return when (spec.endMode) {
            RoutineEndMode.DO_NOTHING -> {
                val cleared = state.copy(
                    phase = RoutinePhase.IDLE,
                    nextStepIndex = 0,
                    waitUntilMs = 0L,
                    active = false,
                    undo = RoutineUndoSnapshot(),
                    lastRunWasManual = false,
                )
                Result(cleared, outcome, stepsExecuted = 0)
            }

            RoutineEndMode.UNDO -> {
                var count = 0
                val undo = state.undo
                if (undo.changedProtection && undo.previousEnabled != null) {
                    executor.setProtection(
                        turnOn = undo.previousEnabled,
                        profile = if (undo.previousEnabled && undo.changedProfile) undo.previousProfile else null,
                    )
                    count++
                    if (!undo.previousEnabled && undo.changedProfile && !undo.previousProfile.isNullOrBlank()) {
                        executor.switchProfile(undo.previousProfile)
                        count++
                    }
                } else if (undo.changedProfile && !undo.previousProfile.isNullOrBlank()) {
                    executor.switchProfile(undo.previousProfile)
                    count++
                }
                for (mode in undo.modesTurnedOn) {
                    executor.setPhoneMode(mode, turnOn = false)
                    count++
                }
                for (mode in undo.modesTurnedOff) {
                    executor.setPhoneMode(mode, turnOn = true)
                    count++
                }
                val cleared = state.copy(
                    phase = RoutinePhase.IDLE,
                    nextStepIndex = 0,
                    waitUntilMs = 0L,
                    active = false,
                    undo = RoutineUndoSnapshot(),
                    lastRunWasManual = false,
                )
                Result(cleared, outcome, stepsExecuted = count)
            }

            RoutineEndMode.RUN_STEPS -> {
                val startingEnd = state.copy(
                    phase = RoutinePhase.RUNNING_END,
                    nextStepIndex = 0,
                    waitUntilMs = 0L,
                    active = false,
                    undo = RoutineUndoSnapshot(),
                    lastRunWasManual = false,
                )
                val (nextState, count) = runStepList(
                    steps = spec.endSteps,
                    startIndex = 0,
                    phase = RoutinePhase.RUNNING_END,
                    nowMs = nowMs,
                    baseState = startingEnd,
                    recordUndo = false,
                    executor = executor,
                )
                Result(nextState, outcome, stepsExecuted = count)
            }
        }
    }

    private fun runStepList(
        steps: List<RoutineStep>,
        startIndex: Int,
        phase: RoutinePhase,
        nowMs: Long,
        baseState: RoutineExecutionState,
        recordUndo: Boolean,
        executor: StepExecutor,
    ): Pair<RoutineExecutionState, Int> {
        var undo = baseState.undo
        var executed = 0
        var i = startIndex
        while (i < steps.size) {
            when (val step = steps[i]) {
                is RoutineStep.Wait -> {
                    val mins = step.minutes.coerceAtLeast(1)
                    val resumeAt = nowMs + mins * 60_000L
                    val waiting = baseState.copy(
                        phase = phase,
                        nextStepIndex = i + 1,
                        waitUntilMs = resumeAt,
                        undo = undo,
                    )
                    return waiting to executed
                }

                is RoutineStep.SetProtection -> {
                    val out = executor.setProtection(step.turnOn, step.profile)
                    executed++
                    if (recordUndo) {
                        if (out.changedProtection && !undo.changedProtection) {
                            undo = undo.copy(changedProtection = true, previousEnabled = out.previousEnabled)
                        }
                        if (out.changedProfile && !undo.changedProfile) {
                            undo = undo.copy(changedProfile = true, previousProfile = out.previousProfile)
                        }
                    }
                }

                is RoutineStep.SwitchProfile -> {
                    val out = executor.switchProfile(step.profile)
                    executed++
                    if (recordUndo && out.changedProfile && !undo.changedProfile) {
                        undo = undo.copy(changedProfile = true, previousProfile = out.previousProfile)
                    }
                }

                is RoutineStep.SetPhoneMode -> {
                    val changed = executor.setPhoneMode(step.mode, step.turnOn)
                    executed++
                    if (recordUndo && changed) {
                        undo = if (step.turnOn) {
                            if (step.mode in undo.modesTurnedOff) {
                                undo.copy(modesTurnedOff = undo.modesTurnedOff - step.mode)
                            } else {
                                undo.copy(modesTurnedOn = undo.modesTurnedOn + step.mode)
                            }
                        } else {
                            if (step.mode in undo.modesTurnedOn) {
                                undo.copy(modesTurnedOn = undo.modesTurnedOn - step.mode)
                            } else {
                                undo.copy(modesTurnedOff = undo.modesTurnedOff + step.mode)
                            }
                        }
                    }
                }

                RoutineStep.DoNothing -> {
                    executor.doNothing()
                    executed++
                }

                is RoutineStep.Notify -> {
                    if (step.message.isNotBlank()) {
                        executor.notify(step.message)
                    }
                    executed++
                }
            }
            i++
        }
        val finished = baseState.copy(
            phase = RoutinePhase.IDLE,
            nextStepIndex = 0,
            waitUntilMs = 0L,
            undo = undo,
        )
        return finished to executed
    }
}
