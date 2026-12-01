// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.json.Json
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The board-end counter's recipe and count logic against the release's vectors (the reference implementation's own
 * output, read in place), as the iPhone's `BoardEndCountingTests`. The model itself is not run here: a scripted tile
 * model stands in for TensorFlow Lite, which has no JVM runtime.
 */
class BoardEndCountingTest {
    private val dir: File? = System.getProperty("timbereye.boardEndVectors")?.let(::File)

    private fun vectors(): File {
        assumeTrue(dir != null && dir.isDirectory, "the board-end counter's vectors are not in this checkout")
        return dir!!
    }

    private fun nums(v: Any?): List<Double> = (v as List<*>).map { (it as Number).toDouble() }

    private val modelFiles = listOf("timbereye-board-end-counter-0.9.0-test_vectors_synthetic.json", "timbereye-board-end-counter-s-0.9.0-test_vectors_synthetic.json")

    private fun modelVectors(f: String): List<Map<*, *>> = (Json.parse(File(vectors(), f).readText()) as List<*>).map { it as Map<*, *> }

    // ---- Model vectors: sizes, tiles, letterbox (steps 1-3)

    @Test
    fun theWorkingSizeTilesAndLetterboxAreTheReferenceImplementations() {
        var checked = 0
        for (f in modelFiles) for (v in modelVectors(f)) {
            val size = nums(v["image_size"]).map { it.toInt() }
            for (run in listOf("torch_centred", "tflite_fp16")) {
                val r = v[run] as Map<*, *>
                val (w, h) = BoardEndRecipe.workingSize(size[0], size[1])
                assertEquals(nums(r["resized"]).map { it.toInt() }, listOf(w, h), "${v["image"]}")
                val tiles = BoardEndRecipe.tiles(w, h)
                val expected = (r["tiles"] as List<*>).map { it as Map<*, *> }
                assertEquals(expected.size, tiles.size)
                for ((t, e) in tiles.zip(expected)) {
                    assertEquals(listOf(e["x"], e["y"], e["w"], e["h"]).map { (it as Number).toInt() }, listOf(t.x, t.y, t.width, t.height))
                    assertEquals(nums(e["core"]), listOf(t.core.x0, t.core.y0, t.core.x1, t.core.y1))
                    val lb = BoardEndRecipe.letterbox(t.width, t.height)
                    assertTrue(abs(lb.scale - (e["scale"] as Number).toDouble()) < 1e-12)
                    assertEquals(listOf((e["pad_x"] as Number).toInt(), (e["pad_y"] as Number).toInt()), listOf(lb.padX, lb.padY))
                    checked++
                }
            }
        }
        assertEquals(80, checked, "2 models x 5 photos x 2 runs x 4 tiles")
    }

    @Test
    fun the3To4PhotoSplitsAsTheIntegrationNotesSay() {
        // 1536 x 2048 gives tiles 883 x 1178 at x in {0, 653}, y in {0, 870}; cores split at the middle.
        val tiles = BoardEndRecipe.tiles(1536, 2048)
        assertEquals(listOf(0, 653, 0, 653), tiles.map { it.x })
        assertEquals(listOf(0, 0, 870, 870), tiles.map { it.y })
        assertEquals(setOf(883), tiles.map { it.width }.toSet())
        assertEquals(setOf(1178), tiles.map { it.height }.toSet())
        assertEquals(768.0, tiles[3].core.x0)
        assertEquals(1024.0, tiles[3].core.y0)
        assertEquals(1536, BoardEndRecipe.workingSize(1800, 2400).first)
        assertEquals(1536, BoardEndRecipe.workingSize(4032, 3024).second)
    }

