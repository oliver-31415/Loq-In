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

package com.oliver.loqin.platform.phonemode

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.AutomaticZenRule
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.service.notification.Condition
import android.service.notification.ZenDeviceEffects
import androidx.annotation.RequiresApi
import com.oliver.loqin.R
import com.oliver.loqin.data.prefs.AppLogStore
import com.oliver.loqin.data.prefs.EmergencyBypassStore
import com.oliver.loqin.data.prefs.PhoneMode
import com.oliver.loqin.data.prefs.PhoneModeStore
import com.oliver.loqin.data.prefs.ScheduleInsights
import com.oliver.loqin.data.prefs.ScheduleRuntimeStore
import com.oliver.loqin.data.prefs.ScheduleStore
import com.oliver.loqin.data.prefs.ScheduleWindow
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.oliver.loqin.platform.receiver.system.PhoneModeReceiver
import com.oliver.loqin.ui.MainActivity
import java.util.Calendar
import java.util.UUID

/**
 * Switches a schedule's phone modes on through Android's own Do Not Disturb / Modes system, as a
 * single "Loq In" mode, so they show up and behave like any other mode on the phone.
 *
 * The modes follow protection, not the schedule screen: they come on when a schedule with phone
 * modes turns protection on, and go off when its time window ends or protection is turned off,
 * which already needs the user's unlock method (NFC tag, QR code…). A break keeps them on; an
 * Emergency Unlock lifts them so calls get through. If the mode is switched off from Quick
 * Settings while it should be on, Loq In turns it straight back on.
 */
object PhoneModeController {

    const val ACTION_RECHECK = "com.oliver.loqin.phonemode.RECHECK"

    private const val CONDITION_SCHEME = "condition"
    private const val CONDITION_AUTHORITY = "com.oliver.loqin"

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    fun hasPolicyAccess(ctx: Context): Boolean =
        runCatching { nm(ctx)?.isNotificationPolicyAccessGranted == true }.getOrDefault(false)

    fun policyAccessIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Whether any schedule asks for phone modes, so the UI can warn when access is missing. */
    fun isInUse(ctx: Context): Boolean =
        ScheduleStore.getAll(ctx).any { it.enabled && it.phoneModes.any(PhoneMode::isSupported) }

    /** Phone modes are only offered on schedules that turn protection on. */
    fun actionCanOwnModes(action: ScheduleStore.Action): Boolean = when (action) {
        ScheduleStore.Action.ENABLE,
        ScheduleStore.Action.ENABLE_AND_DISABLE,
        ScheduleStore.Action.DISCONNECT_ENABLE,
        ScheduleStore.Action.TOGGLE -> true
        else -> false
    }

    /**
     * Called by the schedule receiver after it applied [s]. A schedule that turned protection on
     * takes over the phone modes when it has some; one that turned protection off ends them.
     */
    fun onScheduleApplied(ctx: Context, s: ScheduleStore.Schedule, enabledAfter: Boolean) {
        when (ownerChange(s.action, s.phoneModes.isNotEmpty(), enabledAfter)) {
            OwnerChange.CLAIM -> PhoneModeStore.setOwnerScheduleId(ctx, s.id)
            OwnerChange.RELEASE -> PhoneModeStore.clearOwner(ctx)
            OwnerChange.KEEP -> Unit
        }
    }

    enum class OwnerChange { CLAIM, RELEASE, KEEP }

    /**
     * A schedule that turns protection off ends the modes. One that turns it on takes them over
     * when it has some, and otherwise leaves another schedule's modes alone.
     */
    fun ownerChange(action: ScheduleStore.Action, hasModes: Boolean, enabledAfter: Boolean): OwnerChange {
        val turnsOn = actionCanOwnModes(action) && (action != ScheduleStore.Action.TOGGLE || enabledAfter)
        return when {
            !turnsOn -> OwnerChange.RELEASE
            enabledAfter && hasModes -> OwnerChange.CLAIM
            else -> OwnerChange.KEEP
        }
    }

