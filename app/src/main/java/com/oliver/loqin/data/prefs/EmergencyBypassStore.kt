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

import android.content.Context
import androidx.core.content.edit
import com.oliver.loqin.platform.phonemode.PhoneModeController
import com.oliver.loqin.util.getLongCompat

// Persists and retrieves emergency bypass state.
object EmergencyBypassStore {
    private const val PREFS = "loqin_prefs"
    private const val KEY_UNTIL = "emergency_bypass_until"
    private const val KEY_LAST_USED_EPOCH_DAY = "emergency_last_used_epoch_day"
    private const val KEY_FEATURE_ENABLED = "emergency_bypass_feature_enabled"
    private const val KEY_FEATURE_PER_PROFILE_MIGRATED_V1 = "emergency_bypass_feature_per_profile_migrated_v1"

    // Pause/extend support
    private const val KEY_PAUSED = "emergency_bypass_paused"
    private const val KEY_PAUSED_REMAINING_MS = "emergency_bypass_paused_remaining_ms"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Emergency Unlock is intended to reset per calendar day (local time).
     * Without this, users can pause yesterday's remaining time and resume it today while also getting today's fresh allowance (rollover).
     */
    private fun clearStateIfDayChanged(context: Context) {
        val sp = prefs(context)

        val hasAnyState = sp.getLongCompat(KEY_UNTIL, 0L) > 0L ||
            sp.getBoolean(KEY_PAUSED, false) ||
            sp.getLongCompat(KEY_PAUSED_REMAINING_MS, 0L) > 0L

        if (!hasAnyState) {
            return
        }

        val lastUsedDay = sp.getLongCompat(KEY_LAST_USED_EPOCH_DAY, Long.MIN_VALUE)
        val today = ClockShiftGuard.trustedToday(context).toEpochDay()

        if (lastUsedDay != today) {
            sp.edit {
                putLong(KEY_UNTIL, 0L)
                putBoolean(KEY_PAUSED, false)
                putLong(KEY_PAUSED_REMAINING_MS, 0L)
            }
        }
    }

    private fun currentProfile(context: Context): String =
        ProfileStore.getCurrent(context).orEmpty().ifBlank { "Default" }

    private fun ensureFeatureMigrated(context: Context) {
        val sp = prefs(context)
        if (sp.getBoolean(KEY_FEATURE_PER_PROFILE_MIGRATED_V1, false)) return
        val activeProfile = currentProfile(context)
        val writes = PerProfilePrefKeys.planLegacyBooleanMigration(
            activeProfile = activeProfile,
            legacyKeys = listOf(KEY_FEATURE_ENABLED),
            hasKey = { sp.contains(it) },
            readBool = { k, d -> sp.getBoolean(k, d) },
            scopedKeyFor = { profile, _ -> PerProfilePrefKeys.emergencyFeatureKey(profile) },
        )
        sp.edit(commit = true) {
            writes.forEach { (k, v) -> putBoolean(k, v) }
            putBoolean(KEY_FEATURE_PER_PROFILE_MIGRATED_V1, true)
        }
    }

