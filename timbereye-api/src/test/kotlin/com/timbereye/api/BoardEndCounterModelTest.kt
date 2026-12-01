// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The lumber board-end counter as `GET /models/board-end-counter?platform=android` serves it: the detector's shape plus
 * `tiling` and `count`, downloaded, checked by SHA-256 and cached by the same loader in a directory of its own; 503
 * `model_unavailable` is "no counter" (the worker taps).
 */
class BoardEndCounterModelTest {
    private lateinit var dir: File

    @BeforeTest fun setUp() { dir = Files.createTempDirectory("te-board-end-").toFile() }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private val bytes = ByteArray(4000) { (it % 241).toByte() }
    private val sha = bytes.sha256Hex()

    private fun modelJson(sha256: String = sha) =
        """{"object":"model","id":"timbereye-board-end-counter","version":"0.9.0","platform":"android","format":"tflite","variant":"m","size_bytes":4000,""" +
            """"sha256":"$sha256","licence":"Apache-2.0","input_size":{"width":960,"height":960},"download_url":"https://dl.example/c",""" +
            """"download_url_expires_at":"2026-11-25T10:00:00Z","layout":{"layout":"anchors_by_attributes","labels":["board_end"],"input":"letterbox_114"},""" +
            """"thresholds":{"nms_confidence":0.25,"nms_iou":0.45,"recommended_confidence":0.68},""" +
            """"tiling":{"photo_long_side":2048,"grid":2,"overlap":0.15,"tile_input":960},"count":{"check_if_median_short_side_px_below":30}}"""

    private fun api(t: HttpTransport) = TimbereyeApi(t, TokenProvider { "tok" }, ApiOptions(baseUrl = "https://api.example/v1", sleeper = RecordingSleeper(), random = { 1.0 }))

    @Test
    fun theCounterIsAskedForOnItsOwnRouteAndItsRecipeFieldsParse() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()))
        val m = api(t).getBoardEndCounterModel()
        assertEquals("https://api.example/v1/models/board-end-counter?platform=android", t.requests.single().url, "no variant: the recommended m build")
        assertEquals("timbereye-board-end-counter", m.id)
        assertEquals("m", m.variant)
        assertEquals(0.68, m.thresholds!!.recommendedConfidence)
        assertEquals(2048L, m.tiling!!["photo_long_side"])
        assertEquals(30L, m.count!!["check_if_median_short_side_px_below"])
    }

    @Test
    fun theCounterIsDownloadedVerifiedAndCachedLikeTheDetector() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()), { HttpResponse(200, emptyMap(), bytes) }, ScriptedTransport.json(200, modelJson()))
        val l = DetectorModelLoader.boardEndCounter(api(t), File(dir, "board-end-counter"))
        val first = assertIs<ModelLoadResult.Loaded>(l.load())
        assertEquals("timbereye-board-end-counter", first.descriptor.id)
        assertEquals(sha, first.descriptor.sha256)
        assertTrue(first.file.path.contains("board-end-counter"))
        val again = assertIs<ModelLoadResult.Loaded>(l.load())
        assertTrue(again.fromCache)
        assertEquals(3, t.requests.size, "not downloaded again")
        assertTrue(t.requests.all { it.url.contains("/models/board-end-counter") || it.url.startsWith("https://dl.example/") })
    }

    @Test
    fun aBadHashKeepsNothingAndNoCounterIsNotAnError() {
        val bad = ScriptedTransport.of(ScriptedTransport.json(200, modelJson("0".repeat(64))), { HttpResponse(200, emptyMap(), bytes) })
        runCatching { DetectorModelLoader.boardEndCounter(api(bad), File(dir, "c")).load() }
        assertTrue(File(dir, "c").walkTopDown().none { it.isFile })
        val none = ScriptedTransport.of(ScriptedTransport.error(503, "model_unavailable"))
        assertIs<ModelLoadResult.NoModelAvailable>(DetectorModelLoader.boardEndCounter(api(none), File(dir, "d")).load())
        assertEquals(1, none.requests.size)
    }
}
