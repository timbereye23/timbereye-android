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

import com.timbereye.capture.DetectedLog
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.LocationFix
import com.timbereye.capture.LogEstimate
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRCountIntent
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.TagRead
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The scenarios of the Swift `JournalTests` (and the journal format specification section 9), on the Kotlin journal. */
class JournalTest {
    private lateinit var root: File

    class Clock { var now = 1_795_000_000_000L; fun advance(seconds: Long) { now += seconds * 1000 } }

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("te-journal-").toFile()
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun jpeg(n: Int = 64): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(n) { (it % 251).toByte() }

    private fun image(n: Int = 64, kind: ImageKind = ImageKind.LOG_END, w: Int = 10, h: Int = 10, source: String? = null, region: NormalizedRect? = null) =
        ImageDraft(jpeg(n), w, h, kind, source, region)

    private fun estimate(payload: String = "TE-1"): LogEstimate {
        val tag = TagRead(payload, topLeft = NormalizedPoint(0.45, 0.55), topRight = NormalizedPoint(0.55, 0.55), bottomRight = NormalizedPoint(0.55, 0.45), bottomLeft = NormalizedPoint(0.45, 0.45))
        val log = DetectedLog(NormalizedRect(0.1, 0.1, 0.8, 0.78), PixelSize(900.0, 900.0))
        return QRScaleEstimator.estimate(log, tag)
    }

    private fun item(payload: String = "TE-1") = ItemDraft.of(estimate(payload), ItemAttributes())

    private fun open(clock: Clock, faults: Set<JournalFaultPoint> = emptySet()) = Journal(root, { clock.now }, faults)

    private fun draft() = ScanDraft(
        method = ScanMethod.QR_SCALE, groupId = "grp_7Qx", attributes = ItemAttributes("okoume", 5.8),
        location = LocationFix(-0.8037, 11.6094, 5.0, 1_795_000_000_000L),
        device = DeviceInfo("android", "Pixel 6a", "Android 14"), appVersion = "3.4.0",
        detector = ModelDescriptor("stub", "1"), metadata = mapOf("containerNumber" to "MSKU1234565"),
    )

    @Test
    fun roundTripAndEnumerationAfterRelaunch() {
        val clock = Clock()
        var j: Journal? = open(clock)
        val scan = j!!.createScan(draft())
        clock.advance(1)
        val frameId = j.addGroupImage(scan.clientId, image(64, ImageKind.FRAME, 1600, 1200))
        val e = estimate()
        val itemId = j.addItem(scan.clientId, ItemDraft.of(e, ItemAttributes("okoume", 5.8)),
            image(80, ImageKind.LOG_END, 640, 640, frameId, NormalizedRect(0.4, 0.3, 0.2, 0.27)))
        j.endScan(scan.clientId)
        val before = j.manifest(scan.clientId)
        j = null

        val reopened = open(clock)
        assertEquals(RecoveryReport(), reopened.recovery)
        val after = reopened.manifest(scan.clientId)
        assertEquals(before, after)
        assertEquals(1, after.items.size)
        assertEquals(itemId, after.items[0].clientId)
        assertEquals("TE-1", after.items[0].tag?.payload)
        assertEquals(62.0, after.items[0].tag?.sideMm)
        assertEquals(e.diameterOneMeters, after.items[0].measurement?.diameterOneM)
        assertEquals("stub", after.items[0].measurement?.detector?.id)
        assertEquals(2, after.images.size)
        assertEquals(frameId, after.images[1].sourceImageClientId)
        assertEquals(ScanState.CAPTURED, after.state)
        assertTrue(after.isEnded)
        assertEquals(4, after.revision)
        val bytes = reopened.imageFile(scan.clientId, after.images[1].clientId).readBytes()
        assertContentEquals(jpeg(80), bytes)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(digest, after.images[1].sha256)
        assertEquals(bytes.size, after.images[1].byteCount)
    }

