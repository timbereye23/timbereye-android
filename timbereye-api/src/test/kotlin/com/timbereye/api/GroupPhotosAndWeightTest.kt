// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.api.ScriptedTransport.Companion.json
import com.timbereye.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The group experience calls: group photos, their removal, the weight, and the geometry on a scan's items. */
class GroupPhotosAndWeightTest {
    private fun api(t: HttpTransport) =
        TimbereyeApi(t, TokenProvider { "te_test_pk_x" }, ApiOptions(baseUrl = "https://api.example/v1", sleeper = RecordingSleeper(), random = { 1.0 }, headers = mapOf("Timbereye-Installation-Id" to "inst_1")))

    private val sha = "a".repeat(64)

    private val image = """{"id":"img_1","object":"image","livemode":false,"client_id":"c1","scan_id":null,"kind":"weigh_ticket","caption":"Ticket 88213",
        "captured_by":{"type":"key","id":"key_1","installation_id":"inst_1"},"width":4000,"height":3000,"content_type":"image/jpeg","status":"uploaded",
        "captured_at":"2026-11-23T10:00:00Z","created_at":"2026-11-23T10:00:05Z","download_url":"https://dl/x","removed_at":null,"removed_by":null}"""

    private val weight = """{"gross_kg":23800.0,"tare_kg":6400.0,"net_kg":17400.0,"entered":{"gross":52480,"tare":14120,"net":null,"unit":"lb"},
        "ticket_ref":"WT-88213","weighed_at":"2027-02-03T15:20:00Z","ticket_image_id":"img_1",
        "entered_by":{"type":"key","id":null,"installation_id":"inst_1"},"entered_at":"2027-02-03T15:25:00Z"}"""

    @Test
    fun listsGroupImagesWithKindAndDecodesTheFields() {
        val t = ScriptedTransport.of(json(200, """{"object":"list","data":[$image],"has_more":true,"next_cursor":"img_1"}"""))
        val p = api(t).listGroupImages("grp_1", kind = "weigh_ticket", limit = 50)
        assertEquals("https://api.example/v1/groups/grp_1/images?kind=weigh_ticket&limit=50", t.requests[0].url)
        assertEquals("inst_1", t.requests[0].headers["Timbereye-Installation-Id"])
        assertEquals("img_1", p.nextCursor)
        val i = p.data.single()
        assertEquals("weigh_ticket", i.kind)
        assertEquals("Ticket 88213", i.caption)
        assertEquals(ActorRef("key", "key_1", "inst_1"), i.capturedBy)
        assertEquals(4000, i.width)
        assertEquals("https://dl/x", i.downloadUrl)
        assertTrue(!i.isRemoved)
        assertNull(i.removedBy)
    }

    @Test
    fun anOlderServerImageWithoutTheNewFieldsStillDecodes() {
        val t = ScriptedTransport.of(json(200, """{"object":"list","data":[{"id":"img_2","status":"uploaded"}],"has_more":false}"""))
        val i = api(t).listGroupImages("grp_1").data.single()
        assertEquals("img_2", i.id)
        assertNull(i.kind); assertNull(i.caption); assertNull(i.capturedBy); assertNull(i.removedAtMillis)
    }

    @Test
    fun allGroupImagesFollowsTheCursor() {
        val t = ScriptedTransport.of(
            json(200, """{"object":"list","data":[{"id":"img_1","status":"uploaded"}],"has_more":true,"next_cursor":"img_1"}"""),
            json(200, """{"object":"list","data":[{"id":"img_2","status":"uploaded"}],"has_more":false,"next_cursor":null}"""),
        )
        assertEquals(listOf("img_1", "img_2"), api(t).allGroupImages("grp_1").map { it.id })
        assertTrue(t.requests[1].url.endsWith("/groups/grp_1/images?limit=100&starting_after=img_1"))
    }

