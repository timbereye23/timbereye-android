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
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.TagRead
import com.timbereye.sync.ImageDraft
import com.timbereye.sync.ImageKind
import com.timbereye.sync.Journal
import com.timbereye.sync.JournalAttributes
import com.timbereye.sync.ScanDraft
import com.timbereye.sync.ScanMethod
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The coordinator's correct and discard (Swift `CaptureCoordinator.correct` / `discard`): journal first, measurement untouched. */
class CorrectionTest {
    private val dir = Files.createTempDirectory("te-correct").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())

    private fun estimate(payload: String) = QRScaleEstimator.estimate(
        DetectedLog(NormalizedRect(0.05, 0.05, 0.9, 0.9), PixelSize(1000.0, 1000.0)),
        TagRead(payload, "qr", NormalizedPoint(0.45, 0.55), NormalizedPoint(0.55, 0.55), NormalizedPoint(0.55, 0.45), NormalizedPoint(0.45, 0.45)),
    )

    @Test
    fun correctAndDiscardGoThroughTheJournalAndADiscardFreesTheTag() {
        val journal = Journal(dir)
        val c = CaptureCoordinator(JournalCaptureStore(journal) { 10L shl 30 })
        val scan = assertIs<CaptureOutcome.Accepted>(c.start(ScanDraft(ScanMethod.QR_SCALE))).clientId
        val a = assertIs<CaptureOutcome.Accepted>(c.acceptMeasurement(estimate("TE-1"), ItemAttributes("PIRA", 5.8, null), ImageDraft(jpeg, 10, 10, ImageKind.LOG_END))).clientId
        val b = assertIs<CaptureOutcome.Accepted>(c.acceptMeasurement(estimate("TE-2"), ItemAttributes("PIRA", 5.8, null), null)).clientId
        val measurement = journal.manifest(scan).items.first().measurement

        assertIs<CaptureOutcome.Accepted>(c.correct(a, ItemAttributes("PITA", 3.9, "A")))
        assertEquals(JournalAttributes("PITA", 3.9, "A"), journal.manifest(scan).items.first().attributes)
        assertEquals(measurement, journal.manifest(scan).items.first().measurement, "diameters and scale are read-only")

        assertTrue(!c.isTagUnused("TE-1"))
        assertIs<CaptureOutcome.Accepted>(c.discard(a))
        assertEquals(listOf(b), journal.manifest(scan).items.map { it.clientId })
        assertEquals(1, (c.state as CoordinatorState.Active).accepted)
        assertTrue(c.isTagUnused("TE-1"), "the tag may measure a log again")
        assertTrue(!c.isTagUnused("TE-2"))
        assertEquals(CaptureOutcome.Refused(RefusalReason.WRONG_MODE), c.discard(a), "already discarded")

        // Once the scan is ended it belongs to upload: nothing can be changed.
        c.end()
        assertEquals(CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN), c.correct(b, ItemAttributes("X", null, null)))
        assertEquals(CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN), c.discard(b))
    }

    @Test
    fun aCountedTagIsNotAnItemAndCannotBeCorrected() {
        val c = CaptureCoordinator(JournalCaptureStore(Journal(dir)) { 10L shl 30 })
        c.start(ScanDraft(ScanMethod.QR_COUNT))
        val t = assertIs<CaptureOutcome.Accepted>(c.acceptTags(listOf("T1"))).clientId
        assertEquals(CaptureOutcome.Refused(RefusalReason.WRONG_MODE), c.correct(t, ItemAttributes("X", null, null)))
    }
}
