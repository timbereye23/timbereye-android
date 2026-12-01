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
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The device sign-in's part of the Timbereye API, in memory, on top of [FakeApi]: the four sign-in calls, the
 * list, `GET /account`, a scan's items with `final`, sign out, and revocation (any request with a revoked
 * secret is 401).
 */
class SignInServer(val api: FakeApi) {
    val codes = HashMap<String, String>()
    val members = HashMap<String, List<Pair<String, String>>>()
    val revoked = HashSet<String>()
    val issued = ArrayList<String>()
    var open: List<Map<String, Any?>> = emptyList()
    var listAnswer: (() -> HttpResponse)? = null
    var key: Map<String, Any?>? = mapOf("kind" to "device", "spec" to "write", "group_access" to "any")
    var expiredChoice = false
    /** Scan id -> its items as `GET /scans/{id}/items` answers them. */
    val items = HashMap<String, List<Map<String, Any?>>>()
    var itemsPage = 100
    private var n = 1

    init {
        api.inject = ::route
    }

    private fun json(status: Int, v: Any?) = HttpResponse(status, mapOf("Content-Type" to "application/json"), Json.writeCompact(v).toByteArray())

    fun error(status: Int, code: String) = json(status, mapOf("error" to mapOf("type" to "invalid_request_error", "code" to code, "message" to code)))

    private fun signedIn(email: String, org: Pair<String, String>): HttpResponse {
        val secret = "te_test_ds_k${n}x_${"s".repeat(24)}${n++}"
        issued += secret
        return json(
            200,
            mapOf(
                "id" to "key_$n", "object" to "device_sign_in", "livemode" to false, "email" to email, "member" to mapOf("type" to "scanner", "id" to "scn_m"),
                "organisation" to mapOf("id" to org.first, "name" to org.second), "device_label" to "Example Phone · Android 15", "secret" to secret,
            ),
        )
    }

    private fun answerFor(email: String, organisationId: String?): HttpResponse {
        val orgs = members[email] ?: return error(403, "not_a_member")
        orgs.firstOrNull { it.first == organisationId }?.let { return signedIn(email, it) }
        if (orgs.size == 1) return signedIn(email, orgs[0])
        return json(
            200,
            mapOf(
                "object" to "device_sign_in_choice", "livemode" to false, "email" to email, "choice_token" to "chc_$email",
                "organisations" to orgs.map { mapOf("id" to it.first, "name" to it.second) }, "expires_at" to "2026-11-22T10:10:00Z",
            ),
        )
    }

    private fun route(r: HttpRequest): HttpResponse? {
        val path = r.url.removePrefix(BASE).substringBefore('?')
        val bearer = r.headers["Authorization"]?.removePrefix("Bearer ")
        if (bearer != null && bearer in revoked) return error(401, "api_key_revoked")
        return when {
            r.method == "POST" && path == "/device_sign_in/code" -> json(200, mapOf("object" to "device_sign_in_code", "email" to api.body(r)["email"]))
            r.method == "POST" && path == "/device_sign_in/verify" -> {
                val b = api.body(r)
                val email = b["email"] as String
                if (codes[email] != b["code"]) error(401, "code_invalid") else answerFor(email, b["organisation_id"] as String?)
            }
            r.method == "POST" && path == "/device_sign_in/choose" -> {
                val b = api.body(r)
                val email = (b["choice_token"] as String).removePrefix("chc_")
                if (expiredChoice) error(401, "code_invalid") else answerFor(email, b["organisation_id"] as String)
            }
            r.method == "POST" && path == "/device_sign_in/link" -> {
                val b = api.body(r)
                if (b["access_token"] == "used") error(401, "code_invalid") else answerFor("sam@example.com", b["organisation_id"] as String?)
            }
            r.method == "DELETE" && path == "/device_sign_in" -> {
                revoked += bearer!!
                json(200, mapOf("object" to "device_sign_in", "deleted" to true))
            }
            r.method == "GET" && path == "/capture_groups" -> listAnswer?.invoke() ?: json(200, mapOf("object" to "list", "data" to open, "has_more" to false, "next_cursor" to null))
            r.method == "GET" && path == "/account" -> json(200, mapOf("object" to "account", "id" to "acct_1", "key" to key))
            r.method == "GET" && path.startsWith("/scans/") && path.endsWith("/items") -> {
                val all = items[path.split('/')[2]].orEmpty()
                val after = r.url.substringAfter("starting_after=", "").substringBefore('&')
                val from = if (after.isEmpty()) 0 else all.indexOfFirst { it["item_id"] == after } + 1
                val page = all.drop(from).take(itemsPage)
                json(200, mapOf("object" to "list", "data" to page, "has_more" to (from + page.size < all.size)))
            }
            else -> null
        }
    }