    @Test
    fun removeImageSendsDeleteAndReadsRemovedAtAndBy() {
        val removed = image.replace(""""removed_at":null,"removed_by":null""", """"removed_at":"2026-11-23T11:00:00Z","removed_by":{"type":"key","id":"key_1","installation_id":"inst_1"}""")
        val t = ScriptedTransport.of(json(200, removed), json(409, """{"error":{"type":"x","code":"state_conflict","message":"a log's photo stays","param":null,"request_id":"r","doc_url":null}}"""))
        val a = api(t)
        val r = a.removeImage("img_1")
        assertEquals("DELETE", t.requests[0].method)
        assertEquals("https://api.example/v1/images/img_1", t.requests[0].url)
        assertTrue(r.isRemoved)
        assertEquals("inst_1", r.removedBy?.installationId)
        val e = assertFailsWith<TimbereyeApiException.Api> { a.removeImage("img_9") }
        assertEquals(409, e.status)
    }

    @Test
    fun setGroupWeightPutsTheTicketAndDecodesTheCaptureGroupWeight() {
        val group = """{"id":"grp_1","object":"capture_group","livemode":false,"kind":"truck_load","external_ref":"T1","name":"T1","defaults":null,"version":3,"weight":$weight}"""
        val t = ScriptedTransport.of(json(200, group))
        val g = api(t).setGroupWeight("grp_1", GroupWeightRequest("lb", gross = 52480.0, tare = 14120.0, ticketRef = "WT-88213", weighedAtMillis = 1_800_000_000_000L, ticketImageId = "img_1"), "k1")
        val r = t.requests[0]
        assertEquals("PUT", r.method)
        assertEquals("k1", r.headers["Idempotency-Key"])
        val body = Json.parse(String(r.body!!)) as Map<*, *>
        assertEquals("img_1", body["ticket_image_id"])
        assertEquals("lb", body["unit"])
        assertTrue("net" !in body || body["net"] == null)
        val w = g.weight!!
        assertEquals(17400.0, w.netKg)
        assertEquals("lb", w.entered?.unit)
        assertNull(w.entered?.net)
        assertEquals("img_1", w.ticketImageId)
        assertEquals("inst_1", w.enteredBy?.installationId)
        assertTrue(w.enteredAtMillis != null && w.weighedAtMillis != null)
    }

    @Test
    fun captureGroupWithoutWeightOrWithNullDecodes() {
        val t = ScriptedTransport.of(
            json(200, """{"id":"grp_1","object":"capture_group","kind":null,"external_ref":null,"name":null,"defaults":null,"version":1}"""),
            json(200, """{"id":"grp_1","object":"capture_group","kind":null,"external_ref":null,"name":null,"defaults":null,"version":1,"weight":null}"""),
            json(200, """{"id":"grp_1","object":"capture_group","weight":{"net_kg":10,"entered":null}}"""),
        )
        val a = api(t)
        assertNull(a.getCaptureGroup("grp_1").weight)
        assertNull(a.getCaptureGroup("grp_1").weight)
        val w = a.getCaptureGroup("grp_1").weight!!
        assertEquals(10.0, w.netKg)
        assertNull(w.ticketImageId); assertNull(w.enteredBy); assertNull(w.entered)
    }

    @Test
    fun weightRequestRules() {
        assertFailsWith<IllegalArgumentException> { GroupWeightRequest("kg") }
        assertFailsWith<IllegalArgumentException> { GroupWeightRequest("kg", gross = 5.0) }
        assertFailsWith<IllegalArgumentException> { GroupWeightRequest("ton", net = 5.0) }
        assertFailsWith<IllegalArgumentException> { GroupWeightRequest("kg", net = -1.0) }
        GroupWeightRequest("t", net = 17.4)
    }

    @Test
    fun scanItemsCarryPerimeterAndDiameterLinesWhenSentAndDropMalformedOnes() {
        val perimeter = """[[0.1,0.1],[0.9,0.1],[0.5,0.9]]"""
        val lines = """[[[0.1,0.5],[0.9,0.5]],[[0.5,0.1],[0.5,0.9]]]"""
        fun item(extra: String) = """{"item_id":"itm_1","client_id":"i1","status":"active","final":true,"measurement":{"id":"msr_1","stage":"server_refined","diameter_short_m":0.3,"diameter_long_m":0.31,"effective_short_m":0.3,"effective_long_m":0.31$extra}}"""
        val t = ScriptedTransport.of(
            json(200, """{"object":"list","data":[${item(""","perimeter":$perimeter,"diameter_lines":$lines""")},${item("")},${item(""","perimeter":[[0.1,0.1]],"diameter_lines":null""")}],"has_more":false}"""),
        )
        val d = api(t).listScanItems("scn_1").data
        assertEquals(3, d[0].measurement!!.perimeter!!.size)
        assertEquals(2, d[0].measurement!!.diameterLines!!.size)
        assertNull(d[1].measurement!!.perimeter); assertNull(d[1].measurement!!.diameterLines)
        assertNull(d[2].measurement!!.perimeter)
    }

