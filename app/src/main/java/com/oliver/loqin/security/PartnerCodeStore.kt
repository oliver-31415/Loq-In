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

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import com.oliver.loqin.data.prefs.AppLogStore
import com.oliver.loqin.data.prefs.ClockShiftGuard
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The offline partner method: a shared authenticator secret that the user's partner scans into
 * their own authenticator app. Turning protection off then needs the partner's current code.
 *
 * The secret is encrypted with a key that never leaves the Android Keystore, lives in its own
 * preferences file so local backups never carry it, and is shown only while setting up. A code is
 * checked against the trusted clock (manual clock jumps removed), can't be used twice, and can't be
 * older than the latest time Loq In has seen, so a code written down earlier stops working. That
 * "latest time" only moves forward from a verified code plus the phone's monotonic clock, never
 * from the wall clock, so a wrong date set by mistake can't make every real code fail.
 */
object PartnerCodeStore {

    private const val PREFS = "loqin_partner"
    private const val KEY_SECRET = "secret"
    private const val KEY_PENDING_SECRET = "pending_secret"
    private const val KEY_LAST_STEP = "last_step"
    private const val KEY_HIGH_STEP = "high_step"
    private const val KEY_MONO_STEP = "mono_step"
    private const val KEY_MONO_ELAPSED = "mono_elapsed_ms"
    private const val KEY_MONO_BOOT = "mono_boot"
    private const val KEY_FAILED_ATTEMPTS = "failed_attempts"
    private const val KEY_LOCK_UNTIL_ELAPSED = "lock_until_elapsed_ms"
    private const val KEY_LOCK_UNTIL_WALL = "lock_until_wall_ms"
    private const val KEY_LOCK_BOOT = "lock_boot"

    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "loqin_partner_secret"
    private const val PLAIN_PREFIX = "plain:"
    private const val SECRET_BYTES = 20
    private const val KEY_ACCOUNT_NAME = "account_name"

    // After FREE_ATTEMPTS wrong codes each further one locks entry: 30 s, doubling up to 15 min.
    private const val FREE_ATTEMPTS = 5
    private const val FIRST_LOCKOUT_MS = 30_000L
    private const val MAX_LOCKOUT_MS = 15 * 60_000L

    sealed interface Result {
        data object Accepted : Result
        data object Wrong : Result
        /** Right code, but it was already used or is older than the newest one: ask for the next. */
        data object Reused : Result
        data class LockedOut(val remainingMs: Long) : Result
        data object NotSetUp : Result
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun nowStep(ctx: Context): Long = PartnerTotp.timeStep(ClockShiftGuard.trustedNowMillis(ctx))

    private fun bootCount(ctx: Context): Long =
        runCatching { Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT).toLong() }
            .getOrDefault(-1L)

    /** A partner has scanned the code and confirmed it with a working code. */
    fun isSetUp(ctx: Context): Boolean = readSecret(ctx, KEY_SECRET) != null

    // ---------------------------------------------------------------------------------------------
    // Setup
    // ---------------------------------------------------------------------------------------------

    /**
     * The secret being set up, made on first call and kept until it is confirmed or cancelled.
     * The setup page cancels it on each new visit, so a QR code seen earlier never becomes the one
     * the partner ends up holding.
     */
    fun pendingSecret(ctx: Context): ByteArray {
        readSecret(ctx, KEY_PENDING_SECRET)?.let { return it }
        val secret = ByteArray(SECRET_BYTES).also(SecureRandom()::nextBytes)
        prefs(ctx).edit(commit = true) { putString(KEY_PENDING_SECRET, seal(secret)) }
        return secret
    }

    /** Finishes setup when [code] is the partner's current code for the pending secret. */
    fun confirmSetup(ctx: Context, code: String, accountName: String): Result {
        val secret = readSecret(ctx, KEY_PENDING_SECRET) ?: return Result.NotSetUp
        runCatching { ClockShiftGuard.reconcile(ctx) }
        val now = nowStep(ctx)
        val step = PartnerTotp.matchStep(secret, code, now - 1..now + 1) ?: return Result.Wrong
        prefs(ctx).edit(commit = true) {
            putString(KEY_SECRET, seal(secret))
            remove(KEY_PENDING_SECRET)
            putLong(KEY_LAST_STEP, step)
            // A new partner starts a new timeline: an old partner's mark must not reject their codes.
            putLong(KEY_HIGH_STEP, step)
            putAnchor(ctx, step)
            putString(KEY_ACCOUNT_NAME, accountName.trim().take(40))
            clearLockout()
        }
        AppLogStore.append(ctx, "Partner", "Partner code set up")
        return Result.Accepted
    }

