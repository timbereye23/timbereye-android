// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Small checks the golden vectors do not cover directly. */
class EngineUnitTest {
    private val tag = TagRead(
        "T", topLeft = NormalizedPoint(0.4, 0.4), topRight = NormalizedPoint(0.5, 0.4),
        bottomRight = NormalizedPoint(0.5, 0.5), bottomLeft = NormalizedPoint(0.4, 0.5),
    )

    @Test
    fun boundingBoxIsDerivedFromCornersWhenNotGiven() {
        assertEquals(NormalizedRect(0.4, 0.4, 0.5 - 0.4, 0.5 - 0.4), tag.boundingBox)
    }

    @Test
    fun effectiveTagSideIsSixPointThreeCentimetres() {
        // A perfectly square, axis-aligned tag whose side is 0.1 units: the sides give 6.3 / 0.1 cm,
        // the diagonals the same to within float rounding (D1).
        val m = QRTagScale.metersPerUnit(tag)
        assertEquals(0.63, m, 1e-6)
        assertEquals(6.3, (QRTagScale.LEGACY_TAG_SIDE_CM + QRTagScale.LEGACY_GENEROUS_CM), 1e-12)
    }

    @Test
    fun qrScaleSessionAcceptsEachPayloadOnce() {
        val s = QRScaleSession()
        assertTrue(s.accept("A"))
        assertFalse(s.accept("A"))
        assertTrue(s.isUnused("B"))
        assertEquals(listOf("A"), s.usedPayloads)
    }

    @Test
    fun apiDiametersRoundHalfAwayFromZeroToThreeDecimals() {
        val e = QRScaleEstimator.estimate(DetectedLog(NormalizedRect(0.1, 0.1, 0.8, 0.78), PixelSize(900.0, 900.0)), tag)
        assertEquals(Math.round(e.diameterShortMeters * 1000) / 1000.0, e.apiDiameterShortMeters)
    }

    @Test
    fun metricLineSortsFieldsByText() {
        assertEquals("[LidarMetrics] event=x a=2 b=1", MetricLine.format("x", mapOf("b" to "1", "a" to "2")))
    }

    @Test
    fun scalingModeFallsBackToTag() {
        assertEquals(ScalingMode.AR_SCALE, ScalingMode.fromLegacyPreference("lidar"))
        assertEquals(ScalingMode.QR_TAG, ScalingMode.fromLegacyPreference("anything"))
        assertEquals(ScalingMode.QR_TAG, ScalingMode.fromLegacyPreference(null))
    }
}
