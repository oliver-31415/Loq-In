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

import android.animation.TimeAnimator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import com.oliver.loqin.ui.addBlobGooBridge
import com.oliver.loqin.ui.buildSmoothClosedBlobPath
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The block screen's decorative blob: at rest it matches the static uneven accent wash, and while
 * touched it stretches and bulges softly toward the finger (capped in place) and spits out small
 * gooey droplets with metaball necks (like the Home hero blob) before springing back to rest.
 *
 * Animates only while touched, droplets are out, or springs are settling — at rest it draws once
 * and stops completely (zero idle frames). Respects the system "Remove animations" setting by
 * staying static when animators are disabled. No allocations per frame.
 */
class BlockerBlobDrawable(
    color: Int,
    private val onShiftChanged: ((shiftX: Float, shiftY: Float) -> Unit)? = null,
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
    }
    private val physics = BlockerBlobPhysics()
    private val bodyPath = Path()
    private val bridgePath = Path()
    private val circlePath = Path()
    private val oval = RectF()
    private val dropMatrix = Matrix()
    private val surfaceOut = FloatArray(4)
    private val px = FloatArray(BlockerBlobPhysics.POINTS)
    private val py = FloatArray(BlockerBlobPhysics.POINTS)

    private var animator: TimeAnimator? = null

    /**
     * Forwards a touch relative to the blob's resting centre (in pixels). Ignored when system
     * animations are disabled so "Remove animations" keeps the shape completely still.
     */
    fun touch(dxPx: Float, dyPx: Float, down: Boolean) {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            if (!physics.isAtRest) {
                stopAndReset()
            }
            return
        }
        val active = physics.touch(dxPx, dyPx, down)
        if (active) wake()
    }

    /** Stops any running animation and returns the blob cleanly to its resting shape. */
    fun stopAndReset() {
        stop()
        if (!physics.isAtRest || physics.isPressed) {
            physics.reset()
            onShiftChanged?.invoke(0f, 0f)
            invalidateSelf()
        }
    }

    override fun onBoundsChange(bounds: Rect) {
        physics.setSize(bounds.width().toFloat(), bounds.height().toFloat())
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        physics.setSize(b.width().toFloat(), b.height().toFloat())

        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val bx = cx + physics.shiftX
        val by = cy + physics.shiftY
        val r = physics.baseRadius

        // Necks first, then body and droplets over them, so the necks' anti-aliased ends are
        // covered without seams (same pass order as HeroBlobDrawable).
        for (s in 0 until BlockerBlobPhysics.MAX_DROPS) {
            val state = physics.dropState[s]
            if (state != BlockerBlobPhysics.SHEDDING && state != BlockerBlobPhysics.MERGING) continue
            val sr = r * physics.dropSize[s]
            val sx = cx + physics.dropX[s]
            val sy = cy + physics.dropY[s]
            val angle = if (state == BlockerBlobPhysics.SHEDDING) {
                physics.dropAngle[s]
            } else {
                atan2(sy - by, sx - bx)
            }
            physics.surfaceAt(angle, surfaceOut)
            var rho = physics.outlineRadiusAt(angle)
            for (k in 1..3) {
                rho = min(rho, physics.outlineRadiusAt(angle + 0.25f * k))
                rho = min(rho, physics.outlineRadiusAt(angle - 0.25f * k))
            }
            val anchorX = bx + surfaceOut[0]
            val anchorY = by + surfaceOut[1]
            val vcx = anchorX - surfaceOut[2] * rho
            val vcy = anchorY - surfaceOut[3] * rho
            val reach = physics.neckReach(sr)
            val out = if (state == BlockerBlobPhysics.SHEDDING) {
                physics.dropExt[s]
            } else {
                sqrt((sx - bx) * (sx - bx) + (sy - by) * (sy - by)) - physics.outlineRadiusAt(angle)
            }
            val f = ((out + sr) / (reach + sr)).coerceIn(0f, 1f)
            val neckWidth = (0.6f - 0.52f * f) * physics.dropBridgeIn[s]
            bridgePath.reset()
            addBlobGooBridge(
                path = bridgePath,
                ax = vcx,
                ay = vcy,
                ar = rho * 0.97f,
                bx = sx,
                by = sy,
                br = sr,
                v = neckWidth,
                body = true,
                bodyX = bx,
                bodyY = by,
                bodyRadiusAt = { theta -> physics.outlineRadiusAt(theta) },
            )
            canvas.drawPath(bridgePath, paint)
        }

        physics.writeOutline(cx, cy, px, py)
        buildSmoothClosedBlobPath(bodyPath, px, py)
        canvas.drawPath(bodyPath, paint)

        for (s in 0 until BlockerBlobPhysics.MAX_DROPS) {
            if (physics.dropState[s] == BlockerBlobPhysics.ABSORBED) continue
            val sr = r * physics.dropSize[s]
            val sx = cx + physics.dropX[s]
            val sy = cy + physics.dropY[s]
            val st = physics.dropStretch[s]
            circlePath.reset()
            oval.set(-sr * st, -sr / st, sr * st, sr / st)
            circlePath.addOval(oval, Path.Direction.CW)
            dropMatrix.setRotate(Math.toDegrees(physics.dropHeading[s].toDouble()).toFloat())
            dropMatrix.postTranslate(sx, sy)
            circlePath.transform(dropMatrix)
            canvas.drawPath(circlePath, paint)
        }
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (!visible) {
            stop()
        } else if (!physics.isAtRest && ValueAnimator.areAnimatorsEnabled()) {
            wake()
        }
        return changed
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private fun wake() {
        if (!isVisible || !ValueAnimator.areAnimatorsEnabled()) return
        if (animator == null) {
            animator = TimeAnimator().apply {
                setTimeListener { _, _, deltaMs ->
                    // Detached from its view: stop for good.
                    if (callback == null) {
                        stop()
                        return@setTimeListener
                    }
                    if (!ValueAnimator.areAnimatorsEnabled()) {
                        stopAndReset()
                        return@setTimeListener
                    }
                    val stillMoving = physics.step(deltaMs / 1000f)
                    onShiftChanged?.invoke(physics.shiftX, physics.shiftY)
                    invalidateSelf()
                    if (!stillMoving) {
                        stop()
                    }
                }
            }
        }
        if (animator?.isStarted != true) animator?.start()
    }

    private fun stop() {
        animator?.cancel()
    }
}
