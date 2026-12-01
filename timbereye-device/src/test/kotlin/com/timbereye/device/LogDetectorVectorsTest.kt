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
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.NormalizedRect
import com.timbereye.json.Json
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `timbereye-log-detector` 1.0.0 (fp16, 960 px, and the 640 px fallback) against its release test vectors
 * (the `*_synthetic.json` files in the log detector release). Each vector gives the letterbox, 8 raw output
 * rows (not all 18,900, so the full-output NMS cannot be replayed) and the expected boxes after NMS, in input
 * and in original pixels. What they support is tested: the letterbox parameters, the mapping back to the frame,
 * the row decode, and that NMS keeps exactly the expected boxes when fed them.
 */
class LogDetectorVectorsTest {
    private val dir = File(System.getProperty("timbereye.detectorVectors") ?: error("timbereye.detectorVectors not set"))
    private val files = listOf("timbereye-log-detector-1.0.0-fp16_synthetic.json", "timbereye-log-detector-640-1.0.0-fp16_synthetic.json")

    /** The 1.0.0 sidecar, as the server's `layout` carries it. */
    private val spec = DetectorOutputSpec(
        layout = DetectorOutputSpec.Layout.ANCHORS_BY_ATTRIBUTES, boxFormat = DetectorOutputSpec.BoxFormat.CENTER_SIZE, hasObjectness = true,
        coordinates = DetectorOutputSpec.Coordinates.INPUT_PIXELS, labels = listOf("log"), inputConvention = DetectorOutputSpec.InputConvention.LETTERBOX_114,
    )

    private class Vector(val name: String, val w: Int, val h: Int, val size: Int, val lb: Map<*, *>, val rows: List<Map<*, *>>, val inputBoxes: List<List<Double>>, val originalBoxes: List<List<Double>>)

    private fun vectors(): List<Vector> = files.flatMap { f ->
        val file = File(dir, f)
        assertTrue(file.isFile, "test vectors not found at ${file.path}")
        val root = Json.parse(file.readText()) as Map<*, *>
        (root["vectors"] as List<*>).mapIndexed { i, any ->
            val v = any as Map<*, *>
            val size = nums(v["original_size"])
            val lb = v["letterbox"] as Map<*, *>
            Vector(
                "$f#$i", size[0].toInt(), size[1].toInt(), num(lb["size"]).toInt(), lb,
                (v["raw_rows"] as List<*>).map { it as Map<*, *> },
                (v["expected_boxes_input_px"] as List<*>).map(::nums), (v["expected_boxes_original_px"] as List<*>).map(::nums),
            )
        }
    }.also { assertEquals(10, it.size, "5 synthetic vectors per model") }

    /**
     * The vectors print boxes to 2 decimals in both spaces, so a recomputed original box can differ from the printed
     * one by the input's rounding blown up by 1/scale plus the output's rounding: 0.005 / 0.6 + 0.005 = 0.0133 px at
     * 960, 0.005 / 0.4 + 0.005 = 0.0175 px at 640. That bound, not a flat 0.01 px (the printed values themselves are
     * up to 0.015 px apart at 640).
     */
    private fun roundingBound(lb: Letterbox): Double = 0.005 / minOf(lb.scaleX, lb.scaleY) + 0.005 + 1e-9

    @Test
    fun theLetterboxOfEveryVectorIsReproduced() {
        for (v in vectors()) {
            val lb = Letterbox(v.w, v.h, v.size)
            assertEquals(num(v.lb["scale"]), lb.scale, 1e-12, "${v.name} scale")
            assertEquals(num(v.lb["pad_x"]), lb.padX.toDouble(), 0.0, "${v.name} pad_x")
            assertEquals(num(v.lb["pad_y"]), lb.padY.toDouble(), 0.0, "${v.name} pad_y")
            assertEquals(Letterbox.PAD_VALUE.toLong(), v.lb["pad_value"])
            assertEquals(v.size, lb.resizedWidth.coerceAtLeast(lb.resizedHeight), "${v.name}: the longer side fills the input")
        }
    }

