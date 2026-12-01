// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.NormalizedPoint

// Image orientation on Android, stated against the engine's conventions (the Swift SDK
// section 3, the vectors README "Coordinate spaces"):
//
//  - On the iPhone, the engine's DETECTOR SPACE is the raw ARKit buffer (landscape, sensor
//    orientation), normalised, top-left origin. In the portrait app that buffer becomes upright by a
//    quarter turn CLOCKWISE, which is exactly the engine's UPRIGHT transform (x, y) -> (1 - y, x).
//  - CameraX reports `rotationDegrees`: the clockwise rotation that makes the buffer upright for the
//    target rotation. With the app locked to portrait this is the sensor orientation, 90 on almost
//    every back camera (270 on a few devices; 0 or 180 on some tablets).
//
// So the Android detector space is defined as "the buffer that becomes upright by ONE clockwise
// quarter turn". When rotationDegrees is 90 that is the sensor buffer unchanged (the common case,
// identical to the iPhone); otherwise the buffer is first turned clockwise by rotationDegrees - 90.
// Then the engine's upright transform yields the picture the user sees, on both platforms.

/** A clockwise rotation by a multiple of 90 degrees. */
public enum class QuarterTurn(public val degrees: Int) {
    R0(0), R90(90), R180(180), R270(270);

    /** True when the turn swaps width and height. */
    public val swapsAxes: Boolean get() = this == R90 || this == R270

    public operator fun plus(other: QuarterTurn): QuarterTurn = fromDegrees(degrees + other.degrees)

    public operator fun minus(other: QuarterTurn): QuarterTurn = fromDegrees(degrees - other.degrees)

    public val inverse: QuarterTurn get() = fromDegrees(-degrees)

    public companion object {
        /** Any multiple of 90, negative or above 360 included. */
        public fun fromDegrees(degrees: Int): QuarterTurn {
            require(degrees % 90 == 0) { "rotation must be a multiple of 90 degrees, was $degrees" }
            return when (Math.floorMod(degrees, 360)) {
                0 -> R0
                90 -> R90
                180 -> R180
                else -> R270
            }
        }
    }
}

/** A point in pixels of some buffer (continuous coordinates: the buffer spans [0, width] x [0, height]). */
public data class PixelPoint(val x: Double, val y: Double)

/**
 * A 2-D affine map `(x, y) -> (a x + c y + tx, b x + d y + ty)`, the layout of Android's
 * `Matrix` values `[a c tx; b d ty; 0 0 1]`. Used for the transforms the trace recorder stores.
 */
public data class Affine2D(val a: Double, val b: Double, val c: Double, val d: Double, val tx: Double, val ty: Double) {
    public fun apply(x: Double, y: Double): PixelPoint = PixelPoint(a * x + c * y + tx, b * x + d * y + ty)

    /** `this` after [first]: `this.apply(first.apply(p))`. */
    public fun after(first: Affine2D): Affine2D = Affine2D(
        a = a * first.a + c * first.b,
        b = b * first.a + d * first.b,
        c = a * first.c + c * first.d,
        d = b * first.c + d * first.d,
        tx = a * first.tx + c * first.ty + tx,
        ty = b * first.tx + d * first.ty + ty,
    )

    /** Row-major 3x3 as `android.graphics.Matrix.setValues` takes it. */
    public fun toMatrixValues(): DoubleArray = doubleArrayOf(a, c, tx, b, d, ty, 0.0, 0.0, 1.0)

    public fun toList(): List<Double> = listOf(a, b, c, d, tx, ty)

    public companion object {
        public val IDENTITY: Affine2D = Affine2D(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

        public fun scale(sx: Double, sy: Double): Affine2D = Affine2D(sx, 0.0, 0.0, sy, 0.0, 0.0)

        public fun translate(tx: Double, ty: Double): Affine2D = Affine2D(1.0, 0.0, 0.0, 1.0, tx, ty)

        /** Clockwise quarter turn of a `width x height` buffer, in continuous pixel coordinates. */
        public fun rotation(turn: QuarterTurn, width: Double, height: Double): Affine2D = when (turn) {
            QuarterTurn.R0 -> IDENTITY
            QuarterTurn.R90 -> Affine2D(0.0, 1.0, -1.0, 0.0, height, 0.0) // (x, y) -> (h - y, x)
            QuarterTurn.R180 -> Affine2D(-1.0, 0.0, 0.0, -1.0, width, height) // (x, y) -> (w - x, h - y)
            QuarterTurn.R270 -> Affine2D(0.0, -1.0, 1.0, 0.0, 0.0, width) // (x, y) -> (y, w - x)
        }

        public fun fromList(v: List<Double>): Affine2D = Affine2D(v[0], v[1], v[2], v[3], v[4], v[5])
    }
}

/** Integer buffer size. */
public data class BufferSize(val width: Int, val height: Int) {
    public fun rotated(turn: QuarterTurn): BufferSize = if (turn.swapsAxes) BufferSize(height, width) else this
}

/** Rotates a point of a `size` buffer clockwise by [turn]; the result is in the rotated buffer. */
public fun rotatePixel(p: PixelPoint, size: BufferSize, turn: QuarterTurn): PixelPoint {
    val w = size.width.toDouble()
    val h = size.height.toDouble()
    return when (turn) {
        QuarterTurn.R0 -> p
        QuarterTurn.R90 -> PixelPoint(h - p.y, p.x)
        QuarterTurn.R180 -> PixelPoint(w - p.x, h - p.y)
        QuarterTurn.R270 -> PixelPoint(p.y, w - p.x)
    }
}

/** Rotates a normalised point clockwise by [turn] (the buffer size cancels out). */
public fun rotateNormalized(p: NormalizedPoint, turn: QuarterTurn): NormalizedPoint = when (turn) {
    QuarterTurn.R0 -> p
    QuarterTurn.R90 -> NormalizedPoint(1 - p.y, p.x)
    QuarterTurn.R180 -> NormalizedPoint(1 - p.x, 1 - p.y)
    QuarterTurn.R270 -> NormalizedPoint(p.y, 1 - p.x)
}

/**
 * One analysis or capture frame as CameraX delivers it: the sensor buffer size and
 * `ImageInfo.rotationDegrees`. Everything the adapters need to put pixels and coordinates into the
 * engine's detector space, and back out to the screen.
 */
public data class FrameGeometry(val sensor: BufferSize, val rotationDegrees: Int) {
    init {
        require(rotationDegrees % 90 == 0) { "rotationDegrees must be a multiple of 90" }
    }

