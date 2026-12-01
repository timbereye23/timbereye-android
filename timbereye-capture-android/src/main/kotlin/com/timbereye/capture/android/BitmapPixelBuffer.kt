// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.android

import android.graphics.Bitmap
import android.graphics.Matrix
import com.timbereye.device.JpegCodec
import com.timbereye.device.PixelBuffer
import java.io.ByteArrayOutputStream

/**
 * A [PixelBuffer] over an ARGB_8888 [Bitmap] in detector orientation. [crop] copies the integer
 * rectangle into a new bitmap (the iPhone's vImage crop); [release] recycles it at once instead of
 * waiting for the collector, which matters on 2 GB phones.
 */
public class BitmapPixelBuffer(bitmap: Bitmap) : PixelBuffer {
    private var bmp: Bitmap? = bitmap

    public val bitmap: Bitmap get() = bmp ?: error("buffer released")

    override val width: Int = bitmap.width
    override val height: Int = bitmap.height

    override fun crop(x: Int, y: Int, width: Int, height: Int): PixelBuffer {
        val src = bitmap
        var out = Bitmap.createBitmap(src, x, y, width, height)
        // createBitmap may return the source itself for a whole-bitmap request; the crop must own its pixels.
        if (out === src) out = src.copy(Bitmap.Config.ARGB_8888, false)
        return BitmapPixelBuffer(out)
    }

    /**
     * The picture as uploaded: the crop turned a quarter clockwise, the engine's upright space
     * (`(x, y) -> (1 - y, x)`, the iPhone's `rotate(.pi / 2)`). The caller recycles the result.
     */
    public fun uprightCopy(): Bitmap {
        val m = Matrix()
        m.postRotate(90f)
        return Bitmap.createBitmap(bitmap, 0, 0, width, height, m, false)
    }

    override fun release() {
        bmp?.recycle()
        bmp = null
    }
}

/** `Bitmap.compress` and `BitmapFactory`: the platform encoder (Skia over libjpeg-turbo), not Apple's. */
public object AndroidJpegCodec : JpegCodec<Bitmap> {
    override fun encode(image: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream(64 * 1024)
        check(image.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "JPEG encoding failed" }
        return out.toByteArray()
    }

    override fun decode(jpeg: ByteArray): Bitmap {
        val opts = android.graphics.BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        return android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: error("JPEG decoding failed")
    }

    override fun release(image: Bitmap) {
        image.recycle()
    }
}
