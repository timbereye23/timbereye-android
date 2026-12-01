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

import com.timbereye.sync.ScanState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The founder's rule (24 November 2026), on Android: "Count QR tags" refused because some tags are new to the server
 * and the group has no diameter class (422 `assignment_required`); the worker chooses one, the count uploads, every tag
 * once, nothing lost. As the iPhone's DiameterClassTests.
 */
class DiameterClassTest {
    private val worlds = ArrayList<FrontWorld>()

    private fun world(): FrontWorld = FrontWorld().also { worlds += it }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    @Test
    fun aCountRefusedForWantOfADiameterClassUploadsEveryTagOnceWhenOneIsChosen() {
        val w = world()
        w.configure()
        w.api.tagsAreNew = true
        val g = w.engine.group("MSKU20", "MSKU20", GroupKind.Container)
        val pass = w.pass(g, ScanMode.QrCount)
        pass.tags("TE-1", "TE-2", "TE-3")
        g.endPass()
        w.syncNow()
        g.reload()
        assertEquals(SaveStatus.NeedsAttention(TimbereyeProblem.TagsNeedDiameterClass), g.sync)
        assertNull(g.diameterClassM)
        assertEquals("New tags need a diameter class", TimbereyeProblem.TagsNeedDiameterClass.title)
        for (word in listOf("item", "spec", "payload", "422", "assignment")) {
            assertTrue(word !in TimbereyeProblem.TagsNeedDiameterClass.message.lowercase(), word)
        }
        assertTrue(w.api.counted.isEmpty())

        kotlinx.coroutines.runBlocking { g.setDiameterClass(0.30) }
        val groupId = g.id!!
        assertEquals(0.30, w.api.groups[groupId]!!.defaults["diameter_class_m"], "the group's class on the server")
        assertEquals("PIRA", w.api.groups[groupId]!!.defaults["species"], "with the species and length")
        val scan = w.journal.scans().first().clientId
        assertTrue(scan in w.retried, "the refused count is tried again")
        assertEquals(1, w.journal.manifest(scan).sync.keyEpoch, "under new idempotency keys")
        w.syncNow()
        g.reload()
        assertTrue(w.journal.scans().all { it.state == ScanState.SYNCED || it.state == ScanState.REFINED }, "${w.journal.scans().map { it.state }}")
        assertNull(g.problem)
        assertEquals(0.30, g.diameterClassM)
        assertEquals(mapOf("TE-1" to 1, "TE-2" to 1, "TE-3" to 1), w.api.counted.toMap(), "every tag once, none lost")
    }

    @Test
    fun aChoiceMadeWithoutSignalIsKeptAndGoesLater() {
        val w = world()
        w.configure()
        w.api.tagsAreNew = true
        val g = w.engine.group("MSKU21", "MSKU21", GroupKind.Container)
        w.pass(g, ScanMode.QrCount).tags("TE-7")
        g.endPass()
        w.syncNow()
        g.reload()
        w.api.online = false
        kotlinx.coroutines.runBlocking { g.setDiameterClass(0.24) }
        assertEquals(0.24, g.diameterClassM)
        assertEquals(SaveStatus.NeedsAttention(TimbereyeProblem.TagsNeedDiameterClass), g.sync, "still refused until the server has it")
        // Kept across a relaunch.
        val again = w.relaunch().also { worlds += it }
        assertEquals(0.24, again.engine.group("MSKU21", "MSKU21", GroupKind.Container).diameterClassM)
        w.api.online = true
        w.engine.service()
        w.syncNow()
        g.reload()
        assertEquals(mapOf("TE-7" to 1), w.api.counted.toMap())
        assertNull(g.problem)
    }

    @Test
    fun aKeyThatMayNotChangeTheSpecLeavesItToTheOffice() {
        val w = world()
        w.configure()
        w.api.tagsAreNew = true
        val g = w.engine.group("MSKU22", "MSKU22", GroupKind.Container)
        w.pass(g, ScanMode.QrCount).tags("TE-9")
        g.endPass()
        w.syncNow()
        w.api.specReadOnly = true
        kotlinx.coroutines.runBlocking { g.setDiameterClass(0.30) }
        g.reload()
        assertEquals(false, w.engine.rights.specWrite)
        assertEquals(SaveStatus.NeedsAttention(TimbereyeProblem.TagsNeedDiameterClass), g.sync)
        assertTrue(w.api.counted.isEmpty())
    }

    @Test
    fun refusalsAWorkerCannotFixAreSaidInPlainWords() {
        assertEquals(
            "A tagged log here is in another group. Ask your office to move it to this group, then try uploading again.",
            plainWords("item_move_not_allowed", "observations", "server words"),
        )
        assertEquals(
            "This phone may not add to this group. Ask your office to allow it, then try uploading again.",
            plainWords("group_not_allowed", "scan", "server words"),
        )
        // A group no longer in Timbereye has its own way out (NoRefusalTest), not a sentence.
        assertTrue(isGroupGone("resource_missing", "scan"))
        assertEquals("server words", plainWords("resource_missing", "image", "server words"))
        assertTrue(isDiameterClassRefusal("assignment_required"))
    }
}
