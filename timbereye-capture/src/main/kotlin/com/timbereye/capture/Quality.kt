// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture

/** Why an AR-scale capture was rejected. Types only: the AR scale engine is not ported (spec 4.7). */
public enum class CaptureRejection(public val raw: String) {
    NO_SAMPLE_SET("no_sample_set"),
    INVALID_MEASUREMENT("invalid_measurement"),
    DEPTH_SPREAD_RISK("depth_spread_risk"),
    LOW_ENDPOINT_CONFIDENCE("low_endpoint_confidence"),
    SMALL_LOG_UNSTABLE("small_log_unstable"),
    CATASTROPHIC_UNDER_MEASURE("catastrophic_under_measure"),
    DIRECTIONAL_SPREAD_RISK("directional_spread_risk"),
    OUTLIER_GUARD("outlier_guard"),
}

/** The quality gate scores recorded with a measurement (AR scale only). */
public data class CaptureQuality(
    val qualityScore: Double,
    val averageEndpointConfidence: Double,
    val spreadRatio: Double,
    val estimatedPlaneHitCount: Int,
    val diameterOneInches: Double,
    val diameterTwoInches: Double,
    val averageDiameterInches: Double,
    val classBucketInches: Int,
    val isSevereUnderMeasure: Boolean,
    val failureReason: CaptureRejection? = null,
)

/** What the targeting overlay shows before capture. */
public data class PreviewAssessment(
    val hitQualityScore: Double,
    val endpointLeftConfidence: Double,
    val endpointRightConfidence: Double,
    val likelyOvershoot: Boolean,
    val depthSpreadMeters: Double,
    val maxDepthSpreadMeters: Double,
    val detectedClassBucket: Int?,
    val estimatedShortDiameterCentimeters: Double?,
)

/** Metres to inches as the legacy code converts (39.3701, not 1 / 0.0254; D18). */
public const val LEGACY_INCHES_PER_METER: Double = 39.3701

/** Diameter class buckets in inches. */
public object DiameterClass {
    /** >= 40 cm: 16; >= 30: 12; >= 25: 10; >= 20: 8; else 6 ("Pulp"). */
    public fun bucketInches(shortDiameterCm: Double): Int {
        if (shortDiameterCm >= 40) return 16
        if (shortDiameterCm >= 30) return 12
        if (shortDiameterCm >= 25) return 10
        if (shortDiameterCm >= 20) return 8
        return 6
    }

    /** "Pulp" for 6 and below, otherwise `12"`. */
    public fun label(bucketInches: Int): String = if (bucketInches <= 6) "Pulp" else "$bucketInches\""

    public fun shortDiameterCm(oneMeters: Double, twoMeters: Double): Double = minOf(oneMeters * 100.0, twoMeters * 100.0)

    /** Classes treated as "in family" with a dominant class. */
    public fun allowed(forDominant: Int): Set<Int> = when (forDominant) {
        6 -> setOf(6, 8)
        10 -> setOf(8, 10, 12)
        12 -> setOf(10, 12, 16)
        8 -> setOf(6, 8, 10)
        16 -> setOf(12, 16)
        else -> setOf(6, 8, 10, 12, 16)
    }
}
