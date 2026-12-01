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

import com.timbereye.api.HttpRequest
import com.timbereye.api.HttpResponse
import com.timbereye.json.Json
import com.timbereye.sync.ScanState
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The founder's rule, on Android: never stuck after capturing. The group is no longer in Timbereye (404), the species was
 * taken off the organisation's list (400 `species_unknown`), and the organisation went live while the phone was signed in
 * to test mode (test scans never become live data). Refused, fixed with one choice, uploaded once, nothing lost, nothing
 * twice, no refused key sent again. As the iPhone's NoRefusalTests.
 */
class NoRefusalTest {
    private val worlds = ArrayList<FrontWorld>()

    private fun world(base: FrontWorld = FrontWorld()): FrontWorld = base.also { worlds += it }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    private fun json(status: Int, text: String) = HttpResponse(status, mapOf("Content-Type" to "application/json"), text.toByteArray())

    private fun refusal(status: Int, code: String, message: String) =
        json(status, Json.writeCompact(mapOf("error" to mapOf("type" to "invalid_request_error", "code" to code, "message" to message))))

    private fun jpeg(): ByteArray {
        val img = BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB)
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    private fun body(r: HttpRequest): Map<*, *> = Json.parse(String(r.body!!, Charsets.UTF_8)) as Map<*, *>

    /** Every request's key and status, to prove a refused key is never sent again. */
    private class Answers {
        val log = ArrayList<Pair<String, Int>>()
        fun refusedKeysSentAgain(): List<String> {
            val refused = HashSet<String>()
            val again = ArrayList<String>()
            for ((k, s) in log) {
                if (k in refused) again += k
                if (s >= 400) refused += k
            }
            return again
        }
    }

    private fun FrontWorld.server(answers: Answers, extra: (HttpRequest) -> HttpResponse?) {
        api.inject = { r ->
            val a = extra(r) ?: photoPath(r)
            if (a != null) r.headers["Idempotency-Key"]?.let { answers.log += it to a.status }
            a
        }
    }

    private val session = """{"object":"upload_session","image":{"id":"img_P1","subject":"group","kind":"overview","status":"pending_upload"},"upload":{"session_uri":"https://upload.test/s/1","expires_at":null}}"""

    private fun photoPath(r: HttpRequest): HttpResponse? {
        val path = r.url.removePrefix(BASE)
        return when {
            r.url == "https://upload.test/s/1" -> if (r.headers["Content-Range"]?.startsWith("bytes */") == true) HttpResponse(308) else HttpResponse(200)
            r.method == "POST" && path == "/images/img_P1/complete" -> json(200, """{"id":"img_P1","subject":"group","kind":"overview","status":"uploaded"}""")
            r.method == "GET" && path.contains("/images") -> json(200, """{"object":"list","data":[],"has_more":false}""")
            r.method == "GET" && path == "/account" -> refusal(404, "no_route", "x")
            else -> null
        }
    }

    // ---- 1. The group is no longer in Timbereye ----

