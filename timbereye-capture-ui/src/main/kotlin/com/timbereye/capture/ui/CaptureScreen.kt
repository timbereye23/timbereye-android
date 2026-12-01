// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.timbereye.capture.android.CaptureMode
import com.timbereye.capture.android.SessionUiState
import com.timbereye.device.CaptureOutcome
import com.timbereye.device.CoordinatorState
import com.timbereye.device.PreviewMapping
import com.timbereye.device.QRScalePipeline
import com.timbereye.device.RefusalReason
import com.timbereye.device.StorageState
import com.timbereye.device.TagTargeting

/** The CameraX preview; [onReady] hands the view to the camera controller once. */
@Composable
public fun CameraPreview(modifier: Modifier = Modifier, onReady: (PreviewView) -> Unit) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                onReady(this)
            }
        },
    )
}

/**
 * Counted-tag markers and the tag being targeted, drawn in 2-D over the preview (no AR anchors).
 * Coordinates come in detector space and go through the engine's upright transform, then
 * [PreviewMapping] (FILL_CENTER). Display only.
 */
@Composable
public fun TagOverlay(state: SessionUiState, modifier: Modifier = Modifier) {
    val frame = state.frame ?: return
    val counted = (state.coordinator as? CoordinatorState.Active)?.countedTags?.toSet() ?: emptySet()
    val targeting = state.targeting
    Canvas(modifier) {
        val mapping = PreviewMapping(frame.upright, size.width.toDouble(), size.height.toDouble())
        // Reticle: the engine's centre window (0.30-0.70 of the frame) where the log end must sit.
        val tl = mapping.toView(com.timbereye.capture.NormalizedPoint(0.30, 0.30))
        val br = mapping.toView(com.timbereye.capture.NormalizedPoint(0.70, 0.70))
        if (state.mode == CaptureMode.QR_SCALE) {
            drawRect(Color.White.copy(alpha = 0.85f), Offset(tl.x.toFloat(), tl.y.toFloat()), androidx.compose.ui.geometry.Size((br.x - tl.x).toFloat(), (br.y - tl.y).toFloat()), style = Stroke(width = 3.dp.toPx()))
        }
        for (tag in state.visibleTags) {
            val pts = tag.uprightCorners.map { mapping.toView(it) }
            val path = Path().apply {
                moveTo(pts[0].x.toFloat(), pts[0].y.toFloat())
                for (p in pts.drop(1)) lineTo(p.x.toFloat(), p.y.toFloat())
                close()
            }
            val color = when {
                tag.payload in counted -> TimbereyeColors.Ok
                state.mode == CaptureMode.QR_SCALE && targeting?.tag?.payload == tag.payload && targeting.status == TagTargeting.Status.TAG_READY -> TimbereyeColors.Ok
                else -> TimbereyeColors.Accent
            }
            if (tag.payload in counted) drawPath(path, color.copy(alpha = 0.35f))
            drawPath(path, color, style = Stroke(width = 4.dp.toPx()))
        }
    }
}

@Composable
public fun CaptureScreen(
    state: SessionUiState,
    onPreviewReady: (PreviewView) -> Unit,
    onStart: () -> Unit,
    onEnd: () -> Unit,
    onTakePhoto: () -> Unit,
    onOpenSpec: () -> Unit,
    syncLine: String?,
    cameraError: String?,
) {
    Box(Modifier.fillMaxSize().background(TimbereyeColors.Ink)) {
        CameraPreview(Modifier.fillMaxSize(), onPreviewReady)
        TagOverlay(state, Modifier.fillMaxSize())
        Column(Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Banner(guidance(state), emphasis = state.targeting?.status == TagTargeting.Status.TAG_READY)
            if (state.mode == CaptureMode.QR_SCALE && !state.detectorAvailable) {
                Panel {
                    Text(stringResource(R.string.te_no_detector_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.te_no_detector_body), style = MaterialTheme.typography.bodyMedium)
                }
            }
            problem(state)?.let { Banner(it, error = true) }
            cameraError?.let { Banner(stringResource(R.string.te_camera_error, it), error = true) }
        }
        Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Panel {
                Readout(state)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (state.hasLocation) stringResource(R.string.te_location_ok) else stringResource(R.string.te_no_location),
                        color = if (state.hasLocation) TimbereyeColors.Ok else TimbereyeColors.Muted, style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.width(12.dp))
                    syncLine?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = TimbereyeColors.Muted) }
                }
            }
            // Photo count: the shutter gets its own full-width row, so three buttons never squeeze "Take photo" onto two lines.
            if (state.scanning && state.mode == CaptureMode.PHOTO_COUNT) {
                Button(onClick = onTakePhoto, enabled = !state.busy, modifier = Modifier.fillMaxWidth().heightIn(min = LargeTouchTarget), shape = RoundedCornerShape(14.dp)) {
                    Text(stringResource(R.string.te_take_photo))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = onOpenSpec, modifier = Modifier.heightIn(min = LargeTouchTarget), shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.outlinedButtonColors(containerColor = Color.White, contentColor = TimbereyeColors.Ink),
                ) {
                    Text(stringResource(R.string.te_group_spec))
                }
                Button(
                    onClick = if (state.scanning) onEnd else onStart, enabled = !state.busy,
                    modifier = Modifier.weight(1f).heightIn(min = LargeTouchTarget), shape = RoundedCornerShape(14.dp),
                    colors = if (state.scanning) ButtonDefaults.buttonColors(containerColor = TimbereyeColors.Ink) else ButtonDefaults.buttonColors(),
                ) {
                    Text(stringResource(if (state.scanning) R.string.te_end_scan else R.string.te_start_scan))
                }
            }
        }
    }
}

