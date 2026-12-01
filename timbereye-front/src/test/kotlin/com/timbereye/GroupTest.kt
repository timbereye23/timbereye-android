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

import com.timbereye.device.CaptureOutcome
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Group identity, reuse of references (continue or start a new one), offline, old records (the front door specification). */
class GroupTest {
    private val worlds = ArrayList<FrontWorld>()

    private fun world(): FrontWorld = FrontWorld().also { worlds += it }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    @Test
    fun aReferenceGroupResumesAfterProcessDeathAndItsOpenScanIsHandedToUpload() {
        val w = world()
        val g = w.engine.group("load_8841", "MSKU1234567", GroupKind.Container)
        val pass = w.pass(g)
        assertIs<CaptureOutcome.Accepted>(pass.tags("T1", "T2"))
        assertEquals(2, g.logs.size)
        val scanId = pass.scanId!!
        assertFalse(w.journal.manifest(scanId).isEnded)

        // The process dies with the scan open; the next launch finds the same group by its reference.
        val again = w.relaunch().also { worlds += it }
        val g2 = again.engine.group("load_8841", "MSKU1234567", GroupKind.Container)
        assertEquals(g.localId, g2.localId)
        assertEquals(listOf("T1", "T2"), g2.logs.map { it.tag })
        assertEquals("MSKU1234567", g2.name)
        assertTrue(again.journal.manifest(scanId).isEnded, "the scan left open by the killed app is ended and handed to upload")
        assertEquals(GroupKind.Container, g2.kind)
        assertEquals("load_8841", g2.reference)
        assertNull(g2.id)
    }

    @Test
    fun aGroupByIdIsTheSameGroupAfterRelaunchAndOpensWithoutARequest() {
        val w = world()
        w.configure()
        w.api.groups["grp_7QxV3m"] = FakeApi.Group("grp_7QxV3m", "container", "ctr_4821", "MSKU1234567").also { it.defaults = mapOf("species" to "PIRA", "length_m" to 5.8) }
        val g = w.engine.group("grp_7QxV3m")
        assertEquals("MSKU1234567", g.name, "GET /groups/{id} fills the name")
        assertEquals("ctr_4821", g.reference)
        assertEquals(LogSpec(5.8, "PIRA"), g.spec, "the server's spec, since the worker set none")
        val pass = w.pass(g)
        pass.tags("A")
        pass.end()
        w.api.requests.clear()
        w.syncNow()
        assertTrue(w.api.log().none { it.startsWith("POST /groups/open") }, "a group by id is never opened by reference")
        assertEquals(listOf("grp_7QxV3m"), w.api.scans.values.map { it["group_id"] })
        assertEquals(g.localId, w.relaunch().also { worlds += it }.engine.group("grp_7QxV3m").localId)
    }

    @Test
    fun theSameReferenceTwiceWithin12HoursContinuesTheEarlierGroup() = runBlocking {
        val w = world()
        w.configure()
        val a = w.engine.group("MSKU1234567", "MSKU1234567", GroupKind.Container)
        val p1 = w.pass(a)
        p1.tags("A1", "A2")
        p1.end()
        w.syncNow()
        val first = assertNotNull(a.id)

        // The worker types the same container again (any case, stray spaces): the earlier group is shown, Continue by default.
        val m = assertNotNull(w.engine.lookupGroup(" msku1234567 ", GroupKind.Container))
        assertEquals(first, m.groupId)
        assertEquals(2, m.pieces)
        assertTrue(m.isFromServer)
        assertEquals(ExistingGroupChoice.Continue, m.suggestion)
        assertEquals("2 logs · last scanned 2 h ago", m.summary(w.clock.now))
        val b = w.engine.group("MSKU1234567", "MSKU1234567", GroupKind.Container, m.suggestion)
        assertEquals(a.localId, b.localId, "Continue is the same group on this phone")
        val p2 = w.pass(b)
        p2.tags("B1")
        p2.end()
        w.syncNow()
        assertEquals(1, w.api.groups.size, "no second group")
        assertEquals(2, w.api.groups.getValue(first).scans.size, "both sittings in the one group")
        assertEquals(1, w.api.requests.count { it.url.endsWith("/groups/open") })
        assertNull(b.problem)
    }