    @Test
    fun aGroupNoLongerInTimbereyeGoesToANewGroupWithTheSameReferenceWithItsLogsPhotoAndWeight() {
        val w = world()
        val answers = Answers()
        val photos = ArrayList<String>()
        val weights = ArrayList<String>()
        // The office's group, taken from the list by id; deleted on the server before this phone uploaded.
        w.api.groups["grp_OLD"] = FakeApi.Group("grp_OLD", "truck_load", "T-77", "Truck 7").also {
            it.defaults = mapOf("species" to "PIRA", "length_m" to 5.8)
        }
        w.server(answers) { r ->
            val path = r.url.removePrefix(BASE)
            val gone = w.api.groups["grp_OLD"] == null
            when {
                r.method == "POST" && path == "/scans" && body(r)["group_id"] == "grp_OLD" && gone -> refusal(404, "resource_missing", "No such group.")
                r.method == "POST" && path == "/images" -> {
                    val g = body(r)["group_id"] as String
                    if (g == "grp_OLD" && gone) refusal(404, "resource_missing", "No such group.") else json(200, session).also { photos += g }
                }
                r.method == "PUT" && path.endsWith("/weight") -> {
                    val g = path.removePrefix("/groups/").removeSuffix("/weight")
                    if (g == "grp_OLD" && gone) {
                        refusal(404, "resource_missing", "No such group.")
                    } else {
                        weights += g
                        json(200, """{"id":"$g","object":"capture_group","livemode":false,"kind":"truck_load","external_ref":"T-77","name":"Truck 7","defaults":null,"version":2}""")
                    }
                }
                else -> null
            }
        }
        w.configure()
        val g = w.engine.group("grp_OLD")
        g.reload()
        assertEquals("T-77", g.reference)
        w.api.groups.remove("grp_OLD")
        val pass = w.pass(g, ScanMode.QrScale)
        pass.measure("TE-1")
        pass.measure("TE-2")
        g.endPass()
        val measured = g.logs.map { it.diameterShortM to it.diameterLongM }
        g.addPhotoBlocking(jpeg(), GroupPhotoKind.Overview, null, 1L)
        g.setWeight(WeightEntry(52480.0, 14120.0, WeightUnit.Kg))
        w.syncNow()
        w.engine.kickOutbox()
        g.reload()
        assertEquals(SaveStatus.NeedsAttention(TimbereyeProblem.GroupNoLongerInTimbereye), g.sync)
        assertTrue(g.isNoLongerInTimbereye)
        assertTrue(g.mayStartGroups)
        assertTrue(photos.isEmpty() && weights.isEmpty())
        for (word in listOf("item", "spec", "payload", "404", "resource")) {
            assertFalse(word in TimbereyeProblem.GroupNoLongerInTimbereye.message.lowercase(), word)
        }

        // One tap: a new group with the same reference, kind, name, product and spec; everything goes to it.
        kotlinx.coroutines.runBlocking { g.uploadToNewGroupWithSameReference() }
        w.syncNow()
        w.engine.kickOutbox()
        g.reload()
        val opens = w.api.requests.filter { it.method == "POST" && it.url.removePrefix(BASE) == "/groups/open" }
        assertEquals(1, opens.size, "one new group")
        val open = body(opens[0])
        assertEquals("T-77", open["external_ref"])
        assertEquals("truck_load", open["kind"])
        assertEquals("Truck 7", open["name"])
        assertEquals("new", open["existing"])
        assertEquals("PIRA", (open["defaults"] as Map<*, *>)["species"])
        assertEquals("${g.localId}:n1:open", opens[0].headers["Idempotency-Key"])
        val newId = g.id!!
        assertTrue(newId != "grp_OLD")
        assertTrue(w.journal.scans().all { it.state == ScanState.SYNCED || it.state == ScanState.REFINED }, "${w.journal.scans().map { it.state }}")
        assertFalse(g.isNoLongerInTimbereye)
        assertNull(g.problem)
        assertEquals(listOf(newId), w.api.scans.values.map { it["group_id"] }.distinct())
        assertEquals(1, w.api.scans.size, "the scan once")
        val items = w.api.requests.filter { it.url.endsWith("/items") }.flatMap { (body(it)["items"] as List<*>).map { i -> (i as Map<*, *>)["client_id"] } }
        assertEquals(2, items.size, "each log once")
        assertEquals(listOf(newId), photos)
        assertEquals(listOf(newId), weights)
        assertEquals(measured, g.logs.map { it.diameterShortM to it.diameterLongM }, "the measurements as captured")
        assertEquals(emptyList(), answers.refusedKeysSentAgain())
        assertTrue(w.engine.refreshUploads().isEverythingUploaded)
    }

    // ---- 2. The species was taken off the organisation's list ----

