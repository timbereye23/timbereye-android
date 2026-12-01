// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.capture.CaptureQuality
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.LocationFix
import com.timbereye.capture.LogEstimate
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.TagRead
import com.timbereye.json.IsoDates
import com.timbereye.json.Json

// Request bodies for the capture-token operations (OpenAPI `ScanCreate`, `ScanItemsRequest`,
// `ObservationsRequest`, `CreateImageRequest`, `ScanImageUpload`). This file is the ONE place where
// engine and journal values become API fields (units, rounding, field names). Each body renders to
// a JSON tree (`toTree`) that `Json.writeCompact` serialises with sorted keys, so equal content is
// always equal bytes. Tests validate the trees against the request schemas of the YAML.

/** API limits that shape batching (spec 3.4). */
public object ApiLimits {
    public const val MAX_ITEMS_PER_BATCH: Int = 100
    public const val MAX_OBSERVATIONS_PER_BATCH: Int = 500
    public const val MAX_MULTIPART_IMAGE_BYTES: Int = 10 * 1024 * 1024
}

/** `ModelRef`: a model and its version, recorded as `id@version`. */
public data class ModelRef(val id: String, val version: String) {
    public constructor(d: ModelDescriptor) : this(d.id, d.version)

    public fun toTree(): Map<String, Any?> = mapOf("id" to id, "version" to version)
}

/** `Location`: a device fix; the time of the fix, never the time of sending. */
public data class LocationBody(val lat: Double, val lon: Double, val accuracyM: Double?, val capturedAtMillis: Long?) {
    public constructor(f: LocationFix) : this(f.lat, f.lon, f.accuracyM, f.capturedAtMillis)

    public fun toTree(): Map<String, Any?> =
        mapOf("lat" to lat, "lon" to lon, "accuracy_m" to accuracyM, "captured_at" to capturedAtMillis?.let(IsoDates::format))
}

/** `NormalizedBox` from the journal's `[x, y, width, height]`. */
public fun normalizedBox(rect: List<Double>): Map<String, Any?> =
    mapOf("x" to rect[0], "y" to rect[1], "width" to rect[2], "height" to rect[3])

/** `ScanCreate`. `clientId` is the journal scan's client id: a retry returns the same scan. */
public data class ScanCreateRequest(
    val clientId: String,
    val method: String,
    val intent: String?,
    val groupId: String?,
    val devicePlatform: String?,
    val deviceModel: String?,
    val deviceOs: String?,
    val sdkName: String?,
    val sdkVersion: String?,
    val detector: ModelRef?,
    val location: LocationBody?,
    val startedAtMillis: Long?,
    val metadata: Map<String, String> = emptyMap(),
    /** Host app version (`app_version`); the server copies it into the measurements' provenance. */
    val appVersion: String? = null,
) {
    public fun toTree(): Map<String, Any?> = mapOf(
        "client_id" to clientId, "method" to method, "intent" to intent, "group_id" to groupId, "app_version" to appVersion,
        "device" to if (devicePlatform == null && deviceModel == null && deviceOs == null) null
        else mapOf("platform" to devicePlatform, "model" to deviceModel, "os" to deviceOs),
        "sdk" to if (sdkName == null && sdkVersion == null) null else mapOf("name" to sdkName, "version" to sdkVersion),
        "models" to detector?.let { mapOf("detector" to it.toTree()) },
        "location" to location?.toTree(), "started_at" to startedAtMillis?.let(IsoDates::format),
        "metadata" to metadata.takeIf { it.isNotEmpty() },
    )
}

/** `Tag`. */
public data class TagBody(val payload: String, val symbology: String = "qr", val sideMm: Double? = null) {
    public constructor(t: TagRead, sideMm: Double?) : this(t.payload, t.symbology, sideMm)

    public fun toTree(): Map<String, Any?> = mapOf("payload" to payload, "symbology" to symbology, "side_mm" to sideMm)
}

