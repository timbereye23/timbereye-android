// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

// The board-end counter's recipe around the model, as pure arithmetic (the counting recipe published with
// `timbereye-board-end-counter`): the photo's working size, the 2 x 2 tiles and their cores, each tile's letterbox and
// the mapping of a box back to the photo (steps 1-6), then the count logic (steps 7-9): the strap merge, the subject
// bundle's region and the count inside a region. A line-by-line port of the reference implementation (the same as the
// iPhone's), checked against the release's vectors by the JVM tests; nothing here needs
// TensorFlow Lite. It changes no sawlog measurement: it only counts board ends.

/** One box in photo pixels (`x0, y0, x1, y1`, top-left origin) with its score. */
public data class BoardEndBox(val x0: Double, val y0: Double, val x1: Double, val y1: Double, val score: Double) {
    val width: Double get() = x1 - x0
    val height: Double get() = y1 - y0
    val centreX: Double get() = (x0 + x1) / 2
    val centreY: Double get() = (y0 + y1) / 2
    val shortSide: Double get() = min(width, height)
}

/** A rectangle in photo pixels (`x0, y0, x1, y1`). */
public data class BoardEndRegion(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
    /** Whether a box's centre is inside (`x0 <= cx < x1`, `y0 <= cy < y1`). */
    public fun contains(b: BoardEndBox): Boolean {
        val cx = b.centreX
        val cy = b.centreY
        return cx >= x0 && cx < x1 && cy >= y0 && cy < y1
    }
}

/** Steps 1-6: sizes, tiles, letterbox and core ownership. */
public object BoardEndRecipe {
    public const val LONG_SIDE: Int = 2048
    public const val GRID: Int = 2
    public const val OVERLAP: Double = 0.15
    public const val INPUT: Int = 960
    public const val PAD_VALUE: Int = 114
    public const val NMS_CONFIDENCE: Double = 0.25
    public const val NMS_IOU: Double = 0.45

    /** τ: a box counts at or above this score. */
    public const val TAU: Double = 0.68

    /** Dense packs reach about 500 ends in one tile: never cap below this (the log detector's 100 is not reused). */
    public const val MAX_PER_TILE: Int = 2000

    /** The density rule: median short side of the counted boxes at the working scale below this → check closely. */
    public const val DENSE_SHORT_SIDE_PX: Double = 30.0

    /** Python's `round`: halves to even (as `kotlin.math.round`). */
    internal fun pyRound(v: Double): Int = round(v).toInt()

    /** Step 1: the photo resized so its long side is 2048 px (aspect kept). */
    public fun workingSize(width: Int, height: Int, longSide: Int = LONG_SIDE): Pair<Int, Int> {
        val s = longSide.toDouble() / max(width, height)
        return pyRound(width * s) to pyRound(height * s)
    }

    /** One tile: its place in the working photo and its core (the boxes it owns: `x0 <= cx < x1`, `y0 <= cy < y1`). */
    public data class Tile(val x: Int, val y: Int, val width: Int, val height: Int, val core: BoardEndRegion) {
        /** Whether this tile keeps a box whose centre is at (cx, cy) in the working photo. */
        public fun owns(cx: Double, cy: Double): Boolean = cx >= core.x0 && cx < core.x1 && cy >= core.y0 && cy < core.y1
    }

    /** Step 2: `n x n` overlapping tiles, row by row. */
    public fun tiles(width: Int, height: Int, grid: Int = GRID): List<Tile> {
        fun starts(l: Int): Pair<Int, List<Int>> {
            val t = pyRound(l * (1 + OVERLAP * (grid - 1)) / grid)
            return t to (0 until grid).map { k -> if (grid > 1) pyRound(k.toDouble() * (l - t) / (grid - 1)) else 0 }
        }
        val (tw, xs) = starts(width)
        val (th, ys) = starts(height)
        val bx = listOf(0.0) + (1 until max(grid, 1)).map { k -> (xs[k] + xs[k - 1] + tw) / 2.0 } + listOf(width.toDouble())
        val by = listOf(0.0) + (1 until max(grid, 1)).map { k -> (ys[k] + ys[k - 1] + th) / 2.0 } + listOf(height.toDouble())
        val out = ArrayList<Tile>()
        for ((j, y) in ys.withIndex()) for ((i, x) in xs.withIndex()) out += Tile(x, y, tw, th, BoardEndRegion(bx[i], by[j], bx[i + 1], by[j + 1]))
        return out
    }

