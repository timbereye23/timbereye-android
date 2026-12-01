// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** One pairing link for both Capture apps (README, "Pairing link"), and the older forms of each. */
class PairingLinkTest {
    private val token = "te_test_ct_k1a2_exampleXYZ"

    private fun ok(s: String): Pairing = assertIs<PairingParser.Result.Ok>(PairingParser.parse(s)).pairing

    @Test
    fun theCanonicalLinkPairs() {
        val p = ok("timbereye-capture://pair?token=$token&group_id=grp_7QxV3m&base_url=http%3A%2F%2F192.168.1.20%3A8080%2Fv1&spec=write")
        assertEquals(Pairing(token, "grp_7QxV3m", SpecPermission.WRITE, "http://192.168.1.20:8080/v1"), p)
        // base_url is optional: the app's default server.
        assertNull(ok("timbereye-capture://pair?token=$token&group_id=grp_7QxV3m").apiBaseUrl)
    }

    @Test
    fun theIphoneFormPairsAndroidToo() {
        // the Swift SDK, PairingPayload: `base_url` and `group`.
        val p = ok("timbereye-capture://pair?base_url=http%3A%2F%2F192.168.1.20%3A8080%2Fv1&token=$token&group=grp_7Qx&spec=write")
        assertEquals(Pairing(token, "grp_7Qx", SpecPermission.WRITE, "http://192.168.1.20:8080/v1"), p)
        val json = ok("""{"base_url": "https://api.example/v1/", "token": "$token", "group": "grp_J", "spec": "read"}""")
        assertEquals(Pairing(token, "grp_J", SpecPermission.READ, "https://api.example/v1"), json)
    }

    @Test
    fun androidsEarlierFormStillPairsAndBaseUrlWinsWhenBothAreSent() {
        assertEquals("https://a.example/v1", ok("timbereye-capture://pair?token=$token&group_id=grp_A&api_base_url=https%3A%2F%2Fa.example%2Fv1").apiBaseUrl)
        // The docs' link carried both names; they are equal there, and base_url is the canonical one.
        assertEquals("https://b.example/v1", ok("timbereye-capture://pair?token=$token&api_base_url=https%3A%2F%2Fa.example%2Fv1&base_url=https%3A%2F%2Fb.example%2Fv1").apiBaseUrl)
        assertEquals(Pairing(token, "grp_A"), ok("""{"timbereye_pairing": 1, "token": "$token", "group_id": "grp_A"}"""))
    }

    @Test
    fun badLinksAreRefused() {
        assertIs<PairingParser.Result.Invalid>(PairingParser.parse("timbereye-capture://pair?token=$token&base_url=ftp%3A%2F%2Fx"))
        assertIs<PairingParser.Result.Invalid>(PairingParser.parse("timbereye-capture://pair?token=te_test_sk_abc_123&group_id=grp_A"))
        assertIs<PairingParser.Result.Invalid>(PairingParser.parse("timbereye-capture://pair?token=$token&group=MSKU1"))
    }
}
