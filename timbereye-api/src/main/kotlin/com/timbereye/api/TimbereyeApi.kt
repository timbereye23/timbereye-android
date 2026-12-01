// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.json.IsoDates
import com.timbereye.json.Json
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID

public data class ApiOptions(
    /** Without a trailing slash. */
    val baseUrl: String = "https://api.timbereye.com/v1",
    val retry: RetryPolicy = RetryPolicy(),
    val sleeper: Sleeper = Sleeper.THREAD,
    /** Jitter source in [0, 1); replaced in tests. */
    val random: () -> Double = { Math.random() },
    val clock: () -> Long = { System.currentTimeMillis() },
    /**
     * Sent on every API request (never on upload-session URIs or signed downloads). The front door puts
     * `Timbereye-Installation-Id` and `Timbereye-App-Id` here when it authenticates with a publishable key.
     */
    val headers: Map<String, String> = emptyMap(),
)

/**
 * A typed client for exactly the operations a capture token may call (OpenAPI `x-capture-token`):
 * scans (create, get, items, observations, submit), the multipart scan image upload, resumable image
 * sessions and completion, group get, species list, volume rules and the detector model.
 *
 * Auth: `Authorization: Bearer <token>` from the [TokenProvider], which is asked again once when a
 * request returns 401. Every state-changing POST carries an `Idempotency-Key`, the caller's when
 * given (the sync engine derives them from the journal) else a random UUID, and the same key is used
 * by every retry of that call. Retries (network errors, 429 with `Retry-After`, 5xx except 501, 409
 * `idempotency_request_in_progress`) follow [RetryPolicy]; no other 4xx is ever retried. Calls block;
 * run them on a worker thread.
 *
 * The token lives in memory only, for the lifetime of this object.
 */
