// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.DetectedLog
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRCountIntent
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.TagRead
import com.timbereye.sync.ImageDraft
import com.timbereye.sync.ImageKind
import com.timbereye.sync.ItemDraft
import com.timbereye.sync.Journal
import com.timbereye.sync.JournalException
import com.timbereye.sync.JournalFaultPoint
import com.timbereye.sync.ScanDraft
import com.timbereye.sync.ScanMethod
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CaptureCoordinatorTest {
    private val dir: File = Files.createTempDirectory("te-coordinator").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())

    private fun estimate(payload: String) = QRScaleEstimator.estimate(
        DetectedLog(NormalizedRect(0.05, 0.05, 0.9, 0.9), PixelSize(1000.0, 1000.0)),
        TagRead(payload, "qr", NormalizedPoint(0.45, 0.55), NormalizedPoint(0.55, 0.55), NormalizedPoint(0.55, 0.45), NormalizedPoint(0.45, 0.45)),
    )

    private fun image() = ImageDraft(jpeg, 1000, 1000, ImageKind.LOG_END)

    /** A store whose writes can be made to fail; every successful write is checked against what the UI was told. */
    private class Store(val journal: Journal, var free: Long = 10L shl 30) : CaptureStore {
        var failNext: Exception? = null
        private val real = JournalCaptureStore(journal) { free }

        private fun maybeFail() {
            failNext?.let { failNext = null; throw it }
        }

        override fun createScan(draft: ScanDraft): String { maybeFail(); return real.createScan(draft) }
        override fun addItem(scan: String, item: ItemDraft, image: ImageDraft?): String { maybeFail(); return real.addItem(scan, item, image) }
        override fun addGroupImage(scan: String, image: ImageDraft): String { maybeFail(); return real.addGroupImage(scan, image) }
        override fun recordObservations(scan: String, payloads: List<String>) { maybeFail(); real.recordObservations(scan, payloads) }
        override fun endScan(scan: String) { maybeFail(); real.endScan(scan) }
        override fun freeBytes(): Long = free
    }

    /** The UI listener: whenever it is told N captures were accepted, N must already be on disk. */
    private fun coordinator(store: Store, ended: MutableList<String> = ArrayList()): CaptureCoordinator =
        CaptureCoordinator(store, onScanEnded = { ended.add(it) }) { state ->
            if (state is CoordinatorState.Active) {
                val m = store.journal.manifest(state.scanId)
                val onDisk = when (state.method) {
                    ScanMethod.QR_COUNT -> m.observations.size
                    ScanMethod.PHOTO_COUNT -> m.images.size
                    else -> m.items.size
                }
                assertTrue(onDisk >= state.accepted, "UI shows ${state.accepted} but the journal holds $onDisk")
            }
        }

    @Test
    fun acceptedOnlyAfterTheJournalReturnedAndAFailedWriteLeavesTheTagFree() {
        val store = Store(Journal(dir))
        val c = coordinator(store)
        val scan = assertIs<CaptureOutcome.Accepted>(c.start(ScanDraft(ScanMethod.QR_SCALE))).clientId

        store.failNext = JournalException.Io("disk error")
        assertIs<CaptureOutcome.WriteFailed>(c.acceptMeasurement(estimate("TE-1"), ItemAttributes(), image()))
        assertEquals(0, store.journal.manifest(scan).items.size)
        assertTrue(c.isTagUnused("TE-1"), "a failed write must not consume the tag")

        assertIs<CaptureOutcome.Accepted>(c.acceptMeasurement(estimate("TE-1"), ItemAttributes(species = "PINE"), image()))
        assertEquals(1, store.journal.manifest(scan).items.size)
        assertEquals(CaptureOutcome.Refused(RefusalReason.TAG_ALREADY_USED), c.acceptMeasurement(estimate("TE-1"), ItemAttributes(), image()))
        assertEquals(1, store.journal.manifest(scan).items.size)
        assertIs<CaptureOutcome.Accepted>(c.acceptMeasurement(estimate("TE-2"), ItemAttributes(), image()))
        assertEquals(2, (c.state as CoordinatorState.Active).accepted)
    }

    /** A crash in the middle of `addItem` (image on disk, manifest not): not acknowledged, and recovery removes the orphan. */
    @Test
    fun crashMidWriteIsNeverAcknowledgedAndRecovers() {
        val crashing = Journal(dir, faults = setOf(JournalFaultPoint.AFTER_IMAGE_COMMITTED))
        val store = Store(crashing)
        val c = coordinator(store)
        val scan = (c.start(ScanDraft(ScanMethod.QR_SCALE)) as CaptureOutcome.Accepted).clientId
        val outcome = c.acceptMeasurement(estimate("TE-1"), ItemAttributes(), image())
        assertIs<CaptureOutcome.WriteFailed>(outcome)
        assertEquals(0, (c.state as CoordinatorState.Active).accepted)
        val reopened = Journal(dir)
        assertEquals(0, reopened.manifest(scan).items.size)
        assertEquals(1, reopened.recovery.removedOrphanImages.size)
    }

    @Test
    fun storageFullIsRefusedBeforeWritingAndShownAsSuch() {
        val store = Store(Journal(dir))
        val c = coordinator(store)
        val scan = (c.start(ScanDraft(ScanMethod.QR_SCALE)) as CaptureOutcome.Accepted).clientId
        store.free = 10L * 1024 * 1024
        assertIs<CaptureOutcome.StorageFull>(c.acceptMeasurement(estimate("TE-1"), ItemAttributes(), image()))
        assertEquals(0, store.journal.manifest(scan).items.size)
        assertEquals(StorageState.FULL, (c.state as CoordinatorState.Active).storage)
        // An I/O failure while space is low is reported as storage full too.
        store.free = 100L * 1024 * 1024
        store.failNext = JournalException.Io("ENOSPC")
        assertIs<CaptureOutcome.StorageFull>(c.acceptMeasurement(estimate("TE-1"), ItemAttributes(), image()))
        // With space again it works.
        store.free = 10L shl 30
        assertIs<CaptureOutcome.Accepted>(c.acceptMeasurement(estimate("TE-1"), ItemAttributes(), image()))
        assertEquals(StorageState.OK, (c.state as CoordinatorState.Active).storage)
    }

    @Test
    fun startRefusedWhenFull() {
        val store = Store(Journal(dir), free = 1024)
        assertIs<CaptureOutcome.StorageFull>(coordinator(store).start(ScanDraft(ScanMethod.QR_COUNT)))
        assertEquals(0, store.journal.scans().size)
    }

    @Test
    fun qrCountJournalsBeforeCountingAndRetriesAfterAFailedWrite() {
        val store = Store(Journal(dir))
        val c = coordinator(store)
        val scan = (c.start(ScanDraft(ScanMethod.QR_COUNT, intent = QRCountIntent.VERIFY)) as CaptureOutcome.Accepted).clientId
        assertIs<CaptureOutcome.Accepted>(c.acceptTags(listOf("A", "B", "")))
        assertEquals(null, c.acceptTags(listOf("A", "B")), "nothing new")
        store.failNext = JournalException.Io("disk error")
        assertIs<CaptureOutcome.WriteFailed>(c.acceptTags(listOf("C")))
        assertEquals(listOf("A", "B"), (c.state as CoordinatorState.Active).countedTags)
        assertIs<CaptureOutcome.Accepted>(c.acceptTags(listOf("B", "C")))
        assertEquals(listOf("A", "B", "C"), (c.state as CoordinatorState.Active).countedTags)
        assertEquals(listOf("A", "B", "C"), store.journal.manifest(scan).observations.map { it.payload })
        assertEquals(CaptureOutcome.Refused(RefusalReason.WRONG_MODE), c.acceptMeasurement(estimate("X"), ItemAttributes(), null))
    }

    @Test
    fun endHandsOverToSyncOnlyAfterTheJournalEndedTheScan() {
        val ended = ArrayList<String>()
        val store = Store(Journal(dir))
        val c = coordinator(store, ended)
        val scan = (c.start(ScanDraft(ScanMethod.PHOTO_COUNT)) as CaptureOutcome.Accepted).clientId
        assertIs<CaptureOutcome.Accepted>(c.acceptGroupImage(ImageDraft(jpeg, 4, 3, ImageKind.PILE)))
        store.failNext = JournalException.Io("disk error")
        assertIs<CaptureOutcome.WriteFailed>(c.end())
        assertEquals(emptyList(), ended)
        assertIs<CoordinatorState.Active>(c.state)
        assertIs<CaptureOutcome.Accepted>(c.end())
        assertEquals(listOf(scan), ended)
        assertTrue(store.journal.manifest(scan).isEnded)
        assertEquals(1, store.journal.pendingSync().size)
        assertEquals(CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN), c.acceptGroupImage(ImageDraft(jpeg, 4, 3, ImageKind.PILE)))
    }
}
