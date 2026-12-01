// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.LogBox
import com.timbereye.capture.LogDetector
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.TagRead
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TraceReplayTest {
    /**
     * Records a capture the way the Android app does (sensor rotation 270, so the frame is rotated into
     * detector space; ML Kit read on the final crop with rotation 0), round-trips the JSON, replays it.
     */
    private fun recordSyntheticTrace(rotation: Int): CaptureTrace {
        val geometry = FrameGeometry(BufferSize(1280, 960), rotation)
        val collector = TraceCollector(geometry, "qr_scale", mapOf("model" to "synthetic"))
        val detector = object : LogDetector<PixelBuffer> {
            override val model = ModelDescriptor("synthetic", "1")
            private var call = 0
            override fun detect(frame: PixelBuffer): List<LogBox> = when (call++) {
                0 -> listOf(LogBox(NormalizedRect(0.41, 0.38, 0.19, 0.26), 0.91f))
                1 -> listOf(LogBox(NormalizedRect(0.079, 0.101, 0.836, 0.797), 0.88f))
                else -> listOf(LogBox(NormalizedRect(0.046, 0.094, 0.949, 0.844), 0.77f))
            }
        }
        // The tag as the phone sees it: ML Kit's raw points in the crop, then the production mapping.
        val tagInCrop = TagRead("TE-4F7K2Q1", "qr", NormalizedPoint(0.461337, 0.550669), NormalizedPoint(0.569861, 0.554615), NormalizedPoint(0.567118, 0.443828), NormalizedPoint(0.457766, 0.440671))
        val reader = TagReader<PixelBuffer> { buffer ->
            val size = BufferSize(buffer.width, buffer.height)
            val raw = MlKitCornerMapping.toMlKitCorners(tagInCrop, size).map { PixelPoint(Math.rint(it.x), Math.rint(it.y)) }
            collector.barcode(2, size, QuarterTurn.R0, tagInCrop.payload, raw, null)
            listOfNotNull(MlKitCornerMapping.toTagRead(tagInCrop.payload, raw, size))
        }
        val frame = FakeBuffer(geometry.detector.width, geometry.detector.height)
        val result = QRScalePipeline(detector, reader).measure(frame, collector)
        assertIs<QRScalePipeline.Result.Measured>(result)
        val upload = CaptureTrace.Upload("upload.jpg", "00", 1234, result.finalCrop.height, result.finalCrop.width, UploadJpegPolicy.IOS_PARITY_LOWEST_QUALITY_TWICE.raw)
        return collector.build("frame.png", "synthetic@1", result, upload, nowMillis = 1_795_000_000_000)
    }

    @Test
    fun aRecordedTraceReplaysCleanlyAfterAJsonRoundTrip() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val trace = CaptureTrace.parse(recordSyntheticTrace(rotation).toJson())
            val report = TraceReplay.replay(trace)
            assertTrue(report.ok, "rotation $rotation: ${report.mismatches}")
            assertTrue(report.checks > 20)
            assertEquals(3, trace.detectorCalls.size)
            assertEquals(2, trace.crops.size)
        }
    }

    @Test
    fun replayCatchesAWrongCornerOrderOrAChangedEngineOutput() {
        val trace = recordSyntheticTrace(90)
        val b = trace.barcodes.single()
        val reversed = trace.copy(barcodes = listOf(b.copy(rawCorners = b.rawCorners!!.reversed())))
        assertTrue(TraceReplay.replay(reversed).mismatches.any { it.startsWith("engine.tag.") })
        val e = trace.engine!!
        val changed = trace.copy(engine = e.copy(metersPerUnit = e.metersPerUnit!! * 1.0001))
        assertTrue(TraceReplay.replay(changed).mismatches.any { it.startsWith("engine.m_per_unit") })
        val crop = trace.crops[0]
        val moved = trace.copy(crops = listOf(crop.copy(crop = crop.crop!!.mapIndexed { i, v -> if (i == 0) v + 1 else v })) + trace.crops.drop(1))
        assertTrue(TraceReplay.replay(moved).mismatches.any { it.startsWith("crops[1]") })
    }

    /**
     * Field traces exported from phones: `./gradlew :timbereye-device:test -Dtimbereye.traces=<dir>`
     * replays every `trace.json` under the directory and fails on any mismatch.
     */
    @Test
    fun fieldTracesReplay() {
        val dir = System.getProperty("timbereye.traces")?.let(::File) ?: return
        val files = dir.walkTopDown().filter { it.name == "trace.json" }.toList()
        var failed = 0
        for (f in files) {
            val report = TraceReplay.replay(CaptureTrace.parse(f.readText()))
            println("TRACE ${f.parentFile.name} checks=${report.checks} mismatches=${report.mismatches.size}")
            report.mismatches.forEach { println("  $it") }
            if (!report.ok) failed++
        }
        println("TRACES replayed=${files.size} failed=$failed")
        assertEquals(0, failed)
    }
}