    // Per-profile toggle: is Emergency Unlock enabled for the active session/profile?
    fun isFeatureEnabled(context: Context): Boolean {
        ensureFeatureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.emergencyFeatureEnabled }
        return isFeatureEnabled(context, currentProfile(context))
    }

    fun isFeatureEnabled(context: Context, profile: String): Boolean {
        ensureFeatureMigrated(context)
        return prefs(context).getBoolean(PerProfilePrefKeys.emergencyFeatureKey(profile), true)
    }

    // Enable/disable the Emergency Unlock feature for the active profile.
    fun setFeatureEnabled(context: Context, enabled: Boolean) =
        setFeatureEnabled(context, currentProfile(context), enabled)

    fun setFeatureEnabled(context: Context, profile: String, enabled: Boolean) {
        ensureFeatureMigrated(context)
        val isActiveProfile =
            PerProfilePrefKeys.sanitizeProfile(profile) == PerProfilePrefKeys.sanitizeProfile(currentProfile(context))
        prefs(context).edit {
            putBoolean(PerProfilePrefKeys.emergencyFeatureKey(profile), enabled)
            if (!enabled && isActiveProfile) {
                // Clear any active/paused bypass when turning feature off on the active profile
                putLong(KEY_UNTIL, 0L)
                putBoolean(KEY_PAUSED, false)
                putLong(KEY_PAUSED_REMAINING_MS, 0L)
            }
        }
        if (isActiveProfile) {
            ActiveSessionControlStore.onRecoverySettingChanged(context)
        }
    }

    fun onProfileRemoved(context: Context, profile: String) {
        ensureFeatureMigrated(context)
        prefs(context).edit {
            remove(PerProfilePrefKeys.emergencyFeatureKey(profile))
        }
    }

    fun onProfileRenamed(context: Context, oldProfile: String, newProfile: String) {
        ensureFeatureMigrated(context)
        val sp = prefs(context)
        val (writes, removals) = PerProfilePrefKeys.planProfileRename(
            oldProfile = oldProfile,
            newProfile = newProfile,
            baseKeys = listOf(KEY_FEATURE_ENABLED),
            hasKey = { sp.contains(it) },
            readBool = { k, d -> sp.getBoolean(k, d) },
            scopedKeyFor = { profile, _ -> PerProfilePrefKeys.emergencyFeatureKey(profile) },
        )
        if (writes.isEmpty() && removals.isEmpty()) return
        sp.edit {
            writes.forEach { (k, v) -> putBoolean(k, v) }
            removals.forEach { remove(it) }
        }
    }

    fun copyProfile(context: Context, fromProfile: String, toProfile: String) {
        ensureFeatureMigrated(context)
        val sp = prefs(context)
        val writes = PerProfilePrefKeys.planProfileCopy(
            fromProfile = fromProfile,
            toProfile = toProfile,
            baseKeys = listOf(KEY_FEATURE_ENABLED),
            hasKey = { sp.contains(it) },
            readBool = { k, d -> sp.getBoolean(k, d) },
            scopedKeyFor = { profile, _ -> PerProfilePrefKeys.emergencyFeatureKey(profile) },
        )
        if (writes.isEmpty()) return
        sp.edit {
            writes.forEach { (k, v) -> putBoolean(k, v) }
        }
    }

    // True if user has already used emergency unlock today (local time).
    fun hasUsedToday(context: Context): Boolean {
        // If feature is disabled, treat it as not usable at all
        if (!isFeatureEnabled(context)) {
            return false
        }

        val sp = prefs(context)
        val last = sp.getLongCompat(KEY_LAST_USED_EPOCH_DAY, Long.MIN_VALUE)
        val today = ClockShiftGuard.trustedToday(context).toEpochDay()
        return last == today
    }

    // True if user is allowed to use emergency unlock today (not used yet).
    private fun canUseToday(context: Context): Boolean = isFeatureEnabled(context) && !hasUsedToday(context)

    private fun markUsedToday(context: Context) {
        val today = ClockShiftGuard.trustedToday(context).toEpochDay()
        prefs(context).edit { putLong(KEY_LAST_USED_EPOCH_DAY, today) }
    }

    /**
     * Enable emergency bypass for [minutes], but only if not already used today and the feature is enabled.
     * Returns true when enabled; false if daily limit or feature toggle prevents it.
     */
    fun enableIfAllowed(context: Context, minutes: Int): Boolean {
        if (!isFeatureEnabled(context)) {
            return false
        }
        if (!canUseToday(context)) {
            return false
        }
        // Mark the day first: enable() lets other state read isActive(), and an unmarked day
        // reads as yesterday's leftover and is cleared.
        markUsedToday(context)
        enable(context, minutes)
        EmergencyUnlockCountStore.incrementToday(context)
        return true
    }

    // Enable emergency bypass for [minutes] (no daily limit check).
    fun enable(context: Context, minutes: Int) {
        if (!isFeatureEnabled(context)) {
            return
        }
        val safeMinutes = minutes.coerceAtLeast(1)
        val until = System.currentTimeMillis() + safeMinutes * 60_000L
        prefs(context).edit {
            putLong(KEY_UNTIL, until)
            putBoolean(KEY_PAUSED, false)
            putLong(KEY_PAUSED_REMAINING_MS, 0L)
        }
        // Emergency Unlock lifts schedule phone modes so calls get through; ending it restores them.
        runCatching { PhoneModeController.sync(context) }
    }

    // End the emergency bypass immediately (active or paused).
    fun cancel(context: Context) {
        prefs(context).edit {
            putLong(KEY_UNTIL, 0L)
            putBoolean(KEY_PAUSED, false)
            putLong(KEY_PAUSED_REMAINING_MS, 0L)
        }
        // Emergency Unlock lifts schedule phone modes so calls get through; ending it restores them.
        runCatching { PhoneModeController.sync(context) }
    }

    // True if we are within the bypass window.
    fun isActive(context: Context): Boolean {
        if (!isFeatureEnabled(context)) {
            return false
        }
        clearStateIfDayChanged(context)
        clearExpiredIfNeeded(context)
        if (isPaused(context)) {
            return false
        }

        val sp = prefs(context)
        val until = sp.getLongCompat(KEY_UNTIL, 0L)
        return until > System.currentTimeMillis()
    }

    // True if emergency bypass is paused with remaining time saved.
    fun isPaused(context: Context): Boolean {
        if (!isFeatureEnabled(context)) {
            return false
        }
        clearStateIfDayChanged(context)

        val sp = prefs(context)
        val paused = sp.getBoolean(KEY_PAUSED, false)
        if (!paused) {
            return false
        }

        val remaining = sp.getLongCompat(KEY_PAUSED_REMAINING_MS, 0L)
        if (remaining <= 0L) {
            sp.edit {
                putBoolean(KEY_PAUSED, false)
                putLong(KEY_PAUSED_REMAINING_MS, 0L)
            }
            return false
        }

        return true
    }

    // Pause an active emergency bypass. Returns true if state changed.
    fun pause(context: Context): Boolean {
        if (!isActive(context)) {
            return false
        }
        val remaining = getRemainingMillis(context)
        if (remaining <= 0L) {
            return false
        }

        prefs(context).edit {
            putBoolean(KEY_PAUSED, true)
            putLong(KEY_PAUSED_REMAINING_MS, remaining)
            putLong(KEY_UNTIL, 0L)
        }

        return true
    }

    // Resume a paused emergency bypass. Returns true if state changed.
    fun resume(context: Context): Boolean {
        if (!isPaused(context)) {
            return false
        }

        val sp = prefs(context)
        val remaining = sp.getLongCompat(KEY_PAUSED_REMAINING_MS, 0L)
        if (remaining <= 0L) {
            cancel(context)
            return false
        }

        val until = System.currentTimeMillis() + remaining
        sp.edit {
            putLong(KEY_UNTIL, until)
            putBoolean(KEY_PAUSED, false)
            putLong(KEY_PAUSED_REMAINING_MS, 0L)
        }

        return true
    }

    /**
     * Extend an active or paused emergency bypass by [minutes].
     * Returns true if extension was applied.
     */
    fun extend(context: Context, minutes: Int): Boolean {
        if (!isFeatureEnabled(context)) {
            return false
        }
        clearStateIfDayChanged(context)

        val extraMs = minutes.coerceAtLeast(1) * 60_000L
        val sp = prefs(context)

        return when {
            isPaused(context) -> {
                val current = sp.getLongCompat(KEY_PAUSED_REMAINING_MS, 0L).coerceAtLeast(0L)
                sp.edit { putLong(KEY_PAUSED_REMAINING_MS, current + extraMs) }
                true
            }

            isActive(context) -> {
                val until = sp.getLongCompat(KEY_UNTIL, 0L)
                sp.edit { putLong(KEY_UNTIL, until + extraMs) }
                true
            }

            else -> false
        }
    }

    // Remaining milliseconds (active or paused).
    fun getRemainingMillis(context: Context): Long {
        if (!isFeatureEnabled(context)) {
            return 0L
        }

        clearStateIfDayChanged(context)

        val sp = prefs(context)

        if (isPaused(context)) {
            return sp.getLongCompat(KEY_PAUSED_REMAINING_MS, 0L).coerceAtLeast(0L)
        }

        val until = sp.getLongCompat(KEY_UNTIL, 0L)
        val diff = until - System.currentTimeMillis()
        return diff.coerceAtLeast(0L)
    }

    // Minutes remaining (rounded up so sub-1min still shows as 1).
    fun minutesRemaining(context: Context): Int {
        val rem = getRemainingMillis(context)
        return if (rem > 0L) {
            ((rem + 59_999L) / 60_000L).toInt()
        } else {
            0
        }
    }

    private fun clearExpiredIfNeeded(context: Context) {
        val sp = prefs(context)
        val until = sp.getLongCompat(KEY_UNTIL, 0L)

        if (until > 0L && until <= System.currentTimeMillis()) {
            sp.edit { putLong(KEY_UNTIL, 0L) }
        }
    }
}
