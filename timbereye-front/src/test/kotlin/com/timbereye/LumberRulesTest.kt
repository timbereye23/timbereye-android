// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The lumber rules port against the one shared vector file the server's canonical rules generate (as the Swift tests). */
class LumberRulesTest {
    private val root: Map<*, *> by lazy { Json.parse(File(System.getProperty("timbereye.lumberVectors")).readText()) as Map<*, *> }

    private fun rat(any: Any?): LumberRat? = when (any) {
        is String -> LumberRat.parse(any)
        is Number -> LumberRat.parse(any.toString())
        else -> null
    }

    private fun int(any: Any?): Int? = (any as? Number)?.toInt()

    private fun policies(p: Map<*, *>): LumberRules.Policies {
        val smRound = LumberRules.SMRound.of(p["sm_round"]?.toString() ?: "floor_half")!!
        return LumberRules.Policies(
            LumberRules.WidthStep.of(p["width_step"]?.toString() ?: "0.5")!!,
            smRound,
            LumberRules.Tie.of(p["sm_tie"]?.toString() ?: "alternate_in_tally_order")!!,
            (p["under_four_quarter_as_four"] as? Boolean) ?: true,
            LumberRules.BFPlaces.of(p["bf_places"]?.toString() ?: "0")!!,
        )
    }

    private fun lines(v: Map<*, *>): List<LumberRules.Line> = (v["lines"] as List<*>).map {
        it as Map<*, *>
        LumberRules.Line(int(it["count"]) ?: 1, rat(it["width_in"]), rat(it["length_ft"]) ?: LumberRat.ZERO, rat(it["surface_measure"]))
    }

    private fun check(id: String, r: LumberRules.BundleResult, e: Map<*, *>) {
        assertEquals(int(e["pieces"]), r.pieces, id)
        assertEquals(e["board_feet_exact"], r.boardFeet.exact.exactString, "$id board_feet_exact")
        assertEquals(e["board_feet"], r.boardFeet.reported.fixed(r.boardFeet.places), "$id board_feet")
        assertEquals(int(e["board_feet_places"]), r.boardFeet.places, "$id board_feet_places")
        assertEquals(e["mbf"], r.mbf.reported.fixed(3), "$id mbf")
        assertEquals(e["m3"], r.m3.reported.fixed(3), "$id m3")
        assertEquals(int(e["ties"]), r.ties, "$id ties")
        assertEquals(e["surface_measure"], r.surfaceMeasure?.exactString, "$id surface_measure")
        (e["lineal_feet"] as? String)?.let { assertEquals(it, r.linealFeet?.exactString, "$id lineal_feet") }
        val el = e["lines"] as List<*>
        assertEquals(el.size, r.lines.size, "$id lines")
        for ((a, b) in r.lines.zip(el)) {
            b as Map<*, *>
            assertEquals(int(b["count"]), a.count, "$id line count")
            assertEquals(b["tally_width_in"], a.tallyWidthIn?.exactString, "$id tally width")
            assertEquals(b["tally_length_ft"], a.tallyLengthFt.exactString, "$id tally length")
            assertEquals(b["surface_measure"], a.surfaceMeasure?.exactString, "$id line SM")
            assertEquals(b["board_feet"], a.boardFeet.exactString, "$id line BF")
            assertEquals(b["tie"], a.tie, "$id tie")
        }
        val rows = e["by_length"] as List<*>
        assertEquals(rows.size, r.byLength.size, "$id by_length")
        for ((a, b) in r.byLength.zip(rows)) {
            b as Map<*, *>
            assertEquals(b["length_ft"], a.lengthFt.exactString, id)
            assertEquals(int(b["pieces"]), a.pieces, id)
            assertEquals(b["surface_measure"], a.surfaceMeasure?.exactString, id)
            assertEquals(b["board_feet"], a.boardFeet.exactString, id)
        }
    }

    @Test
    fun everySurfaceMeasureVector() {
        val all = root["vectors"] as List<*>
        assertTrue(all.size >= 30)
        for (v in all) {
            v as Map<*, *>
            val id = v["id"].toString()
            val r = LumberRules.surfaceMeasure(lines(v), rat(v["thickness_quarters"])!!, policies(v["policies"] as Map<*, *>))
            check(id, r, v["expected"] as Map<*, *>)
        }
    }