@Composable
private fun Readout(state: SessionUiState) {
    val active = state.coordinator as? CoordinatorState.Active
    val count = active?.accepted ?: (state.coordinator as? CoordinatorState.Ended)?.accepted ?: 0
    val res = androidx.compose.ui.platform.LocalContext.current.resources
    Text(
        when (state.mode) {
            CaptureMode.QR_SCALE -> res.getQuantityString(R.plurals.te_accepted_count, count, count)
            CaptureMode.QR_COUNT -> res.getQuantityString(R.plurals.te_counted_tags, count, count)
            CaptureMode.PHOTO_COUNT -> res.getQuantityString(R.plurals.te_photos_taken, count, count)
        },
        style = MaterialTheme.typography.headlineSmall,
    )
    // Tag scale of the targeted tag (metres per frame width): a live check that the tag is read, not a measurement.
    if (state.mode == CaptureMode.QR_SCALE) state.targeting?.metersPerUnitInFrame?.takeIf { it.isFinite() }?.let {
        Text(stringResource(R.string.te_scale_readout, it), style = MaterialTheme.typography.bodyMedium, color = TimbereyeColors.Muted)
    }
    active?.lastEstimate?.let { e ->
        Text(stringResource(R.string.te_last_diameters, e.apiDiameterShortMeters * 100, e.apiDiameterLongMeters * 100), style = MaterialTheme.typography.titleMedium)
    }
    if (state.lastOutcome is CaptureOutcome.Accepted && count > 0) {
        Text(stringResource(R.string.te_saved_on_phone), color = TimbereyeColors.Ok, style = MaterialTheme.typography.bodyMedium)
    }
    if (active?.storage == StorageState.LOW) Text(stringResource(R.string.te_storage_low), color = TimbereyeColors.Warn)
}

@Composable
private fun guidance(state: SessionUiState): String {
    if (state.mode == CaptureMode.PHOTO_COUNT) return stringResource(R.string.te_target_photo)
    if (state.mode == CaptureMode.QR_COUNT) return stringResource(R.string.te_target_count)
    val t = state.targeting
    val failure = state.lastFailure
    if (state.scanning && failure != null && t?.status == TagTargeting.Status.TAG_READY) {
        return stringResource(
            when (failure) {
                QRScalePipeline.Failure.NO_LOG -> R.string.te_failure_no_log
                QRScalePipeline.Failure.FIRST_DETECTION_FAILED, QRScalePipeline.Failure.SECOND_DETECTION_FAILED -> R.string.te_failure_zoom
                QRScalePipeline.Failure.LOG_TOO_SMALL -> R.string.te_failure_log_too_small
                QRScalePipeline.Failure.LOG_ON_EDGE -> R.string.te_failure_log_on_edge
                QRScalePipeline.Failure.NO_TAG -> R.string.te_failure_no_tag
                QRScalePipeline.Failure.TAG_NOT_HEAD_ON -> R.string.te_failure_tag_not_head_on
                QRScalePipeline.Failure.TAG_NOT_IN_LOG -> R.string.te_failure_tag_not_in_log
            },
        )
    }
    return when (t?.status) {
        null, TagTargeting.Status.NO_TAG -> stringResource(R.string.te_target_no_tag)
        TagTargeting.Status.TAG_NOT_HEAD_ON -> stringResource(R.string.te_target_not_head_on)
        TagTargeting.Status.TAG_READY -> stringResource(R.string.te_target_ready)
        TagTargeting.Status.TAG_ALREADY_USED -> stringResource(R.string.te_target_used)
    }
}

@Composable
private fun problem(state: SessionUiState): String? = when (val o = state.lastOutcome) {
    is CaptureOutcome.StorageFull -> stringResource(R.string.te_storage_full)
    is CaptureOutcome.WriteFailed -> stringResource(R.string.te_write_failed, o.message)
    is CaptureOutcome.Refused -> if (o.reason == RefusalReason.TAG_ALREADY_USED) stringResource(R.string.te_tag_already_used) else null
    else -> null
}

@Composable
public fun Banner(text: String, emphasis: Boolean = false, error: Boolean = false) {
    val bg = when {
        error -> TimbereyeColors.Error
        emphasis -> TimbereyeColors.Ok
        else -> TimbereyeColors.Ink
    }
    Box(Modifier.fillMaxWidth().background(bg.copy(alpha = 0.92f), RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(text, color = Color.White, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
public fun Panel(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(12.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        content()
    }
}

@Composable
internal fun VSpace(h: Int) = Spacer(Modifier.height(h.dp))
