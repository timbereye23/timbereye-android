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

import com.timbereye.sync.SyncFailure
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The founder's three (24 November 2026), on Android: no logs without a species and a length, the way out, one product. */
class SpecAndProductTest {
    private val worlds = ArrayList<FrontWorld>()

    private fun world(): FrontWorld = FrontWorld().also { worlds += it }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    @Test
    fun aPassThatMakesLogsNeedsASpeciesAndALength() {
        val w = world()
        val g = w.engine.group("MSKU1", "MSKU1", GroupKind.Container)
        for (mode in listOf(ScanMode.QrScale, ScanMode.QrCount)) {
            val e = assertFailsWith<SpecRequired> { g.begin(w.Pass(g, mode)) }
            assertEquals(mode, e.mode)
        }
        assertNull(g.activeMode)
        assertFalse(ScanMode.PhotoCount.makesLogs)
        g.spec = LogSpec(5.8, "PIRA")
        w.pass(g, ScanMode.QrCount)
        assertEquals(ScanMode.QrCount, g.activeMode)
    }

    @Test
    fun logsRefusedForWantOfASpeciesAndLengthGetThemAndAreTriedAgain() {
        val w = world()
        w.configure()
        val g = w.engine.group("MSKU2", "MSKU2", GroupKind.Container)
        val pass = w.passWithoutSpec(g)
        pass.measure("T1")
        pass.measure("T2")
        pass.end()
        val scan = pass.scanId ?: w.journal.scans().first().clientId
        // As the founder's dev server refused them, before the stable code existed.
        w.journal.updateSync(scan) {
            it.copy(failure = SyncFailure("permanent", "batch", 400, "parameter_invalid", "An item needs a species and a length, or a group spec that has them.", null, w.clock.now))
        }
        g.reload()
        assertEquals(SaveStatus.NeedsAttention(TimbereyeProblem.LogsNeedSpec), g.sync)
        assertEquals(2, g.logsNeedingSpec)
        assertEquals("These logs need a species and a length before they can upload. Nothing is lost.", TimbereyeProblem.LogsNeedSpec.message)
        val diameters = g.logs.map { it.diameterShortM }

        kotlinx.coroutines.runBlocking { g.setSpeciesAndLength("PIRA", 5.8) }
        assertEquals(0, g.logsNeedingSpec)
        assertTrue(scan in w.retried, "the refused upload is tried again")
        val m = w.journal.manifest(scan)
        assertNull(m.sync.failure)
        assertEquals(1, m.sync.keyEpoch, "new idempotency keys: the request now carries the values")
        assertTrue(m.items.all { it.attributes.species == "PIRA" && it.attributes.lengthM == 5.8 })
        assertEquals(diameters, g.logs.map { it.diameterShortM }, "nothing measured again")
        assertEquals(2, g.logs.size)
        assertEquals(LogSpec(5.8, "PIRA"), g.spec, "and the group's spec for the logs scanned next")
        assertTrue(isSpecRefusal("spec_required", "anything"))
    }

    @Test
    fun theProductChosenOnThePhoneIsTheGroupsAndGoesToTheServer() {
        val w = world()
        val g = w.engine.group("T-1", "T-1", GroupKind.TruckLoad)
        assertNull(g.product)
        g.setProduct(GroupProduct.Lumber)
        assertEquals(GroupProduct.Lumber, g.product)
        assertEquals(GroupProduct.Logs, GroupProduct.fromApi("sawlog"))
        assertNull(GroupProduct.fromApi("boards"))
        // Kept across a relaunch.
        val again = w.relaunch().also { worlds += it }
        assertEquals(GroupProduct.Lumber, again.engine.group("T-1", "T-1", GroupKind.TruckLoad).product)
    }
}