    /** The name the partner's app shows next to "Loq In", saved once their code confirms it. */
    fun accountName(ctx: Context): String = prefs(ctx).getString(KEY_ACCOUNT_NAME, null).orEmpty()

    fun cancelSetup(ctx: Context) {
        prefs(ctx).edit(commit = true) { remove(KEY_PENDING_SECRET) }
    }

    /** Forgets the partner. Callers gate this behind protection being off or a valid code. */
    fun remove(ctx: Context) {
        prefs(ctx).edit(commit = true) { clear() }
        AppLogStore.append(ctx, "Partner", "Partner code removed")
    }

    // ---------------------------------------------------------------------------------------------
    // Checking a code
    // ---------------------------------------------------------------------------------------------

    /**
     * Saves how far the "latest time seen" mark has moved on the monotonic clock, so it survives
     * a reboot. Called on app start and before each check.
     */
    fun noteTime(ctx: Context) {
        val sp = prefs(ctx)
        if (!sp.contains(KEY_SECRET)) return
        val high = highStep(ctx)
        if (high > sp.getLong(KEY_HIGH_STEP, Long.MIN_VALUE)) sp.edit { putLong(KEY_HIGH_STEP, high) }
    }

    /**
     * The newest step Loq In can vouch for: the last verified step plus the monotonic time since,
     * within this boot. After a reboot only the saved mark remains.
     */
    private fun highStep(ctx: Context): Long {
        val sp = prefs(ctx)
        val saved = sp.getLong(KEY_HIGH_STEP, Long.MIN_VALUE)
        val anchorBoot = sp.getLong(KEY_MONO_BOOT, Long.MIN_VALUE)
        val anchorElapsed = sp.getLong(KEY_MONO_ELAPSED, -1L)
        val elapsed = SystemClock.elapsedRealtime()
        if (anchorBoot != bootCount(ctx) || anchorBoot < 0 || anchorElapsed < 0 || elapsed < anchorElapsed) return saved
        val monotonic = sp.getLong(KEY_MONO_STEP, Long.MIN_VALUE) +
            (elapsed - anchorElapsed) / (PartnerTotp.PERIOD_SECONDS * 1000L)
        return maxOf(saved, monotonic)
    }

    private fun android.content.SharedPreferences.Editor.putAnchor(ctx: Context, step: Long) {
        putLong(KEY_MONO_STEP, step)
        putLong(KEY_MONO_ELAPSED, SystemClock.elapsedRealtime())
        putLong(KEY_MONO_BOOT, bootCount(ctx))
    }

    private fun android.content.SharedPreferences.Editor.clearLockout() {
        remove(KEY_FAILED_ATTEMPTS)
        remove(KEY_LOCK_UNTIL_ELAPSED)
        remove(KEY_LOCK_UNTIL_WALL)
        remove(KEY_LOCK_BOOT)
    }

    /** Checks the partner's [code], counting wrong entries; a correct one can't be used again. */
    @Synchronized
    fun verify(ctx: Context, code: String): Result {
        val secret = readSecret(ctx, KEY_SECRET) ?: return Result.NotSetUp
        lockoutRemainingMs(ctx).takeIf { it > 0L }?.let { return Result.LockedOut(it) }
        // Catch a clock change made since the last check before trusting the time.
        runCatching { ClockShiftGuard.reconcile(ctx) }
        noteTime(ctx)
        val sp = prefs(ctx)
        val result = evaluate(
            secret = secret,
            code = code,
            nowStep = nowStep(ctx),
            lastAcceptedStep = sp.getLong(KEY_LAST_STEP, Long.MIN_VALUE),
            highStep = highStep(ctx),
        )
        when (result) {
            is Evaluation.Accepted -> sp.edit(commit = true) {
                putLong(KEY_LAST_STEP, result.step)
                putLong(KEY_HIGH_STEP, maxOf(result.step, sp.getLong(KEY_HIGH_STEP, Long.MIN_VALUE)))
                putAnchor(ctx, result.step)
                clearLockout()
            }
            Evaluation.Reused -> Unit
            Evaluation.Wrong -> {
                val failed = sp.getInt(KEY_FAILED_ATTEMPTS, 0) + 1
                sp.edit(commit = true) {
                    putInt(KEY_FAILED_ATTEMPTS, failed)
                    val lockout = lockoutAfter(failed)
                    if (lockout > 0L) {
                        putLong(KEY_LOCK_UNTIL_ELAPSED, SystemClock.elapsedRealtime() + lockout)
                        putLong(KEY_LOCK_UNTIL_WALL, ClockShiftGuard.trustedNowMillis(ctx) + lockout)
                        putLong(KEY_LOCK_BOOT, bootCount(ctx))
                    }
                }
            }
        }
        AppLogStore.append(ctx, "Partner", "Partner code check result=${result.javaClass.simpleName.lowercase()}")
        return when (result) {
            is Evaluation.Accepted -> Result.Accepted
            Evaluation.Reused -> Result.Reused
            Evaluation.Wrong -> Result.Wrong
        }
    }

