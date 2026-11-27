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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PerProfilePrefKeysTest {

    @Test
    fun `sanitizeProfile escapes separators and falls back to default when blank`() {
        assertEquals("default", PerProfilePrefKeys.sanitizeProfile(null))
        assertEquals("default", PerProfilePrefKeys.sanitizeProfile("   "))
        assertEquals("Work", PerProfilePrefKeys.sanitizeProfile("  Work "))
        assertNotEquals(
            PerProfilePrefKeys.sanitizeProfile("a_b"),
            PerProfilePrefKeys.sanitizeProfile("a:b"),
        )
    }

    @Test
    fun `legacy migration copies global controls only onto the active profile`() {
        val store = mutableMapOf(
            "automation_mixed_allow_button" to false,
            "automation_mixed_allow_nfc" to true,
        )
        val legacyKeys = listOf(
            "automation_mixed_allow_button",
            "automation_mixed_allow_nfc",
            "automation_mixed_allow_qr",
        )

        val writes = PerProfilePrefKeys.planLegacyBooleanMigration(
            activeProfile = "Strict",
            legacyKeys = legacyKeys,
            hasKey = { it in store },
            readBool = { k, d -> store[k] ?: d },
            scopedKeyFor = PerProfilePrefKeys::automationKey,
        )
        store.putAll(writes)

        val strictButtonKey = PerProfilePrefKeys.automationKey("Strict", "automation_mixed_allow_button")
        val strictNfcKey = PerProfilePrefKeys.automationKey("Strict", "automation_mixed_allow_nfc")
        val strictQrKey = PerProfilePrefKeys.automationKey("Strict", "automation_mixed_allow_qr")
        val freshButtonKey = PerProfilePrefKeys.automationKey("Fresh", "automation_mixed_allow_button")

        assertEquals(false, store[strictButtonKey])
        assertEquals(true, store[strictNfcKey])
        assertFalse(strictQrKey in store)
        // Other profiles stay untouched so they get clean fresh defaults.
        assertFalse(freshButtonKey in store)
    }

    @Test
    fun `legacy migration does not overwrite already-present scoped keys`() {
        val scopedKey = PerProfilePrefKeys.emergencyFeatureKey("Work")
        val store = mutableMapOf(
            "emergency_bypass_feature_enabled" to false,
            scopedKey to true,
        )

        val writes = PerProfilePrefKeys.planLegacyBooleanMigration(
            activeProfile = "Work",
            legacyKeys = listOf("emergency_bypass_feature_enabled"),
            hasKey = { it in store },
            readBool = { k, d -> store[k] ?: d },
            scopedKeyFor = { profile, _ -> PerProfilePrefKeys.emergencyFeatureKey(profile) },
        )

        assertTrue(writes.isEmpty())
        assertEquals(true, store[scopedKey])
    }

    @Test
    fun `rename moves scoped keys and schedules old keys for removal`() {
        val oldButton = PerProfilePrefKeys.automationKey("Work", "automation_mixed_allow_button")
        val oldPartner = PerProfilePrefKeys.automationKey("Work", "automation_mixed_allow_partner")
        val store = mutableMapOf(
            oldButton to false,
            oldPartner to true,
        )

        val (writes, removals) = PerProfilePrefKeys.planProfileRename(
            oldProfile = "Work",
            newProfile = "Deep Focus",
            baseKeys = listOf("automation_mixed_allow_button", "automation_mixed_allow_partner", "automation_mixed_allow_qr"),
            hasKey = { it in store },
            readBool = { k, d -> store[k] ?: d },
            scopedKeyFor = PerProfilePrefKeys::automationKey,
        )

        assertEquals(
            mapOf(
                PerProfilePrefKeys.automationKey("Deep Focus", "automation_mixed_allow_button") to false,
                PerProfilePrefKeys.automationKey("Deep Focus", "automation_mixed_allow_partner") to true,
            ),
            writes,
        )
        assertEquals(listOf(oldButton, oldPartner), removals)
    }

    @Test
    fun `copy duplicates stored keys onto target profile without mutating source`() {
        val srcKey = PerProfilePrefKeys.notificationBlockKey("Work")
        val store = mutableMapOf(srcKey to false)

        val writes = PerProfilePrefKeys.planProfileCopy(
            fromProfile = "Work",
            toProfile = "Work Copy",
            baseKeys = listOf("block_notifications_enabled"),
            hasKey = { it in store },
            readBool = { k, d -> store[k] ?: d },
            scopedKeyFor = { profile, _ -> PerProfilePrefKeys.notificationBlockKey(profile) },
        )

        assertEquals(mapOf(PerProfilePrefKeys.notificationBlockKey("Work Copy") to false), writes)
        assertTrue(srcKey in store)
    }
}
