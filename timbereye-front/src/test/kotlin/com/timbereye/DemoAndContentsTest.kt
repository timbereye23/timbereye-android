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

import com.timbereye.api.HttpResponse
import com.timbereye.capture.QRCountIntent
import com.timbereye.device.CaptureCoordinator
import com.timbereye.device.CaptureOutcome
import com.timbereye.device.JournalCaptureStore
import com.timbereye.json.Json
import com.timbereye.sync.ScanDraft
import com.timbereye.sync.ScanMethod
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The demo scans into its own throwaway journal and nothing of it can reach the server or the real journal; and a
 * group's bundles and units are read from the server for display (`GET /account` `lumber`, `GET /groups/{id}/packing_list`).
 */
class DemoAndContentsTest {
    private fun json(v: Any?) = HttpResponse(200, mapOf("Content-Type" to "application/json"), Json.writeCompact(v).toByteArray())

    @Test
    fun theDemoScansIntoItsOwnJournalUploadsNothingAndIsDeletedOnLeaving() {
        val world = FrontWorld()
        assertTrue(world.configure())
        val real = world.engine
        val dir = File(world.root, "cache/TimbereyeDemo")
        val demo = DemoEngine.create(dir, DeviceEnvironment(hasCamera = true))

        // No credential, no client, no sync: nothing it holds can be sent.
        assertTrue(demo.isDemo)
        assertFalse(demo.isConfigured)
        assertNull(demo.api)
        assertNull(real.demoJournal, "an ordinary engine's scanner keeps the process's journal")
        val journal = assertNotNull(demo.demoJournal)
        assertTrue(journal.directory.canonicalPath.startsWith(dir.canonicalPath), "the demo journal is under the demo's own directory")
        assertFalse(journal.directory.canonicalPath == world.journal.directory.canonicalPath)

        // A count scan, as the scanner runs it: the existing coordinator over the journal it is given.
        val group = demo.group("MSKU1234565", "MSKU1234565", GroupKind.Container, ExistingGroupChoice.Continue)
        val coordinator = CaptureCoordinator(JournalCaptureStore(journal) { Long.MAX_VALUE })
        assertTrue(coordinator.start(ScanDraft(method = ScanMethod.QR_COUNT, intent = QRCountIntent.ADD, attributes = group.attributes, groupRef = group.groupRef)) is CaptureOutcome.Accepted)
        coordinator.acceptTags(listOf("TE-000417", "TE-000418"))
        coordinator.end()
        group.reload()
        assertEquals(2, group.logs.size)
        assertEquals(SaveStatus.SavedOnPhone, group.sync, "on this phone, never 'not connected' and never uploading")
        assertNull(group.problem)

        // The real phone is untouched: no scan in its journal, no request from the demo, nothing to upload.
        assertTrue(world.journal.scans().isEmpty())
        assertTrue(world.api.requests.isEmpty())
        assertEquals(0, real.refreshUploads().logsOnPhone)

        // The measuring modes say the demo does not measure; counting is offered.
        val choices = ScannerModel(group, ScannerOptions(), demo).choices
        assertEquals(WorkerText.DETECTOR_NOT_IN_DEMO, choices.first { it.mode == ScanMode.QrScale }.reason)
        assertEquals("The demo doesn't measure. Sign in to use it.", WorkerText.DETECTOR_NOT_IN_DEMO)
        assertTrue(choices.first { it.mode == ScanMode.QrCount }.isAvailable)
        assertEquals(WorkerText.DETECTOR_NOT_USED, ModeChoice.evaluate(ScanMode.QrScale, DetectorStatus.Off, DeviceEnvironment()).reason, "outside the demo, as before")

        DemoEngine.remove(dir)
        assertFalse(dir.exists(), "leaving the demo deletes its journal")
        world.cleanup()
    }

    @Test
    fun aDemoEngineWhoseJournalDidNotOpenNeverFallsBackToTheRealOne() {
        val root = java.nio.file.Files.createTempDirectory("te-demo-").toFile()
        val demo = DemoEngine.create(File(root, "demo"), DeviceEnvironment()) { throw java.io.IOException("disk") }
        assertFailsWith<IllegalStateException> { demo.demoJournal }
        root.deleteRecursively()
    }

