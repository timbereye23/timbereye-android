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
import com.timbereye.json.Json
import com.timbereye.sync.ScanState
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** The network seam against a fake server: headers, the open key, the error table, the spec push (the front door specification). */
class NetworkTest {
    private val worlds = ArrayList<FrontWorld>()

    private fun world(): FrontWorld = FrontWorld().also { worlds += it }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    private val uuid = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    @Test
    fun everyApiRequestCarriesTheKeyTheInstallationAndTheApp() {
        val w = world()
        w.configure()
        val g = w.engine.group("ctr_4821", "MSKU1234567", GroupKind.Container)
        val p = w.pass(g)
        p.tags("T")
        p.end()
        w.syncNow()
        assertTrue(w.api.requests.size >= 4, w.api.log().toString())
        val install = File(w.root, "install/installation-id").readText()
        assertTrue(uuid.matches(install), "a lowercase UUID: $install")
        for (r in w.api.requests) {
            assertEquals("Bearer $KEY", r.headers["Authorization"], "no token exchange: the key itself")
            assertEquals(install, r.headers["Timbereye-Installation-Id"])
            assertEquals("com.example.app", r.headers["Timbereye-App-Id"])
        }
        assertTrue(w.api.log().none { it.contains("capture_tokens") })
        // Created once per install: a relaunch and a new key keep it.
        val again = w.relaunch().also { worlds += it }
        again.configure("te_test_pk_other_s3cretvalue9999")
        assertEquals(install, File(w.root, "install/installation-id").readText())
    }

    @Test
    fun secretAndRestrictedKeysAreRefusedOnTheDeviceBeforeAnyRequest() {
        for (k in listOf("te_live_sk_abc_123456789012", "te_test_sk_abc_123456789012", "te_test_rk_abc_123456789012", "sk_live_123", "te_test_pk_x")) {
            val w = world()
            assertFalse(w.configure(k))
            val g = w.engine.group("r", null, GroupKind.Other)
            val p = assertIs<TimbereyeProblem.InvalidKey>(g.problem)
            assertEquals("This key cannot be used in an app", p.title)
            assertTrue(w.api.requests.isEmpty())
            assertFalse(w.engine.isConfigured)
        }
        val w = world()
        w.configure("te_live_sk_abc_123456789012")
        assertTrue((w.engine.credentialProblem as TimbereyeProblem.InvalidKey).reason.startsWith("That is a secret or restricted key."))
    }

    @Test
    fun openingAGroupIsKeyedByTheLocalGroupNeverByTheBody() = runBlocking {
        val w = world()
        w.configure()
        // Two loads of the same container, the worker starting a new group each time: two keys, two groups.
        for (n in 1..2) {
            val g = w.engine.group("MSKU1234567", "MSKU1234567", GroupKind.Container, ExistingGroupChoice.New)
            val p = w.pass(g)
            p.tags("L$n")
            p.end()
            w.syncNow()
        }
        val opens = w.api.requests.filter { it.url.endsWith("/groups/open") }
        assertEquals(2, opens.size)
        assertEquals(w.api.body(opens[0]).filterKeys { it != "started_at" }, w.api.body(opens[1]).filterKeys { it != "started_at" }, "the same body but for when each was started")
        assertTrue(opens.all { w.api.body(it)["existing"] == "new" })
        assertNotEquals(opens[0].headers["Idempotency-Key"], opens[1].headers["Idempotency-Key"])
        assertEquals(2, w.api.groups.size, "the second load is a new group, not a replay of the first one")
        assertTrue(opens.all { Regex("^[0-9a-f-]{36}:open$").matches(it.headers["Idempotency-Key"]!!) })
    }

    @Test
    fun theOpenBodyIsFixedAtTheFirstAttemptAndARetryAfterARefusalUsesANewEpoch() {
        val w = world()
        w.configure()
        val g = w.engine.group("ctr_e", "MSKU1", GroupKind.Container)
        g.spec = LogSpec(5.8, "PIRA")
        val p = w.pass(g)
        p.tags("A")
        p.end()
        w.api.inject = { r -> if (r.url.endsWith("/groups/open")) w.api.answer(403, "live_mode_not_enabled") else null }
        w.syncNow()
        val first = w.api.requests.single { it.url.endsWith("/groups/open") }
        assertEquals("${g.localId}:open", first.headers["Idempotency-Key"])
        val body = w.api.body(first)
        assertEquals<Map<*, *>>(
            mapOf("kind" to "container", "external_ref" to "ctr_e", "name" to "MSKU1", "defaults" to mapOf("species" to "PIRA", "length" to mapOf("value_m" to 5.8)), "existing" to "auto"),
            body.filterKeys { it != "started_at" },
        )
        assertTrue(body["started_at"] is String, "when the worker started the group")
        assertEquals(TimbereyeProblem.LiveModeNotEnabled, g.problem)
        assertEquals("Live mode is not on yet", g.problem!!.title)

        // The worker changes the spec meanwhile; the open body stays the first one. Live mode turns on; 15 minutes later it goes again.
        g.spec = LogSpec(11.8, "PITA")
        w.api.inject = { null }
        w.clock.advanceSeconds(15 * 60)
        w.engine.service()
        w.syncNow()
        val opens = w.api.requests.filter { it.url.endsWith("/groups/open") }
        assertEquals("${g.localId}:open:e1", opens.last().headers["Idempotency-Key"], "a permanent refusal is replayed under the old key, so the retry has a new epoch")
        assertEquals(w.api.body(first), w.api.body(opens.last()))
        assertEquals(SaveStatus.Uploaded, g.sync)
        assertEquals(mapOf("species" to "PITA", "length_m" to 11.8), w.api.groups.values.single().defaults.filterValues { it != null }, "then the worker's spec is PATCHed")
    }