/**
 * `MeasurementInput` with `stage: device_estimate`. Diameters are metres rounded to 3 dp half away
 * from zero (the legacy rule, `LogEstimate.apiDiameterShortMeters`). No `provenance` is sent: the
 * server fills detector, SDK, app version, device model and OS from the scan (and refuses an
 * `actor`). The 50-point `perimeter` is not sent: the engine has no outline of the log end. The
 * evidence fields (`tag_corners`, `diameter_lines`, `measured_rect`) are sent when the journal has them.
 */
public data class MeasurementBody(
    val method: String,
    val diameterShortM: Double,
    val diameterLongM: Double,
    val scaleSource: String,
    val tagSideMm: Double?,
    val mPerUnitX: Double,
    val mPerUnitY: Double,
    val qualityConfidence: Double?,
    val rejectionGates: Map<String, Double>,
    /** Four `[x, y]` points in the item image's upright space, or null. */
    val tagCorners: List<List<Double>>? = null,
    /** Two segments `[[x1, y1], [x2, y2]]` in the engine's order, or null. */
    val diameterLines: List<List<List<Double>>>? = null,
    /** `[x, y, width, height]` of the log in the measured crop, or null. */
    val measuredRect: List<Double>? = null,
    /** The log detector's score (0 to 1) for the measured box: sent as `quality.detection_confidence` when non-null. */
    val detectionConfidence: Double? = null,
) {
    public fun toTree(): Map<String, Any?> = mapOf(
        "stage" to "device_estimate", "method" to method,
        "diameter_short_m" to diameterShortM, "diameter_long_m" to diameterLongM,
        "scale" to mapOf("source" to scaleSource, "side_mm" to tagSideMm, "m_per_unit_x" to mPerUnitX, "m_per_unit_y" to mPerUnitY),
        "quality" to if (qualityConfidence == null && rejectionGates.isEmpty()) {
            detectionConfidence?.let { mapOf("detection_confidence" to it) }
        } else {
            mapOf("confidence" to qualityConfidence, "rejection_gates" to rejectionGates.takeIf { it.isNotEmpty() }) +
                (detectionConfidence?.let { mapOf("detection_confidence" to it) } ?: emptyMap())
        },
        "tag_corners" to tagCorners?.takeIf { it.size == 4 }, "diameter_lines" to diameterLines?.takeIf { it.size == 2 },
        "measured_rect" to measuredRect?.takeIf { it.size == 4 }?.let(::normalizedBox),
    )

    public companion object {
        /** Metres to 3 dp, half away from zero (equal to `LogEstimate.apiDiameterShortMeters`). */
        public fun roundMeters(v: Double): Double {
            val x = v * 1000
            val a = Math.abs(x)
            val f = Math.floor(a)
            return Math.copySign(if (a - f >= 0.5) f + 1 else f, x) / 1000
        }

        /**
         * The primitive form both the live engine type and the journal's stored measurement map
         * through, so they cannot drift. Raw diameters are in the engine's order; short and long are
         * their min and max. Directional scale factors default to the isotropic one (`qr_tag`).
         */
        public fun of(
            method: String,
            diameterOneM: Double,
            diameterTwoM: Double,
            scaleSource: String,
            tagSideMm: Double?,
            metersPerUnit: Double,
            metersPerUnitHorizontal: Double?,
            metersPerUnitVertical: Double?,
            quality: QualityInput?,
            tagCorners: List<List<Double>>?,
            diameterOne: List<List<Double>>?,
            diameterTwo: List<List<Double>>?,
            measuredRect: List<Double>?,
            detectionConfidence: Double? = null,
        ): MeasurementBody = MeasurementBody(
            method = method,
            diameterShortM = roundMeters(minOf(diameterOneM, diameterTwoM)),
            diameterLongM = roundMeters(maxOf(diameterOneM, diameterTwoM)),
            scaleSource = scaleSource, tagSideMm = tagSideMm,
            mPerUnitX = metersPerUnitHorizontal ?: metersPerUnit, mPerUnitY = metersPerUnitVertical ?: metersPerUnit,
            qualityConfidence = quality?.qualityScore,
            rejectionGates = quality?.let {
                mapOf(
                    "average_endpoint_confidence" to it.averageEndpointConfidence, "spread_ratio" to it.spreadRatio,
                    "estimated_plane_hit_count" to it.estimatedPlaneHitCount.toDouble(), "class_bucket_in" to it.classBucketIn.toDouble(),
                    "severe_under_measure" to if (it.severeUnderMeasure) 1.0 else 0.0,
                )
            } ?: emptyMap(),
            tagCorners = tagCorners?.takeIf { it.size == 4 },
            diameterLines = if (diameterOne != null && diameterTwo != null && diameterOne.size == 2 && diameterTwo.size == 2) listOf(diameterOne, diameterTwo) else null,
            measuredRect = measuredRect,
            detectionConfidence = detectionConfidence,
        )

        /** From the engine's estimate. */
        public fun from(e: LogEstimate): MeasurementBody {
            fun pts(p: List<NormalizedPoint>): List<List<Double>> = p.map { listOf(it.x, it.y) }
            return of(
                e.method.raw, e.diameterOneMeters, e.diameterTwoMeters, e.scale.source.raw, e.scale.tagSideMm, e.scale.metersPerUnit,
                e.scale.metersPerUnitHorizontal, e.scale.metersPerUnitVertical, e.quality?.let(::QualityInput),
                pts(e.tagCorners), pts(e.diameterLines.one), pts(e.diameterLines.two), e.measuredRect.toArray().toList(),
                e.detectionConfidence,
            )
        }
    }
}

