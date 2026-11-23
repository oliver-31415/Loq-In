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
package com.oliver.loqin.security

import com.oliver.loqin.security.PartnerCodeStore.Evaluation
import org.junit.Assert.assertEquals
import org.junit.Test

class PartnerCodeStoreTest {

    private val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
    private val now = 40_000_000L
    private fun code(step: Long) = PartnerTotp.codeAt(secret, step)
    private val none = Long.MIN_VALUE

    @Test
    fun acceptsTheCurrentCodeAndOneStepOfDriftEitherWay() {
        for (step in now - 1..now + 1) {
            assertEquals(Evaluation.Accepted(step), PartnerCodeStore.evaluate(secret, code(step), now, none, now))
        }
    }

    @Test
    fun rejectsCodesOutsideTheWindow() {
        assertEquals(Evaluation.Wrong, PartnerCodeStore.evaluate(secret, code(now - 2), now, none, now))
        assertEquals(Evaluation.Wrong, PartnerCodeStore.evaluate(secret, code(now + 2), now, none, now))
        val typo = code(now).let { c -> c.dropLast(1) + ((c.last() - '0' + 1) % 10) }
        assertEquals(Evaluation.Wrong, PartnerCodeStore.evaluate(secret, typo, now, none, now))
    }

    @Test
    fun aCodeCanOnlyBeUsedOnce() {
        assertEquals(Evaluation.Reused, PartnerCodeStore.evaluate(secret, code(now), now, lastAcceptedStep = now, highStep = now))
        assertEquals(Evaluation.Accepted(now + 1), PartnerCodeStore.evaluate(secret, code(now + 1), now, lastAcceptedStep = now, highStep = now))
    }

    @Test
    fun anOldCodeFailsEvenWithTheClockSetBack() {
        // The code was written down at step `now`; Loq In has since seen a time an hour later.
        val later = now + 120
        assertEquals(Evaluation.Reused, PartnerCodeStore.evaluate(secret, code(now), nowStep = now, lastAcceptedStep = none, highStep = later))
    }

    @Test
    fun theStepBeforeTheLatestTimeSeenIsStillAccepted() {
        // Clock drift between the phones: the partner's app may be a step behind.
        assertEquals(Evaluation.Accepted(now - 1), PartnerCodeStore.evaluate(secret, code(now - 1), now, none, highStep = now))
    }

    @Test
    fun withNoHistoryEveryStepInTheWindowCounts() {
        assertEquals(Evaluation.Accepted(now - 1), PartnerCodeStore.evaluate(secret, code(now - 1), now, none, none))
    }

    @Test
    fun lockoutStartsAfterFiveWrongCodesAndDoublesToFifteenMinutes() {
        assertEquals(0L, PartnerCodeStore.lockoutAfter(4))
        assertEquals(30_000L, PartnerCodeStore.lockoutAfter(5))
        assertEquals(60_000L, PartnerCodeStore.lockoutAfter(6))
        assertEquals(480_000L, PartnerCodeStore.lockoutAfter(9))
        assertEquals(900_000L, PartnerCodeStore.lockoutAfter(10))
        assertEquals(900_000L, PartnerCodeStore.lockoutAfter(50))
    }
}
