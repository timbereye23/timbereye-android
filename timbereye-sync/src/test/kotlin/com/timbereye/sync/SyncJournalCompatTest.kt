// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.capture.ItemAttributes
import com.timbereye.json.Json
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cross-platform journal compatibility (sync protocol section 12): manifests written with the keys of
 * earlier writers (this SDK's first version, Swift's) decode, the unified keys decode, and what this
 * SDK writes uses exactly the protocol's key names, which the Swift side writes too.
 */
class SyncJournalCompatTest {
    private val w = SyncWorld()

    @AfterTest fun tearDown() { w.cleanup() }

    private fun manifestFile(id: String) = File(w.root, "scans/$id/manifest.json")

    @Suppress("UNCHECKED_CAST")
    private fun rewrite(id: String, change: (MutableMap<String, Any?>) -> Unit) {
        val tree = Json.parse(manifestFile(id).readText()) as Map<String, Any?>
        val m = LinkedHashMap(tree)
        change(m)
        manifestFile(id).writeText(Json.write(m))
    }

    @Suppress("UNCHECKED_CAST")
    private fun sync(m: MutableMap<String, Any?>): MutableMap<String, Any?> = LinkedHashMap(m["sync"] as Map<String, Any?>).also { m["sync"] = it }

    @Test
    fun theFirstKotlinVersionsKeysStillDecode() {
        val j = w.journal()
        val id = w.qrCountScan(j, tags = 700)
        rewrite(id) { m ->
            val s = sync(m)
            s["server_scan_id"] = "scn_1"
            s["observation_batches_posted"] = 1L
            s["item_server_ids"] = mapOf("a" to "itm_1")
            s["next_attempt_at"] = "2026-11-22T10:00:00.000Z"
            s["failure"] = mapOf("kind" to "poll_stopped", "step" to "poll", "status" to 404L, "code" to "resource_missing", "message" to "gone", "at" to "2026-11-22T09:00:00.000Z")
            m["state"] = "synced"
            m["state_history"] = (m["state_history"] as List<*>) + mapOf("state" to "syncing", "at" to "2026-11-22T08:00:00.000Z") + mapOf("state" to "synced", "at" to "2026-11-22T08:30:00.000Z")
        }
        val sy = w.journal().manifest(id).sync
        assertEquals(500, sy.observationsPosted, "batches of 500, capped at the observation count")
        assertEquals(mapOf("a" to "itm_1"), sy.itemServerIds)
        assertNull(sy.failure, "poll_stopped is now a server_status")
        assertEquals("unavailable", sy.serverStatus)
        assertNull(sy.nextAttemptAtMillis, "on a synced scan the old next_attempt_at was the poll timer")
        assertEquals(com.timbereye.json.IsoDates.parse("2026-11-22T10:00:00.000Z"), sy.nextPollAtMillis)
        assertEquals(0, sy.consecutiveFailures)
    }

    @Test
    fun theLegacyBatchCounterIsCappedAtTheObservationCount() {
        val j = w.journal()
        val id = w.qrCountScan(j, tags = 3)
        rewrite(id) { m -> sync(m)["observation_batches_posted"] = 9L }
        assertEquals(3, w.journal().manifest(id).sync.observationsPosted)
    }

    @Test
    fun aServerFailedKindBecomesServerStatusFailed() {
        val j = w.journal()
        val id = w.qrCountScan(j)
        rewrite(id) { m ->
            m["state"] = "synced"
            sync(m)["failure"] = mapOf("kind" to "server_failed", "step" to "poll", "message" to "x", "at" to "2026-11-22T09:00:00.000Z")
        }
        val sy = w.journal().manifest(id).sync
        assertNull(sy.failure)
        assertEquals("failed", sy.serverStatus)
    }