    @Test
    fun everyExpectedInputBoxMapsToItsExpectedOriginalBox() {
        var worst = 0.0
        var n = 0
        for (v in vectors()) {
            val lb = Letterbox(v.w, v.h, v.size)
            assertEquals(v.inputBoxes.size, v.originalBoxes.size)
            for ((a, b) in v.inputBoxes.zip(v.originalBoxes)) {
                val m = lb.toFramePixels(a[0], a[1], a[2], a[3])
                for (k in 0 until 4) {
                    val d = abs(m[k] - b[k])
                    worst = maxOf(worst, d)
                    assertTrue(d <= roundingBound(lb), "${v.name} box $a coordinate $k: ${m[k]} vs ${b[k]}")
                }
                assertEquals(a[4], b[4], "the score is carried unchanged")
                n++
            }
        }
        assertTrue(n >= 70, "checked $n boxes")
        println("LETTERBOX boxes=$n worst_px=$worst")
    }

    @Test
    fun theRawRowsDecodeToTheirCentreSizeAndObjectnessTimesClass() {
        for (v in vectors()) {
            val rows = v.rows.map { nums(it["row"]) }
            assertEquals(8, rows.size)
            val tensor = FloatArray(rows.size * 6) { rows[it / 6][it % 6].toFloat() }
            val all = DetectionDecoder.candidates(tensor, intArrayOf(1, rows.size, 6), spec, v.size, v.size, confidence = 0f)
            assertEquals(rows.size, all.size, "${v.name}: every row decodes")
            for ((i, c) in all.withIndex()) {
                val expected = nums(v.rows[i]["decoded_cxcywh"])
                val s = v.size.toDouble()
                val got = listOf(c.rect.midX * s, c.rect.midY * s, c.rect.width * s, c.rect.height * s)
                for (k in 0 until 4) assertEquals(expected[k], got[k], 6e-4, "${v.name} row $i [$k]")
                assertEquals(rows[i][4].toFloat() * rows[i][5].toFloat(), c.score, "${v.name} row $i score = objectness x class")
            }
            // At the 0.25 threshold only the confident rows remain.
            val kept = DetectionDecoder.candidates(tensor, intArrayOf(1, rows.size, 6), spec, v.size, v.size)
            assertEquals(rows.count { it[4].toFloat() * it[5].toFloat() >= 0.25f }, kept.size, v.name)
        }
    }

    @Test
    fun nmsKeepsEveryExpectedBoxAndMapsItToTheFrameAndSuppressesADuplicate() {
        for (v in vectors()) {
            val lb = Letterbox(v.w, v.h, v.size)
            // The expected boxes as output rows (cx, cy, w, h in input px; objectness = score, class = 1), each with a
            // near-duplicate 2 px off at a lower score, which NMS (IoU 0.45) must drop.
            val rows = ArrayList<FloatArray>()
            for (b in v.inputBoxes) {
                val cx = (b[0] + b[2]) / 2
                val cy = (b[1] + b[3]) / 2
                rows += floatArrayOf(cx.toFloat(), cy.toFloat(), (b[2] - b[0]).toFloat(), (b[3] - b[1]).toFloat(), b[4].toFloat(), 1f)
                rows += floatArrayOf((cx + 2).toFloat(), (cy + 2).toFloat(), (b[2] - b[0]).toFloat(), (b[3] - b[1]).toFloat(), (b[4] * 0.9).toFloat(), 1f)
            }
            val tensor = rows.fold(FloatArray(0)) { a, r -> a + r }
            val boxes = DetectionDecoder.decode(tensor, intArrayOf(1, rows.size, 6), spec, v.size, v.size, letterbox = lb)
            assertEquals(v.originalBoxes.size, boxes.size, "${v.name}: every expected box kept, every duplicate dropped")
            val byScore = v.originalBoxes.sortedByDescending { it[4] }
            for ((b, e) in boxes.zip(byScore)) {
                assertEquals(e[4].toFloat(), b.confidence, 1e-6f, v.name)
                val px = listOf(b.rect.minX * v.w, b.rect.minY * v.h, b.rect.maxX * v.w, b.rect.maxY * v.h)
                // Float32 rows: the input coordinates carry up to ~6e-5 px of rounding before the mapping.
                for (k in 0 until 4) assertEquals(e[k], px[k], roundingBound(lb) + 1e-3, "${v.name} $e [$k]")
            }
        }
    }