    @Test
    fun after12HoursTheDefaultIsANewGroupOpenedWithExistingNew() = runBlocking {
        val w = world()
        w.configure()
        val a = w.engine.group("T-55120", null, GroupKind.TruckLoad)
        val p1 = w.pass(a)
        p1.tags("A1")
        p1.end()
        w.syncNow()
        w.clock.advanceSeconds(13 * 3600)

        val m = assertNotNull(w.engine.lookupGroup("T-55120", GroupKind.TruckLoad))
        assertEquals(a.id, m.groupId, "the earlier group is still shown")
        assertEquals(ExistingGroupChoice.New, m.suggestion)
        val b = w.engine.group("T-55120", null, GroupKind.TruckLoad, m.suggestion)
        assertNotEquals(a.localId, b.localId)
        val p2 = w.pass(b)
        p2.tags("B1")
        p2.end()
        w.syncNow()
        val opens = w.api.requests.filter { it.url.endsWith("/groups/open") }
        assertEquals(2, opens.size)
        assertEquals("new", w.api.body(opens[1])["existing"])
        assertNotNull(w.api.body(opens[1])["started_at"])
        assertEquals(2, w.api.groups.size, "a second group with the same reference")
        assertNotEquals(a.id, b.id)

        // The worker could still have continued the old one: Continue with the server's group.
        val c = w.engine.group("T-55120", null, GroupKind.TruckLoad, ExistingGroupChoice.Continue)
        assertEquals(b.localId, c.localId, "Continue is the newest group of the reference")
    }

    @Test
    fun offlineWithNothingKnownOpensWithExistingAutoAndWhenTheWorkerStarted() = runBlocking {
        val w = world()
        w.configure()
        w.api.online = false
        assertNull(w.engine.lookupGroup("A4", GroupKind.Stack), "no server answer and nothing on this phone: no choice")
        val startedAt = w.clock.now
        val g = w.engine.group("A4", "Stack A4", GroupKind.Stack)
        val p = w.pass(g)
        p.tags("S1")
        p.end()
        // Days later, the body is the one fixed when the worker started.
        w.clock.advanceSeconds(3 * 86_400)
        w.api.online = true
        w.syncNow()
        val open = w.api.requests.single { it.url.endsWith("/groups/open") }
        val body = w.api.body(open)
        assertEquals("auto", body["existing"])
        val sent = com.timbereye.json.IsoDates.parse(body["started_at"] as String)!!
        assertTrue(kotlin.math.abs(sent - startedAt) < 1000, "started_at is when the group was started on the phone")
        assertEquals(SaveStatus.Uploaded, g.sync)
    }

    @Test
    fun offlineTheChoiceComesFromThisPhonesOwnGroups() {
        val w = world()
        val a = w.engine.group("MSKU7", null, GroupKind.Container)
        val p = w.pass(a)
        p.tags("A1", "A2", "A3")
        p.end()
        val m = assertNotNull(w.engine.lookupGroup("MSKU7", GroupKind.Container))
        assertFalse(m.isFromServer)
        assertNull(m.groupId)
        assertEquals(3, m.pieces)
        assertEquals(ExistingGroupChoice.Continue, m.suggestion)
        assertEquals(a.localId, w.engine.group("MSKU7", null, GroupKind.Container).localId, "the default continues it")
        w.clock.advanceSeconds(12 * 3600 + 60)
        assertEquals(ExistingGroupChoice.New, w.engine.lookupGroup("MSKU7", GroupKind.Container)!!.suggestion)
        val b = w.engine.group("MSKU7", null, GroupKind.Container)
        assertNotEquals(a.localId, b.localId, "after 12 hours the default is a new group")
        assertNull(w.engine.lookupGroup("MSKU7", GroupKind.Stack), "another kind is another reference")
    }