    private data class Desired(val schedule: ScheduleStore.Schedule, val modes: Set<PhoneMode>)

    private fun isTimeWindow(s: ScheduleStore.Schedule): Boolean =
        !s.routine &&
        s.action == ScheduleStore.Action.ENABLE_AND_DISABLE &&
            s.wifiSsid.isNullOrBlank() &&
            s.btDeviceName.isNullOrBlank() &&
            s.btDeviceAddress.isNullOrBlank() &&
            !s.isLocationSchedule()

    private fun desired(ctx: Context): Desired? {
        // Turning protection off (with the user's unlock method) is what ends the modes early.
        if (!SwitchModeStore.isBaseEnabled(ctx)) {
            PhoneModeStore.clearOwner(ctx)
            return null
        }
        val all = ScheduleStore.getAll(ctx)
        val now = Calendar.getInstance()
        var ownerId = PhoneModeStore.getOwnerScheduleId(ctx)
        if (ownerId < 0) {
            // Protection turned back on by hand inside a window: that window's modes apply again.
            val window = ScheduleStore.sortedByPriority(all).firstOrNull {
                it.enabled && isTimeWindow(it) && it.phoneModes.any(PhoneMode::isSupported) &&
                    ScheduleWindow.covers(it, now)
            } ?: return null
            PhoneModeStore.setOwnerScheduleId(ctx, window.id)
            ownerId = window.id
        }
        val s = all.firstOrNull { it.id == ownerId && it.enabled }
        val modes = s?.phoneModes?.filterTo(LinkedHashSet()) { it.isSupported() }.orEmpty()
        if (s == null || modes.isEmpty()) {
            PhoneModeStore.clearOwner(ctx)
            return null
        }
        // A time window ends its modes at its end time even when an NFC lock keeps protection on,
        // and a routine ends them once its conditions stop matching.
        if ((isTimeWindow(s) && !ScheduleWindow.covers(s, now)) ||
            (s.routine && !ScheduleRuntimeStore.isRoutineMatching(ctx, s.id))
        ) {
            PhoneModeStore.clearOwner(ctx)
            return null
        }
        if (EmergencyBypassStore.isActive(ctx)) {
            scheduleRecheck(ctx, System.currentTimeMillis() + EmergencyBypassStore.getRemainingMillis(ctx) + 1_000L)
            return null
        }
        // Before Android 15 a mode can only be Do Not Disturb.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM && PhoneMode.DND !in modes) return null
        return Desired(s, modes)
    }