    /** Step 3: a tile letterboxed into the 960 square: scale, scaled size and the top-left padding. */
    public data class TileLetterbox(val scale: Double, val scaledWidth: Int, val scaledHeight: Int, val padX: Int, val padY: Int)

    public fun letterbox(tileWidth: Int, tileHeight: Int, size: Int = INPUT): TileLetterbox {
        val s = size.toDouble() / max(tileWidth, tileHeight)
        val nw = pyRound(tileWidth * s)
        val nh = pyRound(tileHeight * s)
        return TileLetterbox(s, nw, nh, (size - nw) / 2, (size - nh) / 2)
    }

    /** Step 5: a box in letterbox pixels as working-photo pixels. */
    public fun toPhoto(b: BoardEndBox, tile: Tile, lb: TileLetterbox): BoardEndBox = BoardEndBox(
        (b.x0 - lb.padX) / lb.scale + tile.x, (b.y0 - lb.padY) / lb.scale + tile.y,
        (b.x1 - lb.padX) / lb.scale + tile.x, (b.y1 - lb.padY) / lb.scale + tile.y, b.score,
    )

    /** Steps 5-6 for one tile's boxes (letterbox pixels, after NMS): mapped back, kept when the tile's core holds the centre. */
    public fun owned(boxes: List<BoardEndBox>, tile: Tile, lb: TileLetterbox): List<BoardEndBox> =
        boxes.map { toPhoto(it, tile, lb) }.filter { tile.owns(it.centreX, it.centreY) }
}

/** The photo's luminance (`Y = 0.299 R + 0.587 G + 0.114 B`), row-major, in the working photo's pixels. */
public class LumaImage(public val width: Int, public val height: Int, public val pixels: FloatArray) {
    init {
        require(pixels.size == width * height) { "luma size" }
    }

    internal fun at(x: Int, y: Int): Float = pixels[y * width + x]

    public companion object {
        /** From packed `0xAARRGGBB` pixels, row-major. */
        public fun of(argb: IntArray, width: Int, height: Int): LumaImage {
            val out = FloatArray(width * height)
            for (i in out.indices) {
                val p = argb[i]
                out[i] = ((p shr 16) and 0xFF).toFloat() * 0.299f + ((p shr 8) and 0xFF).toFloat() * 0.587f + (p and 0xFF).toFloat() * 0.114f
            }
            return LumaImage(width, height, out)
        }
    }
}

/** Steps 7-9: strap merge, the subject region and the count inside a region. */
public object BoardEndCountLogic {
    public data class StrapParameters(
        val minVOverlap: Double = 0.7, val maxHRatio: Double = 1.35, val maxGap: Double = 0.4, val minGap: Double = -0.15,
        val halfMax: Double = 0.7, val unionMax: Double = 1.8, val bandRows: Double = 3.0, val bandCoverMax: Double = 0.15, val bandMinBoxes: Int = 2,
        val cueRows: Double = 2.0, val cueSearch: Double = 0.15, val dark: Double = 0.6, val cueMinDark: Double = 0.3, val cueFrac: Double = 0.7,
        val cueLift: Double = 0.35,
    )

    public data class RegionParameters(
        val link: Double = 1.5, val scaleLo: Double = 0.7, val scaleHi: Double = 1 / 0.7, val central: Double = 0.5, val minBoxes: Int = 12,
        val smallFrac: Double = 0.25, val pad: Double = 0.25,
    )

    /** The strap merge's result: the boxes not merged (input order), then one union box per merged pair (pair order). */
    public class Merged(public val boxes: List<BoardEndBox>, public val pairs: List<Pair<Int, Int>>) {
        /** Whether `boxes[k]` is the union of a strap-split pair. */
        public fun isMerged(k: Int): Boolean = k >= boxes.size - pairs.size
    }