    @Test
    fun theAccountSaysWhichProductsAndAGroupsBundlesAndUnitsAreReadForDisplay() {
        val world = FrontWorld()
        assertTrue(world.configure())
        val e = world.engine
        assertEquals(listOf(GroupProduct.Logs), e.credentialRights.products, "before GET /account: logs only")
        assertNull(e.refreshGroupContents("grp_1"), "a logs-only organisation is not asked for bundles")

        world.api.inject = { r ->
            val path = r.url.removePrefix(BASE).substringBefore('?')
            when {
                path == "/account" -> json(
                    mapOf(
                        "object" to "account", "key" to mapOf("kind" to "device", "spec" to "write"),
                        "lumber" to mapOf("enabled" to true, "products" to listOf("lumber", "panel"), "photos_required" to false),
                    ),
                )
                path == "/groups/grp_1/packing_list" -> json(
                    mapOf(
                        "object" to "packing_list", "group_id" to "grp_1",
                        "bundles" to listOf(
                            mapOf("group_id" to "grp_b1", "product" to "lumber", "number" to "B-01", "pieces" to 43L, "board_feet" to 514L, "m3" to 1.213, "revision" to 2L),
                            mapOf("group_id" to "grp_u1", "product" to "panel", "number" to "U-01", "pieces" to 50L, "m2" to 148.84, "m3" to 2.679, "panel_type" to "plywood", "revision" to 1L),
                        ),
                    ),
                )
                path == "/groups/grp_b1/images" -> json(
                    mapOf(
                        "object" to "list", "has_more" to false,
                        "data" to listOf(
                            mapOf("id" to "img_1", "kind" to "bundle_end", "status" to "uploaded", "download_url" to "https://files.test/1"),
                            mapOf("id" to "img_2", "kind" to "frame", "status" to "uploaded"),
                        ),
                    ),
                )
                path == "/groups/grp_u1/images" -> json(mapOf("object" to "list", "has_more" to false, "data" to emptyList<Any>()))
                else -> null
            }
        }
        e.refreshKeyRights()
        assertEquals(listOf(GroupProduct.Logs, GroupProduct.Lumber, GroupProduct.Panels), e.credentialRights.products)
        assertEquals(e.credentialRights.products, world.relaunch().engine.credentialRights.products, "kept across a relaunch")

        val c = assertNotNull(e.refreshGroupContents("grp_1"))
        assertEquals(listOf("B-01"), c.bundles.map { it.title })
        assertEquals(listOf("U-01"), c.units.map { it.title })
        assertEquals(514.0, c.bundles[0].boardFeet)
        assertEquals(listOf("img_1"), c.bundles[0].photos.map { it.id }, "a scan frame is not a bundle photo")
        assertTrue(c.units[0].photos.isEmpty(), "a unit may have no photo")
        assertEquals(c, e.groupContents("grp_1"))

        // Offline: the last answer stands.
        world.api.online = false
        assertEquals(c, e.refreshGroupContents("grp_1"))
        world.cleanup()
    }

    @Test
    fun aShipmentsPackingListKeepsItsDirectRowsApartFromThoseInItsContainersAndSharesTheServersCopy() {
        val world = FrontWorld()
        assertTrue(world.configure())
        val e = world.engine
        world.api.inject = { r ->
            val path = r.url.removePrefix(BASE).substringBefore('?')
            when {
                path == "/account" -> json(
                    mapOf(
                        "object" to "account", "key" to mapOf("kind" to "device", "spec" to "write"),
                        "lumber" to mapOf("enabled" to true, "products" to listOf("lumber", "panel"), "photos_required" to false),
                    ),
                )
                path == "/groups/grp_s/packing_list" && r.url.contains("format=pdf") ->
                    com.timbereye.api.HttpResponse(200, mapOf("Content-Type" to "application/pdf"), "%PDF-1.7\n%demo\n".toByteArray())
                path == "/groups/grp_s/packing_list" && r.url.contains("format=html") -> json(mapOf("object" to "document", "content" to "<html>PL</html>"))
                path == "/groups/grp_s/packing_list" -> json(
                    mapOf(
                        "object" to "packing_list", "group_id" to "grp_s",
                        "bundles" to listOf(
                            mapOf("group_id" to "grp_b1", "product" to "lumber", "number" to "B-01", "pieces" to 43L, "board_feet" to 514L, "m3" to 1.213, "revision" to 1L, "in_group" to null),
                            mapOf(
                                "group_id" to "grp_b2", "product" to "lumber", "number" to "B-02", "pieces" to 38L, "board_feet" to 456L, "m3" to 1.076, "revision" to 1L,
                                "in_group" to mapOf("group_id" to "grp_c1", "kind" to "container", "name" to null, "external_ref" to "TMBU4821936"),
                            ),
                        ),
                        "groups" to listOf(mapOf("group_id" to "grp_c1", "kind" to "container", "name" to null, "external_ref" to "TMBU4821936", "totals_by_product" to emptyList<Any>())),
                    ),
                )
                path == "/groups/grp_b1/images" -> json(mapOf("object" to "list", "has_more" to false, "data" to emptyList<Any>()))
                else -> null
            }
        }
        e.refreshKeyRights()

        val list = world.api.let { assertNotNull(e.api).getPackingList("grp_s") }
        assertNull(list.rows[0].inGroup, "a null in_group is a direct row")
        assertEquals(listOf("grp_c1", "container", null, "TMBU4821936"), list.rows[1].inGroup!!.let { listOf(it.groupId, it.kind, it.name, it.externalRef) })
        assertEquals(listOf("grp_c1"), list.groups.map { it.groupId })

        val c = assertNotNull(e.refreshGroupContents("grp_s"))
        assertEquals(listOf("B-01"), c.bundles.map { it.title }, "the screen and the list count only the direct rows")
        assertEquals(listOf("B-02"), c.inner.map { it.title })
        assertEquals("TMBU4821936", c.inner[0].inGroup?.externalRef)
        assertEquals(listOf("B-01", "B-02"), c.allPieces.map { it.title }, "the packing list: the direct rows first")

        assertEquals("<html>PL</html>", e.packingListHtml("grp_s"))
        assertEquals("%PDF-1.7\n%demo\n", e.packingListPdf("grp_s")?.toString(Charsets.UTF_8), "the server's PDF, its bytes as they came")
        world.api.online = false
        assertNull(e.packingListHtml("grp_s"), "offline: the app shares its own rendering")
        assertNull(e.packingListPdf("grp_s"), "offline: the app draws its own PDF")
        world.cleanup()
    }
}