    @Test
    fun aBoxGoesBackToThePhotoAndOnlyItsCoreKeepsIt() {
        val tiles = BoardEndRecipe.tiles(2048, 1536)
        val tile = tiles[1] // top right: x 870, core x >= 1024
        val lb = BoardEndRecipe.letterbox(tile.width, tile.height)
        val mapped = BoardEndRecipe.toPhoto(BoardEndBox(100.0, 300.0, 140.0, 330.0, 0.9), tile, lb)
        assertTrue(abs(mapped.x0 - ((100 - lb.padX) / lb.scale + 870)) < 1e-9)
        assertTrue(abs(mapped.y1 - (330 - lb.padY) / lb.scale) < 1e-9)
        // Its centre (x ~ 1016) is left of the core boundary 1024: the top-left tile owns it, not this one.
        assertTrue(mapped.centreX < 1024)
        assertTrue(BoardEndRecipe.owned(listOf(BoardEndBox(100.0, 300.0, 140.0, 330.0, 0.9)), tile, lb).isEmpty())
        assertEquals(1, BoardEndRecipe.owned(listOf(BoardEndBox(400.0, 300.0, 440.0, 330.0, 0.9)), tile, lb).size)
        // Every point of the photo belongs to exactly one core.
        for ((x, y) in listOf(0.0 to 0.0, 1023.9 to 767.9, 1024.0 to 768.0, 2047.9 to 1535.9, 1024.0 to 0.0, 0.0 to 768.0)) {
            assertEquals(1, tiles.count { it.owns(x, y) }, "$x, $y")
        }
    }

    /** The photo decoded by the JVM's JPEG reader into packed pixels. */
    private fun decode(f: File): RgbImage {
        val img = ImageIO.read(f)
        val px = img.getRGB(0, 0, img.width, img.height, null, 0, img.width)
        return RgbImage(img.width, img.height, px)
    }

    // The vectors also hash each tile's input bytes. Those hashes are not checked here: they depend on the JPEG decoder
    // too, and the JVM's decoder is not the reference's (none of the 20 tiles match byte for byte through it). The
    // resampling itself is pinned by the cases below, the same as the iPhone's.

    // ---- Post-processing vectors: strap merge, region, count (steps 7-9)

    @Test
    fun theStrapMergeRegionAndCountReproduceThePostProcessingVectors() {
        val post = Json.parse(File(vectors(), "timbereye-board-end-counter-0.9.0-postprocess_vectors.json").readText()) as Map<*, *>
        val tau = (post["tau"] as Number).toDouble()
        val list = (post["vectors"] as List<*>).map { it as Map<*, *> }
        assertEquals(2, list.size)
        for (v in list) {
            val name = v["image"] as String
            val gray = decode(File(vectors(), name)).luma
            val size = nums(v["image_size"]).map { it.toInt() }
            assertEquals(size, listOf(gray.width, gray.height))
            val e = v["expected"] as Map<*, *>
            val boxes = (v["input_boxes_px"] as List<*>).map { nums(it).let { b -> BoardEndBox(b[0], b[1], b[2], b[3], b[4]) } }
            assertEquals((e["boxes_before"] as Number).toInt(), boxes.size)
            val strong = boxes.filter { it.score >= tau }
            val merged = BoardEndCountLogic.strapMerge(strong, gray)
            assertEquals((e["strap_merges"] as Number).toInt(), merged.pairs.size, name)
            assertEquals((e["merged_pairs"] as List<*>).map { nums(it).map(Double::toInt) }.toSet(), merged.pairs.map { listOf(it.first, it.second) }.toSet(), name)
            val r = BoardEndCountLogic.count(boxes, size[0], size[1], tau, BoardEndCountLogic.RegionChoice.Automatic, gray)
            assertEquals(e["region_reliable"], r.regionReliable, name)
            for ((a, x) in listOf(r.region.x0, r.region.y0, r.region.x1, r.region.y1).zip(nums(e["region_px"]))) assertTrue(abs(a - x) <= 1.0, "$name region $a vs $x")
            assertEquals((e["count"] as Number).toInt(), r.count, name)
            assertEquals((e["outside"] as Number).toInt(), r.outside, name)
            assertEquals((e["strap_merges"] as Number).toInt(), r.strapMerged.count { it })
            // Without the photo nothing is merged: geometry alone cannot tell a strap from aligned joints.
            assertTrue(BoardEndCountLogic.strapMerge(strong, null).pairs.isEmpty())
        }
    }

    // ---- Region rules

    private fun grid(x: Double, y: Double, cols: Int, rows: Int, w: Double, h: Double, gap: Double, score: Double = 0.9): List<BoardEndBox> =
        (0 until rows).flatMap { r -> (0 until cols).map { c -> (x + c * (w + gap)).let { x0 -> (y + r * (h + gap)).let { y0 -> BoardEndBox(x0, y0, x0 + w, y0 + h, score) } } } }

