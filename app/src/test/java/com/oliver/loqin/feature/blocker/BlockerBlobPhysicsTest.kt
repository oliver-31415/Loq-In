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

import com.oliver.loqin.ui.BlobSpringMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockerBlobPhysicsTest {

    // Mirrors the 220dp x 190dp blocker_blob at 3x density.
    private val widthPx = 660f
    private val heightPx = 570f
    private val avgSizePx = (widthPx + heightPx) * 0.5f

    @Test
    fun restOutlineMatchesScaledUnevenRoundedRect() {
        val w = 220f
        val h = 190f
        val hw = w * 0.5f
        val hh = h * 0.5f

        val scale = min(
            1f,
            min(
                min(w / (120f + 140f), w / (150f + 90f)),
                min(h / (96f + 100f), h / (110f + 130f)),
            ),
        )
        val tlRx = 120f * scale; val tlRy = 96f * scale
        val trRx = 140f * scale; val trRy = 110f * scale
        val brRx = 90f * scale; val brRy = 130f * scale
        val blRx = 150f * scale; val blRy = 100f * scale

        var minR = Float.MAX_VALUE
        var maxR = 0f
        for (deg in 0 until 360) {
            val theta = (deg * PI / 180.0).toFloat()
            val r = BlockerBlobPhysics.roundedRectRayRadius(theta, w, h)
            assertTrue("Radius at $deg° must be positive and finite: $r", r.isFinite() && r > 0f)
            minR = min(minR, r)
            maxR = maxOf(maxR, r)

            val x = cos(theta) * r
            val y = sin(theta) * r
            assertTrue("Point ($x, $y) outside box bounds", abs(x) <= hw + 1e-3f && abs(y) <= hh + 1e-3f)

            // Every sampled point must satisfy the exact corner ellipse equation if it falls in a
            // corner quadrant, or lie on a straight edge of the bounding box.
            val onStraightEdge = abs(abs(x) - hw) < 1e-3f || abs(abs(y) - hh) < 1e-3f
            val onCornerArc = when {
                x < -hw + tlRx && y < -hh + tlRy -> ellipseError(x, y, -hw + tlRx, -hh + tlRy, tlRx, tlRy) < 1e-3f
                x > hw - trRx && y < -hh + trRy -> ellipseError(x, y, hw - trRx, -hh + trRy, trRx, trRy) < 1e-3f
                x > hw - brRx && y > hh - brRy -> ellipseError(x, y, hw - brRx, hh - brRy, brRx, brRy) < 1e-3f
                x < -hw + blRx && y > hh - blRy -> ellipseError(x, y, -hw + blRx, hh - blRy, blRx, blRy) < 1e-3f
                else -> false
            }
            assertTrue("Point at $deg° ($x, $y) must lie on the rounded-rect boundary", onStraightEdge || onCornerArc)
        }
        // Uneven organic shape, not a circle.
        assertTrue("Expected asymmetric organic outline (min=$minR, max=$maxR)", maxR - minR > 12f)
    }

    @Test
    fun startsAtRestAndDoesNotAnimateUntilTouched() {
        val physics = BlockerBlobPhysics().apply { setSize(widthPx, heightPx) }
        assertTrue(physics.isAtRest)
        assertFalse(physics.isPressed)
        assertEquals(0f, physics.shiftX, 1e-6f)
        assertEquals(0f, physics.shiftY, 1e-6f)
        assertFalse(physics.step(1f / 60f))
        assertTrue(physics.isAtRest)
    }

    @Test
    fun dragBulgesTowardFingerAndStaysAnchoredWithinCap() {
        val physics = BlockerBlobPhysics().apply { setSize(widthPx, heightPx) }
        val restX = FloatArray(BlockerBlobPhysics.POINTS)
        val restY = FloatArray(BlockerBlobPhysics.POINTS)
        physics.writeOutline(0f, 0f, restX, restY)

        // Pull far to the right (+x) to exercise the rubber-band saturation cap.
        assertTrue(physics.touch(dxPx = 5_000f, dyPx = 0f, down = true))
        repeat(120) { physics.step(1f / 60f) }

        val pulledX = FloatArray(BlockerBlobPhysics.POINTS)
        val pulledY = FloatArray(BlockerBlobPhysics.POINTS)
        physics.writeOutline(0f, 0f, pulledX, pulledY)

        // Vertex 0 points straight right (+x); vertex N/2 points straight left (-x); N/4 is bottom (+y).
        val rightIdx = 0
        val leftIdx = BlockerBlobPhysics.POINTS / 2
        val waistIdx = BlockerBlobPhysics.POINTS / 4

        assertTrue("Pulled side should bulge outward", physics.offsetAt(rightIdx) > 0.15f)
        assertTrue("Waist perpendicular to pull should narrow slightly", physics.offsetAt(waistIdx) < -0.02f)
        assertTrue("Centre shift should lean slightly right", physics.shiftX > 0f)
        assertEquals(0f, physics.shiftY, 1e-3f)

        // Strict cap: even for an extreme 5000px drag, no outline vertex moves more than 15% of
        // the blob's size, and the body centre stays tightly anchored (< 5% of size).
        val maxVertexDisplacement = (0 until BlockerBlobPhysics.POINTS).maxOf { i ->
            hypot(pulledX[i] - restX[i], pulledY[i] - restY[i])
        }
        assertTrue(
            "Max vertex displacement $maxVertexDisplacement should be capped under 15% of size (${avgSizePx * 0.15f})",
            maxVertexDisplacement <= avgSizePx * 0.15f,
        )
        assertTrue(
            "Pulled edge should noticeably stretch ($maxVertexDisplacement > 8% of size)",
            maxVertexDisplacement >= avgSizePx * 0.08f,
        )
        assertTrue(
            "Blob centre must stay anchored (shift=${physics.shiftX}, max=${avgSizePx * 0.05f})",
            hypot(physics.shiftX, physics.shiftY) <= avgSizePx * 0.05f,
        )
        // Far side does not move past the pulled side or detach.
        assertTrue("Back edge stays behind centre", pulledX[leftIdx] < 0f)
    }

    @Test
    fun releaseWobblesAndSettlesCleanlyToExactRest() {
        val physics = BlockerBlobPhysics().apply { setSize(widthPx, heightPx) }
        physics.touch(dxPx = 400f, dyPx = -150f, down = true)
        repeat(30) { physics.step(1f / 60f) }

        val peakRightOffset = physics.offsetAt(0)
        assertTrue("Expected noticeable stretch before release: $peakRightOffset", peakRightOffset > 0.05f)

        assertTrue(physics.touch(dxPx = 400f, dyPx = -150f, down = false))
        assertFalse(physics.isPressed)

        var sawOvershoot = false
        var settledAtStep = -1
        for (frame in 1..240) {
            val running = physics.step(1f / 60f)
            if (physics.offsetAt(0) < -0.005f) {
                sawOvershoot = true
            }
            if (!running) {
                settledAtStep = frame
                break
            }
        }

        assertTrue("Underdamped spring should overshoot past rest at least once for soft wobble", sawOvershoot)
        assertTrue("Should settle to rest within 4 seconds (settledAtStep=$settledAtStep)", settledAtStep in 1..240)
        assertTrue(physics.isAtRest)
        assertEquals(0f, physics.shiftX, 1e-6f)
        assertEquals(0f, physics.shiftY, 1e-6f)
        for (i in 0 until BlockerBlobPhysics.POINTS) {
            assertEquals(0f, physics.offsetAt(i), 1e-6f)
        }
        // Once settled, subsequent steps stay inert.
        assertFalse(physics.step(1f / 60f))
    }

    @Test
    fun resetSnapsImmediatelyToRest() {
        val physics = BlockerBlobPhysics().apply { setSize(widthPx, heightPx) }
        physics.touch(dxPx = 300f, dyPx = 200f, down = true)
        repeat(20) { physics.step(1f / 60f) }
        assertFalse(physics.isAtRest)

        physics.reset()
        assertTrue(physics.isAtRest)
        assertFalse(physics.isPressed)
        assertEquals(0f, physics.shiftX, 1e-6f)
        assertEquals(0f, physics.shiftY, 1e-6f)
        for (i in 0 until BlockerBlobPhysics.POINTS) {
            assertEquals(0f, physics.offsetAt(i), 1e-6f)
        }
    }

    @Test
    fun strayReleaseWhileAtRestDoesNotWakeSimulation() {
        val physics = BlockerBlobPhysics().apply { setSize(widthPx, heightPx) }
        assertFalse(physics.touch(dxPx = 100f, dyPx = 0f, down = false))
        assertTrue(physics.isAtRest)
    }

    @Test
    fun hugeDtIsClampedWithoutDiverging() {
        val physics = BlockerBlobPhysics().apply { setSize(widthPx, heightPx) }
        physics.touch(dxPx = 500f, dyPx = 500f, down = true)
        physics.step(10f)
        assertTrue(physics.shiftX.isFinite() && physics.shiftY.isFinite())
        for (i in 0 until BlockerBlobPhysics.POINTS) {
            assertTrue(physics.offsetAt(i).isFinite())
            assertTrue(abs(physics.offsetAt(i)) <= 0.25f)
        }
    }

    @Test
    fun sharedBlobSpringMathBehavesAsExpected() {
        assertEquals(0f, BlobSpringMath.rubberBand(-5f), 1e-6f)
        assertEquals(0f, BlobSpringMath.rubberBand(0f), 1e-6f)
        assertEquals(0.5f, BlobSpringMath.rubberBand(1f), 1e-6f)
        assertTrue(BlobSpringMath.rubberBand(10_000f) < 1f)

        assertEquals(1f, BlobSpringMath.directionalBulge(1f, 0f, 1f, 0f), 1e-6f)
        assertEquals(0f, BlobSpringMath.directionalBulge(0f, 1f, 1f, 0f), 1e-6f)
        assertEquals(0f, BlobSpringMath.directionalBulge(-1f, 0f, 1f, 0f), 1e-6f)

        val c = BlobSpringMath.dampingCoefficient(stiffness = 100f, dampingRatio = 0.5f)
        assertEquals(10f, c, 1e-5f)
        val v = BlobSpringMath.stepVelocity(
            value = 0f,
            velocity = 0f,
            target = 1f,
            stiffness = 100f,
            damping = c,
            dt = 0.01f,
        )
        assertEquals(1f, v, 1e-5f)
    }

    @Test
    fun tugAndReleaseSpitsDropletThatDetachesAndReabsorbsCleanly() {
        val physics = BlockerBlobPhysics().apply { setSize(widthPx, heightPx) }
        assertEquals(0, physics.activeDropletCount())

        // Pull right and release before hold-spit triggers -> spits a droplet on release.
        physics.touch(dxPx = 300f, dyPx = 0f, down = true)
        repeat(6) { physics.step(1f / 60f) }
        physics.touch(dxPx = 300f, dyPx = 0f, down = false)

        assertTrue("Tug and release should spit a droplet", physics.activeDropletCount() >= 1)
        assertEquals(BlockerBlobPhysics.SHEDDING, physics.dropState[0])

        var sawFree = false
        var sawMerging = false
        var maxDropDist = 0f
        var settledAt = -1
        for (frame in 1..300) {
            val running = physics.step(1f / 60f)
            when (physics.dropState[0]) {
                BlockerBlobPhysics.FREE -> sawFree = true
                BlockerBlobPhysics.MERGING -> sawMerging = true
            }
            if (physics.dropState[0] != BlockerBlobPhysics.ABSORBED) {
                val outerDist = hypot(physics.dropX[0], physics.dropY[0]) + physics.baseRadius * physics.dropSize[0]
                if (outerDist > maxDropDist) maxDropDist = outerDist
            }
            if (!running) {
                settledAt = frame
                break
            }
        }

        assertTrue("Droplet should snap free from the body", sawFree)
        assertTrue("Droplet should reconnect and merge back into the body", sawMerging)
        assertEquals(0, physics.activeDropletCount())
        assertTrue("Blob should settle cleanly after droplet is re-absorbed (settledAt=$settledAt)", settledAt in 1..300)
        assertTrue(physics.isAtRest)
        // Droplet outer edge stays cleanly inside ScrollView margins (never clipping at screen edge).
        assertTrue(
            "Droplet outer reach $maxDropDist must stay cleanly bounded",
            maxDropDist <= widthPx * 0.5f + physics.baseRadius * 0.60f,
        )
    }

    @Test
    fun sustainedStrongPullSpitsDropletWhileHeldAndResetAbsorbsAll() {
        val physics = BlockerBlobPhysics().apply { setSize(widthPx, heightPx) }
        physics.touch(dxPx = 600f, dyPx = 0f, down = true)
        // Hold strong pull for 0.4s -> should pinch off a droplet while still held.
        repeat(24) { physics.step(1f / 60f) }
        assertTrue("Strong sustained pull should spit a droplet while held", physics.activeDropletCount() >= 1)

        // Releasing a strong pull can also spit the second droplet.
        physics.touch(dxPx = 600f, dyPx = 0f, down = false)
        assertEquals(2, physics.activeDropletCount())

        physics.reset()
        assertEquals(0, physics.activeDropletCount())
        assertTrue(physics.isAtRest)
    }

    private fun ellipseError(x: Float, y: Float, cx: Float, cy: Float, rx: Float, ry: Float): Float {
        val dx = (x - cx) / rx
        val dy = (y - cy) / ry
        return abs(dx * dx + dy * dy - 1f)
    }
}
