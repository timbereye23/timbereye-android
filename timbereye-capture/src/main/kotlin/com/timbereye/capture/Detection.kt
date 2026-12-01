// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.

package com.timbereye.capture

/** Identity of the detector model that produced a box. Every measurement records `id@version`. */
public data class ModelDescriptor(
    val id: String,
    val version: String,
    /** Hex SHA-256 of the model archive as downloaded, or null for test stubs. */
    val sha256: String? = null,
    /** SPDX licence identifier of the weights. */
    val licence: String? = null,
    val inputWidth: Int? = null,
    val inputHeight: Int? = null,
) {
    /** `id@version`, the form stored in provenance. */
    public val reference: String get() = "$id@$version"
}

/** One detected object, in detector space (see `Geometry.kt`). */
public data class LogBox(
    val rect: NormalizedRect,
    /** Kept as `Float`: the gate compares it against 0.55 in single precision. */
    val confidence: Float,
    val label: String = "log",
)

/**
 * The engine's only dependency on a detector (spec 4.3). `Frame` is whatever the host's camera
 * pipeline hands over (a `Bitmap`, an `Image`, a byte buffer); the engine never looks inside it.
 * Boxes must be in detector space of the buffer handed in (sensor orientation, top-left origin).
 */
public interface LogDetector<in Frame> {
    public val model: ModelDescriptor

    public fun detect(frame: Frame): List<LogBox>
}

/** Selection of the single "center log" from a detector's boxes (legacy `formatResult`). */
public data class CenterLogSelector(
    /** Label a box must carry. Legacy: `"log"`. */
    val label: String = "log",
    /** Strict lower bound on confidence, compared in `Float`. Legacy: 0.55. */
    val minimumConfidence: Float = 0.55f,
    /** Box midpoint must lie strictly inside (low, high) on both axes. Legacy: 0.30, 0.70. */
    val targetLow: Double = 0.30,
    val targetHigh: Double = 0.70,
) {
    /** The widest qualifying box (first in input order on ties), or null. */
    public fun select(boxes: List<LogBox>): LogBox? {
        var best: LogBox? = null
        for (box in boxes) {
            if (box.label != label || !(box.confidence > minimumConfidence)) continue
            val m = box.rect.center
            if (!(m.x > targetLow && m.x < targetHigh && m.y > targetLow && m.y < targetHigh)) continue
            if (best == null || box.rect.width > best.rect.width) best = box
        }
        return best
    }

    public companion object {
        /** The shipped YOLOv5m's gate: 0.55. Kept for the parity vectors and trace replays. */
        public val LEGACY: CenterLogSelector = CenterLogSelector()

        /**
         * The centre-log gate for `timbereye-log-detector` 1.0.0 (YOLOX-s 960, and its 640 fallback): 0.50.
         * the log detector release, "Confidence gate for centre-log selection" (and the log detector release):
         * chosen on the detector's validation sawlogs; the server's `thresholds.recommended_confidence` is 0.5.
         * Compared strictly, as the legacy gate is. Only the gate changes: the recorded confidence stays the
         * constant 0.55 (D5, [DetectedLog.recordedConfidence]).
         */
        public const val LOG_DETECTOR_1_CONFIDENCE_GATE: Float = 0.50f

        /** [LEGACY] with the [LOG_DETECTOR_1_CONFIDENCE_GATE]: the capture path's selector for `timbereye-log-detector` 1.x. */
        public val LOG_DETECTOR_1: CenterLogSelector = CenterLogSelector(minimumConfidence = LOG_DETECTOR_1_CONFIDENCE_GATE)

        /**
         * The selector for the model that produces the boxes: [LOG_DETECTOR_1] for `timbereye-log-detector` and
         * `timbereye-log-detector-640` at major version 1, else [LEGACY] (a development model opened from a file, any
         * other model).
         */
        public fun forModel(model: ModelDescriptor): CenterLogSelector =
            if ((model.id == "timbereye-log-detector" || model.id == "timbereye-log-detector-640") && model.version.substringBefore('.') == "1") LOG_DETECTOR_1 else LEGACY
    }
}

/** A selected log in a particular buffer: the legacy `SawlogObjectDetectionResult`. */
public data class DetectedLog(
    val rect: NormalizedRect,
    val bufferSize: PixelSize,
    /** The legacy code records the constant 0.55, not the box's confidence (D5). */
    val recordedConfidence: Float = 0.55f,
    val boxConfidence: Float = 0.55f,
) {
    public constructor(box: LogBox, bufferSize: PixelSize, recordedConfidence: Float = 0.55f) :
        this(box.rect, bufferSize, recordedConfidence, box.confidence)

    /** The rectangle in buffer pixels. */
    public val pixelRect: PixelRect get() = rect.scaledBy(bufferSize)

    /** The two diameter lines in upright space. */
    public val diameterLines: DiameterLines get() = DiameterLines.of(rect)
}

/** Two diameter lines, each a pair of points, in upright space. */
public data class DiameterLines(val one: List<NormalizedPoint>, val two: List<NormalizedPoint>) {
    public companion object {
        /** `SawlogPointUtils.diametersPoints`. */
        public fun of(rect: NormalizedRect): DiameterLines {
            val topMid = NormalizedPoint(1 - rect.midY, rect.minX)
            val bottomMid = NormalizedPoint(1 - rect.midY, rect.maxX)
            val leftMid = NormalizedPoint(1 - rect.minY, rect.midX)
            val rightMid = NormalizedPoint(1 - rect.maxY, rect.midX)
            return DiameterLines(listOf(topMid, bottomMid), listOf(leftMid, rightMid))
        }
    }
}