    @Test
    fun a401WaitsWithoutFailingAnythingAndTheNextSuccessClearsIt() {
        val w = world()
        w.configure()
        val g = w.engine.group("ctr_a", null, GroupKind.Container)
        val p = w.pass(g)
        p.tags("A")
        p.end()
        w.api.inject = { w.api.answer(401, "key_revoked") }
        w.syncNow()
        val m = w.journal.scans().single()
        assertNull(m.sync.failure, "nothing marked failed")
        assertEquals(ScanState.CAPTURED, m.state)
        val problem = assertIs<TimbereyeProblem.CredentialsRejected>(g.problem)
        assertEquals("Timbereye refused the app's key", problem.title)
        assertIs<SaveStatus.NeedsAttention>(g.sync)
        w.api.inject = { null }
        w.syncNow()
        assertNull(w.engine.credentialProblem)
        assertEquals(SaveStatus.Uploaded, g.sync)
    }

    @Test
    fun theErrorTableMapsEachAnswerToWhatTheWorkerSees() {
        val cases = listOf(
            Triple(403, "app_not_allowed", TimbereyeProblem.AppNotAllowed as TimbereyeProblem),
            Triple(403, "live_mode_not_enabled", TimbereyeProblem.LiveModeNotEnabled),
            Triple(429, "daily_cap_reached", TimbereyeProblem.DailyLimitReached),
        )
        for ((status, code, expected) in cases) {
            val w = world()
            w.configure()
            val g = w.engine.group("ctr_$code", null, GroupKind.Container)
            val p = w.pass(g)
            p.tags("A")
            p.end()
            w.api.inject = { r -> if (r.url.endsWith("/scans")) HttpResponse(status, mapOf("Retry-After" to "7200"), Json.writeCompact(mapOf("error" to mapOf("code" to code, "message" to code))).toByteArray()) else null }
            w.syncNow()
            assertEquals(expected, g.problem, code)
            assertEquals(1, g.logs.size, "scans kept")
            assertEquals(expected.title, g.sync.title)
        }
        assertEquals(
            "Today's limit for this app is reached",
            TimbereyeProblem.DailyLimitReached.title,
        )
        assertEquals(
            "Scans are saved on this phone and upload automatically when the limit resets (midnight UTC), or sooner if your office raises it.",
            TimbereyeProblem.DailyLimitReached.message,
        )
    }

    @Test
    fun theDailyLimitIsTransientAndHonoursRetryAfter() {
        val w = world()
        w.configure()
        val g = w.engine.group("ctr_d", null, GroupKind.Container)
        val p = w.pass(g)
        p.tags("A")
        p.end()
        w.api.inject = { r -> if (r.url.endsWith("/scans")) HttpResponse(429, mapOf("Retry-After" to "1800"), Json.writeCompact(mapOf("error" to mapOf("code" to "daily_cap_reached"))).toByteArray()) else null }
        val before = w.clock.now
        w.sync!!.syncPending()
        val m = w.journal.scans().single()
        assertNull(m.sync.failure, "transient")
        assertTrue(m.sync.nextAttemptAtMillis!! - before >= 1_800_000L, "backoff honours Retry-After")
        assertEquals(TimbereyeProblem.DailyLimitReached, g.problem)
    }

    @Test
    fun withoutSignalTheGroupSaysSavedOnThisPhoneWaitingForSignal() {
        val w = world()
        w.configure()
        w.api.online = false
        val g = w.engine.group("ctr_o", null, GroupKind.Container)
        assertEquals(SaveStatus.Empty, g.sync)
        val p = w.pass(g)
        p.tags("A")
        assertEquals("Saved on this phone, waiting for signal", g.sync.title)
        p.end()
        w.syncNow()
        assertEquals(SaveStatus.WaitingForSignal, g.sync)
        assertEquals(1, g.logs.size)
    }

