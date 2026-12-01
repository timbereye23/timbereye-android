// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.api.ApiLimits
import com.timbereye.api.CreateImageRequest
import com.timbereye.api.LocationBody
import com.timbereye.api.MeasurementBody
import com.timbereye.api.ModelRef
import com.timbereye.api.ObservationBody
import com.timbereye.api.ObservationsRequest
import com.timbereye.api.DetectionBody
import com.timbereye.api.QualityInput
import com.timbereye.api.ScanCreateRequest
import com.timbereye.api.ScanImageUploadRequest
import com.timbereye.api.ScanItemBody
import com.timbereye.api.ScanItemsRequest
import com.timbereye.api.TagBody

/**
 * The `Idempotency-Key` of every state-changing call, a pure function of the journal (sync protocol
 * section 5): `<cid>:<step>[:<detail>][:g<generation>][:e<epoch>]`. `cid` is the scan's client id
 * (never a server id, so a key is computable before the server has answered). `:g<generation>` appears
 * only on image steps and only when `generation >= 2`; `:e<epoch>` only when `epoch >= 1`.
 */
public object SyncKeys {
    private fun key(cid: String, step: String, detail: String?, generation: Int, epoch: Int): String {
        val sb = StringBuilder(cid).append(':').append(step)
        if (detail != null) sb.append(':').append(detail)
        if (generation >= 2) sb.append(":g").append(generation)
        if (epoch >= 1) sb.append(":e").append(epoch)
        return sb.toString()
    }

    public fun createScan(cid: String, epoch: Int = 0): String = key(cid, "scan", null, 1, epoch)

    /** `n` is the zero-based index of the batch over the scan's postable items in manifest order, 100 per batch. */
    public fun itemBatch(cid: String, n: Int, epoch: Int = 0): String = key(cid, "batch", n.toString(), 1, epoch)

    /** `n` is the zero-based index of the batch over the scan's observations in manifest order, 500 per batch. */
    public fun observationBatch(cid: String, n: Int, epoch: Int = 0): String = key(cid, "observations", n.toString(), 1, epoch)

    public fun imageMultipart(cid: String, imageClientId: String, generation: Int = 1, epoch: Int = 0): String =
        key(cid, "image", imageClientId, generation, epoch)

    /** `POST /images` at generation 1, `POST /images/{id}/session` from generation 2. */
    public fun imageSession(cid: String, imageClientId: String, generation: Int = 1, epoch: Int = 0): String =
        key(cid, "session", imageClientId, generation, epoch)

    public fun imageComplete(cid: String, imageClientId: String, generation: Int = 1, epoch: Int = 0): String =
        key(cid, "complete", imageClientId, generation, epoch)

    public fun submit(cid: String, epoch: Int = 0): String = key(cid, "submit", null, 1, epoch)

    /**
     * `POST /groups/open` (protocol 17): `<local_id>:open[:e<epoch>]`, keyed by the device-local group and
     * never by the body, so each group on the phone is its own request (a reference may have several groups).
     */
    public fun openGroup(localId: String, epoch: Int = 0): String = key(localId, "open", null, 1, epoch)
}

/**
 * Journal to API request bodies. The numeric work (rounding, scale defaults, quality gates) is
 * `MeasurementBody.of`, the same function the live engine types map through, so a journalled
 * measurement and the engine's estimate produce identical request bytes (tested).
 */
internal object SyncMapping {
    /** Methods whose items are posted with `POST /scans/{id}/items`; the other two methods carry no items. */
    fun postsItems(method: ScanMethod): Boolean = method == ScanMethod.QR_SCALE || method == ScanMethod.AR_SCALE

    /** Methods that go through refinement and can reach `refined`. */
    fun refines(method: ScanMethod): Boolean = postsItems(method)

    /** Items the API can take: it demands a `device_estimate` measurement on every scanned item. In manifest order. */
    fun postableItems(m: ScanManifest): List<JournalItem> =
        if (postsItems(m.scan.method)) m.items.filter { it.measurement != null } else emptyList()

    fun itemBatches(m: ScanManifest): List<List<JournalItem>> = postableItems(m).chunked(ApiLimits.MAX_ITEMS_PER_BATCH)

    fun observationBatches(m: ScanManifest): List<List<JournalObservation>> =
        if (m.scan.method == ScanMethod.QR_COUNT) m.observations.chunked(ApiLimits.MAX_OBSERVATIONS_PER_BATCH) else emptyList()