    @Test
    fun aSpeciesTakenOffTheListIsReplacedOnTheLogsOnThePhoneWhichThenUploadOnceWithTheirMeasurements() {
        val w = world()
        val answers = Answers()
        val accepted = ArrayList<Map<*, *>>()
        w.server(answers) { r ->
            if (r.method == "POST" && r.url.endsWith("/items")) {
                val items = (body(r)["items"] as List<*>).map { it as Map<*, *> }
                if (items.any { it["species"] == "ARCH" }) {
                    refusal(400, "species_unknown", "Unknown species code \"ARCH\". It is not on this organisation's species list: choose another.")
                } else {
                    accepted += items
                    json(200, Json.writeCompact(mapOf("data" to items.map { mapOf("id" to "itm_${it["client_id"]}", "client_id" to it["client_id"], "created" to true) })))
                }
            } else {
                null
            }
        }
        w.configure()
        val g = w.engine.group("MSKU30", "MSKU30", GroupKind.Container)
        g.spec = LogSpec(5.8, "ARCH")
        val pass = w.pass(g, ScanMode.QrScale)
        pass.measure("TE-1")
        pass.measure("TE-2")
        g.endPass()
        val measured = g.logs.map { it.diameterShortM to it.diameterLongM }
        w.syncNow()
        g.reload()
        assertEquals(SaveStatus.NeedsAttention(TimbereyeProblem.SpeciesNotOnList), g.sync)
        assertEquals("ARCH", g.speciesNotOnList)

        kotlinx.coroutines.runBlocking { g.chooseAnotherSpecies("PIPA") }
        assertNull(g.speciesNotOnList)
        assertEquals("PIPA", g.spec.species)
        w.syncNow()
        g.reload()
        assertTrue(w.journal.scans().all { it.state == ScanState.SYNCED || it.state == ScanState.REFINED }, "${w.journal.scans().map { it.state }}")
        assertNull(g.problem)
        assertEquals(2, accepted.size, "each log once")
        for (i in accepted) {
            assertEquals("PIPA", i["species"])
            assertEquals("ARCH", (i["metadata"] as Map<*, *>)["species_replaced"], "the original choice kept with the log")
        }
        assertEquals(measured, g.logs.map { it.diameterShortM to it.diameterLongM }, "the measurements are untouched")
        assertEquals(emptyList(), answers.refusedKeysSentAgain())
        assertEquals("PIPA", w.api.groups[g.id!!]!!.defaults["species"], "the group's spec, for the logs scanned next")
    }

    // ---- 4. A scanned tag's log is recorded in another group ----

    private fun FrontWorld.moveServer(answers: Answers, elsewhere: Set<String>, accepted: MutableList<Map<*, *>>) = server(answers) { r ->
        if (r.method == "POST" && r.url.endsWith("/items")) {
            val items = (body(r)["items"] as List<*>).map { it as Map<*, *> }
            val refused = items.filter { ((it["tag"] as? Map<*, *>)?.get("payload") as? String) in elsewhere && it["allow_move"] != true }
            if (refused.isNotEmpty()) {
                val group = mapOf("id" to "grp_OTHER", "name" to "Container 9", "external_ref" to "MSKU9", "kind" to "container")
                val tags = refused.map { (it["tag"] as Map<*, *>)["payload"] as String }
                json(409, Json.writeCompact(mapOf("error" to mapOf(
                    "type" to "invalid_request_error", "code" to "item_move_not_allowed", "message" to "The log tagged ${tags[0]} is recorded in another group.",
                    "details" to mapOf("tag" to tags[0], "group" to group, "logs" to tags.map { mapOf("tag" to it, "group" to group) }),
                ))))
            } else {
                accepted += items
                json(200, Json.writeCompact(mapOf("data" to items.map { mapOf("id" to "itm_${it["client_id"]}", "client_id" to it["client_id"], "created" to true) })))
            }
        } else {
            null
        }
    }

    @Test
    fun logsRecordedInAnotherGroupAreMovedHereOnceTheWorkerSaysSoAndUploadOnce() {
        val w = world()
        val answers = Answers()
        val accepted = ArrayList<Map<*, *>>()
        w.moveServer(answers, setOf("TE-1", "TE-3"), accepted)
        w.configure()
        val g = w.engine.group("MSKU40", "MSKU40", GroupKind.Container)
        val pass = w.pass(g, ScanMode.QrScale)
        for (t in listOf("TE-1", "TE-2", "TE-3")) pass.measure(t)
        g.endPass()
        w.syncNow()
        g.reload()
        assertEquals(SaveStatus.NeedsAttention(TimbereyeProblem.LogInAnotherGroup), g.sync)
        assertEquals(listOf("TE-1", "TE-3"), g.logsInOtherGroups.map { it.tag })
        assertEquals("Container 9", g.logsInOtherGroups.first().groupTitle)
        kotlinx.coroutines.runBlocking { g.moveHere(g.logsInOtherGroups.map { it.tag }) }
        w.syncNow()
        g.reload()
        assertNull(g.problem)
        assertTrue(g.logsInOtherGroups.isEmpty())
        assertEquals(3, accepted.size, "each log once")
        assertEquals(setOf("TE-1", "TE-3"), accepted.filter { it["allow_move"] == true }.map { (it["tag"] as Map<*, *>)["payload"] }.toSet())
        assertEquals(emptyList(), answers.refusedKeysSentAgain())
    }

