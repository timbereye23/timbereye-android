// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.capture.CaptureQuality
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.LocationFix
import com.timbereye.capture.LogEstimate
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.QRCountIntent
import com.timbereye.capture.TagRead
import com.timbereye.capture.TimbereyeSDK

// The on-disk journal format, version 1. the Swift SDK is the normative description; these
// types are the Kotlin encoding of it, mirroring the Swift SDK
// Dates are epoch milliseconds in memory and ISO 8601 UTC strings on disk. Nothing here may hold
// a credential.

public object JournalFormat {
    public const val ROOT_MARKER: String = "timbereye.journal"
    public const val SCAN_MARKER: String = "timbereye.journal.scan"
    public const val VERSION: Int = 1
}

/** Per-scan state (spec 4.4, "Honest state"). */
public enum class ScanState(public val raw: String) {
    /** On disk, not yet (fully) uploaded. Captures may be added until the scan is ended. */
    CAPTURED("captured"),

    /** An upload attempt is in progress or was interrupted; resume it. */
    SYNCING("syncing"),

    /** The server holds every item and image and the scan was submitted. */
    SYNCED("synced"),

    /** The server reported refined results. */
    REFINED("refined");

    /** Allowed transitions. `syncing -> captured` records a failed or abandoned attempt. */
    public fun canTransitionTo(next: ScanState): Boolean = when (this to next) {
        CAPTURED to SYNCING, SYNCING to CAPTURED, SYNCING to SYNCED, SYNCED to REFINED -> true
        else -> false
    }

    public companion object {
        public fun fromRaw(raw: String): ScanState? = entries.firstOrNull { it.raw == raw }
    }
}

public enum class ScanMethod(public val raw: String) {
    QR_SCALE("qr_scale"), AR_SCALE("ar_scale"), QR_COUNT("qr_count"), PHOTO_COUNT("photo_count");

    public companion object {
        public fun fromRaw(raw: String): ScanMethod? = entries.firstOrNull { it.raw == raw }
    }
}

public enum class ImageSubject(public val raw: String) {
    ITEM("item"), GROUP("group");

    public companion object {
        public fun fromRaw(raw: String): ImageSubject? = entries.firstOrNull { it.raw == raw }
    }
}

/**
 * Image kind. Unknown values read from disk map to [OTHER] (the journal format specification section 8: readers must
 * tolerate unknown kinds); Swift refuses such a manifest as damaged, which is stricter.
 */
public enum class ImageKind(public val raw: String) {
    // item images
    LOG_END("log_end"), TAG("tag"), DEFECT("defect"),

    // group images
    FRAME("frame"), LOAD_FACE("load_face"), CONTAINER_DOOR("container_door"), PILE("pile"), SEAL("seal"),
    OTHER("other");

    public companion object {
        public fun fromRaw(raw: String): ImageKind = entries.firstOrNull { it.raw == raw } ?: OTHER
    }
}

public enum class UploadStatus(public val raw: String) {
    /** Bytes only on the device. */
    PENDING("pending"),

    /** Bytes sent; the server has not yet confirmed the hash. */
    UPLOADED("uploaded"),

    /** `POST /images/{id}/complete` succeeded. Retention may delete the local file after the grace period. */
    CONFIRMED("confirmed");

    public companion object {
        public fun fromRaw(raw: String): UploadStatus? = entries.firstOrNull { it.raw == raw }
    }
}

public data class DeviceInfo(val platform: String = "android", val model: String? = null, val os: String? = null)

public data class SDKInfo(val name: String = TimbereyeSDK.NAME, val version: String = TimbereyeSDK.VERSION)

public data class JournalModel(val id: String, val version: String, val sha256: String?, val licence: String?) {
    public constructor(d: ModelDescriptor) : this(d.id, d.version, d.sha256, d.licence)
}

public data class JournalLocation(val lat: Double, val lon: Double, val accuracyM: Double?, val capturedAtMillis: Long) {
    public constructor(f: LocationFix) : this(f.lat, f.lon, f.accuracyM, f.capturedAtMillis)
}

