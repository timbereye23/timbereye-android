// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
@file:OptIn(InternalTimbereyeApi::class)

package com.timbereye

import com.timbereye.api.ApiOptions
import com.timbereye.api.HttpRequest
import com.timbereye.api.HttpResponse
import com.timbereye.api.HttpTransport
import com.timbereye.api.ResumableUploader
import com.timbereye.api.RetryPolicy
import com.timbereye.api.Sleeper
import com.timbereye.api.TimbereyeApi
import com.timbereye.capture.DetectedLog
import com.timbereye.capture.LogEstimate
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRCountIntent
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.TagRead
import com.timbereye.device.CaptureCoordinator
import com.timbereye.device.CaptureOutcome
import com.timbereye.device.CoordinatorState
import com.timbereye.device.JournalCaptureStore
import com.timbereye.json.Json
import com.timbereye.sync.Connectivity
import com.timbereye.sync.Journal
import com.timbereye.sync.ScanDraft
import com.timbereye.sync.ScanMethod
import com.timbereye.sync.SyncEngine
import com.timbereye.sync.SyncListener
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executor

const val BASE = "https://api.test/v1"
const val KEY = "te_test_pk_k3y1d_s3cretvalue0123"

/**
 * A small in-memory Timbereye API for what the front touches: the group calls (lookup, open, read, spec) and the scan upload
 * path without images (scans, items, observations, submit). Stored idempotent answers are replayed by key,
 * as the server does; [inject] returns a canned answer before a request is applied.
 */
class FakeApi : HttpTransport {
    class Group(val id: String, val kind: String, val ref: String, var name: String?, val createdAt: Long = 0L) {
        var defaults: Map<String, Any?> = emptyMap()
        /** The tract it is tied to (`origin.place_id`), and how (`assigned` or `location`). */
        var originPlaceId: String? = null
        var originSource: String = "assigned"
        val scans = ArrayList<String>()
        var lastScannedAt: Long? = null
        val lastActivity: Long get() = lastScannedAt ?: createdAt
    }

    val groups = LinkedHashMap<String, Group>()
    val scans = LinkedHashMap<String, Map<String, Any?>>()
    val requests = ArrayList<HttpRequest>()
    private val replay = HashMap<String, HttpResponse>()
    private var next = 1
    var online = true
    var specReadOnly = false
    /** Counted tags are new to this server: a count is refused (422 `assignment_required`) until the group has a diameter class. */
    var tagsAreNew = false
    /** Every tag a count added, with how many times it was accepted. */
    val counted = LinkedHashMap<String, Int>()
    /** The server's clock (the world's, without moving it). */
    var now: () -> Long = { System.currentTimeMillis() }
    var inject: (HttpRequest) -> HttpResponse? = { null }

    fun log(): List<String> = requests.map { "${it.method} ${it.url.removePrefix(BASE)}" }

    fun body(r: HttpRequest): Map<*, *> = Json.parse(String(r.body!!, Charsets.UTF_8)) as Map<*, *>

    private fun json(status: Int, v: Any?): HttpResponse = HttpResponse(status, mapOf("Content-Type" to "application/json", "Request-Id" to "req_${next++}"), Json.writeCompact(v).toByteArray())

    private fun error(status: Int, code: String): HttpResponse = json(status, mapOf("error" to mapOf("type" to "invalid_request_error", "code" to code, "message" to code)))

    private fun group(g: Group): HttpResponse = json(
        200,
        mapOf(
            "id" to g.id, "object" to "capture_group", "livemode" to false, "kind" to g.kind, "external_ref" to g.ref, "name" to g.name, "defaults" to g.defaults, "version" to 1,
            "origin" to g.originPlaceId?.let { mapOf("place_id" to it, "name" to (tracts[it] ?: it), "source" to g.originSource) },
        ),
    )

    /** The organisation's tracts (`GET /origin_choices`), by id, and the one every location is inside (null: none). */
    val tracts = LinkedHashMap<String, String>()
    var tractHere: String? = null

    override fun execute(request: HttpRequest): HttpResponse {
        if (!online) throw IOException("offline")
        requests += request
        inject(request)?.let { return it }
        val key = request.headers["Idempotency-Key"]
        if (key != null) replay[key]?.let { return it }
        val r = route(request)
        if (key != null && r.status < 500) replay[key] = r
        return r
    }

