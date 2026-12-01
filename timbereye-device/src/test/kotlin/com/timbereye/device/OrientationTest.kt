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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OrientationTest {
    private val sensor = BufferSize(1280, 960)
    private val probes = listOf(PixelPoint(0.0, 0.0), PixelPoint(1280.0, 0.0), PixelPoint(1280.0, 960.0), PixelPoint(0.0, 960.0), PixelPoint(311.5, 702.25))

    private fun near(a: PixelPoint, b: PixelPoint) = assertTrue(Math.abs(a.x - b.x) < 1e-9 && Math.abs(a.y - b.y) < 1e-9, "$a != $b")

    @Test
    fun matrixAndPointRotationAgreeForEveryQuarterTurn() {
        for (t in QuarterTurn.entries) {
            val m = Affine2D.rotation(t, sensor.width.toDouble(), sensor.height.toDouble())
            for (p in probes) near(m.apply(p.x, p.y), rotatePixel(p, sensor, t))
            // The rotated buffer's corners are exactly its own corners.
            val r = sensor.rotated(t)
            val corners = probes.take(4).map { rotatePixel(it, sensor, t) }.toSet()
            assertEquals(setOf(PixelPoint(0.0, 0.0), PixelPoint(r.width.toDouble(), 0.0), PixelPoint(r.width.toDouble(), r.height.toDouble()), PixelPoint(0.0, r.height.toDouble())), corners)
        }
    }

    @Test
    fun quarterTurnArithmetic() {
        assertEquals(QuarterTurn.R270, QuarterTurn.fromDegrees(-90))
        assertEquals(QuarterTurn.R0, QuarterTurn.fromDegrees(720))
        assertEquals(QuarterTurn.R180, QuarterTurn.R90 + QuarterTurn.R90)
        assertEquals(QuarterTurn.R90, QuarterTurn.R270.inverse)
        for (a in QuarterTurn.entries) for (b in QuarterTurn.entries) assertEquals(a, (a + b) - b)
    }

    @Test
    fun rotation90IsTheIphoneLayoutAndNeedsNoPixelRotation() {
        val g = FrameGeometry(sensor, 90)
        assertTrue(g.isDetectorNative)
        assertEquals(sensor, g.detector)
        assertEquals(BufferSize(960, 1280), g.upright)
        assertEquals(Affine2D.scale(1.0 / 1280, 1.0 / 960), g.sensorToDetectorNormalized)
    }

    /**
     * The defining property: for every CameraX rotation, detector space followed by the engine's
     * upright transform (1 - y, x) lands on the same point as CameraX's own rotation to upright.
     */
    @Test
    fun detectorThenEngineUprightEqualsCameraXUprightForAllRotations() {
        for (deg in listOf(0, 90, 180, 270)) {
            val g = FrameGeometry(sensor, deg)
            val upright = sensor.rotated(g.toUpright)
            assertEquals(upright, g.upright, "rotation $deg")
            for (p in probes) {
                val viaEngine = g.sensorPixelToDetector(p).upright
                val viaCameraX = rotatePixel(p, sensor, g.toUpright).let { NormalizedPoint(it.x / upright.width, it.y / upright.height) }
                assertTrue(Math.abs(viaEngine.x - viaCameraX.x) < 1e-12 && Math.abs(viaEngine.y - viaCameraX.y) < 1e-12, "rotation $deg point $p: $viaEngine vs $viaCameraX")
                // The stored matrix does the same as the function.
                val m = g.detectorToUprightNormalized.after(g.sensorToDetectorNormalized).apply(p.x, p.y)
                assertTrue(Math.abs(m.x - viaCameraX.x) < 1e-12 && Math.abs(m.y - viaCameraX.y) < 1e-12)
            }
        }
    }

    @Test
    fun detectorToUprightMatrixIsTheEngineTransform() {
        val p = NormalizedPoint(0.2, 0.7)
        val m = FrameGeometry.DETECTOR_TO_UPRIGHT.apply(p.x, p.y)
        assertEquals(p.upright.x, m.x, 1e-15)
        assertEquals(p.upright.y, m.y, 1e-15)
    }

    @Test
    fun normalizedRotationMatchesPixelRotation() {
        for (t in QuarterTurn.entries) {
            val p = PixelPoint(311.5, 702.25)
            val n = rotateNormalized(NormalizedPoint(p.x / sensor.width, p.y / sensor.height), t)
            val r = sensor.rotated(t)
            val q = rotatePixel(p, sensor, t)
            assertEquals(q.x / r.width, n.x, 1e-12)
            assertEquals(q.y / r.height, n.y, 1e-12)
        }
    }

    @Test
    fun previewFillCenterCropsTheLongSideAndCentres() {
        // A 960x1280 upright picture in a 1080x1920 view: scale 1.5, 1440x1920, 180 px cut each side.
        val m = PreviewMapping(BufferSize(960, 1280), 1080.0, 1920.0)
        near(m.toView(NormalizedPoint(0.0, 0.0)), PixelPoint(-180.0, 0.0))
        near(m.toView(NormalizedPoint(1.0, 1.0)), PixelPoint(1260.0, 1920.0))
        near(m.toView(NormalizedPoint(0.5, 0.5)), PixelPoint(540.0, 960.0))
        val fit = PreviewMapping(BufferSize(960, 1280), 1080.0, 1920.0, PreviewScale.FIT_CENTER)
        near(fit.toView(NormalizedPoint(0.0, 0.0)), PixelPoint(0.0, 240.0))
        // Detector space goes through the engine's upright transform: detector (0, 0) is upright (1, 0).
        near(m.detectorToView(NormalizedPoint(0.0, 0.0)), m.toView(NormalizedPoint(1.0, 0.0)))
    }

    @Test
    fun detectorRectsTurnUprightLikeTheirCorners() {
        val r = com.timbereye.capture.NormalizedRect(0.1, 0.2, 0.3, 0.4)
        val u = r.toUpright()
        val corners = listOf(NormalizedPoint(r.minX, r.minY), NormalizedPoint(r.maxX, r.maxY)).map { it.upright }
        assertEquals(minOf(corners[0].x, corners[1].x), u.minX, 1e-12)
        assertEquals(minOf(corners[0].y, corners[1].y), u.minY, 1e-12)
        assertEquals(r.height, u.width, 1e-12)
        assertEquals(r.width, u.height, 1e-12)
    }
}
