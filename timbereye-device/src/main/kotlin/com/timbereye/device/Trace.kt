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
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.QRTagScale
import com.timbereye.capture.TagRead
import com.timbereye.json.Json

/**
 * One capture as recorded on a phone by the debug trace recorder (the device notes). The
 * pixels live next to the JSON (`frame.png`, lossless, detector orientation; `upload.jpg`, the exact
 * uploaded bytes). Everything needed to re-run the corner mapping and the engine off-device is here.
 */
public data class CaptureTrace(
    val capturedAt: String,
    val device: Map<String, String>,
    val mode: String,
    val frame: Frame,
    val barcodes: List<Barcode>,
    val detectorModel: String?,
    val detectorCalls: List<DetectorCall>,
    val crops: List<Crop>,
    val engine: Engine?,
    val upload: Upload?,
) {
    public data class Frame(
        val file: String?,
        val sensor: BufferSize,
        val rotationDegrees: Int,
        val detector: BufferSize,
        val sensorToDetector: Affine2D,
        val detectorToUpright: Affine2D,
        val uprightToView: Affine2D?,
    )

    /** One ML Kit observation as returned: [rawCorners] in pixels of the buffer handed over with rotation 0. */
    public data class Barcode(
        val step: Int,
        val buffer: BufferSize,
        val bufferToDetectorDegrees: Int,
        val payload: String?,
        val rawCorners: List<PixelPoint>?,
        val rawBoundingBox: List<Int>?,
    )

    public data class DetectorCall(val step: Int, val input: BufferSize, val boxes: List<LogBox>)

    public data class Crop(val step: Int, val parent: BufferSize, val rect: List<Double>, val offset: Double, val crop: List<Int>?)

    public data class Engine(
        val tag: TagRead?,
        val measuredRect: NormalizedRect?,
        val cropSize: BufferSize?,
        val tagSideCm: Double,
        val failure: String?,
        val metersPerUnit: Double?,
        val diameterOneM: Double?,
        val diameterTwoM: Double?,
        val tagPointsUpright: List<NormalizedPoint>?,
    )

    public data class Upload(val file: String, val sha256: String, val bytes: Int, val width: Int, val height: Int, val jpegPolicy: String)

    public fun toJson(): String = Json.write(toTree())

    public fun toTree(): Map<String, Any?> = mapOf(
        "schema" to SCHEMA,
        "captured_at" to capturedAt,
        "device" to device,
        "mode" to mode,
        "frame" to mapOf(
            "file" to frame.file, "sensor" to size(frame.sensor), "rotation_degrees" to frame.rotationDegrees.toLong(),
            "detector" to size(frame.detector), "sensor_to_detector" to frame.sensorToDetector.toList(),
            "detector_to_upright" to frame.detectorToUpright.toList(), "upright_to_view" to frame.uprightToView?.toList(),
        ),
        "barcodes" to barcodes.map { b ->
            mapOf(
                "step" to b.step.toLong(), "buffer" to size(b.buffer), "buffer_to_detector_degrees" to b.bufferToDetectorDegrees.toLong(),
                "payload" to b.payload, "raw_corners" to b.rawCorners?.map { listOf(it.x, it.y) },
                "raw_bounding_box" to b.rawBoundingBox?.map { it.toLong() },
            )
        },
        "detector" to mapOf(
            "model" to detectorModel,
            "calls" to detectorCalls.map { c ->
                mapOf("step" to c.step.toLong(), "input" to size(c.input), "boxes" to c.boxes.map(::box))
            },
        ),
        "crops" to crops.map { c ->
            mapOf("step" to c.step.toLong(), "parent" to size(c.parent), "rect" to c.rect, "offset" to c.offset, "crop" to c.crop?.map { it.toLong() })
        },
        "engine" to engine?.let { e ->
            mapOf(
                "tag" to e.tag?.let(::tag), "measured_rect" to e.measuredRect?.toArray()?.toList(), "crop_size" to e.cropSize?.let(::size),
                "tag_side_cm" to e.tagSideCm, "failure" to e.failure, "m_per_unit" to e.metersPerUnit,
                "diameter_one_m" to e.diameterOneM, "diameter_two_m" to e.diameterTwoM,
                "tag_points_upright" to e.tagPointsUpright?.map { listOf(it.x, it.y) },
            )
        },
        "upload" to upload?.let { u ->
            mapOf("file" to u.file, "sha256" to u.sha256, "bytes" to u.bytes.toLong(), "width" to u.width.toLong(), "height" to u.height.toLong(), "jpeg_policy" to u.jpegPolicy)
        },
    )

    public companion object {
        public const val SCHEMA: String = "timbereye.device-trace/v1"

        private fun size(s: BufferSize): List<Long> = listOf(s.width.toLong(), s.height.toLong())

        private fun box(b: LogBox): Map<String, Any?> = mapOf("rect" to b.rect.toArray().toList(), "confidence" to b.confidence.toDouble(), "label" to b.label)

        private fun tag(t: TagRead): Map<String, Any?> = mapOf(
            "payload" to t.payload, "tl" to pt(t.topLeft), "tr" to pt(t.topRight), "br" to pt(t.bottomRight), "bl" to pt(t.bottomLeft),
        )

        private fun pt(p: NormalizedPoint): List<Double> = listOf(p.x, p.y)

        public fun parse(text: String): CaptureTrace {
            val r = Json.parse(text) as Map<*, *>
            require(r["schema"] == SCHEMA) { "not a $SCHEMA document" }
            val f = r["frame"] as Map<*, *>
            val det = r["detector"] as? Map<*, *>
            return CaptureTrace(
                capturedAt = r["captured_at"] as String,
                device = (r["device"] as? Map<*, *>)?.entries?.associate { it.key as String to it.value.toString() } ?: emptyMap(),
                mode = r["mode"] as String,
                frame = Frame(
                    file = f["file"] as? String, sensor = bsize(f["sensor"]), rotationDegrees = num(f["rotation_degrees"]).toInt(),
                    detector = bsize(f["detector"]), sensorToDetector = Affine2D.fromList(nums(f["sensor_to_detector"])),
                    detectorToUpright = Affine2D.fromList(nums(f["detector_to_upright"])),
                    uprightToView = f["upright_to_view"]?.let { Affine2D.fromList(nums(it)) },
                ),
                barcodes = list(r["barcodes"]).map { b ->
                    b as Map<*, *>
                    Barcode(
                        step = num(b["step"]).toInt(), buffer = bsize(b["buffer"]), bufferToDetectorDegrees = num(b["buffer_to_detector_degrees"]).toInt(),
                        payload = b["payload"] as? String,
                        rawCorners = b["raw_corners"]?.let { cs -> list(cs).map { val p = nums(it); PixelPoint(p[0], p[1]) } },
                        rawBoundingBox = b["raw_bounding_box"]?.let { nums(it).map(Double::toInt) },
                    )
                },
                detectorModel = det?.get("model") as? String,
                detectorCalls = list(det?.get("calls")).map { c ->
                    c as Map<*, *>
                    DetectorCall(num(c["step"]).toInt(), bsize(c["input"]), list(c["boxes"]).map(::parseBox))
                },
                crops = list(r["crops"]).map { c ->
                    c as Map<*, *>
                    Crop(num(c["step"]).toInt(), bsize(c["parent"]), nums(c["rect"]), num(c["offset"]), c["crop"]?.let { nums(it).map(Double::toInt) })
                },
                engine = (r["engine"] as? Map<*, *>)?.let { e ->
                    Engine(
                        tag = (e["tag"] as? Map<*, *>)?.let(::parseTag),
                        measuredRect = e["measured_rect"]?.let { NormalizedRect.fromArray(nums(it).toDoubleArray()) },
                        cropSize = e["crop_size"]?.let(::bsize), tagSideCm = num(e["tag_side_cm"]), failure = e["failure"] as? String,
                        metersPerUnit = e["m_per_unit"]?.let(::num), diameterOneM = e["diameter_one_m"]?.let(::num),
                        diameterTwoM = e["diameter_two_m"]?.let(::num),
                        tagPointsUpright = e["tag_points_upright"]?.let { ps -> list(ps).map { val p = nums(it); NormalizedPoint(p[0], p[1]) } },
                    )
                },
                upload = (r["upload"] as? Map<*, *>)?.let { u ->
                    Upload(u["file"] as String, u["sha256"] as String, num(u["bytes"]).toInt(), num(u["width"]).toInt(), num(u["height"]).toInt(), u["jpeg_policy"] as String)
                },
            )
        }

        private fun list(v: Any?): List<Any?> = (v as? List<*>) ?: emptyList()

        private fun num(v: Any?): Double = when (v) {
            is Long -> v.toDouble()
            is Double -> v
            is Int -> v.toDouble()
            else -> error("expected a number, got $v")
        }

        private fun nums(v: Any?): List<Double> = list(v).map(::num)

        private fun bsize(v: Any?): BufferSize = nums(v).let { BufferSize(it[0].toInt(), it[1].toInt()) }

        private fun parseBox(v: Any?): LogBox {
            v as Map<*, *>
            return LogBox(NormalizedRect.fromArray(nums(v["rect"]).toDoubleArray()), num(v["confidence"]).toFloat(), v["label"] as? String ?: "log")
        }

        private fun parseTag(t: Map<*, *>): TagRead {
            fun p(k: String): NormalizedPoint = nums(t[k]).let { NormalizedPoint(it[0], it[1]) }
            return TagRead(payload = t["payload"] as String, topLeft = p("tl"), topRight = p("tr"), bottomRight = p("br"), bottomLeft = p("bl"))
        }
    }
}