    companion object {
        fun group(id: String, name: String?, ref: String?, kind: String = "container", items: Int = 0): Map<String, Any?> = mapOf(
            "id" to id, "object" to "capture_group_summary", "livemode" to false, "kind" to kind, "external_ref" to ref, "name" to name,
            "defaults" to null, "item_count" to items.toLong(), "created_at" to "2026-11-22T08:00:00Z", "updated_at" to "2026-11-22T09:00:00Z",
        )
    }
}

class WorkerSignInTest {
    private val worlds = ArrayList<FrontWorld>()
    private val secrets = MemorySecretStore()
    private var disconnects = 0

    private fun world(base: FrontWorld = FrontWorld()): FrontWorld = base.also { worlds += it }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    private fun FrontWorld.setup(): WorkerSignInSetup = WorkerSignInSetup(
        BASE, api, File(root, "install"), "com.example.app", "Example Phone · Android 15", secrets, apiOptions,
        connected = { attach(it) }, disconnected = { disconnects++ },
    )

    private fun FrontWorld.server(): SignInServer = SignInServer(api).also {
        it.codes["sam@example.com"] = "482113"
        it.members["sam@example.com"] = listOf("acct_1" to "Example Timber Co")
        engine.configureForWorkerSignIn(setup())
    }

    private fun FrontWorld.signIn(s: SignInServer): DeviceSignIn = assertIs<SignInStep.SignedIn>(engine.verifySignInCode("sam@example.com", "482113")).signIn

    private fun FrontWorld.captured(tags: Int = 2, ref: String = "MSKU1234567"): LogGroup {
        val g = engine.group(ref, ref, GroupKind.Container)
        val p = pass(g)
        p.tags(*Array(tags) { "T$it" })
        p.end()
        return g
    }

    private fun last(w: FrontWorld, path: String): HttpRequest = w.api.requests.last { it.url.removePrefix(BASE).startsWith(path) }

    // ---- the sign-in state machine ----

    @Test
    fun theCodeRequestCarriesOnlyTheEmailAndNoCredential() {
        val w = world()
        w.server()
        w.engine.requestSignInCode("  Sam@Example.com ")
        val r = last(w, "/device_sign_in/code")
        assertEquals("""{"email":"sam@example.com"}""", String(r.body!!))
        assertNull(r.headers["Authorization"])
        assertFailsWith<SignInProblem.NotAnEmail> { w.engine.requestSignInCode("sam") }
        assertEquals("Type your email, like name@example.com.", SignInProblem.NotAnEmail.message)
    }

    @Test
    fun aRightCodeSignsInWithThisInstallationAndKeepsTheSignIn() {
        val w = world()
        val s = w.server()
        assertNull(w.engine.configureForWorkerSignIn(w.setup()), "first run: nobody signed in")
        val signIn = w.signIn(s)
        val body = w.api.body(last(w, "/device_sign_in/verify"))
        assertEquals(File(w.root, "install/installation-id").readText(), body["installation_id"])
        assertEquals("482113", body["code"])
        assertEquals("Example Phone · Android 15", body["device_label"])
        assertNull(last(w, "/device_sign_in/verify").headers["Authorization"])
        assertEquals("Example Timber Co", signIn.organisation.name)
        assertTrue(signIn.isTestMode)
        assertEquals(signIn, w.engine.deviceSignIn)
        assertTrue(w.engine.isConfigured)
        assertFalse(signIn.toString().contains(signIn.secret), "the secret is never printed")
        // On the wire exactly a publishable key: the secret, the installation, the app.
        w.engine.openGroups(null, null, null)
        val list = last(w, "/capture_groups")
        assertEquals("Bearer ${signIn.secret}", list.headers["Authorization"])
        assertEquals(body["installation_id"], list.headers["Timbereye-Installation-Id"])
        assertEquals("com.example.app", list.headers["Timbereye-App-Id"])
        // Kept: the next launch is signed in without asking.
        val again = world(w.relaunch())
        assertEquals(signIn, again.engine.configureForWorkerSignIn(again.setup()))
        assertTrue(again.engine.isConfigured)
    }