public data class JournalAttributes(val species: String?, val lengthM: Double?, val grade: String?) {
    public constructor(a: ItemAttributes) : this(a.species, a.lengthMeters, a.grade)
}

/** What the host supplies to open a scan. */
public data class ScanDraft(
    val method: ScanMethod,
    val intent: QRCountIntent? = null,
    /** Server group id when known (`grp_...`), else null. */
    val groupId: String? = null,
    val attributes: ItemAttributes = ItemAttributes(),
    val location: LocationFix? = null,
    val device: DeviceInfo = DeviceInfo(),
    val sdk: SDKInfo = SDKInfo(),
    val appVersion: String? = null,
    val detector: ModelDescriptor? = null,
    val metadata: Map<String, String> = emptyMap(),
    /** `scan.group_ref` (sync protocol 17): the device-local group this scan belongs to, before the server group is known. */
    val groupRef: JournalGroupRef? = null,
)

/**
 * `scan.group_ref` (the Timbereye sync protocol specification): the group a scan belongs to, named on the
 * device before the server knows it. [kind] and [externalRef] are the API's `Group.kind` and
 * `Group.external_ref` (empty for a group opened by id); [localId] is a device-local lowercase UUID for one
 * group (references are reused, so a reference can name several groups over time). Written at scan
 * creation, never changed, kept after `group_id` is known. Optional: format version stays 1.
 */
public data class JournalGroupRef(val kind: String, val externalRef: String, val localId: String?)

public data class MetadataEntry(val key: String, val value: String)

public data class JournalScan(
    val clientId: String,
    val method: ScanMethod,
    val intent: QRCountIntent?,
    val groupId: String?,
    val startedAtMillis: Long,
    val endedAtMillis: Long?,
    val location: JournalLocation?,
    val device: DeviceInfo,
    val sdk: SDKInfo,
    val appVersion: String?,
    val detector: JournalModel?,
    val attributes: JournalAttributes,
    /** Host metadata as `{key, value}` pairs sorted by key. */
    val metadata: List<MetadataEntry>,
    /** `group_ref`; absent in manifests written before it existed. */
    val groupRef: JournalGroupRef? = null,
)

public data class JournalScale(
    val source: String,
    val tagSideMm: Double?,
    val metersPerUnit: Double,
    val metersPerUnitHorizontal: Double?,
    val metersPerUnitVertical: Double?,
)

public data class JournalQuality(
    val qualityScore: Double,
    val averageEndpointConfidence: Double,
    val spreadRatio: Double,
    val estimatedPlaneHitCount: Int,
    val classBucketIn: Int,
    val severeUnderMeasure: Boolean,
)

public data class JournalPoints(
    /** Upright-space points of the item image, `[[x, y], ...]`. */
    val diameterOne: List<List<Double>>,
    val diameterTwo: List<List<Double>>,
    val tagCorners: List<List<Double>>,
)

public data class JournalMeasurement(
    val clientId: String,
    val stage: String,
    val method: String,
    val diameterOneM: Double,
    val diameterTwoM: Double,
    val diameterShortM: Double,
    val diameterLongM: Double,
    val scale: JournalScale,
    val quality: JournalQuality?,
    val points: JournalPoints,
    val measuredRect: List<Double>,
    val measuredRectInFrame: List<Double>?,
    val detector: JournalModel?,
    val createdAtMillis: Long,
    /** The log detector's score (0 to 1) for the measured box; JSON `detection_confidence`, omitted when null. */
    val detectionConfidence: Double? = null,
) {
    public companion object {
        public fun from(clientId: String, e: LogEstimate, detector: JournalModel?, createdAtMillis: Long): JournalMeasurement {
            fun pts(p: List<NormalizedPoint>): List<List<Double>> = p.map { listOf(it.x, it.y) }
            val q: CaptureQuality? = e.quality
            return JournalMeasurement(
                clientId = clientId, stage = "device_estimate", method = e.method.raw,
                diameterOneM = e.diameterOneMeters, diameterTwoM = e.diameterTwoMeters,
                diameterShortM = e.diameterShortMeters, diameterLongM = e.diameterLongMeters,
                scale = JournalScale(e.scale.source.raw, e.scale.tagSideMm, e.scale.metersPerUnit, e.scale.metersPerUnitHorizontal, e.scale.metersPerUnitVertical),
                quality = q?.let {
                    JournalQuality(it.qualityScore, it.averageEndpointConfidence, it.spreadRatio, it.estimatedPlaneHitCount, it.classBucketInches, it.isSevereUnderMeasure)
                },
                points = JournalPoints(pts(e.diameterLines.one), pts(e.diameterLines.two), pts(e.tagCorners)),
                measuredRect = e.measuredRect.toArray().toList(),
                measuredRectInFrame = e.measuredRectInFrame?.toArray()?.toList(),
                detector = detector, createdAtMillis = createdAtMillis,
                detectionConfidence = e.detectionConfidence,
            )
        }
    }
}

