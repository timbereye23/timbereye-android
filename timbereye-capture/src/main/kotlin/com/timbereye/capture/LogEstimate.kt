// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.

package com.timbereye.capture

/** Measurement method (API `MeasurementMethod`). */
public enum class MeasurementMethod(public val raw: String) {
    QR_SCALE("qr_scale"), AR_SCALE("ar_scale"), ASSIGNED("assigned"), MANUAL("manual"),
}

/** How the host wants logs scaled. */
public enum class ScalingMode(public val raw: String) {
    QR_TAG("qr_tag"), AR_SCALE("ar_scale");

    public companion object {
        /** Maps the legacy preference value; unknown values fall back to [QR_TAG] as the app does. */
        public fun fromLegacyPreference(value: String?): ScalingMode = if (value == "lidar") AR_SCALE else QR_TAG
    }
}

/** Item attributes that the engine does not infer; the host injects them. */
public data class ItemAttributes(
    val species: String? = null,
    /** Nominal length in metres. */
    val lengthMeters: Double? = null,
    val grade: String? = null,
)

/** A device estimate of one log end (API `Measurement` with `stage: device_estimate`). */
public data class LogEstimate(
    val method: MeasurementMethod,
    /** Raw diameters in the legacy order: one spans the box width, two its height. */
    val diameterOneMeters: Double,
    val diameterTwoMeters: Double,
    val scale: ScaleReference,
    /** Diameter lines in the measured crop's upright space. */
    val diameterLines: DiameterLines,
    /** Tag corners in the crop's upright space (TL, TR, BR, BL). */
    val tagCorners: List<NormalizedPoint>,
    val tag: TagRead?,
    /** The log box in the measured crop. */
    val measuredRect: NormalizedRect,
    val measuredRectInFrame: NormalizedRect?,
    val quality: CaptureQuality?,
    /** The log detector's score (0 to 1) for the box this log was measured in (the last detection step); null when unknown. */
    val detectionConfidence: Double? = null,
) {
    public val diameterShortMeters: Double get() = minOf(diameterOneMeters, diameterTwoMeters)
    public val diameterLongMeters: Double get() = maxOf(diameterOneMeters, diameterTwoMeters)

    /** API `diameter_short_m`: metres, 3 dp, half away from zero. */
    public val apiDiameterShortMeters: Double get() = roundHalfAway(diameterShortMeters * 1000) / 1000
    public val apiDiameterLongMeters: Double get() = roundHalfAway(diameterLongMeters * 1000) / 1000

    private fun roundHalfAway(v: Double): Double {
        val a = Math.abs(v)
        val f = Math.floor(a)
        return Math.copySign(if (a - f >= 0.5) f + 1 else f, v)
    }
}

/**
 * QR-tag measurement (capability 2): diameter one = box width * m/unit, two = box height * m/unit,
 * in the crop the tag was read in. The scale is isotropic, so directional references are null.
 */
public object QRScaleEstimator {
    public fun estimate(
        log: DetectedLog,
        tag: TagRead,
        tagSideCm: Double = QRTagScale.LEGACY_TAG_SIDE_CM,
        generousCm: Double = QRTagScale.LEGACY_GENEROUS_CM,
        detectionConfidence: Double? = null,
    ): LogEstimate {
        val reference = QRTagScale.reference(tag, tagSideCm, generousCm)
        val one = log.rect.width * reference.metersPerUnit
        val two = log.rect.height * reference.metersPerUnit
        return LogEstimate(
            method = MeasurementMethod.QR_SCALE, diameterOneMeters = one, diameterTwoMeters = two, scale = reference,
            diameterLines = log.diameterLines, tagCorners = tag.uprightCorners, tag = tag,
            measuredRect = log.rect, measuredRectInFrame = null, quality = null,
            detectionConfidence = detectionConfidence,
        )
    }
}

/** Logging hook. The engine never prints; hosts route messages where they like. */
public interface TimbereyeLogger {
    public fun log(level: TimbereyeLogLevel, message: String, fields: Map<String, String>)
}

public enum class TimbereyeLogLevel { DEBUG, INFO, WARNING, ERROR }

public fun TimbereyeLogger.debug(m: String, fields: Map<String, String> = emptyMap()): Unit = log(TimbereyeLogLevel.DEBUG, m, fields)
public fun TimbereyeLogger.info(m: String, fields: Map<String, String> = emptyMap()): Unit = log(TimbereyeLogLevel.INFO, m, fields)
public fun TimbereyeLogger.warning(m: String, fields: Map<String, String> = emptyMap()): Unit = log(TimbereyeLogLevel.WARNING, m, fields)
public fun TimbereyeLogger.error(m: String, fields: Map<String, String> = emptyMap()): Unit = log(TimbereyeLogLevel.ERROR, m, fields)

/** The legacy `[LidarMetrics] event=<e> k=v k=v` line, fields sorted by their `k=v` text. */
public fun TimbereyeLogger.metric(event: String, fields: Map<String, String> = emptyMap()) {
    log(TimbereyeLogLevel.DEBUG, MetricLine.format(event, fields), fields)
}

public object MetricLine {
    public fun format(event: String, fields: Map<String, String>): String {
        var payload = "[LidarMetrics] event=$event"
        if (fields.isNotEmpty()) payload += " " + fields.map { "${it.key}=${it.value}" }.sorted().joinToString(" ")
        return payload
    }
}

/** A logger that drops everything. */
public object SilentLogger : TimbereyeLogger {
    override fun log(level: TimbereyeLogLevel, message: String, fields: Map<String, String>) {}
}

/** Everything the engine needs from the host, injected (no global state). */
public data class CaptureContext(
    val scalingMode: ScalingMode,
    val attributes: ItemAttributes = ItemAttributes(),
    /** Printed tag side in cm; defaults to the app's 6.2 cm. */
    val tagSideCm: Double = QRTagScale.LEGACY_TAG_SIDE_CM,
    val logger: TimbereyeLogger = SilentLogger,
)