    @Test
    fun aWrongOrExpiredCodeSaysSoInOneLine() {
        val w = world()
        val s = w.server()
        assertFailsWith<SignInProblem.WrongCode> { w.engine.verifySignInCode("sam@example.com", "000000") }
        s.codes["sam@example.com"] = "999999" // a newer code was sent: the old one is expired
        val p = assertFailsWith<SignInProblem.WrongCode> { w.engine.verifySignInCode("sam@example.com", "482113") }
        assertEquals("That code did not work. It may be mistyped or more than 10 minutes old. Check the newest email, or send a new code.", p.message)
        assertNull(w.engine.deviceSignIn)
        assertNull(secrets.load())
        assertFailsWith<SignInProblem.WrongCode> { w.engine.verifySignInCode("sam@example.com", " ") }
    }

    @Test
    fun refusalsBecomeOneLineForTheWorker() {
        val w = world()
        val s = w.server()
        assertEquals(SignInProblem.NotOnATeam, runCatching { s.codes["kim@example.com"] = "1"; w.engine.verifySignInCode("kim@example.com", "1") }.exceptionOrNull())
        val cases = mapOf(
            s.error(429, "rate_limited") to SignInProblem.TooManyTries, s.error(503, "email_unavailable") to SignInProblem.EmailUnavailable,
            s.error(400, "parameter_invalid") to SignInProblem.NotAnEmail,
        )
        for ((answer, problem) in cases) {
            w.api.inject = { answer }
            assertEquals(problem, runCatching { w.engine.requestSignInCode("sam@example.com") }.exceptionOrNull())
        }
        w.api.inject = { null }
        w.api.online = false
        val p = assertFailsWith<SignInProblem.NoSignal> { w.engine.requestSignInCode("sam@example.com") }
        assertEquals("No signal. Move to signal and try again.", p.message)
        assertEquals("Something went wrong. Try again.", SignInProblem.Other("x").message)
        assertEquals("Sign-in emails are not working right now. Try again later, or ask whoever runs Timbereye at your company.", SignInProblem.EmailUnavailable.message)
        assertEquals("Too many tries. Wait a minute, then try again.", SignInProblem.TooManyTries.message)
        assertEquals("This email is not set up to scan yet. Ask whoever runs Timbereye at your company to add it under Team › Scanners.", SignInProblem.NotOnATeam.message)
    }

    @Test
    fun severalOrganisationsAskWhichOnceThenTheChoiceIsRemembered() {
        val w = world()
        val s = w.server()
        s.members["sam@example.com"] = listOf("acct_1" to "Example Timber Co", "acct_2" to "Example Export Ltd")
        val ask = assertIs<SignInStep.ChooseOrganisation>(w.engine.verifySignInCode("sam@example.com", "482113"))
        assertEquals(listOf("Example Timber Co", "Example Export Ltd"), ask.organisations.map { it.name })
        assertNull(w.engine.deviceSignIn)
        val signIn = w.engine.chooseOrganisation(ask.organisations[1], ask.choice)
        assertEquals("acct_2", signIn.organisation.id)
        assertEquals(File(w.root, "install/installation-id").readText(), w.api.body(last(w, "/device_sign_in/choose"))["installation_id"])
        // Signed out, then in again: the organisation chosen last is asked for, so no chooser.
        w.engine.signOut()
        assertIs<SignInStep.SignedIn>(w.engine.verifySignInCode("sam@example.com", "482113"))
        assertEquals("acct_2", w.api.body(last(w, "/device_sign_in/verify"))["organisation_id"])
        // An expired choice (10 minutes) is the wrong-code line; the app returns to Email.
        w.engine.signOut()
        File(w.root, "last-organisation").delete()
        s.expiredChoice = true
        val again = assertIs<SignInStep.ChooseOrganisation>(w.engine.verifySignInCode("sam@example.com", "482113"))
        assertFailsWith<SignInProblem.WrongCode> { w.engine.chooseOrganisation(again.organisations[0], again.choice) }
    }

