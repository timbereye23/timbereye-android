// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.sync.RetentionReport
import com.timbereye.sync.StopReason
import com.timbereye.sync.SyncPassResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PoliciesTest {
    private class FakeCodec : JpegCodec<String> {
        val calls = ArrayList<String>()
        var released = 0
        override fun encode(image: String, quality: Int): ByteArray { calls.add("encode $image q$quality"); return "jpeg($image)".toByteArray() }
        override fun decode(jpeg: ByteArray): String { calls.add("decode"); return "decoded(${String(jpeg)})" }
        override fun release(image: String) { released++ }
    }

    @Test
    fun uploadPolicyEncodesTwiceAtQualityZeroLikeTheIphone() {
        val codec = FakeCodec()
        val bytes = UploadJpegPolicy.IOS_PARITY_LOWEST_QUALITY_TWICE.encode(codec, "crop")
        assertEquals(listOf("encode crop q0", "decode", "encode decoded(jpeg(crop)) q0"), codec.calls)
        assertEquals("jpeg(decoded(jpeg(crop)))", String(bytes))
        assertEquals(1, codec.released, "the intermediate decode is released")
        assertEquals(1, UploadJpegPolicy.entries.size, "one named policy")
    }

    @Test
    fun storagePolicy() {
        val p = StoragePolicy()
        assertEquals(StorageState.FULL, p.state(10L shl 20))
        assertEquals(StorageState.LOW, p.state(100L shl 20))
        assertEquals(StorageState.OK, p.state(1L shl 30))
        assertTrue(p.canWrite(1L shl 30, 5L shl 20))
        assertFalse(p.canWrite(66L shl 20, 3L shl 20))
    }

    @Test
    fun resolutionPolicyForLowRamPhones() {
        val p = CaptureResolutionPolicy()
        assertEquals(BufferSize(1280, 960), p.choose(2L shl 30, false).analysis)
        assertEquals(BufferSize(1280, 960), p.choose(3L shl 30, false).analysis)
        assertEquals(BufferSize(1280, 960), p.choose(6L shl 30, true).analysis)
        assertEquals(BufferSize(1920, 1440), p.choose(4L shl 30, false).analysis)
        assertEquals(MemoryClass.STANDARD, p.choose(0, false).memoryClass, "unknown RAM is not treated as low")
    }

    private fun pass(stop: StopReason?, pending: Boolean, next: Long?) = SyncPassResult(emptyList(), stop, next, pending, RetentionReport())

    @Test
    fun syncWorkDecisions() {
        val now = 1_000_000L
        assertEquals(SyncWorkPolicy.Decision.Done, SyncWorkPolicy.decide(pass(null, false, null), now))
        assertEquals(SyncWorkPolicy.Decision.AuthRequired, SyncWorkPolicy.decide(pass(StopReason.AUTH_REQUIRED, true, null), now))
        assertEquals(SyncWorkPolicy.Decision.WaitForNetwork, SyncWorkPolicy.decide(pass(StopReason.OFFLINE, true, null), now))
        assertEquals(SyncWorkPolicy.Decision.Retry, SyncWorkPolicy.decide(pass(StopReason.NETWORK_ERROR, true, now), now))
        assertEquals(SyncWorkPolicy.Decision.Retry, SyncWorkPolicy.decide(pass(StopReason.RATE_LIMITED, true, now), now))
        assertEquals(SyncWorkPolicy.Decision.Retry, SyncWorkPolicy.decide(pass(StopReason.CANCELLED, true, now), now))
        // The engine's own schedule decides the delay, never sooner than 15 s.
        assertEquals(SyncWorkPolicy.Decision.RunAgainAfter(600_000), SyncWorkPolicy.decide(pass(null, true, now + 600_000), now))
        assertEquals(SyncWorkPolicy.Decision.RunAgainAfter(15_000), SyncWorkPolicy.decide(pass(null, true, now + 2_000), now))
        assertEquals(SyncWorkPolicy.Decision.RunAgainAfter(15_000), SyncWorkPolicy.decide(pass(null, true, now - 5_000), now))
        assertEquals(SyncWorkPolicy.Decision.RunAgainAfter(15_000), SyncWorkPolicy.decide(pass(null, true, null), now))
    }

    @Test
    fun expediteOnlyWhereItIsNotAForegroundService() {
        assertFalse(SyncWorkPolicy.shouldExpedite(24, true))
        assertFalse(SyncWorkPolicy.shouldExpedite(30, true))
        assertTrue(SyncWorkPolicy.shouldExpedite(31, true))
        assertFalse(SyncWorkPolicy.shouldExpedite(34, false))
    }

    @Test
    fun pairingPayloads() {
        val token = "te_test_ct_k1a2_s3cr3tXYZ"
        assertEquals(Pairing(token), (PairingParser.parse("  $token \n") as PairingParser.Result.Ok).pairing)
        val json = """{"timbereye_pairing": 1, "token": "$token", "group_id": "grp_7QxV3m", "spec": "write", "api_base_url": "http://10.0.2.2:8080/v1/"}"""
        val p = (PairingParser.parse(json) as PairingParser.Result.Ok).pairing
        assertEquals("grp_7QxV3m", p.groupId)
        assertEquals(SpecPermission.WRITE, p.spec)
        assertEquals("http://10.0.2.2:8080/v1", p.apiBaseUrl)
        assertTrue(p.isTestMode)
        assertFalse(p.toString().contains("s3cr3t"), "the secret is never printed")
        val link = (PairingParser.parse("timbereye-capture://pair?token=$token&group_id=grp_A1&spec=read") as PairingParser.Result.Ok).pairing
        assertEquals(SpecPermission.READ, link.spec)
        assertEquals("grp_A1", link.groupId)
        assertIs<PairingParser.Result.Invalid>(PairingParser.parse("sk_live_123"))
        assertIs<PairingParser.Result.Invalid>(PairingParser.parse("""{"timbereye_pairing": 2, "token": "$token"}"""))
        assertIs<PairingParser.Result.Invalid>(PairingParser.parse("""{"timbereye_pairing": 1, "token": "$token", "group_id": "x"}"""))
        assertIs<PairingParser.Result.Invalid>(PairingParser.parse("{nope"))
    }

    @Test
    fun locationPolicy() {
        val p = LocationPolicy()
        val now = 10_000_000L
        val fix = LocationPolicy.PlatformFix(4.36, 18.55, 12f, now - 5_000, "gps", false)
        val f = p.accept(fix, now)!!
        assertEquals(now - 5_000, f.capturedAtMillis, "the fix's own time")
        assertEquals(12.0, f.accuracyM)
        assertNull(p.accept(fix.copy(timeMillis = now - 10 * 60_000), now), "stale")
        assertNull(p.accept(fix.copy(lat = 0.0, lon = 0.0), now))
        assertNull(p.accept(null, now))
        val coarse = fix.copy(accuracyM = 500f, timeMillis = now - 1_000, provider = "network")
        assertEquals(fix, p.better(fix, coarse), "a slightly newer but far less accurate fix loses")
        assertEquals(coarse, p.better(fix.copy(timeMillis = now - 60_000), coarse))
    }
}
