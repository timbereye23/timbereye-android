// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.CenterLogSelector
import com.timbereye.capture.CropGeometry
import com.timbereye.capture.DetectedLog
import com.timbereye.capture.DoubleZoom
import com.timbereye.capture.LogBox
import com.timbereye.capture.LogDetector
import com.timbereye.capture.LogEstimate
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.QRTagScale
import com.timbereye.capture.TagRead

/**
 * A pixel buffer in DETECTOR orientation (see `Orientation.kt`). The Android implementation wraps a
 * `Bitmap`; tests use a size-only fake. [crop] copies an integer rectangle into a new buffer, as the
 * iPhone's vImage crop does.
 */
public interface PixelBuffer {
    public val width: Int
    public val height: Int

    public fun crop(x: Int, y: Int, width: Int, height: Int): PixelBuffer

    /** Frees native memory early (bitmaps on 2 GB phones). Idempotent. */
    public fun release()
}

/** Reads QR tags in a buffer; corners in that buffer's detector space (via [MlKitCornerMapping]). */
public fun interface TagReader<in B> {
    public fun read(buffer: B): List<TagRead>
}

/** Receives every intermediate of a measurement for the debug trace. Default: drop everything. */
public interface MeasurementObserver {
    public fun detectorCall(step: Int, inputSize: BufferSize, boxes: List<LogBox>) {}

    public fun cropRequested(request: DoubleZoom.CropRequest) {}

    public fun tagsRead(step: Int, bufferSize: BufferSize, tags: List<TagRead>) {}

    public companion object {
        public val NONE: MeasurementObserver = object : MeasurementObserver {}
    }
}

/**
 * The QR-scale capture of one frame (capability 2), composed only of engine pieces and in the
 * iPhone's order (`SawlogMeasurementCamera.process`, QR branch; the extraction notes section 1):
 *
 * 1. detect on the frame, choose the centre log (`CenterLogSelector`);
 * 2. `DoubleZoom.run` with real crops: step 1 crops the frame, step 2 crops the step-1 crop;
 *    `WholeBuffer` hands over the uncropped parent (D6); each crop is re-detected;
 * 3. read tags in the final crop, `QRTagScale.chooseTag` (first tag only, D4; head-on; inside the log);
 * 4. `QRScaleEstimator.estimate` on the final crop's log.
 *
 * No duplicate or outlier check: the iPhone has none in QR mode; the per-session tag rule is the
 * coordinator's ([CaptureCoordinator]).
 */
