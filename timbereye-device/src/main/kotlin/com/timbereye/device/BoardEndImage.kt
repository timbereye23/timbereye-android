// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// The board-end counter's resizes, written out so the model sees what the reference implementation fed it: OpenCV's
// area resampling to shrink the photo to its working size, and its bilinear resampling (half-pixel centres, no
// smoothing) to enlarge the photo or letterbox a tile. Android's own bitmap scaling (and Core Graphics' on the iPhone)
// softens the image differently, which on the release's synthetic vectors moved the count by more than the parity
// tolerance; the iPhone's is the same arithmetic.

/** An 8-bit RGB image as packed `0xAARRGGBB` pixels, row-major (alpha ignored): what `Bitmap.getPixels` gives. */
public class RgbImage(public val width: Int, public val height: Int, public val pixels: IntArray) {
    init {
        require(pixels.size == width * height) { "pixel count" }
    }

    public val luma: LumaImage get() = LumaImage.of(pixels, width, height)

    /** The working photo (step 1): area resampling when shrinking, bilinear when enlarging. */
    public fun resized(width: Int, height: Int): RgbImage {
        if (width == this.width && height == this.height) return this
        return if ((width < this.width || height < this.height) && width <= this.width && height <= this.height) area(width, height)
        else bilinear(0, 0, this.width, this.height, width, height)
    }

    /**
     * A tile letterboxed into a `size` square (step 3): the region scaled bilinearly to `scaledWidth x scaledHeight` and
     * pasted at (`padX`, `padY`) on grey 114.
     */
    public fun letterboxed(x: Int, y: Int, tileWidth: Int, tileHeight: Int, lb: BoardEndRecipe.TileLetterbox, size: Int = BoardEndRecipe.INPUT): RgbImage {
        val g = BoardEndRecipe.PAD_VALUE
        val out = IntArray(size * size) { (0xFF shl 24) or (g shl 16) or (g shl 8) or g }
        val scaled = bilinear(x, y, tileWidth, tileHeight, lb.scaledWidth, lb.scaledHeight)
        for (row in 0 until scaled.height) System.arraycopy(scaled.pixels, row * scaled.width, out, (row + lb.padY) * size + lb.padX, scaled.width)
        return RgbImage(size, size, out)
    }

    /** The model's input: RGB scaled to 0…1, `[1, h, w, 3]` row-major. */
    public fun floatInput(into: FloatArray = FloatArray(width * height * 3)): FloatArray {
        var o = 0
        for (p in pixels) {
            into[o++] = ((p shr 16) and 0xFF) / 255f
            into[o++] = ((p shr 8) and 0xFF) / 255f
            into[o++] = (p and 0xFF) / 255f
        }
        return into
    }

    /** Interleaved RGB bytes (what the reference hashes as a tile's `uint8` input). */
    public fun rgbBytes(): ByteArray {
        val out = ByteArray(width * height * 3)
        var o = 0
        for (p in pixels) {
            out[o++] = (p shr 16).toByte()
            out[o++] = (p shr 8).toByte()
            out[o++] = p.toByte()
        }
        return out
    }

