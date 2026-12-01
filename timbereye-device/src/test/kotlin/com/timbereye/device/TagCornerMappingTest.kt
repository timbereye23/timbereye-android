// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.DetectedLog
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.QRTagScale
import com.timbereye.capture.TagRead
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TagCornerMappingTest {
    private val rotations = listOf(0, 90, 180, 270)

    /**
     * Every `qr_scale_measurement` vector, for each of the four CameraX rotations: synthesise the
     * corners ML Kit would report for that tag on that sensor buffer (clockwise from the code's
     * top-left, sensor pixels), map them back with the production mapping, run the engine, and
     * compare with the vector's expected output under the vectors' own tolerances.
     */
    @Test
    fun goldenQrScaleVectorsSurviveTheMlKitRoundTripInAllFourRotations() {
        val cases = loadVectors("qr_scale_measurement")
        var compared = 0
        var worstScale = 0.0
        for (case in cases) {
            val input = case["input"] as Map<*, *>
            val expected = case["expected"] as Map<*, *>
            val t = input["tag"] as? Map<*, *> ?: continue
            val vectorTag = tagOf(t)
            val crop = nums(input["crop_size"]).let { BufferSize(it[0].toInt(), it[1].toInt()) }
            val log = rect(input["log_rect"])
            for (deg in rotations) {
                val toDetector = QuarterTurn.fromDegrees(deg - 90)
                val sensorBuffer = crop.rotated(toDetector.inverse)
                val mlkit = MlKitCornerMapping.toMlKitCorners(vectorTag, sensorBuffer, toDetector)
                val tag = assertNotNull(MlKitCornerMapping.toTagRead(vectorTag.payload, mlkit, sensorBuffer, toDetector))
                val id = "${case["id"]} rotation $deg"
                val mpu = QRTagScale.metersPerUnit(tag)
                assertTrue(relClose(num(expected["m_per_unit"]), mpu, 1e-6), "$id m_per_unit")
                if (mpu.isFinite()) worstScale = maxOf(worstScale, Math.abs(num(expected["m_per_unit"]) - mpu) / num(expected["m_per_unit"]))
                assertEquals(expected["head_on"], QRTagScale.isHeadOn(tag), "$id head_on")
                assertEquals(expected["contained"], QRTagScale.isContained(tag, log), "$id contained")
                assertEquals(expected["accepted"], QRTagScale.chooseTag(listOf(tag), log).choice == QRTagScale.TagChoice.ACCEPTED, "$id accepted")
                val e = QRScaleEstimator.estimate(DetectedLog(log, PixelSize(crop.width.toDouble(), crop.height.toDouble())), tag)
                assertTrue(relClose(num(expected["diameter_one_m"]), e.diameterOneMeters, 1e-6), "$id d1")
                assertTrue(relClose(num(expected["diameter_two_m"]), e.diameterTwoMeters, 1e-6), "$id d2")
                val up = (expected["tag_points_upright"] as List<*>).map(::pt)
                up.zip(tag.uprightCorners).forEach { (a, b) -> assertTrue(relClose(a.x, b.x, 1e-9) && relClose(a.y, b.y, 1e-9), "$id upright corners") }
                assertEquals(expected["tag_payload"], tag.payload)
                compared++
            }
        }
        assertEquals(250 * 4, compared)
        println("CORNER-MAPPING vectors=${compared / 4} rotations=4 comparisons=$compared worst_rel_m_per_unit=$worstScale")
    }

    /** A plain (non-reversed) mapping would disagree with the iPhone's head-on decision on some vectors. */
    @Test
    fun theHandednessMattersForHeadOnAndIsNegativeInTheVectors() {
        var naiveDisagreements = 0
        var negative = 0
        var tags = 0
        for (case in loadVectors("qr_scale_measurement")) {
            val t = (case["input"] as Map<*, *>)["tag"] as? Map<*, *> ?: continue
            val v = tagOf(t)
            tags++
            if (MlKitCornerMapping.signedArea2(v) < 0) negative++
            val buffer = BufferSize(1000, 1000)
            val c = MlKitCornerMapping.toMlKitCorners(v, buffer)
            val naive = TagRead(v.payload, "qr", toN(c[0]), toN(c[1]), toN(c[2]), toN(c[3]))
            val mapped = MlKitCornerMapping.toTagRead(v.payload, c, buffer)!!
            assertEquals(QRTagScale.isHeadOn(v), QRTagScale.isHeadOn(mapped))
            // The scale is the same either way (the six lengths are the same set).
            assertTrue(relClose(QRTagScale.metersPerUnit(v), QRTagScale.metersPerUnit(naive), 1e-6))
            if (QRTagScale.isHeadOn(naive) != QRTagScale.isHeadOn(v)) naiveDisagreements++
        }
        assertEquals(248, negative, "vectors with negative handedness (two are degenerate)")
        println("CORNER-MAPPING handedness: negative=$negative of $tags; a non-reversed mapping changes head_on in $naiveDisagreements vectors")
    }

    private fun toN(p: PixelPoint) = NormalizedPoint(p.x / 1000, p.y / 1000)

    /**
     * A physical tag seen by the user: code top-left at the upper left of the upright picture, the
     * code rotated by a few degrees. Whatever the sensor orientation, the mapped TagRead is the same
     * detector-space tag, with the iPhone handedness and the code's top-left as TL.
     */
    @Test
    fun samePhysicalTagGivesTheSameTagReadForEverySensorOrientation() {
        val sensor = BufferSize(1280, 960)
        val reads = HashMap<Int, TagRead>()
        for (deg in rotations) {
            val g = FrameGeometry(sensor, deg)
            val upright = g.upright
            // Code corners in upright pixels, clockwise from the code's top-left (as the user sees it).
            val cx = upright.width * 0.45
            val cy = upright.height * 0.52
            val s = upright.width * 0.08
            val a = Math.toRadians(7.0)
            val code = listOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0).map { (u, v) ->
                PixelPoint(cx + s * (u * Math.cos(a) - v * Math.sin(a)), cy + s * (u * Math.sin(a) + v * Math.cos(a)))
            }
            // What ML Kit reports on the SENSOR buffer at rotation 0: the same corners, in sensor pixels.
            val inSensor = code.map { rotatePixel(it, upright, g.toUpright.inverse) }
            val tag = assertNotNull(MlKitCornerMapping.fromSensor("TE-1", inSensor, g))
            assertTrue(MlKitCornerMapping.signedArea2(tag) < 0, "iPhone handedness at rotation $deg")
            // TL is the code's top-left: in upright space it is the upper-left corner.
            val tl = tag.uprightCorners[0]
            assertTrue(tag.uprightCorners.all { tl.x <= it.x + 0.02 && tl.y <= it.y + 0.03 }, "TL upper-left at rotation $deg: ${tag.uprightCorners}")
            reads[deg] = tag
        }
        for ((deg, t) in reads) {
            // Same upright picture shape: 90 and 270 are portrait buffers, 0 and 180 landscape.
            val ref = reads[if (deg == 0 || deg == 180) 0 else 90]!!
            listOf(t.topLeft to ref.topLeft, t.topRight to ref.topRight, t.bottomRight to ref.bottomRight, t.bottomLeft to ref.bottomLeft).forEach { (p, q) ->
                assertTrue(Math.abs(p.x - q.x) < 1e-12 && Math.abs(p.y - q.y) < 1e-12, "rotation $deg differs")
            }
            assertTrue(relClose(QRTagScale.metersPerUnit(ref), QRTagScale.metersPerUnit(t), 1e-6))
        }
    }

    /** ML Kit reports integer pixels; on a 1000 px crop the scale moves by well under a percent. */
    @Test
    fun integerCornersMoveTheScaleByLessThanTheReaderNoise() {
        var worst = 0.0
        for (case in loadVectors("qr_scale_measurement")) {
            val input = case["input"] as Map<*, *>
            val t = input["tag"] as? Map<*, *> ?: continue
            val v = tagOf(t)
            val crop = nums(input["crop_size"]).let { BufferSize(it[0].toInt(), it[1].toInt()) }
            val c = MlKitCornerMapping.toMlKitCorners(v, crop).map { PixelPoint(Math.rint(it.x), Math.rint(it.y)) }
            val r = MlKitCornerMapping.toTagRead(v.payload, c, crop)!!
            // Random cases only: the edge cases include sub-pixel tags that rounding collapses.
            if (!(case["id"] as String).startsWith("random-")) continue
            worst = maxOf(worst, Math.abs(QRTagScale.metersPerUnit(r) / QRTagScale.metersPerUnit(v) - 1))
        }
        println("CORNER-MAPPING integer pixel corners: worst relative m_per_unit change $worst")
        assertTrue(worst < 0.03)
    }

    @Test
    fun rejectsWhatTheEngineIgnores() {
        val four = listOf(PixelPoint(0.0, 0.0), PixelPoint(1.0, 0.0), PixelPoint(1.0, 1.0), PixelPoint(0.0, 1.0))
        assertNull(MlKitCornerMapping.toTagRead("", four, BufferSize(10, 10)))
        assertNull(MlKitCornerMapping.toTagRead(null, four, BufferSize(10, 10)))
        assertNull(MlKitCornerMapping.toTagRead("x", four.take(3), BufferSize(10, 10)))
        assertNull(MlKitCornerMapping.toTagRead("x", null, BufferSize(10, 10)))
        val t = MlKitCornerMapping.toTagRead("x", four, BufferSize(10, 10))!!
        assertEquals(NormalizedPoint(0.0, 0.0), t.topLeft)
        assertEquals(NormalizedPoint(0.0, 0.1), t.topRight)
        assertEquals(NormalizedPoint(0.1, 0.1), t.bottomRight)
        assertEquals(NormalizedPoint(0.1, 0.0), t.bottomLeft)
    }
}
