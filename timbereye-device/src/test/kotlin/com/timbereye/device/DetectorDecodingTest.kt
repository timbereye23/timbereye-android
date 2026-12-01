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
import com.timbereye.capture.NormalizedRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DetectorDecodingTest {
    private val v5 = DetectorOutputSpec(inputConvention = DetectorOutputSpec.InputConvention.SCALE_FILL)

    /** Rows of `cx, cy, w, h, obj, cls` in 640 px input coordinates. */
    private fun rows(vararg r: FloatArray): FloatArray = r.fold(FloatArray(0)) { a, b -> a + b }

    @Test
    fun decodesYoloV5RowsWithObjectnessTimesClass() {
        val out = rows(
            floatArrayOf(320f, 320f, 200f, 100f, 0.9f, 0.8f), // 0.72
            floatArrayOf(100f, 100f, 50f, 50f, 0.5f, 0.4f), // 0.20, below 0.25
        )
        val boxes = DetectionDecoder.decode(out, intArrayOf(1, 2, 6), v5, 640, 640)
        assertEquals(1, boxes.size)
        val b = boxes[0]
        assertEquals(0.72f, b.confidence, 1e-6f)
        assertEquals("log", b.label)
        assertEquals(NormalizedRect(220.0 / 640, 270.0 / 640, 200.0 / 640, 100.0 / 640).toArray().toList(), b.rect.toArray().toList().map { it }, "rect")
    }

    @Test
    fun confidenceThresholdIsInclusiveAt025() {
        val out = rows(floatArrayOf(320f, 320f, 100f, 100f, 1f, 0.25f), floatArrayOf(100f, 100f, 50f, 50f, 1f, 0.2499f))
        assertEquals(1, DetectionDecoder.decode(out, intArrayOf(1, 2, 6), v5, 640, 640).size)
    }

    @Test
    fun nmsDropsOverlapsAboveIou045AndKeepsTheHighest() {
        // Two boxes of 100x100 shifted by d: IoU = (100-d)/(100+d). d = 37 -> 0.4599 (kept), d = 38 -> 0.4493 (kept), d = 30 -> 0.538 (dropped).
        val a = floatArrayOf(300f, 300f, 100f, 100f, 1f, 0.9f)
        val dropped = floatArrayOf(330f, 300f, 100f, 100f, 1f, 0.8f)
        val kept = floatArrayOf(300f, 500f, 100f, 100f, 1f, 0.7f)
        val boxes = DetectionDecoder.decode(rows(dropped, a, kept), intArrayOf(1, 3, 6), v5, 640, 640)
        assertEquals(listOf(0.9f, 0.7f), boxes.map { it.confidence })
        val r1 = NormalizedRect(0.0, 0.0, 100.0, 100.0)
        assertTrue(DetectionDecoder.iou(r1, NormalizedRect(37.0, 0.0, 100.0, 100.0)) > 0.45f)
        assertTrue(DetectionDecoder.iou(r1, NormalizedRect(38.0, 0.0, 100.0, 100.0)) < 0.45f)
        val two = DetectionDecoder.decode(rows(a, floatArrayOf(338f, 300f, 100f, 100f, 1f, 0.8f)), intArrayOf(1, 2, 6), v5, 640, 640)
        assertEquals(2, two.size, "IoU 0.4493 is below 0.45: both kept")
    }

    @Test
    fun nmsIsPerClass() {
        val spec = v5.copy(labels = listOf("log", "tag"))
        val out = rows(floatArrayOf(300f, 300f, 100f, 100f, 1f, 0.9f, 0.1f), floatArrayOf(300f, 300f, 100f, 100f, 1f, 0.1f, 0.8f))
        val boxes = DetectionDecoder.decode(out, intArrayOf(1, 2, 7), spec, 640, 640)
        assertEquals(listOf("log", "tag"), boxes.map { it.label })
    }

    @Test
    fun transposedLayoutWithoutObjectnessAndCornerBoxes() {
        // [1, 4 + 1, N]: x0, y0, x1, y1, score per column; already normalised.
        val spec = DetectorOutputSpec(
            layout = DetectorOutputSpec.Layout.ATTRIBUTES_BY_ANCHORS, boxFormat = DetectorOutputSpec.BoxFormat.CORNERS,
            hasObjectness = false, coordinates = DetectorOutputSpec.Coordinates.NORMALIZED,
            inputConvention = DetectorOutputSpec.InputConvention.SCALE_FILL,
        )
        val n = 3
        val cols = listOf(floatArrayOf(0.1f, 0.2f, 0.5f, 0.6f, 0.9f), floatArrayOf(0.6f, 0.6f, 0.9f, 0.9f, 0.3f), floatArrayOf(0f, 0f, 0f, 0f, 0f))
        val out = FloatArray(5 * n)
        for (k in 0 until 5) for (i in 0 until n) out[k * n + i] = cols[i][k]
        val boxes = DetectionDecoder.decode(out, intArrayOf(1, 5, n), spec, 320, 320)
        assertEquals(2, boxes.size)
        assertEquals(0.1f.toDouble(), boxes[0].rect.x, 1e-7)
        assertEquals((0.5f - 0.1f).toDouble(), boxes[0].rect.width, 1e-7)
    }

    /** The iPhone feeds the model a vertically mirrored image; boxes are flipped back into detector space. */
    @Test
    fun iosConventionFlipsBoxesBackVertically() {
        val spec = DetectorOutputSpec() // IOS_SCALE_FILL_DOWN_MIRRORED
        val out = floatArrayOf(320f, 160f, 128f, 64f, 1f, 0.9f) // top part of the mirrored input
        val b = DetectionDecoder.decode(out, intArrayOf(1, 1, 6), spec, 640, 640).single()
        assertEquals(0.2, b.rect.width, 1e-12)
        assertEquals(1 - (128.0 / 640) - 0.1, b.rect.y, 1e-12) // bottom part of the detector buffer
        assertEquals(0.4, b.rect.x, 1e-12)
    }

    @Test
    fun theEngineGateStillAppliesAfterDecoding() {
        // A 0.5 box survives decoding (>= 0.25) but the engine's centre-log gate (> 0.55) refuses it.
        val out = floatArrayOf(320f, 320f, 200f, 200f, 1f, 0.5f)
        val boxes = DetectionDecoder.decode(out, intArrayOf(1, 1, 6), v5, 640, 640)
        assertEquals(1, boxes.size)
        assertEquals(null, CenterLogSelector.LEGACY.select(boxes))
    }

    @Test
    fun refusesATensorThatDoesNotMatchTheSpec() {
        assertFailsWith<IllegalArgumentException> { DetectionDecoder.decode(FloatArray(14), intArrayOf(1, 2, 7), v5, 640, 640) }
    }
}