    @Test
    fun theEmailLinkSignsInLikeTheCodeAndKeepsNoKernelToken() {
        val w = world()
        w.server()
        val link = "timbereye-capture://signed-in#access_token=ey.abc%2Bdef&refresh_token=r1&expires_in=3600&token_type=bearer"
        assertIs<SignInStep.SignedIn>(w.engine.signInFromEmailLink(link))
        val r = last(w, "/device_sign_in/link")
        assertNull(r.headers["Authorization"])
        val body = w.api.body(r)
        assertEquals("ey.abc+def", body["access_token"])
        assertEquals("r1", body["refresh_token"])
        assertEquals(File(w.root, "install/installation-id").readText(), body["installation_id"])
        val kept = String(secrets.load()!!)
        assertFalse(kept.contains("ey.abc") || kept.contains("r1\""), "the link's tokens are never kept")
    }

    @Test
    fun aLinkUsedOnAnotherDeviceOrExpiredSaysTypeTheCode() {
        val w = world()
        w.server()
        val p = assertFailsWith<SignInProblem.LinkDidNotWork> { w.engine.signInFromEmailLink("timbereye-capture://signed-in#access_token=used&refresh_token=r") }
        assertEquals("That link did not work. Type the code from the email instead.", p.message)
        val before = w.api.requests.size
        for (bad in listOf("timbereye-capture://signed-in#error=access_denied", "timbereye-capture://signed-in#mfa_challenge=1&access_token=a", "timbereye-capture://signed-in")) {
            assertFailsWith<SignInProblem.LinkDidNotWork> { w.engine.signInFromEmailLink(bad) }
        }
        assertEquals(before, w.api.requests.size, "a link without a usable token sends nothing")
        assertNull(w.engine.deviceSignIn)
    }

    @Test
    fun theIntentFilterLinksAreToldApart() {
        assertTrue(EmailLink.isSignInLink("timbereye-capture://signed-in#access_token=a"))
        assertTrue(EmailLink.isSignInLink("timbereye-capture://signed-in?access_token=a"))
        assertTrue(EmailLink.isSignInLink("timbereye-capture://signed-in"))
        assertFalse(EmailLink.isSignInLink("timbereye-capture://pair?token=te_test_ct_a_b&group_id=grp_1"))
        assertFalse(EmailLink.isSignInLink("https://signed-in.example.com/"))
        assertFalse(EmailLink.isSignInLink("signed-in"))
        assertEquals(mapOf("access_token" to "a b", "refresh_token" to "", "x" to "1=2"), EmailLink.fields("timbereye-capture://signed-in#access_token=a+b&refresh_token&x=1%3D2"))
        assertEquals("q", EmailLink.fields("timbereye-capture://signed-in?access_token=q")["access_token"])
    }

    // ---- the credential: kept, removed ----

    @Test
    fun signOutWithNothingOnThePhoneRevokesAndForgets() {
        val w = world()
        val s = w.server()
        val signIn = w.signIn(s)
        w.engine.openGroups(null, null, null)
        assertTrue(File(w.root, "open-groups.json").exists())
        w.engine.signOut()
        val del = last(w, "/device_sign_in")
        assertEquals("DELETE", del.method)
        assertEquals("Bearer ${signIn.secret}", del.headers["Authorization"])
        assertTrue(signIn.secret in s.revoked)
        assertNull(secrets.load(), "the kept sign-in is deleted")
        assertFalse(File(w.root, "open-groups.json").exists(), "and the list copy")
        assertNull(w.engine.deviceSignIn)
        assertFalse(w.engine.isConfigured)
        assertEquals(1, disconnects)
        val again = world(w.relaunch())
        assertNull(again.engine.configureForWorkerSignIn(again.setup()))
        // Offline the phone forgets it all the same; the office can revoke it.
        w.signIn(s)
        w.api.online = false
        w.engine.signOut()
        assertNull(secrets.load())
    }

