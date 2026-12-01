// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture

/**
 * Crop and zoom geometry (capabilities 1 and 2: "double-zoom crop"). Pixel copying is not here;
 * the host supplies the actual crop through the function handed to [DoubleZoom.run].
 */
public object CropGeometry {
    /** A square on the rectangle's centre whose side is the longer side times `1 + offset`. */
    public fun offsetSquare(rect: PixelRect, offset: Double): PixelRect {
        var cropSize = rect.width
        if (rect.height > rect.width) cropSize = rect.height
        cropSize *= (1 + offset)
        val newMinX = rect.midX - (cropSize / 2)
        val newMinY = rect.midY - (cropSize / 2)
        return PixelRect(newMinX, newMinY, cropSize, cropSize)
    }

    /** What the legacy pixel crop does. */
    public sealed class PixelCrop {
        /** Copy this integer rectangle (origin and size truncated toward zero) into a new buffer. */
        public data class Crop(val x: Int, val y: Int, val width: Int, val height: Int) : PixelCrop()

        /** The square leaves the buffer: the legacy code returns the WHOLE buffer uncropped (D6). */
        public object WholeBuffer : PixelCrop()

        public fun resultSize(parent: PixelSize): PixelSize = when (this) {
            is Crop -> PixelSize(width.toDouble(), height.toDouble())
            WholeBuffer -> parent
        }
    }

    /** The crop for a detection rectangle; safe only when the square lies strictly inside the buffer. */
    public fun pixelCrop(bufferSize: PixelSize, rect: PixelRect, offset: Double): PixelCrop {
        val r = offsetSquare(rect, offset)
        if (!isSafe(bufferSize, r)) return PixelCrop.WholeBuffer
        return PixelCrop.Crop(r.minX.toInt(), r.minY.toInt(), r.width.toInt(), r.height.toInt())
    }

    /** `cropIsSafe`: strict containment. */
    public fun isSafe(bufferSize: PixelSize, rect: PixelRect): Boolean {
        if (!(rect.minX > 0)) return false
        if (!(rect.minY > 0)) return false
        if (!(rect.width + rect.minX < bufferSize.width)) return false
        if (!(rect.height + rect.minY < bufferSize.height)) return false
        return true
    }

    /**
     * The rectangle used to map coordinates back to the parent: the FRACTIONAL square, while the
     * pixel crop truncates to integers (D6).
     */
    public fun mappingRect(bufferSize: PixelSize, rect: PixelRect, offset: Double): PixelRect {
        val proposed = offsetSquare(rect, offset)
        if (proposed.minX <= 0 || proposed.minY <= 0 || proposed.maxX >= bufferSize.width || proposed.maxY >= bufferSize.height) {
            return PixelRect(0.0, 0.0, bufferSize.width, bufferSize.height)
        }
        return proposed
    }

    /** A rectangle normalised to a crop, re-expressed normalised to the crop's parent. */
    public fun mapNormalizedRect(child: NormalizedRect, cropRectInParent: PixelRect, parentSize: PixelSize): NormalizedRect {
        val crop = cropRectInParent
        if (parentSize.width <= 0 || parentSize.height <= 0) return child
        val minX = (crop.minX + child.minX * crop.width) / parentSize.width
        val minY = (crop.minY + child.minY * crop.height) / parentSize.height
        val width = (child.width * crop.width) / parentSize.width
        val height = (child.height * crop.height) / parentSize.height
        return NormalizedRect(minX, minY, width, height)
    }
}