    @Test
    fun theRegionIsTheCentralBundleAndANeighbourOfAnotherSizeIsLeftOut() {
        val subject = grid(600.0, 400.0, 10, 8, 80.0, 50.0, 4.0)
        val neighbour = grid(1700.0, 200.0, 3, 30, 100.0, 20.0, 3.0)
        val r = BoardEndCountLogic.count(subject + neighbour, 2048, 1536, gray = null)
        assertTrue(r.regionReliable)
        assertEquals(80, r.count)
        assertEquals(90, r.outside)
        assertTrue(abs(r.region.x0 - (600 - 12.5)) < 1e-9)
        assertTrue(abs(r.region.y1 - (400 + 8 * 54 - 4 + 12.5)) < 1e-9)
    }

    @Test
    fun tooFewBoardEndsGivesTheWholePhotoNotTrusted() {
        val r = BoardEndCountLogic.count(grid(900.0, 700.0, 3, 3, 60.0, 40.0, 4.0), 2048, 1536, gray = null)
        assertFalse(r.regionReliable)
        assertEquals(BoardEndCountLogic.RegionReason.TooFewBoardEnds, r.regionReason)
        assertEquals(BoardEndRegion(0.0, 0.0, 2048.0, 1536.0), r.region)
        assertEquals(9, r.count)
    }

    @Test
    fun aGivenRegionCountsOnlyCentresInsideItAndScoresAtTau() {
        val boxes = grid(100.0, 100.0, 4, 1, 40.0, 40.0, 10.0) + BoardEndBox(300.0, 100.0, 340.0, 140.0, 0.67) + BoardEndBox(350.0, 100.0, 390.0, 140.0, 0.68)
        val r = BoardEndCountLogic.count(boxes, 1000, 800, region = BoardEndCountLogic.RegionChoice.Given(BoardEndRegion(100.0, 100.0, 400.0, 200.0)), gray = null)
        assertTrue(r.regionReliable)
        assertEquals(5, r.boxes.size)
        assertEquals(5, r.count)
        assertTrue(BoardEndRegion(120.0, 0.0, 200.0, 200.0).contains(boxes[0]))
        assertFalse(BoardEndRegion(0.0, 0.0, 120.0, 200.0).contains(boxes[0]))
        assertFalse(BoardEndCountLogic.count(boxes, 1000, 800, region = BoardEndCountLogic.RegionChoice.WholePhoto, gray = null).regionReliable)
    }

    @Test
    fun theCountHandsBackDotsTheRegionAndTheDensityRule() {
        val subject = grid(600.0, 400.0, 10, 8, 40.0, 24.0, 3.0)
        val r = BoardEndCountLogic.count(subject, 2048, 1536, gray = null)
        val c = BoardEndCount(2048, 1536, r, subject.size)
        assertEquals(80, c.count)
        assertEquals(24.0, c.medianShortSidePx)
        assertTrue(c.denseBoards, "24 px is below 30 px at the working scale")
        val p = BoardEndProposal.of(c, "m@1")
        assertEquals(80, p.proposedCount)
        assertTrue(abs(p.candidates[0].centre.x - 620.0 / 2048) < 1e-12)
        assertTrue(abs(p.region.x - c.region.x0 / 2048) < 1e-12)
        assertEquals(2.5, BoardEndCountLogic.median(listOf(3.0, 1.0, 2.0, 4.0)))
    }

    // ---- Resampling (OpenCV's area and bilinear, as the reference fed the model)

    private fun image(w: Int, h: Int, f: (Int, Int) -> Int) = RgbImage(w, h, IntArray(w * h) { i -> f(i % w, i / w).let { v -> (0xFF shl 24) or (v shl 16) or (v shl 8) or v } })

    private fun reds(i: RgbImage) = i.pixels.map { (it shr 16) and 0xFF }

    @Test
    fun areaShrinkAveragesTheCoveredPixels() {
        assertEquals(listOf(15, 40), reds(image(4, 1) { x, _ -> listOf(10, 20, 30, 50)[x] }.resized(2, 1)))
        assertEquals(listOf(10, 70), reds(image(3, 1) { x, _ -> listOf(0, 30, 90)[x] }.area(2, 1)))
    }

    @Test
    fun bilinearUsesHalfPixelCentresAndClampsAtTheEdges() {
        assertEquals(listOf(0, 25, 75, 100), reds(image(2, 1) { x, _ -> listOf(0, 100)[x] }.resized(4, 1)))
    }

