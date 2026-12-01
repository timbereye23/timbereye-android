// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.api.ApiOptions
import com.timbereye.api.ResumableUploader
import com.timbereye.api.RetryPolicy
import com.timbereye.api.TimbereyeApi
import com.timbereye.api.TokenProvider
import com.timbereye.capture.ItemAttributes
import com.timbereye.json.Json
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `scan.group_ref` and sync's step 0b (the Timbereye sync protocol specification). */
class GroupRefSyncTest {
    private val world = SyncWorld()

    @AfterTest
    fun cleanup() = world.cleanup()

    private val ref = JournalGroupRef("container", "MSKU1234567", "6f1c2d3e-0000-4000-8000-00000000abcd")

    private fun scan(j: Journal, groupRef: JournalGroupRef? = ref): String {
        val m = j.createScan(ScanDraft(ScanMethod.QR_COUNT, attributes = ItemAttributes("PIRA", 5.8, null), groupRef = groupRef))
        j.recordObservations(m.clientId, listOf("T1", "T2"))
        j.endScan(m.clientId)
        return m.clientId
    }

    private fun engine(j: Journal, server: FakeServer, opener: GroupOpener?): SyncEngine {
        val api = TimbereyeApi(server, TokenProvider { world.token }, ApiOptions(baseUrl = "https://api.example/v1", retry = RetryPolicy(maxRetries = 0), sleeper = world.sleeper, clock = world.clock::read))
        return SyncEngine(j, api, ResumableUploader(server), Connectivity.ALWAYS_ONLINE, SyncConfig(), null, world.clock::read, { 1.0 }, groupOpener = opener)
    }

    @Test
    fun theGroupRefIsWrittenOnceAndReadBackAndAbsentWhenNotGiven() {
        val j = world.journal()
        val id = scan(j)
        val plain = scan(j, null)
        val reopened = Journal(world.root, world.clock::read)
        assertEquals(ref, reopened.manifest(id).scan.groupRef)
        assertNull(reopened.manifest(plain).scan.groupRef)
        val onDisk = Json.parse(File(world.root, "scans/$id/manifest.json").readText()) as Map<*, *>
        assertEquals(mapOf("kind" to "container", "external_ref" to "MSKU1234567", "local_id" to ref.localId), (onDisk["scan"] as Map<*, *>)["group_ref"])
        val plainDisk = Json.parse(File(world.root, "scans/$plain/manifest.json").readText()) as Map<*, *>
        assertFalse((plainDisk["scan"] as Map<*, *>).containsKey("group_ref"), "format v1 unchanged for scans without a group_ref")
    }

    @Test
    fun assignGroupIsAllowedOnAnEndedScanOnlyUntilTheServerScanExists() {
        val j = world.journal()
        val id = scan(j)
        j.assignGroup(id, "grp_A")
        j.assignGroup(id, "grp_A")
        assertEquals("grp_A", j.manifest(id).scan.groupId)
        assertEquals(ref, j.manifest(id).scan.groupRef, "kept after group_id is known")
        assertFailsWith<JournalException.GroupAlreadyAssigned> { j.assignGroup(id, "grp_B") }
        val other = scan(j)
        j.updateSync(other) { it.copy(serverScanId = "scn_1") }
        assertFailsWith<JournalException.GroupAlreadyAssigned> { j.assignGroup(other, "grp_C") }
    }

    @Test
    fun stepZeroBOpensTheGroupBeforeTheScanIsCreated() {
        val j = world.journal()
        val id = scan(j)
        val server = FakeServer()
        val calls = ArrayList<Triple<JournalGroupRef, JournalAttributes, Int>>()
        val e = engine(j, server, GroupOpener { r, d, epoch -> calls += Triple(r, d, epoch); "grp_7QxV3m" })
        assertIs<ScanSyncResult.Synced>(e.syncScan(id))
        assertEquals(listOf(Triple(ref, JournalAttributes("PIRA", 5.8, null), 0)), calls)
        assertEquals("grp_7QxV3m", j.manifest(id).scan.groupId)
        assertEquals("grp_7QxV3m", server.scans.values.single().groupId, "the scan landed in the group")
        // A synced scan already has its group: the opener is not asked again.
        e.syncScan(id)
        assertEquals(1, calls.size)
    }

    @Test
    fun withoutAnOpenerTheScanFailsUnresolvedAndIsNeverSentUngrouped() {
        val j = world.journal()
        val id = scan(j)
        val server = FakeServer()
        val r = engine(j, server, null).syncScan(id)
        val f = assertIs<ScanSyncResult.PermanentlyFailed>(r).failure
        assertEquals("group_unresolved", f.code)
        assertEquals("group", f.step)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun theOpenersOwnRefusalsAreTransientOrPermanentByCode() {
        val j = world.journal()
        val id = scan(j)
        val server = FakeServer()
        val waiting = engine(j, server, GroupOpener { _, _, _ -> throw GroupOpenException("group_open_failed", false, "Waiting for the previous one") })
        val r = assertIs<ScanSyncResult.Failed>(waiting.syncScan(id))
        assertEquals(FailureKind.SERVER, r.kind, "the pass goes on with other scans")
        assertNull(j.manifest(id).sync.failure)
        assertEquals("group: Waiting for the previous one", j.manifest(id).sync.lastError)
        assertEquals(1, j.manifest(id).sync.consecutiveFailures)
        assertTrue(server.requests.isEmpty())
        val refused = engine(j, server, GroupOpener { _, _, _ -> throw GroupOpenException(GroupOpenException.UNRESOLVED, true, "no such group") })
        assertEquals("group_unresolved", assertIs<ScanSyncResult.PermanentlyFailed>(refused.syncScan(id)).failure.code)
    }

    @Test
    fun theOpenKeyIsTheLocalGroupWithTheEpochLast() {
        assertEquals("${ref.localId}:open", SyncKeys.openGroup(ref.localId!!))
        assertEquals("${ref.localId}:open:e2", SyncKeys.openGroup(ref.localId!!, 2))
    }
}