    internal fun median(v: List<Double>): Double {
        val s = v.sorted()
        val n = s.size
        if (n == 0) return Double.NaN
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }

    /** Step 7. Without `gray` nothing is merged (the geometry alone cannot tell a strap from a pack's aligned joints). */
    public fun strapMerge(b: List<BoardEndBox>, gray: LumaImage?, p: StrapParameters = StrapParameters()): Merged {
        val n = b.size
        if (n < 3 || gray == null) return Merged(b, emptyList())
        val w = b.map { it.width }
        val h = b.map { it.height }
        val cx = b.map { it.centreX }
        val cy = b.map { it.centreY }
        val used = BooleanArray(n)
        val pairs = ArrayList<Pair<Int, Int>>()
        val order = (0 until n).sortedWith(compareBy<Int> { b[it].x0 }.thenBy { it })
        for (i in order) {
            if (used[i]) continue
            var j = -1
            var best = Double.POSITIVE_INFINITY
            for (k in 0 until n) {
                if (used[k] || k == i) continue
                val ov = min(b[i].y1, b[k].y1) - max(b[i].y0, b[k].y0)
                val hh = min(h[i], h[k])
                val gap = b[k].x0 - b[i].x1
                if (ov >= p.minVOverlap * hh && max(h[i], h[k]) <= p.maxHRatio * hh && gap >= p.minGap * hh && gap <= p.maxGap * hh && cx[k] > cx[i]) {
                    if (gap < best) {
                        best = gap
                        j = k
                    }
                }
            }
            if (j < 0) continue
            val xg = (b[i].x1 + b[j].x0) / 2
            val r = p.bandRows * h[i]
            val clearW = ArrayList<Double>()
            for (k in 0 until n) {
                if (k == i || k == j || abs(cy[k] - cy[i]) > r) continue
                if (b[k].x1 < xg - 0.5 * h[i] || b[k].x0 > xg + 0.5 * h[i] || (b[k].x0 < xg && b[k].x1 > xg)) clearW += w[k]
            }
            if (clearW.size < 3) continue
            val wm = median(clearW)
            val tot = b[j].x1 - b[i].x0
            if (!(min(w[i], w[j]) <= p.halfMax * wm && tot <= p.unionMax * wm)) continue
            var near = 0
            var span = 0
            for (k in 0 until n) {
                val d = abs(cy[k] - cy[i])
                if (!(d <= r && d > 0.5 * h[i])) continue
                if (!(b[k].x0 - 0.5 * h[i] <= xg && b[k].x1 + 0.5 * h[i] >= xg)) continue
                near++
                if (b[k].x0 + 0.1 * w[k] <= xg && b[k].x1 - 0.1 * w[k] >= xg) span++
            }
            if (near < p.bandMinBoxes) continue
            if (span.toDouble() / near > p.bandCoverMax) continue
            if (!strapSeen(gray, b[i], b[j], xg, h[i], p)) continue
            used[i] = true
            used[j] = true
            pairs += i to j
        }
        val out = (0 until n).filter { !used[it] }.map { b[it] }.toMutableList()
        for ((i, j) in pairs) out += BoardEndBox(b[i].x0, min(b[i].y0, b[j].y0), b[j].x1, max(b[i].y1, b[j].y1), max(b[i].score, b[j].score))
        return Merged(out, pairs)
    }

