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

import com.timbereye.device.CaptureOutcome
import com.timbereye.device.StoragePolicy
import com.timbereye.json.Json
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The scanner's decisions: presets and locks, mode availability, the storage guard, the worker's strings, volume. */
class ScannerTest {
    private val worlds = ArrayList<FrontWorld>()

    private fun world(): FrontWorld = FrontWorld().also { worlds += it }

    @AfterTest
    fun cleanup() = worlds.forEach { it.cleanup() }

    @Test
    fun aPresetStartsTheSpecAndALockKeepsIt() {
        val w = world()
        val g = w.engine.group("r1", null, GroupKind.Container)
        val m = ScannerModel(g, ScannerOptions(spec = LogSpec(5.8, "PIRA"), lockSpec = true), w.engine)
        assertEquals(LogSpec(5.8, "PIRA"), g.spec)
        assertFalse(m.canEditSpec)
        assertEquals("Set by the app", m.specLockText)
        assertFalse(m.setSpec(LogSpec(3.0, "X")))
        assertEquals(LogSpec(5.8, "PIRA"), g.spec)

        // Unlocked, a preset only fills an empty spec: the worker's choice is not overwritten.
        val h = w.engine.group("r2", null, GroupKind.Container)
        h.spec = LogSpec(11.8, "PITA")
        val n = ScannerModel(h, ScannerOptions(spec = LogSpec(5.8, "PIRA")), w.engine)
        assertEquals(LogSpec(11.8, "PITA"), h.spec)
        assertTrue(n.canEditSpec)
        assertTrue(n.setSpec(LogSpec(3.9)))
        assertEquals(LogSpec(3.9), h.spec)
        // A lock overrides even a spec the worker had chosen.
        ScannerModel(h, ScannerOptions(spec = LogSpec(5.8, "PIRA"), lockSpec = true), w.engine)
        assertEquals(LogSpec(5.8, "PIRA"), h.spec)
    }

    @Test
    fun modesAreOfferedInTheAppsOrderEachAvailableOrOffWithTheWorkersLine() {
        val w = world()
        val g = w.engine.group("r", null, GroupKind.Container)
        val m = ScannerModel(g, ScannerOptions(modes = listOf(ScanMode.QrScale, ScanMode.ArScale, ScanMode.QrCount, ScanMode.QrCount, ScanMode.PhotoCount)), w.engine)
        assertEquals(listOf(ScanMode.QrScale, ScanMode.ArScale, ScanMode.QrCount, ScanMode.PhotoCount), m.choices.map { it.mode })
        val byMode = m.choices.associateBy { it.mode }
        assertEquals("Needs the log detector, which this app doesn't use", byMode[ScanMode.QrScale]!!.reason, "no detector asked for")
        assertTrue(byMode[ScanMode.QrScale]!!.developerReason!!.contains("Detector.Download"))
        assertEquals("Not available on this phone", byMode[ScanMode.ArScale]!!.reason)
        assertTrue(byMode[ScanMode.QrCount]!!.isAvailable)
        assertEquals(ScanMode.QrCount, m.mode, "the first available")
        assertFalse(m.select(ScanMode.QrScale))
        assertTrue(m.select(ScanMode.PhotoCount))
        assertEquals(ScanMode.PhotoCount, m.mode)

        w.engine.setDetector(DetectorStatus.Loading)
        assertEquals("Getting ready…", m.choices.first().reason)
        w.engine.setDetector(DetectorStatus.Unavailable("offline"))
        assertEquals("Needs a download — connect to signal", m.choices.first().reason)
        w.engine.setDetector(DetectorStatus.NotPublished)
        assertEquals("Needs the log detector, which the server isn't offering yet", m.choices.first().reason)
        assertTrue(m.choices.first().developerReason!!.contains("501"))
        assertTrue(m.choices.first().developerReason!!.contains("model_unavailable"))
        w.engine.setDetector(DetectorStatus.Ready("detector@1"))
        assertTrue(m.choices.first().isAvailable)
        assertTrue(m.select(ScanMode.QrScale))
        assertEquals("Start scanning", m.startTitle)

        // Only the developer reads the reason; the worker reads the line.
        val info = ModeChoice.evaluate(ScanMode.ArScale, w.engine.detector, w.engine.environment).info
        assertFalse(info.isAvailable)
        assertEquals("Not available on this phone", info.workerMessage)
        assertTrue(info.developerReason!!.contains("ARCore"))
    }

