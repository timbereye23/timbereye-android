// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.api.ScriptedTransport.Companion.drop
import com.timbereye.api.ScriptedTransport.Companion.error
import com.timbereye.api.ScriptedTransport.Companion.json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TimbereyeApiTest {
    private val sleeper = RecordingSleeper()
    private val tokens = ArrayList<Boolean>()
    private var tokenCounter = 0

    private fun api(t: HttpTransport, provider: TokenProvider = TokenProvider { refresh -> tokens += refresh; "te_test_ct_tok${++tokenCounter}" }, retry: RetryPolicy = RetryPolicy()) =
        TimbereyeApi(t, provider, ApiOptions(baseUrl = "https://api.example/v1/", retry = retry, sleeper = sleeper, random = { 1.0 }, clock = { 1_000_000L }))

    private val create = ScanCreateRequest("c1", "qr_scale", null, null, null, null, null, null, null, null, null, null)

    @Test
    fun sendsBearerAuthIdempotencyKeyAndSortedCompactJson() {
        val t = ScriptedTransport.of(json(200, SCAN_JSON))
        val scan = api(t).createScan(create, "key-1")
        assertEquals("scn_9a2Lk", scan.id)
        val r = t.requests.single()
        assertEquals("https://api.example/v1/scans", r.url)
        assertEquals("Bearer te_test_ct_tok1", r.headers["Authorization"])
        assertEquals("key-1", r.headers["Idempotency-Key"])
        assertEquals("application/json", r.headers["Content-Type"])
        assertEquals("""{"client_id":"c1","method":"qr_scale"}""", String(r.body!!))
    }

    @Test
    fun getsCarryNoIdempotencyKeyAndPostsGetOneWhenNoneIsGiven() {
        val t = ScriptedTransport.of(json(200, SCAN_JSON), json(200, SCAN_JSON))
        val a = api(t)
        a.getScan("scn_9a2Lk")
        a.createScan(create)
        assertNull(t.requests[0].headers["Idempotency-Key"])
        assertNotNull(t.requests[1].headers["Idempotency-Key"])
        assertEquals(1, tokens.size, "the token is fetched once and kept in memory")
    }

    @Test
    fun theSameKeyIsUsedByEveryRetry() {
        val t = ScriptedTransport.of(drop(), error(503, "service_unavailable"), json(200, SCAN_JSON))
        api(t).createScan(create)
        assertEquals(3, t.requests.size)
        assertEquals(1, t.requests.map { it.headers["Idempotency-Key"] }.toSet().size)
        assertEquals(listOf(500L, 1000L), sleeper.sleeps, "backoff 500 then 1000 ms with the jitter pinned at the ceiling")
    }

    @Test
    fun retriesOnTooManyRequestsHonouringRetryAfterSecondsAndDates() {
        val t = ScriptedTransport.of(error(429, "rate_limited", mapOf("Retry-After" to "3")), error(429, "rate_limited", mapOf("Retry-After" to "Mon, 01 Jan 1970 00:16:42 GMT")), json(200, SCAN_JSON))
        api(t).getScan("scn_1")
        // 3 s; and the HTTP date is 1002 s after the epoch while the clock says 1000 s: 2 s.
        assertEquals(listOf(3000L, 2000L), sleeper.sleeps)
    }

    @Test
    fun retryAfterIsCapped() {
        val t = ScriptedTransport.of(error(429, "rate_limited", mapOf("Retry-After" to "3600")), json(200, SCAN_JSON))
        api(t).getScan("scn_1")
        assertEquals(listOf(60_000L), sleeper.sleeps)
    }

    @Test
    fun retriesIdempotencyInProgressButNotOtherConflicts() {
        val t = ScriptedTransport.of(error(409, "idempotency_request_in_progress"), json(200, SCAN_JSON))
        api(t).createScan(create, "k")
        assertEquals(2, t.requests.size)

        for ((status, code) in listOf(409 to "idempotency_key_reused", 409 to "resource_exists", 400 to "parameter_invalid", 404 to "resource_missing", 413 to "payload_too_large", 422 to "assignment_required", 403 to "group_not_allowed", 412 to "version_mismatch")) {
            val t2 = ScriptedTransport.of(error(status, code))
            val e = assertFailsWith<TimbereyeApiException.Api> { api(t2).createScan(create, "k") }
            assertEquals(status, e.status)
            assertEquals(code, e.code)
            assertEquals(1, t2.requests.size, "$status $code is never retried")
        }
    }

    @Test
    fun retriesServerErrorsExceptNotImplemented() {
        val t = ScriptedTransport.of(error(500, "internal_error"), error(502, "x"), error(503, "service_unavailable"))
        val e = assertFailsWith<TimbereyeApiException.Server> { api(t).getScan("scn_1") }
        assertEquals(503, e.status)
        assertEquals(3, t.requests.size, "first attempt plus two retries")

        val t501 = ScriptedTransport.of(error(501, "not_implemented"))
        val e501 = assertFailsWith<TimbereyeApiException.Server> { api(t501).getDetectorModel() }
        assertTrue(e501.isNotImplemented)
        assertEquals(1, t501.requests.size)
    }

    @Test
    fun networkErrorsAreRetriedThenSurfacedAsConnection() {
        val t = ScriptedTransport.of(drop(), drop(), drop())
        val e = assertFailsWith<TimbereyeApiException.Connection> { api(t).getScan("scn_1") }
        assertTrue(e.message!!.contains("connection reset"))
        assertEquals(3, t.requests.size)
    }

    @Test
    fun aRejectedTokenIsReaskedOnceWithForceRefresh() {
        val t = ScriptedTransport.of(error(401, "invalid_api_key"), json(200, SCAN_JSON))
        api(t).getScan("scn_1")
        assertEquals(listOf(false, true), tokens)
        assertEquals("Bearer te_test_ct_tok1", t.requests[0].headers["Authorization"])
        assertEquals("Bearer te_test_ct_tok2", t.requests[1].headers["Authorization"])
        assertTrue(sleeper.sleeps.isEmpty(), "the re-ask is not a retry and does not wait")
    }

    @Test
    fun aSecondRejectionIsAnAuthenticationErrorAndAsksOnlyOnce() {
        val t = ScriptedTransport.of(error(401, "invalid_api_key"), error(401, "invalid_api_key"))
        val e = assertFailsWith<TimbereyeApiException.Authentication> { api(t).getScan("scn_1") }
        assertEquals(401, e.status)
        assertEquals(2, t.requests.size)
        assertEquals(listOf(false, true), tokens)
    }

    @Test
    fun anUnavailableTokenIsReported() {
        val t = ScriptedTransport.of()
        val a = api(t, TokenProvider { throw IllegalStateException("signed out") })
        val e = assertFailsWith<TimbereyeApiException.TokenUnavailable> { a.getScan("scn_1") }
        assertTrue(e.message!!.contains("signed out"))
        assertTrue(t.requests.isEmpty())
    }

    @Test
    fun errorObjectsAreMirrored() {
        val t = ScriptedTransport.of(json(409, """{"error":{"type":"invalid_request_error","code":"state_conflict","message":"conflict","param":"group_id","request_id":"req_42","doc_url":"https://docs/x"}}"""))
        val e = assertFailsWith<TimbereyeApiException.InvalidRequest> { api(t).createScan(create, "k") }
        assertEquals("state_conflict", e.code)
        assertEquals("group_id", e.param)
        assertEquals("req_42", e.requestId)
        assertEquals("https://docs/x", e.docUrl)
        assertEquals("invalid_request_error", e.type)
    }

    @Test
    fun nonJsonErrorBodiesFallBackToTheStatus() {
        val t = ScriptedTransport.of(json(404, "<html>nope</html>", mapOf("Request-Id" to "req_h")))
        val e = assertFailsWith<TimbereyeApiException.InvalidRequest> { api(t).getScan("scn_1") }
        assertNull(e.code)
        assertEquals("req_h", e.requestId)
        assertEquals(404, e.status)
    }

    @Test
    fun badSuccessBodiesAreReported() {
        val t = ScriptedTransport.of(json(200, "<html>"))
        assertFailsWith<TimbereyeApiException.BadResponse> { api(t).getScan("scn_1") }
    }

    @Test
    fun typedOperations() {
        val t = ScriptedTransport.of(
            json(200, """{"object":"list","data":[{"id":"itm_1","client_id":"i1","group_id":null,"scan_id":"scn_1"}],"has_more":false,"next_cursor":null}"""),
            json(200, """{"object":"upload_session","image":{"id":"img_1","object":"image","client_id":"x","subject":"group","scan_id":"scn_1","status":"pending_upload","sha256":"ab","content_length":3,"group_id":"grp_1"},"upload":{"session_uri":"https://store/up?id=1","expires_at":"2026-11-23T00:00:00Z"}}"""),
            json(200, """{"object":"list","data":[{"id":"spc_1","code":"PINE","trade_name":"Pine","scientific_name":null,"default_density_kg_m3":510.5}],"has_more":true,"next_cursor":"c1"}"""),
            json(200, """{"object":"list","data":[{"id":"jas","object":"volume_rule","name":"JAS","version":"1","description":"d","output_unit":"m3"}],"has_more":false,"next_cursor":null}"""),
            json(200, """{"id":"grp_1","object":"group","kind":"truck_load","name":"Load 7","defaults":{"species":"PINE"}}"""),
            json(200, """{"object":"model","id":"log-detector","version":"2.1.0","size_bytes":10,"sha256":"ab","licence":"Apache-2.0","input_size":{"width":640,"height":480},"download_url":"https://dl/m","download_url_expires_at":"2026-11-22T10:00:00Z"}"""),
        )
        val a = api(t)
        assertEquals("itm_1", a.addScanItems("scn_1", ScanItemsRequest(ScanItemBodyFixture.items(1)), "k").items.single().id)
        val s = a.createImageUploadSession(CreateImageRequest("group", "frame", "c", "scn_1", "grp_1", null, "a".repeat(64), 3, "image/jpeg", null, null, null, null, null, null), "k2")
        assertEquals("https://store/up?id=1", s.sessionUri)
        assertEquals(false, s.image.isUploaded)
        val p = a.listSpecies(limit = 100)
        assertEquals(510.5, p.data.single().defaultDensityKgM3)
        assertEquals("c1", p.nextCursor)
        assertEquals("jas", a.listVolumeRules().single().id)
        assertEquals("Load 7", a.getGroup("grp_1").name)
        val m = a.getDetectorModel()
        assertEquals(640, m.inputWidth)
        assertTrue(t.requests[2].url.endsWith("/species?limit=100"))
        assertEquals("https://api.example/v1/models/detector?platform=android", t.requests.last().url)
    }

    @Test
    fun submitSendsEndedAtAndIsIdempotentByKey() {
        val t = ScriptedTransport.of(json(200, SCAN_JSON))
        api(t).submitScan("scn_1", 1_795_000_000_123L, "k-submit")
        val r = t.requests.single()
        assertEquals("https://api.example/v1/scans/scn_1/submit", r.url)
        assertEquals("""{"ended_at":"2026-11-18T11:06:40.123Z"}""", String(r.body!!))
        assertEquals("k-submit", r.headers["Idempotency-Key"])
    }

    @Test
    fun aReplacementSessionIsRequestedFromTheImageAndMayBeNull() {
        val img = """{"id":"img_1","object":"image","client_id":"x","subject":"group","scan_id":"scn_1","status":"%s","sha256":"ab","content_length":3,"group_id":"grp_1"}"""
        val t = ScriptedTransport.of(
            json(200, """{"object":"upload_session","image":${img.format("pending_upload")},"upload":{"session_uri":"http://127.0.0.1/v1/_local_uploads/s2","expires_at":"2026-11-23T00:00:00Z"}}"""),
            json(200, """{"object":"upload_session","image":${img.format("uploaded")},"upload":null}"""),
        )
        val a = api(t)
        val s = a.createImageSession("img_1", "k:g2")
        assertEquals("POST", t.requests[0].method)
        assertEquals("https://api.example/v1/images/img_1/session", t.requests[0].url)
        assertEquals("k:g2", t.requests[0].headers["Idempotency-Key"])
        assertEquals("http://127.0.0.1/v1/_local_uploads/s2", s.sessionUri)
        val done = a.createImageSession("img_1", "k:g3")
        assertNull(done.sessionUri)
        assertTrue(done.image.isUploaded)
    }

    @Test
    fun aScanCanBeFoundByClientIdAndItemResultsCarryCreated() {
        val t = ScriptedTransport.of(
            json(200, """{"object":"list","data":[$SCAN_JSON],"has_more":false,"next_cursor":null}"""),
            json(200, """{"object":"list","data":[],"has_more":false,"next_cursor":null}"""),
            json(200, """{"object":"list","data":[{"id":"itm_1","client_id":"i1","created":true},{"id":"itm_2","client_id":"i2","created":false}],"has_more":false,"next_cursor":null}"""),
        )
        val a = api(t)
        assertEquals("scn_9a2Lk", a.findScanByClientId("c1")!!.id)
        assertTrue(t.requests[0].url.endsWith("/scans?client_id=c1&limit=1"))
        assertNull(a.findScanByClientId("nope"))
        val items = a.addScanItems("scn_1", ScanItemsRequest(ScanItemBodyFixture.items(2)), "k").items
        assertEquals(listOf(true, false), items.map { it.created })
    }

    @Test
    fun aRequestTimeoutIsRetried() {
        val t = ScriptedTransport.of(error(408, "request_timeout"), json(200, SCAN_JSON))
        api(t).getScan("scn_1")
        assertEquals(2, t.requests.size)
    }

    @Test
    fun parseRetryAfterForms() {
        assertEquals(1500L, parseRetryAfter("1.5", 0))
        assertNull(parseRetryAfter("soon", 0))
        assertNull(parseRetryAfter(null, 0))
        assertEquals(0L, parseRetryAfter("Thu, 01 Jan 1970 00:00:00 GMT", 5000))
    }
}
