// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.timbereye.device.CaptureResolutionPolicy
import com.timbereye.device.GroupPhotoJpegPolicy
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** A still photo turned upright and encoded, plus (optionally) its detector-orientation bitmap for counting. */
public class GroupPhoto(public val jpeg: ByteArray, public val width: Int, public val height: Int, public val rotationDegrees: Int)

/**
 * CameraX for tag capture: Preview for display, ImageAnalysis (RGBA_8888, keep-only-latest, 4:3) for
 * targeting and measurement, ImageCapture for photo count. The back camera only (a mirrored front
 * camera would reverse the tag handedness). The app is locked to portrait and the target rotation is
 * fixed at ROTATION_0, so `rotationDegrees` is the sensor orientation and the mapping in
 * Orientation.kt applies unchanged.
 */
public class CameraController(
    private val context: Context,
    private val sizes: CaptureResolutionPolicy.Sizes,
    private val onFrame: (AnalysisFrame) -> Unit,
) {
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "timbereye-analysis") }
    private val converter = FrameConverter()
    private var provider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null

    @Volatile
    private var stopped = false

    public fun start(owner: LifecycleOwner, previewView: PreviewView, onError: (Throwable) -> Unit) {
        stopped = false
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                val fourByThree = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                fun selector(w: Int, h: Int) = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(fourByThree)
                    .setResolutionStrategy(ResolutionStrategy(Size(w, h), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                    .build()
                val preview = Preview.Builder().setResolutionSelector(selector(1280, 960)).setTargetRotation(Surface.ROTATION_0).build()
                preview.setSurfaceProvider(previewView.surfaceProvider)
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(selector(sizes.analysis.width, sizes.analysis.height))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setTargetRotation(Surface.ROTATION_0)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { image -> analyze(image) }
                val still = sizes.stillMaxLongSide
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(selector(still, still * 3 / 4))
                    .setTargetRotation(Surface.ROTATION_0)
                    .build()
                imageCapture = capture
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, capture)
            } catch (t: Throwable) {
                onError(t)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun analyze(image: ImageProxy) {
        try {
            if (stopped) return
            onFrame(converter.convert(image))
        } catch (t: Throwable) {
            android.util.Log.w("Timbereye", "analysis frame dropped", t)
        } finally {
            image.close()
        }
    }

    /**
     * Takes a still for photo count, decodes it with subsampling so the long side stays at most
     * [policy]'s limit (one 5 MP ARGB bitmap at most, about 20 MB), turns it upright and encodes it.
     */
    public fun takeGroupPhoto(policy: GroupPhotoJpegPolicy, onResult: (Result<GroupPhoto>) -> Unit) {
        val capture = imageCapture ?: return onResult(Result.failure(IllegalStateException("camera not started")))
        capture.takePicture(analysisExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val result = runCatching {
                    val rotation = image.imageInfo.rotationDegrees
                    val buf = image.planes[0].buffer
                    val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    image.close()
                    encodeUpright(bytes, rotation, policy)
                }
                onResult(result)
            }

            override fun onError(exception: ImageCaptureException) {
                onResult(Result.failure(exception))
            }
        })
    }

    public fun stop() {
        stopped = true
        provider?.unbindAll()
        provider = null
        analysisExecutor.execute { converter.release() }
    }

    public fun shutdown() {
        stop()
        analysisExecutor.shutdown()
    }

    public companion object {
        /** Decode subsampled, rotate upright, encode under [policy]. Bounded: never decodes the full sensor size of a 48 MP camera. */
        public fun encodeUpright(jpeg: ByteArray, rotationDegrees: Int, policy: GroupPhotoJpegPolicy): GroupPhoto {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= policy.maxLongSide) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
            var bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: error("could not decode the photo")
            val long = maxOf(bmp.width, bmp.height)
            val m = Matrix()
            if (long > policy.maxLongSide) {
                val s = policy.maxLongSide.toFloat() / long
                m.postScale(s, s)
            }
            if (rotationDegrees != 0) m.postRotate(rotationDegrees.toFloat())
            if (!m.isIdentity) {
                val turned = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                if (turned !== bmp) bmp.recycle()
                bmp = turned
            }
            try {
                val out = AndroidJpegCodec.encode(bmp, policy.quality)
                return GroupPhoto(out, bmp.width, bmp.height, rotationDegrees)
            } finally {
                bmp.recycle()
            }
        }
    }
}