    @Test
    fun everyDetectorStateHasTheIphonesWorkerLine() {
        val env = DeviceEnvironment()
        fun line(d: DetectorStatus) = ModeChoice.evaluate(ScanMode.QrScale, d, env).reason
        assertEquals("Needs the log detector, which this app doesn't use", line(DetectorStatus.Off))
        assertEquals("Getting ready…", line(DetectorStatus.Loading))
        assertEquals("Downloading the log detector… 42 %", line(DetectorStatus.Downloading(0.42)))
        assertEquals("Downloading the log detector… 0 %", line(DetectorStatus.Downloading(0.0)))
        assertEquals("Downloading the log detector… 100 %", line(DetectorStatus.Downloading(1.0)))
        assertEquals("Downloading the log detector…", line(DetectorStatus.Downloading(null)))
        assertEquals("Needs the log detector, which the server isn't offering yet", line(DetectorStatus.NotPublished))
        assertEquals("Needs a download — connect to signal", line(DetectorStatus.Unavailable("offline")))
        assertEquals("Needs a download — connect to signal", line(DetectorStatus.Unavailable("offline", DetectorStatus.Unavailable.Cause.Download)))
        assertEquals("The log detector did not load on this phone", line(DetectorStatus.Unavailable("out of memory", DetectorStatus.Unavailable.Cause.Load)))
        assertNull(line(DetectorStatus.Ready("timbereye-log-detector@1.0.0", 17_200_000)))
        assertTrue(ModeChoice.evaluate(ScanMode.QrScale, DetectorStatus.Ready("timbereye-log-detector@1.0.0"), env).isAvailable)
        for (d in listOf(DetectorStatus.Off, DetectorStatus.Loading, DetectorStatus.Downloading(0.5), DetectorStatus.NotPublished, DetectorStatus.Unavailable("x"))) {
            assertFalse(ModeChoice.evaluate(ScanMode.QrScale, d, env).isAvailable, "$d")
            assertTrue(ModeChoice.evaluate(ScanMode.QrCount, d, env).isAvailable, "counting never needs the detector")
        }
        assertEquals("Not available on this phone", ModeChoice.evaluate(ScanMode.QrScale, DetectorStatus.Loading, DeviceEnvironment(hasCamera = false)).reason)
    }

    @Test
    fun theDetectorCanBeRetriedOnlyAfterItFailedOrWasNotOffered() {
        val w = world()
        var reloads = 0
        assertFalse(w.engine.retryDetector(), "nothing started yet")
        w.engine.detectorReloader = { reloads++; w.engine.setDetector(DetectorStatus.Loading) }
        for (d in listOf(DetectorStatus.Off, DetectorStatus.Loading, DetectorStatus.Downloading(0.1), DetectorStatus.Ready("m@1"))) {
            w.engine.setDetector(d)
            assertFalse(w.engine.retryDetector(), "$d")
        }
        w.engine.setDetector(DetectorStatus.Unavailable("offline"))
        assertTrue(w.engine.retryDetector())
        assertEquals(DetectorStatus.Loading, w.engine.detector)
        w.engine.setDetector(DetectorStatus.NotPublished)
        assertTrue(w.engine.retryDetector())
        assertEquals(2, reloads)
    }

