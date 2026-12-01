// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.golden

import com.timbereye.capture.*
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Runs the language-neutral golden suites from the Swift SDK. These mirror the
 * Swift. `ar_capture`, `ar_preview` and `ar_quality` are not run: AR scale is
 * deferred for Android (spec 4.7).
 */
class GoldenTest {
    private fun rect(j: Any?): NormalizedRect = j.arr().let { NormalizedRect(it[0].dbl(), it[1].dbl(), it[2].dbl(), it[3].dbl()) }
    private fun point(j: Any?): NormalizedPoint = j.arr().let { NormalizedPoint(it[0].dbl(), it[1].dbl()) }
    private fun size(j: Any?): PixelSize = j.arr().let { PixelSize(it[0].dbl(), it[1].dbl()) }
    private fun jr(r: NormalizedRect): List<Any?> = listOf(r.x, r.y, r.width, r.height)
    private fun jr(r: PixelRect): List<Any?> = listOf(r.x, r.y, r.width, r.height)
    private fun jp(ps: List<NormalizedPoint>): List<Any?> = ps.map { listOf(it.x, it.y) }
    private fun boxes(j: Any?): List<LogBox>? =
        if (j == null) null
        else j.arr().map { b -> val o = b.obj(); LogBox(rect(o["rect"]), o["confidence"].dbl().toFloat(), o["label"].str()) }
    private fun f3(j: Any?): Float3? = if (j == null) null else j.arr().let { Float3(it[0].dbl().toFloat(), it[1].dbl().toFloat(), it[2].dbl().toFloat()) }

    private fun check(r: SuiteReport) {
        assertTrue(r.failingCases.isEmpty(), "${r.summary()}\n" + r.failures.joinToString("\n"))
    }

    @Test
    fun qrScaleMeasurement() {
        check(runSuite("qr_scale_measurement", setOf("m_per_unit", "diameter_one_m", "diameter_two_m")) { input ->
            val t = input["tag"].obj()
            val tag = TagRead(
                payload = t["payload"].str(), topLeft = point(t["tl"]), topRight = point(t["tr"]),
                bottomRight = point(t["br"]), bottomLeft = point(t["bl"]), boundingBox = rect(t["bbox"]),
            )
            val log = DetectedLog(rect(input["log_rect"]), size(input["crop_size"]))
            val e = QRScaleEstimator.estimate(log, tag)
            mapOf(
                "head_on" to QRTagScale.isHeadOn(tag),
                "contained" to QRTagScale.isContained(tag, log.rect),
                "accepted" to (QRTagScale.chooseTag(listOf(tag), log.rect).choice == QRTagScale.TagChoice.ACCEPTED),
                "tag_payload" to e.tag!!.payload,
                "m_per_unit" to e.scale.metersPerUnit,
                "m_per_unit_horizontal" to e.scale.metersPerUnitHorizontal,
                "m_per_unit_vertical" to e.scale.metersPerUnitVertical,
                "diameter_one_m" to e.diameterOneMeters,
                "diameter_two_m" to e.diameterTwoMeters,
                "tag_points_upright" to jp(e.tagCorners),
                "diameter_one_points_upright" to jp(e.diameterLines.one),
                "diameter_two_points_upright" to jp(e.diameterLines.two),
                "log_pixel_rect" to jr(log.pixelRect),
            )
        })
    }

    @Test
    fun centerLogSelection() {
        check(runSuite("center_log_selection") { input ->
            val list = boxes(input["boxes"])
            val b = list?.let { CenterLogSelector.LEGACY.select(it) }
            if (b == null) mapOf("selected" to null)
            else {
                val d = DetectedLog(b, size(input["buffer"]))
                mapOf(
                    "selected" to mapOf(
                        "rect" to jr(d.rect), "pixel_rect" to jr(d.pixelRect),
                        "recorded_confidence" to d.recordedConfidence.toDouble(),
                        "diameter_one_points_upright" to jp(d.diameterLines.one),
                        "diameter_two_points_upright" to jp(d.diameterLines.two),
                    ),
                )
            }
        })
    }

    @Test
    fun doubleZoom() {
        check(runSuite("double_zoom") { input ->
            val frame = size(input["frame"])
            val detection = rect(input["detection_rect"])
            val responses = input["responses"].arr()
            val crops = ArrayList<Any?>()
            val requested = ArrayList<Any?>()
            val outcome = DoubleZoom.LEGACY.run(frame, detection.scaledBy(frame)) { req ->
                (req.crop as? CropGeometry.PixelCrop.Crop)?.let {
                    crops.add(listOf(it.x.toDouble(), it.y.toDouble(), it.width.toDouble(), it.height.toDouble()))
                }
                requested.add(listOf(req.cropSize.width, req.cropSize.height))
                val r = if (req.step - 1 < responses.size) responses[req.step - 1] else null
                boxes(r)?.let { CenterLogSelector.LEGACY.select(it)?.rect }
            }
            val o = LinkedHashMap<String, Any?>()
            o["crops"] = crops
            when (outcome) {
                is DoubleZoom.Outcome.Ok -> {
                    val r = outcome.result
                    o["ok"] = true
                    o["failure"] = null
                    o["measured_rect_in_frame"] = jr(r.measuredRectInFrame)
                    o["source_rect_in_frame"] = jr(detection)
                    o["final_log_rect"] = jr(r.measuredLog.rect)
                    o["final_buffer"] = listOf(r.measuredLog.bufferSize.width, r.measuredLog.bufferSize.height)
                    o["qr_path_ok"] = true
                    o["qr_path_final_log_rect"] = jr(r.measuredLog.rect)
                }
                is DoubleZoom.Outcome.Failed -> {
                    o["ok"] = false
                    o["failure"] = outcome.failure.raw
                    o["qr_path_ok"] = false
                }
            }
            o["requested_sizes"] = requested
            o
        })
    }