/** The quality gate scores (AR scale), as the journal stores them. */
public data class QualityInput(
    val qualityScore: Double,
    val averageEndpointConfidence: Double,
    val spreadRatio: Double,
    val estimatedPlaneHitCount: Int,
    val classBucketIn: Int,
    val severeUnderMeasure: Boolean,
) {
    public constructor(q: CaptureQuality) : this(
        q.qualityScore, q.averageEndpointConfidence, q.spreadRatio, q.estimatedPlaneHitCount, q.classBucketInches, q.isSevereUnderMeasure,
    )
}

/**
 * `ScanItemInput`. Species, length and grade are sent only when set. The length's `source` follows
 * protocol 6.2: `group_default` when the value equals the group spec the host supplied for the scan
 * (`scan.attributes.length_m`), `operator` otherwise (typed or edited).
 */
public data class ScanItemBody(
    val clientId: String,
    val tag: TagBody?,
    val species: String?,
    val lengthM: Double?,
    val lengthSource: String?,
    val grade: String?,
    val measurement: MeasurementBody,
    /** The item's `metadata` (for example `species_replaced`); omitted when null. */
    val metadata: Map<String, String>? = null,
    /** Move this tagged log here from another group of the account (a worker confirmed it); omitted unless true. */
    val allowMove: Boolean = false,
) {
    public fun toTree(): Map<String, Any?> = mapOf(
        "client_id" to clientId, "tag" to tag?.toTree(), "species" to species,
        "length" to lengthM?.let { mapOf("value_m" to it, "source" to lengthSource) },
        "grade" to grade, "measurement" to measurement.toTree(), "metadata" to metadata, "allow_move" to (if (allowMove) true else null),
    )

    public companion object {
        /** Protocol 6.2: `group_default` when equal to the scan's group length, else `operator`. */
        public fun lengthSource(itemLengthM: Double?, scanLengthM: Double?): String? =
            if (itemLengthM == null) null else if (scanLengthM != null && itemLengthM == scanLengthM) "group_default" else "operator"

        public fun from(clientId: String, tag: TagRead?, tagSideMm: Double?, attributes: ItemAttributes, scanLengthM: Double?, estimate: LogEstimate): ScanItemBody =
            ScanItemBody(
                clientId, tag?.let { TagBody(it, tagSideMm) }, attributes.species, attributes.lengthMeters,
                lengthSource(attributes.lengthMeters, scanLengthM), attributes.grade, MeasurementBody.from(estimate),
            )
    }
}

