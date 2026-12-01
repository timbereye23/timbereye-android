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

import com.timbereye.api.ActorRef
import com.timbereye.api.GroupImageResponse
import com.timbereye.api.HttpRequest
import com.timbereye.api.HttpResponse
import com.timbereye.json.Json
import com.timbereye.sync.ScanState
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ConnectException
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The group experience, as the Swift SDK's GroupExperienceTests: photos and a weight saved on the phone first and sent by
 * their own outbox (never through, nor in the way of, the scans' journal and sync), the server's outline of a log kept
 * for display, the overlay's geometry, and the "no signal" wording (Wi-Fi with a failing server is not "no signal").
 */
class GroupExperienceTest {
    private val worlds = ArrayList<FrontWorld>()

    private fun world(base: FrontWorld = FrontWorld()): FrontWorld = base.also { worlds += it }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    /** A small real JPEG, 40 x 30 pixels. */
    private fun jpeg(width: Int = 40, height: Int = 30): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = java.awt.Color(204, 153, 102)
        g.fillRect(0, 0, width, height)
        g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    private fun json(status: Int, text: String) = HttpResponse(status, mapOf("Content-Type" to "application/json"), text.toByteArray())

    private val session = """{"object":"upload_session","image":{"id":"img_P1","subject":"group","kind":"seal","status":"pending_upload"},"upload":{"session_uri":"https://upload.test/s/1","expires_at":null}}"""
    private val image = """{"id":"img_P1","subject":"group","kind":"seal","status":"uploaded"}"""
    private val weightAnswer =
        """{"id":"grp_A","object":"capture_group","livemode":false,"kind":"container","external_ref":"R1","name":null,"defaults":null,"version":2,"weight":{"gross_kg":52480,"tare_kg":14120,"net_kg":38360,"entered":{"gross":52480,"tare":14120,"net":null,"unit":"kg"},"ticket_ref":"WT-1","weighed_at":null,"ticket_image_id":"img_P1","entered_by":{"type":"user","id":"wkr_1","installation_id":null},"entered_at":"2026-11-23T08:00:00Z"}}"""

    /** Answers the photo path (`POST /images`, the session URI, `complete`), weights and removals; the rest is FakeApi's. */
    private fun FrontWorld.photoServer(images: (HttpRequest) -> HttpResponse? = { null }) {
        api.inject = { r ->
            images(r) ?: run {
                val path = r.url.removePrefix(BASE)
                when {
                    r.method == "POST" && path == "/images" -> json(200, session)
                    r.url == "https://upload.test/s/1" -> if (r.headers["Content-Range"]?.startsWith("bytes */") == true) HttpResponse(308, emptyMap(), ByteArray(0)) else HttpResponse(200, emptyMap(), ByteArray(0))
                    r.method == "POST" && path == "/images/img_P1/complete" -> json(200, image)
                    r.method == "DELETE" && path == "/images/img_P1" -> json(200, image)
                    r.method == "PUT" && path.endsWith("/weight") -> json(200, weightAnswer)
                    r.method == "GET" && path.contains("/images") -> json(200, """{"object":"list","data":[],"has_more":false}""")
                    r.method == "GET" && path == "/account" -> json(404, """{"error":{"type":"invalid_request_error","code":"no_route","message":"x"}}""")
                    else -> null
                }
            }
        }
    }

    private fun FrontWorld.requests(path: String): List<HttpRequest> = api.requests.filter { it.url.removePrefix(BASE).substringBefore('?') == path }

    // ---- photos: saved first, survive a restart ----

    @Test
    fun aPhotoIsSavedOnThePhoneFirstAndSurvivesARestart() {
        val w = world()
        val g = w.engine.group("MSKU1", null, GroupKind.Container)
        val p = g.addPhotoBlocking(jpeg(), GroupPhotoKind.Seal, "  Seal 4417 ", 1L)
        assertEquals(UploadState.OnThisPhone, p.state)
        assertEquals(Contributor.ThisPhone, p.addedBy)
        assertEquals("Seal 4417", p.caption)
        assertEquals(40, p.width)
        assertEquals(30, p.height)
        assertTrue(p.canRemove)
        assertEquals(listOf(0xFF, 0xD8, 0xFF), p.file!!.readBytes().take(3).map { it.toInt() and 0xFF })
        assertTrue(w.journal.scans().isEmpty(), "a photo is not a scan: the journal is untouched")

        // The app is killed; the next launch has the photo, waiting.
        val again = world(w.relaunch())
        val g2 = again.engine.group("MSKU1", null, GroupKind.Container)
        assertEquals(listOf(p.id), g2.groupPhotos.map { it.id })
        assertEquals(GroupPhotoKind.Seal, g2.groupPhotos.first().kind)
        val u = again.engine.refreshUploads()
        assertEquals(1, u.extrasOnPhone)
        assertEquals("1 photo on this phone, waiting for signal", u.title)
        assertFalse(u.isEverythingUploaded, "sign-out waits for it")
    }

    @Test
    fun anInterruptedWriteLeavesNoHalfPhoto() {
        val w = world()
        val g = w.engine.group("R1", null, GroupKind.Stack)
        val kept = g.addPhotoBlocking(jpeg(), GroupPhotoKind.Overview, null, 1L)
        val folder = File(w.root, "Groups/Outbox/${g.localId}")
        // A crash after the JPEG and before the outbox write, and a torn temporary outbox.
        File(folder, "${java.util.UUID.randomUUID()}.jpg").writeBytes(jpeg())
        File(folder, "outbox.json.tmp-1234").writeText("{\"format\":")
        val again = world(w.relaunch())
        assertEquals(listOf("${kept.id}.jpg", "outbox.json").sorted(), folder.list()!!.sorted(), "the orphan and the temporary file are removed on open")
        assertEquals(listOf(kept.id), again.engine.group("R1", null, GroupKind.Stack).groupPhotos.map { it.id })
    }

    @Test
    fun onlyAJpegIsAccepted() {
        val w = world()
        val g = w.engine.group("grp_A")
        assertFailsWith<PhotoProblem> { g.addPhotoBlocking("not a jpeg".toByteArray(), GroupPhotoKind.Overview, null, 1L) }
        assertTrue(g.groupPhotos.isEmpty())
    }

    @Test
    fun theJpegSizeIsReadUprightWithoutDecoding() {
        assertEquals(40 to 30, Jpeg.uprightSize(jpeg()))
        assertNull(Jpeg.uprightSize(byteArrayOf(1, 2, 3, 4)))
    }

    // ---- photos: uploaded once the group is known, with keys of their own ----

    @Test
    fun photosUploadOnlyOnceTheGroupIsKnownAndAreKeyedByThePhoto() {
        val w = world()
        w.photoServer()
        w.configure()
        w.api.online = false
        val g = w.engine.group("R1", null, GroupKind.Container)
        val p = g.addPhotoBlocking(jpeg(), GroupPhotoKind.Seal, "Seal", 1L)
        assertTrue(w.requests("/images").isEmpty(), "nothing is sent before the group is on the server")
        assertEquals(UploadState.OnThisPhone, g.groupPhotos.first().state)

        w.api.online = true
        w.engine.kickOutbox()
        assertNotNull(g.id, "the group was opened for its photo, as sync's step 0b would")
        val create = w.requests("/images").single { it.method == "POST" }
        assertEquals("${p.id}:image", create.headers["Idempotency-Key"])
        val body = Json.parse(String(create.body!!)) as Map<*, *>
        assertEquals("group", body["subject"])
        assertEquals(g.id, body["group_id"])
        assertEquals(p.id, body["client_id"])
        assertEquals("seal", body["kind"])
        assertEquals("Seal", body["caption"])
        assertEquals(p.file!!.length(), (body["content_length"] as Number).toLong())
        assertNull(body["scan_id"], "a photo without a scan")
        val put = w.api.requests.first { it.url == "https://upload.test/s/1" }
        assertNull(put.headers["Authorization"], "no credential to the session URI")
        val complete = w.requests("/images/img_P1/complete").single()
        assertEquals("${p.id}:complete", complete.headers["Idempotency-Key"])
        assertEquals(UploadState.Uploaded, g.groupPhotos.first().state)
        assertEquals("img_P1", g.groupPhotos.first().serverId)
        assertTrue(w.engine.refreshUploads().isEverythingUploaded)

        // Nothing more to send: a further pass makes no request.
        val n = w.api.requests.size
        w.engine.kickOutbox()
        assertEquals(n, w.api.requests.size)
    }

    @Test
    fun aFailedPhotoNeverHoldsUpTheScansUploadsAndRetriesLater() {
        val w = world()
        var down = true
        w.photoServer { r -> if (down && r.url.removePrefix(BASE) == "/images") json(503, """{"error":{"type":"api_error","code":"unavailable","message":"down"}}""") else null }
        val g = w.engine.group("grp_A")
        w.api.groups["grp_A"] = FakeApi.Group("grp_A", "container", "R1", null)
        g.addPhotoBlocking(jpeg(), GroupPhotoKind.Overview, null, 1L)
        val pass = w.pass(g)
        pass.tags("T1", "T2")
        g.endPass()
        w.configure()
        w.syncNow()
        g.reload()
        assertTrue(g.scans.first().isUploaded, "the scan uploaded while the photo could not")
        assertEquals(UploadState.OnThisPhone, g.groupPhotos.first().state, "a transient failure: kept, retried later")
        val f = w.engine.outbox!!.file(g.localId).photos.first()
        assertEquals(false, f.failure?.permanent)
        assertNotNull(f.nextAttemptAt, "backs off")
        assertEquals(1, w.journal.scans().size, "the journal holds the scan only")

        // The server is back; once the backoff has passed, the next pass sends it.
        down = false
        w.engine.kickOutbox()
        assertEquals(UploadState.OnThisPhone, g.groupPhotos.first().state, "not before its time")
        w.clock.advanceSeconds(3600)
        w.engine.kickOutbox()
        assertEquals(UploadState.Uploaded, g.groupPhotos.first().state)
    }

    @Test
    fun aRefusedPhotoWaitsForTryUploadingAgain() {
        val w = world()
        var refuse = true
        w.photoServer { r -> if (refuse && r.url.removePrefix(BASE) == "/images") json(422, """{"error":{"type":"invalid_request_error","code":"parameter_invalid","message":"kind"}}""") else null }
        w.configure()
        val g = w.engine.group("grp_A")
        g.addPhotoBlocking(jpeg(), GroupPhotoKind.Overview, null, 1L)
        val state = g.groupPhotos.first().state
        assertTrue(state is UploadState.NeedsAttention, "kept on the phone with its reason: $state")
        refuse = false
        w.clock.advanceSeconds(3600)
        w.engine.kickOutbox()
        assertTrue(g.groupPhotos.first().state is UploadState.NeedsAttention, "a refusal is not retried by itself")
        g.retryUploadsBlocking()
        assertEquals(UploadState.Uploaded, g.groupPhotos.first().state)
    }

    @Test
    fun removingAPhoto() {
        val w = world()
        w.photoServer()
        val g = w.engine.group("grp_A")
        // Not uploaded yet: dropped from the phone, no request.
        val local = g.addPhotoBlocking(jpeg(), GroupPhotoKind.Overview, null, 1L)
        g.removePhoto(local.id)
        assertTrue(g.groupPhotos.isEmpty())
        w.configure()
        w.api.groups["grp_A"] = FakeApi.Group("grp_A", "container", "R1", null)
        w.engine.kickOutbox()
        assertTrue(w.api.requests.none { it.url.contains("/images") && it.method != "GET" })
        assertFalse(w.engine.outbox!!.photoFile(g.localId, local.id).exists(), "its bytes are released")

        // Uploaded: removed on the server, with its own key.
        val up = g.addPhotoBlocking(jpeg(), GroupPhotoKind.Overview, null, 2L)
        assertEquals(UploadState.Uploaded, g.groupPhotos.first().state)
        g.removePhoto(up.id)
        val delete = w.api.requests.single { it.method == "DELETE" }
        assertEquals("$BASE/images/img_P1", delete.url)
        assertEquals("${up.id}:remove", delete.headers["Idempotency-Key"])
        assertTrue(g.groupPhotos.isEmpty())

        // Another phone's photo cannot be removed here.
        val other = GroupImageResponse(
            "img_O", null, "damage", null, ActorRef("user", "wkr_2", "00000000-0000-4000-8000-000000000009"), null, "uploaded",
            null, null, null, null, null, null, null, null,
        )
        w.engine.setServerPhotos(g.localId, listOf(other))
        assertEquals(listOf("img_O"), g.groupPhotos.map { it.id })
        assertEquals(Contributor.AnotherPhone, g.groupPhotos.first().addedBy)
        assertFalse(g.groupPhotos.first().canRemove)
        assertFailsWith<PhotoProblem> { g.removePhoto("img_O") }
    }

    // ---- weight ----

    @Test
    fun theWeightWaitsForItsTicketPhotoAndTheLatestEntryWins() {
        val w = world()
        var photoDown = true
        w.photoServer { r -> if (photoDown && r.url.removePrefix(BASE) == "/images") json(503, "{}") else null }
        val g = w.engine.group("grp_A")
        assertFailsWith<WeightProblem.TareAboveGross> { g.setWeight(WeightEntry(100.0, 120.0, WeightUnit.Kg)) }
        val ticket = g.addPhotoBlocking(jpeg(), GroupPhotoKind.WeighTicket, null, 1L)
        g.setWeight(WeightEntry(52000.0, 14000.0, WeightUnit.Kg, "WT-0", ticketPhotoId = ticket.id))
        g.setWeight(WeightEntry(52480.0, 14120.0, WeightUnit.Kg, "WT-1", ticketPhotoId = ticket.id))
        assertEquals(38360.0, g.weight?.net)
        assertEquals(UploadState.OnThisPhone, g.weight?.state)
        assertEquals("WT-1", g.weight?.ticketRef, "the latest entry wins")

        // A restart keeps the entry.
        val again = world(w.relaunch())
        again.photoServer { r -> if (photoDown && r.url.removePrefix(BASE) == "/images") json(503, "{}") else null }
        val g2 = again.engine.group("grp_A")
        assertEquals("WT-1", g2.weight?.ticketRef)
        again.configure()
        assertTrue(again.api.requests.none { it.url.endsWith("/weight") }, "sent after the ticket's photo, so its id goes with it")

        photoDown = false
        again.clock.advanceSeconds(3600)
        again.engine.kickOutbox()
        val puts = again.requests("/groups/grp_A/weight")
        assertEquals(1, puts.size, "one request: the latest entry")
        val body = Json.parse(String(puts[0].body!!)) as Map<*, *>
        assertEquals(52480.0, (body["gross"] as Number).toDouble())
        assertEquals(14120.0, (body["tare"] as Number).toDouble())
        assertEquals("kg", body["unit"])
        assertEquals("WT-1", body["ticket_ref"])
        assertEquals("img_P1", body["ticket_image_id"])
        assertNull(body["net"], "the server derives the net")
        assertTrue(puts[0].headers["Idempotency-Key"]!!.endsWith(":weight"))
        assertEquals(UploadState.Uploaded, g2.weight?.state)
        assertEquals(38360.0, g2.weight?.netKg, "the server's answer, kept with the group")
        assertEquals(ticket.id, g2.weight?.ticketPhotoId, "the server's image id maps back to the photo on this phone")
        assertTrue(again.engine.refreshUploads().isEverythingUploaded)
    }

    @Test
    fun theServersWeightIsShownWhenNothingIsPendingHere() {
        val w = world()
        val g = w.engine.group("grp_A")
        w.engine.update(g.localId) {
            it.copy(serverWeight = ServerWeight(23813.9, 6350.3, 17463.6, 52500.0, 14000.0, null, "lb", "T-9", null, null, ActorRef("key", "key_1", null), null))
        }
        val weight = g.weight!!
        assertEquals(WeightUnit.Lb, weight.unit)
        assertEquals(52500.0, weight.gross)
        assertEquals(17463.6 / WeightUnit.Lb.kilograms, weight.net!!, 0.001)
        assertEquals(Contributor.YourSystem, weight.enteredBy)
        assertEquals(UploadState.Uploaded, weight.state)
    }

    // ---- logs you can see: the server's outline, display only ----

    @Test
    fun theOutlineIsThePhonesBoxUntilFinalThenTheServersAndTheJournalIsUntouched() {
        val w = world()
        val g = w.engine.group("grp_A")
        g.spec = LogSpec(5.8, "PIRA")
        val pass = w.pass(g, ScanMode.QrScale)
        pass.measure("T1")
        g.endPass()
        val before = g.logs.first()
        assertEquals(false, before.outline?.isFromServer)
        assertNotNull(before.outline?.box, "before it is final: the box the phone measured in")
        assertNull(before.outline?.outline)
        assertEquals(2, before.outline?.diameterLines?.size)
        assertEquals(4, before.outline?.tagCorners?.size, "scaled by its tag: the tag's corners")
        val scan = w.journal.scans().first()
        val measurementBefore = scan.items.first().measurement
        w.engine.finals = mapOf(
            scan.clientId to mapOf(
                before.id to LogFinal(
                    0.301, 0.312, true, listOf(listOf(0.1, 0.5), listOf(0.5, 0.1), listOf(0.9, 0.5), listOf(0.5, 0.9)),
                    listOf(listOf(listOf(0.1, 0.5), listOf(0.9, 0.5)), listOf(listOf(0.5, 0.1), listOf(0.5, 0.9))),
                ),
            ),
        )
        g.reload()
        val after = g.logs.first()
        assertTrue(after.isFinal)
        assertEquals(true, after.outline?.isFromServer)
        assertEquals(4, after.outline?.outline?.size)
        assertNull(after.outline?.box)
        assertEquals(listOf(OutlinePoint(0.1, 0.5), OutlinePoint(0.9, 0.5)), after.outline?.diameterLines?.first())
        assertEquals(measurementBefore, w.journal.scans().first().items.first().measurement, "the journal's measurement is untouched")
        assertEquals(before.diameterShortM, after.estimateDiameterShortM, "the phone's estimate is kept")
        assertNotNull(after.jasVolumeM3)
        assertTrue(after.shortId.startsWith("#") && after.shortId.length == 7)
    }

    @Test
    fun theOverlayFitsThePhotoAndMapsNormalisedPointsIntoIt() {
        val r = LogOutline.fittedRect(720.0, 720.0, 400.0, 300.0)
        assertEquals(OutlineBox(50.0, 0.0, 300.0, 300.0), r)
        assertEquals(OutlineBox(37.5, 0.0, 225.0, 300.0), LogOutline.fittedRect(900.0, 1200.0, 300.0, 300.0))
        assertEquals(OutlineBox(0.0, 0.0, 0.0, 0.0), LogOutline.fittedRect(0.0, 0.0, 10.0, 10.0))
        val o = LogOutline(
            listOf(OutlinePoint(0.0, 0.0), OutlinePoint(1.0, 0.0), OutlinePoint(0.5, 1.0)), OutlineBox(0.25, 0.25, 0.5, 0.5),
            listOf(listOf(OutlinePoint(0.1, 0.5), OutlinePoint(0.9, 0.5))), listOf(OutlinePoint(0.5, 0.5)), true,
        )
        val m = o.mapped(r)
        assertEquals(listOf(OutlinePoint(50.0, 0.0), OutlinePoint(350.0, 0.0), OutlinePoint(200.0, 300.0)), m.outline)
        assertEquals(OutlineBox(125.0, 75.0, 150.0, 150.0), m.box)
        assertEquals(listOf(listOf(OutlinePoint(80.0, 150.0), OutlinePoint(320.0, 150.0))), m.diameterLines)
        assertEquals(listOf(OutlinePoint(200.0, 150.0)), m.tagCorners)
        assertTrue(m.isFromServer)
    }

    // ---- "no signal" means no signal ----

    @Test
    fun aFailingServerOnWifiIsNotNoSignal() {
        assertEquals(ConnectionFailure.Offline, ConnectionFailure.classify(java.net.UnknownHostException("x"), isOnline = false))
        assertEquals(ConnectionFailure.Unreachable(ServerUnreachableReason.NotFound), ConnectionFailure.classify(java.net.UnknownHostException("x"), isOnline = true))
        assertEquals(ConnectionFailure.Unreachable(ServerUnreachableReason.Refused), ConnectionFailure.classify(ConnectException("refused"), isOnline = true))
        assertEquals(ConnectionFailure.Unreachable(ServerUnreachableReason.TimedOut), ConnectionFailure.classify(java.net.SocketTimeoutException(), isOnline = null))
        assertEquals(ConnectionFailure.Unreachable(ServerUnreachableReason.SecureConnection), ConnectionFailure.classify(javax.net.ssl.SSLHandshakeException("x"), isOnline = true))
        val p = SignInProblem.from(com.timbereye.api.TimbereyeApiException.Connection("no", ConnectException("refused")), "api.timbereye.com", isOnline = true)
        assertEquals(SignInProblem.ServerUnreachable("api.timbereye.com", ServerUnreachableReason.Refused), p)
        assertEquals("Can't reach the Timbereye server (api.timbereye.com). Your phone is online; the server did not answer. Try again in a moment.", p.message)
        val s = SignInProblem.from(com.timbereye.api.TimbereyeApiException.fromResponse(502, "<html>", null, null), "api.timbereye.com", isOnline = true)
        assertEquals("The Timbereye server (api.timbereye.com) has a problem right now. Try again in a few minutes.", s.message)
        val n = SignInProblem.from(com.timbereye.api.TimbereyeApiException.fromResponse(404, "<html>", null, null), "example.org", isOnline = true)
        assertEquals("The server at example.org did not answer like a Timbereye server. Check the server address.", n.message)
        assertEquals(SignInProblem.NotAllowed, SignInProblem.from(com.timbereye.api.TimbereyeApiException.fromResponse(403, "{}", null, null)))
    }
}
