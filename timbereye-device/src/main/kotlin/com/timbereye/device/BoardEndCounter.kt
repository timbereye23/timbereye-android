// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect

// The lumber board-end counter (`timbereye-board-end-counter`, a preview) as the SDK hands it to an app: the whole
// recipe on an upright photo through a tile model (TensorFlow Lite on Android, behind [BoardEndTileModel] so the JVM
// tests run the recipe with a scripted model), and its result as a proposal the operator corrects and confirms. Every
// box is handed back with the region, so the app can show the dots, let the operator move the region and recount
// without running the model again. Nil, never a made-up zero, when no model is available.

/** One 960 x 960 tile through the model: RGB 0…1 in (`[1, 960, 960, 3]`), the raw output and its shape out. */
public fun interface BoardEndTileModel {
    public fun run(input: FloatArray): BoardEndTileOutput
}

/** The model's raw output for one tile, `[1, N, 6]` (centre x, centre y, width, height, objectness, class score). */
public class BoardEndTileOutput(public val values: FloatArray, public val shape: IntArray)

/** The recipe around the model: resize, four letterboxed tiles, NMS app side, core ownership, τ, the count logic. */
public object BoardEndRecipeRunner {
    /**
     * Counts the board ends on [photo] (the upright photo as the operator sees it, any size). [region] null: the automatic
     * subject region. [progress] is called after each tile (0…1). Four model runs.
     */
    public fun count(photo: RgbImage, model: BoardEndTileModel, region: BoardEndRegion? = null, progress: (Double) -> Unit = {}): BoardEndCount {
        val (w, h) = BoardEndRecipe.workingSize(photo.width, photo.height)
        val working = photo.resized(w, h)
        val all = ArrayList<BoardEndBox>()
        val tiles = BoardEndRecipe.tiles(w, h)
        val input = FloatArray(BoardEndRecipe.INPUT * BoardEndRecipe.INPUT * 3)
        for ((k, tile) in tiles.withIndex()) {
            val lb = BoardEndRecipe.letterbox(tile.width, tile.height)
            val square = working.letterboxed(tile.x, tile.y, tile.width, tile.height, lb)
            val out = model.run(square.floatInput(input))
            all += BoardEndRecipe.owned(BoardEndDecoding.decode(out.values, out.shape), tile, lb)
            progress((k + 1).toDouble() / tiles.size)
        }
        val strong = all.filter { it.score >= BoardEndRecipe.TAU }
        val choice = region?.let { BoardEndCountLogic.RegionChoice.Given(it) } ?: BoardEndCountLogic.RegionChoice.Automatic
        val result = BoardEndCountLogic.count(strong, w, h, region = choice, gray = working.luma)
        return BoardEndCount(w, h, result, strong.size)
    }
}

/**
 * What a board-end model found on one photo: every board end on the photo (after strap splits are joined), the region it
 * proposes (the subject bundle) and whether that region is trusted. Normalised to the photo, origin top left. A proposal:
 * the operator moves the region and corrects the dots before confirming.
 */