    @Test
    fun signOutIsRefusedWhileLogsAreOnThePhone() {
        val w = world()
        val s = w.server()
        w.signIn(s)
        w.api.online = false
        w.captured(tags = 8)
        val refused = assertFailsWith<SignOutRefused> { w.engine.signOut() }
        assertEquals(8, refused.logs)
        assertEquals("8 logs are still on this phone. Get signal so they upload, then sign out.", refused.message)
        assertEquals("1 log is still on this phone. Get signal so it uploads, then sign out.", SignOutRefused(1).message)
        assertNotNull(secrets.load(), "nothing changed")
        assertTrue(w.engine.isConfigured)
        assertEquals("8 logs on this phone, waiting for signal", w.engine.uploads.title)
        w.api.online = true
        w.syncNow()
        assertEquals("Everything uploaded", w.engine.refreshUploads().title)
        w.engine.signOut()
    }

    @Test
    fun theOfficeSigningThePhoneOutMidUseKeepsTheCapturesAndAsksForSignInAgain() {
        val w = world()
        val s = w.server()
        val first = w.signIn(s)
        val g = w.captured(tags = 3)
        s.revoked += first.secret // the office signs the phone out on the Team page
        w.syncNow()
        assertTrue(w.engine.deviceSignInRefused, "a 401 to a device sign-in means signed out")
        val summary = w.engine.refreshUploads()
        assertEquals(TimbereyeProblem.SignedOut, summary.problem)
        assertEquals(3, summary.logsOnPhone)
        assertEquals("Signed out", TimbereyeProblem.SignedOut.title)
        assertTrue(w.journal.scans().all { it.state == ScanState.CAPTURED && it.sync.failure == null }, "nothing deleted, nothing marked failed")
        assertEquals(3, g.logs.size)
        assertFailsWith<OpenGroupsProblem.SignedOut> { w.engine.openGroups(null, null, null) }
        // The same person signs in again to the same organisation: the logs upload with the new sign-in.
        val second = w.signIn(s)
        assertFalse(w.engine.deviceSignInRefused)
        w.syncNow()
        assertTrue(w.engine.refreshUploads().isEverythingUploaded)
        assertEquals("Bearer ${second.secret}", w.api.requests.last { it.url.endsWith("/submit") }.headers["Authorization"])
    }

    @Test
    fun aSignInToAnotherOrganisationWaitsForTheLogsOfTheLastOne() {
        val w = world()
        val s = w.server()
        s.members["sam@example.com"] = listOf("acct_1" to "Example Timber Co", "acct_2" to "Example Export Ltd")
        val ask = assertIs<SignInStep.ChooseOrganisation>(w.engine.verifySignInCode("sam@example.com", "482113"))
        w.engine.chooseOrganisation(ask.organisations[0], ask.choice)
        w.api.online = false
        w.captured(tags = 2)
        w.api.online = true
        s.revoked += s.issued.last()
        w.syncNow() // refused: still on the phone
        val p = assertFailsWith<SignInProblem.LogsFromAnotherSignIn> { w.engine.chooseOrganisation(ask.organisations[1], ask.choice) }
        assertEquals("2 logs from Example Timber Co (test) are still on this phone. Sign in to Example Timber Co (test) so they upload first.", p.message)
        assertTrue(s.issued.last() in s.revoked, "the unused sign-in is given back")
        assertEquals("acct_1", String(secrets.load()!!).let { (Json.parse(it) as Map<*, *>)["organisation"] }.let { (it as Map<*, *>)["id"] })
    }

    // ---- the list ----