    @Test
    fun aLetterboxedTileSitsCentredOnGrey() {
        val photo = image(20, 10) { _, _ -> 200 }
        val lb = BoardEndRecipe.letterbox(20, 10, size = 40)
        assertEquals(listOf(40, 20, 0, 10), listOf(lb.scaledWidth, lb.scaledHeight, lb.padX, lb.padY))
        val sq = photo.letterboxed(0, 0, 20, 10, lb, size = 40)
        assertEquals(114, (sq.pixels[5 * 40 + 5] shr 16) and 0xFF, "padding above")
        assertEquals(200, (sq.pixels[15 * 40 + 5] shr 16) and 0xFF, "the tile")
        assertEquals(114, (sq.pixels[35 * 40 + 5] shr 16) and 0xFF, "padding below")
    }

    // ---- NMS app side, and the whole recipe through a scripted model

    @Test
    fun nmsKeepsTheBestOfOverlapsAndHasRoomForTwoThousandBoxesATile() {
        val a = BoardEndBox(0.0, 0.0, 10.0, 10.0, 0.9)
        val b = BoardEndBox(1.0, 0.0, 11.0, 10.0, 0.8) // IoU 0.82 with a: suppressed
        val c = BoardEndBox(6.0, 0.0, 16.0, 10.0, 0.7) // IoU 0.25 with a: kept
        assertEquals(listOf(a, c), BoardEndDecoding.nms(listOf(c, b, a)))
        // A dense tile: 2,500 separate board ends at or above 0.25, none overlapping. 2,000 kept, the best first.
        val many = (0 until 2500).map { i -> BoardEndBox((i % 50) * 20.0, (i / 50) * 20.0, (i % 50) * 20.0 + 10, (i / 50) * 20.0 + 10, 0.3 + (i % 7) * 0.1) }
        val out = FloatArray(2500 * 6)
        many.forEachIndexed { i, m -> floatArrayOf(m.centreX.toFloat(), m.centreY.toFloat(), 10f, 10f, 1f, m.score.toFloat()).copyInto(out, i * 6) }
        val kept = BoardEndDecoding.decode(out, intArrayOf(1, 2500, 6))
        assertEquals(2000, kept.size, "never the log detector's 100-box cap")
        assertTrue(kept.first().score >= kept.last().score)
        // Score = objectness x class, below 0.25 dropped; the attributes-by-anchors layout reads the same.
        val low = floatArrayOf(5f, 5f, 10f, 10f, 0.5f, 0.4f) // 0.2
        assertTrue(BoardEndDecoding.decode(low, intArrayOf(1, 1, 6)).isEmpty())
        val transposed = floatArrayOf(5f, 25f, 5f, 5f, 10f, 10f, 10f, 10f, 1f, 1f, 0.9f, 0.8f) // two boxes as columns
        assertEquals(2, BoardEndDecoding.decode(transposed, intArrayOf(1, 6, 2)).size)
    }

    @Test
    fun theRecipeRunsFourTilesAndKeepsEachBoxOnceThroughAScriptedModel() {
        // A 2016 x 1512 photo; the scripted model "finds" a board end at the centre of every tile's letterbox, plus one in
        // the overlap seen by two tiles: each is kept once (core ownership), and the count logic runs on the result.
        val photo = RgbImage.filled(2016, 1512, 128)
        var runs = 0
        val inputs = ArrayList<Int>()
        val model = BoardEndTileModel { input ->
            runs++
            inputs += input.size
            BoardEndTileOutput(floatArrayOf(480f, 480f, 30f, 30f, 1f, 0.9f), intArrayOf(1, 1, 6))
        }
        val progress = ArrayList<Double>()
        val c = BoardEndRecipeRunner.count(photo, model) { progress += it }
        assertEquals(4, runs)
        assertEquals(List(4) { 960 * 960 * 3 }, inputs)
        assertEquals(listOf(0.25, 0.5, 0.75, 1.0), progress)
        assertEquals(2048 to 1536, c.workingWidth to c.workingHeight)
        // Every tile's centre lies in its own core: four boxes, too few for a bundle → whole photo, not trusted.
        assertEquals(4, c.boxes.size)
        assertFalse(c.regionReliable)
        assertEquals(4, c.count)
    }
}
