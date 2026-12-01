// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.api.HttpRequest
import com.timbereye.api.HttpResponse
import com.timbereye.api.HttpTransport
import com.timbereye.json.IsoDates
import com.timbereye.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest

/** A crash of the whole process: an Error, so no `catch (Exception)` in the code under test can swallow it. */
class ProcessDeath(msg: String) : Error(msg)

private fun sha(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { String.format("%02x", it.toInt() and 0xFF) }

/**
 * A faithful in-memory Timbereye API for the capture-token operations, plus the resumable object
 * store, following the contract of the Timbereye sync protocol specification:
 *
 *  - idempotency keys: a response below 500 (4xx included) is stored and replayed for 24 h; the same
 *    key with another body is 409 `idempotency_key_reused`; [forgetIdempotency] ends the window;
 *  - `client_id` is the durable identity: posting a scan or an image again returns the existing one
 *    (a `pending_upload` image with a new upload session, an `uploaded` one with `upload: null`) when
 *    the identity fields match, else 409 `client_id_conflict`; items are identified by scan and
 *    `client_id` whatever the batch key; `GET /scans?client_id=` finds a scan;
 *  - submit is idempotent; `qr_count` ends at `refined`, `photo_count` at `estimated`;
 *  - `POST /images/{id}/session` opens a new session at byte 0; a refused `complete` deletes the object;
 *  - multipart carries the whole metadata and refuses a wrong `sha256` (409, nothing stored);
 *  - an item image needs its item; batches are capped at 100 and answer one entry per input in order.
 */
class FakeServer : HttpTransport {
    class Scan(val id: String, val clientId: String?, val method: String, val intent: String?, val groupId: String?, val body: Map<String, Any?>) {
        var status = "open"
        var submitApplied = 0
        var endedAt: String? = null
        val observations = LinkedHashSet<String>()
        var pollsUntilRefined = 1
    }

    class Item(val id: String, val scanId: String, val clientId: String, val body: Map<String, Any?>) {
        var measurements = 0
    }

    class Image(val id: String, val clientId: String?, val scanId: String?, val subject: String, val kind: String, val itemId: String?, val groupId: String?, val sha: String?, val length: Long?, val meta: Map<String, Any?>) {
        var status = "pending_upload"
        var viaMultipart = false
        var storedSha: String? = null
        var objectBytes: ByteArray? = null
    }

    private class Session(val imageId: String, var total: Long = -1, val committed: ByteArrayOutputStream = ByteArrayOutputStream(), var complete: Boolean = false)

    val scans = LinkedHashMap<String, Scan>()
    val items = LinkedHashMap<String, Item>()
    val images = LinkedHashMap<String, Image>()
    private val idempotency = HashMap<String, Triple<String, Int, String>>()
    private var next = 1
    val requests = ArrayList<HttpRequest>()
    var validToken = "good-1"
    var tokenRejections = 0

    /** Called before a request is applied; may return a response to inject a failure. */
    var inject: (HttpRequest, Int) -> HttpResponse? = { _, _ -> null }
    var online = true

    /** The server forgets its stored idempotent responses (the 24 h window passed). `client_id`s are kept. */
    fun forgetIdempotency() = idempotency.clear()

    private val sessions = HashMap<String, Session>()
    val sessionUris = ArrayList<String>()
    /** Where sessions live: another store host, a local-development `http://` endpoint, or a legacy `local://` name. */
    var uriPrefix = "https://store.example/up/"
    val expiredSessions = HashSet<String>()
    val storeBytesPut = ArrayList<Int>()
    /** The next n objects that finish uploading arrive with one byte flipped (what a corrupting hop would do). */
    var corruptNextObjects = 0
    /** The next n multipart parts that carry the file arrive corrupted, so the server's hash differs from `sha256`. */
    var corruptNextMultipart = 0

    fun nextId(prefix: String) = "${prefix}_${(next++).toString().padStart(4, '0')}"

    @Suppress("UNCHECKED_CAST")
    private fun json(status: Int, tree: Any?, headers: Map<String, String> = emptyMap()) =
        HttpResponse(status, mapOf("Request-Id" to "req_${requests.size}") + headers, Json.writeCompact(tree as Map<String, Any?>).toByteArray())

    private fun err(status: Int, code: String, message: String = code, param: String? = null) =
        json(status, mapOf("error" to mapOf("type" to "invalid_request_error", "code" to code, "message" to message, "param" to param, "request_id" to "req_${requests.size}", "doc_url" to null)))

    override fun execute(request: HttpRequest): HttpResponse {
        requests += request
        if (!online) throw IOException("offline")
        inject(request, requests.size)?.let { return it }
        val url = request.url
        if (!url.startsWith("https://api.example/v1")) return store(request)
        val auth = request.headers["Authorization"]
        if (auth != "Bearer $validToken") { tokenRejections++; return err(401, "invalid_api_key").let { HttpResponse(401, it.headers, it.body) } }
        val path = url.removePrefix("https://api.example/v1").substringBefore('?')
        val key = request.headers["Idempotency-Key"]
        if (request.method == "POST") {
            requireNotNull(key) { "POST $path without Idempotency-Key" }
            val fp = request.method + path + sha(canonical(request))
            val prior = idempotency[key]
            if (prior != null) {
                if (prior.first != fp) return err(409, "idempotency_key_reused")
                return HttpResponse(prior.second, mapOf("Idempotent-Replayed" to "true"), prior.third.toByteArray())
            }
            val r = route(request, path)
            if (r.status < 500) idempotency[key] = Triple(fp, r.status, r.text)
            return r
        }
        return route(request, path)
    }

    /** What the server compares for a repeated key: JSON as canonical JSON, multipart by its fields and the file's hash. */
    private fun canonical(r: HttpRequest): ByteArray {
        val body = r.body ?: return ByteArray(0)
        if (r.headers["Content-Type"]?.startsWith("multipart") == true) {
            val (fields, file) = parseMultipart(r)
            return (fields.toSortedMap().toString() + sha(file)).toByteArray()
        }
        return body
    }

    @Suppress("UNCHECKED_CAST")
    private fun bodyTree(r: HttpRequest): Map<String, Any?> = Json.parse(String(r.body ?: ByteArray(0))) as Map<String, Any?>

    private fun scanJson(s: Scan) = mapOf(
        "id" to s.id, "object" to "scan", "client_id" to s.clientId, "method" to s.method, "group_id" to s.groupId, "status" to s.status,
        "results" to if (s.method == "qr_count") mapOf("matched" to s.observations.size.toLong()) else null,
    )

    private fun imageJson(i: Image) = mapOf(
        "id" to i.id, "object" to "image", "client_id" to i.clientId, "scan_id" to i.scanId, "subject" to i.subject, "status" to i.status,
        "sha256" to if (i.status == "uploaded") i.storedSha else i.sha, "content_length" to i.length, "item_id" to i.itemId, "group_id" to i.groupId,
        "upload_session" to mapOf("open" to (i.status != "uploaded" && sessions.any { it.value.imageId == i.id && it.key !in expiredSessions }), "expires_at" to null),
    )

    private fun newSession(img: Image): HttpResponse {
        if (img.status == "uploaded") return json(200, mapOf("object" to "upload_session", "image" to imageJson(img), "upload" to null))
        val uri = "$uriPrefix${img.id}/${sessionUris.count { it.contains(img.id) } + 1}"
        sessionUris += uri
        sessions[uri] = Session(img.id)
        return json(200, mapOf("object" to "upload_session", "image" to imageJson(img), "upload" to mapOf("session_uri" to uri, "expires_at" to IsoDates.format(2_000_000_000_000L))))
    }

    @Suppress("UNCHECKED_CAST")
    private fun route(r: HttpRequest, path: String): HttpResponse {
        val seg = path.trim('/').split('/')
        when {
            r.method == "POST" && path == "/scans" -> {
                val b = bodyTree(r)
                val cid = b["client_id"] as String?
                val method = b["method"] as String
                scans.values.firstOrNull { cid != null && it.clientId == cid }?.let {
                    // The identity fields decide; anything else may differ.
                    return if (it.method == method && it.intent == b["intent"] && it.groupId == b["group_id"]) json(200, scanJson(it)) else err(409, "client_id_conflict")
                }
                if ((method == "qr_count" || method == "photo_count") && b["group_id"] == null) return err(400, "parameter_invalid", param = "group_id")
                val s = Scan(nextId("scn"), cid, method, b["intent"] as String?, b["group_id"] as String?, b)
                scans[s.id] = s
                return json(200, scanJson(s))
            }
            r.method == "GET" && path == "/scans" -> {
                val cid = Regex("client_id=([^&]+)").find(r.url)?.groupValues?.get(1)
                val data = scans.values.filter { it.clientId == cid }.map { scanJson(it) }
                return json(200, mapOf("object" to "list", "data" to data, "has_more" to false, "next_cursor" to null))
            }
            r.method == "GET" && seg.size == 2 && seg[0] == "scans" -> {
                val s = scans[seg[1]] ?: return err(404, "resource_missing")
                if (s.status == "processing" && s.method.endsWith("_scale")) { if (--s.pollsUntilRefined <= 0) s.status = "refined" }
                return json(200, scanJson(s))
            }
            r.method == "POST" && seg.size == 3 && seg[0] == "scans" && seg[2] == "items" -> {
                val s = scans[seg[1]] ?: return err(404, "resource_missing")
                if (!s.method.endsWith("_scale")) return err(409, "state_conflict")
                val list = bodyTree(r)["items"] as List<Map<String, Any?>>
                if (list.size > 100) return err(400, "limit_exceeded")
                val out = list.map { b ->
                    require(b["measurement"] != null) { "scanned item without measurement" }
                    require((b["measurement"] as Map<String, Any?>)["provenance"] == null) { "provenance must not be sent" }
                    val existing = items.values.firstOrNull { it.scanId == s.id && it.clientId == b["client_id"] }
                    // Identified by scan and client_id, not by the batch's key: a repeat stores nothing twice.
                    val it = existing ?: Item(nextId("itm"), s.id, b["client_id"] as String, b).also { n -> items[n.id] = n; n.measurements = 1 }
                    mapOf("id" to it.id, "object" to "item", "client_id" to it.clientId, "group_id" to s.groupId, "scan_id" to s.id, "created" to (existing == null))
                }
                return json(200, mapOf("object" to "list", "data" to out, "has_more" to false, "next_cursor" to null))
            }
            r.method == "POST" && seg.size == 3 && seg[0] == "scans" && seg[2] == "observations" -> {
                val s = scans[seg[1]] ?: return err(404, "resource_missing")
                if (s.status != "open") return err(409, "state_conflict")
                val list = bodyTree(r)["observations"] as List<Map<String, Any?>>
                if (list.size > 500) return err(400, "limit_exceeded")
                list.forEach { s.observations += it["payload"] as String }
                return json(200, scanJson(s))
            }
            r.method == "POST" && seg.size == 3 && seg[0] == "scans" && seg[2] == "submit" -> {
                val s = scans[seg[1]] ?: return err(404, "resource_missing")
                if (s.status != "open") return json(200, scanJson(s))   // idempotent: returned as it is
                s.submitApplied++
                s.endedAt = bodyTree(r)["ended_at"] as String?
                s.status = when { s.method.endsWith("_scale") -> "processing"; s.method == "qr_count" -> "refined"; else -> "estimated" }
                return json(200, scanJson(s))
            }
            r.method == "POST" && seg.size == 3 && seg[0] == "scans" && seg[2] == "images" -> {
                val s = scans[seg[1]] ?: return err(404, "resource_missing")
                val (fields, file0) = parseMultipart(r)
                val file = if (corruptNextMultipart > 0) { corruptNextMultipart--; file0.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() } } else file0
                val cid = fields["client_id"]
                val subject = fields.getValue("subject")
                val itemId = fields["item_id"]
                if (subject == "item" && items[itemId] == null) return err(404, "resource_missing", param = "item_id")
                if (subject == "group" && s.groupId == null) return err(409, "state_conflict")
                images.values.firstOrNull { cid != null && it.clientId == cid }?.let {
                    return if (it.subject == subject && it.kind == fields["kind"] && it.scanId == s.id && it.itemId == itemId && it.sha == fields["sha256"]) json(200, imageJson(it)) else err(409, "client_id_conflict")
                }
                if (fields["sha256"] != null && fields["sha256"] != sha(file)) return err(409, "upload_hash_mismatch")
                val img = Image(nextId("img"), cid, s.id, subject, fields.getValue("kind"), itemId, s.groupId.takeIf { subject == "group" }, fields["sha256"], file.size.toLong(), fields)
                img.status = "uploaded"; img.storedSha = sha(file); img.viaMultipart = true
                images[img.id] = img
                return json(200, imageJson(img))
            }
            r.method == "POST" && path == "/images" -> {
                val b = bodyTree(r)
                val cid = b["client_id"] as String?
                val subject = b["subject"] as String
                images.values.firstOrNull { cid != null && it.clientId == cid }?.let {
                    val same = it.subject == subject && it.kind == b["kind"] && it.scanId == b["scan_id"] && it.itemId == b["item_id"] && it.sha == b["sha256"] && it.length == (b["content_length"] as Number).toLong()
                    return if (same) newSession(it) else err(409, "client_id_conflict")
                }
                if (subject == "item" && items[b["item_id"]] == null) return err(404, "resource_missing", param = "item_id")
                val img = Image(nextId("img"), cid, b["scan_id"] as String?, subject, b["kind"] as String, b["item_id"] as String?, b["group_id"] as String?, b["sha256"] as String, (b["content_length"] as Number).toLong(), b)
                images[img.id] = img
                return newSession(img)
            }
            r.method == "POST" && seg.size == 3 && seg[0] == "images" && seg[2] == "session" -> {
                val img = images[seg[1]] ?: return err(404, "resource_missing")
                if (img.status == "uploaded") return err(409, "state_conflict")
                return newSession(img)
            }
            r.method == "POST" && seg.size == 3 && seg[0] == "images" && seg[2] == "complete" -> {
                val img = images[seg[1]] ?: return err(404, "resource_missing")
                if (img.status == "uploaded") return json(200, imageJson(img))
                val bytes = img.objectBytes ?: return err(409, "upload_incomplete")
                if (img.sha != null && img.sha != sha(bytes)) { img.objectBytes = null; return err(409, "upload_hash_mismatch") }
                img.status = "uploaded"; img.storedSha = sha(bytes)
                return json(200, imageJson(img))
            }
            r.method == "GET" && seg.size == 2 && seg[0] == "images" -> return json(200, imageJson(images[seg[1]] ?: return err(404, "resource_missing")))
        }
        return err(404, "resource_missing", "no route ${r.method} $path")
    }

    private fun parseMultipart(r: HttpRequest): Pair<Map<String, String>, ByteArray> {
        val boundary = r.headers["Content-Type"]!!.substringAfter("boundary=")
        val text = String(r.body!!, Charsets.ISO_8859_1)
        val fields = LinkedHashMap<String, String>()
        var file = ByteArray(0)
        for (part in text.split("--$boundary").drop(1).dropLast(1)) {
            val head = part.substringBefore("\r\n\r\n")
            val body = part.substringAfter("\r\n\r\n").removeSuffix("\r\n")
            val name = Regex("name=\"([^\"]+)\"").find(head)!!.groupValues[1]
            if (name == "file") file = body.toByteArray(Charsets.ISO_8859_1) else fields[name] = body
        }
        return fields to file
    }

    private fun store(r: HttpRequest): HttpResponse {
        require(r.method == "PUT")
        require("Authorization" !in r.headers) { "credentials sent to the object store" }
        if (r.url in expiredSessions) return HttpResponse(404)
        val o = sessions[r.url] ?: return HttpResponse(404)
        val img = images.getValue(o.imageId)
        // A hosted object cannot be created twice: once the object exists, another session's PUTs get 412.
        if (img.objectBytes != null) return HttpResponse(412)
        val m = Regex("""bytes (\*|(\d+)-(\d+))/(\d+)""").matchEntire(r.headers["Content-Range"]!!)!!
        o.total = m.groupValues[4].toLong()
        if (m.groupValues[1] != "*") {
            if (m.groupValues[2].toLong() != o.committed.size().toLong()) return HttpResponse(400)
            o.committed.write(r.body!!)
            storeBytesPut += r.body!!.size
            if (o.committed.size().toLong() == o.total) {
                o.complete = true
                var bytes = o.committed.toByteArray()
                if (corruptNextObjects > 0) { corruptNextObjects--; bytes = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() } }
                img.objectBytes = bytes
            }
        }
        return when {
            o.complete -> HttpResponse(200)
            o.committed.size() == 0 -> HttpResponse(308)
            else -> HttpResponse(308, mapOf("Range" to "bytes=0-${o.committed.size() - 1}"))
        }
    }

    /** Invariants every run must satisfy, however many crashes there were. */
    fun assertNoDuplicates() {
        check(items.values.map { it.scanId to it.clientId }.toSet().size == items.size) { "duplicate item client ids" }
        check(items.values.all { it.measurements == 1 }) { "an item has more than one device estimate" }
        check(images.values.mapNotNull { it.clientId }.toSet().size == images.values.count { it.clientId != null }) { "duplicate image client ids" }
        check(scans.values.mapNotNull { it.clientId }.toSet().size == scans.values.count { it.clientId != null }) { "duplicate scan client ids" }
        check(scans.values.all { it.submitApplied <= 1 }) { "a scan was submitted twice" }
    }
}

/** Dies (throws [ProcessDeath]) at the n-th request, either before the server sees it or after it has applied it. */
class CrashingTransport(private val inner: HttpTransport, private val crashAt: Int, private val afterApply: Boolean) : HttpTransport {
    var count = 0
    var crashed = false

    override fun execute(request: HttpRequest): HttpResponse {
        count++
        if (count == crashAt && !afterApply) { crashed = true; throw ProcessDeath("before request $count ${request.method} ${request.url}") }
        val r = inner.execute(request)
        if (count == crashAt && afterApply) { crashed = true; throw ProcessDeath("after request $count ${request.method} ${request.url}") }
        return r
    }
}
