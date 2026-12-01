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
import com.timbereye.capture.LogBox
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.QRTagScale
import com.timbereye.capture.TagRead
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class QRScalePipelineTest {
    /**
     * The `double_zoom` vectors through the pipeline's real crop plumbing (size-only buffers): the
     * integer crops handed to the "pixel" crop, the sizes handed to the detector and the final rect
     * are the vectors' expected values. Cases whose detection the centre-log selector would not pick
     * from the frame are skipped (the vectors give the detection directly).
     */
    @Test
    fun doubleZoomVectorsThroughThePipeline() {
        var run = 0
        for (case in loadVectors("double_zoom")) {
            val input = case["input"] as Map<*, *>
            val expected = case["expected"] as Map<*, *>
            val frameSize = nums(input["frame"])
            val detection = rect(input["detection_rect"])
            val frameBox = LogBox(detection, 0.9f)
            if (CenterLogSelector.LEGACY.select(listOf(frameBox)) == null) continue
            val responses = (input["responses"] as List<*>).map(::boxes)
            val detector = ScriptedDetector(listOf(listOf(frameBox)) + responses)
            // A head-on tag inside every plausible final log, so the tag stage passes when the zoom does.
            val tag = TagRead("TE-1", "qr", NormalizedPoint(0.45, 0.55), NormalizedPoint(0.55, 0.55), NormalizedPoint(0.55, 0.45), NormalizedPoint(0.45, 0.45))
            val pipeline = QRScalePipeline<PixelBuffer>(detector, { listOf(tag) })
            val frame = FakeBuffer(frameSize[0].toInt(), frameSize[1].toInt())
            val result = pipeline.measure(frame)
            val id = case["id"]
            val expectedSizes = (expected["requested_sizes"] as List<*>).map { s -> nums(s).map(Double::toInt) }
            assertEquals(expectedSizes, detector.inputs.drop(1).map { listOf(it.first, it.second) }, "$id sizes handed to the detector")
            val crops = ArrayList<List<Int>>()
            fun collect(b: FakeBuffer) { b.children.forEach { crops.add(it.origin); collect(it) } }
            collect(frame)
            // A crop never starts at 0 (CropGeometry.isSafe); [0, 0, W, H] is the hand-over copy made when both steps used the whole frame.
            crops.removeAll { it == listOf(0, 0, frame.width, frame.height) }
            assertEquals((expected["crops"] as List<*>).map { c -> nums(c).map(Double::toInt) }, crops, "$id integer crops")
            if (expected["ok"] == true) {
                val qrOk = QRTagScale.isContained(tag, rect(expected["final_log_rect"]))
                if (qrOk) {
                    val m = assertIs<QRScalePipeline.Result.Measured>(result, "$id")
                    assertEquals(rect(expected["final_log_rect"]), m.estimate.measuredRect)
                    assertEquals(nums(expected["final_buffer"]).map(Double::toInt), listOf(m.finalCrop.width, m.finalCrop.height))
                    m.finalCrop.release()
                }
            } else {
                val f = assertIs<QRScalePipeline.Result.Failed>(result, "$id")
                assertEquals(expected["failure"], f.failure.raw)
            }
            run++
        }
        assertTrue(run > 150, "ran $run double_zoom cases")
        println("PIPELINE double_zoom cases replayed=$run")
    }

    @Test
    fun releasesEveryIntermediateAndHandsOverOnlyTheFinalCrop() {
        val frame = FakeBuffer(1280, 960)
        val detector = ScriptedDetector(
            listOf(
                listOf(LogBox(NormalizedRect(0.4, 0.4, 0.2, 0.25), 0.9f)),
                listOf(LogBox(NormalizedRect(0.08, 0.08, 0.84, 0.84), 0.9f)),
                listOf(LogBox(NormalizedRect(0.05, 0.05, 0.9, 0.9), 0.9f)),
            ),
        )
        val tag = TagRead("TE-9", "qr", NormalizedPoint(0.45, 0.55), NormalizedPoint(0.55, 0.55), NormalizedPoint(0.55, 0.45), NormalizedPoint(0.45, 0.45))
        val m = assertIs<QRScalePipeline.Result.Measured>(QRScalePipeline<PixelBuffer>(detector, { listOf(tag) }).measure(frame))
        val step1 = frame.children.single()
        val step2 = step1.children.single()
        assertTrue(step1.released, "step-1 crop released")
        assertEquals(step2, m.finalCrop)
        assertTrue(!step2.released, "final crop handed to the caller")
        assertTrue(!frame.released, "the frame belongs to the caller")
        assertEquals("TE-9", m.estimate.tag?.payload)
    }

    @Test
    fun tagStageFailuresAreTheEngineChoices() {
        fun run(tags: List<TagRead>): QRScalePipeline.Result {
            val detector = ScriptedDetector(
                listOf(
                    listOf(LogBox(NormalizedRect(0.4, 0.4, 0.2, 0.25), 0.9f)),
                    listOf(LogBox(NormalizedRect(0.08, 0.08, 0.84, 0.84), 0.9f)),
                    listOf(LogBox(NormalizedRect(0.05, 0.05, 0.9, 0.9), 0.9f)),
                ),
            )
            return QRScalePipeline<PixelBuffer>(detector, { tags }).measure(FakeBuffer(1280, 960))
        }
        assertEquals(QRScalePipeline.Failure.NO_TAG, (run(emptyList()) as QRScalePipeline.Result.Failed).failure)
        val skewed = TagRead("A", "qr", NormalizedPoint(0.45, 0.55), NormalizedPoint(0.60, 0.55), NormalizedPoint(0.55, 0.45), NormalizedPoint(0.45, 0.45))
        assertEquals(QRScalePipeline.Failure.TAG_NOT_HEAD_ON, (run(listOf(skewed)) as QRScalePipeline.Result.Failed).failure)
        val outside = TagRead("B", "qr", NormalizedPoint(0.0, 0.1), NormalizedPoint(0.1, 0.1), NormalizedPoint(0.1, 0.0), NormalizedPoint(0.0, 0.0))
        assertEquals(QRScalePipeline.Failure.TAG_NOT_IN_LOG, (run(listOf(outside)) as QRScalePipeline.Result.Failed).failure)
    }

    @Test
    fun noLogWithoutADetection() {
        val r = QRScalePipeline<PixelBuffer>(ScriptedDetector(listOf(emptyList())), { emptyList() }).measure(FakeBuffer(1280, 960))
        assertEquals(QRScalePipeline.Failure.NO_LOG, (r as QRScalePipeline.Result.Failed).failure)
    }

    @Test
    fun targetingFeedbackUsesTheEngineHeadOnTest() {
        val good = TagRead("A", "qr", NormalizedPoint(0.45, 0.55), NormalizedPoint(0.55, 0.55), NormalizedPoint(0.55, 0.45), NormalizedPoint(0.45, 0.45))
        assertEquals(TagTargeting.Status.TAG_READY, TagTargeting.assess(listOf(good)).status)
        assertEquals(TagTargeting.Status.TAG_ALREADY_USED, TagTargeting.assess(listOf(good), { false }).status)
        assertEquals(TagTargeting.Status.NO_TAG, TagTargeting.assess(emptyList()).status)
        val skew = good.copy(topRight = NormalizedPoint(0.62, 0.55))
        assertEquals(TagTargeting.Status.TAG_NOT_HEAD_ON, TagTargeting.assess(listOf(skew)).status)
    }

    @Test
    fun theEstimateCarriesTheScoreOfTheBoxChosenInTheLastDetectionStep() {
        val frame = FakeBuffer(1280, 960)
        val detector = ScriptedDetector(
            listOf(
                listOf(LogBox(NormalizedRect(0.4, 0.4, 0.2, 0.25), 0.91f)),
                listOf(LogBox(NormalizedRect(0.08, 0.08, 0.84, 0.84), 0.82f)),
                listOf(LogBox(NormalizedRect(0.05, 0.05, 0.9, 0.9), 0.73f)),
            ),
        )
        val tag = TagRead("TE-9", "qr", NormalizedPoint(0.45, 0.55), NormalizedPoint(0.55, 0.55), NormalizedPoint(0.55, 0.45), NormalizedPoint(0.45, 0.45))
        val m = assertIs<QRScalePipeline.Result.Measured>(QRScalePipeline<PixelBuffer>(detector, { listOf(tag) }).measure(frame))
        assertEquals(0.73, m.estimate.detectionConfidence)
        m.finalCrop.release()
    }
}