    @Test
    fun noAllowedModeBlocksStartWithTheWorkersLine() {
        val w = world()
        val g = w.engine.group("r", null, GroupKind.Container)
        val m = ScannerModel(g, ScannerOptions(modes = listOf(ScanMode.ArScale)), w.engine)
        assertNull(m.mode)
        assertEquals(TimbereyeProblem.ModeUnavailable(ScanMode.ArScale, "Not available on this phone"), m.blocker)
        val none = ModeChoice.evaluate(ScanMode.QrCount, DetectorStatus.Off, DeviceEnvironment(hasCamera = false))
        assertEquals("Not available on this phone", none.reason)
        w.camera = CameraAccess.Denied
        val c = ScannerModel(w.engine.group("r2", null, GroupKind.Container), ScannerOptions(), w.engine)
        assertEquals(TimbereyeProblem.CameraDenied, c.blocker)
        assertEquals("Turn on camera access for this app in Settings to scan.", TimbereyeProblem.CameraDenied.message)
    }

    @Test
    fun theStorageGuardIsTheCoordinatorsOwnAndUnchanged() {
        // The numbers the front door specification states, held by the existing StoragePolicy.
        val policy = StoragePolicy()
        assertEquals(64L * 1024 * 1024, policy.reserveBytes)
        assertEquals(256L * 1024 * 1024, policy.lowBytes)
        assertEquals(256L * 1024, policy.manifestAllowanceBytes)
        assertEquals(policy, FrontEngine.STORAGE)

        val w = world()
        val g = w.engine.group("r", null, GroupKind.Container)
        val m = ScannerModel(g, ScannerOptions(), w.engine)
        val p = w.pass(g)
        assertIs<CaptureOutcome.Accepted>(p.tags("A"))
        w.free = 200L * 1024 * 1024
        assertEquals("Phone storage is low.", m.storageLowLine)
        assertNull(m.blocker)
        // Below the reserve plus the manifest allowance: refused before anything is written, nothing counted.
        w.free = 64L * 1024 * 1024 + 100
        assertIs<CaptureOutcome.StorageFull>(p.tags("B"))
        assertEquals(listOf("A"), g.logs.map { it.tag })
        assertEquals(1, w.journal.manifest(p.scanId!!).observations.size)
        w.free = 60L * 1024 * 1024
        assertEquals(TimbereyeProblem.StorageFull, m.blocker)
        assertNull(m.storageLowLine)
        assertEquals("Phone storage is full", TimbereyeProblem.StorageFull.title)
        assertEquals("Nothing was saved. Free some space on this phone to continue scanning.", TimbereyeProblem.StorageFull.message)
    }

    @Test
    fun theHeaderNeverUsesARawIdAsTheTitle() {
        val w = world()
        w.api.online = false
        val named = ScannerModel(w.engine.group("ctr_4821", "MSKU1234567", GroupKind.Container), ScannerOptions(), w.engine)
        assertEquals("MSKU1234567", named.title)
        assertEquals("ctr_4821", named.subtitle)
        assertEquals("Container", named.kindTitle)
        val ref = ScannerModel(w.engine.group("ctr_9", null, GroupKind.TruckLoad), ScannerOptions(), w.engine)
        assertEquals("ctr_9", ref.title)
        assertEquals("Truckload", ref.kindTitle)
        val id = ScannerModel(w.engine.group("grp_7QxV3m"), ScannerOptions(), w.engine)
        assertEquals("Group", id.title)
        assertEquals("grp_7QxV3m", id.subtitle)
        assertNull(id.kindTitle)
    }

