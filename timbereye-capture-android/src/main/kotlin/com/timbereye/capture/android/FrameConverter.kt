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
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import androidx.camera.core.ImageProxy
import com.timbereye.device.BufferSize
import com.timbereye.device.FrameGeometry
import java.nio.ByteBuffer

/** One analysis frame in detector orientation. [bitmap] belongs to the converter and is reused: copy it to keep it. */
public class AnalysisFrame(public val bitmap: Bitmap, public val geometry: FrameGeometry, public val timestampNanos: Long) {
    public val buffer: BitmapPixelBuffer get() = BitmapPixelBuffer(bitmap)
}

/**
 * CameraX RGBA_8888 analysis images to ARGB bitmaps in DETECTOR orientation (Orientation.kt): the
 * sensor buffer as is when `rotationDegrees` is 90 (almost every back camera held in portrait), turned
 * by `rotationDegrees - 90` otherwise. Two bitmaps at most are allocated and reused across frames
 * (bounded allocation; no per-frame garbage of 5-11 MB on a 2 GB phone).
 *
 * The colour conversion is CameraX's (libyuv), not Core Image's: pixel values differ from the iPhone's
 * by design and are covered by the trace protocol, not by golden vectors.
 */
public class FrameConverter {
    private var sensorBitmap: Bitmap? = null
    private var detectorBitmap: Bitmap? = null
    private var packed: ByteBuffer? = null
    private var row: ByteArray? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** Converts; the result is valid until the next call. */
    public fun convert(image: ImageProxy): AnalysisFrame {
        val w = image.width
        val h = image.height
        val geometry = FrameGeometry(BufferSize(w, h), image.imageInfo.rotationDegrees)
        val sensor = reuse(sensorBitmap, w, h).also { sensorBitmap = it }
        val plane = image.planes[0]
        val src = plane.buffer
        val rowStride = plane.rowStride
        src.rewind()
        if (rowStride == w * 4 && plane.pixelStride == 4) {
            sensor.copyPixelsFromBuffer(src)
        } else {
            val need = w * h * 4
            val dst = packed?.takeIf { it.capacity() >= need } ?: ByteBuffer.allocateDirect(need).also { packed = it }
            val line = row?.takeIf { it.size >= w * 4 } ?: ByteArray(w * 4).also { row = it }
            dst.clear()
            for (y in 0 until h) {
                src.position(y * rowStride)
                src.get(line, 0, w * 4)
                dst.put(line, 0, w * 4)
            }
            dst.flip()
            sensor.copyPixelsFromBuffer(dst)
        }
        if (geometry.isDetectorNative) return AnalysisFrame(sensor, geometry, image.imageInfo.timestamp)
        val d = geometry.detector
        val out = reuse(detectorBitmap, d.width, d.height).also { detectorBitmap = it }
        Canvas(out).drawBitmap(sensor, matrixOf(geometry), paint)
        return AnalysisFrame(out, geometry, image.imageInfo.timestamp)
    }

    public fun release() {
        sensorBitmap?.recycle()
        detectorBitmap?.recycle()
        sensorBitmap = null
        detectorBitmap = null
        packed = null
    }

    private fun reuse(b: Bitmap?, w: Int, h: Int): Bitmap {
        if (b != null && !b.isRecycled && b.width == w && b.height == h) return b
        b?.recycle()
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    public companion object {
        /** The sensor-to-detector pixel transform as an Android [Matrix] (the same numbers the trace stores). */
        public fun matrixOf(geometry: FrameGeometry): Matrix {
            val v = geometry.sensorToDetectorPixels.toMatrixValues()
            return Matrix().apply { setValues(FloatArray(9) { v[it].toFloat() }) }
        }
    }
}