public class TimbereyeApi(
    private val transport: HttpTransport,
    private val tokenProvider: TokenProvider,
    private val options: ApiOptions = ApiOptions(),
) {
    @Volatile
    private var cachedToken: String? = null

    private val base: String = options.baseUrl.trimEnd('/')

    // ---- scans ----

    public fun createScan(request: ScanCreateRequest, idempotencyKey: String = newKey()): ScanResponse =
        parse("POST /scans", post("/scans", request.toTree(), idempotencyKey), ::scan)

    public fun getScan(id: String): ScanResponse = parse("GET /scans/{id}", get("/scans/${enc(id)}"), ::scan)

    public fun addScanItems(scanId: String, request: ScanItemsRequest, idempotencyKey: String = newKey()): ItemListResponse =
        parse("POST /scans/{id}/items", post("/scans/${enc(scanId)}/items", request.toTree(), idempotencyKey)) { m ->
            ItemListResponse(list(m, "data").map { item(obj(it)) })
        }

    public fun addScanObservations(scanId: String, request: ObservationsRequest, idempotencyKey: String = newKey()): ScanResponse =
        parse("POST /scans/{id}/observations", post("/scans/${enc(scanId)}/observations", request.toTree(), idempotencyKey), ::scan)

    /** Idempotent on the server: submitting a scan that is no longer open returns it unchanged (200). [endedAtMillis] is when capture ended on the device. */
    public fun submitScan(scanId: String, endedAtMillis: Long? = null, idempotencyKey: String = newKey()): ScanResponse =
        parse("POST /scans/{id}/submit", post("/scans/${enc(scanId)}/submit", mapOf("ended_at" to endedAtMillis?.let(IsoDates::format)), idempotencyKey), ::scan)

    /** The scan with this `client_id` (capture tokens may look it up; limited to the token's groups), or null. */
    public fun findScanByClientId(clientId: String): ScanResponse? =
        parse("GET /scans", get("/scans", listOf("client_id" to clientId, "limit" to "1"))) { m ->
            list(m, "data").firstOrNull()?.let { scan(obj(it)) }
        }

    /** Multipart upload, at most 10 MB; use [createImageUploadSession] for larger or flaky-network uploads. */
    public fun uploadScanImage(scanId: String, request: ScanImageUploadRequest, idempotencyKey: String = newKey()): ImageResponse {
        require(request.jpeg.size <= ApiLimits.MAX_MULTIPART_IMAGE_BYTES) { "multipart images are at most 10 MB" }
        val body = request.toBody()
        return parse("POST /scans/{id}/images", send("POST", "/scans/${enc(scanId)}/images", null, body.bytes, body.contentType, idempotencyKey), ::image)
    }

    // ---- images ----

    public fun createImageUploadSession(request: CreateImageRequest, idempotencyKey: String = newKey()): UploadSessionResponse =
        parse("POST /images", post("/images", request.toTree(), idempotencyKey), ::session)

    /**
     * A new upload session for an image that is still `pending_upload` (a restart, an expired
     * session, a refused completion). The new session starts at byte 0. 409 `state_conflict` when the image is already uploaded.
     */
    public fun createImageSession(imageId: String, idempotencyKey: String = newKey()): UploadSessionResponse =
        parse("POST /images/{id}/session", send("POST", "/images/${enc(imageId)}/session", null, null, null, idempotencyKey), ::session)

    public fun getImage(id: String): ImageResponse = parse("GET /images/{id}", get("/images/${enc(id)}"), ::image)

    public fun completeImageUpload(id: String, idempotencyKey: String = newKey()): ImageResponse =
        parse("POST /images/{id}/complete", send("POST", "/images/${enc(id)}/complete", null, null, null, idempotencyKey), ::image)

    // ---- capture groups (the front door: the Swift SDK, "Group calls") ----

    /**
     * `POST /groups/open`. The caller supplies the key: the front door uses `<local_id>:open[:e<epoch>]`
     * (the Timbereye sync protocol specification), never a hash of the body, so each group on the phone is its
     * own request, and the same group on the phone sends the same body every time.
     */
    public fun openGroup(request: OpenGroupRequest, idempotencyKey: String): CaptureGroupResponse =
        parse("POST /groups/open", post("/groups/open", request.toTree(), idempotencyKey), ::captureGroup)

    /**
     * `GET /groups/lookup`: the newest group with this [kind] and [externalRef] (trimmed, ignoring case), and whether
     * to continue it. Publishable keys and device sign-ins may call it; a key with `group_access: opened_only` only
     * sees groups its installation opened.
     */
    public fun lookupGroup(kind: String, externalRef: String): GroupLookup =
        parse("GET /groups/lookup", get("/groups/lookup", listOf("kind" to kind, "external_ref" to externalRef))) { m ->
            val g = m["group"] as? Map<*, *>
            GroupLookup(
                m["kind"] as? String ?: kind, m["external_ref"] as? String ?: externalRef,
                g?.let(::stringKeyed)?.let { x ->
                    LookupGroup(
                        str(x, "id"), optStr(x, "kind"), optStr(x, "name"), optStr(x, "external_ref"), (x["pieces"] as? Number)?.toInt() ?: 0,
                        optDate(x, "last_scanned_at"), optDate(x, "created_at"),
                    )
                },
                m["suggestion"] as? String ?: "new",
            )
        }

    /** `GET /groups/{id}` as the slim `capture_group` (a full `group` decodes the same way). */
    public fun getCaptureGroup(id: String): CaptureGroupResponse = parse("GET /groups/{id}", get("/groups/${enc(id)}"), ::captureGroup)

    /**
     * `PATCH /groups/{id}` with `defaults` and `apply_to_existing` only. A key made with `spec: read` is
     * 403 `publishable_key_not_allowed`.
     */
    /** `PATCH /groups/{id}` with `holds` only: what the app scans into the group. */
    public fun updateCaptureGroupHolds(id: String, request: GroupHoldsUpdate, idempotencyKey: String): CaptureGroupResponse =
        parse(
            "PATCH /groups/{id}",
            send("PATCH", "/groups/${enc(id)}", null, Json.writeCompact(request.toTree()).toByteArray(Charsets.UTF_8), "application/json", idempotencyKey),
            ::captureGroup,
        )

    /** `PATCH /groups/{id}` with `origin_place_id` only: ties a load to a tract. Only the app signed in as a worker may. */
    public fun updateCaptureGroupOrigin(id: String, request: GroupOriginUpdate, idempotencyKey: String): CaptureGroupResponse =
        parse(
            "PATCH /groups/{id}",
            send("PATCH", "/groups/${enc(id)}", null, Json.writeCompact(request.toTree()).toByteArray(Charsets.UTF_8), "application/json", idempotencyKey),
            ::captureGroup,
        )

    /**
     * `GET /origin_choices`: the tracts a worker may tie a load to, and the one the location lies inside (none suggested
     * without a location or its accuracy).
     */
    public fun originChoices(lat: Double?, lon: Double?, accuracyM: Double?): OriginChoices {
        val query = buildList {
            if (lat != null && lon != null) {
                add("lat" to lat.toString())
                add("lon" to lon.toString())
                if (accuracyM != null) add("accuracy_m" to accuracyM.toString())
            }
        }
        return parse("GET /origin_choices", get("/origin_choices", query)) { m ->
            OriginChoices(
                optStr(m, "suggested_place_id"), m["match"] as? String ?: "no_location",
                (m["data"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.map { t ->
                    OriginChoices.Tract(t["id"] as String, t["name"] as String, t["external_ref"] as? String, t["has_boundary"] == true)
                },
            )
        }
    }

    public fun updateCaptureGroupDefaults(id: String, request: GroupDefaultsUpdate, idempotencyKey: String): CaptureGroupResponse =
        parse(
            "PATCH /groups/{id}",
            send("PATCH", "/groups/${enc(id)}", null, Json.writeCompact(request.toTree()).toByteArray(Charsets.UTF_8), "application/json", idempotencyKey),
            ::captureGroup,
        )

    // ---- group photos and the weight (the Timbereye group experience specification sections 3 and 5) ----

    /**
     * `GET /groups/{id}/images`: the group's photos and scan frames, oldest first, removed ones left out. A phone
     * may read the photos of a group it may capture into, whoever took them. [kind] filters (`overview`, `weigh_ticket`, ...).
     * Follow [Page.nextCursor] with [startingAfter].
     */
    public fun listGroupImages(groupId: String, kind: String? = null, limit: Int? = null, startingAfter: String? = null): Page<GroupImageResponse> {
        val q = listOfNotNull(kind?.let { "kind" to it }, limit?.let { "limit" to it.toString() }, startingAfter?.let { "starting_after" to it })
        return parse("GET /groups/{id}/images", get("/groups/${enc(groupId)}/images", q)) { m -> page(m, ::groupImage) }
    }

    /** All of a group's photos (optionally of one [kind]), following `next_cursor`. */
    public fun allGroupImages(groupId: String, kind: String? = null): List<GroupImageResponse> {
        val out = ArrayList<GroupImageResponse>()
        var cursor: String? = null
        do {
            val p = listGroupImages(groupId, kind, limit = 100, startingAfter = cursor)
            out += p.data
            cursor = if (p.hasMore) p.nextCursor else null
        } while (cursor != null)
        return out
    }

    /**
     * `DELETE /images/{id}`: removes a group photo, softly. A phone may remove only a photo its installation added
     * (else 403); a log's photo is 409 `state_conflict`. Removing a removed photo returns it, so a retry is safe.
     * The caller's [idempotencyKey] is optional here.
     */
    public fun removeImage(id: String, idempotencyKey: String? = null): GroupImageResponse =
        parse("DELETE /images/{id}", send("DELETE", "/images/${enc(id)}", null, null, null, idempotencyKey), ::groupImage)

    /**
     * `PUT /groups/{id}/weight`: sets the group's weighbridge ticket and answers the `capture_group` (with its `weight`).
     * Idempotent by nature (it replaces the ticket); the caller's key is sent when given. 422 `weight_inconsistent`
     * names the field (`net` or `tare`).
     */
    public fun setGroupWeight(groupId: String, request: GroupWeightRequest, idempotencyKey: String? = null): CaptureGroupResponse =
        parse(
            "PUT /groups/{id}/weight",
            send("PUT", "/groups/${enc(groupId)}/weight", null, Json.writeCompact(request.toTree()).toByteArray(Charsets.UTF_8), "application/json", idempotencyKey),
            ::captureGroup,
        )

    // ---- a phone credential about itself (DeviceSignIn.kt) ----

    /**
     * `GET /capture_groups`: the organisation's open groups in the sign-in's mode, newest first. Device sign-ins
     * only. A test sign-in of an organisation that went live since is 403 `organisation_now_live`.
     */
    public fun listCaptureGroups(search: String? = null, kind: String? = null, limit: Int? = null, startingAfter: String? = null): CaptureGroupSummaryList {
        val q = listOfNotNull(
            search?.takeIf { it.isNotEmpty() }?.let { "q" to it.take(100) }, kind?.takeIf { it.isNotEmpty() }?.let { "kind" to it },
            limit?.let { "limit" to it.toString() }, startingAfter?.let { "starting_after" to it },
        )
        return parse("GET /capture_groups", get("/capture_groups", q)) { m ->
            CaptureGroupSummaryList(
                list(m, "data").map { v ->
                    val g = obj(v)
                    val d = g["defaults"] as? Map<*, *>
                    CaptureGroupSummary(
                        str(g, "id"), optStr(g, "kind"), optStr(g, "external_ref"), optStr(g, "name"),
                        d?.let { GroupDefaults(it["species"] as? String, (it["length_m"] as? Number)?.toDouble(), it["grade"] as? String, (it["diameter_class_m"] as? Number)?.toDouble()) },
                        (g["item_count"] as? Number)?.toInt() ?: 0, optDate(g, "created_at"), optDate(g, "updated_at"),
                        ((g["volume"] as? Map<*, *>)?.get("m3") as? Number)?.toDouble(),
                        optStr(g, "holds"),
                    )
                },
                m["has_more"] as? Boolean ?: false, m["next_cursor"] as? String,
            )
        }
    }

    /** `DELETE /device_sign_in`: signs this phone out (revokes its own device sign-in). */
    public fun deleteDeviceSignIn() {
        send("DELETE", "/device_sign_in", null, null, null, null)
    }

    /** `GET /account`, its `key`: what this phone credential may do. Null for a server key (never on a phone). */
    public fun getKeyRights(): KeyRightsObject? = parse("GET /account", get("/account")) { m ->
        val k = m["key"] as? Map<*, *> ?: return@parse null
        KeyRightsObject(
            k["kind"] as? String ?: "", k["spec"] as? String ?: "read", k["group_access"] as? String,
            (k["remaining_today"] as? Map<*, *>)?.entries?.mapNotNull { e -> (e.value as? Number)?.let { e.key as String to it.toInt() } }?.toMap(),
            (k["resets_at"] as? String)?.let(IsoDates::parse),
            (m["lumber"] as? Map<*, *>)?.let { l ->
                AccountLumberObject(
                    l["enabled"] as? Boolean ?: false, (l["products"] as? List<*>)?.filterIsInstance<String>(), l["photos_required"] as? Boolean,
                )
            },
        )
    }

    /** `GET /groups/{id}/packing_list`: the group's bundles and units (each its own group), with their figures as the server reports them. Read only. */
    public fun getPackingList(groupId: String): PackingListResponse = parse("GET /groups/{id}/packing_list", get("/groups/${enc(groupId)}/packing_list")) { m ->
        fun num(r: Map<String, Any?>, k: String): Double? = (r[k] as? Number)?.toDouble()
        fun ref(v: Any?): PackingListGroup? = (v as? Map<*, *>)?.let { stringKeyed(it) }?.let { PackingListGroup(str(it, "group_id"), optStr(it, "kind"), optStr(it, "name"), optStr(it, "external_ref")) }
        PackingListResponse(
            optStr(m, "group_id") ?: groupId,
            (m["bundles"] as? List<*>).orEmpty().map { v ->
                val r = obj(v)
                PackingListRow(
                    str(r, "group_id"), optStr(r, "product"), optStr(r, "external_ref"), optStr(r, "number"), (r["pieces"] as? Number)?.toInt(),
                    num(r, "board_feet"), num(r, "m3"), num(r, "m2"), optStr(r, "panel_type"), (r["revision"] as? Number)?.toInt(), ref(r["in_group"]),
                )
            },
            (m["groups"] as? List<*>).orEmpty().mapNotNull { ref(it) },
        )
    }

    /** `GET /groups/{id}/packing_list?format=html`: the server's printable packing list (one HTML page), for Share. */
    public fun getPackingListHtml(groupId: String): String = parse("GET /groups/{id}/packing_list", get("/groups/${enc(groupId)}/packing_list", listOf("format" to "html"))) { m ->
        str(m, "content")
    }

    /**
     * `GET /groups/{id}/packing_list?format=pdf`: the packing list as the server's PDF, made from the group's data at
     * this moment. [paper] is `a4` or `letter` (null: the server's default).
     */
    public fun getPackingListPdf(groupId: String, paper: String? = null): ByteArray {
        val res = get("/groups/${enc(groupId)}/packing_list", listOfNotNull("format" to "pdf", paper?.let { "paper" to it }))
        val head = res.body.copyOfRange(0, minOf(5, res.body.size)).toString(Charsets.US_ASCII)
        if (head != "%PDF-") throw TimbereyeApiException.BadResponse("GET /groups/{id}/packing_list: the response was not a PDF", res.status, res.header("Request-Id"))
        return res.body
    }

    /** `GET /scans/{id}/items`: one page of this phone's own scan's logs with that scan's latest measurement and `final`. [startingAfter] is the last page's last `item_id`. */
    public fun listScanItems(scanId: String, limit: Int = 100, startingAfter: String? = null): ScanItemStatusList {
        val q = listOfNotNull("limit" to limit.coerceIn(1, 100).toString(), startingAfter?.let { "starting_after" to it })
        return parse("GET /scans/{id}/items", get("/scans/${enc(scanId)}/items", q)) { m ->
            ScanItemStatusList(
                list(m, "data").map { v ->
                    val i = obj(v)
                    val x = i["measurement"] as? Map<*, *>
                    fun d(k: String): Double = (x?.get(k) as? Number)?.toDouble() ?: error("missing measurement.$k")
                    ScanItemStatus(
                        str(i, "item_id"), optStr(i, "client_id"), optStr(i, "status"),
                        x?.let {
                            ScanItemStatus.Measurement(
                                it["stage"] as? String ?: "", d("diameter_short_m"), d("diameter_long_m"), d("effective_short_m"), d("effective_long_m"),
                                points(it["perimeter"], 3), segments(it["diameter_lines"]),
                            )
                        },
                        i["final"] as? Boolean ?: false,
                        detectionConfidence = (i["detection_confidence"] as? Number)?.toDouble(),
                        photoRef = (i["photo_ref"] as? Map<*, *>)?.let { r ->
                            val g = r["region"] as? Map<*, *>
                            fun c(k: String) = (g?.get(k) as? Number)?.toDouble()
                            val id = r["image_id"] as? String
                            if (id != null && c("x") != null && c("y") != null && c("width") != null && c("height") != null) {
                                ScanItemStatus.PhotoRef(id, c("x")!!, c("y")!!, c("width")!!, c("height")!!)
                            } else null
                        },
                    )
                },
                m["has_more"] as? Boolean ?: false,
            )
        }
    }

    // ---- reference data ----

    public fun getGroup(id: String): GroupResponse = parse("GET /groups/{id}", get("/groups/${enc(id)}")) { m ->
        GroupResponse(str(m, "id"), optStr(m, "name"), optStr(m, "kind"), (m["defaults"] as? Map<*, *>)?.let(::stringKeyed))
    }

    public fun listSpecies(limit: Int? = null, startingAfter: String? = null): Page<SpeciesResponse> =
        parse("GET /species", get("/species", listOfNotNull(limit?.let { "limit" to it.toString() }, startingAfter?.let { "starting_after" to it }))) { m ->
            page(m) { s ->
                SpeciesResponse(str(s, "id"), str(s, "code"), optStr(s, "trade_name"), optStr(s, "scientific_name"), (s["default_density_kg_m3"] as? Number)?.toDouble())
            }
        }

    /** All species, following `next_cursor`. */
    public fun allSpecies(): List<SpeciesResponse> {
        val out = ArrayList<SpeciesResponse>()
        var cursor: String? = null
        do {
            val p = listSpecies(limit = 100, startingAfter = cursor)
            out += p.data
            cursor = if (p.hasMore) p.nextCursor else null
        } while (cursor != null)
        return out
    }

    /** One page, never paginated by the server (`has_more` is always false). */
    public fun listVolumeRules(): List<VolumeRuleResponse> = parse("GET /volume_rules", get("/volume_rules")) { m ->
        page(m) { r -> VolumeRuleResponse(str(r, "id"), str(r, "name"), str(r, "version"), str(r, "output_unit")) }.data
    }

    /**
     * `GET /models/detector?platform=…`. No model: [TimbereyeApiException.Api] with `status == 501` (`isNotImplemented`)
     * or 503 `model_unavailable` (`isModelUnavailable`). The optional `variant=640` is never sent: no measured
     * device-capability check exists, so phones always get the default (960) build.
     */
    public fun getDetectorModel(platform: String = "android"): DetectorModelResponse =
        parse("GET /models/detector", get("/models/detector", listOf("platform" to platform)), ::modelResponse)

    /**
     * `GET /models/board-end-counter?platform=…`: the lumber board-end counter (`timbereye-board-end-counter`, a preview),
     * in the detector's shape plus `tiling` and `count`. No counter in this environment: 503 `model_unavailable`
     * (`isModelUnavailable`; the worker counts by tapping). The smaller `variant=s` is not asked for: no measured
     * device-capability check exists yet.
     */
    public fun getBoardEndCounterModel(platform: String = "android"): DetectorModelResponse =
        parse("GET /models/board-end-counter", get("/models/board-end-counter", listOf("platform" to platform)), ::modelResponse)

    private fun modelResponse(m: Map<String, Any?>): DetectorModelResponse {
        val size = m["input_size"] as? Map<*, *>
        val t = m["thresholds"] as? Map<*, *>
        return DetectorModelResponse(
            str(m, "id"), str(m, "version"), optStr(m, "format"), (m["size_bytes"] as? Number)?.toLong(), str(m, "sha256"), optStr(m, "licence"),
            (size?.get("width") as? Number)?.toInt(), (size?.get("height") as? Number)?.toInt(),
            str(m, "download_url"), optDate(m, "download_url_expires_at"),
            layout = stringKeyed(m["layout"]), preprocessing = stringKeyed(m["preprocessing"]),
            thresholds = t?.let { DetectorThresholds((it["nms_confidence"] as? Number)?.toDouble(), (it["nms_iou"] as? Number)?.toDouble(), (it["recommended_confidence"] as? Number)?.toDouble()) },
            variant = m["variant"]?.let { v -> (v as? String) ?: (v as? Number)?.toLong()?.toString() },
            tiling = stringKeyed(m["tiling"]), count = stringKeyed(m["count"]),
        )
    }

    private fun stringKeyed(v: Any?): Map<String, Any?>? = (v as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }

    /** A plain unauthenticated GET of a signed URL into [sink] (the model download); no retries, the caller decides. */
    @Throws(IOException::class)
    public fun downloadSigned(url: String, sink: java.io.OutputStream): HttpResponse =
        transport.download(HttpRequest("GET", url, mapOf("Accept" to "application/octet-stream")), sink)

    // ---- plumbing ----

    private fun get(path: String, query: List<Pair<String, String>> = emptyList()): HttpResponse =
        send("GET", path, query, null, null, null)

    private fun post(path: String, tree: Map<String, Any?>, key: String): HttpResponse =
        send("POST", path, null, Json.writeCompact(tree).toByteArray(Charsets.UTF_8), "application/json", key)

    private fun send(method: String, path: String, query: List<Pair<String, String>>?, body: ByteArray?, contentType: String?, key: String?): HttpResponse {
        val qs = if (query.isNullOrEmpty()) "" else "?" + query.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }
        val url = base + path + qs
        var refreshed = false
        var attempt = 0
        while (true) {
            val token = cachedToken ?: fetchToken(false).also { cachedToken = it }
            val headers = LinkedHashMap<String, String>(options.headers)
            headers["Authorization"] = "Bearer $token"
            headers["Accept"] = "application/json"
            if (contentType != null) headers["Content-Type"] = contentType
            if (key != null) headers["Idempotency-Key"] = key
            var failure: TimbereyeApiException
            var retryAfter: Long? = null
            try {
                val res = transport.execute(HttpRequest(method, url, headers, body))
                if (res.isSuccess) return res
                if (res.status == 401 && !refreshed) {
                    // Token expired or revoked: ask the host once for a fresh one; this is not a retry.
                    refreshed = true
                    cachedToken = null
                    cachedToken = fetchToken(true)
                    continue
                }
                retryAfter = parseRetryAfter(res.header("Retry-After"), options.clock())
                val err = TimbereyeApiException.fromResponse(res.status, res.text, res.header("Request-Id"), retryAfter)
                if (!shouldRetryStatus(res.status, err.code)) throw err
                failure = err
            } catch (e: IOException) {
                failure = TimbereyeApiException.Connection("Could not reach the Timbereye API: ${e.message}", e)
            }
            if (attempt >= options.retry.maxRetries) throw failure
            val wait = retryAfter?.let { minOf(it, options.retry.maxRetryAfterMillis) } ?: options.retry.backoffMillis(attempt, options.random)
            options.sleeper.sleep(wait)
            attempt++
        }
    }

    private fun fetchToken(forceRefresh: Boolean): String {
        val t = try {
            tokenProvider.token(forceRefresh)
        } catch (e: Exception) {
            throw TimbereyeApiException.TokenUnavailable("The token provider failed: ${e.message}", e)
        }
        if (t.isBlank()) throw TimbereyeApiException.TokenUnavailable("The token provider returned an empty token", null)
        return t
    }

    private fun <T> parse(op: String, res: HttpResponse, f: (Map<String, Any?>) -> T): T {
        val tree = try {
            Json.parse(res.text)
        } catch (e: Json.ParseException) {
            throw TimbereyeApiException.BadResponse("$op: response was not valid JSON", res.status, res.header("Request-Id"))
        }
        @Suppress("UNCHECKED_CAST")
        val m = tree as? Map<String, Any?> ?: throw TimbereyeApiException.BadResponse("$op: response was not a JSON object", res.status, res.header("Request-Id"))
        try {
            return f(m)
        } catch (e: ClassCastException) {
            throw TimbereyeApiException.BadResponse("$op: unexpected response shape", res.status, res.header("Request-Id"))
        } catch (e: IllegalStateException) {
            throw TimbereyeApiException.BadResponse("$op: ${e.message}", res.status, res.header("Request-Id"))
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private companion object {
        fun newKey(): String = UUID.randomUUID().toString()

        fun stringKeyed(m: Map<*, *>): Map<String, Any?> = m.entries.associate { it.key as String to it.value }

        @Suppress("UNCHECKED_CAST")
        fun obj(v: Any?): Map<String, Any?> = v as? Map<String, Any?> ?: error("expected object")

        @Suppress("UNCHECKED_CAST")
        fun list(m: Map<String, Any?>, k: String): List<Any?> = m[k] as? List<Any?> ?: error("missing $k")
        fun str(m: Map<String, Any?>, k: String): String = m[k] as? String ?: error("missing $k")
        fun optStr(m: Map<String, Any?>, k: String): String? = m[k] as? String
        fun optDate(m: Map<String, Any?>, k: String): Long? = (m[k] as? String)?.let(IsoDates::parse)

        fun <T> page(m: Map<String, Any?>, f: (Map<String, Any?>) -> T): Page<T> =
            Page(list(m, "data").map { f(obj(it)) }, m["has_more"] as? Boolean ?: false, m["next_cursor"] as? String)

        fun scan(m: Map<String, Any?>): ScanResponse = ScanResponse(
            str(m, "id"), optStr(m, "client_id"), str(m, "method"), optStr(m, "group_id"), str(m, "status"),
            (m["results"] as? Map<*, *>)?.let(::stringKeyed),
        )

        fun captureGroup(m: Map<String, Any?>): CaptureGroupResponse {
            val d = m["defaults"] as? Map<*, *>
            return CaptureGroupResponse(
                str(m, "id"), optStr(m, "kind"), optStr(m, "external_ref"), optStr(m, "name"),
                d?.let { GroupDefaults(it["species"] as? String, (it["length_m"] as? Number)?.toDouble(), it["grade"] as? String, (it["diameter_class_m"] as? Number)?.toDouble()) },
                (m["version"] as? Number)?.toInt(),
                (m["weight"] as? Map<*, *>)?.let(::weight),
                optStr(m, "holds"),
                (m["origin"] as? Map<*, *>)?.let { o -> CaptureGroupOrigin(o["place_id"] as String, o["name"] as? String, o["source"] as? String ?: "assigned") },
            )
        }

        fun actor(v: Any?): ActorRef? = (v as? Map<*, *>)?.let { ActorRef(it["type"] as? String, it["id"] as? String, it["installation_id"] as? String) }

        fun weight(w: Map<*, *>): GroupWeightResponse {
            fun d(k: String): Double? = (w[k] as? Number)?.toDouble()
            val e = w["entered"] as? Map<*, *>
            return GroupWeightResponse(
                d("gross_kg"), d("tare_kg"), d("net_kg"),
                e?.let { GroupWeightResponse.Entered((it["gross"] as? Number)?.toDouble(), (it["tare"] as? Number)?.toDouble(), (it["net"] as? Number)?.toDouble(), it["unit"] as? String) },
                w["ticket_ref"] as? String, (w["weighed_at"] as? String)?.let(IsoDates::parse), w["ticket_image_id"] as? String,
                actor(w["entered_by"]), (w["entered_at"] as? String)?.let(IsoDates::parse),
            )
        }

        fun groupImage(m: Map<String, Any?>): GroupImageResponse = GroupImageResponse(
            str(m, "id"), optStr(m, "client_id"), optStr(m, "kind"), optStr(m, "caption"), actor(m["captured_by"]), optStr(m, "scan_id"), optStr(m, "status"),
            (m["width"] as? Number)?.toInt(), (m["height"] as? Number)?.toInt(), optStr(m, "content_type"), optDate(m, "captured_at"), optDate(m, "created_at"),
            optDate(m, "removed_at"), actor(m["removed_by"]), optStr(m, "download_url"),
        )

        /** A list of `[x, y]` points with at least [min] points, else null (a malformed outline is dropped, never an error). */
        fun points(v: Any?, min: Int): List<List<Double>>? {
            val l = (v as? List<*>)?.map { p -> (p as? List<*>)?.takeIf { it.size == 2 && it.all { c -> c is Number } }?.map { (it as Number).toDouble() } ?: return null } ?: return null
            return l.takeIf { it.size >= min }
        }

        /** Two segments of two points each, else null. */
        fun segments(v: Any?): List<List<List<Double>>>? {
            val l = (v as? List<*>)?.map { s -> points(s, 2)?.takeIf { it.size == 2 } ?: return null } ?: return null
            return l.takeIf { it.size == 2 }
        }

        fun item(m: Map<String, Any?>): ItemResponse = ItemResponse(str(m, "id"), optStr(m, "client_id"), optStr(m, "group_id"), optStr(m, "scan_id"), m["created"] as? Boolean ?: false)

        fun session(m: Map<String, Any?>): UploadSessionResponse {
            val up = m["upload"] as? Map<*, *>
            return UploadSessionResponse(image(obj(m["image"])), up?.get("session_uri") as? String, (up?.get("expires_at") as? String)?.let(IsoDates::parse))
        }

        fun image(m: Map<String, Any?>): ImageResponse = ImageResponse(
            str(m, "id"), optStr(m, "client_id"), str(m, "subject"), optStr(m, "scan_id"), str(m, "status"), optStr(m, "sha256"),
            (m["content_length"] as? Number)?.toLong(), optStr(m, "item_id"), optStr(m, "group_id"),
            (m["upload_session"] as? Map<*, *>)?.get("open") as? Boolean,
        )
    }
}
