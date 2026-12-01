// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.json.Json
import com.timbereye.json.IsoDates

// Manifest <-> JSON tree. Keys are snake_case as in the journal format specification; absent optionals are omitted on
// write and absent or null are treated alike on read; unknown keys are ignored.

internal class ManifestFormatException(message: String) : Exception(message)

private fun fail(path: String, what: String): Nothing = throw ManifestFormatException("$path: $what")

@Suppress("UNCHECKED_CAST")
private fun Any?.map(path: String): Map<String, Any?> = this as? Map<String, Any?> ?: fail(path, "expected object")
private fun Any?.list(path: String): List<Any?> = this as? List<Any?> ?: fail(path, "expected array")
private fun Map<String, Any?>.req(k: String, path: String): Any = this[k] ?: fail("$path.$k", "missing")
private fun Map<String, Any?>.str(k: String, path: String): String = req(k, path) as? String ?: fail("$path.$k", "expected string")
private fun Map<String, Any?>.optStr(k: String, path: String): String? =
    this[k]?.let { it as? String ?: fail("$path.$k", "expected string") }
private fun num(v: Any?, path: String): Double = (v as? Number)?.toDouble() ?: fail(path, "expected number")
private fun Map<String, Any?>.dbl(k: String, path: String): Double = num(req(k, path), "$path.$k")
private fun Map<String, Any?>.optDbl(k: String, path: String): Double? = this[k]?.let { num(it, "$path.$k") }
private fun Map<String, Any?>.int(k: String, path: String): Int {
    val v = req(k, path)
    return (v as? Long)?.toInt() ?: fail("$path.$k", "expected integer")
}
private fun Map<String, Any?>.bool(k: String, path: String): Boolean = req(k, path) as? Boolean ?: fail("$path.$k", "expected bool")
private fun Map<String, Any?>.date(k: String, path: String): Long =
    IsoDates.parse(str(k, path)) ?: fail("$path.$k", "bad date")
private fun Map<String, Any?>.optDate(k: String, path: String): Long? =
    optStr(k, path)?.let { IsoDates.parse(it) ?: fail("$path.$k", "bad date") }
private fun Map<String, Any?>.optObj(k: String, path: String): Map<String, Any?>? = this[k]?.map("$path.$k")
private fun doubles(v: Any?, path: String): List<Double> = v.list(path).mapIndexed { i, x -> num(x, "$path[$i]") }
private fun Map<String, Any?>.optDoubles(k: String, path: String): List<Double>? = this[k]?.let { doubles(it, "$path.$k") }
private fun Map<String, Any?>.points(k: String, path: String): List<List<Double>> =
    req(k, path).list("$path.$k").mapIndexed { i, p -> doubles(p, "$path.$k[$i]") }

internal object ManifestCodec {
    fun encode(m: ScanManifest): String = Json.write(toTree(m))

    fun decode(text: String): ScanManifest {
        val tree = try { Json.parse(text) } catch (e: Json.ParseException) { throw ManifestFormatException(e.message ?: "bad json") }
        return fromTree(tree)
    }

    // ---- write ----

    fun toTree(m: ScanManifest): Map<String, Any?> = mapOf(
        "format" to m.format, "version" to m.version.toLong(), "revision" to m.revision.toLong(),
        "scan" to scan(m.scan), "state" to m.state.raw,
        "state_history" to m.stateHistory.map { mapOf("state" to it.state.raw, "at" to IsoDates.format(it.atMillis), "note" to it.note) },
        "items" to m.items.map(::item), "images" to m.images.map(::image),
        "observations" to m.observations.map {
            mapOf("payload" to it.payload, "first_seen_at" to IsoDates.format(it.firstSeenAtMillis), "sightings" to it.sightings.toLong(), "allow_move" to (if (it.allowMove) true else null))
        },
        "sync" to mapOf(
            "server_scan_id" to m.sync.serverScanId, "attempts" to m.sync.attempts.toLong(),
            "last_attempt_at" to m.sync.lastAttemptAtMillis?.let(IsoDates::format), "last_error" to m.sync.lastError,
            "items_posted" to m.sync.itemsPosted, "submitted_at" to m.sync.submittedAtMillis?.let(IsoDates::format),
            "refined_at" to m.sync.refinedAtMillis?.let(IsoDates::format),
            // The additive keys of the Timbereye sync protocol specification, omitted at their defaults, so a journal the engine never touched is unchanged.
            "item_server_ids" to m.sync.itemServerIds.takeIf { it.isNotEmpty() },
            "observations_posted" to m.sync.observationsPosted.takeIf { it > 0 }?.toLong(),
            "consecutive_failures" to m.sync.consecutiveFailures.takeIf { it > 0 }?.toLong(),
            "next_attempt_at" to m.sync.nextAttemptAtMillis?.let(IsoDates::format),
            "next_poll_at" to m.sync.nextPollAtMillis?.let(IsoDates::format),
            "poll_attempts" to m.sync.pollAttempts.takeIf { it > 0 }?.toLong(),
            "server_status" to m.sync.serverStatus, "key_epoch" to m.sync.keyEpoch.takeIf { it > 0 }?.toLong(),
            "failure" to m.sync.failure?.let {
                mapOf(
                    "kind" to it.kind, "step" to it.step, "status" to it.status?.toLong(), "code" to it.code, "message" to it.message,
                    "request_id" to it.requestId, "at" to IsoDates.format(it.atMillis), "details" to it.details?.takeIf { d -> d.isNotEmpty() },
                )
            },
        ),
    )

