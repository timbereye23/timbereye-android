// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.api.HttpResponse
import com.timbereye.capture.ItemAttributes
import com.timbereye.json.Json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The points of the Timbereye sync protocol specification that need their own proof: the key vector, re-upload, recovery by client_id, request content. */
class SyncProtocolTest {
    private val w = SyncWorld()
    private val server = FakeServer()

    @AfterTest fun tearDown() { w.cleanup() }

    private fun postKeys() = server.requests.filter { it.method == "POST" }.map { it.headers["Idempotency-Key"]!! }

    private fun errorResponse(status: Int, code: String) =
        HttpResponse(status, emptyMap(), """{"error":{"type":"x","code":"$code","message":"m $code","param":null,"request_id":"req_x","doc_url":null}}""".toByteArray())

    @Suppress("UNCHECKED_CAST")
    private fun jsonBodies(suffix: String) = server.requests.filter { it.method == "POST" && it.url.endsWith(suffix) && it.headers["Content-Type"] == "application/json" }
        .map { Json.parse(String(it.body!!)) as Map<String, Any?> }

    // ---- section 15.2 ----

    @Test
    fun theProtocolTestVectorIsReproducedByteForByte() {
        val cid = "11111111-1111-4111-8111-111111111111"
        val img = "22222222-2222-4222-8222-222222222222"
        assertEquals("$cid:scan", SyncKeys.createScan(cid, 0))
        assertEquals("$cid:batch:0", SyncKeys.itemBatch(cid, 0, 0))
        assertEquals("$cid:batch:2:e1", SyncKeys.itemBatch(cid, 2, 1))
        assertEquals("$cid:observations:1", SyncKeys.observationBatch(cid, 1, 0))
        assertEquals("$cid:image:$img", SyncKeys.imageMultipart(cid, img, 1, 0))
        assertEquals("$cid:session:$img", SyncKeys.imageSession(cid, img, 1, 0))
        assertEquals("$cid:session:$img:g2", SyncKeys.imageSession(cid, img, 2, 0))
        assertEquals("$cid:complete:$img", SyncKeys.imageComplete(cid, img, 1, 0))
        assertEquals("$cid:complete:$img:g3:e1", SyncKeys.imageComplete(cid, img, 3, 1))
        assertEquals("$cid:submit:e1", SyncKeys.submit(cid, 1))
        // Literal strings from the document, so a change of either side is caught.
        assertEquals("11111111-1111-4111-8111-111111111111:complete:22222222-2222-4222-8222-222222222222:g3:e1", SyncKeys.imageComplete(cid, img, 3, 1))
        assertEquals("11111111-1111-4111-8111-111111111111:session:22222222-2222-4222-8222-222222222222:g2", SyncKeys.imageSession(cid, img, 2, 0))
        // Order of suffixes: generation, then epoch; epoch applies to every key.
        assertEquals("$cid:image:$img:g2:e4", SyncKeys.imageMultipart(cid, img, 2, 4))
        assertEquals("$cid:scan:e2", SyncKeys.createScan(cid, 2))
        assertEquals("$cid:observations:0:e1", SyncKeys.observationBatch(cid, 0, 1))
    }

    // ---- re-upload: generation ----