    @Test
    fun theListIsKeptForOfflineWithWhenItWasFetched() {
        val w = world()
        val s = w.server()
        w.signIn(s)
        s.open = listOf(SignInServer.group("grp_2", "MSKU7654321", "load_2", items = 12), SignInServer.group("grp_1", null, "load_1", kind = "truck_load"))
        val page = w.engine.openGroups(null, null, null)
        assertEquals(listOf("MSKU7654321", "load_1"), page.groups.map { it.title })
        assertEquals(12, page.groups[0].logCount)
        assertEquals(GroupKind.TruckLoad, page.groups[1].kind)
        assertEquals("/capture_groups?limit=50", last(w, "/capture_groups").url.removePrefix(BASE))
        w.engine.openGroups("MSKU", GroupKind.Container, "grp_9")
        assertEquals("/capture_groups?q=MSKU&kind=container&limit=50&starting_after=grp_9", last(w, "/capture_groups").url.removePrefix(BASE))
        assertEquals(page, w.engine.cachedOpenGroups(), "only the unfiltered first page is kept")
        w.api.online = false
        assertFailsWith<OpenGroupsProblem.NoSignal> { w.engine.openGroups(null, null, null) }
        val again = world(w.relaunch())
        again.engine.configureForWorkerSignIn(again.setup())
        assertEquals(page, again.engine.cachedOpenGroups(), "kept across a relaunch, with its time")
        w.api.online = true
        s.listAnswer = { s.error(403, "organisation_now_live") }
        assertFailsWith<OpenGroupsProblem.OrganisationNowLive> { w.engine.openGroups(null, null, null) }
    }

    @Test
    fun theStatusLineSaysWhereTheLogsAre() {
        assertEquals("Everything uploaded", UploadSummary().title)
        val g = UploadSummary.Group("l", "grp_1", "MSKU1234567", null, GroupKind.Container, 8, 0)
        assertEquals("8 logs on this phone, waiting for signal", UploadSummary(8, 1, listOf(g)).title)
        assertEquals("Uploading 8 logs", UploadSummary(8, 1, listOf(g), isUploading = true).title)
        assertEquals("1 photo on this phone, waiting for signal", UploadSummary(0, 1, listOf(g.copy(logs = 0, photos = 1))).title)
        assertEquals(8, UploadSummary(8, 1, listOf(g)).logsOnPhone("grp_1"))
    }

    // ---- rights up front ----

    @Test
    fun rightsReadUpFrontHideChangeAndStandOffline() {
        val w = world()
        val s = w.server()
        w.signIn(s)
        val g = w.engine.group("grp_1")
        val model = ScannerModel(g, ScannerOptions(), w.engine)
        assertTrue(model.canEditSpec, "not known yet: assumed allowed")
        s.key = mapOf("kind" to "device", "spec" to "read", "remaining_today" to mapOf("scans_per_day" to 40L))
        val r = w.engine.refreshKeyRights()
        assertEquals(CredentialRights(canChangeSpec = false, isFromServer = true, remainingToday = mapOf("scans_per_day" to 40)), r)
        assertFalse(model.canEditSpec)
        assertEquals("Set by your office", model.specLockText)
        // Offline after a relaunch: the last answer stands.
        w.api.online = false
        val again = world(w.relaunch())
        again.engine.configureForWorkerSignIn(again.setup())
        again.engine.refreshKeyRights()
        assertFalse(ScannerModel(again.engine.group("grp_1"), ScannerOptions(), again.engine).canEditSpec)
        w.api.online = true
        s.key = mapOf("kind" to "device", "spec" to "write")
        again.engine.refreshKeyRights()
        val m2 = ScannerModel(again.engine.group("grp_1"), ScannerOptions(), again.engine)
        assertTrue(m2.canEditSpec)
    }

    // ---- final values, display only ----

