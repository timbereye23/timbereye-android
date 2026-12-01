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
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A worker's correction (species, length, grade) and discard of an item while its scan is open, as Swift's
 * `Journal.updateItemAttributes` and `removeItem`: durable, never touching a measurement, refused once the
 * scan is ended (it then belongs to upload).
 */
class ItemEditTest {
    private val world = SyncWorld()

    @AfterTest
    fun cleanup() = world.cleanup()

    private fun openScan(j: Journal): Pair<String, List<String>> {
        val m = j.createScan(ScanDraft(ScanMethod.QR_SCALE, groupId = "grp_7QxV3m", attributes = ItemAttributes("PIRA", 5.8, null)))
        val items = (1..3).map { n -> j.addItem(m.clientId, ItemDraft.of(world.estimate("TE-$n"), ItemAttributes("PIRA", 5.8, null)), ImageDraft(world.jpeg(500, n), 600, 600, ImageKind.LOG_END)) }
        return m.clientId to items
    }

    @Test
    fun aCorrectionChangesOnlyTheAttributesAndSurvivesAReopen() {
        val j = world.journal()
        val (scan, items) = openScan(j)
        val before = j.manifest(scan).items[1]
        j.updateItemAttributes(scan, items[1], ItemAttributes("PITA", 11.8, "B"))
        j.updateItemAttributes(scan, items[1], ItemAttributes("PITA", 11.8, "B")) // a replay is harmless
        val after = Journal(world.root, world.clock::read).manifest(scan).items[1]
        assertEquals(JournalAttributes("PITA", 11.8, "B"), after.attributes)
        assertEquals(before.measurement, after.measurement, "the measurement is untouched")
        assertEquals(before.tag, after.tag)
        assertEquals(before.imageClientId, after.imageClientId)
        assertFailsWith<JournalException.UnknownItem> { j.updateItemAttributes(scan, "nope", ItemAttributes()) }
    }

    @Test
    fun aDiscardRemovesTheItemAndItsImageAndAReplayIsRefused() {
        val j = world.journal()
        val (scan, items) = openScan(j)
        val image = j.manifest(scan).items[0].imageClientId!!
        j.removeItem(scan, items[0])
        assertFalse(j.imageFile(scan, image).exists())
        assertFailsWith<JournalException.UnknownItem> { j.removeItem(scan, items[0]) }
        val reopened = Journal(world.root, world.clock::read)
        assertEquals(items.drop(1), reopened.manifest(scan).items.map { it.clientId })
        assertTrue(reopened.manifest(scan).images.none { it.clientId == image })
        assertTrue(reopened.recovery.removedOrphanImages.isEmpty())
    }

    @Test
    fun aCrashBetweenWriteAndApplyLeavesTheItemAsItWas() {
        val (scan, items) = openScan(world.journal())
        for (fault in listOf(JournalFaultPoint.AFTER_MANIFEST_TEMP_WRITTEN, JournalFaultPoint.TORN_MANIFEST_WRITE)) {
            val crashing = Journal(world.root, world.clock::read, setOf(fault))
            assertIs<JournalException.InjectedCrash>(runCatching { crashing.updateItemAttributes(scan, items[2], ItemAttributes("X", 1.0, null)) }.exceptionOrNull())
            assertIs<JournalException.InjectedCrash>(runCatching { crashing.removeItem(scan, items[2]) }.exceptionOrNull())
            val reopened = Journal(world.root, world.clock::read)
            val item = reopened.manifest(scan).items.single { it.clientId == items[2] }
            assertEquals(JournalAttributes("PIRA", 5.8, null), item.attributes, "$fault: the old manifest stands")
            assertTrue(reopened.imageFile(scan, item.imageClientId!!).exists(), "$fault: the image is kept while the manifest names it")
            assertTrue(reopened.recovery.removedTemporaryFiles.isNotEmpty(), "$fault: the interrupted write is cleaned up")
        }
    }

    @Test
    fun aCrashAfterTheDiscardIsAppliedButBeforeTheFileIsGoneLeavesAnOrphanRecoveryRemoves() {
        val j = world.journal()
        val (scan, items) = openScan(j)
        val image = j.manifest(scan).items[0].imageClientId!!
        val bytes = j.imageFile(scan, image).readBytes()
        j.removeItem(scan, items[0])
        // The process died between the manifest commit and the file delete: the bytes are still there.
        File(j.imageFile(scan, image).path).writeBytes(bytes)
        val reopened = Journal(world.root, world.clock::read)
        assertEquals(listOf("$scan/images/$image.jpg"), reopened.recovery.removedOrphanImages)
        assertFalse(reopened.imageFile(scan, image).exists())
    }

    @Test
    fun discardThenRestartThenSyncUploadsOnlyWhatIsLeftWithTheCorrection() {
        val j = world.journal()
        val (scan, items) = openScan(j)
        j.removeItem(scan, items[0])
        j.updateItemAttributes(scan, items[1], ItemAttributes("PITA", 11.8, "B"))
        j.endScan(scan)
        assertFailsWith<JournalException.ScanEnded> { j.updateItemAttributes(scan, items[2], ItemAttributes("X", null, null)) }
        assertFailsWith<JournalException.ScanEnded> { j.removeItem(scan, items[2]) }

        val reopened = Journal(world.root, world.clock::read)
        val server = FakeServer()
        assertIs<ScanSyncResult.Synced>(world.engine(reopened, server).syncScan(scan))
        assertEquals(listOf(items[1], items[2]), server.items.values.map { it.clientId })
        val corrected = server.items.values.first().body
        assertEquals("PITA", corrected["species"])
        val length = corrected["length"] as Map<*, *>
        assertEquals(11.8, length["value_m"])
        assertEquals("operator", length["source"], "a corrected length is the worker's, not the group default")
        assertEquals(2, server.images.values.count { it.subject == "item" }, "the discarded log's image is not uploaded")
    }
}