    /**
     * Time until another code may be tried. Within a boot it runs on the monotonic clock, so moving
     * the clock forward doesn't skip it; it is capped so a clock set back can't extend it.
     */
    fun lockoutRemainingMs(ctx: Context): Long {
        val sp = prefs(ctx)
        if (!sp.contains(KEY_LOCK_UNTIL_WALL)) return 0L
        val boot = bootCount(ctx)
        val remaining = if (boot >= 0 && sp.getLong(KEY_LOCK_BOOT, Long.MIN_VALUE) == boot) {
            sp.getLong(KEY_LOCK_UNTIL_ELAPSED, 0L) - SystemClock.elapsedRealtime()
        } else {
            sp.getLong(KEY_LOCK_UNTIL_WALL, 0L) - ClockShiftGuard.trustedNowMillis(ctx)
        }
        return remaining.coerceIn(0L, MAX_LOCKOUT_MS)
    }

    /** How long entry locks after [failed] wrong codes in a row: none for the first few, then doubling. */
    fun lockoutAfter(failed: Int): Long {
        if (failed < FREE_ATTEMPTS) return 0L
        return (FIRST_LOCKOUT_MS shl (failed - FREE_ATTEMPTS).coerceAtMost(5)).coerceAtMost(MAX_LOCKOUT_MS)
    }

    sealed interface Evaluation {
        data class Accepted(val step: Long) : Evaluation
        data object Reused : Evaluation
        data object Wrong : Evaluation
    }

    /**
     * Accepts a code for the step before, at or after [nowStep] (clock drift between two phones),
     * but only one newer than the last accepted code and no older than the step before the latest
     * time seen.
     */
    fun evaluate(
        secret: ByteArray,
        code: String,
        nowStep: Long,
        lastAcceptedStep: Long,
        highStep: Long,
    ): Evaluation {
        val window = nowStep - 1..nowStep + 1
        val step = PartnerTotp.matchStep(secret, code, window) ?: return Evaluation.Wrong
        val floor = maxOf(
            if (lastAcceptedStep == Long.MIN_VALUE) Long.MIN_VALUE else lastAcceptedStep + 1,
            if (highStep == Long.MIN_VALUE) Long.MIN_VALUE else highStep - 1,
        )
        return if (step < floor) Evaluation.Reused else Evaluation.Accepted(step)
    }

    // ---------------------------------------------------------------------------------------------
    // Storage
    // ---------------------------------------------------------------------------------------------

    private fun readSecret(ctx: Context, key: String): ByteArray? {
        val stored = prefs(ctx).getString(key, null) ?: return null
        return runCatching { open(stored) }
            .onFailure { AppLogStore.append(ctx, "Partner", "Partner secret unreadable key=$key error=${it.javaClass.simpleName}") }
            .getOrNull()
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun seal(secret: ByteArray): String = runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        b64(cipher.iv) + ":" + b64(cipher.doFinal(secret))
    }.getOrElse {
        // Rare devices without a working Keystore: still kept out of backups.
        PLAIN_PREFIX + b64(secret)
    }

    private fun open(stored: String): ByteArray {
        if (stored.startsWith(PLAIN_PREFIX)) return unb64(stored.removePrefix(PLAIN_PREFIX))
        val (iv, data) = stored.split(':', limit = 2).let { it[0] to it[1] }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, unb64(iv)))
        return cipher.doFinal(unb64(data))
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun unb64(s: String): ByteArray = Base64.decode(s, Base64.NO_WRAP)
}
