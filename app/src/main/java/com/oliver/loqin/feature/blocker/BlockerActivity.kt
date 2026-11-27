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

package com.oliver.loqin.feature.blocker

import androidx.core.graphics.ColorUtils
import androidx.core.content.ContextCompat
import android.widget.ImageView
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.view.WindowInsetsControllerCompat
import com.oliver.loqin.BuildConfig
import com.oliver.loqin.R
import com.oliver.loqin.blocking.BlockingRuntime
import com.oliver.loqin.data.prefs.BlockAttemptStore
import com.oliver.loqin.data.prefs.SwitchModeStore
import com.oliver.loqin.data.prefs.LastBlockReasonStore
import com.oliver.loqin.feature.websites.WebsiteIconCache
import com.oliver.loqin.theme.AccentColor
import com.oliver.loqin.ui.ThemeUtils
import com.oliver.loqin.util.FrameworkApi34Compat
import com.oliver.loqin.ui.dialog.showAccented
import com.oliver.loqin.ui.dialog.LoqInInfoRow
import com.oliver.loqin.ui.dialog.showLoqInInfoDialog
import com.oliver.loqin.util.PackageLaunchIntentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.lang.ref.WeakReference

class BlockerActivity : ComponentActivity() {

    private lateinit var titleView: TextView
    private lateinit var appNameView: TextView
    private lateinit var messageView: TextView
    private lateinit var attemptsView: TextView
    private lateinit var reasonSummaryView: TextView
    private lateinit var debugInfoButton: ImageButton
    private lateinit var btnClose: Button
    private var blockReasonSnapshot: LastBlockReasonStore.Snapshot? = null
    private var blockerBlobDrawable: BlockerBlobDrawable? = null
    private var iconRequestToken: Int = 0

    private val handler = Handler(Looper.getMainLooper())
    private var tickRunning = false

    private var shownAt: Long = 0L
    private var shownPkg: String? = null