    @Test
    fun aRefusedCompletionRestartsAtGenerationTwoWithNewKeysAndRequestsASessionFromTheImage() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 0)
        server.corruptNextObjects = 1
        w.engine(j, server).syncPending()
        val frame = j.manifest(id).images.first { it.kind == ImageKind.FRAME }
        assertEquals(2, frame.upload.generation)
        assertEquals(UploadStatus.CONFIRMED, frame.upload.status)
        val keys = postKeys()
        assertTrue(SyncKeys.imageSession(id, frame.clientId, 1) in keys && SyncKeys.imageSession(id, frame.clientId, 2) in keys)
        assertTrue(SyncKeys.imageComplete(id, frame.clientId, 1) in keys && SyncKeys.imageComplete(id, frame.clientId, 2) in keys)
        assertEquals(1, server.requests.count { it.method == "POST" && it.url.endsWith("/images") && String(it.body!!).contains(frame.clientId) }, "only the first session is POST /images")
        assertEquals(1, server.images.values.count { i -> i.clientId == frame.clientId })
        assertEquals(frame.sha256, server.images.getValue(frame.upload.serverId!!).storedSha)
    }

    @Test
    fun aMultipartHashMismatchIsAReUploadNotAPermanentFailure() {
        val j = w.journal()
        val id = w.qrCountScan(j, tags = 1)
        server.corruptNextMultipart = 1
        w.engine(j, server).syncPending()
        val img = j.manifest(id).images.single()
        assertEquals(2, img.upload.generation)
        assertEquals(UploadStatus.CONFIRMED, img.upload.status)
        val keys = postKeys()
        assertTrue(SyncKeys.imageMultipart(id, img.clientId, 1) in keys && SyncKeys.imageMultipart(id, img.clientId, 2) in keys)
        assertTrue(j.manifest(id).sync.failure == null)
    }

    @Test
    fun aReUploadIsBoundedAtThreeThenPermanentUploadVerificationFailed() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 0)
        server.corruptNextObjects = 100
        val r = assertIs<ScanSyncResult.PermanentlyFailed>(w.engine(j, server).syncPending().results.single())
        assertEquals("upload_verification_failed", r.failure.code)
        assertEquals("permanent", r.failure.kind)
        assertEquals("complete", r.failure.step)
        val frame = j.manifest(id).images.first { it.kind == ImageKind.FRAME }
        assertEquals(4, frame.upload.generation, "three re-uploads")
        assertEquals(4, postKeys().count { it.contains(":complete:${frame.clientId}") }, "four completions were refused")
        assertEquals(ScanState.CAPTURED, j.manifest(id).state)
    }

    @Test
    fun theGenerationIsPersistedSoARestartNeverReplaysAStaleRefusal() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 0)
        server.corruptNextObjects = 1
        // Die right after the manifest write that records generation 2.
        j.afterCommit = { if (j.manifest(id).images.any { it.upload.generation == 2 }) throw ProcessDeath("after generation bump") }
        try { w.engine(j, server).syncPending(); error("no crash") } catch (_: ProcessDeath) {}
        val before = server.requests.size
        val j2 = w.journal()
        assertEquals(2, j2.manifest(id).images.first { it.kind == ImageKind.FRAME }.upload.generation)
        w.engine(j2, server).syncPending()
        assertEquals(ScanState.SYNCED, j2.manifest(id).state)
        val frame = j2.manifest(id).images.first { it.kind == ImageKind.FRAME }
        val after = server.requests.drop(before).filter { it.method == "POST" }.map { it.headers["Idempotency-Key"]!! }
        assertTrue(after.none { it == SyncKeys.imageComplete(id, frame.clientId, 1) || it == SyncKeys.imageSession(id, frame.clientId, 1) }, "no generation-1 key after the restart: $after")
        assertTrue(SyncKeys.imageComplete(id, frame.clientId, 2) in after)
    }

    @Test
    fun aSessionUriThatIsNotHttpIsPermanent() {
        val j = w.journal()
        w.qrScaleScan(j, items = 0)
        server.uriPrefix = "local://"
        val r = assertIs<ScanSyncResult.PermanentlyFailed>(w.engine(j, server).syncPending().results.single())
        assertEquals("session_uri_unsupported", r.failure.code)
        assertEquals("session", r.failure.step)
    }

    @Test
    fun aLocalDevelopmentHttpSessionWorksLikeAnyOther() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 0)
        server.uriPrefix = "http://127.0.0.1:8080/v1/_local_uploads/"
        assertIs<ScanSyncResult.Synced>(w.engine(j, server).syncPending().results.single())
        assertTrue(server.sessionUris.all { it.startsWith("http://127.0.0.1:8080/v1/_local_uploads/") })
        assertEquals(ScanState.SYNCED, j.manifest(id).state)
    }

    // ---- recovery by client_id ----

    @Test
    fun aLostScanCreateIsRecoveredByClientIdAfterTheIdempotencyWindow() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        try { w.engine(j, CrashingTransport(server, 1, true)).syncPending(); error("no crash") } catch (_: ProcessDeath) {}
        assertEquals(1, server.scans.size)
        server.forgetIdempotency()
        val j2 = w.journal()
        assertNull(j2.manifest(id).sync.serverScanId, "the response was lost")
        w.engine(j2, server).syncPending()
        assertEquals(1, server.scans.size, "the same client_id returns the existing scan")
        assertEquals(server.scans.keys.single(), j2.manifest(id).sync.serverScanId)
        assertEquals(ScanState.SYNCED, j2.manifest(id).state)
        server.assertNoDuplicates()
    }

    @Test
    fun aLostSessionCreateIsRecoveredByClientIdAfterTheIdempotencyWindow() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 0)
        // Die after the server created the frame's image and session (the 4th POST: scan, multipart load_face, then POST /images... find it).
        var n = 0
        val trap = object : com.timbereye.api.HttpTransport {
            override fun execute(request: com.timbereye.api.HttpRequest): HttpResponse {
                val r = server.execute(request)
                if (request.method == "POST" && request.url.endsWith("/images")) throw ProcessDeath("after POST /images ${++n}")
                return r
            }
        }
        try { w.engine(j, trap).syncPending(); error("no crash") } catch (_: ProcessDeath) {}
        server.forgetIdempotency()
        val frame = j.manifest(id).images.first { it.kind == ImageKind.FRAME }
        assertEquals(1, server.images.values.count { it.clientId == frame.clientId })
        val j2 = w.journal()
        assertNull(j2.manifest(id).images.first { it.kind == ImageKind.FRAME }.upload.serverId)
        w.engine(j2, server).syncPending()
        assertEquals(1, server.images.values.count { it.clientId == frame.clientId }, "re-posting the same client_id returns the existing image")
        assertEquals(ScanState.SYNCED, j2.manifest(id).state)
        server.assertNoDuplicates()
    }

    @Test
    fun anAlreadyUploadedImageComesBackWithoutASessionAndIsConfirmed() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 0)
        // Die after complete applied (the image is uploaded on the server), then the window passes.
        var completes = 0
        val trap = object : com.timbereye.api.HttpTransport {
            override fun execute(request: com.timbereye.api.HttpRequest): HttpResponse {
                val r = server.execute(request)
                if (request.url.endsWith("/complete") && ++completes == 1) throw ProcessDeath("after complete")
                return r
            }
        }
        try { w.engine(j, trap).syncPending(); error("no crash") } catch (_: ProcessDeath) {}
        server.forgetIdempotency()
        val j2 = w.journal()
        w.engine(j2, server).syncPending()
        assertTrue(j2.manifest(id).images.all { it.upload.status == UploadStatus.CONFIRMED })
        assertEquals(ScanState.SYNCED, j2.manifest(id).state)
        server.assertNoDuplicates()
    }

    @Test
    fun aClientIdConflictIsPermanent() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        server.scans["scn_other"] = FakeServer.Scan("scn_other", id, "qr_count", "verify", "grp_x", emptyMap())
        val r = assertIs<ScanSyncResult.PermanentlyFailed>(w.engine(j, server).syncPending().results.single())
        assertEquals("client_id_conflict", r.failure.code)
        assertEquals(409, r.failure.status)
        assertEquals("scan", r.failure.step)
    }

    // ---- request content ----

    @Test
    fun theRequestsCarryTheEvidenceTheAppVersionEndedAtSightingsAndNoProvenance() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 2, withImages = false)
        w.qrCountScan(j, tags = 2)
        w.engine(j, server).syncPending()
        val create = jsonBodies("/scans").first { it["method"] == "qr_scale" }
        assertEquals("1.4.2", create["app_version"])
        assertEquals(id, create["client_id"])
        val items = jsonBodies("/items").single()["items"] as List<Map<String, Any?>>
        for (item in items) {
            val m = item["measurement"] as Map<String, Any?>
            assertNull(m["provenance"])
            assertEquals(4, (m["tag_corners"] as List<*>).size)
            assertEquals(2, (m["diameter_lines"] as List<*>).size)
            assertNotNull(m["measured_rect"])
            assertEquals(mapOf("value_m" to 11.8, "source" to "group_default"), item["length"], "equal to the scan's group length")
        }
        val submit = server.requests.filter { it.url.endsWith("/submit") }.map { Json.parse(String(it.body!!)) as Map<*, *> }
        assertTrue(submit.all { it["ended_at"] is String })
        assertEquals(j.manifest(id).scan.endedAtMillis, com.timbereye.json.IsoDates.parse(submit[0]["ended_at"] as String))
        val obs = (jsonBodies("/observations").single()["observations"] as List<Map<String, Any?>>)
        assertTrue(obs.all { (it["sightings"] as Long) >= 1 })
    }

    @Test
    fun lengthSourceIsOperatorWhenTheValueIsNotTheGroupSpecs() {
        val j = w.journal()
        val scan = j.createScan(ScanDraft(ScanMethod.QR_SCALE, groupId = "grp_1", attributes = ItemAttributes("PINE", 11.8, null)))
        j.addItem(scan.clientId, ItemDraft.of(w.estimate("TE-1"), ItemAttributes("PINE", 12.4, null)))
        j.addItem(scan.clientId, ItemDraft.of(w.estimate("TE-2"), ItemAttributes("PINE", null, null)))
        j.endScan(scan.clientId)
        w.engine(j, server).syncPending()
        val items = jsonBodies("/items").single()["items"] as List<Map<String, Any?>>
        assertEquals("operator", (items[0]["length"] as Map<*, *>)["source"])
        assertNull(items[1]["length"])
    }

    @Test
    fun photoCountDetectionsAreSentOnBothUploadPaths() {
        for (big in listOf(true, false)) {
            val world = SyncWorld(); val srv = FakeServer()
            try {
                val j = world.journal()
                world.photoCountScan(j, bigFrame = big)
                world.engine(j, srv).syncPending()
                val text = if (big) srv.requests.first { it.url.endsWith("/images") && it.headers["Content-Type"] == "application/json" }.let { String(it.body!!) }
                else srv.requests.first { it.url.endsWith("/images") && it.headers["Content-Type"]!!.startsWith("multipart") }.let { String(it.body!!, Charsets.ISO_8859_1) }
                assertTrue("detections" in text, "big=$big")
                assertTrue("\"confidence\":0.9" in text && "\"item_id\":null" in text, "big=$big: $text")
                assertEquals(ScanState.SYNCED, j.manifest(j.scans().single().clientId).state)
            } finally { world.cleanup() }
        }
    }

    @Test
    fun aBatchResponseWithTheWrongEntryCountIsATransientFailure() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 2, withImages = false)
        server.inject = { r, _ -> if (r.url.endsWith("/items")) HttpResponse(200, emptyMap(), """{"object":"list","data":[],"has_more":false,"next_cursor":null}""".toByteArray()) else null }
        val r = assertIs<ScanSyncResult.Failed>(w.engine(j, server).syncPending().results.single())
        assertEquals("batch", j.manifest(id).sync.lastError!!.substringBefore(':'))
        assertTrue(j.manifest(id).sync.itemsPosted.isEmpty())
        assertNotNull(r.retryAtMillis)
    }

    @Test
    fun aSuccessEndsTheFailureStreakAndRetryResetsIt() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        var failing = true
        server.inject = { r, _ -> if (failing && r.url.endsWith("/submit")) errorResponse(503, "service_unavailable") else null }
        val engine = w.engine(j, server, retry = com.timbereye.api.RetryPolicy(maxRetries = 0))
        engine.syncPending()
        assertEquals(1, j.manifest(id).sync.consecutiveFailures)
        failing = false
        w.clock.advance(3600)
        engine.syncPending()
        assertEquals(0, j.manifest(id).sync.consecutiveFailures)
        assertEquals(ScanState.SYNCED, j.manifest(id).state)
    }

    @Test
    fun theFirstPollIsDueExactlySixtySecondsAfterSubmit() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        w.engine(j, server).syncPending()
        val s = j.manifest(id).sync
        assertEquals(s.submittedAtMillis!! + 60_000, s.nextPollAtMillis)
        assertNull(s.nextAttemptAtMillis)
    }

    @Test
    fun authenticationDoesNotTouchConsecutiveFailures() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        server.inject = { _, _ -> errorResponse(503, "service_unavailable") }
        val engine = w.engine(j, server, retry = com.timbereye.api.RetryPolicy(maxRetries = 0))
        engine.syncPending()
        server.inject = { _, _ -> null }
        w.clock.advance(3600)
        w.mint = { w.token }
        server.validToken = "revoked"
        engine.syncPending()
        assertEquals(1, j.manifest(id).sync.consecutiveFailures)
        assertFalse(j.manifest(id).sync.failure != null)
    }
}