    @Test
    fun leavingALogOutDropsOnlyThatLogAndTheRestUploads() {
        val w = world()
        val answers = Answers()
        val accepted = ArrayList<Map<*, *>>()
        w.moveServer(answers, setOf("TE-1"), accepted)
        w.configure()
        val g = w.engine.group("MSKU41", "MSKU41", GroupKind.Container)
        val pass = w.pass(g, ScanMode.QrScale)
        for (t in listOf("TE-1", "TE-2", "TE-3")) pass.measure(t)
        g.endPass()
        w.syncNow()
        g.reload()
        kotlinx.coroutines.runBlocking { g.leaveOut(listOf("TE-1")) }
        w.syncNow()
        g.reload()
        assertNull(g.problem)
        assertEquals(setOf("TE-2", "TE-3"), accepted.map { (it["tag"] as Map<*, *>)["payload"] }.toSet())
        assertEquals(listOf("TE-2", "TE-3"), g.logs.map { it.tag }, "only that log is left out")
        assertEquals(emptyList(), answers.refusedKeysSentAgain())
    }

    // ---- 3. The organisation went live while this phone was signed in to test mode ----

    @Test
    fun afterGoLiveTheTestScansStayInTestModeShownNeverUploadedLiveAndRemovedOnlyWhenAsked() {
        val w = world()
        val testSecret = "te_test_ds_ABCDEFGHIJKL_abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMN"
        val liveSecret = "te_live_ds_ABCDEFGHIJKL_abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMN"
        w.api.inject = { r ->
            if (r.method == "POST" && r.url.endsWith("/groups/open") && r.headers["Authorization"] == "Bearer $testSecret") {
                refusal(403, "organisation_now_live", "This organisation is live now. Upload what is on the phone, then sign in again to scan live.")
            } else {
                null
            }
        }
        val org = Organisation("acct_live1", "Example Timber Co")
        w.attach(w.engine.configure(DeviceSignIn("key_1", testSecret, "sam@example.com", org, true, BASE), w.api, File(w.root, "install"), "app", w.apiOptions))
        val g = w.engine.group("TESTREF1", "TESTREF1", GroupKind.Container)
        val pass = w.pass(g, ScanMode.QrScale)
        pass.measure("TE-1")
        pass.measure("TE-2")
        g.endPass()
        w.syncNow()
        g.reload()
        assertEquals(SaveStatus.NeedsAttention(TimbereyeProblem.OrganisationNowLive), g.sync)

        val email = w.engine.signInAgainKeepingTestScans()
        assertEquals("sam@example.com", email)
        assertNull(w.engine.deviceSignIn)
        val u = w.engine.refreshUploads()
        assertTrue(u.isEverythingUploaded, "nothing waits to upload: the next sign-in is not refused")
        assertEquals(listOf("TESTREF1"), u.madeInTestMode.map { it.reference })
        assertEquals(2, u.madeInTestMode.single().logs)

        // Signed in again, live: the test scans are never sent, not even after "Try uploading again".
        w.attach(w.engine.configure(DeviceSignIn("key_2", liveSecret, "sam@example.com", org, false, BASE), w.api, File(w.root, "install"), "app", w.apiOptions))
        w.syncNow()
        g.retryUploadsBlocking()
        w.syncNow()
        val live = w.api.requests.filter { it.headers["Authorization"] == "Bearer $liveSecret" && (it.url.contains("/scans") || it.url.endsWith("/groups/open")) }
        assertEquals(emptyList(), live.map { it.url })
        g.reload()
        assertEquals(2, g.logs.size, "still on the phone, visible")

        // A relaunch keeps them aside; removed only when the worker asks.
        val again = world(w.relaunch())
        assertEquals(2, again.engine.refreshUploads().madeInTestMode.single().logs)
        again.engine.removeTestModeScans()
        assertTrue(again.engine.refreshUploads().madeInTestMode.isEmpty())
        assertTrue(again.journal.scans().isEmpty(), "deleted from the phone, at the worker's request")
        assertFalse(File(again.root, TestModeKept.FILE).exists())
    }
}
