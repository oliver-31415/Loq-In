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

internal fun isFirefoxFamily(pkg: String): Boolean =
    pkg.startsWith("org.mozilla.") || pkg == "net.waterfox.android.release"

internal fun isBraveFamily(pkg: String): Boolean =
    pkg == "com.brave.browser" ||
        pkg == "com.brave.browser_beta" ||
        pkg == "com.brave.browser_nightly"

internal fun supportsWebsiteRulesPackage(pkg: String): Boolean =
    isBrowserPackage(pkg)

internal fun isBrowserPackage(pkg: String): Boolean {
    return pkg == "com.android.chrome" ||
        isBraveFamily(pkg) ||
        pkg == "com.microsoft.emmx" ||
        pkg == "com.opera.browser" ||
        pkg == "com.opera.browser.beta" ||
        pkg == "com.opera.mini.native" ||
        pkg == "com.sec.android.app.sbrowser" ||
        pkg == "com.sec.android.app.sbrowser.beta" ||
        pkg == "org.mozilla.firefox" ||
        pkg == "org.mozilla.firefox_beta" ||
        pkg == "org.mozilla.fennec_fdroid" ||
        pkg == "org.mozilla.focus" ||
        pkg == "org.mozilla.fenix" ||
        pkg == "net.waterfox.android.release" ||
        pkg == "com.kiwibrowser.browser" ||
        pkg == "com.vivaldi.browser" ||
        pkg == "com.duckduckgo.mobile.android" ||
        pkg == "com.ecosia.android" ||
        pkg == "com.google.android.apps.chrome" ||
        pkg == "com.chrome.beta" ||
        pkg == "com.chrome.dev"
}

internal fun browserUrlViewIds(pkg: String): List<String> {
    return when (pkg) {
        "com.android.chrome" ->
            listOf(
                "com.android.chrome:id/url_bar"
            )

        "com.brave.browser", "com.brave.browser_beta", "com.brave.browser_nightly" ->
            listOf(
                "$pkg:id/url_bar",
                "$pkg:id/search_box_text",
                "$pkg:id/search_box",
                "$pkg:id/omnibox",
                "$pkg:id/location_bar",
                "$pkg:id/address_bar",
                "com.brave.browser:id/url_bar",
                "com.android.chrome:id/url_bar"
            )

        "com.microsoft.emmx" ->
            listOf(
                "com.microsoft.emmx:id/url_bar",
                "com.android.chrome:id/url_bar"
            )

        "com.opera.browser", "com.opera.browser.beta", "com.opera.mini.native" ->
            listOf(
                "com.opera.browser:id/url_field",
                "com.opera.browser:id/url_bar",
                "com.opera.browser:id/address_bar"
            )

        "com.sec.android.app.sbrowser", "com.sec.android.app.sbrowser.beta" ->
            listOf(
                "com.sec.android.app.sbrowser:id/location_bar_edit_text",
                "com.sec.android.app.sbrowser:id/location_bar"
            )

        "org.mozilla.firefox" -> listOf(
            "org.mozilla.firefox:id/mozac_browser_toolbar_origin_view",
            "org.mozilla.firefox:id/mozac_browser_toolbar_display_url_view",
            "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
            FIREFOX_COMPOSE_URL_VIEW_ID
        )

        "org.mozilla.firefox_beta" ->
            listOf(
                "org.mozilla.firefox_beta:id/mozac_browser_toolbar_origin_view",
                "org.mozilla.firefox_beta:id/mozac_browser_toolbar_display_url_view",
                "org.mozilla.firefox_beta:id/mozac_browser_toolbar_url_view"
            )

        "org.mozilla.fennec_fdroid" ->
            listOf(
                "org.mozilla.fennec_fdroid:id/mozac_browser_toolbar_origin_view",
                "org.mozilla.fennec_fdroid:id/mozac_browser_toolbar_display_url_view",
                "org.mozilla.fennec_fdroid:id/mozac_browser_toolbar_url_view"
            )

        "org.mozilla.focus" ->
            listOf(
                "org.mozilla.focus:id/urlInputView"
            )

        "org.mozilla.fenix" ->
            listOf(
                "org.mozilla.fenix:id/mozac_browser_toolbar_origin_view",
                "org.mozilla.fenix:id/mozac_browser_toolbar_display_url_view",
                "org.mozilla.fenix:id/mozac_browser_toolbar_url_view"
            )

        "net.waterfox.android.release" ->
            listOf(
                "net.waterfox.android.release:id/mozac_browser_toolbar_origin_view",
                "net.waterfox.android.release:id/mozac_browser_toolbar_display_url_view",
                "net.waterfox.android.release:id/mozac_browser_toolbar_url_view"
            )

        "com.kiwibrowser.browser" ->
            listOf(
                "com.kiwibrowser.browser:id/url_bar",
                "com.android.chrome:id/url_bar"
            )

        "com.vivaldi.browser" ->
            listOf(
                "com.vivaldi.browser:id/url_bar",
                "com.android.chrome:id/url_bar"
            )

        "com.duckduckgo.mobile.android" ->
            listOf(
                "com.duckduckgo.mobile.android:id/omnibarTextInput"
            )

        "com.ecosia.android" ->
            listOf(
                "com.ecosia.android:id/url_bar",
                "com.ecosia.android:id/search_box_text",
                "com.ecosia.android:id/search_box",
                "com.ecosia.android:id/omnibox",
                "com.ecosia.android:id/location_bar",
                "com.ecosia.android:id/address_bar",
                "com.android.chrome:id/url_bar"
            )

        "com.google.android.apps.chrome" ->
            listOf(
                "com.android.chrome:id/url_bar"
            )

        "com.chrome.beta" ->
            listOf(
                "com.chrome.beta:id/url_bar",
                "com.android.chrome:id/url_bar"
            )

        "com.chrome.dev" ->
            listOf(
                "com.chrome.dev:id/url_bar",
                "com.android.chrome:id/url_bar"
            )

        else -> emptyList()
    }
}