    private fun model(m: JournalModel?): Map<String, Any?>? =
        m?.let { mapOf("id" to it.id, "version" to it.version, "sha256" to it.sha256, "licence" to it.licence) }

    private fun location(l: JournalLocation?): Map<String, Any?>? =
        l?.let { mapOf("lat" to it.lat, "lon" to it.lon, "accuracy_m" to it.accuracyM, "captured_at" to IsoDates.format(it.capturedAtMillis)) }

    private fun attributes(a: JournalAttributes): Map<String, Any?> =
        mapOf("species" to a.species, "length_m" to a.lengthM, "grade" to a.grade)

    private fun scan(s: JournalScan): Map<String, Any?> = mapOf(
        "client_id" to s.clientId, "method" to s.method.raw, "intent" to s.intent?.raw, "group_id" to s.groupId,
        "started_at" to IsoDates.format(s.startedAtMillis), "ended_at" to s.endedAtMillis?.let(IsoDates::format),
        "location" to location(s.location),
        "device" to mapOf("platform" to s.device.platform, "model" to s.device.model, "os" to s.device.os),
        "sdk" to mapOf("name" to s.sdk.name, "version" to s.sdk.version),
        "app_version" to s.appVersion, "detector" to model(s.detector), "attributes" to attributes(s.attributes),
        "metadata" to s.metadata.map { mapOf("key" to it.key, "value" to it.value) },
        "group_ref" to s.groupRef?.let { mapOf("kind" to it.kind, "external_ref" to it.externalRef, "local_id" to it.localId) },
    )

    private fun measurement(m: JournalMeasurement?): Map<String, Any?>? = m?.let {
        mapOf(
            "client_id" to it.clientId, "stage" to it.stage, "method" to it.method,
            "diameter_one_m" to it.diameterOneM, "diameter_two_m" to it.diameterTwoM,
            "diameter_short_m" to it.diameterShortM, "diameter_long_m" to it.diameterLongM,
            "scale" to mapOf(
                "source" to it.scale.source, "tag_side_mm" to it.scale.tagSideMm, "meters_per_unit" to it.scale.metersPerUnit,
                "meters_per_unit_horizontal" to it.scale.metersPerUnitHorizontal, "meters_per_unit_vertical" to it.scale.metersPerUnitVertical,
            ),
            "quality" to it.quality?.let { q ->
                mapOf(
                    "quality_score" to q.qualityScore, "average_endpoint_confidence" to q.averageEndpointConfidence,
                    "spread_ratio" to q.spreadRatio, "estimated_plane_hit_count" to q.estimatedPlaneHitCount.toLong(),
                    "class_bucket_in" to q.classBucketIn.toLong(), "severe_under_measure" to q.severeUnderMeasure,
                )
            },
            "points" to mapOf("diameter_one" to it.points.diameterOne, "diameter_two" to it.points.diameterTwo, "tag_corners" to it.points.tagCorners),
            "measured_rect" to it.measuredRect, "measured_rect_in_frame" to it.measuredRectInFrame,
            "detector" to model(it.detector), "created_at" to IsoDates.format(it.createdAtMillis),
        ) + (it.detectionConfidence?.let { c -> mapOf("detection_confidence" to c) } ?: emptyMap())
    }

