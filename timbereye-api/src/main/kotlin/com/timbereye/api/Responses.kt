// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

// Response models: only the fields a mobile client reads. Unknown fields and unknown enum values are
// ignored and kept as raw strings (OpenAPI: changes within v1 are additive).

/** `Scan`. [status] is `open`, `processing`, `estimated`, `refined` or `failed` (unknown values pass through). */
public data class ScanResponse(
    val id: String,
    val clientId: String?,
    val method: String,
    val groupId: String?,
    val status: String,
    /** `results` as a raw tree (counts, matched/unknown/missing tags), null until `estimated`. */
    val results: Map<String, Any?>?,
)

/** `Image` (group or item). [status] is `pending_upload` or `uploaded`. */
public data class ImageResponse(
    val id: String,
    val clientId: String?,
    val subject: String,
    val scanId: String?,
    val status: String,
    val sha256: String?,
    val contentLength: Long?,
    val itemId: String?,
    val groupId: String?,
    /** `GET /images/{id}`: whether an upload session is open (`upload_session.open`), null when not reported. */
    val uploadSessionOpen: Boolean? = null,
) {
    public val isUploaded: Boolean get() = status == "uploaded"
}

/**
 * `UploadSession`: the `pending_upload` image and where to PUT its bytes. [sessionUri] is null when the
 * image is already `uploaded` (`upload: null`): there is nothing to send. A write capability: never persist or log it.
 */
public data class UploadSessionResponse(val image: ImageResponse, val sessionUri: String?, val expiresAtMillis: Long?)

/** One `ScanItemResult` of `POST /scans/{id}/items`: the item (its `client_id` echoes the input's) and whether this call created it. */
public data class ItemResponse(val id: String, val clientId: String?, val groupId: String?, val scanId: String?, val created: Boolean = false)

public data class ItemListResponse(val items: List<ItemResponse>)

/** `Group`, reduced to what a capture UI needs; [defaults] is the raw `defaults` tree (species, length, grade, class). */
public data class GroupResponse(
    val id: String,
    val name: String?,
    val kind: String?,
    val defaults: Map<String, Any?>?,
)

/** `Species`. */
public data class SpeciesResponse(
    val id: String,
    val code: String,
    val tradeName: String?,
    val scientificName: String?,
    val defaultDensityKgM3: Double?,
)

/** One page of a cursor list. */
public data class Page<T>(val data: List<T>, val hasMore: Boolean, val nextCursor: String?)

/** `VolumeRule`. */
public data class VolumeRuleResponse(val id: String, val name: String, val version: String, val outputUnit: String)

/**
 * `DetectorModel`: the current on-device detector with a signed download URL. The server answers 501 where the
 * operation is not built and 503 `model_unavailable` where its storage holds no model file (both: no model).
 */
public data class DetectorModelResponse(
    val id: String,
    val version: String,
    /** `tflite` for `platform=android`. */
    val format: String?,
    val sizeBytes: Long?,
    val sha256: String,
    val licence: String?,
    val inputWidth: Int?,
    val inputHeight: Int?,
    val downloadUrl: String,
    val downloadUrlExpiresAtMillis: Long?,
    /**
     * `layout` (Android): the output layout and input convention as the raw sidecar object, e.g.
     * `{"layout":"anchors_by_attributes","box_format":"center_size","objectness":true,"coordinates":"input_pixels","labels":["log"],"input":"letterbox_114","input_range":"rgb_0_1"}`.
     * [DetectorModelLoader] writes it next to the model as `<model>.spec.json`. Null when not sent.
     */
    val layout: Map<String, Any?>? = null,
    /** `preprocessing`, raw: `{"resize":"letterbox","pad_value":114,"color":"rgb","pixel_range":"0_1"}`. */
    val preprocessing: Map<String, Any?>? = null,
    /** `thresholds`: NMS confidence and IoU and the recommended centre-log gate. */
    val thresholds: DetectorThresholds? = null,
    /** `variant`: `"960"` or `"640"` (the input size of the build served); `"m"` or `"s"` for the board-end counter. */
    val variant: String? = null,
    /** The board-end counter's `tiling` (photo long side, grid, overlap, tile input), raw; null for the log detector. */
    val tiling: Map<String, Any?>? = null,
    /** The board-end counter's `count` (thresholds and the density rule), raw; null for the log detector. */
    val count: Map<String, Any?>? = null,
)

/** `DetectorModel.thresholds`; each null when not sent. */
public data class DetectorThresholds(val nmsConfidence: Double?, val nmsIou: Double?, val recommendedConfidence: Double?)

/**
 * `GroupImage` as `GET /groups/{id}/images` and `DELETE /images/{id}` return it: a group photo or a scan frame.
 * [removedAtMillis] is non-null once removed (phones' lists leave removed photos out; the removal answer carries it).
 * [downloadUrl] is a signed URL good for 15 minutes: never persist it. [width] and [height] are the original's.
 */
public data class GroupImageResponse(
    val id: String,
    val clientId: String?,
    /** A `GroupImageKind` (`overview`, `weigh_ticket`, `frame`, ...); an unknown value passes through. */
    val kind: String?,
    val caption: String?,
    val capturedBy: ActorRef?,
    val scanId: String?,
    val status: String?,
    val width: Int?,
    val height: Int?,
    val contentType: String?,
    val capturedAtMillis: Long?,
    val createdAtMillis: Long?,
    val removedAtMillis: Long?,
    val removedBy: ActorRef?,
    val downloadUrl: String?,
) {
    public val isRemoved: Boolean get() = removedAtMillis != null
}
