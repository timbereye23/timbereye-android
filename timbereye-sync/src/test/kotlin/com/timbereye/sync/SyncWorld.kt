// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.api.ApiOptions
import com.timbereye.api.HttpTransport
import com.timbereye.api.ResumableUploader
import com.timbereye.api.RetryPolicy
import com.timbereye.api.Sleeper
import com.timbereye.api.TimbereyeApi
import com.timbereye.api.TokenProvider
import com.timbereye.capture.DetectedLog
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.LocationFix
import com.timbereye.capture.LogEstimate
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.PixelSize
import com.timbereye.capture.QRCountIntent
import com.timbereye.capture.QRScaleEstimator
import com.timbereye.capture.TagRead
import java.io.File
import java.nio.file.Files

class TestClock(var now: Long = 1_795_000_000_000L) {
    fun advance(seconds: Long) { now += seconds * 1000 }
    fun read(): Long = now
}

class NoSleep : Sleeper {
    val sleeps = ArrayList<Long>()
    override fun sleep(millis: Long) { sleeps += millis }
}

/** One temporary journal directory with builders for the scans the sync tests need. */
class SyncWorld(val clock: TestClock = TestClock()) {
    val root: File = Files.createTempDirectory("te-sync-").toFile()
    val sleeper = NoSleep()
    var token = "good-1"
    val tokenAsks = ArrayList<Boolean>()
    /** What the token provider returns; the test changes it to model a host that mints a fresh token. */
    var mint: (Boolean) -> String = { refresh -> if (refresh) "good-2" else token }

    fun journal(): Journal = Journal(root, clock::read)

    fun cleanup() { root.deleteRecursively() }

    fun jpeg(n: Int, seed: Int = 1): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(n) { ((it * seed) % 251).toByte() }

    fun estimate(payload: String): LogEstimate {
        val tag = TagRead(payload, topLeft = NormalizedPoint(0.45, 0.55), topRight = NormalizedPoint(0.55, 0.55), bottomRight = NormalizedPoint(0.55, 0.45), bottomLeft = NormalizedPoint(0.45, 0.45))
        return QRScaleEstimator.estimate(DetectedLog(NormalizedRect(0.1, 0.1, 0.8, 0.78), PixelSize(900.0, 900.0)), tag)
    }

    val detector = ModelDescriptor("log-detector", "2.1.0", "a".repeat(64), "Apache-2.0")
    val fix = LocationFix(-0.8037, 11.6094, 5.0, 1_795_000_000_100L)

    /**
     * A `qr_scale` scan: a 600 kB group frame with GPS (session, two chunks), a small group image
     * (multipart), and [items] items. Every crop is small and goes by multipart with its GPS, source
     * and region, except item 1, whose 300 kB crop is over 256 KiB and goes by session.
     */
    fun qrScaleScan(j: Journal, items: Int = 3, withImages: Boolean = true): String {
        val scan = j.createScan(ScanDraft(ScanMethod.QR_SCALE, groupId = "grp_7QxV3m", attributes = ItemAttributes("PINE_TAEDA", 11.8, null), location = fix, detector = detector, appVersion = "1.4.2", metadata = mapOf("yard_row" to "4"), device = DeviceInfo("android", "Tecno Spark 10", "Android 13")))
        val id = scan.clientId
        var frame: String? = null
        if (withImages) {
            frame = j.addGroupImage(id, ImageDraft(jpeg(600_000, 3), 4000, 3000, ImageKind.FRAME, location = fix))
            j.addGroupImage(id, ImageDraft(jpeg(900, 5), 640, 480, ImageKind.LOAD_FACE))
        }
        for (i in 0 until items) {
            val e = estimate("TE-$i")
            val img = if (!withImages) null else if (i == 0) ImageDraft(jpeg(300, 7), 600, 600, ImageKind.LOG_END)
            else ImageDraft(jpeg(if (i == 1) 300_000 else 400 + i, 9), 600, 600, ImageKind.LOG_END, sourceImageClientId = frame, region = NormalizedRect(0.1, 0.1, 0.2, 0.2), location = fix)
            j.addItem(id, ItemDraft.of(e, ItemAttributes("PINE_TAEDA", 11.8, "B")), img)
        }
        j.endScan(id)
        return id
    }

    fun qrCountScan(j: Journal, tags: Int = 3): String {
        val scan = j.createScan(ScanDraft(ScanMethod.QR_COUNT, intent = QRCountIntent.VERIFY, groupId = "grp_7QxV3m"))
        j.addGroupImage(scan.clientId, ImageDraft(jpeg(2000, 2), 1000, 800, ImageKind.PILE, location = fix))
        j.recordObservations(scan.clientId, List(tags) { "TE-$it" })
        j.endScan(scan.clientId)
        return scan.clientId
    }

    fun photoCountScan(j: Journal, bigFrame: Boolean = true): String {
        val scan = j.createScan(ScanDraft(ScanMethod.PHOTO_COUNT, groupId = "grp_7QxV3m"))
        j.addGroupImage(scan.clientId, ImageDraft(jpeg(if (bigFrame) 300_000 else 3000, 4), 1000, 800, ImageKind.LOAD_FACE, location = fix, detections = listOf(JournalDetection(listOf(0.1, 0.1, 0.2, 0.2), 0.9), JournalDetection(listOf(0.5, 0.5, 0.1, 0.1), null))))
        j.endScan(scan.clientId)
        return scan.clientId
    }

    fun engine(
        j: Journal, transport: HttpTransport, config: SyncConfig = SyncConfig(), connectivity: Connectivity = Connectivity.ALWAYS_ONLINE,
        listener: SyncListener? = null, retry: RetryPolicy = RetryPolicy(), random: () -> Double = { 1.0 },
    ): SyncEngine {
        val api = TimbereyeApi(
            transport, TokenProvider { refresh -> tokenAsks += refresh; mint(refresh) },
            ApiOptions(baseUrl = "https://api.example/v1", retry = retry, sleeper = sleeper, random = random, clock = clock::read),
        )
        return SyncEngine(j, api, ResumableUploader(transport, retry, sleeper, random), connectivity, config, listener, clock::read, random)
    }
}