public class QRScalePipeline<B : PixelBuffer>(
    private val detector: LogDetector<B>,
    private val tagReader: TagReader<B>,
    private val tagSideCm: Double = QRTagScale.LEGACY_TAG_SIDE_CM,
    private val selector: CenterLogSelector = CenterLogSelector.LEGACY,
    private val zoom: DoubleZoom = DoubleZoom.LEGACY,
) {
    public enum class Failure(public val raw: String) {
        NO_LOG("no_log"),
        FIRST_DETECTION_FAILED("first_detection_failed"),
        SECOND_DETECTION_FAILED("second_detection_failed"),
        LOG_TOO_SMALL("log_too_small"),
        LOG_ON_EDGE("log_on_edge"),
        NO_TAG("no_tag"),
        TAG_NOT_HEAD_ON("tag_not_head_on"),
        TAG_NOT_IN_LOG("tag_not_in_log"),
    }

    public sealed class Result {
        /** Measured. The caller owns [finalCrop] (the buffer that is uploaded) and must release it. */
        public class Measured(
            public val estimate: LogEstimate,
            public val finalCrop: PixelBuffer,
            public val zoom: DoubleZoom.Success,
            public val tags: List<TagRead>,
        ) : Result()

        public class Failed(public val failure: Failure) : Result()
    }

    public fun measure(frame: B, observer: MeasurementObserver = MeasurementObserver.NONE): Result {
        val frameSize = BufferSize(frame.width, frame.height)
        val boxes = detector.detect(frame)
        observer.detectorCall(0, frameSize, boxes)
        val center = selector.select(boxes) ?: return Result.Failed(Failure.NO_LOG)
        val detection = DetectedLog(center, PixelSize(frame.width.toDouble(), frame.height.toDouble()))

        // Buffers produced by the crop steps, indexed by step; released unless handed to the caller.
        val buffers = arrayOfNulls<PixelBuffer>(3)
        buffers[0] = frame
        val owned = ArrayList<PixelBuffer>()
        fun releaseOwned(keep: PixelBuffer?) {
            for (b in owned) if (b !== keep) b.release()
        }

        // The score of the centre-log box chosen in the most recent detection step: the crop the log is measured on.
        var lastBoxScore: Float? = null
        val outcome = try {
            zoom.run(detection.bufferSize, detection.pixelRect) { request ->
                observer.cropRequested(request)
                @Suppress("UNCHECKED_CAST")
                val parent = buffers[request.step - 1] as B
                val child: PixelBuffer = when (val c = request.crop) {
                    is CropGeometry.PixelCrop.Crop -> parent.crop(c.x, c.y, c.width, c.height).also { owned.add(it) }
                    CropGeometry.PixelCrop.WholeBuffer -> parent
                }
                buffers[request.step] = child
                @Suppress("UNCHECKED_CAST")
                val found = detector.detect(child as B)
                observer.detectorCall(request.step, BufferSize(child.width, child.height), found)
                selector.select(found)?.also { lastBoxScore = it.confidence }?.rect
            }
        } catch (t: Throwable) {
            releaseOwned(null)
            throw t
        }
        val success = when (outcome) {
            is DoubleZoom.Outcome.Failed -> {
                releaseOwned(null)
                return Result.Failed(
                    when (outcome.failure) {
                        DoubleZoom.Failure.FIRST_DETECTION_FAILED -> Failure.FIRST_DETECTION_FAILED
                        DoubleZoom.Failure.SECOND_DETECTION_FAILED -> Failure.SECOND_DETECTION_FAILED
                        DoubleZoom.Failure.LOG_TOO_SMALL -> Failure.LOG_TOO_SMALL
                        DoubleZoom.Failure.LOG_ON_EDGE -> Failure.LOG_ON_EDGE
                    },
                )
            }
            is DoubleZoom.Outcome.Ok -> outcome.result
        }
        val finalBuffer = buffers[2]!!
        @Suppress("UNCHECKED_CAST")
        val tags = try {
            tagReader.read(finalBuffer as B)
        } catch (t: Throwable) {
            releaseOwned(null)
            throw t
        }
        observer.tagsRead(2, BufferSize(finalBuffer.width, finalBuffer.height), tags)
        val log = success.measuredLog
        val choice = QRTagScale.chooseTag(tags, log.rect)
        val tag = choice.tag
        if (choice.choice != QRTagScale.TagChoice.ACCEPTED || tag == null) {
            releaseOwned(null)
            return Result.Failed(
                when (choice.choice) {
                    QRTagScale.TagChoice.NOT_HEAD_ON -> Failure.TAG_NOT_HEAD_ON
                    QRTagScale.TagChoice.NOT_IN_LOG -> Failure.TAG_NOT_IN_LOG
                    else -> Failure.NO_TAG
                },
            )
        }
        val estimate = QRScaleEstimator.estimate(log, tag, tagSideCm, detectionConfidence = lastBoxScore?.let { it.toString().toDouble() })
        // If both steps fell back to WholeBuffer the final buffer is the frame itself; the caller
        // releases the frame separately, so hand over a buffer the caller may release either way.
        val handed = if (finalBuffer === frame) frame.crop(0, 0, frame.width, frame.height) else finalBuffer
        releaseOwned(finalBuffer)
        return Result.Measured(estimate, handed, success, tags)
    }
}

/**
 * Frame-level tag feedback for the targeting overlay (display only; nothing measured). Uses the
 * engine's own head-on test so "Hold the tag square to the camera" appears exactly when the capture
 * would refuse the tag for that reason.
 */
public object TagTargeting {
    public enum class Status { NO_TAG, TAG_NOT_HEAD_ON, TAG_READY, TAG_ALREADY_USED }

    public data class Feedback(val status: Status, val tag: TagRead?, val metersPerUnitInFrame: Double?, val logBox: NormalizedRect? = null)

    /** [isUnused] is the session's per-tag rule (a tag measures one log per scan). */
    public fun assess(tags: List<TagRead>, isUnused: (String) -> Boolean = { true }, logBox: NormalizedRect? = null): Feedback {
        val tag = tags.firstOrNull() ?: return Feedback(Status.NO_TAG, null, null, logBox)
        val scale = QRTagScale.metersPerUnit(tag)
        if (!isUnused(tag.payload)) return Feedback(Status.TAG_ALREADY_USED, tag, scale, logBox)
        if (!QRTagScale.isHeadOn(tag)) return Feedback(Status.TAG_NOT_HEAD_ON, tag, scale, logBox)
        return Feedback(Status.TAG_READY, tag, scale, logBox)
    }
}