    @Test
    fun continuingAGroupAnotherPhoneStartedScansIntoItWithoutOpening() {
        val other = world()
        other.configure()
        val o = other.engine.group("export_2291", "TMBU4821936", GroupKind.Container)
        val po = other.pass(o)
        po.tags("O1")
        po.end()
        other.syncNow()

        val w = FrontWorld(api = other.api, clock = other.clock).also { worlds += it }
        w.configure()
        val m = assertNotNull(w.engine.lookupGroup("export_2291", GroupKind.Container))
        assertEquals(o.id, m.groupId)
        assertEquals("TMBU4821936", m.name)
        val g = w.engine.group("export_2291", null, GroupKind.Container, ExistingGroupChoice.Continue)
        assertEquals(o.id, g.id, "bound to the server's group at once")
        val p = w.pass(g)
        p.tags("W1")
        p.end()
        w.api.requests.clear()
        w.syncNow()
        assertTrue(w.api.log().none { it.startsWith("POST /groups/open") })
        assertEquals(2, w.api.groups.getValue(o.id!!).scans.size)
    }

    @Test
    fun anOldRecordWithFinishAndCloseFieldsIsAnOrdinaryGroupAndItsScansUpload() {
        val w = world()
        w.api.groups["grp_old"] = FakeApi.Group("grp_old", "container", "MSKU9", "MSKU9", createdAt = w.clock.now - 30L * 86_400_000)
        val dir = java.io.File(w.root, "Groups").also { it.mkdirs() }
        // A file an older SDK wrote after finish(): finished, closed, the close once refused.
        java.io.File(dir, "0b1e2c3d-0000-4000-8000-000000000001.json").writeText(
            """{"id":"0b1e2c3d-0000-4000-8000-000000000001","kind":"container","external_ref":"MSKU9","name":"MSKU9",
               "created_at":"2026-10-01T08:00:00Z","finished_at":"2026-10-01T09:00:00Z","closed_at":"2026-10-01T09:05:00Z",
               "close_refused_at":"2026-10-01T09:01:00Z","closed_elsewhere_at":"2026-10-02T09:00:00Z","group_id":"grp_old",
               "open_defaults":{"species":"PIRA"}}""",
        )
        val again = w.relaunch().also { worlds += it }
        again.configure()
        val g = again.engine.group("MSKU9", null, GroupKind.Container, ExistingGroupChoice.Continue)
        assertEquals("0b1e2c3d-0000-4000-8000-000000000001", g.localId, "the old record is the group")
        assertEquals("grp_old", g.id)
        assertNull(g.problem)
        assertEquals(g.localId, again.engine.group("grp_old").localId, "by id, too")
        val p = again.pass(g)
        p.tags("LATE1")
        p.end()
        again.syncNow()
        assertEquals(SaveStatus.Uploaded, g.sync, "a late scan of an old group uploads like any other")
        assertEquals(1, again.api.groups.getValue("grp_old").scans.size)
        assertTrue(again.api.log().none { it.startsWith("POST /groups/open") })
        // Saved again, the record has none of the old fields.
        g.spec = LogSpec(5.8, "PIRA")
        val text = java.io.File(dir, "${g.localId}.json").readText()
        assertTrue(listOf("finished_at", "closed_at", "close_refused", "closed_elsewhere").none { it in text }, text)
    }

    @Test
    fun aScanWithoutGroupOnThePhoneFailsUnresolvedAndIsNeverUploadedUngrouped() {
        val w = world()
        w.configure()
        val g = w.engine.group("ctr_lost", null, GroupKind.Container)
        val p = w.pass(g)
        p.tags("Z")
        p.end()
        // The groups file is gone (a developer deleted app data partially): the scan must not become ungrouped.
        java.io.File(w.root, "Groups/${g.localId}.json").delete()
        val again = w.relaunch().also { worlds += it }
        again.configure()
        again.syncNow()
        val m = again.journal.scans().single()
        assertEquals("group_unresolved", m.sync.failure?.code)
        assertTrue(again.api.scans.isEmpty())
    }

    @Test
    fun scansAreReadOnlyAuditRecordsOfEachSitting() = runBlocking {
        val w = world()
        w.configure()
        val g = w.engine.group("ctr_s", null, GroupKind.Stack)
        w.pass(g, ScanMode.QrCount).tags("1", "2")
        w.pass(g, ScanMode.QrScale).measure("M1")
        g.endPass()
        w.syncNow()
        val scans = g.scans
        assertEquals(listOf(ScanMode.QrCount, ScanMode.QrScale), scans.map { it.mode })
        assertEquals(listOf(2, 1), scans.map { it.logs })
        assertTrue(scans.all { it.isUploaded && it.serverId != null && it.endedAtMillis != null })
        assertEquals(3, g.logs.size)
        assertTrue(g.logs.none { it.isFinal || it.isEditable }, "uploaded logs are read-only")
    }