/** Quality gates on the final crop (legacy `ZoomUtils.logCorrectlyCropped`). */
public data class CropGates(
    /** Log box must exceed this fraction of the crop in width AND height. Legacy: 0.7. */
    val minimumLogFraction: Double = 0.7,
    /** Edge margin. Legacy: 0.005 / 0.995. */
    val edgeMargin: Double = 0.005,
) {
    public enum class Failure(public val raw: String) { LOG_TOO_SMALL("log_too_small"), LOG_ON_EDGE("log_on_edge") }

    /**
     * Null when the crop passes. Reproduces the legacy condition, which checks `minX < 0.995`
     * where `maxX < 0.995` was presumably meant (D3): the right edge is never tested.
     */
    public fun check(rect: NormalizedRect): Failure? {
        if (!(rect.width > minimumLogFraction && rect.height > minimumLogFraction)) return Failure.LOG_TOO_SMALL
        if (!(rect.minX > edgeMargin)) return Failure.LOG_ON_EDGE
        if (!(rect.minX < 1 - edgeMargin)) return Failure.LOG_ON_EDGE
        if (!(rect.minY > edgeMargin)) return Failure.LOG_ON_EDGE
        if (!(rect.maxY < 1 - edgeMargin)) return Failure.LOG_ON_EDGE
        return null
    }

    public companion object {
        public val LEGACY: CropGates = CropGates()
    }
}

/**
 * The two-step zoom: crop the frame around the detection with a 20 % margin, re-detect, crop
 * again with a 10 % margin, re-detect, then gate.
 */
public data class DoubleZoom(
    val firstOffset: Double = 0.2,
    val secondOffset: Double = 0.1,
    val gates: CropGates = CropGates.LEGACY,
) {
    /** One crop request handed to the host. */
    public data class CropRequest(
        /** 1 or 2. */
        val step: Int,
        val parentSize: PixelSize,
        val rect: PixelRect,
        val offset: Double,
        val crop: CropGeometry.PixelCrop,
        /** Size of the buffer the host must hand to the detector. */
        val cropSize: PixelSize,
    )

    public data class Step(
        val request: CropRequest,
        /** Rectangle used for mapping back to the parent. */
        val mappingRect: PixelRect,
        /** Centre log found in the crop. */
        val log: DetectedLog,
    )

    public data class Success(
        val first: Step,
        val second: Step,
        /** The final log rectangle re-expressed in the original frame. */
        val measuredRectInFrame: NormalizedRect,
    ) {
        /** The final log in its crop: this is what is measured. */
        public val measuredLog: DetectedLog get() = second.log
    }

    public enum class Failure(public val raw: String) {
        FIRST_DETECTION_FAILED("first_detection_failed"),
        SECOND_DETECTION_FAILED("second_detection_failed"),
        LOG_TOO_SMALL("log_too_small"),
        LOG_ON_EDGE("log_on_edge"),
    }

    public sealed class Outcome {
        public data class Ok(val result: Success) : Outcome()
        public data class Failed(val failure: Failure) : Outcome()
    }

    /**
     * Runs the zoom. [detectCenterLog] performs the crop described by the request and returns the
     * centre log's normalised rectangle in the crop (or null when none is found).
     */
    public fun run(
        frameSize: PixelSize,
        detection: PixelRect,
        detectCenterLog: (CropRequest) -> NormalizedRect?,
    ): Outcome {
        fun step(n: Int, parent: PixelSize, rect: PixelRect, offset: Double): Step? {
            val crop = CropGeometry.pixelCrop(parent, rect, offset)
            val request = CropRequest(n, parent, rect, offset, crop, crop.resultSize(parent))
            val found = detectCenterLog(request) ?: return null
            return Step(
                request, CropGeometry.mappingRect(parent, rect, offset),
                DetectedLog(found, request.cropSize),
            )
        }
        val first = step(1, frameSize, detection, firstOffset) ?: return Outcome.Failed(Failure.FIRST_DETECTION_FAILED)
        val second = step(2, first.request.cropSize, first.log.pixelRect, secondOffset)
            ?: return Outcome.Failed(Failure.SECOND_DETECTION_FAILED)
        val gate = gates.check(second.log.rect)
        if (gate != null) {
            return Outcome.Failed(if (gate == CropGates.Failure.LOG_TOO_SMALL) Failure.LOG_TOO_SMALL else Failure.LOG_ON_EDGE)
        }
        val inFirst = CropGeometry.mapNormalizedRect(second.log.rect, second.mappingRect, first.request.cropSize)
        val inFrame = CropGeometry.mapNormalizedRect(inFirst, first.mappingRect, frameSize)
        return Outcome.Ok(Success(first, second, inFrame))
    }

    public companion object {
        public val LEGACY: DoubleZoom = DoubleZoom()
    }
}