    @Test
    fun onDiskFormatIsSnakeCaseAndVersioned() {
        val clock = Clock()
        val j = open(clock)
        val scan = j.createScan(draft())
        j.addItem(scan.clientId, item(), image())
        @Suppress("UNCHECKED_CAST")
        val obj = Json.parse(File(root, "scans/${scan.clientId}/manifest.json").readText()) as Map<String, Any?>
        assertEquals("timbereye.journal.scan", obj["format"])
        assertEquals(1L, obj["version"])
        assertEquals("captured", obj["state"])
        @Suppress("UNCHECKED_CAST")
        val scanObj = obj["scan"] as Map<String, Any?>
        assertEquals("2026-11-18T11:06:40.000Z", scanObj["started_at"])
        assertNotNull(scanObj["group_id"])
        assertEquals(listOf(mapOf("key" to "containerNumber", "value" to "MSKU1234565")), scanObj["metadata"])
        @Suppress("UNCHECKED_CAST")
        val it0 = (obj["items"] as List<Map<String, Any?>>).first()
        @Suppress("UNCHECKED_CAST")
        val m = it0["measurement"] as Map<String, Any?>
        assertNotNull(m["diameter_one_m"])
        assertEquals("device_estimate", m["stage"])
        @Suppress("UNCHECKED_CAST")
        val img = (obj["images"] as List<Map<String, Any?>>).first()
        assertEquals("images/${img["client_id"]}.jpg", img["file"])
        @Suppress("UNCHECKED_CAST")
        val marker = Json.parse(File(root, "journal.json").readText()) as Map<String, Any?>
        assertEquals("timbereye.journal", marker["format"])
        assertEquals(1L, marker["version"])
    }

    @Test
    fun noSecretsInManifest() {
        val clock = Clock()
        val j = open(clock)
        val scan = j.createScan(draft())
        j.addItem(scan.clientId, item(), image())
        j.endScan(scan.clientId)
        j.transition(scan.clientId, ScanState.SYNCING)
        j.updateSync(scan.clientId) { it.copy(serverScanId = "scn_9a2Lk") }
        val text = File(root, "scans/${scan.clientId}/manifest.json").readText()
        fun keys(any: Any?): List<String> = when (any) {
            is Map<*, *> -> any.keys.map { it as String } + any.values.flatMap(::keys)
            is List<*> -> any.flatMap(::keys)
            else -> emptyList()
        }
        val all = keys(Json.parse(text)).map { it.lowercase() }
        for (banned in listOf("token", "secret", "password", "authorization", "api_key", "bearer", "credential", "cookie")) {
            assertFalse(all.any { it.contains(banned) }, "manifest key contains $banned")
        }
        assertFalse(text.contains("te_live_"))
    }

    @Test
    fun crashAfterImageBeforeManifestKeepsEarlierCaptures() {
        val clock = Clock()
        val j = open(clock)
        val scan = j.createScan(draft())
        for (k in 0 until 2) j.addItem(scan.clientId, item("TE-$k"), image())
        val crashing = open(clock, setOf(JournalFaultPoint.AFTER_IMAGE_COMMITTED))
        val ex = assertFailsWith<JournalException.InjectedCrash> { crashing.addItem(scan.clientId, item("TE-9"), image()) }
        assertEquals(JournalFaultPoint.AFTER_IMAGE_COMMITTED, ex.point)

        val reopened = open(clock)
        assertEquals(1, reopened.recovery.removedOrphanImages.size)
        val m = reopened.manifest(scan.clientId)
        assertEquals(listOf("TE-0", "TE-1"), m.items.mapNotNull { it.tag?.payload })
        val files = File(root, "scans/${scan.clientId}/images").list()!!.toSet()
        assertEquals(m.images.map { "${it.clientId}.jpg" }.toSet(), files)
    }

    @Test
    fun crashBeforeManifestRenameAndTornWrite() {
        for (fault in listOf(JournalFaultPoint.AFTER_MANIFEST_TEMP_WRITTEN, JournalFaultPoint.TORN_MANIFEST_WRITE)) {
            root.deleteRecursively()
            val clock = Clock()
            val j = open(clock)
            val scan = j.createScan(draft())
            j.addItem(scan.clientId, item("TE-0"), image())
            val crashing = open(clock, setOf(fault))
            val ex = assertFailsWith<JournalException.InjectedCrash> { crashing.addItem(scan.clientId, item("TE-1"), image()) }
            assertEquals(fault, ex.point)
            val reopened = open(clock)
            assertEquals(1, reopened.recovery.removedTemporaryFiles.size, "$fault")
            assertEquals(1, reopened.recovery.removedOrphanImages.size, "$fault")
            assertTrue(reopened.recovery.damagedScans.isEmpty())
            val m = reopened.manifest(scan.clientId)
            assertEquals(listOf("TE-0"), m.items.mapNotNull { it.tag?.payload }, "$fault")
            // The journal keeps working after recovery.
            reopened.addItem(scan.clientId, item("TE-2"))
            assertEquals(listOf("TE-0", "TE-2"), reopened.manifest(scan.clientId).items.mapNotNull { it.tag?.payload })
        }
    }

