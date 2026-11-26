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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin geometry and spring simulation for the block screen's decorative blob.
 *
 * At rest the outline reproduces the uneven rounded pebble (`220x190`, rotated `-12°`) used by the
 * block screen. While touched, the side facing the finger bulges and stretches toward it with a
 * slight rubber-banded pull (capped so the shape stays anchored behind the app icon — no free
 * movement). Pulling hard or releasing spits one or two small droplets off the stretched edge with
 * gooey metaball necks (like the Home hero blob); they float out a short leashed distance, then
 * curl back in and get re-absorbed with a soft ripple before the blob stops completely at rest.
 */
internal class BlockerBlobPhysics(
    private val restRotationDeg: Float = DEFAULT_ROTATION_DEG,
) {
    private val cosT = FloatArray(POINTS) { cos(2.0 * PI * it / POINTS).toFloat() }
    private val sinT = FloatArray(POINTS) { sin(2.0 * PI * it / POINTS).toFloat() }
    private val restRadius = FloatArray(POINTS)
    private val offset = FloatArray(POINTS)
    private val offsetV = FloatArray(POINTS)

    // Droplets: ABSORBED -> SHEDDING -> FREE -> MERGING -> ABSORBED.
    // All positions are pixels relative to the blob's resting centre.
    val dropState = IntArray(MAX_DROPS)
    val dropSize = floatArrayOf(0.16f, 0.11f)
    val dropX = FloatArray(MAX_DROPS)
    val dropY = FloatArray(MAX_DROPS)
    val dropAngle = FloatArray(MAX_DROPS)
    val dropExt = FloatArray(MAX_DROPS)
    val dropStretch = FloatArray(MAX_DROPS) { 1f }
    val dropHeading = FloatArray(MAX_DROPS)
    val dropBridgeIn = FloatArray(MAX_DROPS) { 1f }

    private val dropVx = FloatArray(MAX_DROPS)
    private val dropVy = FloatArray(MAX_DROPS)
    private val dropExtV = FloatArray(MAX_DROPS)
    private val dropAge = FloatArray(MAX_DROPS)
    private val surfaceOut = FloatArray(4)

    private var width = 0f
    private var height = 0f
    var baseRadius: Float = 0f
        private set

    var isPressed: Boolean = false
        private set

    /** True when not touched, all droplets are absorbed, and all springs have settled to zero. */
    var isAtRest: Boolean = true
        private set

    /** Subtle elastic mass shift in pixels; stays small and springs back to `(0, 0)` on release. */
    var shiftX: Float = 0f
        private set
    var shiftY: Float = 0f
        private set

    private var shiftVx = 0f
    private var shiftVy = 0f

    // Current touch point relative to the blob's resting centre, in pixels.
    private var touchX = 0f
    private var touchY = 0f
    // Last non-zero unit pull direction and gesture peak pull, for release rebound and droplets.
    private var lastDirX = 0f
    private var lastDirY = 0f
    private var hasLastDir = false
    private var peakPullStrength = 0f
    private var highPullHeldSec = 0f
    private var spitDuringPress = false
    private var spitSideFlip = 1f

    fun setSize(widthPx: Float, heightPx: Float) {
        val w = widthPx.coerceAtLeast(0f)
        val h = heightPx.coerceAtLeast(0f)
        if (w == width && h == height) return
        width = w
        height = h
        baseRadius = min(w, h) * 0.5f
        recomputeRestOutline()
    }

    /**
     * Updates touch state with coordinates ([dxPx], [dyPx]) relative to the blob's resting centre.
     * Returns true if the simulation is active and needs animation frames.
     */
    fun touch(dxPx: Float, dyPx: Float, down: Boolean): Boolean {
        if (down) {
            if (!isPressed) {
                peakPullStrength = 0f
                highPullHeldSec = 0f
                spitDuringPress = false
            }
            touchX = dxPx
            touchY = dyPx
            val dist = sqrt(dxPx * dxPx + dyPx * dyPx)
            if (dist > 1e-3f) {
                lastDirX = dxPx / dist
                lastDirY = dyPx / dist
                hasLastDir = true
                if (baseRadius > 0f) {
                    val s = BlobSpringMath.rubberBand(dist / (baseRadius * PULL_HALF_REACH))
                    if (s > peakPullStrength) peakPullStrength = s
                }
            }
            isPressed = true
            isAtRest = false
        } else if (isPressed) {
            isPressed = false
            // Gentle springy rebound on release so even a quick poke gives a soft jelly wobble.
            for (i in 0 until POINTS) {
                var kick = RELEASE_RADIAL_KICK
                if (hasLastDir) {
                    val dot = cosT[i] * lastDirX + sinT[i] * lastDirY
                    kick -= RELEASE_DIRECTIONAL_KICK * dot
                }
                offsetV[i] += kick
            }
            // A real tug spits a gooey droplet off the stretched tip on release (and a second
            // smaller droplet at a slight angle if the pull was strong and already spat one).
            if (hasLastDir && baseRadius > 1f) {
                val baseAngle = atan2(lastDirY, lastDirX)
                if (!spitDuringPress && peakPullStrength >= SPIT_RELEASE_THRESHOLD) {
                    spitDroplet(baseAngle, peakPullStrength)
                } else if (spitDuringPress && peakPullStrength >= SPIT_SECOND_THRESHOLD) {
                    spitSideFlip = -spitSideFlip
                    spitDroplet(baseAngle + spitSideFlip * 0.48f, peakPullStrength * 0.85f)
                }
            }
            peakPullStrength = 0f
            highPullHeldSec = 0f
            spitDuringPress = false
            isAtRest = false
        }
        return !isAtRest
    }

    /** Snaps immediately back to exact rest with zero velocity and all droplets absorbed. */
    fun reset() {
        isPressed = false
        isAtRest = true
        shiftX = 0f
        shiftY = 0f
        shiftVx = 0f
        shiftVy = 0f
        touchX = 0f
        touchY = 0f
        hasLastDir = false
        peakPullStrength = 0f
        highPullHeldSec = 0f
        spitDuringPress = false
        for (i in 0 until POINTS) {
            offset[i] = 0f
            offsetV[i] = 0f
        }
        for (s in 0 until MAX_DROPS) {
            dropState[s] = ABSORBED
            dropX[s] = 0f
            dropY[s] = 0f
            dropVx[s] = 0f
            dropVy[s] = 0f
            dropExt[s] = 0f
            dropExtV[s] = 0f
            dropAge[s] = 0f
            dropStretch[s] = 1f
            dropBridgeIn[s] = 1f
        }
    }

    /**
     * Advances the simulation by [dtSeconds] (clamped to avoid spikes).
     * Returns true while still moving, pressed, or droplets are out; false once settled at rest.
     */
    fun step(dtSeconds: Float): Boolean {
        if (isAtRest && !isPressed) return false
        val dt = dtSeconds.coerceIn(0f, MAX_DT)
        if (dt <= 0f) return !isAtRest

        val r = baseRadius.coerceAtLeast(1f)
        var targetShiftX = 0f
        var targetShiftY = 0f
        var pullStrength = 0f
        var dirX = 0f
        var dirY = 0f

        if (isPressed) {
            val dist = sqrt(touchX * touchX + touchY * touchY)
            // Soft rubber-band curve: responsive near the icon, smoothly capped for far drags.
            pullStrength = BlobSpringMath.rubberBand(dist / (r * PULL_HALF_REACH))
            if (pullStrength > peakPullStrength) peakPullStrength = pullStrength
            if (dist > 1e-3f) {
                dirX = touchX / dist
                dirY = touchY / dist
                val shiftMag = MAX_SHIFT_FRACTION * r * pullStrength
                targetShiftX = dirX * shiftMag
                targetShiftY = dirY * shiftMag
                // Sustained strong pull pinches a droplet right off the stretched nose.
                if (!spitDuringPress && pullStrength >= SPIT_HOLD_THRESHOLD) {
                    highPullHeldSec += dt
                    if (highPullHeldSec >= SPIT_HOLD_DELAY_SEC) {
                        if (spitDroplet(atan2(dirY, dirX), pullStrength)) {
                            spitDuringPress = true
                        }
                    }
                } else {
                    highPullHeldSec = 0f
                }
            }
        }

        val shiftDamping = BlobSpringMath.dampingCoefficient(SHIFT_STIFFNESS, SHIFT_DAMPING_RATIO)
        shiftVx = BlobSpringMath.stepVelocity(shiftX, shiftVx, targetShiftX, SHIFT_STIFFNESS, shiftDamping, dt)
        shiftVy = BlobSpringMath.stepVelocity(shiftY, shiftVy, targetShiftY, SHIFT_STIFFNESS, shiftDamping, dt)
        shiftX += shiftVx * dt
        shiftY += shiftVy * dt

        // Hard safety ceiling so extreme velocity kicks can never detach the blob from its anchor.
        val maxShiftPx = MAX_SHIFT_CEILING * r
        val curShift = sqrt(shiftX * shiftX + shiftY * shiftY)
        if (curShift > maxShiftPx) {
            val s = maxShiftPx / curShift
            shiftX *= s
            shiftY *= s
        }

        // Outline springs: reuse HeroBlobDrawable's radial spring and cubic directional bulge.
        for (i in 0 until POINTS) {
            var target = 0f
            if (isPressed) {
                if (pullStrength > 0f) {
                    val dot = cosT[i] * dirX + sinT[i] * dirY
                    // Bulge toward the finger, with a subtle waist pinch on the sides so it reads
                    // as elastic stretch rather than uniform inflation.
                    target += MAX_BULGE_FRACTION * pullStrength *
                        BlobSpringMath.directionalBulge(cosT[i], sinT[i], dirX, dirY)
                    target -= WAIST_PINCH_FRACTION * pullStrength * (1f - dot * dot)
                }
                // Tiny breathing cushion when pressing near the centre before dragging out.
                target += CENTER_PRESS_SWELL * (1f - pullStrength)
            }
            val nextV = BlobSpringMath.stepVelocity(
                value = offset[i],
                velocity = offsetV[i],
                target = target,
                stiffness = OUTLINE_STIFFNESS,
                damping = OUTLINE_DAMPING,
                dt = dt,
            )
            offsetV[i] = nextV
            offset[i] = (offset[i] + nextV * dt).coerceIn(-MAX_OFFSET_CEILING, MAX_OFFSET_CEILING)
        }

        if (baseRadius > 1f) stepDroplets(dt, r)

        if (!isPressed && hasSettled(r)) {
            snapToRest()
            return false
        }
        return true
    }

    /**
     * Writes the current closed-outline vertices around ([centerX], [centerY]) into [outX] and
     * [outY] (each of length [POINTS]).
     */
    fun writeOutline(centerX: Float, centerY: Float, outX: FloatArray, outY: FloatArray) {
        val bx = centerX + shiftX
        val by = centerY + shiftY
        val r = baseRadius
        for (i in 0 until POINTS) {
            val radius = (restRadius[i] + r * offset[i]).coerceAtLeast(r * 0.25f)
            outX[i] = bx + cosT[i] * radius
            outY[i] = by + sinT[i] * radius
        }
    }

    /** Current deformed outline radius (in px, body-centre-relative) in direction [theta]. */
    fun outlineRadiusAt(theta: Float): Float {
        var f = theta / (2f * PI.toFloat()) * POINTS
        f -= floor(f / POINTS) * POINTS
        val i = f.toInt() % POINTS
        val j = (i + 1) % POINTS
        val t = f - floor(f)
        val rest = restRadius[i] + (restRadius[j] - restRadius[i]) * t
        val off = offset[i] + (offset[j] - offset[i]) * t
        return (rest + baseRadius * off).coerceAtLeast(baseRadius * 0.25f)
    }

    /**
     * Outline point in direction [theta] (body-centre-relative, px) and outward unit normal:
     * `out = [x, y, nx, ny]`.
     */
    fun surfaceAt(theta: Float, out: FloatArray) {
        val rho = outlineRadiusAt(theta)
        val e = 0.06f
        val dRho = (outlineRadiusAt(theta + e) - outlineRadiusAt(theta - e)) / (2f * e)
        val c = cos(theta)
        val sn = sin(theta)
        val tx = dRho * c - rho * sn
        val ty = dRho * sn + rho * c
        var nx = ty
        var ny = -tx
        val nl = sqrt(nx * nx + ny * ny).coerceAtLeast(1e-3f)
        nx /= nl
        ny /= nl
        if (nx * c + ny * sn < 0f) {
            nx = -nx
            ny = -ny
        }
        out[0] = rho * c
        out[1] = rho * sn
        out[2] = nx
        out[3] = ny
    }

    /** Distance past the outline at which a droplet's metaball neck snaps or reconnects. */
    fun neckReach(sr: Float): Float = sr * 0.9f + baseRadius * 0.12f

    /** Current resting radius at vertex [index], in pixels (exposed for tests). */
    internal fun restRadiusAt(index: Int): Float = restRadius[index]

    /** Current radial deformation fraction at vertex [index] (exposed for tests). */
    internal fun offsetAt(index: Int): Float = offset[index]

    /** Number of droplets currently outside the body (exposed for tests). */
    internal fun activeDropletCount(): Int {
        var count = 0
        for (s in 0 until MAX_DROPS) if (dropState[s] != ABSORBED) count++
        return count
    }

    private fun spitDroplet(angle: Float, strength: Float): Boolean {
        var slot = -1
        for (s in 0 until MAX_DROPS) {
            if (dropState[s] == ABSORBED) {
                slot = s
                break
            }
        }
        if (slot < 0) return false
        val r = baseRadius
        val sr = r * dropSize[slot]
        dropAngle[slot] = angle
        // Starts fully inside the outline so nothing pops out on the first frame.
        dropExt[slot] = -sr
        dropExtV[slot] = r * (1.35f + 0.45f * strength.coerceIn(0f, 1f))
        dropState[slot] = SHEDDING
        dropAge[slot] = 0f
        dropBridgeIn[slot] = 1f
        dropStretch[slot] = 1f
        dropHeading[slot] = angle
        kick(angle, 1.8f)
        placeOnNormal(slot)
        return true
    }

    private fun kick(theta: Float, amount: Float) {
        val c = cos(theta)
        val s = sin(theta)
        for (i in 0 until POINTS) {
            val d = cosT[i] * c + sinT[i] * s
            if (d > 0f) {
                val d2 = d * d
                offsetV[i] += amount * d2 * d2
            }
        }
    }

    private fun placeOnNormal(s: Int) {
        surfaceAt(dropAngle[s], surfaceOut)
        dropX[s] = shiftX + surfaceOut[0] + surfaceOut[2] * dropExt[s]
        dropY[s] = shiftY + surfaceOut[1] + surfaceOut[3] * dropExt[s]
        dropVx[s] = shiftVx + surfaceOut[2] * dropExtV[s]
        dropVy[s] = shiftVy + surfaceOut[3] * dropExtV[s]
    }

    private fun stepDroplets(dt: Float, r: Float) {
        for (s in 0 until MAX_DROPS) {
            if (dropState[s] == ABSORBED) {
                dropX[s] = shiftX
                dropY[s] = shiftY
                dropVx[s] = shiftVx
                dropVy[s] = shiftVy
                continue
            }
            dropAge[s] += dt
            dropBridgeIn[s] = min(1f, dropBridgeIn[s] + dt / 0.12f)
            val sr = r * dropSize[s]
            val speed = sqrt(dropVx[s] * dropVx[s] + dropVy[s] * dropVy[s])
            if (speed > 1f) dropHeading[s] = atan2(dropVy[s], dropVx[s])
            val stretchTarget = if (dropState[s] == FREE) {
                1f + min(speed / (r * 4.5f), 0.10f)
            } else {
                1f
            }
            dropStretch[s] += (stretchTarget - dropStretch[s]) * min(1f, dt * 8f)

            when (dropState[s]) {
                SHEDDING -> {
                    dropExtV[s] -= dropExt[s].coerceAtLeast(0f) * 1.0f * dt
                    dropExt[s] += dropExtV[s] * dt
                    placeOnNormal(s)
                    if (dropExt[s] > neckReach(sr)) {
                        dropState[s] = FREE
                        dropAge[s] = 0f
                        kick(dropAngle[s], -1.4f)
                    } else if (dropExtV[s] < 0f && dropExt[s] < -sr) {
                        absorb(s, dropAngle[s])
                    }
                }
                FREE -> {
                    val ex = dropX[s] - shiftX
                    val ey = dropY[s] - shiftY
                    val d = sqrt(ex * ex + ey * ey).coerceAtLeast(1f)
                    val ux = ex / d
                    val uy = ey / d
                    val theta = atan2(ey, ex)
                    val surface = outlineRadiusAt(theta)
                    val out = d - surface

                    // Air drag slows the initial pop; then a smooth tether pulls it back in.
                    var ax = -dropVx[s] * 3.0f
                    var ay = -dropVy[s] * 3.0f
                    val pull = r * (0.9f + 2.8f * (dropAge[s] - 0.10f).coerceAtLeast(0f))
                    ax -= ux * pull
                    ay -= uy * pull
                    dropVx[s] += ax * dt
                    dropVy[s] += ay * dt
                    dropX[s] += dropVx[s] * dt
                    dropY[s] += dropVy[s] * dt

                    // Keep droplets cleanly inside the art margins (never clipping at ScrollView
                    // edges or colliding with the title/buttons).
                    val maxD = min(
                        surface + sr + r * MAX_DROP_REACH_FRACTION,
                        max(width, height) * 0.5f + r * MAX_DROP_OUTER_MARGIN - sr,
                    )
                    val nex = dropX[s]
                    val ney = dropY[s]
                    val nd = sqrt(nex * nex + ney * ney).coerceAtLeast(1f)
                    if (nd > maxD) {
                        dropX[s] = nex / nd * maxD
                        dropY[s] = ney / nd * maxD
                        val radialV = (dropVx[s] * nex + dropVy[s] * ney) / nd
                        if (radialV > 0f) {
                            dropVx[s] -= nex / nd * radialV
                            dropVy[s] -= ney / nd * radialV
                        }
                    }

                    val movingIn = (dropVx[s] * ux + dropVy[s] * uy) < 0f
                    val reconnect = (dropAge[s] > 0.20f && out < neckReach(sr)) ||
                        (movingIn && out < sr * 1.3f)
                    if (reconnect) {
                        dropState[s] = MERGING
                        dropAge[s] = 0f
                        dropBridgeIn[s] = 0f
                        kick(theta, 1.0f)
                    }
                }
                MERGING -> {
                    val ex = dropX[s] - shiftX
                    val ey = dropY[s] - shiftY
                    val d = sqrt(ex * ex + ey * ey).coerceAtLeast(1f)
                    val theta = atan2(ey, ex)
                    val surface = outlineRadiusAt(theta)
                    // Drawn back along the reconnecting neck.
                    val ax = -ex * 16f - (dropVx[s] - shiftVx) * 5.5f
                    val ay = -ey * 16f - (dropVy[s] - shiftVy) * 5.5f
                    dropVx[s] += ax * dt
                    dropVy[s] += ay * dt
                    dropX[s] += dropVx[s] * dt
                    dropY[s] += dropVy[s] * dt
                    if (d < (surface - sr).coerceAtLeast(r * 0.25f) || dropAge[s] > 1.2f) {
                        absorb(s, theta)
                    }
                }
            }
        }
    }

    private fun absorb(s: Int, theta: Float) {
        dropState[s] = ABSORBED
        dropStretch[s] = 1f
        dropBridgeIn[s] = 1f
        dropAge[s] = 0f
        dropX[s] = shiftX
        dropY[s] = shiftY
        dropVx[s] = shiftVx
        dropVy[s] = shiftVy
        kick(theta, 0.9f)
        for (i in 0 until POINTS) offsetV[i] += 0.25f
    }

    private fun hasSettled(r: Float): Boolean {
        for (s in 0 until MAX_DROPS) {
            if (dropState[s] != ABSORBED) return false
        }
        val shiftThreshPx = SETTLE_SHIFT_FRACTION * r
        val shiftVelThreshPx = SETTLE_SHIFT_VEL_FRACTION * r
        if (abs(shiftX) > shiftThreshPx || abs(shiftY) > shiftThreshPx) return false
        if (abs(shiftVx) > shiftVelThreshPx || abs(shiftVy) > shiftVelThreshPx) return false
        for (i in 0 until POINTS) {
            if (abs(offset[i]) > SETTLE_OFFSET || abs(offsetV[i]) > SETTLE_OFFSET_VEL) return false
        }
        return true
    }

    private fun snapToRest() {
        shiftX = 0f
        shiftY = 0f
        shiftVx = 0f
        shiftVy = 0f
        for (i in 0 until POINTS) {
            offset[i] = 0f
            offsetV[i] = 0f
        }
        isAtRest = true
    }

    private fun recomputeRestOutline() {
        if (width <= 0f || height <= 0f) {
            for (i in 0 until POINTS) restRadius[i] = 0f
            return
        }
        val rotRad = (restRotationDeg * PI / 180.0).toFloat()
        for (i in 0 until POINTS) {
            val screenTheta = (2.0 * PI * i / POINTS).toFloat()
            // View.rotation(-12°) rotates local points by -12°, so screen angle theta maps to
            // local angle (theta - rotRad).
            restRadius[i] = roundedRectRayRadius(screenTheta - rotRad, width, height)
        }
    }

    companion object {
        const val POINTS = 40
        const val MAX_DROPS = 2
        const val DEFAULT_ROTATION_DEG = -12f

        const val ABSORBED = 0
        const val SHEDDING = 1
        const val FREE = 2
        const val MERGING = 3

        // Matches the previous GradientDrawable cornerRadii on its 220dp x 190dp box:
        // TL (120, 96), TR (140, 110), BR (90, 130), BL (150, 100).
        private const val REF_W = 220f
        private const val REF_H = 190f
        private const val TL_RX = 120f / REF_W
        private const val TL_RY = 96f / REF_H
        private const val TR_RX = 140f / REF_W
        private const val TR_RY = 110f / REF_H
        private const val BR_RX = 90f / REF_W
        private const val BR_RY = 130f / REF_H
        private const val BL_RX = 150f / REF_W
        private const val BL_RY = 100f / REF_H

        // Spring constants: soft jelly feel that wobbles 2-3 times and settles cleanly (~1.3s).
        private const val OUTLINE_STIFFNESS = 130f
        private const val OUTLINE_DAMPING = 9.5f
        private const val SHIFT_STIFFNESS = 140f
        private const val SHIFT_DAMPING_RATIO = 0.45f

        // Deformation caps (fractions of baseRadius = min(w, h) / 2):
        // Peak reach on the pulled side is ~(0.21 + 0.06) * R ≈ 12.5% of the blob's size.
        private const val PULL_HALF_REACH = 0.9f
        private const val MAX_BULGE_FRACTION = 0.21f
        private const val WAIST_PINCH_FRACTION = 0.045f
        private const val CENTER_PRESS_SWELL = 0.025f
        private const val MAX_SHIFT_FRACTION = 0.06f
        private const val MAX_SHIFT_CEILING = 0.08f
        private const val MAX_OFFSET_CEILING = 0.24f

        private const val RELEASE_RADIAL_KICK = 0.35f
        private const val RELEASE_DIRECTIONAL_KICK = 0.45f

        // Droplet spit thresholds and leash.
        private const val SPIT_RELEASE_THRESHOLD = 0.24f
        private const val SPIT_HOLD_THRESHOLD = 0.52f
        private const val SPIT_HOLD_DELAY_SEC = 0.16f
        private const val SPIT_SECOND_THRESHOLD = 0.55f
        private const val MAX_DROP_REACH_FRACTION = 0.34f
        private const val MAX_DROP_OUTER_MARGIN = 0.56f

        private const val MAX_DT = 0.05f
        private const val SETTLE_OFFSET = 0.002f
        private const val SETTLE_OFFSET_VEL = 0.02f
        private const val SETTLE_SHIFT_FRACTION = 0.002f
        private const val SETTLE_SHIFT_VEL_FRACTION = 0.02f

        /**
         * Exact distance from the centre of a [width]x[height] uneven rounded rectangle to its
         * boundary along angle [theta] (Android coordinates: +x right, +y down), using SkRRect's
         * uniform corner-radius scaling so the resting outline matches GradientDrawable.
         */
        internal fun roundedRectRayRadius(theta: Float, width: Float, height: Float): Float {
            if (width <= 0f || height <= 0f) return 0f
            val hw = width * 0.5f
            val hh = height * 0.5f

            var tlRx = TL_RX * width
            var tlRy = TL_RY * height
            var trRx = TR_RX * width
            var trRy = TR_RY * height
            var brRx = BR_RX * width
            var brRy = BR_RY * height
            var blRx = BL_RX * width
            var blRy = BL_RY * height

            // SkRRect scales all radii uniformly by the tightest edge fit.
            val scale = min(
                1f,
                min(
                    min(width / (tlRx + trRx), width / (blRx + brRx)),
                    min(height / (tlRy + blRy), height / (trRy + brRy)),
                ),
            )
            tlRx *= scale; tlRy *= scale
            trRx *= scale; trRy *= scale
            brRx *= scale; brRy *= scale
            blRx *= scale; blRy *= scale

            val dx = cos(theta)
            val dy = sin(theta)
            val tx = if (abs(dx) > 1e-6f) hw / abs(dx) else Float.MAX_VALUE
            val ty = if (abs(dy) > 1e-6f) hh / abs(dy) else Float.MAX_VALUE
            val tBox = min(tx, ty)
            val px = dx * tBox
            val py = dy * tBox

            // Because the origin lies inside the convex rounded rect, a ray exits through at most
            // one corner arc — the corner region containing the box hit point (px, py).
            return when {
                px < -hw + tlRx && py < -hh + tlRy ->
                    rayCornerEllipse(dx, dy, -hw + tlRx, -hh + tlRy, tlRx, tlRy, tBox)
                px > hw - trRx && py < -hh + trRy ->
                    rayCornerEllipse(dx, dy, hw - trRx, -hh + trRy, trRx, trRy, tBox)
                px > hw - brRx && py > hh - brRy ->
                    rayCornerEllipse(dx, dy, hw - brRx, hh - brRy, brRx, brRy, tBox)
                px < -hw + blRx && py > hh - blRy ->
                    rayCornerEllipse(dx, dy, -hw + blRx, hh - blRy, blRx, blRy, tBox)
                else -> tBox
            }
        }

        private fun rayCornerEllipse(
            dx: Float,
            dy: Float,
            cx: Float,
            cy: Float,
            rx: Float,
            ry: Float,
            fallback: Float,
        ): Float {
            if (rx <= 1e-4f || ry <= 1e-4f) return fallback
            val invRx = 1f / rx
            val invRy = 1f / ry
            val ux = dx * invRx
            val uy = dy * invRy
            val ox = cx * invRx
            val oy = cy * invRy
            val a = ux * ux + uy * uy
            if (a <= 1e-12f) return fallback
            val b = -2f * (ux * ox + uy * oy)
            val c = ox * ox + oy * oy - 1f
            val disc = max(0f, b * b - 4f * a * c)
            return (-b + sqrt(disc)) / (2f * a)
        }
    }
}