    /** Brings the system mode in line with what Loq In wants right now. Safe to call often. */
    @Synchronized
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        runCatching { syncLocked(app) }
            .onFailure { AppLogStore.append(app, "PhoneModes", "sync_failed error=${it.javaClass.simpleName}: ${it.message}") }
    }

    /**
     * The system reported a change to Loq In's mode, or to Do Not Disturb as a whole. When the
     * mode was switched off or disabled from outside while it should be on, turn it back on.
     */
    @Synchronized
    fun onSystemChanged(ctx: Context, ruleId: String?, status: Int?) {
        val app = ctx.applicationContext
        val ownRule = PhoneModeStore.getRuleId(app) ?: return
        if (ruleId != null && ruleId != ownRule) return
        if (status == NotificationManager.AUTOMATIC_RULE_STATUS_REMOVED ||
            status == NotificationManager.AUTOMATIC_RULE_STATUS_DISABLED
        ) {
            // A rule the user disabled or deleted cannot be switched back on by the app; replace it.
            runCatching { nm(app)?.removeAutomaticZenRule(ownRule) }
            PhoneModeStore.clearRule(app)
            AppLogStore.append(app, "PhoneModes", "rule_lost status=$status")
        }
        runCatching { syncLocked(app) }
            .onFailure { AppLogStore.append(app, "PhoneModes", "resync_failed error=${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun syncLocked(ctx: Context) {
        val nm = nm(ctx) ?: return
        val want = desired(ctx)
        val ruleId = PhoneModeStore.getRuleId(ctx)

        if (want == null) {
            if (ruleId != null) {
                if (PhoneModeStore.getActiveModes(ctx).isNotEmpty()) {
                    AppLogStore.append(ctx, "PhoneModes", "modes_off")
                }
                if (nm.isNotificationPolicyAccessGranted) {
                    setState(ctx, nm, ruleId, Condition.STATE_FALSE)
                    // Keep the rule while a schedule still uses it, so the phone's Modes list stays stable.
                    if (!isInUse(ctx)) {
                        runCatching { nm.removeAutomaticZenRule(ruleId) }
                        PhoneModeStore.clearRule(ctx)
                    }
                }
            }
            PhoneModeStore.setActiveModes(ctx, emptySet())
            return
        }

        if (!nm.isNotificationPolicyAccessGranted) {
            if (PhoneModeStore.getActiveModes(ctx).isNotEmpty()) PhoneModeStore.setActiveModes(ctx, emptySet())
            AppLogStore.append(ctx, "PhoneModes", "modes_skipped reason=no_policy_access")
            return
        }

        val id = ensureRule(ctx, nm, ruleId, want)
        if (id == null) {
            AppLogStore.append(ctx, "PhoneModes", "modes_skipped reason=rule_create_failed")
            return
        }

        val wasOn = PhoneModeStore.getActiveModes(ctx) == want.modes
        val active = isActive(nm, id)
        if (active == false && wasOn) {
            // Switched off from outside: a FALSE first clears the user override, then TRUE re-activates.
            if (!PhoneModeStore.tryConsumeReassert(ctx)) {
                AppLogStore.append(ctx, "PhoneModes", "reassert_skipped reason=rate_limited")
                return
            }
            setState(ctx, nm, id, Condition.STATE_FALSE)
            AppLogStore.append(ctx, "PhoneModes", "reassert id=${want.schedule.id}")
        }
        if (active != true || !wasOn) {
            setState(ctx, nm, id, Condition.STATE_TRUE)
        }
        if (!wasOn) {
            AppLogStore.append(
                ctx,
                "PhoneModes",
                "modes_on id=${want.schedule.id} modes=${want.modes.joinToString(",") { it.key }}"
            )
        }
        PhoneModeStore.setActiveModes(ctx, want.modes)
    }

    /** Wakes the receiver once at [atMs] to turn the modes back on, e.g. when Emergency Unlock runs out. */
    private fun scheduleRecheck(ctx: Context, atMs: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = PendingIntent.getBroadcast(
            ctx,
            RECHECK_REQUEST_CODE,
            Intent(ctx, PhoneModeReceiver::class.java).setAction(ACTION_RECHECK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi) }
    }

    private const val RECHECK_REQUEST_CODE = 22931

    /** True/false when the system can tell whether the rule is on, null when it cannot. */
    private fun isActive(nm: NotificationManager, ruleId: String): Boolean? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return runCatching { nm.getAutomaticZenRuleState(ruleId) == Condition.STATE_TRUE }.getOrNull()
        }
        // Older Android: switching Do Not Disturb off from Quick Settings snoozes every rule.
        return runCatching { nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL }.getOrNull()
    }

    private fun ensureRule(ctx: Context, nm: NotificationManager, ruleId: String?, want: Desired): String? {
        val existing = ruleId?.let { runCatching { nm.getAutomaticZenRule(it) }.getOrNull() }
        val conditionId = PhoneModeStore.getConditionId(ctx)
        if (existing != null && conditionId != null && existing.isEnabled) {
            val rule = buildRule(ctx, Uri.parse(conditionId), want)
            if (!sameConfig(existing, rule)) {
                runCatching { nm.updateAutomaticZenRule(ruleId, rule) }
            }
            return ruleId
        }
        if (ruleId != null) {
            runCatching { nm.removeAutomaticZenRule(ruleId) }
            PhoneModeStore.clearRule(ctx)
        }
        // A fresh condition id each time keeps Android from restoring a deleted rule's old switch.
        val newCondition = Uri.Builder()
            .scheme(CONDITION_SCHEME)
            .authority(CONDITION_AUTHORITY)
            .appendPath("phone_modes")
            .appendPath(UUID.randomUUID().toString())
            .build()
        val id = runCatching { nm.addAutomaticZenRule(buildRule(ctx, newCondition, want)) }
            .onFailure { AppLogStore.append(ctx, "PhoneModes", "rule_add_failed error=${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull() ?: return null
        PhoneModeStore.setRule(ctx, id, newCondition.toString())
        return id
    }

    private fun sameConfig(a: AutomaticZenRule, b: AutomaticZenRule): Boolean {
        if (a.name != b.name || a.interruptionFilter != b.interruptionFilter) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return a.deviceEffects == b.deviceEffects && a.triggerDescription == b.triggerDescription
        }
        return true
    }

    private fun buildRule(ctx: Context, conditionId: Uri, want: Desired): AutomaticZenRule {
        val name = ctx.getString(R.string.phone_modes_rule_name)
        val filter = if (PhoneMode.DND in want.modes) {
            NotificationManager.INTERRUPTION_FILTER_PRIORITY
        } else {
            NotificationManager.INTERRUPTION_FILTER_ALL
        }
        val config = ComponentName(ctx, MainActivity::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return buildModesRule(ctx, name, conditionId, filter, config, want)
        }
        @Suppress("DEPRECATION")
        return AutomaticZenRule(name, null, config, conditionId, null, filter, true)
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun buildModesRule(
        ctx: Context,
        name: String,
        conditionId: Uri,
        filter: Int,
        config: ComponentName,
        want: Desired,
    ): AutomaticZenRule {
        val effects = ZenDeviceEffects.Builder()
            .setShouldDisplayGrayscale(PhoneMode.GRAYSCALE in want.modes)
            .setShouldUseNightMode(PhoneMode.DARK_THEME in want.modes)
            .setShouldDimWallpaper(PhoneMode.DIM_WALLPAPER in want.modes)
            .setShouldSuppressAmbientDisplay(PhoneMode.HIDE_AOD in want.modes)
            .build()
        return AutomaticZenRule.Builder(name, conditionId)
            .setType(AutomaticZenRule.TYPE_SCHEDULE_TIME)
            .setConfigurationActivity(config)
            .setInterruptionFilter(filter)
            .setDeviceEffects(effects)
            .setIconResId(R.drawable.do_not_disturb_24)
            .setTriggerDescription(
                ctx.getString(R.string.phone_modes_rule_trigger_fmt, ScheduleInsights.scheduleDisplayName(want.schedule))
            )
            // Only Loq In turns it on; a manual start from Quick Settings would have no end.
            .setManualInvocationAllowed(false)
            .setEnabled(true)
            .build()
    }

    @SuppressLint("WrongConstant")
    private fun setState(ctx: Context, nm: NotificationManager, ruleId: String, state: Int) {
        val conditionId = PhoneModeStore.getConditionId(ctx) ?: return
        val summary = ctx.getString(R.string.phone_modes_rule_name)
        val condition = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            Condition(Uri.parse(conditionId), summary, state, Condition.SOURCE_SCHEDULE)
        } else {
            Condition(Uri.parse(conditionId), summary, state)
        }
        runCatching { nm.setAutomaticZenRuleState(ruleId, condition) }
            .onFailure { AppLogStore.append(ctx, "PhoneModes", "set_state_failed state=$state error=${it.javaClass.simpleName}") }
    }
}
