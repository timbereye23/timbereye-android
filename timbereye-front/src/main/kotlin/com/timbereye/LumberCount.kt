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
import com.timbereye.device.BoardEndProposal

// The pieces counted on a lumber bundle's photo, as a cross-check for the tally (never the tally itself): the iPhone's
// `LumberCount`, the same rules. A board-end counter's proposal keeps every board end it found, so the
// count follows the box the operator moves without running the model again, and the operator's corrections survive a
// moved box. Values: every change returns a new count.

/** Where the count came from. */
public enum class LumberCountMethod(public val raw: String) {
    /** The worker tapped the board ends on the photo. */
    Taps("operator_taps"),

    /** Typed from the pack's label. */
    Label("operator_label"),

    /** Proposed by the board-end counter (a preview) and corrected by the worker. */
    Model("model"),
}

public data class LumberCount(
    val method: LumberCountMethod,
    /** Board ends on the photo, normalised to it, in reading order. For [LumberCountMethod.Model] they follow from the rest. */
    val dots: List<NormalizedPoint> = emptyList(),
    /** The label's piece count, when typed. */
    val labelPieces: Int? = null,
    /** Which photo the dots are on. */
    val photoClientId: String? = null,
    /** The model that proposed the dots. */
    val model: String? = null,
    /** What the model found on the photo (every board end, the proposed region). */
    val proposal: BoardEndProposal? = null,
    /** The counting area, normalised to the photo: the proposal's until the operator moves it. */
    val region: NormalizedRect? = null,
    /** Proposed board ends the operator removed (indices into `proposal.candidates`). */
    val removed: List<Int>? = null,
    /** Board ends the operator added. */
    val added: List<NormalizedPoint>? = null,
    /** The operator confirmed the count (Confirm N boards). A proposal is never recorded as confirmed without it. */
    val confirmed: Boolean? = null,
) {
    public val pieces: Int get() = if (method == LumberCountMethod.Label) labelPieces ?: 0 else dots.size

    /** The model's count in its own region (what it proposed before any correction). */
    public val proposedPieces: Int? get() = if (method == LumberCountMethod.Model) proposal?.proposedCount else null

    /** The region is the whole-photo fallback the operator has not moved yet (no bundle was found). */
    public val regionIsFallback: Boolean
        get() {
            val p = proposal ?: return false
            return method == LumberCountMethod.Model && !p.regionTrusted && region == p.region
        }

    /**
     * Whether the operator may confirm the count now. While a model's box is still the whole-photo fallback (no bundle
     * found) and no board has been tapped, the whole-photo count is known to be badly off: confirming waits until the box
     * is moved or resized, or a board is added or removed. Any other count may be confirmed once it has pieces.
     */
    public val canConfirm: Boolean
        get() {
            if (pieces <= 0) return false
            if (method != LumberCountMethod.Model) return true
            return !(regionIsFallback && removed == null && added == null)
        }

    /** The density rule fires for the boards counted now (wording only; never a reason to skip the check). */
    public val denseBoards: Boolean
        get() {
            val p = proposal ?: return false
            val r = region ?: return false
            return method == LumberCountMethod.Model && p.denseBoards(counted(p, r))
        }

    private fun counted(p: BoardEndProposal, r: NormalizedRect): List<Int> {
        val gone = removed.orEmpty().toSet()
        return p.inside(r).filter { it !in gone }
    }

    /** The dots again from the proposal, the region and the corrections. No model run. */
    public fun recounted(): LumberCount {
        val p = proposal ?: return this
        if (method != LumberCountMethod.Model) return this
        val r = region ?: p.region
        return copy(dots = readingOrder(counted(p, r).map { p.candidates[it].centre } + added.orEmpty()))
    }

    /** The operator moved the region: the count follows; corrections are kept; a confirmation is cleared. */
    public fun withRegion(r: NormalizedRect): LumberCount = copy(region = r, confirmed = null).recounted()

    /**
     * A tap on the photo. [candidate]: the proposed board end under the finger (any, counted or not); [addedIndex]: an
     * added dot under it. Counted → removed; removed or outside the region → counted again (outside: as an added dot); an
     * added dot → gone; nothing → a new dot.
     */
    public fun tapped(point: NormalizedPoint, candidate: Int?, addedIndex: Int?): LumberCount {
        val p = proposal ?: return this
        if (method != LumberCountMethod.Model) return this
        val r = region ?: p.region
        val gone = removed.orEmpty().toMutableSet()
        val extra = added.orEmpty().toMutableList()
        if (addedIndex != null && addedIndex in extra.indices) {
            extra.removeAt(addedIndex)
        } else if (candidate != null && candidate in p.candidates.indices) {
            if (candidate in gone) {
                gone.remove(candidate)
                if (!p.isInside(candidate, r)) extra += p.candidates[candidate].centre
            } else if (p.isInside(candidate, r)) {
                gone += candidate
            } else {
                extra += p.candidates[candidate].centre
            }
        } else {
            extra += point
        }
        return copy(removed = gone.sorted(), added = extra, confirmed = null).recounted()
    }

    public companion object {
        /** A model's proposal as a count: the dots inside its region, nothing corrected yet. */
        public fun of(proposal: BoardEndProposal, photoClientId: String?): LumberCount =
            LumberCount(LumberCountMethod.Model, photoClientId = photoClientId, model = proposal.model, proposal = proposal, region = proposal.region).recounted()

        /** Dots in reading order: by row (top to bottom, rows [rowHeight] apart), then left to right. */
        public fun readingOrder(dots: List<NormalizedPoint>, rowHeight: Double = 0.04): List<NormalizedPoint> =
            // Swift's `rounded()` is half away from zero; the rows here are never negative.
            dots.sortedWith(compareBy<NormalizedPoint> { kotlin.math.floor(it.y / rowHeight + 0.5) }.thenBy { it.x })

        /** Over this many tapped pieces the step suggests the label's count instead. */
        public const val SUGGEST_LABEL_ABOVE: Int = 150
    }
}
