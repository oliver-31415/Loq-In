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
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit

/**
 * Per-profile toggle for hiding notifications from apps that are currently blocked by the active profile.
 * Note: the user must grant Notification Listener Access in system settings for this to work.
 */
object NotificationBlockStore {
    private const val PREFS = "loqin_prefs"
    private const val KEY_ENABLED = "block_notifications_enabled"
    private const val KEY_PER_PROFILE_MIGRATED_V1 = "block_notifications_per_profile_migrated_v1"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun currentProfile(context: Context): String =
        ProfileStore.getCurrent(context).orEmpty().ifBlank { "Default" }

    private fun ensureMigrated(context: Context) {
        val sp = prefs(context)
        if (sp.getBoolean(KEY_PER_PROFILE_MIGRATED_V1, false)) return
        val activeProfile = currentProfile(context)
        val writes = PerProfilePrefKeys.planLegacyBooleanMigration(
            activeProfile = activeProfile,
            legacyKeys = listOf(KEY_ENABLED),
            hasKey = { sp.contains(it) },
            readBool = { k, d -> sp.getBoolean(k, d) },
            scopedKeyFor = { profile, _ -> PerProfilePrefKeys.notificationBlockKey(profile) },
        )
        sp.edit(commit = true) {
            writes.forEach { (k, v) -> putBoolean(k, v) }
            putBoolean(KEY_PER_PROFILE_MIGRATED_V1, true)
        }
    }

    fun isEnabled(context: Context): Boolean {
        ensureMigrated(context)
        ActiveSessionControlStore.effectiveSnapshot(context)?.let { return it.notificationBlockEnabled }
        return isEnabled(context, currentProfile(context))
    }

    fun isEnabled(context: Context, profile: String): Boolean {
        ensureMigrated(context)
        return prefs(context).getBoolean(PerProfilePrefKeys.notificationBlockKey(profile), true)
    }

    fun setEnabled(context: Context, enabled: Boolean) =
        setEnabled(context, currentProfile(context), enabled)

    fun setEnabled(context: Context, profile: String, enabled: Boolean) {
        ensureMigrated(context)
        prefs(context).edit {
            putBoolean(PerProfilePrefKeys.notificationBlockKey(profile), enabled)
        }
        if (PerProfilePrefKeys.sanitizeProfile(profile) == PerProfilePrefKeys.sanitizeProfile(currentProfile(context))) {
            ActiveSessionControlStore.onRecoverySettingChanged(context)
        }
    }

    fun onProfileRemoved(context: Context, profile: String) {
        ensureMigrated(context)
        prefs(context).edit {
            remove(PerProfilePrefKeys.notificationBlockKey(profile))
        }
    }

    fun onProfileRenamed(context: Context, oldProfile: String, newProfile: String) {
        ensureMigrated(context)
        val sp = prefs(context)
        val (writes, removals) = PerProfilePrefKeys.planProfileRename(
            oldProfile = oldProfile,
            newProfile = newProfile,
            baseKeys = listOf(KEY_ENABLED),
            hasKey = { sp.contains(it) },
            readBool = { k, d -> sp.getBoolean(k, d) },
            scopedKeyFor = { profile, _ -> PerProfilePrefKeys.notificationBlockKey(profile) },
        )
        if (writes.isEmpty() && removals.isEmpty()) return
        sp.edit {
            writes.forEach { (k, v) -> putBoolean(k, v) }
            removals.forEach { remove(it) }
        }
    }

    fun copyProfile(context: Context, fromProfile: String, toProfile: String) {
        ensureMigrated(context)
        val sp = prefs(context)
        val writes = PerProfilePrefKeys.planProfileCopy(
            fromProfile = fromProfile,
            toProfile = toProfile,
            baseKeys = listOf(KEY_ENABLED),
            hasKey = { sp.contains(it) },
            readBool = { k, d -> sp.getBoolean(k, d) },
            scopedKeyFor = { profile, _ -> PerProfilePrefKeys.notificationBlockKey(profile) },
        )
        if (writes.isEmpty()) return
        sp.edit {
            writes.forEach { (k, v) -> putBoolean(k, v) }
        }
    }

    fun hasListenerAccess(context: Context): Boolean {
        return NotificationManagerCompat.getEnabledListenerPackages(context)
            .contains(context.packageName)
    }
}