    private val tick = object : Runnable {
        override fun run() {
            if (!tickRunning) {
                return
            }
            flushDelta()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeUtils.applyAccentTheme(this)
        super.onCreate(savedInstanceState)
        if (!FrameworkApi34Compat.needsWindowInsetsCrashShield()) {
            // The blocker is a safety-critical screen: a platform/theme-specific edge-to-edge failure must never take down the app process or the Accessibility service.
            runCatching { WindowCompat.enableEdgeToEdge(window) }
        }
        suppressOpenActivityTransition()
        suppressLegacyPendingTransition()

        if (!SwitchModeStore.isEnabled(this)) {
            clearVisibilityState("created_while_disabled")
            finish()
            return
        }

        // Privacy: never show any real content in the system overview/recents thumbnail.
        // (Only affects LoqIn screens - Android does not allow changing previews of other apps.)
        runCatching {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setRecentsScreenshotEnabled(false)
            }
        }

        setContentView(R.layout.activity_blocker)
        applySystemBarInsets()
        runCatching { window.setWindowAnimations(0) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleCloseAction()
            }
        })

        // Make window background follow current theme (prevents "always dark" background on some OEMs)
        runCatching {
            val bg = resolveThemeColor(android.R.attr.colorBackground, Color.WHITE)
            window.decorView.setBackgroundColor(bg)

            // Set correct status/nav icon appearance (dark icons on light bg, light icons on dark bg)
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            val isLightBg = isColorLight(bg)
            controller.isAppearanceLightStatusBars = isLightBg
            controller.isAppearanceLightNavigationBars = isLightBg
        }

        setShowWhenLocked(true)
        setTurnScreenOn(true)

        titleView = findViewById(R.id.blocker_title)
        appNameView = findViewById(R.id.blocker_app_name)
        messageView = findViewById(R.id.blocker_message)
        reasonSummaryView = findViewById(R.id.blocker_reason_summary)
        attemptsView = findViewById(R.id.blocker_attempts)
        debugInfoButton = findViewById(R.id.blocker_debug_info)
        btnClose = findViewById(R.id.btn_close)

        currentActivityRef = WeakReference(this)

        val accent = AccentColor.getActiveColor(this)
        debugInfoButton.imageTintList = accent
        btnClose.backgroundTintList = accent
        // Light accents (amber, lime) need dark text; the layout's white was ~2:1 on amber.
        val accentInt = accent.defaultColor
        btnClose.setTextColor(
            if (ColorUtils.calculateContrast(Color.BLACK, accentInt) > ColorUtils.calculateContrast(Color.WHITE, accentInt)) {
                Color.BLACK
            } else {
                Color.WHITE
            }
        )

        titleView.text = getString(R.string.blocked_app_default)
        messageView.text = getString(R.string.blocked_message)

        btnClose.setOnClickListener {
            handleCloseAction()
        }
        styleBlockerArt()
        debugInfoButton.setOnClickListener { showBlockReasonInfo() }

        applyFromIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A bring-to-front request only reorders the task; keep the block content as it is.
        if (intent.getBooleanExtra(EXTRA_BRING_TO_FRONT, false)) {
            return
        }
        setIntent(intent)

        if (!SwitchModeStore.isEnabled(this)) {
            clearVisibilityState("new_intent_while_disabled")
            finish()
            return
        }
        if (isFinishing || isDestroyed || !areBlockerViewsInitialized()) {
            return
        }

        applyFromIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!SwitchModeStore.isEnabled(this)) {
            clearVisibilityState("resumed_while_disabled")
            finish()
            return
        }
        val pkg = intent?.getStringExtra(EXTRA_PKG)
        isVisible = true
        visiblePkg = pkg
        lastResumedAtRealtime = SystemClock.elapsedRealtime()
        shownAt = System.currentTimeMillis()
        shownPkg = pkg
        BlockingRuntime.markBlockerActivityState(this, pkg.orEmpty(), "resumed", "focus=$hasWindowFocusNow")

        tickRunning = true
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1000L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        hasWindowFocusNow = hasFocus
        val pkg = intent?.getStringExtra(EXTRA_PKG)
        if (hasFocus) {
            isVisible = true
            visiblePkg = pkg
            lastFocusedAtRealtime = SystemClock.elapsedRealtime()
        }
        BlockingRuntime.markBlockerActivityState(this, pkg.orEmpty(), if (hasFocus) "focused" else "focus_lost", "visible=$isVisible")
    }

    override fun onPause() {
        flushDelta()
        blockerBlobDrawable?.stopAndReset()
        lastPausedAtRealtime = SystemClock.elapsedRealtime()
        hasWindowFocusNow = false
        isVisible = false
        visiblePkg = null
        tickRunning = false
        handler.removeCallbacks(tick)
        BlockingRuntime.markBlockerActivityState(this, shownPkg.orEmpty(), "paused")
        super.onPause()
    }

    override fun onDestroy() {
        hasWindowFocusNow = false
        isVisible = false
        visiblePkg = null
        BlockingRuntime.markBlockerActivityState(this, shownPkg.orEmpty(), "destroyed")
        if (currentActivityRef?.get() === this) {
            currentActivityRef = null
        }
        super.onDestroy()
    }

    override fun onStop() {
        flushDelta()
        super.onStop()
    }

    private fun flushDelta() {
        // "Blocked time" stats should reflect how long an app was configured as blocked while LoqIn was enabled (independent of this UI being visible).
        // Tracking time here would incorrectly measure "time the blocker screen was shown".
        // Keep this method only to keep the internal timestamp in sync.
        shownAt = System.currentTimeMillis()
    }

    /** The app icon on a white tile with a lock badge, over a soft blob in the accent wash. */
    private fun styleBlockerArt() {
        val density = resources.displayMetrics.density
        val strong = com.oliver.loqin.ui.RuleTileStyle.strongAccent(this)
        val page = ContextCompat.getColor(this, R.color.loqin_bg)
        val blobColor = ColorUtils.compositeColors(
            ColorUtils.setAlphaComponent(AccentColor.getAccentColorInt(this), 0x38),
            page,
        )
        val iconTile = findViewById<View>(R.id.blocker_icon_tile)
        val blobDrawable = BlockerBlobDrawable(
            color = blobColor,
            onShiftChanged = { shiftX, shiftY ->
                iconTile?.translationX = shiftX * BLOB_ICON_FOLLOW_RATIO
                iconTile?.translationY = shiftY * BLOB_ICON_FOLLOW_RATIO
            },
        )
        blockerBlobDrawable = blobDrawable
        findViewById<View>(R.id.blocker_blob)?.background = blobDrawable
        attachBlockerBlobTouch(blobDrawable)
        findViewById<ImageView>(R.id.blocker_app_icon)?.apply {
            background = null
            setPadding(0, 0, 0, 0)
        }
        findViewById<ImageView>(R.id.blocker_lock_badge)?.apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(strong)
                setStroke((4 * density).toInt(), page)
            }
            androidx.core.widget.ImageViewCompat.setImageTintList(this, android.content.res.ColorStateList.valueOf(Color.WHITE))
        }
        debugInfoButton.imageTintList = android.content.res.ColorStateList.valueOf(strong)
        btnClose.backgroundTintList = android.content.res.ColorStateList.valueOf(strong)
        btnClose.setTextColor(if (AccentColor.prefersDarkText(strong)) Color.BLACK else Color.WHITE)
    }

    /**
     * Forwards touches on the decorative art stage (including drags starting on the app icon) to
     * the blob without interfering with buttons or vertical scrolling. Excluded from TalkBack via
     * `importantForAccessibility="no"` in the layout.
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachBlockerBlobTouch(blob: BlockerBlobDrawable) {
        val stage = findViewById<View>(R.id.blocker_icon_stage) ?: return
        val scroll = findViewById<android.widget.ScrollView>(R.id.blocker_scroll)
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        var activePointerId = android.view.MotionEvent.INVALID_POINTER_ID
        var startX = 0f
        var startY = 0f

        stage.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
                        return@setOnTouchListener false
                    }
                    activePointerId = ev.getPointerId(0)
                    startX = ev.x
                    startY = ev.y
                    blob.touch(ev.x - v.width * 0.5f, ev.y - v.height * 0.5f, down = true)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx < 0) return@setOnTouchListener false
                    val x = ev.getX(idx)
                    val y = ev.getY(idx)
                    val canScroll = scroll != null &&
                        (scroll.canScrollVertically(1) || scroll.canScrollVertically(-1))
                    if (!canScroll) {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                    } else {
                        val dx = kotlin.math.abs(x - startX)
                        val dy = kotlin.math.abs(y - startY)
                        // Horizontal drags stay with the blob; vertical drags stay with ScrollView.
                        if (dx > touchSlop && dx > dy * 1.5f) {
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    blob.touch(x - v.width * 0.5f, y - v.height * 0.5f, down = true)
                    true
                }
                android.view.MotionEvent.ACTION_POINTER_UP -> {
                    val upIdx = ev.actionIndex
                    if (ev.getPointerId(upIdx) == activePointerId) {
                        val newIdx = if (upIdx == 0) 1 else 0
                        if (newIdx < ev.pointerCount) {
                            activePointerId = ev.getPointerId(newIdx)
                            blob.touch(
                                ev.getX(newIdx) - v.width * 0.5f,
                                ev.getY(newIdx) - v.height * 0.5f,
                                down = true,
                            )
                        }
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    val idx = ev.findPointerIndex(activePointerId)
                    val x = if (idx >= 0) ev.getX(idx) else ev.x
                    val y = if (idx >= 0) ev.getY(idx) else ev.y
                    activePointerId = android.view.MotionEvent.INVALID_POINTER_ID
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    blob.touch(x - v.width * 0.5f, y - v.height * 0.5f, down = false)
                    true
                }
                else -> false
            }
        }
    }

    /**
     * One encouraging line once there's real focus time today, and a quiet way to a break while
     * breaks remain; it opens the break sheet (limits first, Undo after), never starts one here.
     */
    private fun bindFocusAndBreak() {
        val focusView = findViewById<TextView>(R.id.blocker_focus_today) ?: return
        val focusedMs = com.oliver.loqin.data.prefs.ActiveDurationStore.todayMs(this)
        val minutes = (focusedMs / 60_000L).toInt()
        focusView.isVisible = minutes >= 15
        if (focusView.isVisible) {
            val h = minutes / 60
            val m = minutes % 60
            val amount = when {
                h > 0 && m > 0 -> getString(R.string.blocked_focus_h_m_fmt, h, m)
                h > 0 -> getString(R.string.blocked_focus_h_fmt, h)
                else -> getString(R.string.blocked_focus_m_fmt, m)
            }
            focusView.text = getString(R.string.blocked_focus_today_fmt, amount)
        }

        val breakButton = findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_blocker_break) ?: return
        val profile = com.oliver.loqin.data.prefs.ProfileStore.getCurrent(this).orEmpty().trim().ifEmpty { "Default" }
        val hasCaps = com.oliver.loqin.data.prefs.TempPauseStore.hasCaps(this, profile)
        val left = com.oliver.loqin.data.prefs.TempPauseStore.remainingPauses(this, profile)
        val allowed = com.oliver.loqin.data.prefs.AutomationModeStore.isButtonAllowed(this) &&
            com.oliver.loqin.data.prefs.TempPauseStore.maxAllowedDurationMinutes(this, profile) > 0
        breakButton.isVisible = allowed
        if (!allowed) return
        breakButton.text = if (hasCaps && left != Int.MAX_VALUE) {
            resources.getQuantityString(R.plurals.blocked_break_left_fmt, left, left)
        } else {
            getString(R.string.blocked_break_plain)
        }
        val muted = ContextCompat.getColor(this, R.color.foqos_on_surface_variant)
        breakButton.setTextColor(muted)
        breakButton.iconTint = android.content.res.ColorStateList.valueOf(muted)
        breakButton.setOnClickListener {
            startActivity(
                Intent(this, com.oliver.loqin.ui.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(com.oliver.loqin.ui.MainActivity.EXTRA_OPEN_BREAK_SHEET, true)
            )
            finish()
        }
    }

    private fun areBlockerViewsInitialized(): Boolean =
        ::titleView.isInitialized &&
            ::appNameView.isInitialized &&
            ::messageView.isInitialized &&
            ::reasonSummaryView.isInitialized &&
            ::debugInfoButton.isInitialized &&
            ::btnClose.isInitialized

    private fun applyFromIntent(intent: Intent?) {
        // A finishing BlockerActivity can receive a new intent after onCreate() returned early because protection was already disabled.
        if (!areBlockerViewsInitialized()) {
            return
        }

        val pkg = intent?.getStringExtra(EXTRA_PKG).orEmpty()
        val label = intent?.getStringExtra(EXTRA_LABEL).orEmpty()
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty()
        val msg = intent?.getStringExtra(EXTRA_MESSAGE).orEmpty()

        val snapshot = LastBlockReasonStore.snapshot(this)
            ?.takeIf { it.isFresh(maxAgeMs = 10L * 60L * 1000L) }
            ?.takeIf { pkg.isBlank() || it.pkg == pkg }

        // App-limit blocks arrive without a title/message; say which limit was hit instead of
        // the generic "can't use this app" text.
        val limitMessageRes = when (snapshot?.rule) {
            getString(R.string.block_reason_rule_open_limit) -> R.string.blocked_message_open_limit
            getString(R.string.block_reason_rule_daily_time_limit) -> R.string.blocked_message_time_limit
            getString(R.string.block_reason_rule_per_visit_limit) -> R.string.blocked_message_visit_limit
            else -> null
        }

        titleView.text = when {
            title.isNotBlank() -> title
            limitMessageRes != null -> getString(R.string.blocked_title_limit_reached)
            else -> getString(R.string.blocked_app_default)
        }

        messageView.text = when {
            msg.isNotBlank() -> msg
            limitMessageRes != null -> getString(limitMessageRes)
            else -> getString(R.string.blocked_message)
        }

        if (label.isNotBlank()) {
            appNameView.text = label
            appNameView.visibility = View.VISIBLE
        } else {
            if (pkg.isNotBlank()) {
                appNameView.text = pkg
                appNameView.visibility = View.VISIBLE
            } else {
                appNameView.visibility = View.GONE
            }
        }

        // "Blocked 3 times today": seeing the count is often what makes people stop retrying.
        // Website blocks are counted per site elsewhere, not against the browser.
        val attemptsToday = if (pkg.isNotBlank() &&
            snapshot?.source != getString(R.string.block_reason_source_website)
        ) {
            BlockAttemptStore.getToday(this, pkg)
        } else {
            0
        }
        attemptsView.isVisible = attemptsToday > 0
        if (attemptsToday > 0) {
            attemptsView.text = resources.getQuantityString(R.plurals.blocked_attempts_today, attemptsToday, attemptsToday)
            val strong = com.oliver.loqin.ui.RuleTileStyle.strongAccent(this)
            val wash = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(strong, 0x24), ContextCompat.getColor(this, R.color.foqos_surface))
            attemptsView.setTextColor(AccentColor.readableOn(strong, wash, Color.BLACK, 4.5))
            attemptsView.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 99 * resources.displayMetrics.density
                setColor(wash)
            }
            attemptsView.gravity = android.view.Gravity.CENTER
        }

        // An app block names the app in the title; website / in-app blocks keep their own title
        // and show the app beneath it.
        val appBlock = title.isBlank() && limitMessageRes == null && label.isNotBlank()
        if (appBlock) {
            titleView.text = getString(R.string.blocked_title_app_fmt, label)
            appNameView.visibility = View.GONE
        }
        val websiteHost = BlockerAdaptiveIcon.resolveWebsiteHost(
            extraWebsiteHost = intent?.getStringExtra(EXTRA_WEBSITE_HOST),
            snapshotSource = snapshot?.source,
            websiteSourceLabel = getString(R.string.block_reason_source_website),
            snapshotMatched = snapshot?.matched,
        )
        bindBlockerIcon(pkg = pkg, websiteHost = websiteHost)
        bindFocusAndBreak()

        if (BuildConfig.DEBUG) {
            // Test hook: the block screen is FLAG_SECURE (black in screenshots) and UI dumps restart
            // the accessibility service, so debug builds log what the screen shows.
            android.util.Log.d(
                "LoqInBlocker",
                "shown pkg=$pkg websiteHost=${websiteHost ?: "-"} title=${titleView.text} message=${messageView.text} attempts=${attemptsView.text.takeIf { attemptsView.isVisible }} task=$taskId",
            )
        }

        if (snapshot == null) {
            blockReasonSnapshot = null
            reasonSummaryView.visibility = View.GONE
            debugInfoButton.visibility = View.GONE
        } else {
            blockReasonSnapshot = snapshot
            val summary = snapshot.userFacingSummary()
            if (summary.isNullOrBlank()) {
                reasonSummaryView.visibility = View.GONE
            } else {
                reasonSummaryView.text = getString(R.string.block_reason_summary_fmt, summary)
                reasonSummaryView.visibility = View.VISIBLE
            }
            debugInfoButton.visibility = View.VISIBLE
        }
    }

    private fun bindBlockerIcon(pkg: String, websiteHost: String?) {
        val iconView = findViewById<ImageView>(R.id.blocker_app_icon) ?: return
        val surfaceColor = ContextCompat.getColor(this, R.color.foqos_surface)
        val reqToken = ++iconRequestToken

        if (!websiteHost.isNullOrBlank()) {
            val cached = WebsiteIconCache.getCached(this, websiteHost)
            if (cached != null) {
                iconView.setImageDrawable(BlockerAdaptiveIcon.forWebsiteDrawable(this, cached, surfaceColor))
            } else {
                iconView.setImageDrawable(BlockerAdaptiveIcon.forWebsiteMonogram(this, websiteHost))
                WebsiteIconCache.load(this, websiteHost) { loaded ->
                    if (isFinishing || isDestroyed || iconRequestToken != reqToken) return@load
                    iconView.setImageDrawable(BlockerAdaptiveIcon.forWebsiteDrawable(this, loaded, surfaceColor))
                }
            }
            return
        }

        val rawAppIcon = pkg.takeIf { it.isNotBlank() }
            ?.let { runCatching { packageManager.getApplicationIcon(it) }.getOrNull() }
            ?: ContextCompat.getDrawable(this, R.drawable.app_blocking_black_24)
        iconView.setImageDrawable(
            rawAppIcon?.let { BlockerAdaptiveIcon.forAppDrawable(it, surfaceColor) }
        )
    }

    private fun showBlockReasonInfo() {
        val snapshot = blockReasonSnapshot
        if (snapshot == null) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.block_reason_info_title)
                .setMessage(R.string.block_reason_info_empty)
                .setPositiveButton(android.R.string.ok, null)
                .showAccented()
            return
        }

        fun row(labelRes: Int, value: String, emphasized: Boolean = false): LoqInInfoRow? {
            if (value.isBlank()) return null
            return LoqInInfoRow(getString(labelRes), value, emphasized)
        }

        showLoqInInfoDialog(
            title = getString(R.string.block_reason_info_title),
            rows = listOfNotNull(
                row(R.string.block_reason_field_profile, snapshot.profile),
                row(R.string.block_reason_field_rule, snapshot.rule),
                row(R.string.block_reason_field_mode, snapshot.mode),
                row(R.string.block_reason_field_source, snapshot.source),
                row(
                    R.string.block_reason_field_matched,
                    snapshot.matched.ifBlank { snapshot.label.ifBlank { snapshot.pkg } },
                ),
                row(R.string.block_reason_field_result, snapshot.result, emphasized = true),
                row(R.string.block_reason_field_details, snapshot.details),
            ),
            positiveText = getString(android.R.string.ok),
        )
    }

    private fun handleCloseAction() {
        val pkg = intent?.getStringExtra(EXTRA_PKG).orEmpty()
        val postAckBackCount = intent?.getIntExtra(EXTRA_POST_ACK_BACK_COUNT, 0) ?: 0
        val postAckYoutubeHome = intent?.getBooleanExtra(EXTRA_POST_ACK_YOUTUBE_HOME, false) ?: false
        val postAckYoutubeClose = intent?.getBooleanExtra(EXTRA_POST_ACK_YOUTUBE_CLOSE, false) ?: false
        val postAckYoutubeCleanupShorts = intent?.getBooleanExtra(EXTRA_POST_ACK_YOUTUBE_CLEANUP_SHORTS, false) ?: false
        val postAckYoutubeCleanupMini = intent?.getBooleanExtra(EXTRA_POST_ACK_YOUTUBE_CLEANUP_MINI, true) ?: true
        val returnToPackageOnClose = intent?.getBooleanExtra(EXTRA_RETURN_TO_PACKAGE_ON_CLOSE, false) ?: false

        // YouTube surfaces should keep the popup visible first, then return only the YouTube task to its Home tab.
        // Do not send the user to the phone launcher here; that feels like YouTube was closed instead of blocked.
        if (isYouTubePackage(pkg) && (postAckYoutubeHome || postAckYoutubeClose || postAckYoutubeCleanupShorts)) {
            pauseActiveMediaPlayback()
            queuePendingYouTubeHomeRedirect(pkg, postAckYoutubeCleanupShorts, postAckYoutubeCleanupMini)
            if (postAckYoutubeHome) {
                // Let the AccessibilityService redirect the currently visible YouTube task.
                // Launching YouTube from here can restore the last Shorts task on some builds.
            } else {
                bringPackageToFront(this, pkg)
            }
            BlockingRuntime.ensureRunning(this)
            finishWithoutAnimation()
            return
        }

        // For surface-block popups we prefer revealing the previously running app task again.
        // Re-launching the package from here can behave like a cold start on some OEMs and feel like the app was closed.
        if (returnToPackageOnClose && postAckBackCount <= 0) {
            BlockingRuntime.ensureRunning(this)
            finishWithoutAnimation()
            return
        }

        // When a controlled back navigation is queued we still need to bring the app task to the foreground first so Accessibility can consume the pending navigation against the correct package.
        if (pkg.isNotBlank() && postAckBackCount > 0) {
            bringPackageToFront(this, pkg)
            queuePendingBackNavigation(pkg, postAckBackCount)
            BlockingRuntime.ensureRunning(this)
            finishWithoutAnimation()
            return
        }

        sendHome(this)
        BlockingRuntime.ensureRunning(this)
        finishWithoutAnimation()
    }

    private fun finishWithoutAnimation() {
        suppressCloseActivityTransition()
        suppressLegacyPendingTransition()
        finish()
        suppressCloseActivityTransition()
        suppressLegacyPendingTransition()
    }

    private fun suppressOpenActivityTransition() {
        suppressActivityTransitionCompat(OVERRIDE_TRANSITION_OPEN)
    }

    private fun suppressCloseActivityTransition() {
        suppressActivityTransitionCompat(OVERRIDE_TRANSITION_CLOSE)
    }

    private fun suppressActivityTransitionCompat(transitionType: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                Activity::class.java
                    .getMethod(
                        "overrideActivityTransition",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    )
                    .invoke(this, transitionType, 0, 0)
            }
        }
    }

    private fun suppressLegacyPendingTransition() {
        runCatching {
            Activity::class.java
                .getMethod(
                    "overridePendingTransition",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                .invoke(this, 0, 0)
        }
    }

    private fun pauseActiveMediaPlayback() {
        val audio = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)
        runCatching { audio.dispatchMediaKeyEvent(down) }
        runCatching { audio.dispatchMediaKeyEvent(up) }
    }

    private fun applySystemBarInsets() {
        if (FrameworkApi34Compat.needsWindowInsetsCrashShield()) {
            FrameworkApi34Compat.applyWindowInsetsWorkaround(this)
            return
        }
        val root = findViewById<View>(R.id.blocker_root)
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(
                left = initialLeft + bars.left,
                top = initialTop + bars.top,
                right = initialRight + bars.right,
                bottom = initialBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun resolveThemeColor(attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) {
            tv.data
        } else fallback
    }

    private fun isColorLight(color: Int): Boolean {
        // Simple luminance check; good enough for choosing dark/light system bar icons
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        val luminance = (0.299 * r + 0.587 * g + 0.114 * b)
        return luminance >= 186
    }

    companion object {
        private const val BLOB_ICON_FOLLOW_RATIO = 0.5f
        private const val EXTRA_PKG = "pkg"
        private const val EXTRA_BRING_TO_FRONT = "bring_to_front"
        private const val EXTRA_LABEL = "label"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_MESSAGE = "message"
        private const val EXTRA_POST_ACK_BACK_COUNT = "post_ack_back_count"
        private const val EXTRA_POST_ACK_YOUTUBE_HOME = "post_ack_youtube_home"
        private const val EXTRA_POST_ACK_YOUTUBE_CLOSE = "post_ack_youtube_close"
        private const val EXTRA_POST_ACK_YOUTUBE_CLEANUP_SHORTS = "post_ack_youtube_cleanup_shorts"
        private const val EXTRA_POST_ACK_YOUTUBE_CLEANUP_MINI = "post_ack_youtube_cleanup_mini"
        private const val EXTRA_RETURN_TO_PACKAGE_ON_CLOSE = "return_to_package_on_close"
        private const val EXTRA_WEBSITE_HOST = "website_host"

        //Used by [AppWatcherService] to re-show the blocker if the user swipes it away from recents.
        @Volatile
        var isVisible: Boolean = false
            private set

        @Volatile
        var visiblePkg: String? = null
            private set

        @Volatile
        private var hasWindowFocusNow: Boolean = false

        @Volatile
        private var lastResumedAtRealtime: Long = 0L

        @Volatile
        private var lastFocusedAtRealtime: Long = 0L

        @Volatile
        private var lastPausedAtRealtime: Long = 0L

        private const val OVERRIDE_TRANSITION_OPEN = 0
        private const val OVERRIDE_TRANSITION_CLOSE = 1

        private const val VISIBLE_TTL_MS = 2_500L

        @Volatile
        private var currentActivityRef: WeakReference<BlockerActivity>? = null

        /** The block screen exists but another window (e.g. the browser) covers it. */
        fun isAliveButHidden(): Boolean {
            val activity = currentActivityRef?.get() ?: return false
            return !activity.isFinishing && !activity.isDestroyed && !isVisible
        }

        /**
         * Brings an existing, covered block screen back in front without re-rendering it.
         * Used after website blocks, where the browser's safe-page redirect can land on top.
         */
        fun bringToFront(context: Context) {
            if (!isAliveButHidden()) return
            context.startActivity(
                Intent(context, BlockerActivity::class.java)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                    .putExtra(EXTRA_BRING_TO_FRONT, true)
            )
        }

        fun clearVisibilityState(reason: String = "cleared") {
            isVisible = false
            visiblePkg = null
            hasWindowFocusNow = false
            lastResumedAtRealtime = 0L
            lastFocusedAtRealtime = 0L
            lastPausedAtRealtime = SystemClock.elapsedRealtime()
            pendingBackNavigation = null

            currentActivityRef?.get()?.let { activity ->
                if (!activity.isFinishing) {
                    activity.runOnUiThread {
                        if (!activity.isFinishing) activity.finish()
                    }
                }
            }
        }

        fun isRecentlyResumedFor(pkg: String, ttlMs: Long = VISIBLE_TTL_MS): Boolean {
            if (pkg.isBlank()) {
                return false
            }
            val visibleForSamePackage = visiblePkg == pkg
            if (!isVisible || !visibleForSamePackage) {
                return false
            }
            val age = SystemClock.elapsedRealtime() - lastResumedAtRealtime
            return age in 0..ttlMs
        }

        fun isRecentlyFocusedFor(pkg: String, ttlMs: Long = VISIBLE_TTL_MS): Boolean {
            if (pkg.isBlank()) {
                return false
            }
            val visibleForSamePackage = visiblePkg == pkg
            if (!isVisible || !hasWindowFocusNow || !visibleForSamePackage) {
                return false
            }
            val age = SystemClock.elapsedRealtime() - lastFocusedAtRealtime
            return age in 0..ttlMs
        }

        fun debugVisibilityState(pkg: String): String {
            val now = SystemClock.elapsedRealtime()
            return "target=$pkg visible=$isVisible visiblePkg=${visiblePkg ?: "-"} focus=$hasWindowFocusNow resumedAgeMs=${ageOrMissing(now, lastResumedAtRealtime)} focusAgeMs=${ageOrMissing(now, lastFocusedAtRealtime)} pausedAgeMs=${ageOrMissing(now, lastPausedAtRealtime)}"
        }

        private fun ageOrMissing(now: Long, value: Long): String {
            if (value <= 0L) {
                return "-"
            }
            return (now - value).coerceAtLeast(0L).toString()
        }

        fun showDetailed(
            context: Context,
            pkg: String,
            label: String?,
            title: String?,
            message: String?,
            postAcknowledgeBackCount: Int = 0,
            returnToPackageOnClose: Boolean = false,
            postAcknowledgeYouTubeHome: Boolean = false,
            postAcknowledgeYouTubeClose: Boolean = false,
            postAcknowledgeYouTubeCleanupShorts: Boolean = false,
            postAcknowledgeYouTubeCleanupMini: Boolean = true,
            websiteHost: String? = null
        ) {
            if (!SwitchModeStore.isEnabled(context)) {
                clearVisibilityState("show_detailed_skipped_disabled")
                return
            }
            val i = Intent(context, BlockerActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_PKG, pkg)
                if (!label.isNullOrEmpty()) putExtra(EXTRA_LABEL, label)
                if (!title.isNullOrEmpty()) putExtra(EXTRA_TITLE, title)
                if (!message.isNullOrEmpty()) putExtra(EXTRA_MESSAGE, message)
                if (!websiteHost.isNullOrBlank()) putExtra(EXTRA_WEBSITE_HOST, websiteHost)
                if (postAcknowledgeBackCount > 0) {
                    putExtra(EXTRA_POST_ACK_BACK_COUNT, postAcknowledgeBackCount)
                }
                if (returnToPackageOnClose) {
                    putExtra(EXTRA_RETURN_TO_PACKAGE_ON_CLOSE, true)
                }
                if (postAcknowledgeYouTubeHome) {
                    putExtra(EXTRA_POST_ACK_YOUTUBE_HOME, true)
                }
                if (postAcknowledgeYouTubeClose) {
                    putExtra(EXTRA_POST_ACK_YOUTUBE_CLOSE, true)
                }
                if (postAcknowledgeYouTubeCleanupShorts) {
                    putExtra(EXTRA_POST_ACK_YOUTUBE_CLEANUP_SHORTS, true)
                }
                if (!postAcknowledgeYouTubeCleanupMini) {
                    putExtra(EXTRA_POST_ACK_YOUTUBE_CLEANUP_MINI, false)
                }
            }
            context.startActivity(i)
        }

        fun show(context: Context, pkg: String, label: String?) {
            if (!SwitchModeStore.isEnabled(context)) {
                clearVisibilityState("show_skipped_disabled")
                return
            }
            val i = Intent(context, BlockerActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_PKG, pkg)
                if (!label.isNullOrEmpty()) putExtra(EXTRA_LABEL, label)
            }
            context.startActivity(i)
        }

        private fun bringPackageToFront(context: Context, pkg: String) {
            runCatching {
                PackageLaunchIntentCompat.getLaunchIntent(context, pkg)?.apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                }?.let { context.startActivity(it) }
            }
        }

        private data class PendingBackNavigation(
            val pkg: String,
            val backCount: Int,
            val createdAt: Long
        )

        private data class PendingYouTubeHomeRedirect(
            val pkg: String,
            val cleanupShorts: Boolean,
            val cleanupMiniPlayer: Boolean,
            val createdAt: Long
        )

        @Volatile
        private var pendingBackNavigation: PendingBackNavigation? = null

        @Volatile
        private var pendingYouTubeHomeRedirect: PendingYouTubeHomeRedirect? = null

        private const val PENDING_NAV_TTL_MS = 8_000L

        @Synchronized
        fun queuePendingBackNavigation(pkg: String, backCount: Int) {
            if (pkg.isBlank() || backCount <= 0) {
                return
            }
            pendingBackNavigation = PendingBackNavigation(pkg = pkg, backCount = backCount, createdAt = System.currentTimeMillis())
        }

        @Synchronized
        fun consumePendingBackNavigationFor(pkg: String): Int {
            val pending = pendingBackNavigation ?: return 0
            val now = System.currentTimeMillis()
            if ((now - pending.createdAt) > PENDING_NAV_TTL_MS) {
                pendingBackNavigation = null
                return 0
            }
            if (pending.pkg != pkg) {
                return 0
            }
            pendingBackNavigation = null
            return pending.backCount.coerceAtLeast(0)
        }

        val YOUTUBE_PACKAGES = setOf(
            "com.google.android.youtube",
            "app.revanced.android.youtube",
            "app.morphe.android.youtube"
        )

        fun isYouTubePackage(pkg: String?): Boolean =
            pkg != null && pkg.lowercase(java.util.Locale.getDefault()) in YOUTUBE_PACKAGES

        @Synchronized
        fun queuePendingYouTubeHomeRedirect(
            pkg: String,
            cleanupShorts: Boolean = false,
            cleanupMiniPlayer: Boolean = true
        ) {
            if (!isYouTubePackage(pkg)) {
                return
            }
            pendingYouTubeHomeRedirect = PendingYouTubeHomeRedirect(
                pkg = pkg,
                cleanupShorts = cleanupShorts,
                cleanupMiniPlayer = cleanupMiniPlayer,
                createdAt = System.currentTimeMillis()
            )
        }

        @Synchronized
        fun consumePendingYouTubeHomeRedirectFlagsFor(pkg: String): Int {
            val pending = pendingYouTubeHomeRedirect ?: return 0
            val now = System.currentTimeMillis()
            if ((now - pending.createdAt) > PENDING_NAV_TTL_MS) {
                pendingYouTubeHomeRedirect = null
                return 0
            }
            if (pending.pkg != pkg) {
                return 0
            }
            pendingYouTubeHomeRedirect = null
            return FLAG_YOUTUBE_HOME_REDIRECT or
                (if (pending.cleanupShorts) FLAG_YOUTUBE_CLEANUP_SHORTS else 0) or
                (if (pending.cleanupMiniPlayer) FLAG_YOUTUBE_CLEANUP_MINI else 0)
        }

        const val FLAG_YOUTUBE_HOME_REDIRECT = 1
        const val FLAG_YOUTUBE_CLEANUP_SHORTS = 2
        const val FLAG_YOUTUBE_CLEANUP_MINI = 4

        fun sendHome(context: Context) {
            val home = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            }

            try {
                context.startActivity(home)
            } catch (_: SecurityException) {
                // Some OEMs can resolve ACTION_MAIN/CATEGORY_HOME to protected setup/update wrappers (for example Samsung FOTA setup wizard).
                // In that case, moving the current task back is safer than crashing the blocker UI.
                (context as? Activity)?.moveTaskToBack(true)
            } catch (_: RuntimeException) {
                // Best-effort fallback for broken/locked launcher resolution paths.
                (context as? Activity)?.moveTaskToBack(true)
            }
        }
    }
}
