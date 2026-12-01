// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The additive `sync.*` keys: round trip, defaults, and tolerance of manifests that lack them. */
class SyncManifestExtensionTest {
    @Test
    fun theExtensionKeysRoundTripThroughTheCodec() {
        val w = SyncWorld()
        try {
            val j = w.journal()
            val id = w.qrScaleScan(j, items = 1, withImages = false)
            val failure = SyncFailure("permanent", "items", 422, "assignment_required", "give the group a spec", "req_9", 1_795_000_000_500L)
            j.updateSync(id) {
                it.copy(
                    nextAttemptAtMillis = 1_795_000_060_000L, itemServerIds = mapOf("a" to "itm_1", "b" to "itm_2"), observationsPosted = 600, consecutiveFailures = 2, nextPollAtMillis = 1_795_000_090_000L,
                    pollAttempts = 3, serverStatus = "processing", keyEpoch = 1, failure = failure,
                )
            }
            val reopened = w.journal().manifest(id).sync
            assertEquals(1_795_000_060_000L, reopened.nextAttemptAtMillis)
            assertEquals(mapOf("a" to "itm_1", "b" to "itm_2"), reopened.itemServerIds)
            assertEquals(600, reopened.observationsPosted)
            assertEquals(2, reopened.consecutiveFailures)
            assertEquals(1_795_000_090_000L, reopened.nextPollAtMillis)
            assertEquals(3, reopened.pollAttempts)
            assertEquals("processing", reopened.serverStatus)
            assertEquals(1, reopened.keyEpoch)
            assertEquals(failure, reopened.failure)
        } finally { w.cleanup() }
    }

    @Test
    fun aManifestWithoutTheKeysReadsWithDefaults() {
        val w = SyncWorld()
        try {
            val j = w.journal()
            val id = w.qrScaleScan(j, items = 1, withImages = false)
            val s = w.journal().manifest(id).sync
            assertNull(s.nextAttemptAtMillis)
            assertNull(s.failure)
            assertEquals(emptyMap(), s.itemServerIds)
            assertEquals(0, s.keyEpoch)
        } finally { w.cleanup() }
    }
}