    private fun item(i: JournalItem): Map<String, Any?> = mapOf(
        "client_id" to i.clientId, "created_at" to IsoDates.format(i.createdAtMillis),
        "tag" to i.tag?.let { mapOf("payload" to it.payload, "symbology" to it.symbology, "side_mm" to it.sideMm) },
        "attributes" to attributes(i.attributes), "measurement" to measurement(i.measurement), "image_client_id" to i.imageClientId,
        "metadata" to i.metadata?.takeIf { it.isNotEmpty() }, "allow_move" to (if (i.allowMove) true else null),
    )

    private fun image(i: JournalImage): Map<String, Any?> = mapOf(
        "client_id" to i.clientId, "file" to i.file, "subject" to i.subject.raw, "kind" to i.kind.raw,
        "item_client_id" to i.itemClientId, "source_image_client_id" to i.sourceImageClientId, "region" to i.region,
        "width" to i.width.toLong(), "height" to i.height.toLong(), "byte_count" to i.byteCount.toLong(),
        "sha256" to i.sha256, "content_type" to i.contentType, "captured_at" to IsoDates.format(i.capturedAtMillis),
        "location" to location(i.location),
        "upload" to mapOf(
            "status" to i.upload.status.raw, "server_id" to i.upload.serverId,
            "uploaded_at" to i.upload.uploadedAtMillis?.let(IsoDates::format), "confirmed_at" to i.upload.confirmedAtMillis?.let(IsoDates::format),
            "generation" to i.upload.generation.takeIf { it > 1 }?.toLong(),
        ),
        "local_deleted_at" to i.localDeletedAtMillis?.let(IsoDates::format),
        "detections" to i.detections?.takeIf { it.isNotEmpty() }?.map { mapOf("rect" to it.rect, "confidence" to it.confidence) },
    )

    // ---- read ----

    private fun fromTree(tree: Any?): ScanManifest {
        val o = tree.map("$")
        val scanObj = o.req("scan", "$").map("$.scan")
        val state = ScanState.fromRaw(o.str("state", "$")) ?: fail("$.state", "unknown state")
        return ScanManifest(
            format = o.str("format", "$"), version = o.int("version", "$"), revision = o.int("revision", "$"),
            scan = readScan(scanObj), state = state,
            stateHistory = o.req("state_history", "$").list("$.state_history").mapIndexed { n, e ->
                val p = "$.state_history[$n]"
                val h = e.map(p)
                JournalStateChange(ScanState.fromRaw(h.str("state", p)) ?: fail("$p.state", "unknown state"), h.date("at", p), h.optStr("note", p))
            },
            items = o.req("items", "$").list("$.items").mapIndexed { n, e -> readItem(e.map("$.items[$n]"), "$.items[$n]") },
            images = o.req("images", "$").list("$.images").mapIndexed { n, e -> readImage(e.map("$.images[$n]"), "$.images[$n]") },
            observations = o.req("observations", "$").list("$.observations").mapIndexed { n, e ->
                val p = "$.observations[$n]"
                val x = e.map(p)
                JournalObservation(x.str("payload", p), x.date("first_seen_at", p), x.int("sightings", p), x["allow_move"] == true)
            },
            sync = readSync(o.req("sync", "$").map("$.sync"), state, o.req("observations", "$").list("$.observations").size),
        )
    }

    private fun readModel(o: Map<String, Any?>?, p: String): JournalModel? =
        o?.let { JournalModel(it.str("id", p), it.str("version", p), it.optStr("sha256", p), it.optStr("licence", p)) }

    private fun readLocation(o: Map<String, Any?>?, p: String): JournalLocation? =
        o?.let { JournalLocation(it.dbl("lat", p), it.dbl("lon", p), it.optDbl("accuracy_m", p), it.date("captured_at", p)) }

    private fun readAttributes(o: Map<String, Any?>, p: String): JournalAttributes =
        JournalAttributes(o.optStr("species", p), o.optDbl("length_m", p), o.optStr("grade", p))