public data class BoardEndProposal(
    val candidates: List<Candidate>,
    /** The proposed region: the subject bundle, or the whole photo when none was found ([regionTrusted] false). */
    val region: NormalizedRect,
    val regionTrusted: Boolean,
    /** The photo's working size the model ran at (long side 2048), for the density rule. */
    val workingWidth: Int,
    val workingHeight: Int,
    /** Board ends on the whole photo before strap splits were joined (for comparisons, never shown as the count). */
    val rawCount: Int,
    /** `id@version`. */
    val model: String,
) {
    public data class Candidate(val centre: NormalizedPoint, val box: NormalizedRect, val score: Double, val strapMerged: Boolean = false)

    /** Whether candidate [i]'s centre is inside [r] (left and top edges in, right and bottom out, as the recipe). */
    public fun isInside(i: Int, r: NormalizedRect): Boolean {
        val c = candidates[i].centre
        return c.x >= r.x && c.x < r.x + r.width && c.y >= r.y && c.y < r.y + r.height
    }

    public fun inside(r: NormalizedRect): List<Int> = candidates.indices.filter { isInside(it, r) }

    /** The model's count in its own region. */
    public val proposedCount: Int get() = inside(region).size

    /** Strap-split boards joined among those inside [r]. */
    public fun strapMerges(r: NormalizedRect): Int = inside(r).count { candidates[it].strapMerged }

    /** The density rule: the median short side of the counted boxes below 30 px at the working scale. */
    public fun denseBoards(counted: List<Int>): Boolean {
        val sides = counted.map { minOf(candidates[it].box.width * workingWidth, candidates[it].box.height * workingHeight) }.sorted()
        if (sides.isEmpty()) return false
        val n = sides.size
        val median = if (n % 2 == 1) sides[n / 2] else (sides[n / 2 - 1] + sides[n / 2]) / 2
        return median < BoardEndRecipe.DENSE_SHORT_SIDE_PX
    }

    public companion object {
        /** A count as a proposal: every box after the strap merge, the region and its trust. */
        public fun of(c: BoardEndCount, model: String): BoardEndProposal {
            val ww = c.workingWidth.toDouble()
            val wh = c.workingHeight.toDouble()
            // The model's boxes can overhang the photo by a pixel or two (a board end at the picture's edge). What leaves
            // here is on the photo (0 to 1): the server takes only that, and one box out of range used to refuse the whole
            // tally. A box with nothing left on the photo is dropped here, before anything names candidates by index.
            fun unit(v: Double): Double = if (v.isNaN()) 0.0 else v.coerceIn(0.0, 1.0)
            fun clip(x0: Double, y0: Double, x1: Double, y1: Double): NormalizedRect {
                val a = unit(x0); val b = unit(y0)
                return NormalizedRect(a, b, maxOf(0.0, unit(x1) - a), maxOf(0.0, unit(y1) - b))
            }
            return BoardEndProposal(
                c.boxes.indices.mapNotNull { k ->
                    val b = c.boxes[k]
                    val box = clip(b.x0 / ww, b.y0 / wh, b.x1 / ww, b.y1 / wh)
                    if (box.width <= 0.0 || box.height <= 0.0) null
                    else Candidate(NormalizedPoint(unit(b.centreX / ww), unit(b.centreY / wh)), box, unit(b.score), c.strapMerged[k])
                },
                clip(c.region.x0 / ww, c.region.y0 / wh, c.region.x1 / ww, c.region.y1 / wh),
                c.regionReliable, c.workingWidth, c.workingHeight, c.rawCount, model,
            )
        }
    }
}

/** How far a proposal has got: the model's one-time download, then the four tile runs. */
public sealed class BoardEndProgress {
    /** The fraction received, or null when the server gave no size. */
    public data class Downloading(val fraction: Double?) : BoardEndProgress()
    public data class Counting(val fraction: Double) : BoardEndProgress()
}

/**
 * Proposes board ends on a bundle photo. [NoBoardEndCounter] proposes nothing and the worker counts by tapping; the
 * board-end counter (downloaded like the log detector) proposes dots in a region, which the worker corrects. Blocking:
 * call it off the main thread.
 */
public interface BoardEndCounter {
    /** Recorded with the count (`vision_count.model`), once a model is loaded. */
    public val modelName: String?

    /** Everything the model found on [jpeg] (upright), with its region, or null when no model is available or it failed. */
    public fun propose(jpeg: ByteArray, progress: (BoardEndProgress) -> Unit = {}): BoardEndProposal?
}

/** No counter: the worker taps each board end. */
public object NoBoardEndCounter : BoardEndCounter {
    override val modelName: String? get() = null
    override fun propose(jpeg: ByteArray, progress: (BoardEndProgress) -> Unit): BoardEndProposal? = null
}