    @Test
    fun classBucket() {
        check(runSuite("class_bucket") { input ->
            val b = DiameterClass.bucketInches(input["short_cm"].dbl())
            mapOf(
                "bucket_in" to b, "label" to DiameterClass.label(b),
                "allowed_with_this_dominant" to DiameterClass.allowed(b).sorted(),
            )
        })
    }

    @Test
    fun scanPolicy() {
        check(runSuite("scan_policy") { input ->
            val p = ARScanPolicy()
            val results = ArrayList<Any?>()
            for (op in input["ops"].arr().map { it.obj() }) {
                when (op["op"].str()) {
                    "duplicate" -> results.add(p.isPossibleDuplicate(f3(op["point"]), op["now"].dbl()))
                    "record" -> { p.recordAccepted(f3(op["point"]), op["now"].dbl(), op["class"].optInt()); results.add(null) }
                    "outlier" -> {
                        val qj = op["quality"]
                        val q = if (qj == null) null else {
                            val avg = qj.obj()["average_inches"].dbl()
                            CaptureQuality(0.0, 0.0, 0.0, 0, avg, avg, avg, 0, qj.obj()["severe"].bool(), null)
                        }
                        results.add(p.isOutlier(rect(op["rect"]), q))
                    }
                    "warn" -> {
                        val shown = p.raiseOutlierWarning(op["now"].dbl())
                        results.add(mapOf("shown" to shown, "pending" to p.hasPendingOutlierWarning, "message" to p.outlierWarningMessage))
                    }
                    "ack" -> { p.acknowledgeOutlierWarning(); results.add(mapOf("pending" to p.hasPendingOutlierWarning)) }
                    else -> results.add(p.dominantClassBucket())
                }
            }
            mapOf("results" to results)
        })
    }

    @Test
    fun classPresenter() {
        check(runSuite("class_presenter") { input ->
            val presenter = PreviewClassPresenter(3)
            val results = ArrayList<Any?>()
            for (step in input["steps"].arr().map { it.obj() }) {
                if (step["reset"] != null) { presenter.reset(); results.add(null); continue }
                val p = presenter.classify(step["raw"].int(), step["dominant"].optInt())
                results.add(mapOf("label" to p.label, "hint" to p.hint, "state" to p.state.raw))
            }
            mapOf("results" to results)
        })
    }

    @Test
    fun targetingSession() {
        check(runSuite("targeting_session", setOf("score")) { input ->
            val policy = ARScanPolicy()
            for (c in input["accepted_classes"].arr()) policy.recordAccepted(null, 0.0, c.int())
            val t = TargetingSession()
            val results = ArrayList<Any?>()
            fun view(v: TargetingViewState, events: List<String>): Any? = mapOf(
                "status" to v.status.raw, "hint" to v.hint, "score" to v.score, "lock_progress" to v.lockProgress,
                "endpoint_left" to v.endpointConfidenceLeft, "endpoint_right" to v.endpointConfidenceRight,
                "likely_overshoot" to v.likelyOvershoot, "hit_quality" to v.hitQualityScore,
                "target_rect" to v.targetRect?.let { jr(it) }, "class_label" to v.detectedClassLabel,
                "class_hint" to v.detectedClassHint, "class_state" to v.detectedClassState.raw, "events" to events,
            )
            for (step in input["steps"].arr().map { it.obj() }) {
                if (step["reset"] != null) {
                    t.reset()
                    results.add(view(t.viewState, emptyList()))
                    continue
                }
                val a = step["assessment"]?.obj()
                val assessment = a?.let {
                    PreviewAssessment(
                        it["hit_quality"].dbl(), it["left"].dbl(), it["right"].dbl(), it["overshoot"].bool(),
                        it["depth_spread_m"].dbl(), it["max_depth_spread_m"].dbl(), it["class"].optInt(), it["short_cm"].optDbl(),
                    )
                }
                val events = t.update(
                    step["detection"]?.let { rect(it) }, assessment, f3(step["camera"])!!, step["now"].dbl(), policy.dominantClassBucket(),
                )
                results.add(view(t.viewState, events.map { if (it == TargetingSession.Event.ALIGNED) "aligned" else "target_acquired" }))
            }
            mapOf("results" to results)
        })
    }

    @Test
    fun qrCount() {
        check(runSuite("qr_count") { input ->
            val session = QRCountSession()
            val perFrame = ArrayList<Any?>()
            for (f in input["frames"].arr().map { it.obj() }) {
                val fails = f["anchor_fails"].arr().map { it.str() }.toSet()
                val fresh = session.observe(f["payloads"].arr().map { it.str() })
                val accepted = ArrayList<Any?>()
                for (p in fresh) if (p !in fails && session.accept(p)) accepted.add(p)
                perFrame.add(mapOf("fresh" to fresh, "accepted" to accepted))
            }
            val group = input["group"].arr().map { QRCountReconciler.GroupItem(it.obj()["item_id"].str(), it.obj()["tag"].str()) }
            val r = QRCountReconciler.reconcile(session.counted, group, QRCountIntent.fromRaw(input["intent"].str())!!)
            mapOf(
                "frames" to perFrame, "counted" to session.counted,
                "matched" to r.matched, "unknown" to r.unknown, "missing" to r.missing,
                "matched_tags" to r.matchedTags, "unknown_tags" to r.unknownTags, "missing_tags" to r.missingTags,
                "items_to_create" to r.itemsToCreate, "item_ids_to_remove" to r.itemIdsToRemove,
            )
        })
    }
}