    /**
     * The image cue: where the rows above and below are separated by dark gaps beside the gap column, some 3-px column
     * inside it stays light (a strap in front of the bundle); a joint between boards is dark.
     */
    internal fun strapSeen(gray: LumaImage, a: BoardEndBox, b: BoardEndBox, xg: Double, h: Double, p: StrapParameters): Boolean {
        val hh = gray.height
        val ww = gray.width
        val y0 = max(0.0, a.y0 - p.cueRows * h).toInt()
        val y1 = min(hh.toDouble(), a.y1 + p.cueRows * h).toInt()
        val span = max(3.0, (b.x0 - a.x1) / 2 + p.cueSearch * h)
        val off = 0.5 * h + span
        // Python int(): towards zero.
        val xl = (xg - off).toInt()
        val xr = (xg + off).toInt()
        if (y1 - y0 < 4 || xl - 4 < 0 || xr + 4 > ww) return false
        val rows = y1 - y0
        val l = FloatArray(rows)
        val r = FloatArray(rows)
        for (k in 0 until rows) {
            val y = y0 + k
            var sl = 0f
            var sr = 0f
            for (x in (xl - 4) until xl) sl += gray.at(x, y)
            for (x in xr until (xr + 4)) sr += gray.at(x, y)
            l[k] = sl / 4
            r[k] = sr / 4
        }
        val face = median((l.toList() + r.toList()).map { it.toDouble() })
        val darkRows = (0 until rows).filter { l[it].toDouble() < p.dark * face && r[it].toDouble() < p.dark * face }
        if (darkRows.size.toDouble() < max(2.0, p.cueMinDark * h)) return false
        val c0 = max(0, min(ww, (xg - span).toInt()))
        val c1 = max(0, min(ww, (xg + span).toInt() + 1))
        val bandWidth = c1 - c0
        if (bandWidth < 3) return false
        val columns = bandWidth - 2
        val light = IntArray(columns)
        val third = 1.0 / 3.0
        for (k in darkRows) {
            val y = y0 + k
            val d = max(l[k], r[k]).toDouble()
            val thr = d + p.cueLift * (face - d)
            for (c in 0 until columns) {
                val v = gray.at(c0 + c, y).toDouble() * third + gray.at(c0 + c + 1, y).toDouble() * third + gray.at(c0 + c + 2, y).toDouble() * third
                if (v >= thr) light[c]++
            }
        }
        val best = (light.maxOrNull() ?: 0).toDouble() / darkRows.size
        return best >= p.cueFrac
    }

    /** Why a region is (or is not) trusted. */
    public enum class RegionReason { Found, TooFewBoardEnds, NoConsistentBoardSize, ClusterTooSmall }

    public data class SubjectRegion(val region: BoardEndRegion, val reliable: Boolean, val reason: RegionReason)

    /**
     * Step 8: the rectangle of the bundle the photo is of, and whether it is reliable. When it is not, the region is the
     * whole photo and the operator is asked to set it. (The release's valley cut between touching packs is off and is not
     * ported.)
     */
    public fun subjectRegion(b: List<BoardEndBox>, width: Int, height: Int, p: RegionParameters = RegionParameters()): SubjectRegion {
        val whole = BoardEndRegion(0.0, 0.0, width.toDouble(), height.toDouble())
        val n = b.size
        if (n < p.minBoxes) return SubjectRegion(whole, false, RegionReason.TooFewBoardEnds)
        val short = b.map { it.shortSide }
        val cx = b.map { it.centreX }
        val cy = b.map { it.centreY }
        val wd = width.toDouble()
        val hd = height.toDouble()
        fun d2(k: Int) = (cx[k] - wd / 2) * (cx[k] - wd / 2) + (cy[k] - hd / 2) * (cy[k] - hd / 2)
        var central = BooleanArray(n) { abs(cx[it] - wd / 2) <= p.central * wd / 2 && abs(cy[it] - hd / 2) <= p.central * hd / 2 }
        if (central.count { it } < 5) {
            central = BooleanArray(n)
            val byDistance = (0 until n).sortedWith(compareBy<Int> { d2(it) }.thenBy { it })
            for (k in byDistance.take(9)) central[k] = true
        }
        val ref = median((0 until n).filter { central[it] }.map { short[it] })
        val idx = (0 until n).filter { short[it] >= p.scaleLo * ref && short[it] <= p.scaleHi * ref }
        if (idx.size < p.minBoxes) return SubjectRegion(whole, false, RegionReason.NoConsistentBoardSize)
        val bb = idx.map { b[it] }
        val parent = IntArray(idx.size) { it }
        fun find(x: Int): Int {
            var a = x
            while (parent[a] != a) {
                parent[a] = parent[parent[a]]
                a = parent[a]
            }
            return a
        }
        val link = p.link * ref
        for (a in idx.indices) for (c in (a + 1) until idx.size) {
            val gx = max(0.0, max(bb[a].x0, bb[c].x0) - min(bb[a].x1, bb[c].x1))
            val gy = max(0.0, max(bb[a].y0, bb[c].y0) - min(bb[a].y1, bb[c].y1))
            if (max(gx, gy) <= link) {
                val ra = find(a)
                val rb = find(c)
                if (ra != rb) parent[rb] = ra
            }
        }
        val roots = idx.indices.map { find(it) }
        val counts = HashMap<Int, Int>()
        for (r in roots) counts[r] = (counts[r] ?: 0) + 1
        val labels = counts.keys.sorted()
        val maxCount = counts.values.maxOrNull() ?: 0
        var bestK = 0
        var bestD = Double.POSITIVE_INFINITY
        for (k in idx.indices) {
            val d = d2(idx[k])
            if (d < bestD) {
                bestD = d
                bestK = k
            }
        }
        var pick = roots[bestK]
        var size = counts[pick] ?: 0
        if (size < p.smallFrac * maxCount) {
            pick = labels.firstOrNull { counts[it] == maxCount } ?: pick
            size = maxCount
        }
        if (size < p.minBoxes) return SubjectRegion(whole, false, RegionReason.ClusterTooSmall)
        val members = idx.indices.filter { roots[it] == pick }.map { bb[it] }
        val pad = p.pad * ref
        val region = BoardEndRegion(
            max(0.0, (members.minOfOrNull { it.x0 } ?: 0.0) - pad), max(0.0, (members.minOfOrNull { it.y0 } ?: 0.0) - pad),
            min(wd, (members.maxOfOrNull { it.x1 } ?: wd) + pad), min(hd, (members.maxOfOrNull { it.y1 } ?: hd) + pad),
        )
        return SubjectRegion(region, true, RegionReason.Found)
    }