    @Test
    fun swiftsArrayFormOfItemServerIdsAndItsCountersDecode() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 2, withImages = false)
        rewrite(id) { m ->
            val s = sync(m)
            s["item_server_ids"] = listOf(mapOf("client_id" to "c1", "server_id" to "itm_1"), mapOf("client_id" to "c2", "server_id" to "itm_2"))
            s["observations_posted"] = 1000L
            s["consecutive_failures"] = 3L
            s["next_poll_at"] = "2026-11-22T10:00:00.000Z"
            s["poll_attempts"] = 2L
            s["failure"] = mapOf("kind" to "permanent", "step" to "batch", "status" to 422L, "code" to "assignment_required", "message" to "m", "request_id" to "req_1", "at" to "2026-11-22T09:00:00.000Z")
        }
        val sy = w.journal().manifest(id).sync
        assertEquals(mapOf("c1" to "itm_1", "c2" to "itm_2"), sy.itemServerIds)
        assertEquals(1000, sy.observationsPosted)
        assertEquals(3, sy.consecutiveFailures)
        assertEquals(2, sy.pollAttempts)
        assertEquals("assignment_required", sy.failure!!.code)
        assertEquals("batch", sy.failure!!.step)
    }

    @Test
    fun aRewriteNormalisesToTheUnifiedForm() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        rewrite(id) { m -> sync(m)["item_server_ids"] = listOf(mapOf("client_id" to "c1", "server_id" to "itm_1")); sync(m)["observation_batches_posted"] = 1L }
        val j2 = w.journal()
        j2.updateSync(id) { it.copy(pollAttempts = 1) }
        @Suppress("UNCHECKED_CAST")
        val written = (Json.parse(manifestFile(id).readText()) as Map<String, Any?>)["sync"] as Map<String, Any?>
        assertEquals(mapOf("c1" to "itm_1"), written["item_server_ids"], "an object")
        assertTrue("observation_batches_posted" !in written, "the legacy key is not written again")
    }

    @Test
    fun whatWeWriteUsesExactlyTheProtocolKeyNames() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1)
        val frame = j.manifest(id).images.first { it.kind == ImageKind.FRAME }
        j.restartUpload(id, frame.clientId)
        val pc = w.photoCountScan(j)
        j.updateSync(id) {
            it.copy(
                serverScanId = "scn_1", itemServerIds = mapOf("a" to "itm_1"), observationsPosted = 500, consecutiveFailures = 2,
                nextAttemptAtMillis = 1_795_000_000_000L, nextPollAtMillis = 1_795_000_060_000L, pollAttempts = 1, serverStatus = "processing", keyEpoch = 1,
                failure = SyncFailure("permanent", "batch", 422, "assignment_required", "m", "req_1", 1_795_000_000_000L),
            )
        }
        @Suppress("UNCHECKED_CAST")
        val tree = Json.parse(manifestFile(id).readText()) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val sync = tree["sync"] as Map<String, Any?>
        assertEquals(
            setOf(
                "server_scan_id", "attempts", "items_posted", "item_server_ids", "observations_posted", "consecutive_failures", "next_attempt_at", "next_poll_at",
                "poll_attempts", "server_status", "key_epoch", "failure",
            ),
            sync.keys,
        )
        @Suppress("UNCHECKED_CAST")
        assertEquals(setOf("kind", "step", "status", "code", "message", "request_id", "at"), (sync["failure"] as Map<String, Any?>).keys)
        assertEquals(mapOf("a" to "itm_1"), sync["item_server_ids"])
        assertEquals(1L, tree["version"])
        @Suppress("UNCHECKED_CAST")
        val images = tree["images"] as List<Map<String, Any?>>
        @Suppress("UNCHECKED_CAST")
        val up = images.first { it["kind"] == "frame" }["upload"] as Map<String, Any?>
        assertEquals(2L, up["generation"])
        assertTrue("generation" !in (images.first { it["kind"] == "load_face" }["upload"] as Map<*, *>), "generation 1 is the default and omitted")
        @Suppress("UNCHECKED_CAST")
        val pcImages = (Json.parse(manifestFile(pc).readText()) as Map<String, Any?>)["images"] as List<Map<String, Any?>>
        @Suppress("UNCHECKED_CAST")
        val det = pcImages.single()["detections"] as List<Map<String, Any?>>
        assertEquals(setOf("rect", "confidence"), det[0].keys)
        assertEquals(listOf(0.1, 0.1, 0.2, 0.2), det[0]["rect"])
        // and it all reads back.
        val back = w.journal().manifest(id)
        assertEquals(2, back.images.first { it.clientId == frame.clientId }.upload.generation)
        assertEquals(2, w.journal().manifest(pc).images.single().detections!!.size)
        assertEquals(null, w.journal().manifest(pc).images.single().detections!![1].confidence)
    }

    @Suppress("UNCHECKED_CAST")
    private fun firstMeasurement(id: String): Map<String, Any?> =
        ((Json.parse(manifestFile(id).readText()) as Map<String, Any?>)["items"] as List<Map<String, Any?>>).first()["measurement"] as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun editMeasurement(id: String, change: (MutableMap<String, Any?>) -> Unit) = rewrite(id) { m ->
        val items = (m["items"] as List<Map<String, Any?>>).map { LinkedHashMap(it) }
        val x = LinkedHashMap(items[0]["measurement"] as Map<String, Any?>).also(change)
        items[0]["measurement"] = x
        m["items"] = items
    }

    @Test
    fun detectionConfidenceRoundTripsAndIsOmittedWhenNull() {
        val j = w.journal()
        val id = w.qrScaleScan(j, items = 1, withImages = false)
        assertNull(j.manifest(id).items[0].measurement!!.detectionConfidence)
        assertTrue("detection_confidence" !in firstMeasurement(id), "omitted when null")

        editMeasurement(id) { it["detection_confidence"] = 0.73 }
        assertEquals(0.73, w.journal().manifest(id).items[0].measurement!!.detectionConfidence)

        // Rewritten by this SDK (any later journal write), the key stays; removing it decodes to null again.
        editMeasurement(id) { it.remove("detection_confidence") }
        assertNull(w.journal().manifest(id).items[0].measurement!!.detectionConfidence, "an old journal without the key decodes")
    }

    @Test
    fun anEstimatesDetectionConfidenceIsJournalledUnderTheSnakeCaseKey() {
        val j = w.journal()
        val scan = j.createScan(ScanDraft(ScanMethod.QR_SCALE, groupId = "grp_1"))
        j.addItem(scan.clientId, ItemDraft.of(w.estimate("TE-1").copy(detectionConfidence = 0.61), ItemAttributes("PINE", 5.0, null)), null)
        assertEquals(0.61, firstMeasurement(scan.clientId)["detection_confidence"])
        assertEquals(0.61, w.journal().manifest(scan.clientId).items[0].measurement!!.detectionConfidence)
    }
}
