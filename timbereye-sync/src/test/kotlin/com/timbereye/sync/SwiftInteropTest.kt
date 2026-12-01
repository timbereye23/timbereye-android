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

import com.timbereye.capture.DetectedLog
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.TagRead
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Interoperability with the Swift journal. `src/test/resources/swift-journal` was produced by the
 * real Swift implementation (`Journal` from the Swift SDK, run with `swift test` from a scratch copy
 * with a one-off generator test; see the Android SDK). Three scans: an ended
 * `captured` scan with a group image, an item and its image, a `syncing` `qr_count` scan with
 * observations, and an open scan.
 */
class SwiftInteropTest {
    private lateinit var work: File

    @BeforeTest
    fun setUp() {
        work = Files.createTempDirectory("te-interop-").toFile()
        val src = File(javaClass.getResource("/swift-journal")!!.toURI())
        src.copyRecursively(File(work, "journal"))
    }

    @AfterTest
    fun tearDown() {
        work.deleteRecursively()
    }

    private val root get() = File(work, "journal")
    private val clockMs = 1_795_000_100_000L

    private fun normalise(v: Any?): Any? = when (v) {
        is Map<*, *> -> v.entries.filter { it.value != null }.associate { it.key as String to normalise(it.value) }
        is List<*> -> v.map(::normalise)
        is Long -> v.toDouble()
        else -> v
    }

    @Test
    fun opensSwiftJournalAndReportsWhatSwiftWouldReport() {
        val j = Journal(root, { clockMs })
        val summary = File(javaClass.getResource("/swift-journal-summary.txt")!!.toURI()).readText().lines().filter { it.isNotBlank() }
        // Swift's summary lists scans oldest first, as `scans()` does.
        val ours = j.scans().map { "${it.clientId} ${it.state.raw} rev=${it.revision} items=${it.items.size} images=${it.images.size} obs=${it.observations.size} ended=${it.isEnded}" }
        assertEquals(summary, ours)
        // The Swift journal has exactly one interrupted sync and nothing to repair.
        assertEquals(1, j.recovery.interruptedSyncs.size)
        assertEquals(RecoveryReport(interruptedSyncs = j.recovery.interruptedSyncs), j.recovery)
        assertEquals(listOf("syncing"), j.recovery.interruptedSyncs.map { j.manifest(it).state.raw })
    }

    @Test
    fun swiftManifestContentIsDecodedFaithfully() {
        val j = Journal(root, { clockMs })
        val m = j.scans().first { it.items.isNotEmpty() }
        assertEquals(ScanMethod.QR_SCALE, m.scan.method)
        assertEquals("grp_7Qx", m.scan.groupId)
        assertEquals(DeviceInfo("ios", "iPhone15,2", "iOS 18.1"), m.scan.device)
        assertEquals(SDKInfo("timbereye-swift", "0.1.0-phase-a"), m.scan.sdk)
        assertEquals(1_795_000_000_000L, m.scan.location!!.capturedAtMillis)
        assertEquals(-0.8037, m.scan.location!!.lat)
        assertEquals(listOf(MetadataEntry("a", "b"), MetadataEntry("containerNumber", "MSKU1234565")), m.scan.metadata)
        assertEquals(1_795_000_001_000L, m.scan.endedAtMillis)
        val item = m.items.single()
        assertEquals("TE-1", item.tag!!.payload)
        assertEquals(62.0, item.tag!!.sideMm)
        val group = m.images.first { it.subject == ImageSubject.GROUP }
        assertEquals(UploadStatus.CONFIRMED, group.upload.status)
        assertEquals("img_abc", group.upload.serverId)
        val itemImg = m.images.first { it.subject == ImageSubject.ITEM }
        assertEquals(group.clientId, itemImg.sourceImageClientId)
        assertEquals(listOf(0.4, 0.3, 0.2, 0.27), itemImg.region)
        // Image files and hashes the Swift side wrote verify under the Kotlin reader.
        for (img in m.images) {
            val bytes = j.imageFile(m.clientId, img.clientId).readBytes()
            assertEquals(img.byteCount, bytes.size)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(img.sha256, digest)
        }
        // The measurement Swift computed is bit-identical to what the Kotlin engine computes.
        val tag = TagRead("TE-1", topLeft = NormalizedPoint(0.45, 0.55), topRight = NormalizedPoint(0.55, 0.55), bottomRight = NormalizedPoint(0.55, 0.45), bottomLeft = NormalizedPoint(0.45, 0.45))
        val e = QRScaleEstimator.estimate(DetectedLog(NormalizedRect(0.1, 0.1, 0.8, 0.78), PixelSize(900.0, 900.0)), tag)
        val swift = item.measurement!!
        assertEquals(e.diameterOneMeters, swift.diameterOneM)
        assertEquals(e.diameterTwoMeters, swift.diameterTwoM)
        assertEquals(e.scale.metersPerUnit, swift.scale.metersPerUnit)
        assertEquals(e.tagCorners.map { listOf(it.x, it.y) }, swift.points.tagCorners)
        assertEquals(e.diameterLines.one.map { listOf(it.x, it.y) }, swift.points.diameterOne)
    }

