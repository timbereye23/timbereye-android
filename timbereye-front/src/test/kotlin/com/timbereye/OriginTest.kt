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

import com.timbereye.capture.LocationFix
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Origin (the Timbereye origin specification): a load is tied to a tract once, on the phone or anywhere else; the phone pre-selects
 * the tract it stands in, else the last one used; nothing is required. Swift's `OriginTests` is the same.
 */
class OriginTest {
    private val worlds = ArrayList<FrontWorld>()

    private fun world(): FrontWorld = FrontWorld().also { worlds += it; it.configure() }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    private val tract14 = Tract("plc_T14", "Tract 14")

    @Test
    fun aTractChosenBeforeTheLoadIsOnTheServerGoesWithItsFirstOpen() {
        val w = world()
        val g = w.engine.group("T-55120", "T-55120", GroupKind.TruckLoad)
        assertNull(g.origin)
        g.setOrigin(tract14)
        assertEquals(tract14, g.origin, "shown at once, offline")
        val id = w.engine.openGroup(g.groupRef, 0, LogSpec())
        val open = w.api.requests.last { it.url.endsWith("/groups/open") }
        assertEquals("plc_T14", w.api.body(open)["origin_place_id"])
        assertEquals("plc_T14", w.api.groups[id]!!.originPlaceId)
        assertTrue(w.api.log().none { it.startsWith("PATCH") }, "the open carried it; nothing more to send")
    }

    @Test
    fun aTractChosenForALoadOnTheServerIsSentOnce() {
        val w = world()
        w.api.groups["grp_L1"] = FakeApi.Group("grp_L1", "truck_load", "T-1", null)
        val g = w.engine.group("grp_L1")
        g.setOrigin(tract14)
        assertEquals("plc_T14", w.api.groups["grp_L1"]!!.originPlaceId)
        assertEquals(1, w.api.log().count { it == "PATCH /groups/grp_L1" })
        g.setOrigin(tract14)
        assertEquals(1, w.api.log().count { it == "PATCH /groups/grp_L1" }, "the same tract again sends nothing")
    }

    @Test
    fun choicesPreselectWhereThePhoneIsElseTheLastTractUsed() {
        val w = world()
        w.api.tracts["plc_T14"] = "Tract 14"
        w.api.tracts["plc_T15"] = "Tract 15"
        w.api.tractHere = "plc_T15"
        val here = w.engine.tractChoices(LocationFix(0.005, 10.005, 6.0, 0L))!!
        assertEquals(listOf("Tract 14", "Tract 15"), here.tracts.map { it.name })
        assertEquals("plc_T15", here.preselected?.id, "where the phone is")

        w.api.groups["grp_L2"] = FakeApi.Group("grp_L2", "truck_load", "T-2", null)
        w.engine.group("grp_L2").setOrigin(tract14)
        w.api.online = false
        val offline = w.relaunch().also { worlds += it }.engine.tractChoices(null)!!
        assertNull(offline.suggested)
        assertEquals("plc_T14", offline.preselected?.id, "offline: the tract last used, from the list kept on the phone")
        assertEquals(2, offline.tracts.size)
    }

    @Test
    fun theServersTractIsShownWhenNoOneChoseOnThisPhone() {
        val w = world()
        w.api.groups["grp_L3"] = FakeApi.Group("grp_L3", "truck_load", "T-3", null).also { it.originPlaceId = "plc_T14"; it.originSource = "location" }
        w.api.tracts["plc_T14"] = "Tract 14"
        val g = w.engine.group("grp_L3")
        assertEquals(Tract("plc_T14", "Tract 14", fromLocation = true), g.origin)
    }
}
