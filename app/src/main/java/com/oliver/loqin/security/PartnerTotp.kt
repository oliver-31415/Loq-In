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

import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Time-based one-time codes (RFC 6238, HMAC-SHA1, 6 digits, 30 s) for the offline partner
 * method. Matches what Google Authenticator, Aegis, 2FAS and the rest produce by default.
 */
object PartnerTotp {

    const val DIGITS = 6
    const val PERIOD_SECONDS = 30L

    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun timeStep(epochMillis: Long): Long = Math.floorDiv(epochMillis / 1000L, PERIOD_SECONDS)

    /** The code for one 30-second step, zero-padded to [digits]. */
    fun codeAt(secret: ByteArray, step: Long, digits: Int = DIGITS): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(secret, "HmacSHA1"))
        val hash = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array())
        val offset = hash[hash.size - 1].toInt() and 0x0f
        val binary = ((hash[offset].toInt() and 0x7f) shl 24) or
            ((hash[offset + 1].toInt() and 0xff) shl 16) or
            ((hash[offset + 2].toInt() and 0xff) shl 8) or
            (hash[offset + 3].toInt() and 0xff)
        var modulo = 1
        repeat(digits) { modulo *= 10 }
        return (binary % modulo).toString().padStart(digits, '0')
    }

    /**
     * The step [code] belongs to among [candidates], or null when it matches none. Every candidate
     * is checked so the time taken doesn't hint at which one matched.
     */
    fun matchStep(secret: ByteArray, code: String, candidates: LongRange): Long? {
        val wanted = code.filter(Char::isDigit)
        if (wanted.length != DIGITS) return null
        var match: Long? = null
        for (step in candidates) {
            if (constantTimeEquals(codeAt(secret, step), wanted) && match == null) match = step
        }
        return match
    }

    fun otpauthUri(secret: ByteArray, issuer: String, account: String): String {
        // A literal colon between issuer and account reads best across authenticator apps.
        val label = encodeUriComponent(issuer.replace(":", "")) + ":" + encodeUriComponent(account.replace(":", ""))
        return "otpauth://totp/$label?secret=${base32(secret)}&issuer=${encodeUriComponent(issuer)}" +
            "&algorithm=SHA1&digits=$DIGITS&period=$PERIOD_SECONDS"
    }

    /** RFC 4648 base32 without padding, as authenticator apps expect for typed-in keys. */
    fun base32(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                out.append(BASE32_ALPHABET[(buffer shr (bits - 5)) and 0x1f])
                bits -= 5
            }
        }
        if (bits > 0) out.append(BASE32_ALPHABET[(buffer shl (5 - bits)) and 0x1f])
        return out.toString()
    }

    /** The base32 key in groups of four, easier to read out and type. */
    fun groupedKey(secret: ByteArray): String = base32(secret).chunked(4).joinToString(" ")

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun encodeUriComponent(s: String): String = buildString {
        for (byte in s.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xff
            val ch = c.toChar()
            if (ch.isLetterOrDigit() && c < 0x80 || ch in "-._~") append(ch) else append("%%%02X".format(c))
        }
    }
}
