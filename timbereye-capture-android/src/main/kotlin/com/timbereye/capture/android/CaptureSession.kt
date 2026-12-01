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
import android.graphics.Matrix
import com.timbereye.capture.CenterLogSelector
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.LogDetector
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.QRCountIntent
import com.timbereye.capture.QRTagScale
import com.timbereye.capture.TagRead
import com.timbereye.device.CaptureCoordinator
import com.timbereye.device.CaptureOutcome
import com.timbereye.device.CaptureTrace
import com.timbereye.device.CoordinatorState
import com.timbereye.device.FrameGeometry
import com.timbereye.device.GroupPhotoJpegPolicy
import com.timbereye.device.JournalCaptureStore
import com.timbereye.device.QRScalePipeline
import com.timbereye.device.StoragePolicy
import com.timbereye.device.TagTargeting
import com.timbereye.device.TraceCollector
import com.timbereye.device.UploadJpegPolicy
import com.timbereye.device.toUpright
import com.timbereye.sync.ImageDraft
import com.timbereye.sync.ImageKind
import com.timbereye.sync.Journal
import com.timbereye.sync.JournalDetection
import com.timbereye.sync.JournalGroupRef
import com.timbereye.sync.ScanDraft
import com.timbereye.sync.ScanMethod
import java.security.MessageDigest
import java.util.concurrent.Executors

/** The three tag-oriented modes of spec 4.7. */
public enum class CaptureMode(public val method: ScanMethod) {
    QR_SCALE(ScanMethod.QR_SCALE), QR_COUNT(ScanMethod.QR_COUNT), PHOTO_COUNT(ScanMethod.PHOTO_COUNT)
}

/** Everything the capture screen draws. Detector-space coordinates; the UI maps them with PreviewMapping. */
public data class SessionUiState(
    val mode: CaptureMode,
    val intent: QRCountIntent?,
    val detectorAvailable: Boolean,
    val scanning: Boolean = false,
    val targeting: TagTargeting.Feedback? = null,
    val visibleTags: List<TagRead> = emptyList(),
    val frame: FrameGeometry? = null,
    val coordinator: CoordinatorState = CoordinatorState.Idle,
    val lastOutcome: CaptureOutcome? = null,
    val lastFailure: QRScalePipeline.Failure? = null,
    val hasLocation: Boolean = false,
    val busy: Boolean = false,
)

/**
 * The capture loop of one screen: analysis frames in, engine and coordinator, journal, sync hand-off.
 *
 * - QR scale: tags are read on every frame for targeting; while scanning and when a detector is loaded,
 *   each frame goes through [QRScalePipeline] (detect, double zoom, tag in the final crop, estimate).
 *   An accepted estimate is journalled with its upright crop, JPEG-encoded under
 *   [UploadJpegPolicy.IOS_PARITY_LOWEST_QUALITY_TWICE], and only then ticked. Without a detector the
 *   tag is still read, checked head-on and its scale shown, but no diameter exists: the API needs a
 *   device estimate per item and the estimate needs the log box, so nothing is captured (the device notes).
 * - QR count: payloads per frame, deduplicated by `QRCountSession`, journalled, then counted. No anchors.
 * - Photo count: a still on request, with the detector's boxes when a model is loaded.
 *
 * Frames are processed at most every 80 ms (the iPhone's targeting interval). [onState] is called on
 * the analysis or I/O thread.
 */
