// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.

package com.timbereye.capture

import kotlin.math.sqrt

// Coordinate spaces used by the engine (see the Swift SDK, "Coordinate spaces").
//
// - Detector space: normalised [0, 1] coordinates of the raw sensor buffer with a top-left origin.
//   On iOS this is what Vision reports for orientation `.downMirrored`; on Android the adapter
//   must convert CameraX / ML Kit coordinates into it (see the design notes).
// - Upright space: detector space rotated a quarter turn, `(x, y) -> (1 - y, x)`.

/** A point in normalised coordinates. The space is stated by whoever holds it. */
public data class NormalizedPoint(val x: Double, val y: Double) {
    /** Detector space to upright space: `(1 - y, x)`. */
    public val upright: NormalizedPoint get() = NormalizedPoint(1 - y, x)

    /**
     * Euclidean distance written as the legacy `sqrt(pow(dx, 2) + pow(dy, 2))`. Squares are
     * written as products: both are the correctly rounded square.
     */
    public fun distanceTo(other: NormalizedPoint): Double {
        val dx = x - other.x
        val dy = y - other.y
        return sqrt(dx * dx + dy * dy)
    }
}

/** An axis-aligned rectangle with non-negative size. `x`, `y` are the minimum corner. */
public data class NormalizedRect(val x: Double, val y: Double, val width: Double, val height: Double) {
    val minX: Double get() = x
    val minY: Double get() = y
    val maxX: Double get() = x + width
    val maxY: Double get() = y + height
    val midX: Double get() = x + width * 0.5
    val midY: Double get() = y + height * 0.5
    val center: NormalizedPoint get() = NormalizedPoint(midX, midY)

    /** Same semantics as `CGRect.contains`: min edges inclusive, max edges exclusive. */
    public fun contains(p: NormalizedPoint): Boolean = p.x >= minX && p.x < maxX && p.y >= minY && p.y < maxY

    /** Same semantics as `CGRect.insetBy` for rectangles that stay non-empty. */
    public fun insetBy(dx: Double, dy: Double): NormalizedRect =
        NormalizedRect(x + dx, y + dy, width - 2 * dx, height - 2 * dy)

    /**
     * Scales by a pixel size as `CGRect.applying(CGAffineTransform(scaleX:y:))` does: the corners
     * are scaled and the size is their difference (not always bit-equal to `width * scale`).
     */
    public fun scaledBy(size: PixelSize): PixelRect {
        val x0 = x * size.width
        val y0 = y * size.height
        val x1 = (x + width) * size.width
        val y1 = (y + height) * size.height
        return PixelRect(x0, y0, x1 - x0, y1 - y0)
    }

    public companion object {
        /** `[x, y, width, height]` as stored in the journal and the vectors. */
        public fun fromArray(a: DoubleArray): NormalizedRect = NormalizedRect(a[0], a[1], a[2], a[3])
    }

    public fun toArray(): DoubleArray = doubleArrayOf(x, y, width, height)
}

/** A size in pixels (fractional values allowed, as in `CGSize`). */
public data class PixelSize(val width: Double, val height: Double)

/** A rectangle in pixels in some buffer's top-left-origin grid. */
public data class PixelRect(val x: Double, val y: Double, val width: Double, val height: Double) {
    val minX: Double get() = x
    val minY: Double get() = y
    val maxX: Double get() = x + width
    val maxY: Double get() = y + height
    val midX: Double get() = x + width * 0.5
    val midY: Double get() = y + height * 0.5
}

/** A 3-D point in single precision (world points and camera positions). */
public data class Float3(val x: Float, val y: Float, val z: Float) {
    /** Euclidean distance in single precision, as `simd_distance`. */
    public fun distanceTo(o: Float3): Float {
        val dx = x - o.x
        val dy = y - o.y
        val dz = z - o.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}
