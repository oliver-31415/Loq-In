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

package com.oliver.loqin.blocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserWebsiteRedirectTest {

    @Test
    fun `non firefox browsers use only implicit about safe redirect targets`() {
        val expected = listOf(
            BrowserSafeRedirectTarget("about:blank"),
            BrowserSafeRedirectTarget("about:home"),
        )
        for (pkg in listOf(
            "com.android.chrome",
            "com.brave.browser",
            "com.sec.android.app.sbrowser",
            "com.duckduckgo.mobile.android",
        )) {
            assertEquals(expected, browserSafeRedirectTargets(pkg))
            assertEquals(expected, browserSafeRedirectTargets(pkg, preferFallback = true))
        }
    }

    @Test
    fun `firefox release includes explicit intent receiver about blank and fenix home fallback`() {
        val targets = browserSafeRedirectTargets("org.mozilla.firefox")
        assertEquals(
            listOf(
                BrowserSafeRedirectTarget("about:blank"),
                BrowserSafeRedirectTarget("about:home"),
                BrowserSafeRedirectTarget("about:blank", FIREFOX_INTENT_RECEIVER_ACTIVITY),
                BrowserSafeRedirectTarget("fenix://home"),
            ),
            targets,
        )
    }

    @Test
    fun `firefox release prefer fallback tries fenix home before intent receiver`() {
        val targets = browserSafeRedirectTargets("org.mozilla.firefox", preferFallback = true)
        assertEquals(
            listOf(
                BrowserSafeRedirectTarget("fenix://home"),
                BrowserSafeRedirectTarget("about:blank", FIREFOX_INTENT_RECEIVER_ACTIVITY),
                BrowserSafeRedirectTarget("about:blank"),
                BrowserSafeRedirectTarget("about:home"),
            ),
            targets,
        )
    }

    @Test
    fun `firefox channels map to matching home deep links`() {
        assertEquals(
            BrowserSafeRedirectTarget("fenix-beta://home"),
            browserSafeRedirectTargets("org.mozilla.firefox_beta").last(),
        )
        assertEquals(
            BrowserSafeRedirectTarget("fenix-nightly://home"),
            browserSafeRedirectTargets("org.mozilla.fenix").last(),
        )
        assertEquals(
            BrowserSafeRedirectTarget("fenix://home"),
            browserSafeRedirectTargets("org.mozilla.fennec_fdroid").last(),
        )
        assertEquals(
            listOf(
                BrowserSafeRedirectTarget("fenix://home"),
                BrowserSafeRedirectTarget("waterfox://home"),
            ),
            browserSafeRedirectTargets("net.waterfox.android.release").takeLast(2),
        )
    }

    @Test
    fun `firefox focus targets focus intent receiver`() {
        assertEquals(
            listOf(
                BrowserSafeRedirectTarget("about:blank"),
                BrowserSafeRedirectTarget("about:home"),
                BrowserSafeRedirectTarget("about:blank", FIREFOX_FOCUS_INTENT_RECEIVER_ACTIVITY),
            ),
            browserSafeRedirectTargets("org.mozilla.focus"),
        )
        assertEquals(
            BrowserSafeRedirectTarget("about:blank", FIREFOX_FOCUS_INTENT_RECEIVER_ACTIVITY),
            browserSafeRedirectTargets("org.mozilla.focus", preferFallback = true).first(),
        )
    }

    @Test
    fun `action plan returns to browser without home bounce when redirect succeeded`() {
        val plan = resolveWebsiteBlockActionPlan(redirected = true)
        assertEquals(0, plan.backCount)
        assertFalse(plan.deferNavigationUntilAcknowledge)
        assertTrue(plan.returnToPackageOnClose)
        assertFalse(plan.prePopupPhoneHome)
    }

    @Test
    fun `action plan steps back once before home bounce when redirect failed`() {
        val plan = resolveWebsiteBlockActionPlan(redirected = false)
        assertEquals(1, plan.backCount)
        assertFalse(plan.deferNavigationUntilAcknowledge)
        assertFalse(plan.returnToPackageOnClose)
        assertTrue(plan.prePopupPhoneHome)
    }

    @Test
    fun `reset after redirect clears tracked state and sets per package redirect grace`() {
        val state = BrowserWebsiteState()
        val pkg = "org.mozilla.firefox"
        val now = 10_000L

        state.confirmCurrentDomain(pkg, "example.com", now)
        state.noteCandidate("example.com", now)
        state.notePendingDomain(pkg, "example.com", now)

        state.resetAfterRedirect(pkg, now)

        assertNull(state.currentTrackedDomain(pkg, now + 10L, isFirefox = true))
        assertNull(state.currentConfirmedDomain(pkg))
        assertNull(state.currentPendingDomain(pkg, now + 10L))
        assertFalse(state.hasPendingUnconfirmedDomain(pkg))

        assertTrue(state.isRedirectingRecently(pkg, now))
        assertTrue(state.isRedirectingRecently(pkg, now + BrowserWebsiteState.REDIRECT_GRACE_MS - 1L))
        assertFalse(state.isRedirectingRecently(pkg, now + BrowserWebsiteState.REDIRECT_GRACE_MS))
        assertFalse(state.isRedirectingRecently("com.android.chrome", now))
    }
}
