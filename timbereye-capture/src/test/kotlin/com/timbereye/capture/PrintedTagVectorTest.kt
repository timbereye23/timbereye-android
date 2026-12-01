// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Payloads made by tag printing (the Timbereye tag printing specification): an upper-case UUID whose last five characters
 * are the printed short id. The same vectors are asserted in the server's and the Swift
 * PrintedTagVectorTests. No SDK code path changes: printed tags are counted and reconciled as opaque strings.
 */
class PrintedTagVectorTest {
    private val printed = listOf(
        "7F3C9A12-5B0E-4D21-9C44-1A2B3C4A0001",
        "0B6D51E7-28C4-4F9A-B1D3-6E5F708A0002",
        "00000000-0000-4000-8000-0000000TEST0",
    )
    private val legacy = "90F32646-A377-46B6-832F-1BA16CEA4C1B"

    @Test
    fun tagSideConstantsAreUnchanged() {
        assertEquals(6.2, QRTagScale.LEGACY_TAG_SIDE_CM)
        assertEquals(0.1, QRTagScale.LEGACY_GENEROUS_CM)
    }

    @Test
    fun printedPayloadsCountOnceEach() {
        val session = QRCountSession()
        assertEquals(printed + legacy, session.observe(printed + listOf(printed[0], legacy)))
        for (p in printed + legacy) assertTrue(session.accept(p))
        assertFalse(session.accept(printed[0]))
        assertEquals(printed + legacy, session.counted)
    }

    @Test
    fun printedPayloadsReconcileAgainstAGroup() {
        val group = listOf(QRCountReconciler.GroupItem("i1", printed[0]), QRCountReconciler.GroupItem("i2", legacy))
        val r = QRCountReconciler.reconcile(listOf(printed[1], printed[0]), group, QRCountIntent.ADD)
        assertEquals(listOf(printed[0]), r.matchedTags)
        assertEquals(listOf(printed[1]), r.unknownTags)
        assertEquals(listOf(legacy), r.missingTags)
        assertEquals(listOf(printed[1]), r.itemsToCreate)
        assertEquals("A0001", printed[0].takeLast(5))
    }
}
