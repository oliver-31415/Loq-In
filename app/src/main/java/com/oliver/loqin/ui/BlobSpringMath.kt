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

package com.oliver.loqin.ui

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure spring and outline-deformation maths shared between the Home hero blob ([HeroBlobDrawable])
 * and the block-screen blob ([com.oliver.loqin.feature.blocker.BlockerBlobDrawable]).
 */
internal object BlobSpringMath {

    /** Damping coefficient `c = 2 * sqrt(k) * dampingRatio` for a damped harmonic spring. */
    fun dampingCoefficient(stiffness: Float, dampingRatio: Float): Float =
        2f * sqrt(stiffness) * dampingRatio

    /**
     * One semi-implicit Euler velocity step of a 1D damped spring pulling [value] toward [target].
     * Callers advance position with `value += nextVelocity * dt`.
     */
    fun stepVelocity(
        value: Float,
        velocity: Float,
        target: Float,
        stiffness: Float,
        damping: Float,
        dt: Float,
    ): Float = velocity + (stiffness * (target - value) - damping * velocity) * dt

    /**
     * Cubic directional bulge weight in `[0, 1]` for an outline vertex at unit direction
     * ([cosTheta], [sinTheta]) facing a touch pull in unit direction ([dirX], [dirY]).
     */
    fun directionalBulge(cosTheta: Float, sinTheta: Float, dirX: Float, dirY: Float): Float {
        val toward = max(0f, cosTheta * dirX + sinTheta * dirY)
        return toward * toward * toward
    }

    /**
     * Smooth rubber-band saturation in `[0, 1)`: nearly linear near 0 and asymptotically capped
     * at 1, so dragging further resists smoothly without ever exceeding the deformation limit.
     */
    fun rubberBand(normalizedDistance: Float): Float {
        val u = normalizedDistance.coerceAtLeast(0f)
        return u / (1f + u)
    }
}
