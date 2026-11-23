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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PartnerTotpTest {

    // RFC 6238 appendix B, SHA1 seed "12345678901234567890".
    private val rfcSecret = "12345678901234567890".toByteArray(Charsets.US_ASCII)

    @Test
    fun matchesRfc6238Vectors() {
        val vectors = listOf(
            59L to "94287082",
            1111111109L to "07081804",
            1111111111L to "14050471",
            1234567890L to "89005924",
            2000000000L to "69279037",
            20000000000L to "65353130",
        )
        for ((seconds, expected) in vectors) {
            assertEquals(expected, PartnerTotp.codeAt(rfcSecret, PartnerTotp.timeStep(seconds * 1000L), digits = 8))
        }
    }

    @Test
    fun sixDigitCodeIsTheLastSixOfTheEightDigitOne() {
        assertEquals("287082", PartnerTotp.codeAt(rfcSecret, PartnerTotp.timeStep(59_000L)))
        // Keeps its leading zero.
        assertEquals("081804", PartnerTotp.codeAt(rfcSecret, PartnerTotp.timeStep(1_111_111_109_000L)))
    }

    @Test
    fun timeStepChangesEveryThirtySeconds() {
        assertEquals(0L, PartnerTotp.timeStep(29_999L))
        assertEquals(1L, PartnerTotp.timeStep(30_000L))
    }

    @Test
    fun groupedKeyIsTheBase32KeyInFours() {
        assertEquals("GEZD GNBV GY3T QOJQ GEZD GNBV GY3T QOJQ", PartnerTotp.groupedKey(rfcSecret))
    }

    @Test
    fun matchStepFindsTheRightStepAndIgnoresSpaces() {
        val step = PartnerTotp.timeStep(1_111_111_109_000L)
        val code = PartnerTotp.codeAt(rfcSecret, step)
        assertEquals(step, PartnerTotp.matchStep(rfcSecret, code.chunked(3).joinToString(" "), step - 1..step + 1))
        assertEquals(step, PartnerTotp.matchStep(rfcSecret, code, step..step + 2))
        assertNull(PartnerTotp.matchStep(rfcSecret, code, step + 1..step + 3))
        assertNull(PartnerTotp.matchStep(rfcSecret, "12345", step - 1..step + 1))
    }

    @Test
    fun base32MatchesRfc4648WithoutPadding() {
        assertEquals("", PartnerTotp.base32(ByteArray(0)))
        assertEquals("MY", PartnerTotp.base32("f".toByteArray()))
        assertEquals("MZXW6YQ", PartnerTotp.base32("foob".toByteArray()))
        assertEquals("MZXW6YTBOI", PartnerTotp.base32("foobar".toByteArray()))
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", PartnerTotp.base32(rfcSecret))
    }

    @Test
    fun otpauthUriEncodesLabelAndIssuer() {
        assertEquals(
            "otpauth://totp/Loq%20In:Partner?secret=MZXW6YTBOI&issuer=Loq%20In&algorithm=SHA1&digits=6&period=30",
            PartnerTotp.otpauthUri("foobar".toByteArray(), "Loq In", "Partner"),
        )
    }

    @Test
    fun otpauthUriDropsColonsAndEncodesNonAsciiNames() {
        assertEquals(
            "otpauth://totp/Loq%20In:J%C3%BCrgen%20B?secret=MZXW6YTBOI&issuer=Loq%20In&algorithm=SHA1&digits=6&period=30",
            PartnerTotp.otpauthUri("foobar".toByteArray(), "Loq In", "Jürgen: B"),
        )
    }
}
