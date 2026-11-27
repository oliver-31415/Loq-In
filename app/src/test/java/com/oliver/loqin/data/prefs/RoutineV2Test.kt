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

import com.oliver.loqin.platform.receiver.location.LocationTriggerMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class RoutineV2Test {

    private val allDays = 127

    private fun calAt(hour: Int, minute: Int, dayOfWeek: Int = Calendar.MONDAY): Long {
        val c = Calendar.getInstance(TimeZone.getDefault())
        c.set(Calendar.YEAR, 2026)
        c.set(Calendar.MONTH, Calendar.MARCH)
        // 2026-03-02 is Monday
        val dayOfMonth = when (dayOfWeek) {
            Calendar.MONDAY -> 2
            Calendar.TUESDAY -> 3
            Calendar.WEDNESDAY -> 4
            Calendar.THURSDAY -> 5
            Calendar.FRIDAY -> 6
            Calendar.SATURDAY -> 7
            Calendar.SUNDAY -> 8
            else -> 2
        }
        c.set(Calendar.DAY_OF_MONTH, dayOfMonth)
        c.set(Calendar.HOUR_OF_DAY, hour)
        c.set(Calendar.MINUTE, minute)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    private fun baseEval(
        nowMs: Long = calAt(10, 0),
        wifiConnected: Boolean = false,
        wifiSsid: String? = null,
        wifiSsidKnown: Boolean = true,
        btConnected: Boolean = false,
        btDeviceName: String? = null,
        btDeviceAddress: String? = null,
        insidePlaces: Set<String> = emptySet(),
        isCharging: Boolean = false,
        batteryPercent: Int? = null,
    ) = RoutineLogic.EvalContext(
        inTimeWindow = {
            val c = Calendar.getInstance(TimeZone.getDefault()).apply { timeInMillis = nowMs }
            ScheduleWindow.coversWindow(it.daysMask, it.startMinutes, it.endMinutes, c)
        },
        isInsidePlace = { it.id in insidePlaces },
        wifiConnected = wifiConnected || !wifiSsid.isNullOrBlank(),
        wifiSsid = wifiSsid,
        wifiSsidKnown = wifiSsidKnown,
        btConnected = btConnected || !btDeviceName.isNullOrBlank() || !btDeviceAddress.isNullOrBlank(),
        btDeviceName = btDeviceName,
        btDeviceAddress = btDeviceAddress,
        isCharging = isCharging,
        batteryPercent = batteryPercent,
    )

    private class FakeExecutor(
        var protectionEnabled: Boolean = false,
        var activeProfile: String = "Default",
        val activeModes: MutableSet<PhoneMode> = linkedSetOf(),
        var blockWeakening: Boolean = false,
    ) : RoutineStepRunner.StepExecutor {
        val log = mutableListOf<String>()

        override fun setProtection(turnOn: Boolean, profile: String?): RoutineStepRunner.ProtectionOutcome {
            if (!turnOn && blockWeakening) {
                log += "setProtection(off):BLOCKED"
                return RoutineStepRunner.ProtectionOutcome(blocked = true)
            }
            val prevEnabled = protectionEnabled
            val prevProfile = activeProfile
            val changedProt = prevEnabled != turnOn
            protectionEnabled = turnOn
            var changedProf = false
            if (turnOn && !profile.isNullOrBlank() && profile != activeProfile) {
                activeProfile = profile
                changedProf = true
            }
            log += "setProtection(${if (turnOn) "on" else "off"},${profile ?: "-"})"
            return RoutineStepRunner.ProtectionOutcome(
                changedProtection = changedProt,
                previousEnabled = if (changedProt) prevEnabled else null,
                changedProfile = changedProf,
                previousProfile = if (changedProf) prevProfile else null,
            )
        }

        override fun switchProfile(profile: String): RoutineStepRunner.ProfileOutcome {
            if (blockWeakening) {
                log += "switchProfile($profile):BLOCKED"
                return RoutineStepRunner.ProfileOutcome(blocked = true)
            }
            val prev = activeProfile
            val changed = prev != profile
            activeProfile = profile
            log += "switchProfile($profile)"
            return RoutineStepRunner.ProfileOutcome(
                changedProfile = changed,
                previousProfile = if (changed) prev else null,
            )
        }

        override fun setPhoneMode(mode: PhoneMode, turnOn: Boolean): Boolean {
            val changed = if (turnOn) activeModes.add(mode) else activeModes.remove(mode)
            log += "setPhoneMode(${mode.name},${if (turnOn) "on" else "off"})"
            return changed
        }

        override fun notify(message: String) {
            log += "notify($message)"
        }

        override fun doNothing() {
            log += "doNothing"
        }
    }

    // -------------------------------------------------------------------------
    // 1. Conditions: AND / OR / NOT / multiple same-type / Charging & Battery
    // -------------------------------------------------------------------------

    @Test
    fun v2OrIncludesTimeAsGateInput() {
        val spec = RoutineSpec(
            matchAny = true,
            legacyTimeFilter = false,
            conditions = listOf(
                RoutineCondition.Time(
                    id = "t1",
                    daysMask = allDays,
                    startMinutes = 9 * 60,
                    endMinutes = 17 * 60,
                ),
                RoutineCondition.Wifi(id = "w1", ssid = "Office"),
            ),
            startSteps = listOf(RoutineStep.DoNothing),
        )
        // Inside time window, not on Wi-Fi -> matches under OR!
        assertTrue(RoutineLogic.matches(spec, baseEval(nowMs = calAt(10, 0), wifiSsid = "Home")))
        // Outside time window, ON Office Wi-Fi -> ALSO matches under OR!
        assertTrue(RoutineLogic.matches(spec, baseEval(nowMs = calAt(22, 0), wifiSsid = "Office")))
        // Outside time window, NOT on Office Wi-Fi -> does not match.
        assertFalse(RoutineLogic.matches(spec, baseEval(nowMs = calAt(22, 0), wifiSsid = "Home")))
    }

    @Test
    fun v2AndRequiresAllConditionsIncludingMultipleSameType() {
        val spec = RoutineSpec(
            matchAny = false,
            conditions = listOf(
                RoutineCondition.Time(id = "t1", daysMask = allDays, startMinutes = 8 * 60, endMinutes = 20 * 60),
                RoutineCondition.Time(id = "t2", daysMask = allDays, startMinutes = 10 * 60, endMinutes = 12 * 60),
                RoutineCondition.Charging(id = "c1"),
                RoutineCondition.BatteryBelow(id = "b1", percent = 30),
            ),
            startSteps = listOf(RoutineStep.DoNothing),
        )
        assertTrue(RoutineLogic.matches(spec, baseEval(nowMs = calAt(11, 0), isCharging = true, batteryPercent = 25)))
        assertFalse(RoutineLogic.matches(spec, baseEval(nowMs = calAt(15, 0), isCharging = true, batteryPercent = 25)))
        assertFalse(RoutineLogic.matches(spec, baseEval(nowMs = calAt(11, 0), isCharging = false, batteryPercent = 25)))
        assertFalse(RoutineLogic.matches(spec, baseEval(nowMs = calAt(11, 0), isCharging = true, batteryPercent = 30)))
    }

    @Test
    fun multipleSameTypeWifiConditionsWithOr() {
        val spec = RoutineSpec(
            matchAny = true,
            conditions = listOf(
                RoutineCondition.Wifi(id = "w1", ssid = "Home-5G"),
                RoutineCondition.Wifi(id = "w2", ssid = "Home-2.4G"),
            ),
            startSteps = listOf(RoutineStep.DoNothing),
        )
        assertTrue(RoutineLogic.matches(spec, baseEval(wifiSsid = "Home-5G")))
        assertTrue(RoutineLogic.matches(spec, baseEval(wifiSsid = "home-2.4g")))
        assertFalse(RoutineLogic.matches(spec, baseEval(wifiSsid = "CoffeeShop")))
    }

    @Test
    fun negatedConditionsAcrossAllTypes() {
        // Negated Time: outside 09:00-17:00
        val notTime = RoutineCondition.Time(id = "t1", negated = true, daysMask = allDays, startMinutes = 9 * 60, endMinutes = 17 * 60)
        assertFalse(RoutineLogic.matchesCondition(notTime, baseEval(nowMs = calAt(12, 0))))
        assertTrue(RoutineLogic.matchesCondition(notTime, baseEval(nowMs = calAt(20, 0))))

        // Negated Wi-Fi: must NOT false-trigger when connected to Wi-Fi with unknown/redacted SSID
        val notWifi = RoutineCondition.Wifi(id = "w1", negated = true, ssid = "Home")
        assertFalse(RoutineLogic.matchesCondition(notWifi, baseEval(wifiConnected = true, wifiSsid = "Home", wifiSsidKnown = true)))
        assertTrue(RoutineLogic.matchesCondition(notWifi, baseEval(wifiConnected = true, wifiSsid = "Office", wifiSsidKnown = true)))
        assertTrue(RoutineLogic.matchesCondition(notWifi, baseEval(wifiConnected = false, wifiSsid = null, wifiSsidKnown = true)))
        assertFalse(RoutineLogic.matchesCondition(notWifi, baseEval(wifiConnected = true, wifiSsid = null, wifiSsidKnown = false)))

        // Negated Bluetooth
        val notBt = RoutineCondition.Bluetooth(id = "bt1", negated = true, deviceName = "Car", deviceAddress = "AA:BB:CC:DD:EE:FF")
        assertFalse(RoutineLogic.matchesCondition(notBt, baseEval(btConnected = true, btDeviceAddress = "aa:bb:cc:dd:ee:ff")))
        assertTrue(RoutineLogic.matchesCondition(notBt, baseEval(btConnected = true, btDeviceAddress = "11:22:33:44:55:66")))
        assertTrue(RoutineLogic.matchesCondition(notBt, baseEval(btConnected = false)))

        // Negated Place (away from)
        val notPlace = RoutineCondition.Place(id = "p1", negated = true, label = "Office", lat = 51.5, lng = -0.1)
        assertFalse(RoutineLogic.matchesCondition(notPlace, baseEval(insidePlaces = setOf("p1"))))
        assertTrue(RoutineLogic.matchesCondition(notPlace, baseEval(insidePlaces = setOf("p2"))))

        // Negated Charging (not charging)
        val notCharging = RoutineCondition.Charging(id = "c1", negated = true)
        assertTrue(RoutineLogic.matchesCondition(notCharging, baseEval(isCharging = false)))
        assertFalse(RoutineLogic.matchesCondition(notCharging, baseEval(isCharging = true)))

        // Negated BatteryBelow (battery at or above N%) + unknown battery returns false
        val batteryAtLeast = RoutineCondition.BatteryBelow(id = "b1", negated = true, percent = 20)
        assertTrue(RoutineLogic.matchesCondition(batteryAtLeast, baseEval(batteryPercent = 20)))
        assertTrue(RoutineLogic.matchesCondition(batteryAtLeast, baseEval(batteryPercent = 85)))
        assertFalse(RoutineLogic.matchesCondition(batteryAtLeast, baseEval(batteryPercent = 19)))
        assertFalse(RoutineLogic.matchesCondition(batteryAtLeast, baseEval(batteryPercent = null)))
    }

    @Test
    fun emptyConditionsNeverMatch() {
        val spec = RoutineSpec(conditions = emptyList(), startSteps = listOf(RoutineStep.DoNothing))
        assertFalse(RoutineLogic.matches(spec, baseEval(isCharging = true, batteryPercent = 5)))
    }

    // -------------------------------------------------------------------------
    // 2. Step sequencing, Wait persistence/resumption, cancellation, DoNothing
    // -------------------------------------------------------------------------

    @Test
    fun orderedStepsWithWaitAndDoNothingResumeCleanly() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(
                RoutineStep.SetProtection(turnOn = true, profile = "Deep Work"),
                RoutineStep.DoNothing,
                RoutineStep.Wait(minutes = 5),
                RoutineStep.SetPhoneMode(mode = PhoneMode.DND, turnOn = true),
                RoutineStep.Notify(message = "Locked in!"),
            ),
            endMode = RoutineEndMode.UNDO,
        )
        val exec = FakeExecutor(protectionEnabled = false, activeProfile = "Default")
        val t0 = 1_000_000L

        // Entry: runs SetProtection, DoNothing, pauses at Wait(5).
        val r1 = RoutineStepRunner.evaluate(spec, RoutineExecutionState(), nowMatching = true, wasMatching = false, nowMs = t0, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.STARTED, r1.outcome)
        assertTrue(r1.state.active)
        assertTrue(r1.state.isWaiting)
        assertEquals(RoutinePhase.RUNNING_START, r1.state.phase)
        assertEquals(3, r1.state.nextStepIndex)
        assertEquals(t0 + 5 * 60_000L, r1.state.waitUntilMs)
        assertEquals(listOf("setProtection(on,Deep Work)", "doNothing"), exec.log)
        assertTrue(exec.protectionEnabled)
        assertEquals("Deep Work", exec.activeProfile)
        assertTrue(exec.activeModes.isEmpty())

        // Simulate process death & reboot: serialize and deserialize execution state!
        val restored = RoutineSpecJson.execStateFromJson(RoutineSpecJson.execStateToJson(r1.state))
        assertEquals(r1.state, restored)

        // Tick 2 minutes later -> still waiting, nothing new runs.
        val r2 = RoutineStepRunner.evaluate(spec, restored, nowMatching = true, wasMatching = true, nowMs = t0 + 2 * 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.WAITING, r2.outcome)
        assertEquals(0, r2.stepsExecuted)

        // Tick at due time (even 500ms early within tolerance) -> resumes DND & Notify and completes!
        val r3 = RoutineStepRunner.evaluate(spec, r2.state, nowMatching = true, wasMatching = true, nowMs = t0 + 5 * 60_000L - 500L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.RESUMED, r3.outcome)
        assertTrue(r3.state.active)
        assertFalse(r3.state.isWaiting)
        assertEquals(RoutinePhase.IDLE, r3.state.phase)
        assertEquals(2, r3.stepsExecuted)
        assertTrue(PhoneMode.DND in exec.activeModes)
        assertEquals(
            listOf("setProtection(on,Deep Work)", "doNothing", "setPhoneMode(DND,on)", "notify(Locked in!)"),
            exec.log,
        )

        // Exit -> UNDO restores protection (off), profile ("Default"), and DND (off).
        val r4 = RoutineStepRunner.evaluate(spec, r3.state, nowMatching = false, wasMatching = true, nowMs = t0 + 10 * 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.ENDED, r4.outcome)
        assertFalse(r4.state.active)
        assertFalse(exec.protectionEnabled)
        assertEquals("Default", exec.activeProfile)
        assertTrue(exec.activeModes.isEmpty())
    }

    @Test
    fun stopMatchingMidWaitCancelsRemainingStepsAndPartiallyUndoes() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(
                RoutineStep.SetProtection(turnOn = true, profile = "Focus"),
                RoutineStep.Wait(minutes = 10),
                RoutineStep.SetPhoneMode(mode = PhoneMode.DND, turnOn = true),
            ),
            endMode = RoutineEndMode.UNDO,
        )
        val exec = FakeExecutor(protectionEnabled = false, activeProfile = "Default")
        val t0 = 2_000_000L

        val r1 = RoutineStepRunner.evaluate(spec, RoutineExecutionState(), nowMatching = true, wasMatching = false, nowMs = t0, executor = exec)
        assertTrue(r1.state.isWaiting)
        assertTrue(exec.protectionEnabled)
        assertEquals("Focus", exec.activeProfile)

        // Conditions stop matching 3 minutes into the 10-minute wait!
        val r2 = RoutineStepRunner.evaluate(spec, r1.state, nowMatching = false, wasMatching = true, nowMs = t0 + 3 * 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.CANCELLED_AND_ENDED, r2.outcome)
        assertFalse(r2.state.active)
        assertFalse(r2.state.isWaiting)
        assertEquals(RoutinePhase.IDLE, r2.state.phase)
        // Protection & profile undone; DND was NEVER touched!
        assertFalse(exec.protectionEnabled)
        assertEquals("Default", exec.activeProfile)
        assertFalse(exec.log.any { it.contains("setPhoneMode") })
    }

    @Test
    fun blockedWeakeningStepIsNotRecordedForUndo() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(RoutineStep.SetProtection(turnOn = false)),
            endMode = RoutineEndMode.UNDO,
        )
        val exec = FakeExecutor(protectionEnabled = true, blockWeakening = true)
        val t0 = 3_000_000L

        val r1 = RoutineStepRunner.evaluate(spec, RoutineExecutionState(), nowMatching = true, wasMatching = false, nowMs = t0, executor = exec)
        assertTrue(exec.protectionEnabled)
        assertFalse(r1.state.undo.changedProtection)
        assertTrue(r1.state.undo.isEmpty)

        // Exiting should not touch protection since the start step was blocked.
        val countBefore = exec.log.size
        RoutineStepRunner.evaluate(spec, r1.state, nowMatching = false, wasMatching = true, nowMs = t0 + 60_000L, executor = exec)
        assertEquals(countBefore, exec.log.size)
    }

    // -------------------------------------------------------------------------
    // 3. End modes: RUN_STEPS (incl. Wait & re-match cancellation) & DO_NOTHING
    // -------------------------------------------------------------------------

    @Test
    fun endModeRunStepsExecutesCustomEndStepsIncludingWait() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(RoutineStep.SetProtection(turnOn = true, profile = "Focus")),
            endMode = RoutineEndMode.RUN_STEPS,
            endSteps = listOf(
                RoutineStep.Notify(message = "Cooling down"),
                RoutineStep.Wait(minutes = 2),
                RoutineStep.SetProtection(turnOn = false),
            ),
        )
        val exec = FakeExecutor(protectionEnabled = false, activeProfile = "Default")
        val t0 = 5_000_000L

        val r1 = RoutineStepRunner.evaluate(spec, RoutineExecutionState(), nowMatching = true, wasMatching = false, nowMs = t0, executor = exec)
        assertTrue(exec.protectionEnabled)

        // Conditions stop matching -> runs Notify, waits 2 min before SetProtection(false).
        val r2 = RoutineStepRunner.evaluate(spec, r1.state, nowMatching = false, wasMatching = true, nowMs = t0 + 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.ENDED, r2.outcome)
        assertFalse(r2.state.active)
        assertEquals(RoutinePhase.RUNNING_END, r2.state.phase)
        assertTrue(r2.state.isWaiting)
        assertTrue(exec.protectionEnabled) // still on during wait

        // 2 minutes later -> SetProtection(false) runs and turns protection off.
        val r3 = RoutineStepRunner.evaluate(spec, r2.state, nowMatching = false, wasMatching = false, nowMs = t0 + 3 * 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.RESUMED, r3.outcome)
        assertFalse(r3.state.isWaiting)
        assertEquals(RoutinePhase.IDLE, r3.state.phase)
        assertFalse(exec.protectionEnabled)
    }

    @Test
    fun rematchDuringEndWaitCancelsRemainingEndStepsAndRestarts() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(RoutineStep.Notify(message = "Started")),
            endMode = RoutineEndMode.RUN_STEPS,
            endSteps = listOf(
                RoutineStep.Wait(minutes = 5),
                RoutineStep.SetProtection(turnOn = false),
            ),
        )
        val exec = FakeExecutor(protectionEnabled = true)
        val t0 = 6_000_000L

        val r1 = RoutineStepRunner.evaluate(spec, RoutineExecutionState(), nowMatching = true, wasMatching = false, nowMs = t0, executor = exec)
        val r2 = RoutineStepRunner.evaluate(spec, r1.state, nowMatching = false, wasMatching = true, nowMs = t0 + 60_000L, executor = exec)
        assertEquals(RoutinePhase.RUNNING_END, r2.state.phase)
        assertTrue(r2.state.isWaiting)

        // Conditions re-match before end wait finishes -> SetProtection(false) is cancelled, start runs again!
        val r3 = RoutineStepRunner.evaluate(spec, r2.state, nowMatching = true, wasMatching = false, nowMs = t0 + 120_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.STARTED, r3.outcome)
        assertTrue(r3.state.active)
        assertFalse(r3.state.isWaiting)
        assertTrue(exec.protectionEnabled) // SetProtection(false) never ran
    }

    @Test
    fun endModeDoNothingLeavesChangesInPlace() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(
                RoutineStep.SetProtection(turnOn = true, profile = "Strict"),
                RoutineStep.SetPhoneMode(mode = PhoneMode.DND, turnOn = true),
            ),
            endMode = RoutineEndMode.DO_NOTHING,
        )
        val exec = FakeExecutor(protectionEnabled = false, activeProfile = "Default")
        val t0 = 7_000_000L

        val r1 = RoutineStepRunner.evaluate(spec, RoutineExecutionState(), nowMatching = true, wasMatching = false, nowMs = t0, executor = exec)
        assertTrue(exec.protectionEnabled)
        assertEquals("Strict", exec.activeProfile)
        assertTrue(PhoneMode.DND in exec.activeModes)

        val logBeforeEnd = exec.log.size
        val r2 = RoutineStepRunner.evaluate(spec, r1.state, nowMatching = false, wasMatching = true, nowMs = t0 + 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.ENDED, r2.outcome)
        assertFalse(r2.state.active)
        assertEquals(logBeforeEnd, exec.log.size)
        // Everything left untouched!
        assertTrue(exec.protectionEnabled)
        assertEquals("Strict", exec.activeProfile)
        assertTrue(PhoneMode.DND in exec.activeModes)
    }

    // -------------------------------------------------------------------------
    // 4. Cooldown & Manual "Run now"
    // -------------------------------------------------------------------------

    @Test
    fun cooldownSuppressesFlappingAndAllowsAfterWindow() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(RoutineStep.Notify(message = "Ping")),
            endMode = RoutineEndMode.DO_NOTHING,
            cooldownMinutes = 10,
        )
        val exec = FakeExecutor()
        val t0 = 10_000_000L

        // Run #1 at t0
        val r1 = RoutineStepRunner.evaluate(spec, RoutineExecutionState(), nowMatching = true, wasMatching = false, nowMs = t0, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.STARTED, r1.outcome)
        assertEquals(1, exec.log.size)

        // End at t0 + 1 min
        val r2 = RoutineStepRunner.evaluate(spec, r1.state, nowMatching = false, wasMatching = true, nowMs = t0 + 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.ENDED, r2.outcome)

        // Re-trigger at t0 + 5 min -> skipped by 10-min cooldown!
        val r3 = RoutineStepRunner.evaluate(spec, r2.state, nowMatching = true, wasMatching = false, nowMs = t0 + 5 * 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.COOLDOWN_SKIPPED, r3.outcome)
        assertFalse(r3.state.active)
        assertEquals(1, exec.log.size)

        // Still matching at t0 + 11 min (no fresh exit/entry edge) -> stays unchanged.
        val r4 = RoutineStepRunner.evaluate(spec, r3.state, nowMatching = true, wasMatching = true, nowMs = t0 + 11 * 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.UNCHANGED, r4.outcome)

        // Fresh entry after exit at t0 + 12 min -> allowed!
        val r5 = RoutineStepRunner.evaluate(spec, r4.state, nowMatching = true, wasMatching = false, nowMs = t0 + 12 * 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.STARTED, r5.outcome)
        assertEquals(2, exec.log.size)

        // Clock jumped backwards (nowMs < lastRunMs) -> cooldown does not permanently lock out.
        assertFalse(RoutineLogic.isCooldownActive(spec, lastRunMs = t0 + 12 * 60_000L, nowMs = t0))
    }

    @Test
    fun manualRunNowBypassesCooldownAndCompletesWaitEvenWhenNotMatching() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(
                RoutineStep.SetProtection(turnOn = true, profile = "Focus"),
                RoutineStep.Wait(minutes = 1),
                RoutineStep.Notify(message = "Done"),
            ),
            endMode = RoutineEndMode.UNDO,
            cooldownMinutes = 60,
        )
        val exec = FakeExecutor()
        val t0 = 20_000_000L
        val priorState = RoutineExecutionState(lastRunMs = t0 - 5_000L) // inside 60m cooldown

        val r1 = RoutineStepRunner.runNow(spec, priorState, nowMs = t0, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.STARTED, r1.outcome)
        assertTrue(r1.state.isWaiting)
        assertTrue(r1.state.lastRunWasManual)
        assertFalse(r1.state.active) // manual test doesn't arm condition-exit undo

        // Tick 30s later with conditions NOT matching -> stays waiting (not cancelled!)
        val r2 = RoutineStepRunner.evaluate(spec, r1.state, nowMatching = false, wasMatching = false, nowMs = t0 + 30_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.WAITING, r2.outcome)

        // Tick 60s later with conditions NOT matching -> finishes remaining step!
        val r3 = RoutineStepRunner.evaluate(spec, r2.state, nowMatching = false, wasMatching = false, nowMs = t0 + 60_000L, executor = exec)
        assertEquals(RoutineStepRunner.Outcome.RESUMED, r3.outcome)
        assertFalse(r3.state.isWaiting)
        assertFalse(r3.state.lastRunWasManual)
        assertEquals(listOf("setProtection(on,Focus)", "notify(Done)"), exec.log)
    }

    // -------------------------------------------------------------------------
    // 5. Legacy v1 routine migration & JSON round-trip / backup safety
    // -------------------------------------------------------------------------

    @Test
    fun legacyV1RoutineMigratesPreservingTimeAsFilterAndUndo() {
        val legacy = ScheduleStore.Schedule(
            id = 42,
            enabled = true,
            profile = "Work",
            title = "Office Focus",
            note = "",
            type = ScheduleStore.Type.WEEKLY,
            daysMask = ScheduleStore.Days.MON or ScheduleStore.Days.TUE,
            startMinutes = 9 * 60,
            endMinutes = 17 * 60,
            startDate = 0,
            endDate = 0,
            wifiSsid = "OfficeWifi",
            btDeviceName = "DeskDock",
            btDeviceAddress = "AA:BB:CC:DD:EE:FF",
            locationLabel = "Home",
            locationLat = 52.5,
            locationLng = 13.4,
            locationRadiusMeters = 200,
            locationTrigger = ScheduleStore.LocationTrigger.ENTER_EXIT,
            action = ScheduleStore.Action.ENABLE_AND_DISABLE,
            phoneModes = setOf(PhoneMode.DND),
            routine = true,
            matchAny = true,
            routineTime = true,
            placeAway = true,
            routineSpec = null,
        )

        val spec = RoutineLogic.effectiveSpec(legacy)
        assertTrue(spec.matchAny)
        assertTrue(spec.legacyTimeFilter)
        assertEquals(RoutineEndMode.UNDO, spec.endMode)
        assertEquals(4, spec.conditions.size)
        assertTrue(spec.conditions.any { it is RoutineCondition.Time && !it.negated })
        assertTrue(spec.conditions.any { it is RoutineCondition.Place && it.negated && it.label == "Home" })
        assertTrue(spec.conditions.any { it is RoutineCondition.Wifi && it.ssid == "OfficeWifi" })
        assertTrue(spec.conditions.any { it is RoutineCondition.Bluetooth && it.deviceName == "DeskDock" })
        assertEquals(2, spec.startSteps.size)
        assertEquals(RoutineStep.SetProtection(turnOn = true, profile = "Work"), spec.startSteps[0])
        assertEquals(RoutineStep.SetPhoneMode(mode = PhoneMode.DND, turnOn = true), spec.startSteps[1])

        // Verify legacyTimeFilter: even with matchAny = true, outside 9-5 MUST NOT match!
        assertFalse(RoutineLogic.matches(spec, baseEval(nowMs = calAt(21, 0, Calendar.MONDAY), wifiSsid = "OfficeWifi")))
        // Inside 9-5 on Monday and on OfficeWifi -> matches!
        assertTrue(RoutineLogic.matches(spec, baseEval(nowMs = calAt(10, 0, Calendar.MONDAY), wifiSsid = "OfficeWifi")))
    }

    @Test
    fun routineSpecJsonRoundTripsAndNeverContainsEnabledKey() {
        val original = RoutineSpec(
            version = RoutineSpec.CURRENT_VERSION,
            matchAny = true,
            legacyTimeFilter = false,
            conditions = listOf(
                RoutineCondition.Time(id = "t1", negated = true, daysMask = allDays, startMinutes = 22 * 60, endMinutes = 7 * 60),
                RoutineCondition.Place(id = "p1", negated = true, label = "Gym", lat = 48.1, lng = 11.5, radiusMeters = 300),
                RoutineCondition.Wifi(id = "w1", negated = false, ssid = "Home"),
                RoutineCondition.Bluetooth(id = "b1", negated = true, deviceName = "Headphones", deviceAddress = "11:22:33:44:55:66"),
                RoutineCondition.Charging(id = "c1", negated = false),
                RoutineCondition.BatteryBelow(id = "bat1", negated = true, percent = 25),
            ),
            startSteps = listOf(
                RoutineStep.SetProtection(turnOn = true, profile = "Focus"),
                RoutineStep.SwitchProfile(profile = "Strict"),
                RoutineStep.SetPhoneMode(mode = PhoneMode.DND, turnOn = true),
                RoutineStep.Wait(minutes = 15),
                RoutineStep.DoNothing,
                RoutineStep.Notify(message = "Stay focused"),
            ),
            endMode = RoutineEndMode.RUN_STEPS,
            endSteps = listOf(
                RoutineStep.Wait(minutes = 3),
                RoutineStep.SetProtection(turnOn = false),
            ),
            cooldownMinutes = 30,
        )

        val json = RoutineSpecJson.toJson(original)
        val raw = json.toString()

        // Critical backup safety invariant: LocalBackupPayload.forceDisableAllSchedules() patches
        // `"enabled":true` -> `"enabled":false` on the schedules JSON string. RoutineSpecJson
        // MUST NEVER emit the key "enabled".
        assertFalse("RoutineSpecJson must never emit \"enabled\" key: $raw", raw.contains("\"enabled\""))

        val parsed = RoutineSpecJson.fromJson(json)
        assertNotNull(parsed)
        assertEquals(original, parsed)
    }

    // -------------------------------------------------------------------------
    // 6. Overnight windows, profile rename/reference, geofence request IDs
    // -------------------------------------------------------------------------

    @Test
    fun overnightAndLongWindowHelpers() {
        assertTrue(RoutineLogic.isOvernightWindow(22 * 60, 7 * 60))
        assertEquals(9 * 60, RoutineLogic.windowDurationMinutes(22 * 60, 7 * 60))
        assertFalse(RoutineLogic.isOvernightWindow(9 * 60, 17 * 60))
        assertEquals(8 * 60, RoutineLogic.windowDurationMinutes(9 * 60, 17 * 60))
        assertEquals(24 * 60, RoutineLogic.windowDurationMinutes(0, 1439))
        assertEquals(0, RoutineLogic.windowDurationMinutes(9 * 60, 9 * 60))
    }

    @Test
    fun referencedProfilesAndRenameProfileUpdateStartAndEndSteps() {
        val spec = RoutineSpec(
            conditions = listOf(RoutineCondition.Charging(id = "c1")),
            startSteps = listOf(
                RoutineStep.SetProtection(turnOn = true, profile = "Work"),
                RoutineStep.SwitchProfile(profile = "Deep"),
            ),
            endMode = RoutineEndMode.RUN_STEPS,
            endSteps = listOf(RoutineStep.SwitchProfile(profile = "Work")),
        )
        assertEquals(setOf("Work", "Deep"), RoutineLogic.referencedProfiles(spec))

        val renamed = RoutineLogic.renameProfile(spec, "Work", "Office")
        assertEquals(setOf("Office", "Deep"), RoutineLogic.referencedProfiles(renamed))
        assertEquals("Office", (renamed.startSteps[0] as RoutineStep.SetProtection).profile)
        assertEquals("Office", (renamed.endSteps[0] as RoutineStep.SwitchProfile).profile)
    }

    @Test
    fun locationGeofenceRequestIdParsingSupportsLegacyAndMultiPlace() {
        assertEquals(7 to null, LocationTriggerMonitor.parseRequestId("loqin_loc_7"))
        assertEquals(7 to "p_abc", LocationTriggerMonitor.parseRequestId("loqin_loc_7_p_p_abc"))
        assertNull(LocationTriggerMonitor.parseRequestId("other_7"))
    }

    @Test
    fun legacyActiveRoutineUpgradePreservesActiveAndUndoesOnEnd() {
        val legacy = ScheduleStore.Schedule(
            id = 7,
            enabled = true,
            profile = "Default",
            title = "Legacy Routine",
            note = "",
            type = ScheduleStore.Type.WEEKLY,
            daysMask = allDays,
            startMinutes = 9 * 60,
            endMinutes = 17 * 60,
            startDate = 0,
            endDate = 0,
            action = ScheduleStore.Action.ENABLE_AND_DISABLE,
            phoneModes = setOf(PhoneMode.DARK_THEME),
            routine = true,
            matchAny = false,
            routineTime = true,
            routineSpec = null,
        )
        val spec = RoutineLogic.effectiveSpec(legacy)
        val t0 = 50_000_000L
        val migrated = RoutineLogic.migrateLegacyActiveState(
            s = legacy,
            wasEnabledBySchedule = true,
            wasDisabledBySchedule = false,
            ownsPhoneModes = true,
            nowMs = t0,
        )
        assertTrue(migrated.active)
        assertEquals(t0, migrated.lastRunMs)
        assertTrue(migrated.undo.changedProtection)
        assertEquals(false, migrated.undo.previousEnabled)
        assertEquals(setOf(PhoneMode.DARK_THEME), migrated.undo.modesTurnedOn)

        val exec = FakeExecutor(protectionEnabled = true, activeModes = mutableSetOf(PhoneMode.DARK_THEME))
        // Still inside window right after upgrade -> stays active, no duplicate steps run.
        val stillOn = RoutineStepRunner.evaluate(
            spec = spec,
            state = migrated,
            nowMatching = true,
            wasMatching = true,
            nowMs = t0 + 1_000L,
            executor = exec,
        )
        assertEquals(RoutineStepRunner.Outcome.UNCHANGED, stillOn.outcome)
        assertTrue(stillOn.state.active)
        assertTrue(exec.protectionEnabled)
        assertTrue(PhoneMode.DARK_THEME in exec.activeModes)

        // Window ends -> Undo reverts both protection and phone mode!
        val ended = RoutineStepRunner.evaluate(
            spec = spec,
            state = stillOn.state,
            nowMatching = false,
            wasMatching = true,
            nowMs = t0 + 60_000L,
            executor = exec,
        )
        assertEquals(RoutineStepRunner.Outcome.ENDED, ended.outcome)
        assertFalse(ended.state.active)
        assertFalse(exec.protectionEnabled)
        assertFalse(PhoneMode.DARK_THEME in exec.activeModes)
    }

    @Test
    fun powerBatteryMonitorWatchConfigAndThresholdSignatures() {
        val enabledOr = ScheduleStore.Schedule(
            id = 1,
            enabled = true,
            profile = "Default",
            title = "Power OR",
            note = "",
            type = ScheduleStore.Type.WEEKLY,
            daysMask = allDays,
            startMinutes = 0,
            endMinutes = 1439,
            startDate = 0,
            endDate = 0,
            action = ScheduleStore.Action.ENABLE_AND_DISABLE,
            routine = true,
            routineSpec = RoutineSpec(
                matchAny = true,
                conditions = listOf(
                    RoutineCondition.Charging(id = "c1"),
                    RoutineCondition.BatteryBelow(id = "b1", percent = 30),
                ),
                startSteps = listOf(RoutineStep.SetProtection(turnOn = true)),
            ),
        )
        val disabledBat = enabledOr.copy(
            id = 2,
            enabled = false,
            routineSpec = RoutineSpec(
                conditions = listOf(RoutineCondition.BatteryBelow(id = "b2", percent = 50)),
                startSteps = listOf(RoutineStep.SetProtection(turnOn = true)),
            ),
        )

        val cfg = com.oliver.loqin.platform.receiver.system.PowerBatteryMonitor.extractWatchConfig(
            listOf(enabledOr, disabledBat)
        )
        assertTrue(cfg.isActive)
        assertTrue(cfg.watchCharging)
        assertEquals(listOf(30), cfg.batteryThresholds)

        val s80Unplugged = com.oliver.loqin.platform.receiver.system.PowerBatteryMonitor.computeSignature(cfg, isCharging = false, batteryPercent = 80)
        val s79Unplugged = com.oliver.loqin.platform.receiver.system.PowerBatteryMonitor.computeSignature(cfg, isCharging = false, batteryPercent = 79)
        val s80Plugged = com.oliver.loqin.platform.receiver.system.PowerBatteryMonitor.computeSignature(cfg, isCharging = true, batteryPercent = 80)
        val s25Unplugged = com.oliver.loqin.platform.receiver.system.PowerBatteryMonitor.computeSignature(cfg, isCharging = false, batteryPercent = 25)
        val s24Unplugged = com.oliver.loqin.platform.receiver.system.PowerBatteryMonitor.computeSignature(cfg, isCharging = false, batteryPercent = 24)

        // 1% drops that don't cross a threshold produce identical signatures (no tick spam).
        assertEquals(s80Unplugged, s79Unplugged)
        assertEquals(s25Unplugged, s24Unplugged)
        // Charging change and threshold crossing both change signature.
        assertNotEquals(s80Unplugged, s80Plugged)
        assertNotEquals(s80Unplugged, s25Unplugged)
    }
}
