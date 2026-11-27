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
 * Pure key formatting and boolean preference migration helpers for per-profile settings
 * (control channels, active-state exceptions, Emergency Unlock toggle, notification blocking).
 */
object PerProfilePrefKeys {

    const val PREFIX_AUTOMATION = "automation_profile__"
    const val PREFIX_EMERGENCY_FEATURE = "emergency_bypass_feature_enabled__"
    const val PREFIX_NOTIFICATION_BLOCK = "block_notifications_enabled__"

    fun sanitizeProfile(profile: String?): String =
        profile.orEmpty()
            .trim()
            .replace("_", "__")
            .replace(":", "_")
            .ifBlank { "default" }

    fun automationKey(profile: String?, baseKey: String): String =
        "${PREFIX_AUTOMATION}${sanitizeProfile(profile)}__$baseKey"

    fun emergencyFeatureKey(profile: String?): String =
        "$PREFIX_EMERGENCY_FEATURE${sanitizeProfile(profile)}"

    fun notificationBlockKey(profile: String?): String =
        "$PREFIX_NOTIFICATION_BLOCK${sanitizeProfile(profile)}"

    /**
     * Computes one-time migration writes for moving legacy global boolean keys onto only the
     * currently active profile. Other profiles (and newly created profiles) intentionally stay
     * unset so they start with fresh default settings.
     *
     * @return map of scoped key -> boolean value to persist for [activeProfile].
     */
    fun planLegacyBooleanMigration(
        activeProfile: String?,
        legacyKeys: Collection<String>,
        hasKey: (String) -> Boolean,
        readBool: (String, Boolean) -> Boolean,
        scopedKeyFor: (String?, String) -> String,
    ): Map<String, Boolean> {
        val writes = linkedMapOf<String, Boolean>()
        for (legacyKey in legacyKeys) {
            if (!hasKey(legacyKey)) continue
            val scoped = scopedKeyFor(activeProfile, legacyKey)
            if (!hasKey(scoped)) {
                writes[scoped] = readBool(legacyKey, false)
            }
        }
        return writes
    }

    /**
     * Computes rename writes + removals for a set of profile-scoped boolean keys.
     */
    fun planProfileRename(
        oldProfile: String?,
        newProfile: String?,
        baseKeys: Collection<String>,
        hasKey: (String) -> Boolean,
        readBool: (String, Boolean) -> Boolean,
        scopedKeyFor: (String?, String) -> String,
    ): Pair<Map<String, Boolean>, List<String>> {
        if (sanitizeProfile(oldProfile) == sanitizeProfile(newProfile)) {
            return emptyMap<String, Boolean>() to emptyList()
        }
        val writes = linkedMapOf<String, Boolean>()
        val removals = mutableListOf<String>()
        for (baseKey in baseKeys) {
            val oldKey = scopedKeyFor(oldProfile, baseKey)
            val newKey = scopedKeyFor(newProfile, baseKey)
            if (hasKey(oldKey)) {
                writes[newKey] = readBool(oldKey, false)
                removals += oldKey
            }
        }
        return writes to removals
    }

    /**
     * Computes copy writes when duplicating [fromProfile] to [toProfile].
     */
    fun planProfileCopy(
        fromProfile: String?,
        toProfile: String?,
        baseKeys: Collection<String>,
        hasKey: (String) -> Boolean,
        readBool: (String, Boolean) -> Boolean,
        scopedKeyFor: (String?, String) -> String,
    ): Map<String, Boolean> {
        val writes = linkedMapOf<String, Boolean>()
        for (baseKey in baseKeys) {
            val fromKey = scopedKeyFor(fromProfile, baseKey)
            if (hasKey(fromKey)) {
                writes[scopedKeyFor(toProfile, baseKey)] = readBool(fromKey, false)
            }
        }
        return writes
    }
}