    /** CameraX's rotation to upright. */
    public val toUpright: QuarterTurn get() = QuarterTurn.fromDegrees(rotationDegrees)

    /** Clockwise turn from the sensor buffer to the detector-space buffer: `rotationDegrees - 90`. */
    public val sensorToDetector: QuarterTurn get() = QuarterTurn.fromDegrees(rotationDegrees - 90)

    /** Size of the detector-space buffer: the sensor size, swapped when [sensorToDetector] is a quarter turn. */
    public val detector: BufferSize get() = sensor.rotated(sensorToDetector)

    /** Size of the upright picture (the detector buffer turned once clockwise). */
    public val upright: BufferSize get() = detector.rotated(QuarterTurn.R90)

    /** True when the sensor buffer already is in detector orientation and no pixel rotation is needed. */
    public val isDetectorNative: Boolean get() = sensorToDetector == QuarterTurn.R0

    /** Sensor pixels to detector-space pixels. */
    public val sensorToDetectorPixels: Affine2D
        get() = Affine2D.rotation(sensorToDetector, sensor.width.toDouble(), sensor.height.toDouble())

    /** Sensor pixels to normalised detector space (the engine's input space). */
    public val sensorToDetectorNormalized: Affine2D
        get() = Affine2D.scale(1.0 / detector.width, 1.0 / detector.height).after(sensorToDetectorPixels)

    /** Normalised detector space to normalised upright space: the engine's `(1 - y, x)`. */
    public val detectorToUprightNormalized: Affine2D get() = DETECTOR_TO_UPRIGHT

    public fun sensorPixelToDetector(p: PixelPoint): NormalizedPoint {
        val q = sensorToDetectorNormalized.apply(p.x, p.y)
        return NormalizedPoint(q.x, q.y)
    }

    public companion object {
        public val DETECTOR_TO_UPRIGHT: Affine2D = Affine2D(0.0, 1.0, -1.0, 0.0, 1.0, 0.0)
    }
}

/** How the preview view scales the camera picture (CameraX `PreviewView.ScaleType`, centre variants). */
public enum class PreviewScale { FILL_CENTER, FIT_CENTER }

/**
 * Upright normalised coordinates to view pixels, for 2-D overlays (tag markers, the reticle).
 * Display only: nothing measured passes through this. Assumes the preview shows the same field of
 * view as the analysis stream (both are bound at 4:3); see the field checklist.
 */
public data class PreviewMapping(val upright: BufferSize, val viewWidth: Double, val viewHeight: Double, val scale: PreviewScale = PreviewScale.FILL_CENTER) {
    public val transform: Affine2D
        get() {
            val iw = upright.width.toDouble()
            val ih = upright.height.toDouble()
            val s = when (scale) {
                PreviewScale.FILL_CENTER -> maxOf(viewWidth / iw, viewHeight / ih)
                PreviewScale.FIT_CENTER -> minOf(viewWidth / iw, viewHeight / ih)
            }
            val dx = (viewWidth - iw * s) / 2
            val dy = (viewHeight - ih * s) / 2
            return Affine2D(iw * s, 0.0, 0.0, ih * s, dx, dy)
        }

    public fun toView(p: NormalizedPoint): PixelPoint = transform.apply(p.x, p.y)

    /** Detector space straight to the view. */
    public fun detectorToView(p: NormalizedPoint): PixelPoint = toView(p.upright)
}

/** A detector-space rectangle in upright space (the corners through `(1 - y, x)`), e.g. photo-count boxes on the upright upload. */
public fun com.timbereye.capture.NormalizedRect.toUpright(): com.timbereye.capture.NormalizedRect =
    com.timbereye.capture.NormalizedRect(1 - (y + height), x, height, width)