    fun scanCreate(m: ScanManifest): ScanCreateRequest {
        val s = m.scan
        return ScanCreateRequest(
            clientId = s.clientId, method = s.method.raw, intent = s.intent?.raw, groupId = s.groupId,
            devicePlatform = s.device.platform, deviceModel = s.device.model, deviceOs = s.device.os,
            sdkName = s.sdk.name, sdkVersion = s.sdk.version,
            detector = s.detector?.let { ModelRef(it.id, it.version) },
            location = s.location?.let { LocationBody(it.lat, it.lon, it.accuracyM, it.capturedAtMillis) },
            startedAtMillis = s.startedAtMillis, metadata = s.metadata.associate { it.key to it.value }, appVersion = s.appVersion,
        )
    }

    fun item(m: ScanManifest, item: JournalItem): ScanItemBody {
        val j = item.measurement ?: error("item ${item.clientId} has no measurement")
        val measurement = MeasurementBody.of(
            method = j.method, diameterOneM = j.diameterOneM, diameterTwoM = j.diameterTwoM, scaleSource = j.scale.source,
            tagSideMm = j.scale.tagSideMm, metersPerUnit = j.scale.metersPerUnit,
            metersPerUnitHorizontal = j.scale.metersPerUnitHorizontal, metersPerUnitVertical = j.scale.metersPerUnitVertical,
            quality = j.quality?.let { QualityInput(it.qualityScore, it.averageEndpointConfidence, it.spreadRatio, it.estimatedPlaneHitCount, it.classBucketIn, it.severeUnderMeasure) },
            tagCorners = j.points.tagCorners, diameterOne = j.points.diameterOne, diameterTwo = j.points.diameterTwo, measuredRect = j.measuredRect,
            detectionConfidence = j.detectionConfidence,
        )
        return ScanItemBody(
            clientId = item.clientId, tag = item.tag?.let { TagBody(it.payload, it.symbology, it.sideMm) },
            species = item.attributes.species, lengthM = item.attributes.lengthM,
            lengthSource = ScanItemBody.lengthSource(item.attributes.lengthM, m.scan.attributes.lengthM),
            grade = item.attributes.grade, measurement = measurement, metadata = item.metadata?.takeIf { it.isNotEmpty() }, allowMove = item.allowMove,
        )
    }

    fun items(m: ScanManifest, batch: List<JournalItem>): ScanItemsRequest = ScanItemsRequest(batch.map { item(m, it) })

    fun observations(batch: List<JournalObservation>): ObservationsRequest =
        ObservationsRequest(batch.map { ObservationBody(it.payload, it.firstSeenAtMillis, it.sightings, allowMove = it.allowMove) })

    private fun detections(img: JournalImage): List<DetectionBody>? = img.detections?.map { DetectionBody(it.rect, it.confidence) }

    fun createImage(m: ScanManifest, img: JournalImage, serverScanId: String, itemServerId: String?, sourceServerId: String?): CreateImageRequest =
        CreateImageRequest(
            subject = img.subject.raw, kind = img.kind.raw, clientId = img.clientId, scanId = serverScanId,
            groupId = m.scan.groupId, itemId = itemServerId, sha256 = img.sha256, contentLength = img.byteCount.toLong(),
            contentType = img.contentType, width = img.width.takeIf { it > 0 }, height = img.height.takeIf { it > 0 },
            location = img.location?.let { LocationBody(it.lat, it.lon, it.accuracyM, it.capturedAtMillis) },
            capturedAtMillis = img.capturedAtMillis, sourceImageId = sourceServerId, region = img.region, detections = detections(img),
        )

    /** Multipart carries the whole metadata now (protocol 7.2): the same fields as the session request. */
    fun multipart(img: JournalImage, itemServerId: String?, sourceServerId: String?, jpeg: ByteArray): ScanImageUploadRequest =
        ScanImageUploadRequest(
            subject = img.subject.raw, kind = img.kind.raw, itemId = itemServerId, clientId = img.clientId, capturedAtMillis = img.capturedAtMillis,
            sha256 = img.sha256, width = img.width.takeIf { it > 0 }, height = img.height.takeIf { it > 0 },
            location = img.location?.let { LocationBody(it.lat, it.lon, it.accuracyM, it.capturedAtMillis) },
            region = img.region, sourceImageId = sourceServerId, detections = detections(img), jpeg = jpeg,
        )
}