    @Test
    fun everyMethodVector() {
        val all = root["method_vectors"] as List<*>
        assertTrue(all.size >= 26)
        for (v in all) {
            v as Map<*, *>
            val id = v["id"].toString()
            val method = assertNotNull(LumberRules.Method.of(v["method"].toString()), id)
            val q = rat(v["thickness_quarters"])!!
            val r = if (method == LumberRules.Method.NOMINAL_PIECE_TALLY) {
                LumberRules.nominalPieces((v["lines"] as List<*>).map {
                    it as Map<*, *>
                    LumberRules.NominalLine(int(it["count"]) ?: 1, rat(it["thickness_in"]) ?: (q / LumberRat.of(4)), rat(it["width_in"])!!, rat(it["length_ft"])!!)
                })
            } else {
                method.surfaceMeasurePolicies?.let { assertEquals(policies(v["policies"] as Map<*, *>), it, "$id policies") }
                method.compute(lines(v), q)
            }
            check(id, r, v["expected"] as Map<*, *>)
        }
    }

    @Test
    fun theResearchWorkedExamplesAndACorrectionThatFlipsLaterTies() {
        val ties = listOf("9" to "14", "6" to "11", "7" to "6", "9" to "10", "10.25" to "12", "5" to "13", "13" to "12", "9" to "14")
        val lines = ties.map { LumberRules.Line(1, LumberRat.parse(it.first), LumberRat.parse(it.second)!!) }
        val nhla = LumberRules.Method.NHLA_BOARD_MEASURE
        val before = nhla.compute(lines, LumberRat.of(5))
        assertEquals(listOf("11", "5", "4", "7", "10", "5", "13", "11"), before.lines.map { it.surfaceMeasure!!.exactString })
        assertEquals("82.50", before.boardFeet.reported.fixed(before.boardFeet.places))
        val after = nhla.compute(lines.mapIndexed { i, l -> if (i == 1) l.copy(widthIn = LumberRat.parse("6.5")) else l }, LumberRat.of(5))
        assertEquals(listOf("11", "6", "3", "8", "10", "5", "13", "10"), after.lines.map { it.surfaceMeasure!!.exactString })
        // The mill rule under-tallies the real 6/4 bundle: 538.5 BF against 546.
        val real = listOf(5 to 4, 6 to 15, 7 to 4, 8 to 9, 9 to 3, 10 to 4, 11 to 1, 12 to 1, 13 to 1).map { LumberRules.Line(it.second, LumberRat.of(it.first.toLong()), LumberRat.of(14)) }
        assertEquals("546", nhla.compute(real, LumberRat.of(6)).boardFeet.exact.exactString)
        assertEquals("538.5", LumberRules.Method.MILL_HALF_FOOT_DOWN.compute(real, LumberRat.of(6)).boardFeet.exact.exactString)
    }

    @Test
    fun everyNominalAndListVector() {
        for (v in root["nominal_vectors"] as List<*>) {
            v as Map<*, *>
            val r = LumberRules.nominalPieces(listOf(LumberRules.NominalLine(int(v["count"])!!, rat(v["thickness_in"])!!, rat(v["width_in"])!!, rat(v["length_ft"])!!)))
            val e = v["expected"] as Map<*, *>
            assertEquals(e["board_feet_exact"], r.boardFeet.exact.exactString, v["id"].toString())
            assertEquals(e["board_feet"], r.boardFeet.reported.fixed(0), v["id"].toString())
            assertEquals(e["m3"], r.m3.reported.fixed(3), v["id"].toString())
        }
        for (v in root["list_vectors"] as List<*>) {
            v as Map<*, *>
            val bundles = (v["bundles"] as List<*>).map { it as Map<*, *>; rat(it["board_feet_exact"])!! to rat(it["board_feet"])!! }
            val (bf, mbf, m3) = LumberRules.listTotals(bundles, v["convention"] == "exact")
            val e = v["expected"] as Map<*, *>
            assertEquals(rat(e["board_feet"])!!.exactString, bf.exactString, v["id"].toString())
            assertEquals(e["mbf"], mbf.fixed(3), v["id"].toString())
            assertEquals(e["m3"], m3.fixed(3), v["id"].toString())
        }
    }
}