    private fun route(r: HttpRequest): HttpResponse {
        val path = r.url.removePrefix(BASE).substringBefore('?')
        val parts = path.trim('/').split('/')
        return when {
            r.method == "POST" && path == "/groups/open" -> {
                val b = body(r)
                val kind = b["kind"] as String
                val ref = b["external_ref"] as String
                val newest = newest(kind, ref)
                val startedAt = (b["started_at"] as? String)?.let(com.timbereye.json.IsoDates::parse) ?: now()
                val reuse = when (b["existing"] as String? ?: "auto") {
                    "continue" -> newest
                    "new" -> null
                    else -> newest?.takeIf { startedAt - it.lastActivity <= 12 * 3_600_000L }
                }
                val g = reuse ?: Group("grp_${next++}", kind, ref, b["name"] as String?, now()).also { n ->
                    (b["defaults"] as? Map<*, *>)?.let { d ->
                        n.defaults = mapOf("species" to d["species"], "length_m" to (d["length"] as? Map<*, *>)?.get("value_m"), "grade" to d["grade"])
                    }
                    n.originPlaceId = b["origin_place_id"] as String?
                    groups[n.id] = n
                }
                group(g)
            }
            r.method == "GET" && path == "/groups/lookup" -> {
                val q = r.url.substringAfter('?', "").split('&').filter { it.contains('=') }
                    .associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }
                val g = newest(q["kind"] ?: "", q["external_ref"] ?: "")
                json(
                    200,
                    mapOf(
                        "object" to "group_lookup", "kind" to q["kind"], "external_ref" to q["external_ref"],
                        "group" to g?.let {
                            mapOf(
                                "id" to it.id, "kind" to it.kind, "name" to it.name, "external_ref" to it.ref, "pieces" to scanPieces(it).toLong(),
                                "last_scanned_at" to it.lastScannedAt?.let(com.timbereye.json.IsoDates::format), "created_at" to com.timbereye.json.IsoDates.format(it.createdAt),
                            )
                        },
                        "suggestion" to if (g != null && now() - g.lastActivity <= 12 * 3_600_000L) "continue" else "new",
                    ),
                )
            }
            parts.size == 2 && parts[0] == "groups" && r.method == "GET" -> groups[parts[1]]?.let { group(it) } ?: error(404, "resource_missing")
            r.method == "GET" && path == "/origin_choices" -> json(
                200,
                mapOf(
                    "object" to "origin_choices", "livemode" to false,
                    "suggested_place_id" to tractHere?.takeIf { r.url.contains("lat=") }, "measured_place_id" to null,
                    "match" to if (tractHere != null && r.url.contains("lat=")) "matched" else "no_match",
                    "data" to tracts.map { (id, name) -> mapOf("id" to id, "name" to name, "external_ref" to null, "has_boundary" to true) }, "has_more" to false,
                ),
            )
            parts.size == 2 && parts[0] == "groups" && r.method == "PATCH" && body(r).containsKey("origin_place_id") -> {
                val g = groups[parts[1]] ?: return error(404, "resource_missing")
                g.originPlaceId = body(r)["origin_place_id"] as String
                g.originSource = "assigned"
                group(g)
            }
            parts.size == 2 && parts[0] == "groups" && r.method == "PATCH" -> {
                val g = groups[parts[1]] ?: return error(404, "resource_missing")
                if (specReadOnly) return error(403, "publishable_key_not_allowed")
                val d = body(r)["defaults"] as Map<*, *>
                g.defaults = g.defaults + listOfNotNull(
                    d["species"]?.let { "species" to it }, (d["length"] as? Map<*, *>)?.get("value_m")?.let { "length_m" to it }, d["grade"]?.let { "grade" to it },
                    d["diameter_class_m"]?.let { "diameter_class_m" to it },
                )
                group(g)
            }
            r.method == "POST" && path == "/scans" -> {
                val b = body(r)
                val gid = b["group_id"] as String?
                val g = gid?.let { groups[it] }
                val existing = scans.entries.firstOrNull { it.value["client_id"] == b["client_id"] }
                val id = existing?.key ?: "scn_${next++}"
                if (existing == null) {
                    scans[id] = mapOf("id" to id, "client_id" to b["client_id"], "method" to b["method"], "group_id" to gid, "status" to "open")
                    g?.scans?.add(id)
                    val at = (b["started_at"] as? String)?.let(com.timbereye.json.IsoDates::parse) ?: now()
                    g?.let { it.lastScannedAt = maxOf(it.lastScannedAt ?: at, at) }
                }
                json(200, scans[id])
            }
            parts.size == 3 && parts[0] == "scans" && parts[2] == "items" -> {
                val items = (body(r)["items"] as List<*>).map { it as Map<*, *> }
                itemCount[parts[1]] = (itemCount[parts[1]] ?: 0) + items.size
                json(200, mapOf("data" to items.map { mapOf("id" to "itm_${next++}", "client_id" to it["client_id"], "created" to true) }))
            }
            parts.size == 3 && parts[0] == "scans" && parts[2] == "observations" -> {
                val g = (scans[parts[1]]?.get("group_id") as? String)?.let { groups[it] }
                if (tagsAreNew && g?.defaults?.get("diameter_class_m") == null) return error(422, "assignment_required")
                for (o in body(r)["observations"] as? List<*> ?: emptyList<Any?>()) {
                    val t = (o as Map<*, *>)["payload"] as String
                    counted[t] = (counted[t] ?: 0) + 1
                }
                itemCount[parts[1]] = (itemCount[parts[1]] ?: 0) + ((body(r)["observations"] as? List<*>)?.size ?: 0)
                json(200, scans[parts[1]])
            }
            parts.size == 3 && parts[0] == "scans" && parts[2] == "submit" -> {
                val s = scans[parts[1]]!!
                val status = if (s["method"] == "qr_count") "refined" else "processing"
                scans[parts[1]] = s + ("status" to status)
                json(200, scans[parts[1]])
            }
            parts.size == 2 && parts[0] == "scans" && r.method == "GET" -> json(200, scans[parts[1]])
            else -> error(404, "no_route")
        }
    }

    private val itemCount = HashMap<String, Int>()

    /** The newest group with this kind and reference (trimmed, ignoring case), as the server picks it. */
    fun newest(kind: String, ref: String): Group? =
        groups.values.filter { it.kind.equals(kind, true) && it.ref.trim().equals(ref.trim(), true) }.maxByOrNull { it.createdAt }

    private fun scanPieces(g: Group): Int = g.scans.sumOf { itemCount[it] ?: 0 }

    fun answer(status: Int, code: String): HttpResponse = error(status, code)
}

