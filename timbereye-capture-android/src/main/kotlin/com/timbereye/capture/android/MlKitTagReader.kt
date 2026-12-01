// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.android

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.timbereye.capture.TagRead
import com.timbereye.device.BufferSize
import com.timbereye.device.MlKitCornerMapping
import com.timbereye.device.PixelPoint
import com.timbereye.device.QuarterTurn
import com.timbereye.device.RawBarcodeSink
import com.timbereye.device.TagReader
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * QR tags with ML Kit's bundled barcode model (`com.google.mlkit:barcode-scanning`), QR format only.
 * The buffer is handed over with rotation 0, so ML Kit's corner points are pixels of exactly that
 * detector-space buffer whatever ML Kit does with rotations; [MlKitCornerMapping] then labels them in
 * the iPhone's convention. Blocking: call on the analysis thread, never the main thread.
 */
public class MlKitTagReader : TagReader<BitmapPixelBuffer>, Closeable {
    private val scanner = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())

    /** Debug trace hook: receives every raw observation before mapping. */
    @Volatile
    public var rawSink: RawBarcodeSink? = null

    /** Step label for [rawSink] (0 = analysis frame, 2 = final crop). */
    @Volatile
    public var step: Int = 0

    override fun read(buffer: BitmapPixelBuffer): List<TagRead> {
        val size = BufferSize(buffer.width, buffer.height)
        return raw(buffer).mapNotNull { b ->
            val corners = b.cornerPoints?.map { PixelPoint(it.x.toDouble(), it.y.toDouble()) }
            rawSink?.barcode(step, size, QuarterTurn.R0, b.rawValue, corners, b.boundingBox?.let { listOf(it.left, it.top, it.right, it.bottom) })
            MlKitCornerMapping.toTagRead(b.rawValue, corners, size, QuarterTurn.R0)
        }
    }

    /** Raw payloads (pairing codes). */
    public fun payloads(buffer: BitmapPixelBuffer): List<String> = raw(buffer).mapNotNull { it.rawValue }

    private fun raw(buffer: BitmapPixelBuffer): List<Barcode> =
        Tasks.await(scanner.process(InputImage.fromBitmap(buffer.bitmap, 0)), TIMEOUT_SECONDS, TimeUnit.SECONDS)

    override fun close() {
        scanner.close()
    }

    private companion object {
        const val TIMEOUT_SECONDS = 5L
    }
}
