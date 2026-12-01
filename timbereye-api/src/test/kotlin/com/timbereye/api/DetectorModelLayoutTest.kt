// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.json.Json
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `timbereye-log-detector` 1.0.0 as `GET /models/detector?platform=android` serves it: layout, thresholds, 503 `model_unavailable`. */
class DetectorModelLayoutTest {
    private lateinit var dir: File

    @BeforeTest fun setUp() { dir = Files.createTempDirectory("te-model-layout-").toFile() }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private val bytes = ByteArray(5000) { (it % 251).toByte() }
    private val sha = bytes.sha256Hex()
    private val layout = """{"layout":"anchors_by_attributes","box_format":"center_size","objectness":true,"coordinates":"input_pixels","labels":["log"],"input":"letterbox_114","input_range":"rgb_0_1"}"""

    private fun modelJson(withLayout: Boolean = true, size: String = "5000") =
        """{"object":"model","id":"timbereye-log-detector","version":"1.0.0","platform":"android","format":"tflite","size_bytes":$size,"sha256":"$sha","licence":"Apache-2.0",""" +
            """"input_size":{"width":960,"height":960},"download_url":"https://dl.example/m","download_url_expires_at":"2026-11-22T10:00:00Z"""" +
            (if (withLayout) ""","layout":$layout,"preprocessing":{"resize":"letterbox","pad_value":114,"color":"rgb","pixel_range":"0_1"},"thresholds":{"nms_confidence":0.25,"nms_iou":0.45,"recommended_confidence":0.5},"variant":"960"""" else "") +
            "}"

    private fun api(t: HttpTransport) = TimbereyeApi(t, TokenProvider { "tok" }, ApiOptions(baseUrl = "https://api.example/v1", sleeper = RecordingSleeper(), random = { 1.0 }))
    private fun loader(t: HttpTransport) = DetectorModelLoader(api(t), File(dir, "cache"))
    private fun bin(): () -> HttpResponse = { HttpResponse(200, emptyMap(), bytes) }
    private fun sidecar(model: File) = File(model.path + ".spec.json")

    @Test
    fun theNewFieldsParseAndTheVariantIsNeverAskedFor() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()))
        val m = api(t).getDetectorModel()
        assertEquals("letterbox_114", m.layout!!["input"])
        assertEquals(listOf("log"), m.layout!!["labels"])
        assertEquals(114L, m.preprocessing!!["pad_value"])
        assertEquals(DetectorThresholds(0.25, 0.45, 0.5), m.thresholds)
        assertEquals("960", m.variant)
        assertEquals(960, m.inputWidth)
        assertEquals("https://api.example/v1/models/detector?platform=android", t.requests.single().url, "no variant=640: always the 960 build")
        // Today's response without the new fields still parses.
        val old = api(ScriptedTransport.of(ScriptedTransport.json(200, modelJson(withLayout = false)))).getDetectorModel()
        assertNull(old.layout)
        assertNull(old.thresholds)
        assertNull(old.variant)
    }

    @Test
    fun theLayoutIsWrittenAsTheSidecarNextToTheVerifiedModel() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()), bin())
        val r = assertIs<ModelLoadResult.Loaded>(loader(t).load())
        val side = sidecar(r.file)
        assertTrue(side.isFile, "<model>.spec.json")
        assertEquals(Json.parse(layout), Json.parse(side.readText()), "exactly the server's layout object")
        assertTrue(r.file.parentFile.listFiles()!!.none { it.name.contains(".tmp-") }, "no temporary file left")
    }

    @Test
    fun noLayoutNoSidecarAndACachedModelGetsTheLayoutLater() {
        val t = ScriptedTransport.of(
            ScriptedTransport.json(200, modelJson(withLayout = false)), bin(),
            ScriptedTransport.json(200, modelJson(withLayout = true)),
        )
        val l = loader(t)
        val first = assertIs<ModelLoadResult.Loaded>(l.load())
        assertFalse(sidecar(first.file).isFile, "no layout sent: the reader's defaults")
        val again = assertIs<ModelLoadResult.Loaded>(l.load())
        assertTrue(again.fromCache)
        assertEquals(Json.parse(layout), Json.parse(sidecar(again.file).readText()))
        assertEquals(3, t.requests.size, "not downloaded again")
    }

    @Test
    fun aBadHashWritesNoSidecar() {
        val bad = modelJson().replace(sha, "0".repeat(64))
        val t = ScriptedTransport.of(ScriptedTransport.json(200, bad), bin())
        runCatching { loader(t).load() }
        assertTrue(File(dir, "cache").walkTopDown().none { it.isFile }, "nothing kept: no model, no sidecar")
    }

    @Test
    fun model503UnavailableIsNoModelAndIsNotRetried() {
        val t = ScriptedTransport.of(ScriptedTransport.error(503, "model_unavailable"))
        assertIs<ModelLoadResult.NoModelAvailable>(loader(t).load())
        assertEquals(1, t.requests.size, "503 model_unavailable is not retried")
        // Any other 503 is still an outage: retried, then unavailable.
        val outage = ScriptedTransport.of(ScriptedTransport.error(503, "service_unavailable"), ScriptedTransport.error(503, "service_unavailable"), ScriptedTransport.error(503, "service_unavailable"))
        assertIs<ModelLoadResult.Unavailable>(loader(outage).load())
        assertEquals(3, outage.requests.size)
        assertFalse(shouldRetryStatus(503, "model_unavailable"))
        assertTrue(shouldRetryStatus(503, null))
    }

    @Test
    fun theDownloadReportsItsProgressOnlyWhenItDownloads() {
        val seen = ArrayList<Double?>()
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()), bin(), ScriptedTransport.json(200, modelJson()))
        val l = loader(t)
        l.load { seen += it }
        assertEquals(0.0, seen.first())
        assertEquals(1.0, seen.last())
        assertTrue(seen.zipWithNext().all { (a, b) -> a!! < b!! }, "rising: $seen")
        seen.clear()
        l.load { seen += it }
        assertTrue(seen.isEmpty(), "a cached model downloads nothing")
        // No size_bytes: no fraction.
        val unknown = ArrayList<Double?>()
        val t2 = ScriptedTransport.of(ScriptedTransport.json(200, modelJson(size = "null")), bin())
        DetectorModelLoader(api(t2), File(dir, "cache2")).load { unknown += it }
        assertEquals(listOf<Double?>(null), unknown)
    }
}
