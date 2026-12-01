// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.device.BoardEndBox
import com.timbereye.device.BoardEndCount
import com.timbereye.device.BoardEndCountLogic
import com.timbereye.device.BoardEndProposal
import com.timbereye.device.BoardEndRegion
import com.timbereye.device.NoBoardEndCounter
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The count step's arithmetic, as the iPhone's `BoardEndProposalTests`: a proposal's dots follow the region without a
 * model run, the operator's corrections survive a moved region, the fallback and the density rule are said, Confirm waits
 * on the untouched fallback, and nothing is ever a made-up zero.
 */
class LumberCountTest {
    /** Five board ends in a row at y 0.5 (x 0.1 … 0.9), boxes 0.08 wide; region around the middle three. */
    private fun proposal(trusted: Boolean = true, boxPx: Double = 0.08): BoardEndProposal {
        val xs = listOf(0.1, 0.3, 0.5, 0.7, 0.9)
        return BoardEndProposal(
            xs.mapIndexed { i, x -> BoardEndProposal.Candidate(NormalizedPoint(x, 0.5), NormalizedRect(x - boxPx / 2, 0.5 - boxPx / 2, boxPx, boxPx), 0.9, i == 2) },
            if (trusted) NormalizedRect(0.2, 0.2, 0.6, 0.6) else NormalizedRect(0.0, 0.0, 1.0, 1.0),
            trusted, 2048, 1536, 6, "timbereye-board-end-counter@0.9.0",
        )
    }

    private fun pt(x: Double, y: Double) = NormalizedPoint(x, y)

    @Test
    fun theDotsAreTheBoardEndsInsideTheRegionAndFollowItWithoutAModelRun() {
        var c = LumberCount.of(proposal(), "p")
        assertEquals(LumberCountMethod.Model, c.method)
        assertEquals(3, c.pieces)
        assertEquals(3, c.proposedPieces)
        assertEquals("timbereye-board-end-counter@0.9.0", c.model)
        assertEquals(1, c.proposal!!.strapMerges(c.region!!))
        c = c.withRegion(NormalizedRect(0.0, 0.0, 0.6, 1.0))
        assertEquals(listOf(0.1, 0.3, 0.5), c.dots.map { it.x })
        assertEquals(3, c.proposedPieces, "the model's own count does not change when the operator moves the box")
        assertFalse(c.regionIsFallback)
    }

    @Test
    fun tapsRemoveAddAndRestoreAndSurviveAMovedRegion() {
        var c = LumberCount.of(proposal(), "p")
        c = c.tapped(pt(0.3, 0.5), 1, null) // counted → removed
        assertEquals(2, c.pieces)
        c = c.tapped(pt(0.5, 0.3), null, null) // a board end the model missed
        assertEquals(3, c.pieces)
        c = c.tapped(pt(0.9, 0.5), 4, null) // outside the box: counted as an added dot
        assertEquals(4, c.pieces)
        c = c.withRegion(NormalizedRect(0.0, 0.0, 1.0, 1.0))
        assertEquals(6, c.pieces)
        c = c.tapped(pt(0.3, 0.5), 1, null) // removed → counted again
        assertEquals(7, c.pieces)
        c = c.tapped(pt(0.5, 0.3), null, 0) // an added dot → gone
        assertEquals(6, c.pieces)
    }

    @Test
    fun confirmIsClearedByAnyChange() {
        var c = LumberCount.of(proposal(), "p").copy(confirmed = true)
        c = c.tapped(pt(0.5, 0.5), 2, null)
        assertNull(c.confirmed)
        c = c.copy(confirmed = true).withRegion(NormalizedRect(0.0, 0.0, 1.0, 1.0))
        assertNull(c.confirmed)
    }

    @Test
    fun theFallbackRegionIsSaidUntilTheOperatorMovesIt() {
        var c = LumberCount.of(proposal(trusted = false), "p")
        assertTrue(c.regionIsFallback)
        assertEquals(5, c.pieces)
        c = c.withRegion(NormalizedRect(0.2, 0.2, 0.6, 0.6))
        assertFalse(c.regionIsFallback)
        assertEquals(3, c.pieces)
    }

    @Test
    fun confirmWaitsOnTheFallbackBoxUntilTheOperatorMovesItOrTapsABoard() {
        val fallback = LumberCount.of(proposal(trusted = false), "p")
        assertFalse(fallback.canConfirm, "the whole-photo count is not offered for confirming")
        assertTrue(fallback.withRegion(NormalizedRect(0.2, 0.2, 0.6, 0.6)).canConfirm)
        assertTrue(fallback.tapped(pt(0.5, 0.3), null, null).canConfirm)
        assertTrue(fallback.tapped(pt(0.3, 0.5), 1, null).canConfirm)
        assertTrue(LumberCount.of(proposal(), "p").canConfirm, "a trusted box: confirm at once")
        assertTrue(LumberCount(LumberCountMethod.Taps, dots = listOf(pt(0.5, 0.5))).canConfirm, "tapping is never blocked")
        assertTrue(LumberCount(LumberCountMethod.Label, labelPieces = 40).canConfirm, "the label is never blocked")
        assertFalse(LumberCount(LumberCountMethod.Taps).canConfirm, "nothing counted: nothing to confirm")
    }

    @Test
    fun theDensityRuleIs30PxAtTheWorkingScale() {
        // 0.01 of 2048 x 1536: short side 15 px → dense. 0.08: 123 px → not.
        assertTrue(LumberCount.of(proposal(boxPx = 0.01), null).denseBoards)
        assertFalse(LumberCount.of(proposal(), null).denseBoards)
    }

    @Test
    fun tapsAreUnchangedByARegion() {
        val taps = LumberCount(LumberCountMethod.Taps, dots = listOf(pt(0.1, 0.2)))
        assertEquals(1, taps.withRegion(NormalizedRect(0.5, 0.5, 0.1, 0.1)).pieces, "the region only filters a model's proposal")
        assertNull(taps.proposedPieces)
    }

    @Test
    fun noModelMeansNoProposalNeverAZero() {
        assertNull(NoBoardEndCounter.propose(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun aCountBecomesAProposal() {
        val boxes = (0 until 4).map { i -> BoardEndBox(100.0 + i * 50, 100.0, 140.0 + i * 50, 130.0, 0.9) }
        val r = BoardEndCountLogic.count(boxes, 2048, 1536, region = BoardEndCountLogic.RegionChoice.Given(BoardEndRegion(0.0, 0.0, 230.0, 200.0)), gray = null)
        val p = BoardEndProposal.of(BoardEndCount(2048, 1536, r, 4), "m@1")
        assertEquals(4, p.candidates.size)
        assertEquals(3, p.proposedCount)
        assertTrue(abs(p.candidates[0].centre.x - 120.0 / 2048) < 1e-12)
        assertTrue(abs(p.region.width - 230.0 / 2048) < 1e-12)
        assertTrue(p.regionTrusted)
    }

    @Test
    fun dotsAreInReadingOrder() {
        val d = LumberCount.readingOrder(listOf(pt(0.5, 0.49), pt(0.2, 0.2), pt(0.1, 0.48), pt(0.9, 0.19)))
        assertEquals(listOf(pt(0.2, 0.2), pt(0.9, 0.19), pt(0.1, 0.48), pt(0.5, 0.49)), d)
    }
}