    @Test
    fun reviewCorrectsAndDiscardsLogsOfTheOpenSittingAndUploadsWhatIsLeft() = runBlocking {
        val w = world()
        w.configure()
        val g = w.engine.group("ctr_rev", null, GroupKind.Container)
        g.spec = LogSpec(5.8, "PIRA")
        val p = w.pass(g, ScanMode.QrScale)
        p.measure("M1")
        p.measure("M2")
        assertTrue(g.logs.all { it.isEditable }, "the sitting is open on this phone")
        val (first, second) = g.logs
        assertTrue(g.correct(second.id, LogSpec(11.8, "PITA", "B")))
        assertTrue(g.discard(first.id))
        assertEquals(listOf(second.id), g.logs.map { it.id })
        assertEquals(LogSpec(11.8, "PITA", "B"), g.logs.single().let { LogSpec(it.lengthM, it.species, it.grade) })
        assertEquals(second.diameterShortM, g.logs.single().diameterShortM, "diameters are never edited")
        assertEquals(LogSpec(5.8, "PIRA"), g.spec, "a correction is this log only")
        assertIs<CaptureOutcome.Accepted>(p.measure("M1"), "a discarded log's tag measures again")

        g.endPass()
        assertTrue(g.logs.none { it.isEditable }, "handed to upload: read-only")
        assertFalse(g.correct(second.id, LogSpec(3.0)))
        assertFalse(g.discard(second.id))
        w.syncNow()
        assertEquals(SaveStatus.Uploaded, g.sync)
        assertEquals(2, w.api.requests.filter { it.url.endsWith("/items") }.sumOf { (w.api.body(it)["items"] as List<*>).size })
    }
}

/** `ScannedLog.confidence` and `photoReference` (the log's detector score and its durable photo reference). */
class LogPhotoReferenceTest {
    private val worlds = ArrayList<FrontWorld>()

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    @Test
    fun aLogCarriesTheDetectorScoreAndAPhotoReferenceWithoutAnImageIdUntilUploaded() {
        val w = FrontWorld().also { worlds += it }
        val g = w.engine.group("load_1", "Load 1", GroupKind.Container)
        val pass = w.pass(g, ScanMode.QrScale)
        assertIs<CaptureOutcome.Accepted>(pass.measure("T1"))
        val log = g.logs.single()
        assertNull(log.confidence, "the shared test estimate carries no score")
        val ref = assertNotNull(log.photoReference)
        assertNull(ref.imageId, "not uploaded yet")
        // DetectedLog(0.1, 0.1, 0.8, 0.78): the upright box is x = 1 - maxY, y = minX, w = h, h = w.
        assertEquals(0.12, ref.region.x, 1e-9)
        assertEquals(0.1, ref.region.y, 1e-9)
        assertEquals(0.78, ref.region.width, 1e-9)
        assertEquals(0.8, ref.region.height, 1e-9)
    }

    @Test
    fun theScoreOfTheMeasuredBoxReachesTheScannedLog() {
        val w = FrontWorld().also { worlds += it }
        val g = w.engine.group("load_2", "Load 2", GroupKind.Container)
        val pass = w.pass(g, ScanMode.QrScale)
        val scored = FrontWorld.estimate("T2").copy(detectionConfidence = 0.73)
        assertIs<CaptureOutcome.Accepted>(pass.coordinator.acceptMeasurement(scored, g.attributes, null))
        g.reload()
        assertEquals(0.73, g.logs.single().confidence)
    }

    @Test
    fun theReferenceNamesTheImageOnceItIsUploaded() {
        val x = FrontWorld.estimate("T3").let { com.timbereye.sync.JournalMeasurement.from("m", it, null, 1L) }
        val before = photoReference(x, null)!!
        assertNull(before.imageId)
        val after = photoReference(x, "img_123")!!
        assertEquals("img_123", after.imageId)
        assertEquals(before.region, after.region)
    }
}