internal fun firefoxEditingViewIds(pkg: String): List<String> {
    val legacy = when (pkg) {
        "org.mozilla.firefox" -> listOf("org.mozilla.firefox:id/mozac_browser_toolbar_edit_url_view")
        "org.mozilla.firefox_beta" -> listOf("org.mozilla.firefox_beta:id/mozac_browser_toolbar_edit_url_view")
        "org.mozilla.fennec_fdroid" -> listOf("org.mozilla.fennec_fdroid:id/mozac_browser_toolbar_edit_url_view")
        "org.mozilla.fenix" -> listOf("org.mozilla.fenix:id/mozac_browser_toolbar_edit_url_view")
        "org.mozilla.focus" -> listOf("org.mozilla.focus:id/urlInputView")
        "net.waterfox.android.release" -> listOf("net.waterfox.android.release:id/mozac_browser_toolbar_edit_url_view")
        else -> emptyList()
    }
    if (legacy.isEmpty()) return legacy
    // Firefox 155+ moved the toolbar to Compose. The edit state exposes a focused
    // ADDRESSBAR_SEARCH_BOX EditText and an ADDRESSBAR_EDIT_MODE container; those test tags may be
    // reported as bare resource ids (no package prefix), so they are also matched by name.
    return legacy + FIREFOX_COMPOSE_EDITING_VIEW_IDS
}

/**
 * Firefox 155+ Compose toolbar test tags. They can be exposed as bare resource ids (no package
 * prefix), so view-id lookups may need a traversal that compares the resource-id name; the
 * exact-case strings are tried through findAccessibilityNodeInfosByViewId first.
 */
internal const val FIREFOX_COMPOSE_URL_VIEW_ID = "ADDRESSBAR_URL_BOX"

internal val FIREFOX_COMPOSE_EDITING_VIEW_IDS = listOf("ADDRESSBAR_SEARCH_BOX", "ADDRESSBAR_EDIT_MODE")

internal val FIREFOX_COMPOSE_EDITING_TAGS = listOf("addressbar_search_box", "addressbar_edit_mode")

internal val FIREFOX_COMPOSE_URL_TAGS = listOf("addressbar_url_box")