    @Test
    fun finalValuesAreShownForThisPhonesLogsAndNeverWrittenBack() {
        val w = world()
        val s = w.server()
        w.signIn(s)
        val g = w.engine.group("ctr_1", "MSKU1234567", GroupKind.Container)
        g.spec = LogSpec(5.8, "PIRA")
        val p = w.pass(g, ScanMode.QrScale)
        p.measure("TE-1")
        p.measure("TE-2")
        p.end()
        w.syncNow()
        val m = w.journal.scans().single()
        val serverId = m.sync.serverScanId!!
        val model = ScannerModel(g, ScannerOptions(), w.engine)
        val estimate = g.logs.map { it.diameterShortM }
        assertEquals("JAS, device estimate", model.volumeLabel(g.volume()))
        assertEquals("Estimate", model.badge(g.logs[0]))
        // One of two final.
        val (a, b) = m.items
        val outline = listOf(listOf(0.1, 0.1), listOf(0.9, 0.1), listOf(0.5, 0.9))
        val lines = listOf(listOf(listOf(0.1, 0.5), listOf(0.9, 0.5)), listOf(listOf(0.5, 0.1), listOf(0.5, 0.9)))
        fun item(id: String, client: String?, short: Double, final: Boolean, geometry: Boolean = false) = mapOf(
            "item_id" to id, "client_id" to client, "status" to "measured", "final" to final,
            "measurement" to mapOf("stage" to "server_refined", "diameter_short_m" to 0.3, "diameter_long_m" to 0.31, "effective_short_m" to short, "effective_long_m" to short + 0.01) +
                if (geometry) mapOf("perimeter" to outline, "diameter_lines" to lines) else emptyMap(),
        )
        s.items[serverId] = listOf(item("itm_a", a.clientId, 0.333, true, geometry = true), item("itm_b", b.clientId, 0.4, false))
        w.engine.refreshFinals(force = true)
        assertEquals(0.333, g.logs[0].diameterShortM)
        assertEquals(outline, g.logs[0].finalPerimeter, "the server's outline is kept for the log page")
        assertEquals(lines, g.logs[0].finalDiameterLines)
        assertNull(g.logs[1].finalPerimeter)
        assertTrue(g.logs[0].isFinal)
        assertEquals(estimate[0], g.logs[0].estimateDiameterShortM, "the phone's estimate is kept beside")
        assertEquals("Final", model.badge(g.logs[0]))
        assertEquals("JAS · 1 of 2 final", model.volumeLabel(g.volume()))
        // Both final, one matched by the server item id the journal recorded (no client_id), across two pages.
        s.itemsPage = 1
        s.items[serverId] = listOf(item("itm_a", a.clientId, 0.333, true, geometry = true), item(m.sync.itemServerIds[b.clientId]!!, null, 0.41, true))
        w.engine.refreshFinals(force = true)
        assertEquals("JAS, final", model.volumeLabel(g.volume()))
        assertTrue(g.volume().isFinal)
        assertTrue(w.api.requests.any { it.url.contains("starting_after=itm_a") })
        // Display only: the journal still holds the device estimates; a relaunch reads the kept values.
        assertEquals(estimate, w.journal.scans().single().items.map { it.measurement!!.diameterShortM })
        val again = world(w.relaunch())
        assertEquals(0.41, again.engine.group("ctr_1", "MSKU1234567", GroupKind.Container).also { it.reload() }.logs[1].diameterShortM)
        assertEquals(outline, again.engine.group("ctr_1", "MSKU1234567", GroupKind.Container).also { it.reload() }.logs[0].finalPerimeter, "geometry survives a relaunch")
        // All final: never asked again.
        val asked = w.api.requests.size
        w.engine.refreshFinals(force = true)
        assertEquals(asked, w.api.requests.size)
    }

    @Test
    fun finalValuesAreAskedForWithABackoff() {
        val w = world()
        val s = w.server()
        w.signIn(s)
        val g = w.engine.group("ctr_2", null, GroupKind.Container)
        g.spec = LogSpec(5.8, "PIRA")
        w.pass(g, ScanMode.QrScale).also { it.measure("TE-1") }.end()
        w.syncNow()
        fun asks() = w.api.requests.count { it.method == "GET" && it.url.contains("/items") }
        w.engine.refreshFinals()
        assertEquals(1, asks())
        w.engine.refreshFinals()
        assertEquals(1, asks(), "not due yet")
        w.clock.advanceSeconds(31)
        w.engine.refreshFinals()
        assertEquals(2, asks(), "due after 30 s")
        // Within 10 minutes of the upload the wait stays 30 s (the outline arrives soon after the server refines).
        w.clock.advanceSeconds(31)
        w.engine.refreshFinals()
        assertEquals(3, asks(), "still every 30 s in the first 10 minutes")
        w.engine.refreshFinals()
        assertEquals(3, asks(), "not due again yet")
        w.engine.refreshFinals(force = true)
        assertEquals(4, asks(), "a scanner appearing asks at once")
    }
}
