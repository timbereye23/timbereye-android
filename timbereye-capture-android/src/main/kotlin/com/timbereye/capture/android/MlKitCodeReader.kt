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
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * The payloads of any barcode or QR code in a frame, with the same bundled ML Kit model as [MlKitTagReader]
 * (all formats, not only QR). For reading a reference such as a container number from a label or a slip; it
 * has nothing to do with measuring. Blocking: call on the analysis thread.
 */
public class MlKitCodeReader : Closeable {
    private val scanner = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build())

    public fun payloads(buffer: BitmapPixelBuffer): List<String> =
        Tasks.await(scanner.process(InputImage.fromBitmap(buffer.bitmap, 0)), 5, TimeUnit.SECONDS).mapNotNull { it.rawValue?.trim()?.ifEmpty { null } }

    override fun close() {
        scanner.close()
    }
}
