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
import com.timbereye.api.MeasurementBody
import com.timbereye.api.ScanItemBody
import com.timbereye.capture.ItemAttributes
import com.timbereye.json.Json
import java.io.File
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncEngineTest {
    private val w = SyncWorld()
    private val server = FakeServer()

    @AfterTest fun tearDown() { w.cleanup() }

    private fun postKeys() = server.requests.filter { it.method == "POST" }.map { it.headers["Idempotency-Key"]!! }

    private fun errorResponse(status: Int, code: String, headers: Map<String, String> = emptyMap()) =
        HttpResponse(status, headers, """{"error":{"type":"x","code":"$code","message":"m $code","param":null,"request_id":"req_x","doc_url":null}}""".toByteArray())

    // ---- the happy path ----

    @Test
    fun syncsAQrScaleScanEndToEndAndRefines() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        val events = ArrayList<SyncEvent>()
        val engine = w.engine(j, server, listener = { events += it })

        val pass = engine.syncPending()
        server.scans.values.single().pollsUntilRefined = 2
        assertEquals(1, pass.results.size)
        assertIs<ScanSyncResult.Synced>(pass.results.single())
        assertNull(pass.stoppedEarly)
        assertTrue(pass.hasPendingWork, "a qr_scale scan still waits for refinement")

        val m = j.manifest(id)
        assertEquals(ScanState.SYNCED, m.state)
        assertEquals(1, server.scans.size)
        assertEquals(3, server.items.size)
        assertEquals(5, server.images.size)
        assertTrue(m.images.all { it.upload.status == UploadStatus.CONFIRMED && it.upload.serverId != null })
        assertEquals(3, m.sync.itemServerIds.size)
        assertEquals(m.items.map { it.clientId }, m.sync.itemsPosted)
        assertEquals(1, server.scans.values.single().submitApplied)
        assertEquals("processing", m.sync.serverStatus)
        assertEquals(m.scan.clientId, server.scans.values.single().clientId)
        // The session frame went in two chunks (512 KiB, then the rest), the 300 kB crop in one; nothing twice.
        assertEquals(listOf(524_288, 75_716, 300_004), server.storeBytesPut)
        server.assertNoDuplicates()

        // Group images before items, items before item images, submit last.
        val order = server.requests.filter { it.method == "POST" && it.url.startsWith("https://api.example") }.map { it.url.removePrefix("https://api.example/v1") }
        assertEquals("/scans", order.first())
        assertEquals("/scans/${server.scans.keys.single()}/submit", order.last())
        assertTrue(order.indexOf("/scans/${server.scans.keys.single()}/items") < order.indexOfLast { it == "/images" })

        // Events: honest state changes in order.
        val states = events.filterIsInstance<SyncEvent.StateChanged>().map { it.from to it.to }
        assertEquals(listOf(ScanState.CAPTURED to ScanState.SYNCING, ScanState.SYNCING to ScanState.SYNCED), states)
        assertTrue(events.any { it is SyncEvent.ImageProgress })

        // Nothing is due until the poll delay passes.
        val before = server.requests.size
        assertTrue(engine.syncPending().results.isEmpty())
        assertEquals(before, server.requests.size)

        // Refinement: first poll still processing, second refined.
        w.clock.advance(120)
        val polled = assertIs<ScanSyncResult.Polled>(engine.syncPending().results.single())
        assertEquals("processing", polled.serverStatus)
        w.clock.advance(3600)
        assertIs<ScanSyncResult.Refined>(engine.syncPending().results.single())
        assertEquals(ScanState.REFINED, j.manifest(id).state)
        val done = engine.syncPending()
        assertFalse(done.hasPendingWork)
        assertTrue(done.results.isEmpty())
    }

    @Test
    fun theKeysAreTheDocumentedOnes() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        w.engine(j, server).syncPending()
        val m = j.manifest(id)
        val keys = postKeys().toSet()
        assertTrue(SyncKeys.createScan(id) in keys)
        assertTrue(SyncKeys.itemBatch(id, 0) in keys)
        assertTrue(SyncKeys.submit(id) in keys)
        for (img in m.images) {
            val k = setOf(SyncKeys.imageMultipart(id, img.clientId), SyncKeys.imageSession(id, img.clientId))
            assertEquals(1, k.count { it in keys }, "image ${img.clientId} used exactly one upload key")
        }
        assertEquals("$id:scan", SyncKeys.createScan(id))
        assertEquals("$id:batch:2", SyncKeys.itemBatch(id, 2))
        assertEquals("$id:observations:1", SyncKeys.observationBatch(id, 1))
        assertEquals("$id:session:abc:g2:e3", SyncKeys.imageSession(id, "abc", 2, 3))
        assertEquals("$id:complete:abc:g2", SyncKeys.imageComplete(id, "abc", 2))
        assertTrue(keys.all { it.length <= 255 })
        assertEquals(postKeys().size, postKeys().toSet().size, "no key is reused for two different calls in a clean run")
    }

    @Test
    fun theUploadPathFollowsTheSizeAlone() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        w.engine(j, server).syncPending()
        val m = j.manifest(id)
        val session = m.images.filter { !server.images.getValue(it.upload.serverId!!).viaMultipart }
        // Only the 600 kB frame and the 300 kB crop are over 256 KiB; every other image, GPS and crop included, is one multipart request.
        assertEquals(setOf(ImageKind.FRAME, ImageKind.LOG_END), session.map { it.kind }.toSet())
        assertEquals(2, session.size)
        assertEquals(3, m.images.count { server.images.getValue(it.upload.serverId!!).viaMultipart })
    }

    @Test
    fun multipartCarriesTheWholeMetadata() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        w.engine(j, server).syncPending()
        val m = j.manifest(id)
        val frame = m.images.first { it.kind == ImageKind.FRAME }
        val crop = m.images.first { it.itemClientId == m.items[2].clientId }
        val req = server.requests.filter { it.url.endsWith("/images") && it.headers["Content-Type"]?.startsWith("multipart") == true }
            .map { String(it.body!!, Charsets.ISO_8859_1) }.first { "name=\"client_id\"\r\n\r\n${crop.clientId}" in it }
        for (part in listOf("subject", "kind", "captured_at", "sha256", "width", "height", "location", "region", "source_image_id", "item_id")) {
            assertTrue("name=\"$part\"" in req, "missing part $part")
        }
        assertTrue("name=\"source_image_id\"\r\n\r\n${frame.upload.serverId}" in req)
        assertTrue("name=\"item_id\"\r\n\r\n${m.sync.itemServerIds[m.items[2].clientId]}" in req)
        assertTrue("name=\"sha256\"\r\n\r\n${crop.sha256}" in req)
        // The session crop's create request carries the same metadata.
        val sessionCrop = server.requests.filter { it.url.endsWith("/images") && it.headers["Content-Type"] == "application/json" }
            .map { Json.parse(String(it.body!!)) as Map<*, *> }.first { it["subject"] == "item" }
        assertEquals(frame.upload.serverId, sessionCrop["source_image_id"])
        assertNotNull(sessionCrop["region"]); assertNotNull(sessionCrop["location"]); assertEquals(600L, sessionCrop["width"])
    }

    @Test
    fun theThresholdIs256KiBExactly() {
        val j = w.journal()
        val scan = j.createScan(ScanDraft(ScanMethod.QR_COUNT, intent = com.timbereye.capture.QRCountIntent.VERIFY, groupId = "grp_1"))
        val small = j.addGroupImage(scan.clientId, ImageDraft(w.jpeg(262_144 - 4, 2), 10, 10, ImageKind.PILE))
        val big = j.addGroupImage(scan.clientId, ImageDraft(w.jpeg(262_144 - 3, 3), 10, 10, ImageKind.PILE))
        j.endScan(scan.clientId)
        w.engine(j, server).syncPending()
        val m = j.manifest(scan.clientId)
        assertEquals(262_144, m.images.first { it.clientId == small }.byteCount)
        assertTrue(server.images.getValue(m.images.first { it.clientId == small }.upload.serverId!!).viaMultipart)
        assertFalse(server.images.getValue(m.images.first { it.clientId == big }.upload.serverId!!).viaMultipart)
    }

    @Test
    fun theMappingFromTheJournalEqualsTheMappingFromTheEngineType() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        val m = j.manifest(id)
        val e = w.estimate("TE-0")
        val direct = ScanItemBody.from(m.items[0].clientId, e.tag, e.scale.tagSideMm, ItemAttributes("PINE_TAEDA", 11.8, "B"), 11.8, e)
        assertEquals(Json.writeCompact(direct.toTree()), Json.writeCompact(SyncMapping.item(m, m.items[0]).toTree()))
    }

    @Test
    fun batchesItemsBy100AndObservationsBy500WithStableKeys() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 250, withImages = false)
        val c = w.qrCountScan(j, tags = 600)
        w.engine(j, server).syncPending()
        val itemPosts = server.requests.filter { it.url.endsWith("/items") }
        assertEquals(3, itemPosts.size)
        assertEquals(listOf(100, 100, 50), itemPosts.map { ((Json.parse(String(it.body!!)) as Map<*, *>)["items"] as List<*>).size })
        assertEquals(listOf(SyncKeys.itemBatch(id, 0), SyncKeys.itemBatch(id, 1), SyncKeys.itemBatch(id, 2)), itemPosts.map { it.headers["Idempotency-Key"] })
        val obsPosts = server.requests.filter { it.url.endsWith("/observations") }
        assertEquals(listOf(500, 100), obsPosts.map { ((Json.parse(String(it.body!!)) as Map<*, *>)["observations"] as List<*>).size })
        assertEquals(listOf(SyncKeys.observationBatch(c, 0), SyncKeys.observationBatch(c, 1)), obsPosts.map { it.headers["Idempotency-Key"] })
        assertEquals(250, server.items.size)
        assertEquals(600, server.scans.values.first { it.method == "qr_count" }.observations.size)
        assertEquals(600, j.manifest(c).sync.observationsPosted)
        server.assertNoDuplicates()
    }

    @Test
    fun countScansPostNoItemsAndAreNeverPolled() {
        val j = w.journal()
        val c = w.qrCountScan(j)
        val p = w.photoCountScan(j)
        val engine = w.engine(j, server)
        engine.syncPending()
        assertEquals(ScanState.REFINED, j.manifest(c).state, "a qr_count scan ends at refined on submit")
        assertNotNull(j.manifest(c).sync.refinedAtMillis)
        assertEquals(ScanState.SYNCED, j.manifest(p).state)
        assertTrue(server.requests.none { it.url.endsWith("/items") })
        assertEquals("refined", j.manifest(c).sync.serverStatus)
        assertEquals("estimated", j.manifest(p).sync.serverStatus)
        w.clock.advance(3600)
        val before = server.requests.size
        val pass = engine.syncPending()
        assertEquals(before, server.requests.size)
        assertFalse(pass.hasPendingWork)
    }

    @Test
    fun itemsWithoutAMeasurementAreNotPostedAndTheirImagesAreSkipped() {
        val j = w.journal()
        val scan = j.createScan(ScanDraft(ScanMethod.QR_SCALE, groupId = "grp_1"))
        j.addItem(scan.clientId, ItemDraft(tag = null), ImageDraft(w.jpeg(100), 10, 10, ImageKind.LOG_END))
        j.addItem(scan.clientId, ItemDraft.of(w.estimate("TE-9"), ItemAttributes()))
        j.endScan(scan.clientId)
        val events = ArrayList<SyncEvent>()
        w.engine(j, server, listener = { events += it }).syncPending()
        assertEquals(1, server.items.size)
        assertEquals(1, events.filterIsInstance<SyncEvent.ImageSkipped>().size)
        assertEquals(ScanState.SYNCED, j.manifest(scan.clientId).state)
    }

    // ---- resuming ----

    @Test
    fun aKilledResumableUploadSendsOnlyTheMissingBytesAfterRestart() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        var puts = 0
        server.inject = { r, _ -> if (r.method == "PUT" && r.body!!.isNotEmpty() && ++puts == 2) throw ProcessDeath("killed mid-upload") else null }
        try { w.engine(j, server).syncPending(); error("no crash") } catch (_: ProcessDeath) {}
        server.inject = { _, _ -> null }
        val j2 = w.journal()
        assertEquals(listOf(id), j2.recovery.interruptedSyncs)
        w.engine(j2, server).syncPending()
        assertEquals(ScanState.SYNCED, j2.manifest(id).state)
        // Frame bytes: 524288, then the 75716-byte rest (jpeg 600000 + 4 header bytes), each exactly once; then the 300 kB crop.
        assertEquals(listOf(524_288, 75_716, 300_004), server.storeBytesPut)
        server.assertNoDuplicates()
    }

    @Test
    fun anExpiredSessionIsReplacedByAGenerationTwoSessionRequestedFromTheImage() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 0)
        // The first session is gone by the time the first byte is sent.
        server.inject = { r, _ ->
            if (r.method == "PUT" && r.url in server.sessionUris && r.url.endsWith("/1")) { server.expiredSessions += r.url }
            null
        }
        w.engine(j, server).syncPending()
        val m = j.manifest(id)
        assertEquals(ScanState.SYNCED, m.state)
        val frame = m.images.first { it.kind == ImageKind.FRAME }
        assertEquals(2, frame.upload.generation, "the generation is persisted")
        val serverId = frame.upload.serverId!!
        val keys = postKeys()
        assertTrue(SyncKeys.imageSession(id, frame.clientId, 2) in keys)
        assertTrue(server.requests.any { it.method == "POST" && it.url.endsWith("/images/$serverId/session") }, "a replacement session is POST /images/{id}/session")
        assertEquals(1, server.requests.count { it.method == "POST" && it.url.endsWith("/images") && String(it.body!!).contains(frame.clientId) }, "POST /images only once")
        assertTrue(SyncKeys.imageComplete(id, frame.clientId, 2) in keys)
        assertEquals(1, server.images.values.count { it.clientId == frame.clientId })
    }

    @Test
    fun anIncompleteUploadIsSentAgainAndCompletedWithANewKey() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 0)
        var injected = false
        server.inject = { r, _ ->
            if (!injected && r.method == "POST" && r.url.endsWith("/complete")) { injected = true; errorResponse(409, "upload_incomplete") } else null
        }
        w.engine(j, server).syncPending()
        assertEquals(ScanState.SYNCED, j.manifest(id).state)
        val img = j.manifest(id).images.first { it.kind == ImageKind.FRAME }
        val keys = postKeys()
        assertTrue(SyncKeys.imageComplete(id, img.clientId, 1) in keys)
        assertTrue(SyncKeys.imageComplete(id, img.clientId, 2) in keys, "a stored 409 would be replayed under the first key")
        assertEquals(2, j.manifest(id).images.first { it.clientId == img.clientId }.upload.generation)
        assertEquals(1, server.storeBytesPut.count { it == 524_288 }, "the store already held the object (412): no bytes were sent twice")
    }

    @Test
    fun aRepeatedSubmitAfterTheKeyExpiredReturnsTheScanAsItIs() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        // Die after the server applied the submit, then let the idempotency window pass.
        var submitSeen = false
        val trap = object : com.timbereye.api.HttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                val r = server.execute(request)
                if (request.url.endsWith("/submit") && !submitSeen) { submitSeen = true; throw ProcessDeath("after submit") }
                return r
            }
        }
        try { w.engine(j, trap).syncPending(); error("no crash") } catch (_: ProcessDeath) {}
        server.forgetIdempotency()
        val j2 = w.journal()
        w.engine(j2, server).syncPending()
        assertEquals(ScanState.SYNCED, j2.manifest(id).state)
        assertEquals(1, server.scans.values.single().submitApplied)
    }

    // ---- tokens ----

    @Test
    fun anExpiredTokenMidSyncIsRefreshedOnceAndTheSyncContinues() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        var n = 0
        server.inject = { _, _ -> if (++n == 4) server.validToken = "good-2"; null }
        val pass = w.engine(j, server).syncPending()
        assertIs<ScanSyncResult.Synced>(pass.results.single())
        assertEquals(1, server.tokenRejections)
        assertEquals(listOf(false, true), w.tokenAsks)
        assertEquals(0, j.manifest(id).sync.attempts - 1)
        assertNull(j.manifest(id).sync.failure)
    }

    @Test
    fun aTokenThatStaysRefusedStopsThePassWithoutBurningAttemptsOrFailingTheScan() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        val id2 = w.qrCountScan(j)
        w.mint = { w.token }
        server.validToken = "revoked"
        val engine = w.engine(j, server)
        val pass = engine.syncPending()
        assertEquals(StopReason.AUTH_REQUIRED, pass.stoppedEarly)
        assertEquals(1, pass.results.size, "the second scan is not even tried")
        val f = assertIs<ScanSyncResult.Failed>(pass.results.single())
        assertTrue(f.authRequired)
        assertNull(f.retryAtMillis)
        val m = j.manifest(id)
        assertEquals(ScanState.CAPTURED, m.state)
        assertEquals(0, m.sync.attempts)
        assertNull(m.sync.failure)
        assertTrue(pass.hasPendingWork)
        // The host now has a working token.
        server.validToken = "good-1"
        w.token = "good-1"
        assertTrue(engine.syncPending().results.all { it is ScanSyncResult.Synced })
        assertEquals(ScanState.REFINED, j.manifest(id2).state)
    }

    @Test
    fun aTokenProviderThatThrowsIsAnAuthProblemNotAScanProblem() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        w.mint = { throw IllegalStateException("signed out") }
        val pass = w.engine(j, server).syncPending()
        assertEquals(StopReason.AUTH_REQUIRED, pass.stoppedEarly)
        assertEquals(0, j.manifest(id).sync.attempts)
        assertTrue(server.requests.isEmpty())
    }

    // ---- backoff and failure ----

    @Test
    fun transientFailuresBackOffExponentiallyAndSurviveARestart() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        server.inject = { _, _ -> errorResponse(503, "service_unavailable") }
        var cur = j
        var engine = w.engine(j, server)
        val delays = ArrayList<Long>()
        for (attempt in 1..4) {
            val before = w.clock.now
            val r = assertIs<ScanSyncResult.Failed>(engine.syncPending().results.single())
            assertEquals(FailureKind.SERVER, r.kind)
            assertEquals(attempt, cur.manifest(id).sync.attempts)
            assertEquals(attempt, cur.manifest(id).sync.consecutiveFailures)
            delays += r.retryAtMillis!! - before
            // Not due yet: a pass does nothing.
            assertTrue(engine.syncPending().results.isEmpty())
            w.clock.now = r.retryAtMillis!!
            // A fresh process finds the persisted schedule.
            cur = w.journal().also { assertEquals(attempt, it.manifest(id).sync.attempts) }
            engine = w.engine(cur, server)
        }
        assertEquals(listOf(15_000L, 30_000L, 60_000L, 120_000L), delays, "15 s doubling, jitter pinned at the ceiling")
        assertEquals(ScanState.CAPTURED, cur.manifest(id).state)
        assertNotNull(cur.manifest(id).sync.lastError)
    }

    @Test
    fun jitterStaysBetweenHalfAndTheCeiling() {
        val j = w.journal()
        w.qrScaleScan(j, items = 1, withImages = false)
        server.inject = { _, _ -> errorResponse(503, "service_unavailable") }
        val r = assertIs<ScanSyncResult.Failed>(w.engine(j, server, random = { 0.0 }).syncPending().results.single())
        assertEquals(7_500L, r.retryAtMillis!! - w.clock.now)
    }

    @Test
    fun tooManyAttemptsStopsRetryingUntilRetryFailed() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        server.inject = { _, _ -> errorResponse(503, "service_unavailable") }
        val engine = w.engine(j, server, config = SyncConfig(maxConsecutiveFailures = 3))
        repeat(2) { engine.syncPending(); w.clock.advance(24 * 3600) }
        val last = assertIs<ScanSyncResult.PermanentlyFailed>(engine.syncPending().results.single())
        assertEquals("exhausted", last.failure.kind)
        assertEquals(3, j.manifest(id).sync.consecutiveFailures)
        w.clock.advance(24 * 3600)
        assertTrue(engine.syncPending().results.isEmpty(), "an exhausted scan is left alone")
        server.inject = { _, _ -> null }
        engine.retryFailed(id)
        assertEquals(0, j.manifest(id).sync.consecutiveFailures)
        assertEquals(0, j.manifest(id).sync.keyEpoch, "an exhausted failure keeps the epoch")
        assertIs<ScanSyncResult.Synced>(engine.syncPending().results.single())
        assertEquals(0, j.manifest(id).sync.consecutiveFailures)
    }

    @Test
    fun rateLimitingHonoursRetryAfterBeyondTheBackoff() {
        val j = w.journal()
        w.qrScaleScan(j, items = 1, withImages = false)
        server.inject = { _, _ -> errorResponse(429, "rate_limited", mapOf("Retry-After" to "3600")) }
        val pass = w.engine(j, server).syncPending()
        assertEquals(StopReason.RATE_LIMITED, pass.stoppedEarly)
        val r = assertIs<ScanSyncResult.Failed>(pass.results.single())
        assertEquals(FailureKind.RATE_LIMITED, r.kind)
        assertTrue(r.retryAtMillis!! - w.clock.now >= 60_000, "Retry-After (capped at 60 s by the client) beats the 30 s backoff")
    }

    @Test
    fun anUnreachableNetworkStopsThePassAndBacksOff() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        w.clock.advance(10)
        val id2 = w.qrCountScan(j)
        server.online = false
        val pass = w.engine(j, server).syncPending()
        assertEquals(StopReason.NETWORK_ERROR, pass.stoppedEarly)
        assertEquals(1, pass.results.size)
        assertEquals(ScanState.CAPTURED, j.manifest(id).state)
        assertEquals(ScanState.CAPTURED, j.manifest(id2).state)
        assertNotNull(j.manifest(id).sync.nextAttemptAtMillis)
    }

    @Test
    fun offlineByTheConnectivityInterfaceTouchesNothing() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        val pass = w.engine(j, server, connectivity = { false }).syncPending()
        assertEquals(StopReason.OFFLINE, pass.stoppedEarly)
        assertTrue(server.requests.isEmpty())
        assertEquals(0, j.manifest(id).sync.attempts)
        assertTrue(pass.hasPendingWork)
    }

    @Test
    fun permanentFailuresAreRecordedForTheHostAndNotRetried() {
        for ((status, code) in listOf(409 to "client_id_conflict", 422 to "assignment_required", 403 to "group_not_allowed", 404 to "resource_missing", 400 to "parameter_invalid", 413 to "payload_too_large", 501 to "not_implemented")) {
            val world = SyncWorld()
            try {
                val srv = FakeServer()
                val j = world.journal()
                val id = world.qrScaleScan(j, items = 1, withImages = false)
                srv.inject = { r, _ -> if (r.url.endsWith("/items")) errorResponse(status, code) else null }
                val engine = world.engine(j, srv)
                val r = assertIs<ScanSyncResult.PermanentlyFailed>(engine.syncPending().results.single(), "$status $code")
                assertEquals("permanent", r.failure.kind)
                assertEquals(status, r.failure.status)
                assertEquals(code, r.failure.code)
                assertEquals("batch", r.failure.step)
                assertEquals("req_x", r.failure.requestId)
                val m = j.manifest(id)
                assertEquals(ScanState.CAPTURED, m.state)
                assertEquals(1, m.sync.attempts)
                assertEquals(code, m.sync.failure!!.code)
                assertTrue(m.sync.lastError!!.contains(code))
                // Survives a restart and is not retried.
                val before = srv.requests.size
                world.clock.advance(7 * 24 * 3600)
                val again = world.engine(world.journal(), srv).syncPending()
                assertTrue(again.results.isEmpty())
                assertFalse(again.hasPendingWork)
                assertEquals(before, srv.requests.size)
                assertEquals(code, engine.scanStatuses().single().failure!!.code)
            } finally { world.cleanup() }
        }
    }

    @Test
    fun retryFailedChangesTheKeysSoAStoredRejectionIsNotReplayed() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        server.inject = { r, _ -> if (r.url.endsWith("/items")) errorResponse(422, "assignment_required") else null }
        val engine = w.engine(j, server)
        assertIs<ScanSyncResult.PermanentlyFailed>(engine.syncPending().results.single())
        server.inject = { _, _ -> null }
        engine.retryFailed(id)
        assertNull(j.manifest(id).sync.failure)
        assertIs<ScanSyncResult.Synced>(engine.syncPending().results.single())
        val keys = postKeys()
        assertTrue(SyncKeys.itemBatch(id, 0) in keys)
        assertTrue(SyncKeys.itemBatch(id, 0, 1) in keys)
        assertEquals(1, j.manifest(id).sync.keyEpoch)
    }

    @Test
    fun aGroupImageOfAScanWithoutAGroupIsSkippedAndDoesNotBlockSync() {
        val j = w.journal()
        val scan = j.createScan(ScanDraft(ScanMethod.QR_SCALE))
        val skipped = j.addGroupImage(scan.clientId, ImageDraft(w.jpeg(100), 10, 10, ImageKind.FRAME))
        j.addItem(scan.clientId, ItemDraft.of(w.estimate("TE-9"), ItemAttributes()))
        j.endScan(scan.clientId)
        val events = ArrayList<SyncEvent>()
        val pass = w.engine(j, server, listener = { events += it }).syncPending()
        assertIs<ScanSyncResult.Synced>(pass.results.single())
        assertEquals(listOf(skipped), events.filterIsInstance<SyncEvent.ImageSkipped>().map { it.imageId })
        assertEquals(UploadStatus.PENDING, j.manifest(scan.clientId).images.single().upload.status)
        assertEquals(0, server.images.size)
    }

    @Test
    fun localImageProblemsArePermanentAndNamed() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1)
        val img = j.manifest(id).images.first { it.kind == ImageKind.LOAD_FACE }
        j.imageFile(id, img.clientId).writeBytes(w.jpeg(900, 99))
        val r = assertIs<ScanSyncResult.PermanentlyFailed>(w.engine(j, server).syncPending().results.single())
        assertEquals("local_image_corrupt", r.failure.code)

        val j2 = w.journal()
        val id2 = w.qrScaleScan(j2, items = 1)
        val img2 = j2.manifest(id2).images.first { it.kind == ImageKind.FRAME }
        j2.imageFile(id2, img2.clientId).delete()
        val r2 = assertIs<ScanSyncResult.PermanentlyFailed>(w.engine(j2, FakeServer()).syncScan(id2))
        assertEquals("local_image_missing", r2.failure.code)
    }

    // ---- stopping, ordering, polling ----

    @Test
    fun requestStopReturnsTheScanToCapturedAndTheNextPassFinishes() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        lateinit var engine: SyncEngine
        var stopped = false
        engine = w.engine(j, server, listener = { if (it is SyncEvent.StepCompleted && !stopped) { stopped = true; engine.requestStop() } })
        val pass = engine.syncPending()
        assertIs<ScanSyncResult.Cancelled>(pass.results.single())
        assertEquals(StopReason.CANCELLED, pass.stoppedEarly)
        assertEquals(ScanState.CAPTURED, j.manifest(id).state)
        assertEquals("cancelled", j.manifest(id).sync.lastError)
        assertIs<ScanSyncResult.Synced>(engine.syncPending().results.single())
        server.assertNoDuplicates()
    }

    @Test
    fun interruptedScansGoFirstThenOldestFirst() {
        val j = w.journal()
        val a = w.qrCountScan(j)
        w.clock.advance(10)
        val b = w.qrCountScan(j)
        w.clock.advance(10)
        val c = w.qrCountScan(j)
        j.transition(c, ScanState.SYNCING)
        val order = ArrayList<String>()
        w.engine(j, server, listener = { if (it is SyncEvent.StateChanged && it.to == ScanState.SYNCED) order += it.scanId }).syncPending()
        assertEquals(listOf(c, a, b), order)
    }

    @Test
    fun pollingBacksOffAndStopsAfterTheWindowAndReportsAFailedScan() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        val engine = w.engine(j, server, config = SyncConfig(pollWindowMillis = 3 * 3600 * 1000L))
        engine.syncPending()
        server.scans.values.single().pollsUntilRefined = 100
        val delays = ArrayList<Long>()
        repeat(4) {
            w.clock.now = j.manifest(id).sync.nextPollAtMillis!!
            val p = assertIs<ScanSyncResult.Polled>(engine.syncPending().results.single())
            delays += p.nextPollAtMillis - w.clock.now
        }
        assertEquals(listOf(120_000L, 240_000L, 480_000L, 960_000L).map { minOf(it, 900_000L) }, delays)
        w.clock.advance(4 * 3600)
        val done = engine.syncPending()
        assertTrue(done.results.isEmpty())
        assertFalse(done.hasPendingWork, "polling is over; the scan stays synced")
        assertEquals(ScanState.SYNCED, j.manifest(id).state)

        // A server-side failure is surfaced and stops polling.
        val w2 = SyncWorld(); val s2 = FakeServer()
        try {
            val j2 = w2.journal(); val id2 = w2.qrScaleScan(j2, items = 1, withImages = false)
            val e2 = w2.engine(j2, s2)
            e2.syncPending()
            s2.scans.values.single().status = "failed"
            w2.clock.advance(3600)
            assertIs<ScanSyncResult.Skipped>(e2.syncPending().results.single())
            assertEquals("failed", j2.manifest(id2).sync.serverStatus)
            assertNull(j2.manifest(id2).sync.failure, "a polling outcome is not an upload failure")
            assertEquals(ScanState.SYNCED, j2.manifest(id2).state)
            w2.clock.advance(3600)
            assertTrue(e2.syncPending().results.isEmpty(), "polling stopped")
            assertFalse(e2.syncPending().hasPendingWork)
        } finally { w2.cleanup() }
    }

    @Test
    fun aPollThatCannotReachTheServerLeavesTheScanSynced() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        val engine = w.engine(j, server)
        engine.syncPending()
        server.online = false
        w.clock.advance(3600)
        val r = assertIs<ScanSyncResult.Failed>(engine.syncPending().results.single())
        assertEquals(FailureKind.NETWORK, r.kind)
        assertEquals(ScanState.SYNCED, j.manifest(id).state)
        assertNotNull(j.manifest(id).sync.nextPollAtMillis)
        assertEquals(0, j.manifest(id).sync.consecutiveFailures, "poll failures never count toward consecutive_failures")
    }

    // ---- retention ----

    @Test
    fun retentionRunsAfterConfirmedUploadPlusGraceAndNeverBefore() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 2)
        val cfg = SyncConfig(retention = RetentionPolicy(imageGracePeriodMillis = 7L * 24 * 3600 * 1000, scanRetentionMillis = 30L * 24 * 3600 * 1000))
        val engine = w.engine(j, server, config = cfg)
        engine.syncPending()
        val files = j.manifest(id).images.map { j.imageFile(id, it.clientId) }
        assertTrue(files.all { it.isFile }, "confirmed but inside the grace period")
        w.clock.advance(6 * 24 * 3600)
        engine.syncPending()
        assertTrue(files.all { it.isFile })
        w.clock.advance(2 * 24 * 3600)
        val pass = engine.syncPending()
        assertEquals(files.size, pass.retention.deletedImageFiles.size)
        assertTrue(files.none { it.isFile })
        assertTrue(j.manifest(id).images.all { it.localDeletedAtMillis != null && it.upload.status == UploadStatus.CONFIRMED })
        w.clock.advance(31 * 24 * 3600)
        assertEquals(listOf(id), engine.syncPending().retention.deletedScans)
        assertTrue(j.scans().isEmpty())
    }

    @Test
    fun retentionNeverTouchesImagesThatAreNotConfirmed() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1)
        server.inject = { r, _ -> if (r.url.endsWith("/submit")) errorResponse(503, "service_unavailable") else null }
        val engine = w.engine(j, server, retry = com.timbereye.api.RetryPolicy(maxRetries = 0))
        engine.syncPending()
        w.clock.advance(90 * 24 * 3600)
        server.inject = { _, _ -> errorResponse(503, "service_unavailable") }
        engine.syncPending()
        assertEquals(ScanState.CAPTURED, j.manifest(id).state)
        assertTrue(j.manifest(id).images.all { j.imageFile(id, it.clientId).isFile || it.upload.status == UploadStatus.CONFIRMED })
        assertNotNull(j.manifest(id), "a scan that is not synced is never deleted")
    }

    // ---- the manifest ----

    @Test
    fun theManifestStaysFormatV1AndHoldsNoSecrets() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        server.inject = { r, n -> if (n == 6) errorResponse(503, "service_unavailable") else null }
        w.engine(j, server).syncPending()
        w.engine(j, server).syncPending(); w.clock.advance(3600); w.engine(j, server).syncPending()
        val text = File(w.root, "scans/$id/manifest.json").readText()
        val tree = Json.parse(text) as Map<*, *>
        assertEquals(1L, tree["version"])
        assertEquals("timbereye.journal.scan", tree["format"])
        fun keys(v: Any?): List<String> = when (v) { is Map<*, *> -> v.keys.map { it as String } + v.values.flatMap(::keys); is List<*> -> v.flatMap(::keys); else -> emptyList() }
        val forbidden = listOf("token", "secret", "password", "authorization", "api_key", "bearer", "credential", "cookie")
        for (k in keys(tree).map { it.lowercase() }) assertTrue(forbidden.none { it in k }, "key $k")
        assertFalse(text.contains("good-1") || text.contains("good-2"), "no token value is persisted")
        assertFalse(text.contains("session_uri") || text.contains("store.example"), "no upload session URI is persisted")
        // Only the documented additive keys exist under sync.
        val sync = (tree["sync"] as Map<*, *>).keys
        val allowed = setOf("server_scan_id", "attempts", "last_attempt_at", "last_error", "items_posted", "submitted_at", "refined_at",
            "item_server_ids", "observations_posted", "consecutive_failures", "next_attempt_at", "next_poll_at", "poll_attempts", "server_status", "key_epoch", "failure")
        assertTrue(allowed.containsAll(sync.map { it as String }), "unexpected sync keys: ${sync - allowed}")
        // A journal the engine never touched is byte-identical in shape to v1.
        val j2 = w.journal()
        val untouched = w.qrCountScan(j2)
        val sync2 = ((Json.parse(File(w.root, "scans/$untouched/manifest.json").readText()) as Map<*, *>)["sync"] as Map<*, *>).keys
        assertEquals(setOf("attempts", "items_posted"), sync2.map { it as String }.toSet())
    }

    @Test
    fun statusViewsDescribeEveryScanHonestly() {
        val j = w.journal()
        val id = w.qrScaleScan(j)
        val engine = w.engine(j, server)
        val before = engine.scanStatuses().single()
        assertEquals(ScanState.CAPTURED, before.state)
        assertEquals(0, before.imagesConfirmed)
        assertEquals(5, before.imagesTotal)
        engine.syncPending()
        val after = engine.scanStatuses().single()
        assertEquals(ScanState.SYNCED, after.state)
        assertEquals(5, after.imagesConfirmed)
        assertEquals("processing", after.serverStatus)
        assertEquals(id, after.scanId)
    }

    @Test
    fun aListenerThatThrowsDoesNotBreakTheSync() {
        val j = w.journal()
        w.qrCountScan(j)
        val pass = w.engine(j, server, listener = { throw IllegalStateException("boom") }).syncPending()
        assertIs<ScanSyncResult.Synced>(pass.results.single())
    }
}
