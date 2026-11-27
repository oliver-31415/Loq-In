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

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import com.oliver.loqin.feature.websites.WebsiteIconCache

/**
 * Pure JVM analysis + Android [AdaptiveIconDrawable] wrapping for the block screen icon.
 *
 * Wrapping non-adaptive app icons and website favicons inside a real [AdaptiveIconDrawable]
 * ensures the block screen always honors the device's system adaptive icon shape (circle,
 * squircle, rounded square, etc.) without double-framing modern adaptive app icons.
 */
object BlockerAdaptiveIcon {

    // Android's AdaptiveIconDrawable reveals the inner 72dp of a 108dp canvas (18dp = 16.67% bleed per side).
    const val ADAPTIVE_MASK_INSET = 18f / 108f
    const val ADAPTIVE_SAFE_ZONE_INSET = 0.26f

    private const val LIGHT_BACKING = 0xFFFFFFFF.toInt()
    private const val DARK_BACKING = 0xFF1F2229.toInt()

    data class PixelAnalysis(
        val hasTransparency: Boolean,
        val averageOpaqueLuminance: Float,
        val dominantEdgeColor: Int?,
    ) {
        fun recommendedInsetFraction(): Float =
            if (hasTransparency) ADAPTIVE_SAFE_ZONE_INSET else ADAPTIVE_MASK_INSET

        fun recommendedBackingColor(surfaceColor: Int): Int {
            if (!hasTransparency && dominantEdgeColor != null) {
                return dominantEdgeColor
            }
            if (hasTransparency) {
                if (averageOpaqueLuminance < 0.32f) return LIGHT_BACKING
                if (averageOpaqueLuminance > 0.78f) return DARK_BACKING
            }
            return surfaceColor
        }
    }

    /**
     * Resolves the blocked website host from the explicit intent extra first, falling back to
     * [snapshotMatched] when the recent block reason snapshot was recorded for a website block.
     */
    fun resolveWebsiteHost(
        extraWebsiteHost: String?,
        snapshotSource: String?,
        websiteSourceLabel: String,
        snapshotMatched: String?,
    ): String? {
        extractHost(extraWebsiteHost)?.let { return it }
        if (!snapshotSource.isNullOrBlank() && snapshotSource == websiteSourceLabel) {
            extractHost(snapshotMatched)?.let { return it }
        }
        return null
    }

    /** Extracts a clean lowercase host from a bare host, host/path, or full URL. */
    fun extractHost(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
            .lowercase()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore(':')
            .removePrefix("www.")
            .trimEnd('.')
        return cleaned.takeIf { it.isNotBlank() && '.' in it }
    }

    /**
     * Analyzes ARGB pixel data (pure JVM, no Android APIs) to decide whether a favicon is
     * opaque full-bleed or shaped/transparent and what adaptive backing color gives crisp contrast.
     */
    fun analyzePixels(pixels: IntArray, width: Int, height: Int): PixelAnalysis {
        if (pixels.isEmpty() || width <= 0 || height <= 0) {
            return PixelAnalysis(hasTransparency = true, averageOpaqueLuminance = 0.5f, dominantEdgeColor = null)
        }
        var totalSampled = 0
        var transparentCount = 0
        var borderSampled = 0
        var borderTransparent = 0
        var opaqueCount = 0
        var luminanceSum = 0.0
        val edgeColorBuckets = HashMap<Int, Int>()

        val stepX = (width / 24).coerceAtLeast(1)
        val stepY = (height / 24).coerceAtLeast(1)

        var y = 0
        while (y < height) {
            val isBorderY = y == 0 || y >= height - stepY
            var x = 0
            while (x < width) {
                val isBorder = isBorderY || x == 0 || x >= width - stepX
                val argb = pixels[y * width + x]
                val a = (argb ushr 24) and 0xFF
                totalSampled++
                if (isBorder) borderSampled++

                if (a < 220) {
                    transparentCount++
                    if (isBorder) borderTransparent++
                } else {
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    opaqueCount++
                    luminanceSum += (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
                    if (isBorder) {
                        // Bucket RGB to 4-bit precision to absorb minor antialiasing differences.
                        val bucket = (0xFF shl 24) or ((r and 0xF0) shl 16) or ((g and 0xF0) shl 8) or (b and 0xF0)
                        edgeColorBuckets[bucket] = (edgeColorBuckets[bucket] ?: 0) + 1
                    }
                }
                x += stepX
            }
            y += stepY
        }

        val borderTransparentRatio = if (borderSampled > 0) borderTransparent.toFloat() / borderSampled else 0f
        val overallTransparentRatio = if (totalSampled > 0) transparentCount.toFloat() / totalSampled else 0f
        val hasTransparency = borderTransparentRatio > 0.12f || overallTransparentRatio > 0.08f
        val avgLum = if (opaqueCount > 0) (luminanceSum / opaqueCount).toFloat() else 0.5f
        val dominantEdge = edgeColorBuckets.maxByOrNull { it.value }?.let { (bucket, count) ->
            val opaqueBorders = (borderSampled - borderTransparent).coerceAtLeast(1)
            if (count.toFloat() / opaqueBorders >= 0.45f) bucket else null
        }

        return PixelAnalysis(
            hasTransparency = hasTransparency,
            averageOpaqueLuminance = avgLum,
            dominantEdgeColor = dominantEdge,
        )
    }

    /** Wraps an app icon so legacy icons match the system adaptive mask without double-framing adaptive ones. */
    fun forAppDrawable(drawable: Drawable, surfaceColor: Int): Drawable {
        if (drawable is AdaptiveIconDrawable) return drawable
        return AdaptiveIconDrawable(
            ColorDrawable(surfaceColor),
            InsetDrawable(drawable, ADAPTIVE_SAFE_ZONE_INSET),
        )
    }

    /** Wraps a cached/fetched website icon in the system adaptive mask with contrast-safe backing. */
    fun forWebsiteDrawable(context: Context, drawable: Drawable, surfaceColor: Int): Drawable {
        if (drawable is AdaptiveIconDrawable) return drawable
        if (drawable is WebsiteIconCache.MonogramDrawable) {
            return forWebsiteMonogram(context, drawable.host)
        }
        val bitmap = (drawable as? BitmapDrawable)?.bitmap
            ?: return AdaptiveIconDrawable(
                ColorDrawable(surfaceColor),
                InsetDrawable(drawable, ADAPTIVE_SAFE_ZONE_INSET),
            )
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val analysis = analyzePixels(pixels, w, h)
        val backing = analysis.recommendedBackingColor(surfaceColor)
        val inset = analysis.recommendedInsetFraction()
        return AdaptiveIconDrawable(
            ColorDrawable(backing),
            InsetDrawable(drawable, inset),
        )
    }

    /** Native full-bleed adaptive monogram icon used instantly while a favicon is loading or offline. */
    fun forWebsiteMonogram(context: Context, host: String): Drawable {
        val size = 216
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val clean = extractHost(host) ?: host.trim()
        val letter = clean.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            // Sized for the 66/108 adaptive safe zone so the letter sits comfortably inside any mask.
            textSize = size * 0.34f
        }
        val baseline = size / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(letter, size / 2f, baseline, textPaint)
        return AdaptiveIconDrawable(
            ColorDrawable(WebsiteIconCache.monogramColor(clean.ifBlank { host })),
            BitmapDrawable(context.resources, bitmap),
        )
    }
}