    private fun readScan(o: Map<String, Any?>): JournalScan {
        val p = "$.scan"
        val dev = o.req("device", p).map("$p.device")
        val sdk = o.req("sdk", p).map("$p.sdk")
        return JournalScan(
            clientId = o.str("client_id", p),
            method = ScanMethod.fromRaw(o.str("method", p)) ?: fail("$p.method", "unknown method"),
            intent = o.optStr("intent", p)?.let { com.timbereye.capture.QRCountIntent.fromRaw(it) ?: fail("$p.intent", "unknown intent") },
            groupId = o.optStr("group_id", p), startedAtMillis = o.date("started_at", p), endedAtMillis = o.optDate("ended_at", p),
            location = readLocation(o.optObj("location", p), "$p.location"),
            device = DeviceInfo(dev.str("platform", "$p.device"), dev.optStr("model", "$p.device"), dev.optStr("os", "$p.device")),
            sdk = SDKInfo(sdk.str("name", "$p.sdk"), sdk.str("version", "$p.sdk")),
            appVersion = o.optStr("app_version", p), detector = readModel(o.optObj("detector", p), "$p.detector"),
            attributes = readAttributes(o.req("attributes", p).map("$p.attributes"), "$p.attributes"),
            metadata = o.req("metadata", p).list("$p.metadata").mapIndexed { n, e ->
                val q = "$p.metadata[$n]"
                val x = e.map(q)
                MetadataEntry(x.str("key", q), x.str("value", q))
            },
            groupRef = o.optObj("group_ref", p)?.let { g ->
                val q = "$p.group_ref"
                JournalGroupRef(g.str("kind", q), g.str("external_ref", q), g.optStr("local_id", q))
            },
        )
    }

    private fun readMeasurement(o: Map<String, Any?>?, p: String): JournalMeasurement? {
        if (o == null) return null
        val sc = o.req("scale", p).map("$p.scale")
        val pt = o.req("points", p).map("$p.points")
        val q = o.optObj("quality", p)
        return JournalMeasurement(
            clientId = o.str("client_id", p), stage = o.str("stage", p), method = o.str("method", p),
            diameterOneM = o.dbl("diameter_one_m", p), diameterTwoM = o.dbl("diameter_two_m", p),
            diameterShortM = o.dbl("diameter_short_m", p), diameterLongM = o.dbl("diameter_long_m", p),
            scale = JournalScale(
                sc.str("source", "$p.scale"), sc.optDbl("tag_side_mm", "$p.scale"), sc.dbl("meters_per_unit", "$p.scale"),
                sc.optDbl("meters_per_unit_horizontal", "$p.scale"), sc.optDbl("meters_per_unit_vertical", "$p.scale"),
            ),
            quality = q?.let {
                val qp = "$p.quality"
                JournalQuality(
                    it.dbl("quality_score", qp), it.dbl("average_endpoint_confidence", qp), it.dbl("spread_ratio", qp),
                    it.int("estimated_plane_hit_count", qp), it.int("class_bucket_in", qp), it.bool("severe_under_measure", qp),
                )
            },
            points = JournalPoints(pt.points("diameter_one", "$p.points"), pt.points("diameter_two", "$p.points"), pt.points("tag_corners", "$p.points")),
            measuredRect = doubles(o.req("measured_rect", p), "$p.measured_rect"),
            measuredRectInFrame = o.optDoubles("measured_rect_in_frame", p),
            detector = readModel(o.optObj("detector", p), "$p.detector"), createdAtMillis = o.date("created_at", p),
            detectionConfidence = o.optDbl("detection_confidence", p),
        )
    }

    private fun readItem(o: Map<String, Any?>, p: String): JournalItem = JournalItem(
        clientId = o.str("client_id", p), createdAtMillis = o.date("created_at", p),
        tag = o.optObj("tag", p)?.let { JournalTag(it.str("payload", "$p.tag"), it.str("symbology", "$p.tag"), it.optDbl("side_mm", "$p.tag")) },
        attributes = readAttributes(o.req("attributes", p).map("$p.attributes"), "$p.attributes"),
        measurement = readMeasurement(o.optObj("measurement", p), "$p.measurement"),
        imageClientId = o.optStr("image_client_id", p),
        allowMove = o["allow_move"] == true,
        metadata = (o["metadata"] as? Map<*, *>)?.entries?.mapNotNull { (k, v) -> (k as? String)?.let { key -> (v as? String)?.let { key to it } } }?.toMap(),
    )