    @Test
    fun kotlinReencodingOfEverySwiftManifestIsEqualInMeaning() {
        for (dir in File(root, "scans").listFiles()!!) {
            val text = File(dir, "manifest.json").readText()
            val decoded = ManifestCodec.decode(text)
            val reencoded = ManifestCodec.encode(decoded)
            assertEquals(normalise(Json.parse(text)), normalise(Json.parse(reencoded)), dir.name)
            assertEquals(decoded, ManifestCodec.decode(reencoded))
        }
    }

    @Test
    fun kotlinContinuesWorkingOnASwiftJournalAndLeavesItReadable() {
        val j = Journal(root, { clockMs })
        val open = j.scans().first { !it.isEnded }
        val tag = TagRead("TE-K", topLeft = NormalizedPoint(0.45, 0.55), topRight = NormalizedPoint(0.55, 0.55), bottomRight = NormalizedPoint(0.55, 0.45), bottomLeft = NormalizedPoint(0.45, 0.45))
        val est = QRScaleEstimator.estimate(DetectedLog(NormalizedRect(0.1, 0.1, 0.8, 0.78), PixelSize(900.0, 900.0)), tag)
        j.addItem(open.clientId, com.timbereye.sync.ItemDraft.of(est, ItemAttributes("okoume", 5.8)),
            ImageDraft(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3), 64, 64, ImageKind.LOG_END))
        j.endScan(open.clientId)
        // A scan created wholly by Kotlin, with every optional field the format has.
        val own = j.createScan(ScanDraft(
            method = ScanMethod.QR_COUNT, intent = com.timbereye.capture.QRCountIntent.ADD, groupId = "grp_k",
            attributes = ItemAttributes("okoume", 5.8, "A"), location = com.timbereye.capture.LocationFix(-0.8, 11.6, 4.5, clockMs),
            device = DeviceInfo("android", "Pixel 6a", "Android 14"), appVersion = "1.0.0",
            detector = com.timbereye.capture.ModelDescriptor("tflite-logs", "2", "ab".repeat(32), "Apache-2.0"),
            metadata = mapOf("z" to "last", "a" to "first \"quoted\" \u00e9\u00e8 \n"),
        ))
        j.recordObservations(own.clientId, listOf("T1", "T2", "T1"))
        j.endScan(own.clientId)
        // Resume the interrupted Swift sync: syncing -> synced.
        val syncing = j.scans().first { it.state == ScanState.SYNCING }
        j.transition(syncing.clientId, ScanState.SYNCED)
        val again = Journal(root, { clockMs })
        assertEquals(RecoveryReport(), again.recovery)
        assertEquals(ScanState.SYNCED, again.manifest(syncing.clientId).state)
        assertEquals(listOf("TE-K"), again.manifest(open.clientId).items.mapNotNull { it.tag?.payload })
        assertEquals("first \"quoted\" \u00e9\u00e8 \n", again.manifest(own.clientId).scan.metadata.first().value)
        // Optionally leave the result where the Swift side can read it back (see the design notes).
        System.getProperty("timbereye.interop.out")?.let { out ->
            File(out).deleteRecursively()
            root.copyRecursively(File(out))
        }
        assertTrue(File(root, "journal.json").isFile)
    }
}