    @Test
    fun damagedManifestIsReportedAndLeftInPlace() {
        val clock = Clock()
        val j = open(clock)
        val good = j.createScan(draft())
        val bad = j.createScan(draft())
        val path = File(root, "scans/${bad.clientId}/manifest.json")
        path.writeText("{\"format\": \"timbereye.journal.scan\", \"vers")
        val reopened = open(clock)
        assertEquals(listOf(bad.clientId), reopened.recovery.damagedScans)
        assertEquals(listOf(good.clientId), reopened.scans().map { it.clientId })
        assertTrue(path.exists())
    }

    @Test
    fun stateMachine() {
        val clock = Clock()
        val j = open(clock)
        val id = j.createScan(draft()).clientId
        assertFailsWith<JournalException.IllegalTransition> { j.transition(id, ScanState.SYNCED) }
        assertFailsWith<JournalException.ScanNotEnded> { j.transition(id, ScanState.SYNCING) }
        j.endScan(id)
        assertFailsWith<JournalException.ScanEnded> { j.addItem(id, ItemDraft()) }
        j.transition(id, ScanState.SYNCING)
        assertFailsWith<JournalException.ScanNotWritable> { j.addItem(id, ItemDraft()) }
        j.transition(id, ScanState.CAPTURED, "network lost")
        var m = j.manifest(id)
        assertEquals("network lost", m.sync.lastError)
        j.transition(id, ScanState.SYNCING)
        j.transition(id, ScanState.SYNCED)
        assertFailsWith<JournalException.IllegalTransition> { j.transition(id, ScanState.CAPTURED) }
        j.transition(id, ScanState.REFINED)
        m = j.manifest(id)
        assertEquals(listOf(ScanState.CAPTURED, ScanState.SYNCING, ScanState.CAPTURED, ScanState.SYNCING, ScanState.SYNCED, ScanState.REFINED), m.stateHistory.map { it.state })
        assertEquals(2, m.sync.attempts)
        assertNotNull(m.sync.refinedAtMillis)
        for (s in ScanState.entries) assertFalse(ScanState.REFINED.canTransitionTo(s))
    }

    @Test
    fun interruptedSyncIsResumedFirst() {
        val clock = Clock()
        var j: Journal? = open(clock)
        val a = j!!.createScan(draft())
        clock.advance(10)
        val b = j.createScan(draft())
        clock.advance(10)
        val open3 = j.createScan(draft())
        j.endScan(a.clientId)
        j.endScan(b.clientId)
        j.transition(b.clientId, ScanState.SYNCING)
        j.updateSync(b.clientId) { it.copy(serverScanId = "scn_1", itemsPosted = listOf("x")) }
        j = null
        val reopened = open(clock)
        assertEquals(listOf(b.clientId), reopened.recovery.interruptedSyncs)
        val pending = reopened.pendingSync().map { it.clientId }
        assertEquals(listOf(b.clientId, a.clientId), pending)
        assertFalse(pending.contains(open3.clientId))
        val mb = reopened.manifest(b.clientId)
        assertEquals("scn_1", mb.sync.serverScanId)
        assertEquals(listOf("x"), mb.sync.itemsPosted)
    }

    @Test
    fun retention() {
        val clock = Clock()
        val j = open(clock)
        val id = j.createScan(draft()).clientId
        j.addItem(id, item("A"), image(w = 1, h = 1))
        j.addItem(id, item("B"), image(w = 1, h = 1))
        j.endScan(id)
        var m = j.manifest(id)
        val imgA = m.images[0].clientId
        val imgB = m.images[1].clientId
        j.transition(id, ScanState.SYNCING)
        j.markImage(id, imgA, UploadStatus.CONFIRMED, "img_A")
        j.markImage(id, imgB, UploadStatus.UPLOADED, "img_B")
        val policy = RetentionPolicy(imageGracePeriodMillis = 3_600_000, scanRetentionMillis = 86_400_000)
        var r = j.applyRetention(policy)
        assertEquals(RetentionReport(), r)
        clock.advance(3600)
        r = j.applyRetention(policy)
        assertEquals(listOf(imgA), r.deletedImageFiles)
        assertFalse(j.imageFile(id, imgA).exists())
        assertTrue(j.imageFile(id, imgB).exists())
        m = j.manifest(id)
        assertNotNull(m.images[0].localDeletedAtMillis)
        // A syncing scan is never deleted, however old.
        clock.advance(10 * 86400)
        r = j.applyRetention(policy)
        assertTrue(r.deletedScans.isEmpty())
        j.transition(id, ScanState.SYNCED)
        j.transition(id, ScanState.REFINED)
        clock.advance(86399)
        r = j.applyRetention(policy)
        assertTrue(r.deletedScans.isEmpty())
        clock.advance(1)
        r = j.applyRetention(policy)
        assertEquals(listOf(id), r.deletedScans)
        assertFalse(File(root, "scans/$id").exists())
        assertTrue(j.scans().isEmpty())
        // Reopening reports a clean journal; the image deleted by retention is not "missing".
        assertEquals(RecoveryReport(), open(clock).recovery)
    }