    private fun readImage(o: Map<String, Any?>, p: String): JournalImage {
        val u = o.req("upload", p).map("$p.upload")
        return JournalImage(
            clientId = o.str("client_id", p), file = o.str("file", p),
            subject = ImageSubject.fromRaw(o.str("subject", p)) ?: fail("$p.subject", "unknown subject"),
            kind = ImageKind.fromRaw(o.str("kind", p)), itemClientId = o.optStr("item_client_id", p),
            sourceImageClientId = o.optStr("source_image_client_id", p), region = o.optDoubles("region", p),
            width = o.int("width", p), height = o.int("height", p), byteCount = o.int("byte_count", p),
            sha256 = o.str("sha256", p), contentType = o.str("content_type", p), capturedAtMillis = o.date("captured_at", p),
            location = readLocation(o.optObj("location", p), "$p.location"),
            upload = JournalUpload(
                UploadStatus.fromRaw(u.str("status", "$p.upload")) ?: fail("$p.upload.status", "unknown status"),
                u.optStr("server_id", "$p.upload"), u.optDate("uploaded_at", "$p.upload"), u.optDate("confirmed_at", "$p.upload"),
                u["generation"]?.let { (it as? Long)?.toInt() ?: fail("$p.upload.generation", "expected integer") }?.coerceAtLeast(1) ?: 1,
            ),
            localDeletedAtMillis = o.optDate("local_deleted_at", p),
            detections = o["detections"]?.list("$p.detections")?.mapIndexed { n, d ->
                val dm = d.map("$p.detections[$n]")
                JournalDetection(doubles(dm.req("rect", "$p.detections[$n]"), "$p.detections[$n].rect"), dm.optDbl("confidence", "$p.detections[$n]"))
            },
        )
    }

    /**
     * Reads `sync`, accepting both the unified keys (protocol section 12) and what earlier writers wrote:
     * `item_server_ids` as an array of `{client_id, server_id}`, `observation_batches_posted` (batches of
     * 500, capped at the observation count), a poll timer kept in `next_attempt_at` on a `synced` scan, and
     * `failure.kind` of `server_failed` / `poll_stopped` (now `server_status` `failed` / `unavailable`).
     */
    private fun readSync(o: Map<String, Any?>, state: ScanState, observationCount: Int): SyncProgress {
        val p = "$.sync"
        fun int(k: String): Int? = o[k]?.let { (it as? Long)?.toInt() ?: fail("$p.$k", "expected integer") }
        val ids: Map<String, String> = when (val raw = o["item_server_ids"]) {
            null -> emptyMap()
            is Map<*, *> -> raw.entries.associate { (k, v) -> (k as String) to (v as? String ?: fail("$p.item_server_ids.$k", "expected string")) }
            is List<*> -> raw.mapIndexed { n, e ->
                val m = e.map("$p.item_server_ids[$n]")
                m.str("client_id", "$p.item_server_ids[$n]") to m.str("server_id", "$p.item_server_ids[$n]")
            }.toMap()
            else -> fail("$p.item_server_ids", "expected object or array")
        }
        val observationsPosted = int("observations_posted") ?: ((int("observation_batches_posted") ?: 0) * 500).coerceAtMost(observationCount)
        var failure = o.optObj("failure", p)?.let {
            val fp = "$p.failure"
            SyncFailure(
                it.optStr("kind", fp) ?: "permanent", it.optStr("step", fp) ?: "", it["status"]?.let { s -> (s as? Long)?.toInt() ?: fail("$fp.status", "expected integer") },
                it.optStr("code", fp), it.optStr("message", fp) ?: "", it.optStr("request_id", fp), it.optDate("at", fp) ?: 0L,
                (it["details"] as? Map<*, *>)?.entries?.mapNotNull { (k, v) -> (k as? String)?.let { key -> (v as? String)?.let { key to it } } }?.toMap(),
            )
        }
        var serverStatus = o.optStr("server_status", p)
        var nextAttempt = o.optDate("next_attempt_at", p)
        var nextPoll = o.optDate("next_poll_at", p)
        if (failure != null && (failure.kind == "server_failed" || failure.kind == "poll_stopped")) {
            serverStatus = if (failure.kind == "server_failed") "failed" else "unavailable"
            failure = null
        }
        if (state == ScanState.SYNCED && nextPoll == null && nextAttempt != null) {
            nextPoll = nextAttempt
            nextAttempt = null
        }
        return SyncProgress(
            serverScanId = o.optStr("server_scan_id", p), attempts = int("attempts") ?: 0,
            lastAttemptAtMillis = o.optDate("last_attempt_at", p), lastError = o.optStr("last_error", p),
            itemsPosted = o["items_posted"]?.list("$p.items_posted")?.map { it as? String ?: fail("$p.items_posted", "expected string") } ?: emptyList(),
            submittedAtMillis = o.optDate("submitted_at", p), refinedAtMillis = o.optDate("refined_at", p),
            itemServerIds = ids, observationsPosted = observationsPosted, consecutiveFailures = int("consecutive_failures") ?: 0,
            nextAttemptAtMillis = nextAttempt, nextPollAtMillis = nextPoll, pollAttempts = int("poll_attempts") ?: 0,
            serverStatus = serverStatus, keyEpoch = int("key_epoch") ?: 0, failure = failure,
        )
    }
}