    @Test
    fun scanItemsParseDetectionConfidenceAndPhotoRefAndTolerateTheirAbsence() {
        val base = """"item_id":"itm_1","client_id":"i1","status":"active","final":false"""
        val t = ScriptedTransport.of(
            json(200, """{"object":"list","data":[{$base,"detection_confidence":0.73,"photo_ref":{"image_id":"img_9","region":{"x":0.1,"y":0.2,"width":0.3,"height":0.4}}},{$base,"detection_confidence":null,"photo_ref":null},{$base}],"has_more":false}"""),
        )
        val d = api(t).listScanItems("scn_1").data
        assertEquals(0.73, d[0].detectionConfidence)
        assertEquals(ScanItemStatus.PhotoRef("img_9", 0.1, 0.2, 0.3, 0.4), d[0].photoRef)
        assertNull(d[1].detectionConfidence); assertNull(d[1].photoRef)
        assertNull(d[2].detectionConfidence); assertNull(d[2].photoRef)
    }

    @Test
    fun aGroupPhotoNeedsNoScanAndCarriesACaption() {
        val r = CreateImageRequest("group", "overview", "img-1", null, "grp_1", null, sha, 2_000_000, "image/jpeg", 4000, 3000, null, 1_795_000_000_000L, null, null, caption = "  Seal intact ")
        val tree = r.toTree()
        assertNull(tree["scan_id"])
        assertEquals("  Seal intact ", tree["caption"])
        assertNull(CreateImageRequest("group", "overview", "i", null, "grp_1", null, sha, 1, "image/jpeg", null, null, null, null, null, null, caption = "  ").toTree()["caption"])
        assertEquals(500, (CreateImageRequest("group", "overview", "i", null, "grp_1", null, sha, 1, "image/jpeg", null, null, null, null, null, null, caption = "x".repeat(600)).toTree()["caption"] as String).length)
        // An item image never carries one.
        assertNull(CreateImageRequest("item", "log_end", "i", "scn_1", null, "itm_1", sha, 1, "image/jpeg", null, null, null, null, null, null, caption = "x").toTree()["caption"])
    }

    @Test
    fun theResumableSessionStartsWithoutAScanAndUploadsLikeAnyOther() {
        val resp = """{"object":"upload_session","image":{"id":"img_5","object":"image","client_id":"img-1","subject":"group","scan_id":null,"status":"pending_upload","sha256":"$sha","content_length":3,"group_id":"grp_1"},"upload":{"session_uri":"https://store/up?id=5","expires_at":"2026-11-23T00:00:00Z"}}"""
        val t = ScriptedTransport.of(json(201, resp), json(200, """{"id":"img_5","object":"image","client_id":"img-1","subject":"group","scan_id":null,"status":"uploaded","group_id":"grp_1"}"""))
        val a = api(t)
        val s = a.createImageUploadSession(CreateImageRequest("group", "overview", "img-1", null, "grp_1", null, sha, 3, "image/jpeg", null, null, null, null, null, null), "img-1:create")
        assertNull(s.image.scanId)
        assertEquals("grp_1", s.image.groupId)
        val sent = Json.parse(String(t.requests[0].body!!)) as Map<*, *>
        assertTrue("scan_id" !in sent || sent["scan_id"] == null)
        assertEquals("group", sent["subject"])
        // The bytes go to the session URI exactly as for a scan's photo (ResumableUploader), then complete.
        val f = java.io.File.createTempFile("grp-photo", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)); deleteOnExit() }
        val up = ScriptedTransport.of(
            { HttpResponse(308, emptyMap(), ByteArray(0)) }, { HttpResponse(200, emptyMap(), ByteArray(0)) }, { HttpResponse(200, emptyMap(), ByteArray(0)) },
        )
        ResumableUploader(up).upload(s.sessionUri!!, f, 3)
        assertTrue(up.requests.all { it.headers["Authorization"] == null })
        assertTrue(a.completeImageUpload("img_5").isUploaded)
    }
}