    /** Which region to count in. */
    public sealed class RegionChoice {
        /** The subject bundle, found from the boxes. */
        public object Automatic : RegionChoice()

        /** The whole photo (not reliable: the operator must set it). */
        public object WholePhoto : RegionChoice()

        /** A rectangle the operator set. */
        public data class Given(val region: BoardEndRegion) : RegionChoice()
    }

    /** The full post-processing: the strap merge on the boxes at or above τ, the region, the count inside it. */
    public class Result(
        /** Every box after the merge, the whole photo (the unmerged first, then the unions). */
        public val boxes: List<BoardEndBox>,
        public val strapMerged: List<Boolean>,
        /** Whether each box of [boxes] counts (centre inside the region, score at or above τ). */
        public val inside: List<Boolean>,
        public val region: BoardEndRegion,
        public val regionReliable: Boolean,
        public val regionReason: RegionReason?,
        public val pairs: List<Pair<Int, Int>>,
    ) {
        public val count: Int get() = inside.count { it }
        public val outside: Int get() = inside.size - count
    }

    public fun count(
        input: List<BoardEndBox>, width: Int, height: Int, tau: Double = BoardEndRecipe.TAU,
        region: RegionChoice = RegionChoice.Automatic, gray: LumaImage?,
    ): Result {
        val kept = input.filter { it.score >= tau }
        val merged = strapMerge(kept, gray)
        var reason: RegionReason? = null
        val (reg, reliable) = when (region) {
            RegionChoice.Automatic -> subjectRegion(merged.boxes, width, height).also { reason = it.reason }.let { it.region to it.reliable }
            RegionChoice.WholePhoto -> BoardEndRegion(0.0, 0.0, width.toDouble(), height.toDouble()) to false
            is RegionChoice.Given -> region.region to true
        }
        val inside = merged.boxes.map { reg.contains(it) && it.score >= tau }
        return Result(merged.boxes, merged.boxes.indices.map(merged::isMerged), inside, reg, reliable, reason, merged.pairs)
    }
}

/**
 * One photo counted: every box the model kept (after the strap merge, the whole photo), the proposed region and the count
 * inside it. Pixels are the working photo's (long side 2048).
 */