public class CaptureSession(
    context: Context,
    public val mode: CaptureMode,
    private val intent: QRCountIntent?,
    private val groupId: String?,
    private val attributes: () -> ItemAttributes,
    private val detector: LogDetector<BitmapPixelBuffer>?,
    private val detectorModel: ModelDescriptor?,
    private val location: PlatformLocationProvider,
    private val traces: TraceRecorder?,
    private val appVersion: String?,
    private val onState: (SessionUiState) -> Unit,
    /** The front door's group (`scan.group_ref`, sync protocol 17); null keeps [groupId] alone, as before. */
    private val groupRef: JournalGroupRef? = null,
    /**
     * A journal of the host's own instead of the process's (the demo's throwaway one): captures are written there and
     * nothing is handed to upload. Null (the default): the process's journal, uploaded by the sync worker, as before.
     */
    private val ownJournal: Journal? = null,
) {
    private val app = context.applicationContext
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "timbereye-capture-io") }
    private val reader = MlKitTagReader()
    // The centre-log gate follows the model: 0.50 for timbereye-log-detector 1.x, the legacy 0.55 otherwise.
    private val pipeline = detector?.let { QRScalePipeline(it, reader, selector = CenterLogSelector.forModel(it.model)) }
    private val jpegPolicy = UploadJpegPolicy.IOS_PARITY_LOWEST_QUALITY_TWICE
    private val photoPolicy = GroupPhotoJpegPolicy.QUALITY_85_MAX_2560
    private var lastProcessedNanos = 0L
    private var lastTraceMillis = 0L

    @Volatile
    private var state = SessionUiState(mode, intent, detectorAvailable = detector != null)

    private val coordinator: CaptureCoordinator by lazy {
        val journal = ownJournal ?: TimbereyeAndroid.journal(app)
        CaptureCoordinator(
            JournalCaptureStore(journal) { TimbereyeAndroid.freeBytes(app) }, StoragePolicy(),
            // The demo's journal is never uploaded: no sync is asked for.
            onScanEnded = { if (ownJournal == null) TimbereyeAndroid.scheduler(app).enqueueNow(userInitiated = true) },
            listener = { s -> update { it.copy(coordinator = s, scanning = s is CoordinatorState.Active) } },
        )
    }

    public val current: SessionUiState get() = state

    @Synchronized
    private fun update(change: (SessionUiState) -> SessionUiState) {
        state = change(state)
        onState(state)
    }

    public fun startScan() {
        update { it.copy(busy = true) }
        io.execute {
            val draft = ScanDraft(
                method = mode.method, intent = if (mode == CaptureMode.QR_COUNT) intent ?: QRCountIntent.ADD else null, groupId = groupId,
                attributes = attributes(), location = location.current(), device = TimbereyeAndroid.deviceInfo(), appVersion = appVersion,
                detector = detectorModel,
                metadata = mapOf("jpeg_policy" to if (mode == CaptureMode.PHOTO_COUNT) photoPolicy.raw else jpegPolicy.raw),
                groupRef = groupRef,
            )
            val outcome = coordinator.start(draft)
            update { it.copy(busy = false, lastOutcome = outcome) }
        }
    }

    public fun endScan() {
        update { it.copy(busy = true) }
        io.execute {
            val outcome = coordinator.end()
            update { it.copy(busy = false, lastOutcome = outcome) }
        }
    }

    /** [endScan], waiting for the journal: for a caller that must know the scan is handed to upload (the front door, when the worker leaves the scanner). */
    public fun endScanAndWait(): CaptureOutcome {
        if (state.coordinator !is CoordinatorState.Active || io.isShutdown) return coordinator.end()
        update { it.copy(busy = true) }
        val outcome = io.submit<CaptureOutcome> { coordinator.end() }.get()
        update { it.copy(busy = false, lastOutcome = outcome) }
        return outcome
    }

    /** A worker's correction of a log's species, length or grade in the open scan (blocking, on the capture thread). */
    public fun correct(itemId: String, attributes: ItemAttributes): CaptureOutcome = onIo { coordinator.correct(itemId, attributes) }

    /** A worker's discard of a log in the open scan (blocking, on the capture thread). */
    public fun discard(itemId: String): CaptureOutcome = onIo { coordinator.discard(itemId) }

    private fun onIo(f: () -> CaptureOutcome): CaptureOutcome {
        val outcome = if (io.isShutdown) f() else io.submit<CaptureOutcome> { f() }.get()
        update { it.copy(lastOutcome = outcome) }
        return outcome
    }

    /** Analysis thread. */
    public fun onFrame(frame: AnalysisFrame) {
        if (frame.timestampNanos - lastProcessedNanos < FRAME_INTERVAL_NANOS) return
        lastProcessedNanos = frame.timestampNanos
        val buffer = frame.buffer // a view on the converter's bitmap, valid during this call; never released here
        reader.step = 0
        reader.rawSink = null
        val tags = try {
            reader.read(buffer)
        } catch (e: Exception) {
            emptyList()
        }
        val scanning = state.scanning
        when (mode) {
            CaptureMode.QR_SCALE -> {
                val feedback = TagTargeting.assess(tags, { coordinator.isTagUnused(it) })
                update { it.copy(targeting = feedback, visibleTags = tags, frame = frame.geometry, hasLocation = location.current() != null) }
                if (scanning && pipeline != null) measure(frame)
            }
            CaptureMode.QR_COUNT -> {
                update { it.copy(visibleTags = tags, frame = frame.geometry, hasLocation = location.current() != null) }
                if (scanning && tags.isNotEmpty()) {
                    val outcome = coordinator.acceptTags(tags.map { it.payload })
                    if (outcome != null) update { it.copy(lastOutcome = outcome) }
                }
            }
            CaptureMode.PHOTO_COUNT -> update { it.copy(visibleTags = tags, frame = frame.geometry, hasLocation = location.current() != null) }
        }
    }

    private fun measure(frame: AnalysisFrame) {
        val p = pipeline ?: return
        val collector = traces?.let { TraceCollector(frame.geometry, mode.method.raw, mapOf("model" to TimbereyeAndroid.deviceInfo().model.orEmpty())) }
        reader.step = 2
        reader.rawSink = collector
        val result = try {
            p.measure(frame.buffer, collector ?: com.timbereye.device.MeasurementObserver.NONE)
        } catch (e: Exception) {
            return
        } finally {
            reader.rawSink = null
        }
        when (result) {
            is QRScalePipeline.Result.Failed -> {
                update { it.copy(lastFailure = result.failure) }
                if (collector != null && result.failure.ordinal >= QRScalePipeline.Failure.NO_TAG.ordinal) maybeTrace(collector, frame, result, null)
            }
            is QRScalePipeline.Result.Measured -> {
                val payload = result.estimate.tag?.payload
                if (payload != null && !coordinator.isTagUnused(payload)) {
                    result.finalCrop.release()
                    return
                }
                val crop = result.finalCrop as BitmapPixelBuffer
                var upright: Bitmap? = null
                try {
                    upright = crop.uprightCopy()
                    val jpeg = jpegPolicy.encode(AndroidJpegCodec, upright)
                    val image = ImageDraft(jpeg, upright.width, upright.height, ImageKind.LOG_END, location = location.current())
                    val outcome = coordinator.acceptMeasurement(result.estimate, attributes(), image)
                    update { it.copy(lastOutcome = outcome, lastFailure = null) }
                    if (collector != null) {
                        val upload = CaptureTrace.Upload("upload.jpg", sha256(jpeg), jpeg.size, upright.width, upright.height, jpegPolicy.raw)
                        record(collector, frame, result, upload, jpeg)
                    }
                } finally {
                    upright?.recycle()
                    crop.release()
                }
            }
        }
    }

    private fun maybeTrace(collector: TraceCollector, frame: AnalysisFrame, result: QRScalePipeline.Result, upload: CaptureTrace.Upload?) {
        val now = System.currentTimeMillis()
        if (now - lastTraceMillis < 2_000) return
        record(collector, frame, result, upload, null)
    }

    private fun record(collector: TraceCollector, frame: AnalysisFrame, result: QRScalePipeline.Result, upload: CaptureTrace.Upload?, jpeg: ByteArray?) {
        val t = traces ?: return
        lastTraceMillis = System.currentTimeMillis()
        try {
            val trace = collector.build("frame.png", detectorModel?.reference, result, upload, tagSideCm = QRTagScale.LEGACY_TAG_SIDE_CM)
            t.record("capture-${lastTraceMillis}", trace, frame.bitmap, jpeg)
        } catch (e: Exception) {
            android.util.Log.w("Timbereye", "trace not recorded", e)
        }
    }

    /** Photo count: a still, boxes if a detector is loaded, journalled as a group image. */
    public fun capturePhoto(camera: CameraController) {
        update { it.copy(busy = true) }
        camera.takeGroupPhoto(photoPolicy) { r ->
            io.execute {
                val outcome = r.fold(
                    onSuccess = { photo ->
                        val detections = detector?.let { runCatching { detectOnUpright(it, photo.jpeg) }.getOrNull() }
                        coordinator.acceptGroupImage(ImageDraft(photo.jpeg, photo.width, photo.height, ImageKind.LOAD_FACE, location = location.current(), detections = detections))
                    },
                    onFailure = { CaptureOutcome.WriteFailed(it.message ?: "camera error") },
                )
                update { it.copy(busy = false, lastOutcome = outcome) }
            }
        }
    }

    private fun detectOnUpright(d: LogDetector<BitmapPixelBuffer>, jpeg: ByteArray): List<JournalDetection> {
        val upright = AndroidJpegCodec.decode(jpeg)
        val m = Matrix().apply { postRotate(-90f) }
        val det = Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, m, false)
        upright.recycle()
        val buffer = BitmapPixelBuffer(det)
        try {
            return d.detect(buffer).filter { it.label == "log" }.map { box ->
                val r = box.rect.toUpright()
                JournalDetection(listOf(r.x, r.y, r.width, r.height), box.confidence.toDouble())
            }
        } finally {
            buffer.release()
        }
    }

    public fun close() {
        io.execute { reader.close() }
        io.shutdown()
    }

    private fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private companion object {
        const val FRAME_INTERVAL_NANOS = 80_000_000L
    }
}