/** `ScanItemsRequest`: at most [ApiLimits.MAX_ITEMS_PER_BATCH] items. */
public data class ScanItemsRequest(val items: List<ScanItemBody>) {
    init {
        require(items.size in 1..ApiLimits.MAX_ITEMS_PER_BATCH) { "a batch holds 1..${ApiLimits.MAX_ITEMS_PER_BATCH} items" }
    }

    public fun toTree(): Map<String, Any?> = mapOf("items" to items.map { it.toTree() })
}

/** One tag seen by a `qr_count` scan. */
public data class ObservationBody(
    val payload: String, val observedAtMillis: Long?, val sightings: Int? = null, val location: LocationBody? = null,
    /** Move the log with this tag here from another group of the account (a worker confirmed it); omitted unless true. */
    val allowMove: Boolean = false,
) {
    public fun toTree(): Map<String, Any?> = mapOf(
        "payload" to payload, "symbology" to "qr", "observed_at" to observedAtMillis?.let(IsoDates::format),
        "sightings" to sightings?.toLong(), "location" to location?.toTree(), "allow_move" to (if (allowMove) true else null),
    )
}

/** `ObservationsRequest`: at most [ApiLimits.MAX_OBSERVATIONS_PER_BATCH] observations. */
public data class ObservationsRequest(val observations: List<ObservationBody>) {
    init {
        require(observations.size in 1..ApiLimits.MAX_OBSERVATIONS_PER_BATCH) { "a batch holds 1..${ApiLimits.MAX_OBSERVATIONS_PER_BATCH} observations" }
    }

    public fun toTree(): Map<String, Any?> = mapOf("observations" to observations.map { it.toTree() })
}

/** One box the detector found in a group image (`photo_count`): `rect` is `[x, y, width, height]` normalised. */
public data class DetectionBody(val rect: List<Double>, val confidence: Double?) {
    public fun toTree(): Map<String, Any?> = mapOf("box" to normalizedBox(rect), "item_id" to Json.Null, "confidence" to confidence)
}

private fun detectionsTree(d: List<DetectionBody>?): List<Map<String, Any?>>? = d?.takeIf { it.isNotEmpty() }?.map { it.toTree() }

/**
 * `CreateImageRequest` (`CreateGroupImage` or `CreateItemImage`): starts a resumable upload. A group photo needs no scan:
 * leave [scanId] null (a photo added to a group at any time, `kind` one of the group image kinds, optional [caption]).
 */
public data class CreateImageRequest(
    /** `group` or `item`. */
    val subject: String,
    val kind: String,
    val clientId: String,
    val scanId: String?,
    val groupId: String?,
    val itemId: String?,
    val sha256: String,
    val contentLength: Long,
    val contentType: String,
    val width: Int?,
    val height: Int?,
    val location: LocationBody?,
    val capturedAtMillis: Long?,
    /** Item images only: the server id of the group image the crop was taken from. */
    val sourceImageId: String?,
    /** Item images only: `[x, y, width, height]` of the crop in the source image. */
    val region: List<Double>?,
    /** Group images only. */
    val detections: List<DetectionBody>? = null,
    /** Group images only: what the person who took the photo wrote about it (at most 500 characters; longer is cut). */
    val caption: String? = null,
) {
    init {
        require(subject == "group" || subject == "item")
        require(subject != "group" || groupId != null) { "a group image needs group_id" }
        require(subject != "item" || itemId != null) { "an item image needs item_id" }
    }

    public fun toTree(): Map<String, Any?> = mapOf(
        "subject" to subject, "kind" to kind, "client_id" to clientId, "scan_id" to scanId,
        "group_id" to groupId.takeIf { subject == "group" }, "item_id" to itemId.takeIf { subject == "item" },
        "sha256" to sha256, "content_length" to contentLength, "content_type" to contentType, "width" to width, "height" to height,
        "location" to location?.toTree(), "captured_at" to capturedAtMillis?.let(IsoDates::format),
        "source_image_id" to sourceImageId.takeIf { subject == "item" }, "region" to region?.takeIf { subject == "item" }?.let(::normalizedBox),
        "detections" to detectionsTree(detections).takeIf { subject == "group" },
        "caption" to caption?.takeIf { subject == "group" && it.isNotBlank() }?.take(500),
    )
}