public class BoardEndCount(
    public val workingWidth: Int,
    public val workingHeight: Int,
    result: BoardEndCountLogic.Result,
    /** Boxes at or above τ on the whole photo before the strap merge (for comparisons only). */
    public val rawCount: Int,
) {
    public val boxes: List<BoardEndBox> = result.boxes
    public val strapMerged: List<Boolean> = result.strapMerged
    public val inside: List<Boolean> = result.inside
    public val region: BoardEndRegion = result.region

    /** False when no bundle was found: [region] is then the whole photo and the operator must set it. */
    public val regionReliable: Boolean = result.regionReliable

    /** The proposed count: boxes inside the region. */
    public val count: Int get() = inside.count { it }

    /** The median short side of the counted boxes (working pixels), null when none counts. */
    public val medianShortSidePx: Double?
        get() = boxes.indices.filter { inside[it] }.map { boxes[it].shortSide }.takeIf { it.isNotEmpty() }?.let(BoardEndCountLogic::median)

    /** "Thin, dense boards: check this count closely" (never a reason to skip the check). */
    public val denseBoards: Boolean get() = medianShortSidePx?.let { it < BoardEndRecipe.DENSE_SHORT_SIDE_PX } ?: false
}

/** Greedy class-agnostic NMS on the model's raw output, app side (the TensorFlow Lite file has none). */
public object BoardEndDecoding {
    /**
     * The raw output of one tile (`[1, N, 6]`: centre x, centre y, width, height in input pixels, objectness, class score;
     * or `[1, 6, N]`) to boxes in letterbox pixels: score = objectness x class, kept at or above 0.25, greedy NMS at IoU
     * 0.45, at most [maxOut] boxes (2,000: dense packs reach about 500 ends in one tile).
     */
    public fun decode(
        output: FloatArray, shape: IntArray, confidence: Double = BoardEndRecipe.NMS_CONFIDENCE, iou: Double = BoardEndRecipe.NMS_IOU,
        maxOut: Int = BoardEndRecipe.MAX_PER_TILE,
    ): List<BoardEndBox> {
        require(shape.size == 3 && shape[0] == 1) { "board-end output must be [1, N, 6] or [1, 6, N], got ${shape.toList()}" }
        val byRows = shape[2] == 6 || shape[1] != 6
        val n = if (byRows) shape[1] else shape[2]
        val attrs = if (byRows) shape[2] else shape[1]
        require(attrs >= 6 && output.size >= n * attrs) { "board-end output too small" }
        fun at(i: Int, a: Int): Double = (if (byRows) output[i * attrs + a] else output[a * n + i]).toDouble()
        val candidates = ArrayList<BoardEndBox>()
        for (i in 0 until n) {
            val s = at(i, 4) * at(i, 5)
            if (s < confidence) continue
            val cx = at(i, 0)
            val cy = at(i, 1)
            val w = at(i, 2)
            val h = at(i, 3)
            candidates += BoardEndBox(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, s)
        }
        return nms(candidates, iou, maxOut)
    }

    /** Greedy NMS: highest score first; a box overlapping a kept one by more than [iou] goes. */
    public fun nms(boxes: List<BoardEndBox>, iou: Double = BoardEndRecipe.NMS_IOU, maxOut: Int = BoardEndRecipe.MAX_PER_TILE): List<BoardEndBox> {
        val order = boxes.indices.sortedWith(compareByDescending<Int> { boxes[it].score }.thenBy { it })
        val gone = BooleanArray(boxes.size)
        val keep = ArrayList<BoardEndBox>()
        for ((pos, i) in order.withIndex()) {
            if (gone[i]) continue
            if (keep.size >= maxOut) break
            val a = boxes[i]
            keep += a
            val areaA = a.width * a.height
            for (q in (pos + 1) until order.size) {
                val k = order[q]
                if (gone[k]) continue
                val b = boxes[k]
                val iw = max(0.0, min(a.x1, b.x1) - max(a.x0, b.x0))
                val ih = max(0.0, min(a.y1, b.y1) - max(a.y0, b.y0))
                val inter = iw * ih
                if (inter / (areaA + b.width * b.height - inter + 1e-9) > iou) gone[k] = true
            }
        }
        return keep
    }
}

/** Floor that matches Python's `math.floor` for the resize taps. */
internal fun floorInt(v: Double): Int = floor(v).toInt()
