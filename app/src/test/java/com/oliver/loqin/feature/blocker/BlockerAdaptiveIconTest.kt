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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockerAdaptiveIconTest {

    @Test
    fun `extractHost normalizes urls, paths, ports and www prefix`() {
        assertEquals("en.m.wikipedia.org", BlockerAdaptiveIcon.extractHost("https://en.m.wikipedia.org/wiki/Focus"))
        assertEquals("reddit.com", BlockerAdaptiveIcon.extractHost("WWW.REDDIT.COM/r/android?sort=top"))
        assertEquals("example.com", BlockerAdaptiveIcon.extractHost("http://example.com:8080/page#top"))
        assertNull(BlockerAdaptiveIcon.extractHost(""))
        assertNull(BlockerAdaptiveIcon.extractHost("localhost"))
    }

    @Test
    fun `resolveWebsiteHost prefers explicit extra and falls back to website snapshot`() {
        assertEquals(
            "wikipedia.org",
            BlockerAdaptiveIcon.resolveWebsiteHost(
                extraWebsiteHost = "www.wikipedia.org",
                snapshotSource = "Website rule",
                websiteSourceLabel = "Website rule",
                snapshotMatched = "reddit.com",
            ),
        )
        assertEquals(
            "reddit.com",
            BlockerAdaptiveIcon.resolveWebsiteHost(
                extraWebsiteHost = null,
                snapshotSource = "Website rule",
                websiteSourceLabel = "Website rule",
                snapshotMatched = "reddit.com/r/all",
            ),
        )
        assertNull(
            BlockerAdaptiveIcon.resolveWebsiteHost(
                extraWebsiteHost = null,
                snapshotSource = "In-app rule",
                websiteSourceLabel = "Website rule",
                snapshotMatched = "YouTube Shorts",
            ),
        )
    }

    @Test
    fun `opaque full-bleed favicon uses mask inset and edge color backing`() {
        val size = 24
        val brandRed = 0xFFE02020.toInt()
        val pixels = IntArray(size * size) { brandRed }
        // White center play symbol
        for (y in 8 until 16) {
            for (x in 8 until 16) {
                pixels[y * size + x] = 0xFFFFFFFF.toInt()
            }
        }

        val analysis = BlockerAdaptiveIcon.analyzePixels(pixels, size, size)
        assertFalse(analysis.hasTransparency)
        assertEquals(BlockerAdaptiveIcon.ADAPTIVE_MASK_INSET, analysis.recommendedInsetFraction(), 0.001f)
        assertEquals(0xFFE02020.toInt(), analysis.recommendedBackingColor(0xFF121212.toInt()))
    }

    @Test
    fun `transparent dark favicon gets light backing for dark mode contrast`() {
        val size = 24
        val pixels = IntArray(size * size) { 0x00000000 }
        // Dark 'W' glyph in center
        for (y in 6 until 18) {
            for (x in 6 until 18) {
                pixels[y * size + x] = 0xFF111111.toInt()
            }
        }

        val analysis = BlockerAdaptiveIcon.analyzePixels(pixels, size, size)
        assertTrue(analysis.hasTransparency)
        assertEquals(BlockerAdaptiveIcon.ADAPTIVE_SAFE_ZONE_INSET, analysis.recommendedInsetFraction(), 0.001f)
        assertEquals(0xFFFFFFFF.toInt(), analysis.recommendedBackingColor(0xFF181818.toInt()))
    }

    @Test
    fun `transparent white favicon gets dark backing for light mode contrast`() {
        val size = 24
        val pixels = IntArray(size * size) { 0x00000000 }
        for (y in 6 until 18) {
            for (x in 6 until 18) {
                pixels[y * size + x] = 0xFFF8F8F8.toInt()
            }
        }

        val analysis = BlockerAdaptiveIcon.analyzePixels(pixels, size, size)
        assertTrue(analysis.hasTransparency)
        assertEquals(0xFF1F2229.toInt(), analysis.recommendedBackingColor(0xFFFFFFFF.toInt()))
    }

    @Test
    fun `transparent mid-tone favicon keeps theme surface backing`() {
        val size = 24
        val pixels = IntArray(size * size) { 0x00000000 }
        for (y in 6 until 18) {
            for (x in 6 until 18) {
                pixels[y * size + x] = 0xFF4C8BF5.toInt()
            }
        }

        val surface = 0xFFF3F4F6.toInt()
        val analysis = BlockerAdaptiveIcon.analyzePixels(pixels, size, size)
        assertTrue(analysis.hasTransparency)
        assertEquals(surface, analysis.recommendedBackingColor(surface))
    }
}