    @Test
    fun retentionCrashBetweenManifestAndFileDelete() {
        val clock = Clock()
        val j = open(clock)
        val id = j.createScan(draft()).clientId
        j.addItem(id, item(), image(w = 1, h = 1))
        j.endScan(id)
        val img = j.manifest(id).images[0].clientId
        j.markImage(id, img, UploadStatus.CONFIRMED)
        clock.advance(8 * 86400)
        j.applyRetention(RetentionPolicy())
        // Simulate the file surviving (crash after the manifest write, before removal).
        j.imageFile(id, img).writeBytes(jpeg())
        val reopened = open(clock)
        assertFalse(reopened.imageFile(id, img).exists())
        assertTrue(reopened.recovery.missingImages.isEmpty())
    }

    @Test
    fun deleteAndTrashRecovery() {
        val clock = Clock()
        val j = open(clock)
        val id = j.createScan(draft()).clientId
        j.deleteScan(id)
        assertTrue(j.scans().isEmpty())
        assertFailsWith<JournalException.UnknownScan> { j.deleteScan(id) }
        // A crash after the rename into trash leaves a directory there; opening purges it.
        val trash = File(root, "trash/leftover")
        assertTrue(trash.mkdirs())
        open(clock)
        assertFalse(trash.exists())
    }

    @Test
    fun rejectsNonJpegAndFutureVersions() {
        val clock = Clock()
        val j = open(clock)
        val id = j.createScan(draft()).clientId
        assertFailsWith<JournalException.NotJpeg> {
            j.addItem(id, ItemDraft(), ImageDraft(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47), 1, 1, ImageKind.LOG_END))
        }
        File(root, "journal.json").writeText("{\"format\":\"timbereye.journal\",\"version\":2}")
        val ex = assertFailsWith<JournalException.UnsupportedVersion> { open(clock) }
        assertEquals(2, ex.version)
    }

    @Test
    fun futureScanVersionRefusesToOpen() {
        val clock = Clock()
        val j = open(clock)
        val id = j.createScan(draft()).clientId
        val f = File(root, "scans/$id/manifest.json")
        f.writeText(f.readText().replace("\"version\": 1", "\"version\": 7"))
        assertFailsWith<JournalException.UnsupportedVersion> { open(clock) }
    }

    @Test
    fun qrCountObservations() {
        val clock = Clock()
        val j = open(clock)
        val id = j.createScan(ScanDraft(ScanMethod.QR_COUNT, QRCountIntent.VERIFY, "grp_1")).clientId
        j.recordObservations(id, listOf("A", "B", ""))
        j.recordObservations(id, listOf("B"))
        val m = j.manifest(id)
        assertEquals(listOf("A", "B"), m.observations.map { it.payload })
        assertEquals(listOf(1, 2), m.observations.map { it.sightings })
        assertEquals(QRCountIntent.VERIFY, m.scan.intent)
    }

    @Test
    fun isoDatesRoundTripAndAcceptForms() {
        for (ms in listOf(0L, 1_795_000_000_123L, 951_782_400_000L /* 2000-02-29 */, -1L, 4_102_444_799_999L)) {
            assertEquals(ms, IsoDates.parse(IsoDates.format(ms)))
        }
        assertEquals("2026-11-22T07:08:09.123Z", IsoDates.format(IsoDates.parse("2026-11-22T07:08:09.123Z")!!))
        assertEquals(IsoDates.parse("2026-11-22T07:08:09Z"), IsoDates.parse("2026-11-22T07:08:09.000Z"))
        assertEquals(IsoDates.parse("2026-11-22T07:08:09Z"), IsoDates.parse("2026-11-22T08:08:09+01:00"))
        assertEquals(null, IsoDates.parse("yesterday"))
    }
}
