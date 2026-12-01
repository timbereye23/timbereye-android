// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Crash-point matrix. For each scenario a clean run counts its network requests (T) and manifest
 * commits (J). Then for every request k in 1..T, both before the server sees it and after it has
 * applied it (response lost), and for every manifest commit j in 1..J, the process "dies" (a
 * [ProcessDeath] error thrown through the engine), the engine and journal object are discarded, the
 * journal directory is reopened, a fresh engine runs to convergence against the same server, and the
 * result must equal the clean run: same server objects, no duplicates, journal at its final state.
 */
class SyncCrashTest {
    private class Scenario(val name: String, val gen2: Boolean = false, val setup: (FakeServer) -> Unit = {}, val build: (SyncWorld, Journal) -> String)

    private val scenarios = listOf(
        Scenario("qr_scale with group and item images (multipart; sessions with 2 chunks and 1 chunk)", build = { w, j -> w.qrScaleScan(j, items = 3) }),
        Scenario("qr_scale, 120 items in two batches", build = { w, j -> w.qrScaleScan(j, items = 120, withImages = false) }),
        Scenario("qr_count, 600 observations in two batches", build = { w, j -> w.qrCountScan(j, tags = 600) }),
        Scenario("photo_count with detections", build = { w, j -> w.photoCountScan(j) }),
        // Replacement sessions: the first object arrives corrupted, so `complete` is refused (upload_hash_mismatch) and the image restarts at generation 2.
        Scenario("qr_scale, first uploaded object corrupted: complete refused, generation 2", gen2 = true, setup = { it.corruptNextObjects = 1 }, build = { w, j -> w.qrScaleScan(j, items = 2) }),
        // The first session dies before its first byte: a replacement is requested with POST /images/{id}/session.
        Scenario("qr_scale, first session expired: generation 2 session", gen2 = true, setup = { srv ->
            srv.inject = { r, _ -> if (r.method == "PUT" && r.url in srv.sessionUris && r.url.endsWith("/1")) srv.expiredSessions += r.url; null }
        }, build = { w, j -> w.qrScaleScan(j, items = 2) }),
        // A multipart upload whose bytes arrive wrong is refused with 409 and nothing stored: upload again at generation 2.
        Scenario("qr_count, first multipart body corrupted: generation 2", gen2 = true, setup = { it.corruptNextMultipart = 1 }, build = { w, j -> w.qrCountScan(j, tags = 2) }),
    )

    /** Runs passes until nothing is pending (polling included), advancing the clock past every wait. */
    private fun converge(w: SyncWorld, engine: SyncEngine) {
        repeat(12) {
            val pass = engine.syncPending()
            assertTrue(pass.results.none { it is ScanSyncResult.Failed || it is ScanSyncResult.PermanentlyFailed }, "unexpected failure: ${pass.results.map { it::class.simpleName }}")
            if (!pass.hasPendingWork) return
            w.clock.advance(2 * 3600)
        }
        error("did not converge in 12 passes")
    }

    /** Server contents without server-assigned ids or random client ids (named by manifest position), so two runs compare equal. */
    private fun snapshot(s: FakeServer, m: ScanManifest): String {
        val names = HashMap<String, String>()
        names[m.clientId] = "scan"
        m.items.forEachIndexed { i, it -> names[it.clientId] = "item#$i" }
        m.images.forEachIndexed { i, it -> names[it.clientId] = "image#$i" }
        fun n(id: String?) = names[id] ?: "UNKNOWN($id)"
        return buildString {
            for (sc in s.scans.values.sortedBy { n(it.clientId) }) {
                append("scan ${n(sc.clientId)} ${sc.method} ${sc.status} submits=${sc.submitApplied} obs=${sc.observations.sorted()}\n")
            }
            for (i in s.items.values.sortedBy { n(it.clientId) }) append("item ${n(i.clientId)}\n")
            for (im in s.images.values.sortedBy { n(it.clientId) }) append("image ${n(im.clientId)} ${im.subject} ${im.status} ${im.storedSha} multipart=${im.viaMultipart}\n")
        }
    }

    private fun check(w: SyncWorld, j: Journal, id: String, s: FakeServer, expected: String, label: String, gen2: Boolean = false) {
        s.assertNoDuplicates()
        val m = j.manifest(id)
        assertEquals(expected, snapshot(s, m), label)
        assertEquals(if (m.scan.method == ScanMethod.PHOTO_COUNT) ScanState.SYNCED else ScanState.REFINED, m.state, "$label: final state")
        assertTrue(m.images.all { it.upload.status == UploadStatus.CONFIRMED }, "$label: all images confirmed")
        assertEquals(SyncMapping.postableItems(m).map { it.clientId }.sorted(), m.sync.itemsPosted.sorted(), "$label: items posted")
        for ((cid, sid) in m.sync.itemServerIds) assertEquals(cid, s.items.getValue(sid).clientId, "$label: item id map")
        for (img in m.images) assertEquals(img.sha256, s.images.getValue(img.upload.serverId!!).storedSha, "$label: server holds the journal's bytes")
        assertNull2(m.sync.failure, label)
        if (gen2) assertTrue(m.images.any { it.upload.generation == 2 }, "$label: an image was uploaded again at generation 2")
        assertTrue(m.images.none { it.upload.generation > 2 }, "$label: no image needed more than one re-upload")
    }

    private fun assertNull2(v: Any?, label: String) = assertTrue(v == null, "$label: failure recorded: $v")