    @Test
    fun theReferenceNmsKeepsTheExpectedBoxesFedAsCandidates() {
        for (v in vectors()) {
            val s = v.size.toDouble()
            val c = v.inputBoxes.map { b -> Candidate(NormalizedRect(b[0] / s, b[1] / s, (b[2] - b[0]) / s, (b[3] - b[1]) / s), b[4].toFloat(), 0) }
            val dup = c.first().let { it.copy(rect = it.rect.copy(x = it.rect.x + 1 / s), score = it.score - 0.01f) }
            val kept = DetectionDecoder.nonMaxSuppression(c.shuffled(java.util.Random(7)) + dup)
            assertEquals(c.sortedByDescending { it.score }, kept, v.name)
        }
    }

    @Test
    fun moreThanAHundredBoxesSurviveAPileOf600Ends() {
        assertTrue(DetectionDecoder.MAX_DETECTIONS >= 600)
        // 30 x 20 ends of 24 px on a 32 px pitch: no two overlap.
        val rows = ArrayList<Float>()
        for (gy in 0 until 20) for (gx in 0 until 30) rows += listOf(16f + gx * 32, 16f + gy * 32, 24f, 24f, 0.9f, 0.9f - (gx + gy * 30) * 1e-4f)
        val tensor = rows.toFloatArray()
        val spec960 = spec.copy(inputConvention = DetectorOutputSpec.InputConvention.SCALE_FILL)
        assertEquals(600, DetectionDecoder.decode(tensor, intArrayOf(1, 600, 6), spec960, 960, 960).size)
        // The cap still applies.
        assertEquals(100, DetectionDecoder.nonMaxSuppression(DetectionDecoder.candidates(tensor, intArrayOf(1, 600, 6), spec960, 960, 960), max = 100).size)
    }

    @Test
    fun theLetterboxGeometryForOtherFrames() {
        // Portrait: the height fills the input, grey on the left and right.
        val p = Letterbox(1080, 1920, 960)
        assertEquals(0.5, p.scale)
        assertEquals(540, p.resizedWidth)
        assertEquals(960, p.resizedHeight)
        assertEquals(210, p.padX)
        assertEquals(0, p.padY)
        // An odd size: round(777 * 960 / 1001) = round(745.17) = 745, pad (960 - 745) / 2 = 107 (integer division).
        val o = Letterbox(1001, 777, 960)
        assertEquals(960, o.resizedWidth)
        assertEquals(745, o.resizedHeight)
        assertEquals(107, o.padY)
        // Back: the resized image's corners are the frame's corners; outside is clipped.
        assertEquals(0.0, o.toFrameY(107.0), 1e-9)
        assertEquals(777.0, o.toFrameY(107.0 + 745), 1e-9)
        assertEquals(0.0, o.toFrameY(50.0))
        assertEquals(777.0, o.toFrameY(959.0))
        // A normalised input rect to a normalised frame rect.
        val r = p.toFrame(NormalizedRect(210.0 / 960, 0.0, 540.0 / 960, 0.5))
        assertEquals(0.0, r.x, 1e-12)
        assertEquals(1.0, r.width, 1e-12)
        assertEquals(0.5, r.height, 1e-12)
    }