/**
 * Re-runs a trace through the corner mapping and the engine and lists every disagreement with what
 * the phone recorded. An empty [ReplayReport.mismatches] means the phone's adapters and the shared
 * engine agree with this build for that capture. Pixels are not re-read here (that needs ML Kit and
 * the model); the PNG is kept so they can be, on a phone or by feeding the same frame to the iPhone
 * engine on a Mac.
 */
public object TraceReplay {
    public data class ReplayReport(val checks: Int, val mismatches: List<String>) {
        public val ok: Boolean get() = mismatches.isEmpty()
    }

    /** [selector]: the centre-log gate the capture used ([CenterLogSelector.forModel] of the trace's model; legacy 0.55 by default). */
    public fun replay(trace: CaptureTrace, relativeTolerance: Double = 1e-9, selector: CenterLogSelector = CenterLogSelector.LEGACY): ReplayReport {
        val out = ArrayList<String>()
        var checks = 0
        fun close(name: String, a: Double?, b: Double?, tol: Double = relativeTolerance) {
            checks++
            if (a == null || b == null) {
                if (a != b) out.add("$name: recorded=$a replayed=$b")
                return
            }
            if (Math.abs(a - b) > tol * maxOf(1.0, Math.abs(a), Math.abs(b))) out.add("$name: recorded=$a replayed=$b")
        }

        // 1. Frame geometry: the recorded matrices are what this build derives from size and rotation.
        val g = FrameGeometry(trace.frame.sensor, trace.frame.rotationDegrees)
        checks++
        if (g.detector != trace.frame.detector) out.add("frame.detector: recorded=${trace.frame.detector} replayed=${g.detector}")
        g.sensorToDetectorNormalized.toList().zip(trace.frame.sensorToDetector.toList()).forEachIndexed { i, (a, b) -> close("frame.sensor_to_detector[$i]", b, a) }
        g.detectorToUprightNormalized.toList().zip(trace.frame.detectorToUpright.toList()).forEachIndexed { i, (a, b) -> close("frame.detector_to_upright[$i]", b, a) }

        // 2. Corner mapping: the measured tag is the first tag ML Kit returned in the final crop.
        val finalReads = trace.barcodes.filter { it.step == 2 }.mapNotNull {
            MlKitCornerMapping.toTagRead(it.payload, it.rawCorners, it.buffer, QuarterTurn.fromDegrees(it.bufferToDetectorDegrees))
        }
        val engine = trace.engine
        val recordedTag = engine?.tag
        if (recordedTag != null) {
            val mapped = finalReads.firstOrNull()
            checks++
            if (mapped == null) out.add("engine.tag: recorded a tag but the raw corners map to none")
            else {
                if (mapped.payload != recordedTag.payload) out.add("engine.tag.payload: recorded=${recordedTag.payload} replayed=${mapped.payload}")
                listOf("tl" to (recordedTag.topLeft to mapped.topLeft), "tr" to (recordedTag.topRight to mapped.topRight),
                    "br" to (recordedTag.bottomRight to mapped.bottomRight), "bl" to (recordedTag.bottomLeft to mapped.bottomLeft))
                    .forEach { (k, v) -> close("engine.tag.$k.x", v.first.x, v.second.x); close("engine.tag.$k.y", v.first.y, v.second.y) }
            }
        }

        // 3. The double zoom from the recorded detector answers (like the double_zoom vectors).
        val first = trace.detectorCalls.firstOrNull { it.step == 0 }
        if (first != null) {
            val center = selector.select(first.boxes)
            if (center != null) {
                val frameSize = PixelSize(first.input.width.toDouble(), first.input.height.toDouble())
                val detection = DetectedLog(center, frameSize)
                val calls = trace.detectorCalls.associateBy { it.step }
                val requests = ArrayList<DoubleZoom.CropRequest>()
                val outcome = DoubleZoom.LEGACY.run(frameSize, detection.pixelRect) { req ->
                    requests.add(req)
                    calls[req.step]?.let { selector.select(it.boxes)?.rect }
                }
                for (req in requests) {
                    val rec = trace.crops.firstOrNull { it.step == req.step }
                    checks++
                    if (rec == null) { out.add("crops[${req.step}]: not recorded"); continue }
                    val replayed = (req.crop as? CropGeometry.PixelCrop.Crop)?.let { listOf(it.x, it.y, it.width, it.height) }
                    if (replayed != rec.crop) out.add("crops[${req.step}].crop: recorded=${rec.crop} replayed=$replayed")
                }
                if (outcome is DoubleZoom.Outcome.Ok && engine?.measuredRect != null) {
                    val m = outcome.result.measuredLog.rect
                    close("engine.measured_rect.x", engine.measuredRect.x, m.x)
                    close("engine.measured_rect.y", engine.measuredRect.y, m.y)
                    close("engine.measured_rect.width", engine.measuredRect.width, m.width)
                    close("engine.measured_rect.height", engine.measuredRect.height, m.height)
                }
            }
        }

        // 4. The engine on the recorded inputs.
        if (engine?.tag != null && engine.measuredRect != null && engine.cropSize != null) {
            val log = DetectedLog(engine.measuredRect, PixelSize(engine.cropSize.width.toDouble(), engine.cropSize.height.toDouble()))
            val choice = QRTagScale.chooseTag(listOf(engine.tag), log.rect)
            checks++
            val replayedFailure = when (choice.choice) {
                QRTagScale.TagChoice.ACCEPTED -> null
                QRTagScale.TagChoice.NOT_HEAD_ON -> "tag_not_head_on"
                QRTagScale.TagChoice.NOT_IN_LOG -> "tag_not_in_log"
                QRTagScale.TagChoice.NO_TAG -> "no_tag"
            }
            if (replayedFailure != engine.failure) out.add("engine.failure: recorded=${engine.failure} replayed=$replayedFailure")
            if (choice.choice == QRTagScale.TagChoice.ACCEPTED) {
                val e = QRScaleEstimator.estimate(log, engine.tag, engine.tagSideCm)
                close("engine.m_per_unit", engine.metersPerUnit, e.scale.metersPerUnit)
                close("engine.diameter_one_m", engine.diameterOneM, e.diameterOneMeters)
                close("engine.diameter_two_m", engine.diameterTwoM, e.diameterTwoMeters)
                engine.tagPointsUpright?.zip(e.tagCorners)?.forEachIndexed { i, (a, b) ->
                    close("engine.tag_points_upright[$i].x", a.x, b.x); close("engine.tag_points_upright[$i].y", a.y, b.y)
                }
            }
        }
        return ReplayReport(checks, out)
    }
}