class Clock(var now: Long = 1_795_000_000_000L) {
    fun advanceSeconds(s: Long) { now += s * 1000 }
    fun read(): Long = now.also { now += 1 } // strictly increasing: records created in order sort in order
}

/** A phone: a journal and a groups directory on disk, the front engine over them, and a direct sync engine. */
class FrontWorld(val root: File = Files.createTempDirectory("te-front-").toFile(), val api: FakeApi = FakeApi(), val clock: Clock = Clock()) {
    var free: Long? = 10L * 1024 * 1024 * 1024
    var camera = CameraAccess.Granted
    var hasCamera = true
    val online get() = api.online

    val journal = Journal(File(root, "Journal"), clock::read)
    val env = DeviceEnvironment(hasCamera = true, camera = { camera }, freeBytes = { free }, isOnline = { api.online })
    val engine = FrontEngine(root, { journal }, env, clock::read, Executor { it.run() }, Executor { it.run() })

    init {
        api.now = { clock.now }
    }
    var sync: SyncEngine? = null
    val retried = ArrayList<String>()

    val apiOptions = ApiOptions(retry = RetryPolicy(maxRetries = 0), sleeper = Sleeper { }, clock = clock::read)

    fun configure(key: String = KEY): Boolean {
        val w = engine.configure(key, BASE, api, File(root, "install"), "com.example.app", apiOptions) ?: return false
        attach(w)
        return true
    }

