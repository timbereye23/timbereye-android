// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.DoubleZoom
import com.timbereye.capture.CropGeometry
import com.timbereye.capture.LogBox
import com.timbereye.capture.TagRead
import com.timbereye.json.IsoDates

/** Receives ML Kit's raw answers before mapping (for the trace). */
public fun interface RawBarcodeSink {
    public fun barcode(step: Int, buffer: BufferSize, bufferToDetector: QuarterTurn, payload: String?, corners: List<PixelPoint>?, boundingBox: List<Int>?)
}

/**
 * Collects one capture's intermediates while [QRScalePipeline.measure] runs and builds the
 * [CaptureTrace]. Debug builds only; costs a few kilobytes per capture besides the PNG.
 */
public class TraceCollector(private val frame: FrameGeometry, private val mode: String, private val device: Map<String, String>) :
    MeasurementObserver, RawBarcodeSink {
    private val calls = ArrayList<CaptureTrace.DetectorCall>()
    private val crops = ArrayList<CaptureTrace.Crop>()
    private val barcodes = ArrayList<CaptureTrace.Barcode>()

    /** The step the next raw barcode belongs to (the pipeline reads tags in the final crop, step 2). */
    @Volatile
    public var currentStep: Int = 2

    override fun detectorCall(step: Int, inputSize: BufferSize, boxes: List<LogBox>) {
        calls.add(CaptureTrace.DetectorCall(step, inputSize, boxes))
    }

    override fun cropRequested(request: DoubleZoom.CropRequest) {
        val r = request.rect
        val c = (request.crop as? CropGeometry.PixelCrop.Crop)?.let { listOf(it.x, it.y, it.width, it.height) }
        crops.add(
            CaptureTrace.Crop(
                request.step, BufferSize(request.parentSize.width.toInt(), request.parentSize.height.toInt()),
                listOf(r.x, r.y, r.width, r.height), request.offset, c,
            ),
        )
    }

    private var finalTags: List<TagRead> = emptyList()

    override fun tagsRead(step: Int, bufferSize: BufferSize, tags: List<TagRead>) {
        if (step == 2) finalTags = tags
    }

    override fun barcode(step: Int, buffer: BufferSize, bufferToDetector: QuarterTurn, payload: String?, corners: List<PixelPoint>?, boundingBox: List<Int>?) {
        barcodes.add(CaptureTrace.Barcode(if (step >= 0) step else currentStep, buffer, bufferToDetector.degrees, payload, corners, boundingBox))
    }

    public fun build(
        frameFile: String?,
        detectorModel: String?,
        result: QRScalePipeline.Result?,
        upload: CaptureTrace.Upload?,
        uprightToView: Affine2D? = null,
        tagSideCm: Double = com.timbereye.capture.QRTagScale.LEGACY_TAG_SIDE_CM,
        nowMillis: Long = System.currentTimeMillis(),
    ): CaptureTrace {
        val engine = when (result) {
            is QRScalePipeline.Result.Measured -> {
                val e = result.estimate
                CaptureTrace.Engine(
                    tag = e.tag, measuredRect = e.measuredRect,
                    cropSize = BufferSize(result.finalCrop.width, result.finalCrop.height), tagSideCm = tagSideCm, failure = null,
                    metersPerUnit = e.scale.metersPerUnit, diameterOneM = e.diameterOneMeters, diameterTwoM = e.diameterTwoMeters,
                    tagPointsUpright = e.tagCorners,
                )
            }
            is QRScalePipeline.Result.Failed -> CaptureTrace.Engine(finalTags.firstOrNull(), null, null, tagSideCm, result.failure.raw, null, null, null, null)
            null -> null
        }
        return CaptureTrace(
            capturedAt = IsoDates.format(nowMillis), device = device, mode = mode,
            frame = CaptureTrace.Frame(
                frameFile, frame.sensor, frame.rotationDegrees, frame.detector, frame.sensorToDetectorNormalized,
                frame.detectorToUprightNormalized, uprightToView,
            ),
            barcodes = barcodes.toList(), detectorModel = detectorModel, detectorCalls = calls.toList(), crops = crops.toList(),
            engine = engine, upload = upload,
        )
    }
}