internal const val FIREFOX_INTENT_RECEIVER_ACTIVITY = "org.mozilla.fenix.IntentReceiverActivity"

internal const val FIREFOX_FOCUS_INTENT_RECEIVER_ACTIVITY =
    "org.mozilla.focus.activity.IntentReceiverActivity"

internal data class BrowserSafeRedirectTarget(
    val uri: String,
    val componentClassName: String? = null,
)

internal data class WebsiteBlockActionPlan(
    val backCount: Int,
    val deferNavigationUntilAcknowledge: Boolean,
    val returnToPackageOnClose: Boolean,
    val prePopupPhoneHome: Boolean,
)

/**
 * Ordered safe-page redirect intents for a browser package.
 *
 * Chromium-based browsers declare an `<intent-filter>` for the `about:` scheme and handle an
 * implicit `ACTION_VIEW about:blank` directly. Firefox/Fenix does not declare an `about:` filter,
 * so implicit `about:blank` fails with `ActivityNotFoundException`; targeting its exported
 * `IntentReceiverActivity` explicitly routes `about:blank` through `TabIntentProcessor`
 * (`selectOrAddTab`), switching the active tab to a reusable blank tab on the first block.
 * Channel Home deep links (`fenix://home`, etc.) are kept as a fallback in case a fork or future
 * build stops accepting explicit `IntentReceiverActivity` `about:blank` intents (and tried first
 * when [preferFallback] is set on a follow-up retry).
 */
internal fun browserSafeRedirectTargets(
    pkg: String,
    preferFallback: Boolean = false,
): List<BrowserSafeRedirectTarget> {
    val implicit = listOf(
        BrowserSafeRedirectTarget("about:blank"),
        BrowserSafeRedirectTarget("about:home"),
    )
    if (!isFirefoxFamily(pkg)) {
        return implicit
    }
    if (pkg == "org.mozilla.focus") {
        val focusReceiver = BrowserSafeRedirectTarget(
            uri = "about:blank",
            componentClassName = FIREFOX_FOCUS_INTENT_RECEIVER_ACTIVITY,
        )
        return if (preferFallback) {
            listOf(focusReceiver) + implicit
        } else {
            implicit + focusReceiver
        }
    }

    val receiverBlank = BrowserSafeRedirectTarget(
        uri = "about:blank",
        componentClassName = FIREFOX_INTENT_RECEIVER_ACTIVITY,
    )
    val deepLinks = when (pkg) {
        "org.mozilla.firefox", "org.mozilla.fennec_fdroid" ->
            listOf(BrowserSafeRedirectTarget("fenix://home"))

        "org.mozilla.firefox_beta" ->
            listOf(BrowserSafeRedirectTarget("fenix-beta://home"))

        "org.mozilla.fenix" ->
            listOf(BrowserSafeRedirectTarget("fenix-nightly://home"))

        "net.waterfox.android.release" ->
            listOf(
                BrowserSafeRedirectTarget("fenix://home"),
                BrowserSafeRedirectTarget("waterfox://home"),
            )

        else ->
            listOf(BrowserSafeRedirectTarget("fenix://home"))
    }
    return if (preferFallback) {
        deepLinks + receiverBlank + implicit
    } else {
        implicit + receiverBlank + deepLinks
    }
}

internal fun resolveWebsiteBlockActionPlan(redirected: Boolean): WebsiteBlockActionPlan {
    return if (redirected) {
        WebsiteBlockActionPlan(
            backCount = 0,
            deferNavigationUntilAcknowledge = false,
            returnToPackageOnClose = true,
            prePopupPhoneHome = false,
        )
    } else {
        // When no safe-page redirect succeeded, attempt a single BACK while the browser is still
        // foreground (to step off the blocked page when tab history exists) before bouncing to
        // Home, and never return to the un-redirected browser on Close.
        WebsiteBlockActionPlan(
            backCount = 1,
            deferNavigationUntilAcknowledge = false,
            returnToPackageOnClose = false,
            prePopupPhoneHome = true,
        )
    }
}