    /**
     * OpenCV `INTER_LINEAR` of the sub-rectangle (ox, oy, sw, sh): source = (dst + 0.5) × scale − 0.5, clamped at the
     * edges, rounded to the nearest value.
     */
    internal fun bilinear(ox: Int, oy: Int, sw: Int, sh: Int, w: Int, h: Int): RgbImage {
        class Tap(val i0: Int, val i1: Int, val f: Float)
        fun taps(n: Int, src: Int): Array<Tap> {
            val scale = src.toDouble() / n
            return Array(n) { d ->
                val s = (d + 0.5) * scale - 0.5
                var i = floorInt(s)
                var f = s - i
                if (i < 0) {
                    i = 0
                    f = 0.0
                }
                if (i >= src - 1) {
                    i = src - 1
                    f = 0.0
                }
                Tap(i, min(i + 1, src - 1), f.toFloat())
            }
        }
        val xs = taps(w, sw)
        val ys = taps(h, sh)
        val out = IntArray(w * h)
        for ((dy, ty) in ys.withIndex()) {
            val r0 = (oy + ty.i0) * width
            val r1 = (oy + ty.i1) * width
            val fy = ty.f
            for ((dx, tx) in xs.withIndex()) {
                val a = pixels[r0 + ox + tx.i0]
                val b = pixels[r0 + ox + tx.i1]
                val c = pixels[r1 + ox + tx.i0]
                val d = pixels[r1 + ox + tx.i1]
                val fx = tx.f
                var px = 0xFF shl 24
                for (shift in intArrayOf(16, 8, 0)) {
                    val top = ((a shr shift) and 0xFF) * (1 - fx) + ((b shr shift) and 0xFF) * fx
                    val bottom = ((c shr shift) and 0xFF) * (1 - fx) + ((d shr shift) and 0xFF) * fx
                    val v = max(0, min(255, roundHalfAway(top * (1 - fy) + bottom * fy)))
                    px = px or (v shl shift)
                }
                out[dy * w + dx] = px
            }
        }
        return RgbImage(w, h, out)
    }

    /**
     * OpenCV `INTER_AREA` for a shrink: each output pixel is the mean of the source area it covers (partial pixels weighted
     * by the part covered), separably.
     */
    internal fun area(w: Int, h: Int): RgbImage {
        fun weights(n: Int, src: Int): Array<List<Pair<Int, Float>>> {
            val scale = src.toDouble() / n
            return Array(n) { d ->
                val f1 = d * scale
                val f2 = min(src.toDouble(), f1 + scale)
                val cell = f2 - f1
                val out = ArrayList<Pair<Int, Float>>()
                val s1 = kotlin.math.ceil(f1).toInt()
                val s2 = floorInt(f2)
                if (s1 - f1 > 1e-3) out += (s1 - 1) to ((s1 - f1) / cell).toFloat()
                for (s in s1 until max(s1, s2)) out += s to (1 / cell).toFloat()
                if (f2 - s2 > 1e-3 && s2 < src) out += s2 to ((f2 - s2) / cell).toFloat()
                out
            }
        }
        val wx = weights(w, width)
        val wy = weights(h, height)
        // Horizontal pass into floats, then vertical.
        val mid = FloatArray(w * height * 3)
        for (y in 0 until height) {
            val row = y * width
            for ((dx, taps) in wx.withIndex()) {
                var r = 0f
                var g = 0f
                var b = 0f
                for ((s, wt) in taps) {
                    val p = pixels[row + s]
                    r += ((p shr 16) and 0xFF) * wt
                    g += ((p shr 8) and 0xFF) * wt
                    b += (p and 0xFF) * wt
                }
                val o = (y * w + dx) * 3
                mid[o] = r
                mid[o + 1] = g
                mid[o + 2] = b
            }
        }
        val out = IntArray(w * h)
        for ((dy, taps) in wy.withIndex()) {
            for (dx in 0 until w) {
                var r = 0f
                var g = 0f
                var b = 0f
                for ((s, wt) in taps) {
                    val p = (s * w + dx) * 3
                    r += mid[p] * wt
                    g += mid[p + 1] * wt
                    b += mid[p + 2] * wt
                }
                out[dy * w + dx] = (0xFF shl 24) or (clamp(r) shl 16) or (clamp(g) shl 8) or clamp(b)
            }
        }
        return RgbImage(w, h, out)
    }

    private fun clamp(v: Float): Int = max(0, min(255, roundHalfAway(v)))

    public companion object {
        /** Swift's `rounded()`: halves away from zero (all values here are non-negative). */
        internal fun roundHalfAway(v: Float): Int = if (v >= 0) floorInt(v.toDouble() + 0.5) else v.roundToInt()

        /** A grey picture, for tests and placeholders. */
        public fun filled(width: Int, height: Int, grey: Int): RgbImage =
            RgbImage(width, height, IntArray(width * height) { (0xFF shl 24) or (grey shl 16) or (grey shl 8) or grey })
    }
}