/**
 * `ScanImageUpload` (multipart): the JPEG with its whole metadata. Parts that carry structures
 * (`location`, `region`, `detections`) are JSON text. Parts are written in name order and the
 * boundary comes from the client id, so a retry is byte-identical.
 */
public data class ScanImageUploadRequest(
    val subject: String,
    val kind: String,
    /** Item images: the server id of the item. */
    val itemId: String?,
    val clientId: String,
    val capturedAtMillis: Long?,
    val sha256: String,
    val width: Int?,
    val height: Int?,
    val location: LocationBody?,
    val region: List<Double>?,
    val sourceImageId: String?,
    val detections: List<DetectionBody>?,
    val jpeg: ByteArray,
) {
    init {
        require(subject == "group" || subject == "item")
        require(subject != "item" || itemId != null) { "an item image needs item_id" }
    }

    /** The non-file parts as text, in the order they are written. */
    public fun parts(): List<Pair<String, String>> {
        val m = LinkedHashMap<String, String?>()
        m["captured_at"] = capturedAtMillis?.let(IsoDates::format)
        m["client_id"] = clientId
        m["detections"] = if (subject == "group") detectionsTree(detections)?.let { Json.writeCompact(it) } else null
        m["height"] = height?.toString()
        m["item_id"] = itemId.takeIf { subject == "item" }
        m["kind"] = kind
        m["location"] = location?.let { Json.writeCompact(it.toTree()) }
        m["region"] = if (subject == "item") region?.let { Json.writeCompact(normalizedBox(it)) } else null
        m["sha256"] = sha256
        m["source_image_id"] = sourceImageId.takeIf { subject == "item" }
        m["subject"] = subject
        m["width"] = width?.toString()
        return m.entries.mapNotNull { (k, v) -> v?.let { k to it } }
    }

    public fun toBody(): MultipartBody {
        val b = MultipartBody.Builder(clientId)
        for ((k, v) in parts()) b.field(k, v)
        b.file("file", "$clientId.jpg", "image/jpeg", jpeg)
        return b.build()
    }
}

/** `WeightUnit`. */
public object WeightUnits {
    public val all: List<String> = listOf("kg", "lb", "t", "short_ton")
}

/**
 * `GroupWeightInput` for `PUT /groups/{id}/weight`: `net` (optionally with `gross` and `tare`, which the server
 * requires to agree), or `gross` and `tare` without `net`. All numbers share [unit] (see [WeightUnits]).
 * [ticketImageId] is the server id of a group image of this group (normally kind `weigh_ticket`); upload it first.
 */
public data class GroupWeightRequest(
    val unit: String,
    val net: Double? = null,
    val gross: Double? = null,
    val tare: Double? = null,
    val ticketRef: String? = null,
    val weighedAtMillis: Long? = null,
    val ticketImageId: String? = null,
) {
    init {
        require(unit in WeightUnits.all) { "unit is one of ${WeightUnits.all}" }
        require(net != null || (gross != null && tare != null)) { "give net, or gross and tare" }
        require(listOfNotNull(net, gross, tare).all { it >= 0 }) { "weights are not negative" }
    }

    public fun toTree(): Map<String, Any?> = mapOf(
        "net" to net, "gross" to gross, "tare" to tare, "unit" to unit,
        "ticket_ref" to ticketRef?.takeIf { it.isNotBlank() }, "weighed_at" to weighedAtMillis?.let(IsoDates::format),
        "ticket_image_id" to ticketImageId,
    )
}
