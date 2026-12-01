// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.json

import kotlin.test.Test
import kotlin.test.assertEquals

class JsonTest {
    @Test
    fun compactIsSortedAndOmitsNullsButKeepsExplicitNull() {
        val tree = mapOf("b" to 1L, "a" to listOf(1.5, 2.0), "c" to null, "d" to Json.Null, "e" to mapOf("z" to "x\n", "y" to true))
        assertEquals("""{"a":[1.5,2.0],"b":1,"d":null,"e":{"y":true,"z":"x\n"}}""", Json.writeCompact(tree))
    }

    @Test
    fun roundTrips() {
        val text = """{"a":[1,2.5,"s",null,true],"b":{"c":-3}}"""
        assertEquals(Json.parse(text), Json.parse(Json.writeCompact(Json.parse(text))))
    }

    @Test
    fun isoDatesRoundTrip() {
        val t = 1_795_000_000_123L
        assertEquals(t, IsoDates.parse(IsoDates.format(t)))
        assertEquals("2026-11-22T07:08:09.123Z", IsoDates.format(IsoDates.parse("2026-11-22T07:08:09.123Z")!!))
    }
}