    /** The platform's part of a configure: a sync engine over the wiring, driven directly. */
    fun attach(w: Wiring) {
        val client = TimbereyeApi(w.transport, w.tokenProvider, apiOptions.copy(baseUrl = w.baseUrl, headers = w.headers))
        val s = SyncEngine(
            journal, client, ResumableUploader(w.transport), Connectivity { api.online }, listener = SyncListener { engine.onSyncEvent(it) },
            clock = clock::read, random = { 0.0 }, groupOpener = w.groupOpener,
        )
        sync = s
        engine.attach(object : SyncDriver {
            override fun retry(scanId: String) {
                retried += scanId
                s.retryFailed(scanId)
            }

            override fun kick() {}
        })
    }

    /** One sync pass, as the WorkManager worker runs it; due times are ignored by moving the clock. */
    fun syncNow() {
        clock.advanceSeconds(7200)
        sync!!.syncPending()
    }

    /** A process death and a new launch on the same files. */
    fun relaunch(): FrontWorld = FrontWorld(root, api, clock).also { it.free = free }

    fun cleanup() = root.deleteRecursively()

    /** A camera run as the Android scanner opens it: the existing coordinator over the journal, the scan tagged with the group. */
    inner class Pass(val group: LogGroup, override val mode: ScanMode) : CapturePass {
        val coordinator = CaptureCoordinator(JournalCaptureStore(journal) { free ?: Long.MAX_VALUE })
        val opened: CaptureOutcome = coordinator.start(
            ScanDraft(
                method = when (mode) {
                    ScanMode.QrScale -> ScanMethod.QR_SCALE
                    ScanMode.QrCount -> ScanMethod.QR_COUNT
                    ScanMode.PhotoCount -> ScanMethod.PHOTO_COUNT
                    ScanMode.ArScale -> ScanMethod.AR_SCALE
                },
                intent = if (mode == ScanMode.QrCount) QRCountIntent.ADD else null, attributes = group.attributes, groupRef = group.groupRef,
            ),
        )

        override val scanId: String? get() = (coordinator.state as? CoordinatorState.Active)?.scanId

        override fun end() {
            coordinator.end()
        }

        override fun correct(logId: String, attributes: com.timbereye.capture.ItemAttributes): Boolean = coordinator.correct(logId, attributes) is CaptureOutcome.Accepted

        override fun discard(logId: String): Boolean = coordinator.discard(logId) is CaptureOutcome.Accepted

        fun tags(vararg payloads: String): CaptureOutcome? = coordinator.acceptTags(payloads.toList()).also { group.reload() }

        fun measure(payload: String): CaptureOutcome = coordinator.acceptMeasurement(estimate(payload), group.attributes, null).also { group.reload() }

        /** Photo count: one load-face photo, journalled as a group image. */
        fun photo(): CaptureOutcome =
            coordinator.acceptGroupImage(com.timbereye.sync.ImageDraft(byteArrayOf(-1, -40, -1, -39), 4, 3, com.timbereye.sync.ImageKind.LOAD_FACE)).also { group.reload() }
    }

    /** A pass, with a species and length first when the group has none (the scanner now asks: the server refuses logs without them). */
    fun pass(group: LogGroup, mode: ScanMode = ScanMode.QrCount): Pass {
        if (mode.makesLogs && !group.spec.hasSpeciesAndLength) group.spec = group.spec.copy(lengthM = group.spec.lengthM ?: 5.8, species = group.spec.species ?: "PIRA")
        return Pass(group, mode).also { group.begin(it) }
    }

    /** A pass written straight to the journal, as an app from before the species-and-length gate did. */
    fun passWithoutSpec(group: LogGroup, mode: ScanMode = ScanMode.QrScale): Pass = Pass(group, mode)

    companion object {
        fun estimate(payload: String): LogEstimate {
            val tag = TagRead(payload, topLeft = NormalizedPoint(0.45, 0.55), topRight = NormalizedPoint(0.55, 0.55), bottomRight = NormalizedPoint(0.55, 0.45), bottomLeft = NormalizedPoint(0.45, 0.45))
            return QRScaleEstimator.estimate(DetectedLog(NormalizedRect(0.1, 0.1, 0.8, 0.78), PixelSize(900.0, 900.0)), tag)
        }
    }
}
