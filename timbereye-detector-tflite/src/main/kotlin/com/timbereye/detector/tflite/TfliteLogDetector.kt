// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.detector.tflite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import com.timbereye.api.ModelLoadResult
import com.timbereye.capture.LogBox
import com.timbereye.capture.LogDetector
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.android.BitmapPixelBuffer
import com.timbereye.device.DetectionDecoder
import com.timbereye.device.DetectorOutputSpec
import com.timbereye.device.Letterbox
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * A [LogDetector] over a TensorFlow Lite model file obtained through `DetectorModelLoader`
 * (`platform=android`, format `tflite`; SHA-256 verified before this class sees it). No model is
 * bundled. Preprocessing follows the model's sidecar `<model>.spec.json` (written by the loader from the
 * server's `layout`):
 *  - [DetectorOutputSpec.InputConvention.LETTERBOX_114] (`timbereye-log-detector` 1.0.0): aspect kept, the
 *    longer side resized to the input (bilinear), centred on grey 114, as the log detector release
 *    and the iPhone feed it; boxes are mapped back through [Letterbox];
 *  - the stretch conventions (no sidecar, or older models): the whole detector-space buffer stretched to
 *    the input size (`.scaleFill`) and, under [DetectorOutputSpec.InputConvention.IOS_SCALE_FILL_DOWN_MIRRORED],
 *    flipped vertically as Vision's `.downMirrored` does.
 * RGB scaled to [0, 1] (float input). Decoding and NMS are [DetectionDecoder] (confidence 0.25, IoU 0.45),
 * unit-tested on the JVM, as is the letterbox geometry.
 *
 * XNNPACK CPU path, [threads] threads; no NNAPI or GPU delegate (to be allowed per device after field
 * measurement). One call at a time (the analysis thread); not thread-safe.
 */
public class TfliteLogDetector private constructor(
    private val interpreter: Interpreter,
    override val model: ModelDescriptor,
    private val spec: DetectorOutputSpec,
) : LogDetector<BitmapPixelBuffer>, Closeable {
    private val inputTensor = interpreter.getInputTensor(0)
    private val inputShape = inputTensor.shape() // [1, h, w, 3] (NHWC)
    private val inH = inputShape[1]
    private val inW = inputShape[2]
    private val floatInput = inputTensor.dataType() == DataType.FLOAT32
    private val input: ByteBuffer = ByteBuffer.allocateDirect(inW * inH * 3 * (if (floatInput) 4 else 1)).order(ByteOrder.nativeOrder())
    private val outShape = interpreter.getOutputTensor(0).shape()
    private val output = FloatArray(outShape.fold(1) { a, b -> a * b })
    private val outBuffer = ByteBuffer.allocateDirect(output.size * 4).order(ByteOrder.nativeOrder())
    private val scaled = Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(inW * inH)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun detect(frame: BitmapPixelBuffer): List<LogBox> {
        val src = frame.bitmap
        var letterbox: Letterbox? = null
        if (spec.inputConvention == DetectorOutputSpec.InputConvention.LETTERBOX_114) {
            val lb = Letterbox(src.width, src.height, inW, inH)
            letterbox = lb
            val pad = Letterbox.PAD_VALUE
            scaled.eraseColor(Color.rgb(pad, pad, pad))
            // A pixel-aligned destination: the resized image covers exactly [pad, pad + resized), as PIL's paste.
            val dst = Rect(lb.padX, lb.padY, lb.padX + lb.resizedWidth, lb.padY + lb.resizedHeight)
            Canvas(scaled).drawBitmap(src, null, dst, paint)
        } else {
            val m = Matrix()
            m.postScale(inW.toFloat() / src.width, inH.toFloat() / src.height)
            if (spec.inputConvention == DetectorOutputSpec.InputConvention.IOS_SCALE_FILL_DOWN_MIRRORED) {
                m.postScale(1f, -1f)
                m.postTranslate(0f, inH.toFloat())
            }
            Canvas(scaled).drawBitmap(src, m, paint)
        }
        scaled.getPixels(pixels, 0, inW, 0, 0, inW, inH)
        input.rewind()
        for (p in pixels) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (floatInput) {
                input.putFloat(r / 255f); input.putFloat(g / 255f); input.putFloat(b / 255f)
            } else {
                input.put(r.toByte()); input.put(g.toByte()); input.put(b.toByte())
            }
        }
        input.rewind()
        outBuffer.rewind()
        interpreter.run(input, outBuffer)
        outBuffer.rewind()
        outBuffer.asFloatBuffer().get(output)
        return DetectionDecoder.decode(output, outShape, spec, inW, inH, letterbox = letterbox)
    }

    override fun close() {
        interpreter.close()
        scaled.recycle()
    }

    public companion object {
        /**
         * Opens a loaded model, or returns null for "no detector available" (the server's 501 today, or
         * no verified cached model offline): the designed tag-only state. The output layout comes from
         * an optional sidecar `<model>.spec.json` next to the file, else the YOLOv5-style defaults.
         */
        public fun open(result: ModelLoadResult, threads: Int = 2): TfliteLogDetector? {
            val loaded = result as? ModelLoadResult.Loaded ?: return null
            return open(loaded.file, loaded.descriptor, threads)
        }

        public fun open(file: File, descriptor: ModelDescriptor, threads: Int = 2): TfliteLogDetector {
            val buffer = map(file)
            val options = Interpreter.Options().setNumThreads(threads)
            return TfliteLogDetector(Interpreter(buffer, options), descriptor, readSpec(File(file.path + ".spec.json")))
        }

        private fun map(file: File): MappedByteBuffer = FileInputStream(file).use { s ->
            s.channel.map(FileChannel.MapMode.READ_ONLY, 0, s.channel.size())
        }

        /**
         * `{"layout": "anchors_by_attributes", "box_format": "center_size", "objectness": true, "coordinates": "input_pixels", "labels": ["log"], "input": "letterbox_114"}`.
         * No sidecar: the defaults. Unknown values fall back per key, never throw ([DetectorOutputSpec.parse]).
         */
        public fun readSpec(file: File): DetectorOutputSpec {
            if (!file.isFile) return DetectorOutputSpec()
            return DetectorOutputSpec.parse(file.readText(Charsets.UTF_8))
        }
    }
}