    private fun cleanRun(sc: Scenario): Triple<String, Int, Int> {
        val w = SyncWorld()
        try {
            val server = FakeServer().also(sc.setup)
            val j = w.journal()
            val id = sc.build(w, j)
            var commits = 0
            j.afterCommit = { commits++ }
            val counting = CrashingTransport(server, Int.MAX_VALUE, false)
            converge(w, w.engine(j, counting))
            val snap = snapshot(server, j.manifest(id))
            check(w, j, id, server, snap, "clean ${sc.name}", sc.gen2)
            return Triple(snap, counting.count, commits)
        } finally { w.cleanup() }
    }

    @Test
    fun processDeathAtEveryNetworkRequestConverges() {
        var runs = 0
        for (sc in scenarios) {
            val (expected, total, _) = cleanRun(sc)
            assertTrue(total >= 4, "${sc.name}: only $total requests")
            println("crash scenario '${sc.name}': $total requests, ${2 * total} crash points")
            for (k in 1..total) for (after in listOf(false, true)) {
                val label = "${sc.name}: crash ${if (after) "after the server applied" else "before the server saw"} request $k of $total"
                val w = SyncWorld()
                try {
                    val server = FakeServer().also(sc.setup)
                    val j = w.journal()
                    val id = sc.build(w, j)
                    val life1 = CrashingTransport(server, k, after)
                    try { converge(w, w.engine(j, life1)) } catch (_: ProcessDeath) {}
                    assertTrue(life1.crashed, "$label: the crash point was not reached")
                    // The old engine and journal are gone. Reopen from disk.
                    val j2 = w.journal()
                    if (j2.manifest(id).state == ScanState.SYNCING) assertEquals(listOf(id), j2.recovery.interruptedSyncs, label)
                    converge(w, w.engine(j2, server))
                    check(w, j2, id, server, expected, label, sc.gen2)
                    runs++
                } finally { w.cleanup() }
            }
        }
        println("crash matrix (requests): $runs runs, all converged")
        assertTrue(runs >= 150)
    }

    /** The restart happens after the server's 24 h idempotency window: nothing is replayed, client ids and server state alone must carry the retry. */
    @Test
    fun processDeathFollowedByAnExpiredIdempotencyWindowConverges() {
        var runs = 0
        for (sc in scenarios.filterIndexed { i, _ -> i != 1 }) {
            val (expected, total, _) = cleanRun(sc)
            for (k in 1..total) {
                val label = "${sc.name}: crash after the server applied request $k of $total, keys forgotten"
                val w = SyncWorld()
                try {
                    val server = FakeServer().also(sc.setup)
                    val j = w.journal()
                    val id = sc.build(w, j)
                    val life1 = CrashingTransport(server, k, true)
                    try { converge(w, w.engine(j, life1)) } catch (_: ProcessDeath) {}
                    server.forgetIdempotency()
                    val j2 = w.journal()
                    converge(w, w.engine(j2, server))
                    check(w, j2, id, server, expected, label)
                    runs++
                } finally { w.cleanup() }
            }
        }
        println("crash matrix (keys forgotten): $runs runs, all converged")
    }

    @Test
    fun processDeathAfterEveryManifestCommitConverges() {
        var runs = 0
        for (sc in scenarios) {
            val (expected, _, commits) = cleanRun(sc)
            assertTrue(commits >= 3, "${sc.name}: only $commits commits")
            println("commit scenario '${sc.name}': $commits sync-time manifest commits")
            for (c in 1..commits) {
                val label = "${sc.name}: crash right after manifest commit $c of $commits"
                val w = SyncWorld()
                try {
                    val server = FakeServer().also(sc.setup)
                    val j = w.journal()
                    val id = sc.build(w, j)
                    var n = 0
                    j.afterCommit = { if (++n == c) throw ProcessDeath(label) }
                    try { converge(w, w.engine(j, server)) } catch (_: ProcessDeath) {}
                    assertEquals(c, n, "$label: the crash point was not reached")
                    val j2 = w.journal()
                    converge(w, w.engine(j2, server))
                    check(w, j2, id, server, expected, label, sc.gen2)
                    runs++
                } finally { w.cleanup() }
            }
        }
        println("crash matrix (manifest commits): $runs runs, all converged")
        assertTrue(runs >= 70)
    }

    @Test
    fun repeatedRandomCrashesStillConvergeWithoutDuplicates() {
        val sc = scenarios[0]
        val (expected, total, _) = cleanRun(sc)
        for (seed in 1..40) {
            val rnd = Random(seed)
            val w = SyncWorld()
            try {
                val server = FakeServer()
                var j = w.journal()
                val id = sc.build(w, j)
                // Up to three lives that each die at a random request (before or after), then a clean one.
                repeat(3) {
                    val t = CrashingTransport(server, rnd.nextInt(1, total + 1), rnd.nextBoolean())
                    try { converge(w, w.engine(j, t)) } catch (_: ProcessDeath) {}
                    j = w.journal()
                }
                converge(w, w.engine(j, server))
                check(w, j, id, server, expected, "seed $seed")
            } finally { w.cleanup() }
        }
    }

    @Test
    fun aKilledAttemptIsNotCountedTwiceAndResumesWithoutReenteringSyncing() {
        val w = SyncWorld()
        try {
            val server = FakeServer()
            val j = w.journal()
            val id = w.qrScaleScan(j, items = 2)
            try { w.engine(j, CrashingTransport(server, 6, false)).syncPending() } catch (_: ProcessDeath) {}
            val j2 = w.journal()
            assertEquals(ScanState.SYNCING, j2.manifest(id).state)
            assertEquals(1, j2.manifest(id).sync.attempts)
            w.engine(j2, server).syncPending()
            assertEquals(1, j2.manifest(id).sync.attempts, "resuming an interrupted sync is the same attempt")
            assertFalse(j2.manifest(id).stateHistory.map { it.state }.count { it == ScanState.SYNCING } > 1)
        } finally { w.cleanup() }
    }
}
