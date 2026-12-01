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
import android.graphics.BitmapFactory
import com.timbereye.api.DetectorModelLoader
import com.timbereye.api.ModelLoadResult
import com.timbereye.capture.ModelDescriptor
import com.timbereye.device.BoardEndCounter
import com.timbereye.device.BoardEndProgress
import com.timbereye.device.BoardEndProposal
import com.timbereye.device.BoardEndRecipeRunner
import com.timbereye.device.BoardEndTileModel
import com.timbereye.device.BoardEndTileOutput
import com.timbereye.device.RgbImage
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * The lumber board-end counter (`timbereye-board-end-counter`, a preview) over TensorFlow Lite: the fp16 file obtained
 * through [DetectorModelLoader.boardEndCounter] (SHA-256 verified, cached; never bundled), loaded on first use, then the
 * whole recipe on each photo ([BoardEndRecipeRunner]: the photo resized to a 2048 long side as the reference resizes it,
 * four letterboxed 960 tiles, NMS app side with room for 2,000 boxes a tile, core ownership, τ, the strap merge and the
 * automatic region). Input `[1, 960, 960, 3]` float32 RGB 0…1; output `[1, 18900, 6]`.
 *
 * Null from [propose], never a made-up count, when the server offers no counter, the download fails, the file does not
 * open or the photo does not decode: the worker then taps each board end. XNNPACK CPU path, [threads] threads. Blocking
 * and one photo at a time: call it off the main thread.
 */
public class TfliteBoardEndCounter(
    /** The loader, or null when the SDK is not connected to Timbereye (asked again on the next photo). */
    private val loader: () -> DetectorModelLoader?,
    private val threads: Int = 2,
) : BoardEndCounter, Closeable {
    private val lock = Any()
    private var interpreter: Interpreter? = null
    private var descriptor: ModelDescriptor? = null

    override val modelName: String? get() = synchronized(lock) { descriptor?.let { "${it.id}@${it.version}" } }

    override fun propose(jpeg: ByteArray, progress: (BoardEndProgress) -> Unit): BoardEndProposal? = synchronized(lock) {
        val model = open(progress) ?: return null
        val photo = decode(jpeg) ?: return null
        progress(BoardEndProgress.Counting(0.0))
        val count = runCatching { BoardEndRecipeRunner.count(photo, model) { progress(BoardEndProgress.Counting(it)) } }.getOrNull() ?: return null
        BoardEndProposal.of(count, modelName ?: "unknown")
    }

    /** The interpreter as a tile model, loading (and on first use downloading) the file. */
    private fun open(progress: (BoardEndProgress) -> Unit): BoardEndTileModel? {
        val have = interpreter ?: run {
            val l = loader() ?: return null
            val result = runCatching { l.load { f -> progress(BoardEndProgress.Downloading(f)) } }.getOrNull() as? ModelLoadResult.Loaded ?: return null
            val i = runCatching { Interpreter(map(result.file), Interpreter.Options().setNumThreads(threads)) }.getOrNull() ?: return null
            interpreter = i
            descriptor = result.descriptor
            l.prune(result.descriptor.id, result.descriptor.version)
            i
        }
        return tileModel(have)
    }

    private fun tileModel(i: Interpreter): BoardEndTileModel {
        val shape = i.getOutputTensor(0).shape()
        val out = ByteBuffer.allocateDirect(shape.fold(1) { a, b -> a * b } * 4).order(ByteOrder.nativeOrder())
        val input = ByteBuffer.allocateDirect(i.getInputTensor(0).numBytes()).order(ByteOrder.nativeOrder())
        return BoardEndTileModel { floats ->
            input.rewind()
            input.asFloatBuffer().put(floats)
            input.rewind()
            out.rewind()
            i.run(input, out)
            out.rewind()
            val values = FloatArray(out.capacity() / 4)
            out.asFloatBuffer().get(values)
            BoardEndTileOutput(values, shape)
        }
    }

    override fun close() {
        synchronized(lock) {
            interpreter?.close()
            interpreter = null
        }
    }

    public companion object {
        /** The upright JPEG's pixels at its own size (no density scaling), or null when it does not decode. */
        public fun decode(jpeg: ByteArray): RgbImage? {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
            return try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                RgbImage(bitmap.width, bitmap.height, pixels)
            } finally {
                bitmap.recycle()
            }
        }

        private fun map(file: File) = FileInputStream(file).use { s -> s.channel.map(FileChannel.MapMode.READ_ONLY, 0, s.channel.size()) }
    }
}