public data class JournalTag(val payload: String, val symbology: String, val sideMm: Double?)

public data class JournalItem(
    val clientId: String,
    val createdAtMillis: Long,
    val tag: JournalTag?,
    val attributes: JournalAttributes,
    val measurement: JournalMeasurement?,
    val imageClientId: String?,
    /**
     * Sent as the item's `metadata`: a note the API keeps with the log, such as the species a worker chose that the office
     * archived before it uploaded (`species_replaced`). Absent in older manifests.
     */
    val metadata: Map<String, String>? = null,
    /** The worker confirmed moving this log here from another group of the account (`allow_move`). */
    val allowMove: Boolean = false,
)

public data class JournalUpload(
    val status: UploadStatus,
    val serverId: String?,
    val uploadedAtMillis: Long?,
    val confirmedAtMillis: Long?,
    /** `upload.generation` (sync protocol 5, 7.4): 1 until the bytes had to be uploaded again; part of the image's idempotency keys. */
    val generation: Int = 1,
)

/** One box the detector found in a group image (`images[].detections`, `photo_count`): `rect` is `[x, y, width, height]` normalised. */
public data class JournalDetection(val rect: List<Double>, val confidence: Double?)

public data class JournalImage(
    val clientId: String,
    /** Path relative to the scan directory, always `images/<client_id>.jpg`. */
    val file: String,
    val subject: ImageSubject,
    val kind: ImageKind,
    val itemClientId: String?,
    val sourceImageClientId: String?,
    /** `[x, y, width, height]` normalised box in the source image (API `region`). */
    val region: List<Double>?,
    val width: Int,
    val height: Int,
    val byteCount: Int,
    val sha256: String,
    val contentType: String,
    val capturedAtMillis: Long,
    val location: JournalLocation?,
    val upload: JournalUpload,
    /** Set when retention removed the local bytes. */
    val localDeletedAtMillis: Long?,
    /** `images[].detections` (sync protocol 12): sent as `detections` for `photo_count` group images; null when none were recorded. */
    val detections: List<JournalDetection>? = null,
)

public data class JournalObservation(
    val payload: String, val firstSeenAtMillis: Long, val sightings: Int,
    /** The worker confirmed moving this tag's log here from another group of the account (`allow_move`). */
    val allowMove: Boolean = false,
)

public data class JournalStateChange(val state: ScanState, val atMillis: Long, val note: String?)

/**
 * Upload bookkeeping. Every step is idempotent through client ids, so a resumed upload repeats
 * any step whose completion is not recorded here.
 *
 * The first seven fields are journal format v1 (the journal format specification 4.5). The rest are the additive optional
 * keys of the sync protocol (the Timbereye sync protocol specification; the journal format specification section 8 allows
 * them without a version bump): absent means the default shown, and nothing here is a credential.
 */