    @Test
    fun aBoxWhollyInTheGreyBorderIsDroppedAndLetterboxNeedsTheFrame() {
        val lb = Letterbox(1600, 1200, 960) // grey above y = 120
        val out = floatArrayOf(480f, 50f, 100f, 60f, 0.9f, 0.9f, 480f, 480f, 100f, 100f, 0.9f, 0.8f)
        val boxes = DetectionDecoder.decode(out, intArrayOf(1, 2, 6), spec, 960, 960, letterbox = lb)
        assertEquals(1, boxes.size)
        assertEquals(0.8f * 0.9f, boxes.single().confidence)
        assertFailsWith<IllegalArgumentException> { DetectionDecoder.decode(out, intArrayOf(1, 2, 6), spec, 960, 960) }
    }

    @Test
    fun theReleaseSidecarParsesAsLetterbox() {
        for (name in listOf("timbereye-log-detector-1.0.0-fp16.tflite.spec.json", "timbereye-log-detector-640-1.0.0-fp16.tflite.spec.json")) {
            val f = File(dir.parentFile, name)
            assertTrue(f.isFile, f.path)
            assertEquals(spec, DetectorOutputSpec.parse(f.readText()), name)
        }
        assertEquals(DetectorOutputSpec.InputConvention.LETTERBOX_114, DetectorOutputSpec.parse("""{"input":"letterbox_114"}""").inputConvention)
    }

    @Test
    fun unknownSidecarValuesFallBackPerKeyWithoutThrowing() {
        val d = DetectorOutputSpec()
        val s = DetectorOutputSpec.parse("""{"layout":"anchors_by_attributes","box_format":"xyxy_v9","objectness":"yes","coordinates":42,"labels":["log"],"input":"letterbox_128_future","input_range":"rgb_0_255"}""")
        assertEquals(DetectorOutputSpec.Layout.ANCHORS_BY_ATTRIBUTES, s.layout)
        assertEquals(d.boxFormat, s.boxFormat)
        assertEquals(d.hasObjectness, s.hasObjectness)
        assertEquals(d.coordinates, s.coordinates)
        assertEquals(d.inputConvention, s.inputConvention)
        assertEquals(d, DetectorOutputSpec.parse("not json"))
        assertEquals(d, DetectorOutputSpec.parse("[1, 2]"))
        assertEquals(d.copy(inputConvention = DetectorOutputSpec.InputConvention.SCALE_FILL), DetectorOutputSpec.parse("""{"input":"SCALE_FILL"}"""))
    }

    @Test
    fun theNewModelsGateIs050AndTheLegacyGateStays055() {
        val box = LogBox(NormalizedRect(0.4, 0.4, 0.2, 0.2), 0.52f)
        assertNull(CenterLogSelector.LEGACY.select(listOf(box)))
        assertEquals(box, CenterLogSelector.LOG_DETECTOR_1.select(listOf(box)))
        assertNull(CenterLogSelector.LOG_DETECTOR_1.select(listOf(box.copy(confidence = 0.50f))), "strict, as the legacy gate")
        assertEquals(0.55f, CenterLogSelector.LEGACY.minimumConfidence)
        assertEquals(0.50f, CenterLogSelector.LOG_DETECTOR_1_CONFIDENCE_GATE)
        assertSame(CenterLogSelector.LOG_DETECTOR_1, CenterLogSelector.forModel(ModelDescriptor("timbereye-log-detector", "1.0.0")))
        assertSame(CenterLogSelector.LOG_DETECTOR_1, CenterLogSelector.forModel(ModelDescriptor("timbereye-log-detector-640", "1.2.0")))
        assertSame(CenterLogSelector.LEGACY, CenterLogSelector.forModel(ModelDescriptor("timbereye-log-detector", "2.0.0")))
        assertSame(CenterLogSelector.LEGACY, CenterLogSelector.forModel(ModelDescriptor("local", "model.tflite")))
        // The recorded confidence is untouched (D5).
        assertEquals(0.55f, com.timbereye.capture.DetectedLog(box, com.timbereye.capture.PixelSize(100.0, 100.0)).recordedConfidence)
    }
}