    @Test
    fun theTallyAndTheUnitsAreFormattedAsOnTheIphone() {
        val w = world()
        val g = w.engine.group("r", null, GroupKind.Container)
        g.spec = LogSpec(5.8, "PIRA")
        val m = ScannerModel(g, ScannerOptions(units = DisplayUnits.Imperial), w.engine)
        assertEquals("0 logs", m.countText)
        assertEquals("Scanned", m.breakdownText)
        w.pass(g, ScanMode.QrScale).measure("M1")
        w.pass(g, ScanMode.QrCount).tags("M1", "C1", "C2")
        assertEquals("3 logs", m.countText, "a tag measured, then counted, appears once")
        assertEquals("1 measured, 2 counted", m.breakdownText)
        assertEquals("3 logs · 1 measured, 2 counted", m.tallyText)
        assertEquals("19.0 ft", m.length(5.8))
        assertEquals(5.8, m.parseLength("19.0291")!!, 1e-3)
        assertEquals("19.0", m.lengthInput(5.8))
        assertEquals("ft", m.lengthUnit)
        assertEquals("11.8 in", m.diameter(0.3))
        assertEquals("—", m.diameter(null))
        val metric = ScannerModel(g, ScannerOptions(), w.engine)
        assertEquals("5.80 m", metric.length(5.8))
        assertEquals(3.9, metric.parseLength("3,9"))
        assertNull(metric.parseLength("-1"))
        assertEquals("30.0 cm", metric.diameter(0.3))
        val v = g.volume(VolumeRule.Jas)
        assertEquals(1, v.logs)
        assertFalse(v.isFinal)
        assertTrue(v.m3 > 0)
        assertEquals(String.format(java.util.Locale.ROOT, "%.3f m³", v.m3), metric.volumeText(v))
    }

    @Test
    fun jasMatchesTheSharedVectors() {
        val root = Json.parse(File(System.getProperty("timbereye.volumeVectors")).readText()) as Map<*, *>
        var checked = 0
        for (v in root["vectors"] as List<*>) {
            v as Map<*, *>
            val input = (v["normalized_input"] ?: v["input"]) as Map<*, *>
            fun d(k: String) = JasVolume.decimal((input[k] as Number).toDouble())
            val n = JasVolume.normalize(d("short_diameter_cm"), d("long_diameter_cm"), d("length_m"))
            (v["expected_class_cm"] as? Number)?.let { assertEquals(it.toInt(), JasVolume.classCm(n.short, n.long).toInt(), v["id"].toString()) }
            (v["expected"] as? Number)?.let {
                assertEquals(JasVolume.decimal(it.toDouble()).compareTo(JasVolume.volume(n.short, n.long, n.length)), 0, v["id"].toString())
                checked++
            }
            (v["raw_input"] as? Map<*, *>)?.let { raw ->
                val m = JasVolume.volume((raw["short_diameter_cm"] as Number).toDouble() / 100, (raw["long_diameter_cm"] as Number).toDouble() / 100, (raw["length_m"] as Number).toDouble())
                assertEquals(0, JasVolume.decimal((v["expected"] as Number).toDouble()).compareTo(m), "${v["id"]} from the device estimate as uploaded")
            }
        }
        assertTrue(checked >= 10)
        // Diameters in either order; 23.957 / 27.234 cm, 5 m is vector jas-ported-3.
        assertEquals(0, JasVolume.decimal(0.288).compareTo(JasVolume.volume(0.2723426208797409, 0.2395674579714845, 5.0)))
        assertNull(JasVolume.volume(0.3, 0.3, 0.0))
    }

    @Test
    fun theFrontAddsNoMeasurementPathAndWritesNothingOfItsOwnToTheJournal() {
        // A source check, as Swift's: the front never calls the engine's measuring code nor writes captures itself.
        // Captures reach the journal only through the existing CaptureCoordinator (FrontWorld.Pass, the Android scanner).
        val dir = File(System.getProperty("timbereye.frontSources"))
        val sources = dir.walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(sources.size >= 6)
        val forbidden = listOf(
            "QRScalePipeline", "QRScaleEstimator", "QRTagScale", "TagScale", "LogEstimate(", "CenterLogSelector", "DoubleZoom", "CropGeometry",
            "Targeting", ".addItem(", ".addGroupImage(", ".recordObservations(", ".createScan(", "CaptureCoordinator(",
        )
        for (f in sources) {
            val text = f.readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }.joinToString("\n")
            for (word in forbidden) assertFalse(text.contains(word), "${f.name} must not use $word")
        }
    }
}