public data class SyncProgress(
    val serverScanId: String? = null,
    val attempts: Int = 0,
    val lastAttemptAtMillis: Long? = null,
    val lastError: String? = null,
    val itemsPosted: List<String> = emptyList(),
    val submittedAtMillis: Long? = null,
    val refinedAtMillis: Long? = null,
    /** `sync.item_server_ids`: item client id to server item id (`itm_...`), written with `items_posted`. */
    val itemServerIds: Map<String, String> = emptyMap(),
    /** `sync.observations_posted`: observations the server acknowledged (a multiple of 500 until the last batch). */
    val observationsPosted: Int = 0,
    /** `sync.consecutive_failures`: transient failures since the last success; drives backoff and `exhausted`. */
    val consecutiveFailures: Int = 0,
    /** `sync.next_attempt_at`: no attempt on a `captured` scan before this time. Null: due now. */
    val nextAttemptAtMillis: Long? = null,
    /** `sync.next_poll_at`: no refinement poll of a `synced` scan before this time. */
    val nextPollAtMillis: Long? = null,
    /** `sync.poll_attempts`: refinement polls made since submit. */
    val pollAttempts: Int = 0,
    /** `sync.server_status`: the last `scan.status` the server reported (`processing`, `estimated`, `refined`, `failed`), or `unavailable` (a poll got a 4xx). */
    val serverStatus: String? = null,
    /** `sync.key_epoch`: bumped by `retry` after a permanent failure; appended to idempotency keys so a stored 4xx is not replayed. */
    val keyEpoch: Int = 0,
    /** `sync.failure`: set when the engine gave up on the scan; cleared by `SyncEngine.retryFailed`. */
    val failure: SyncFailure? = null,
)

/**
 * Why the engine stopped trying (`sync.failure`). [kind]: `permanent` (the API refused with a 4xx that
 * cannot succeed, or local data is unusable) or `exhausted` (24 consecutive transient failures). [step] is
 * the protocol step name: `scan`, `batch`, `observations`, `image`, `session`, `complete` or `submit`.
 * A polling outcome is not a failure: it is `SyncProgress.serverStatus`.
 */
public data class SyncFailure(
    val kind: String,
    val step: String,
    val status: Int?,
    val code: String?,
    val message: String,
    val requestId: String?,
    val atMillis: Long,
    /** The refusal's `details`, flattened ([com.timbereye.api.TimbereyeApiException.Api.details]); null otherwise. */
    val details: Map<String, String>? = null,
)

/** The manifest: everything about one scan except image bytes. */
public data class ScanManifest(
    val format: String,
    val version: Int,
    /** Incremented on every write; a reader that sees a lower revision than it last read has a bug. */
    val revision: Int,
    val scan: JournalScan,
    val state: ScanState,
    val stateHistory: List<JournalStateChange>,
    val items: List<JournalItem>,
    val images: List<JournalImage>,
    val observations: List<JournalObservation>,
    val sync: SyncProgress,
) {
    public val clientId: String get() = scan.clientId
    public val isEnded: Boolean get() = scan.endedAtMillis != null
}

/** One item to journal, built from an engine estimate or a tag read. */
public data class ItemDraft(
    val tag: TagRead? = null,
    val tagSideMm: Double? = null,
    val attributes: ItemAttributes = ItemAttributes(),
    val estimate: LogEstimate? = null,
) {
    public companion object {
        /** An item for a measured log: the tag (if any) and scale side come from the estimate. */
        public fun of(estimate: LogEstimate, attributes: ItemAttributes): ItemDraft =
            ItemDraft(estimate.tag, estimate.scale.tagSideMm, attributes, estimate)
    }
}

/** One JPEG to journal. */
public class ImageDraft(
    public val jpeg: ByteArray,
    public val width: Int,
    public val height: Int,
    public val kind: ImageKind,
    public val sourceImageClientId: String? = null,
    public val region: NormalizedRect? = null,
    public val capturedAtMillis: Long? = null,
    public val location: LocationFix? = null,
    /** `photo_count` group images: the boxes the detector found; sent with the upload. */
    public val detections: List<JournalDetection>? = null,
)
