// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.

// The server refines an uploaded log within a minute or two (its dispatcher runs every minute). The phone asks for
// final values every 30 s for the first 10 minutes after a scan's upload, so the outline appears on the Log page and
// the badge turns Final within about 30 s of the server's answer; after that it backs off, doubling to 30 minutes.

package com.timbereye

import kotlin.test.Test
import kotlin.test.assertEquals

class FinalsCadenceTest {
    private val uploaded = 1_800_000_000_000L

    @Test
    fun asksEvery30SecondsForTenMinutesAfterTheUpload() {
        var delay: Long? = null
        var at = uploaded
        while (at < uploaded + 570_000L) {
            delay = FinalsCheck.nextDelayMillis(delay, uploaded, at)
            assertEquals(30_000L, delay, "at ${at - uploaded} ms")
            at += 30_000L
        }
    }

    @Test
    fun thenBacksOffDoublingToThirtyMinutes() {
        val later = uploaded + FinalsCheck.STEADY_WINDOW_MILLIS
        var delay: Long? = 30_000L
        val seen = mutableListOf<Long>()
        repeat(8) {
            delay = FinalsCheck.nextDelayMillis(delay, uploaded, later)
            seen += delay!!
        }
        assertEquals(listOf(60_000L, 120_000L, 240_000L, 480_000L, 960_000L, 1_800_000L, 1_800_000L, 1_800_000L), seen)
    }

    @Test
    fun withoutAnUploadTimeTheBackoffIsAsBefore() {
        assertEquals(30_000L, FinalsCheck.nextDelayMillis(null, null, uploaded))
        assertEquals(60_000L, FinalsCheck.nextDelayMillis(30_000L, null, uploaded))
        assertEquals(1_800_000L, FinalsCheck.nextDelayMillis(1_800_000L, null, uploaded))
    }
}