    // ---- the spec (the Android defect: a spec change now updates the group, as on the iPhone) ----

    @Test
    fun aSpecChangeOnThePhoneUpdatesTheGroupForNewLogsOnly() {
        val w = world()
        w.configure()
        w.api.groups["grp_S"] = FakeApi.Group("grp_S", "container", "c", "N")
        val g = w.engine.group("grp_S")
        g.spec = LogSpec(5.8, "PIRA", "A")
        val patch = w.api.requests.single { it.method == "PATCH" }
        assertTrue(patch.url.endsWith("/groups/grp_S"))
        assertTrue(patch.headers["Idempotency-Key"]!!.startsWith("grp_S:spec:"))
        assertEquals(mapOf("defaults" to mapOf("species" to "PIRA", "length" to mapOf("value_m" to 5.8), "grade" to "A"), "apply_to_existing" to "none"), w.api.body(patch))
        assertNull(w.engine.record(g.localId)!!.pendingSpec, "sent")
        assertEquals("PIRA", w.api.groups["grp_S"]!!.defaults["species"])
        // The logs scanned under it carry it, as the group default.
        val p = w.pass(g, ScanMode.QrScale)
        p.measure("M")
        assertEquals(5.8, g.logs.single().lengthM)
        assertEquals("PIRA", w.journal.scans().single().scan.attributes.species)
    }

    @Test
    fun aSpecChangeOfflineIsQueuedKeptAcrossARelaunchAndAppliedWhenSignalReturns() {
        val w = world()
        w.configure()
        w.api.groups["grp_Q"] = FakeApi.Group("grp_Q", "container", "c", "N")
        val g = w.engine.group("grp_Q")
        w.api.online = false
        g.spec = LogSpec(3.9, "EUGR")
        assertEquals(LogSpec(3.9, "EUGR"), w.engine.record(g.localId)!!.pendingSpec)
        assertTrue(w.api.requests.none { it.method == "PATCH" })

        val again = w.relaunch().also { worlds += it }
        again.configure()
        val g2 = again.engine.group("grp_Q")
        assertEquals(LogSpec(3.9, "EUGR"), g2.spec, "the worker's spec survives the relaunch")
        w.api.online = true
        again.engine.service()
        val patch = w.api.requests.single { it.method == "PATCH" }
        assertEquals("none", w.api.body(patch)["apply_to_existing"])
        assertNull(again.engine.record(g2.localId)!!.pendingSpec)
        assertEquals("EUGR", w.api.groups["grp_Q"]!!.defaults["species"])
    }

    @Test
    fun aSpecChosenBeforeAReferenceGroupExistsIsSentOnceItIsOpened() {
        val w = world()
        w.configure()
        val g = w.engine.group("ctr_p", null, GroupKind.Container)
        val p = w.pass(g)
        p.tags("A")
        p.end()
        g.spec = LogSpec(5.8, "PIRA")
        assertTrue(w.api.requests.isEmpty(), "no group on the server yet")
        w.syncNow()
        assertEquals("PIRA", w.api.groups.values.single().defaults["species"])
        assertNull(w.engine.record(g.localId)!!.pendingSpec)
    }

    @Test
    fun aReadOnlyKeyDropsThePendingSpecAndTheSpecCardSaysSetByYourOffice() {
        val w = world()
        w.configure()
        w.api.specReadOnly = true
        w.api.groups["grp_R"] = FakeApi.Group("grp_R", "container", "c", "N").also { it.defaults = mapOf("species" to "PIRA") }
        val g = w.engine.group("grp_R")
        val model = ScannerModel(g, ScannerOptions(), w.engine)
        assertTrue(model.canEditSpec, "not known until the server says")
        assertTrue(model.setSpec(LogSpec(5.8, "PITA")))
        assertNull(w.engine.record(g.localId)!!.pendingSpec, "dropped")
        assertFalse(model.canEditSpec)
        assertEquals("Set by your office", model.specLockText)
        assertFalse(model.setSpec(LogSpec(species = "X")))
        assertEquals("PIRA", w.api.groups["grp_R"]!!.defaults["species"], "the group keeps its spec")
        assertEquals(LogSpec(5.8, "PITA"), g.spec, "the logs carry what the worker chose")
        // Remembered for the key (Groups/key-rights.json), reset when the key changes.
        val again = w.relaunch().also { worlds += it }
        again.configure()
        assertFalse(ScannerModel(again.engine.group("grp_R"), ScannerOptions(), again.engine).canEditSpec)
        val other = w.relaunch().also { worlds += it }
        other.configure("te_test_pk_newkey_s3cretvalue777")
        assertTrue(ScannerModel(other.engine.group("grp_R"), ScannerOptions(), other.engine).canEditSpec)
    }
}
