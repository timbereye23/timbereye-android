// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.QRCountIntent
import com.timbereye.capture.android.CameraController
import com.timbereye.capture.android.CaptureMode
import com.timbereye.capture.android.CaptureSession
import com.timbereye.capture.android.PlatformLocationProvider
import com.timbereye.capture.android.SessionUiState
import com.timbereye.capture.ui.CaptureScreen
import com.timbereye.capture.ui.LargeTouchTarget
import com.timbereye.capture.ui.TimbereyeColors
import com.timbereye.capture.ui.TimbereyeTheme
import com.timbereye.device.CaptureResolutionPolicy
import com.timbereye.device.CaptureOutcome
import com.timbereye.device.CoordinatorState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The scanner: one composable that owns the whole job for a group. The worker sets the spec, picks a mode,
// scans (the existing CaptureScreen over the existing CaptureSession and CaptureCoordinator), sees the
// running tally and where the data is, reviews, and leaves (back). There is no Finish: the server sends
// `group.measured` when the group's tally settles. Built from the timbereye-capture-ui pieces;
// every decision is ScannerModel's (JVM-tested); this file only draws it. No navigation of its own.

/**
 * Scans logs into a group your backend created (`grp_…`): the main path.
 *
 * ```kotlin
 * TimbereyeScanner(groupId = "grp_7QxV3m") { result -> println("${result.logs.size} logs, ${result.volume.m3} m³") }
 * ```
 *
 * Leaving the scanner (back) ends the sitting at the camera: what was scanned is saved and uploads when there is
 * signal, [onDone] gets the group as it is, and opening it again continues the same group.
 */
@Composable
public fun TimbereyeScanner(
    groupId: String,
    modifier: Modifier = Modifier,
    options: ScannerOptions = ScannerOptions(),
    onDone: ((GroupResult) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val model = remember(groupId, options) { Timbereye.engine(ctx).let { e -> ScannerModel(e.group(groupId), options, e) } }
    TimbereyeTheme { ScannerRoot(model, modifier, onDone) }
}

/**
 * Scans logs into a group opened from the phone by your own reference (created on the server when there is
 * signal). Recommended: your unique record id as [reference], the container number as [name]. [existing] says which
 * group of a reused reference (`Timbereye.group(reference, kind, name, existing)`); the default continues the group
 * last active within 12 hours, else starts a new one.
 */
@Composable
public fun TimbereyeScanner(
    reference: String,
    kind: GroupKind,
    name: String? = null,
    modifier: Modifier = Modifier,
    options: ScannerOptions = ScannerOptions(),
    existing: ExistingGroupChoice = ExistingGroupChoice.Auto,
    onDone: ((GroupResult) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val model = remember(reference, kind, name, options) { Timbereye.engine(ctx).let { e -> ScannerModel(e.group(reference, name, kind, existing), options, e) } }
    TimbereyeTheme { ScannerRoot(model, modifier, onDone) }
}

/** The scanner for a group the app already holds (`Timbereye.group(…)`). */
@Composable
public fun TimbereyeScanner(
    group: LogGroup,
    modifier: Modifier = Modifier,
    options: ScannerOptions = ScannerOptions(),
    onDone: ((GroupResult) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val model = remember(group.localId, options) { Timbereye.engine(ctx).let { e -> ScannerModel(group, options, e) } }
    TimbereyeTheme { ScannerRoot(model, modifier, onDone) }
}

/**
 * The demo's scanner (the Timbereye app's "Try the demo"): the same scanner over a group of the demo engine
 * (`Timbereye.startDemo`), which scans into the demo's throwaway journal, never this phone's real one, and uploads
 * nothing. The measuring modes say the demo does not measure; counting works on real tags. Not for production apps.
 */
@InternalTimbereyeApi
@Composable
public fun TimbereyeDemoScanner(
    engine: FrontEngine,
    reference: String,
    kind: GroupKind,
    modifier: Modifier = Modifier,
    options: ScannerOptions = ScannerOptions(),
    onDone: ((GroupResult) -> Unit)? = null,
) {
    require(engine.isDemo) { "TimbereyeDemoScanner takes the demo engine (Timbereye.startDemo)" }
    val model = remember(engine, reference, kind, options) { ScannerModel(engine.group(reference, reference, kind, ExistingGroupChoice.Continue), options, engine) }
    TimbereyeTheme { ScannerRoot(model, modifier, onDone) }
}

/** One camera run of the scanner: the existing CaptureSession, as the front's pass. */
private class AndroidPass(val session: CaptureSession, override val mode: ScanMode) : CapturePass {
    override val scanId: String? get() = (session.current.coordinator as? CoordinatorState.Active)?.scanId

    override fun end() {
        session.endScanAndWait()
    }

    override fun correct(logId: String, attributes: ItemAttributes): Boolean = session.correct(logId, attributes) is CaptureOutcome.Accepted

    override fun discard(logId: String): Boolean = session.discard(logId) is CaptureOutcome.Accepted
}

private val ScanMode.captureMode: CaptureMode?
    get() = when (this) {
        ScanMode.QrScale -> CaptureMode.QR_SCALE
        ScanMode.QrCount -> CaptureMode.QR_COUNT
        ScanMode.PhotoCount -> CaptureMode.PHOTO_COUNT
        ScanMode.ArScale -> null
    }

private fun sizes(ctx: Context): CaptureResolutionPolicy.Sizes {
    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    return CaptureResolutionPolicy().choose(info.totalMem, am.isLowRamDevice)
}

@Composable
internal fun ScannerRoot(model: ScannerModel, modifier: Modifier, onDone: ((GroupResult) -> Unit)?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val group = model.group
    val changes by group.changes.collectAsState()
    // A worker's choice of mode is the model's; this redraws for it.
    var redraw by remember { mutableIntStateOf(0) }
    val rev = changes + redraw
    var pass by remember { mutableStateOf<AndroidPass?>(null) }
    var ui by remember { mutableStateOf<SessionUiState?>(null) }
    var showingCamera by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    var editingSpec by remember { mutableStateOf(false) }
    // Start asked for the species and length first: scanning starts once they are saved.
    var startAfterSpec by remember { mutableStateOf(false) }
    val location = remember { PlatformLocationProvider(ctx) }

    fun open(mode: ScanMode) {
        val current = pass
        if (current != null && current.mode == mode && group.activeMode == mode) {
            showingCamera = true
            return
        }
        val captureMode = mode.captureMode ?: return
        starting = true
        scope.launch {
            val g = model.group
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    var counted: Any? = null
                    // The demo scans into its own throwaway journal (never the real one), measures nothing and records no traces.
                    val demoJournal = model.engine.demoJournal
                    val detector = if (demoJournal != null) null else Timbereye.logDetector
                    val session = CaptureSession(
                        ctx, captureMode, QRCountIntent.ADD, null, { g.attributes }, detector, detector?.model, location,
                        if (demoJournal != null) null else Timbereye.traceRecorder, model.engine.environment.appVersion,
                        { s ->
                            scope.launch(Dispatchers.Main) {
                                ui = s
                                // A capture was journalled (or the scan opened or ended): the tally and the sync line follow.
                                if (s.coordinator != counted) { counted = s.coordinator; g.reload() }
                            }
                        },
                        g.groupRef,
                        demoJournal,
                    )
                    val next = AndroidPass(session, mode)
                    g.begin(next) // ends the pass in another mode first
                    current?.session?.close()
                    session.startScan()
                    next
                }
            }
            starting = false
            ok.onSuccess { pass = it; ui = it.session.current; showingCamera = true }
                .onFailure { model.setScannerProblem(TimbereyeProblem.ModeUnavailable(mode, it.message ?: "$it")) }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[Manifest.permission.CAMERA] == true) model.mode?.let(::open) else model.setScannerProblem(TimbereyeProblem.CameraDenied)
    }

    fun start() {
        val mode = model.mode ?: return
        if (starting) return
        model.setScannerProblem(null)
        // The camera never opens for logs without a species and a length: ask for them, then scan.
        if (model.needsSpecToStart) {
            if (model.canEditSpec) { startAfterSpec = true; editingSpec = true } else model.setScannerProblem(TimbereyeProblem.SpecNeeded)
            return
        }
        when (model.engine.environment.camera()) {
            CameraAccess.Restricted -> model.setScannerProblem(TimbereyeProblem.CameraRestricted)
            CameraAccess.Granted -> open(mode)
            else -> permission.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    LaunchedEffect(model) {
        // What this credential may do, and the final values of logs already on the server (display only).
        withContext(Dispatchers.IO) { runCatching { model.engine.refreshKeyRights() } }
        runCatching { group.refreshFinalValues() }
    }

    DisposableEffect(model) {
        onDispose {
            // Leaving the scanner hands the open pass to upload; nothing is lost.
            val p = pass
            val g = model.group
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            Thread {
                runCatching { g.endPass() }
                p?.session?.close()
                onDone?.let { done -> val result = g.result; main.post { done(result) } }
            }.start()
        }
    }

    // The theme's body style has a fixed 25 sp line height; the scanner's small lines (13-15 sp) set only their size,
    // so make the line height proportional to the font instead of leaving double-spaced gaps.
    ProvideTextStyle(TextStyle(lineHeight = 1.35.em)) {
    Box(modifier.fillMaxSize().background(TimbereyeColors.Paper)) {
        val p = pass
        val state = ui
        if (showingCamera && p != null && state != null) {
            ScannerCamera(
                p, state, location, syncLine = group.sync.title, onLeave = { showingCamera = false },
                // "Done" ends this sitting; the next Start opens a new one.
                onEnd = { showingCamera = false; scope.launch(Dispatchers.IO) { runCatching { group.endPass() }.onFailure { android.util.Log.w("Timbereye", "Ending the sitting failed", it) } } },
                onSpec = { showingCamera = false; editingSpec = true },
            )
        } else {
            ScannerHome(
                model, rev, starting, start = ::start, review = { reviewing = true }, editSpec = { editingSpec = true },
                select = { if (model.select(it)) redraw++ },
                retry = { scope.launch { group.retryUploads() } },
                openSettings = { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
            )
        }
        if (reviewing) {
            // Full screen over the host app's own chrome (its "‹ Groups" bar), as the iOS scanner's sheet is: one bar,
            // "Review" and "Done", never two stacked bars.
            Dialog(
                onDismissRequest = { reviewing = false },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                ProvideTextStyle(TextStyle(lineHeight = 1.35.em)) { ScannerReview(model, rev, onDone = { reviewing = false }) }
            }
        }
        if (editingSpec) {
            SpecEditor(
                model, initial = group.spec, title = if (startAfterSpec) "Before scanning" else "Group spec", requireSpeciesAndLength = startAfterSpec,
                onSave = { spec ->
                    val saved = model.setSpec(spec)
                    if (startAfterSpec && saved && spec.hasSpeciesAndLength) { startAfterSpec = false; start() }
                },
                onDismiss = { editingSpec = false; startAfterSpec = false },
            )
        }
    }
    }
}

/** The camera: the existing CaptureScreen. "Done" there ends this sitting; back keeps it open ("Continue scanning"). */
@Composable
private fun ScannerCamera(
    pass: AndroidPass, state: SessionUiState, location: PlatformLocationProvider, syncLine: String, onLeave: () -> Unit, onEnd: () -> Unit, onSpec: () -> Unit,
) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var cameraError by remember { mutableStateOf<String?>(null) }
    val camera = remember(pass) { CameraController(ctx, sizes(ctx)) { pass.session.onFrame(it) } }
    DisposableEffect(pass) {
        location.start()
        onDispose {
            camera.shutdown()
            location.stop()
        }
    }
    BackHandler(onBack = onLeave)
    CaptureScreen(
        state = state,
        onPreviewReady = { pv -> camera.start(owner, pv) { e -> cameraError = e.message ?: e.javaClass.simpleName } },
        onStart = { pass.session.startScan() },
        onEnd = onEnd,
        onTakePhoto = { pass.session.capturePhoto(camera) },
        onOpenSpec = onSpec,
        syncLine = syncLine,
        cameraError = cameraError,
    )
}

// ---- home ----

@Composable
@NonSkippableComposable
private fun ScannerHome(
    model: ScannerModel, @Suppress("UNUSED_PARAMETER") rev: Long, starting: Boolean, start: () -> Unit, review: () -> Unit, editSpec: () -> Unit,
    select: (ScanMode) -> Unit, retry: () -> Unit, openSettings: () -> Unit,
) {
    val group = model.group
    val scroll = rememberScrollState()
    val problem = model.problem
    // A problem is drawn under the header, at the top: scroll it into view when it appears (camera denied, a refusal).
    LaunchedEffect(problem) { if (problem != null) scroll.animateScrollTo(0) }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(scroll).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Header(model)
            model.problem?.let { ProblemCard(model, it, retry, openSettings) }
            SpecCard(model, editSpec)
            Text("MODE", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = TimbereyeColors.Muted, modifier = Modifier.padding(top = 4.dp))
            for (c in model.choices) ModeRow(model, c, select)
        }
        // The pinned actions stop growing at 1.5x text, as the list's bottom bar does, so they never take the screen.
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, minOf(density.fontScale, 1.5f))) {
        Column(Modifier.fillMaxWidth().background(TimbereyeColors.Surface).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val count = group.logs.size
            run {
                // Without a species and a length Start still works: it asks for them first, then scans.
                val canStart = model.mode != null && (model.blocker == null || (model.blocker == TimbereyeProblem.SpecNeeded && model.canEditSpec)) && !starting
                Button(
                    onClick = start, enabled = canStart, modifier = Modifier.fillMaxWidth().heightIn(min = LargeTouchTarget), shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(disabledContainerColor = TimbereyeColors.Accent.copy(alpha = 0.45f), disabledContentColor = Color.White),
                ) {
                    if (starting) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                    if (starting) Spacer(Modifier.width(8.dp))
                    Text(model.startTitle, fontWeight = FontWeight.Bold)
                }
                Secondary("Review $count", Modifier.fillMaxWidth(), review)
            }
        }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(TimbereyeColors.Surface, RoundedCornerShape(14.dp)).border(1.dp, TimbereyeColors.Line, RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

private fun toneColor(t: ScannerModel.Tone): Color = when (t) {
    ScannerModel.Tone.Neutral -> TimbereyeColors.Muted
    ScannerModel.Tone.Warning -> TimbereyeColors.Warn
    ScannerModel.Tone.Info -> TimbereyeColors.Accent
    ScannerModel.Tone.Success -> TimbereyeColors.Ok
    ScannerModel.Tone.Danger -> TimbereyeColors.Error
}

@Composable
private fun Badge(text: String, color: Color = TimbereyeColors.Muted) {
    Text(
        text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = color,
        modifier = Modifier.background(color.copy(alpha = 0.12f), RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

@Composable
@NonSkippableComposable
private fun Header(model: ScannerModel) {
    val group = model.group
    val volume = group.volume(VolumeRule.Jas)
    val status = group.sync
    Card {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                OneLine(model.title, 22.sp) // a container number is never broken over two lines; it shrinks instead
                // The app may pass the container number as both reference and name: say it once.
                model.subtitle?.takeIf { it != model.title }?.let { Text(it, fontSize = 14.sp, fontFamily = FontFamily.Monospace, color = TimbereyeColors.Muted) }
            }
            model.kindTitle?.let { Badge(it) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Stat(model.countText, model.breakdownText)
            if (volume.logs > 0) Stat(model.volumeText(volume), model.volumeLabel(volume))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val c = toneColor(model.saveTone(status))
            Box(Modifier.size(10.dp).background(c, CircleShape))
            Text(status.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c)
        }
        model.storageLowLine?.let { Text(it, fontSize = 14.sp, color = TimbereyeColors.Warn) }
        if (volume.logsWithoutLength > 0) {
            Text("${volume.logsWithoutLength} measured logs have no length and are not in the volume.", fontSize = 14.sp, color = TimbereyeColors.Warn)
        }
    }
}

/** One line that shrinks (down to half) rather than wrap; drawn once it fits, so it never flashes too large. */
@Composable
private fun OneLine(text: String, size: TextUnit) {
    var scale by remember(text, size) { mutableFloatStateOf(1f) }
    var fitted by remember(text, size) { mutableStateOf(false) }
    Text(
        text, maxLines = 1, softWrap = false, fontSize = size * scale, fontWeight = FontWeight.Bold, color = TimbereyeColors.Ink,
        modifier = Modifier.drawWithContent { if (fitted) drawContent() },
        onTextLayout = { r -> if (r.hasVisualOverflow && scale > 0.5f) scale = maxOf(0.5f, scale * 0.9f) else fitted = true },
    )
}

@Composable
private fun Stat(value: String, label: String) {
    Column {
        Text(value, fontSize = 16.sp, fontFamily = FontFamily.Monospace, color = TimbereyeColors.Ink)
        Text(label, fontSize = 13.sp, color = TimbereyeColors.Muted)
    }
}

@Composable
private fun StateCard(title: String, message: String, color: Color, action: (@Composable () -> Unit)? = null) {
    Column(
        Modifier.fillMaxWidth().background(color.copy(alpha = 0.08f), RoundedCornerShape(14.dp)).border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = color)
        Text(message, fontSize = 14.sp, color = TimbereyeColors.Ink)
        action?.invoke()
    }
}

@Composable
@NonSkippableComposable
private fun ProblemCard(model: ScannerModel, p: TimbereyeProblem, retry: () -> Unit, openSettings: () -> Unit) {
    when (p) {
        TimbereyeProblem.CameraDenied -> StateCard(p.title, p.message, TimbereyeColors.Error) { Secondary("Open Settings", Modifier.fillMaxWidth(), openSettings) }
        TimbereyeProblem.CameraRestricted -> StateCard(p.title, p.message, TimbereyeColors.Error)
        // The worker's line only; the developer's reason is in Timbereye.availability(mode).
        is TimbereyeProblem.ModeUnavailable -> StateCard(
            "${p.mode.title}: ${model.choices.firstOrNull { it.mode == p.mode }?.reason ?: WorkerText.NOT_IN_THIS_APP}",
            "Choose another way to scan, or ask your office.", TimbereyeColors.Warn,
        )
        TimbereyeProblem.DailyLimitReached, TimbereyeProblem.StorageFull -> StateCard(p.title, p.message, TimbereyeColors.Warn)
        // A refused upload stays on the phone until it is retried: give the worker the way to retry.
        is TimbereyeProblem.UploadRefused -> StateCard(p.title, p.message, TimbereyeColors.Error) { Secondary("Try uploading again", Modifier.fillMaxWidth(), retry) }
        else -> StateCard(p.title, p.message, TimbereyeColors.Error)
    }
}

@Composable
@NonSkippableComposable
private fun SpecCard(model: ScannerModel, editSpec: () -> Unit) {
    val group = model.group
    val s = group.spec
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("SPEC", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = TimbereyeColors.Muted, modifier = Modifier.weight(1f))
            if (model.canEditSpec) {
                TextButton(onClick = editSpec) { Text("Change", fontWeight = FontWeight.SemiBold) }
            } else if (!model.canEditSpec) {
                Badge(model.specLockText)
            }
        }
        SpecRow("Species", s.species ?: "—")
        SpecRow("Length", model.length(s.lengthM))
        SpecRow("Grade", s.grade ?: "—")
        if (s.isEmpty && model.canEditSpec) {
            Text("Set the species and length before scanning measured logs; they are applied to each log.", fontSize = 14.sp, color = TimbereyeColors.Muted)
        }
    }
}

@Composable
private fun SpecRow(k: String, v: String) {
    Row {
        Text(k, fontSize = 14.sp, color = TimbereyeColors.Muted, modifier = Modifier.weight(1f))
        Text(v, fontSize = 14.sp, fontFamily = FontFamily.Monospace, color = TimbereyeColors.Ink)
    }
}

@Composable
@NonSkippableComposable
private fun ModeRow(model: ScannerModel, c: ModeChoice, select: (ScanMode) -> Unit) {
    val selected = model.mode == c.mode
    Row(
        Modifier.fillMaxWidth().background(if (c.isAvailable) TimbereyeColors.Surface else TimbereyeColors.Paper, RoundedCornerShape(14.dp))
            .border(if (selected) 2.dp else 1.dp, if (selected) TimbereyeColors.Accent else TimbereyeColors.Line, RoundedCornerShape(14.dp))
            .selectable(selected = selected, enabled = c.isAvailable, role = Role.RadioButton) { select(c.mode) }.padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = c.isAvailable)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(c.mode.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = if (c.isAvailable) TimbereyeColors.Ink else TimbereyeColors.Muted)
                if (model.group.activeMode == c.mode) Badge("In progress", TimbereyeColors.Accent)
            }
            Text(c.reason ?: c.mode.subtitle, fontSize = 14.sp, color = TimbereyeColors.Muted)
        }
    }
}

@Composable
private fun Secondary(text: String, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, modifier = modifier.heightIn(min = LargeTouchTarget), shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.5.dp, TimbereyeColors.Ink.copy(alpha = 0.35f)),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = TimbereyeColors.Surface, contentColor = TimbereyeColors.Ink),
    ) { Text(text, fontWeight = FontWeight.SemiBold) }
}

// ---- review ----

/**
 * Every log of the group on this phone. Logs of the sitting in progress can be corrected (species, length, grade)
 * or discarded; once handed to upload they are read-only. Diameters are never editable.
 */
@Composable
@NonSkippableComposable
private fun ScannerReview(model: ScannerModel, @Suppress("UNUSED_PARAMETER") rev: Long, onDone: () -> Unit) {
    val group = model.group
    val logs = group.logs
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<ScannedLog?>(null) }
    BackHandler(onBack = onDone)
    Column(Modifier.fillMaxSize().background(TimbereyeColors.Paper)) {
        Row(Modifier.fillMaxWidth().background(TimbereyeColors.Surface).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Review", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = onDone) { Text("Done", fontWeight = FontWeight.SemiBold) }
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Card {
                    val v = group.volume(VolumeRule.Jas)
                    Text(if (logs.isEmpty()) "No logs yet" else model.tallyText, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = TimbereyeColors.Ink)
                    if (v.logs > 0) {
                        Text("${model.volumeText(v)} JAS from ${v.logs} logs. Device estimates: the server refines them after upload.", fontSize = 15.sp, color = TimbereyeColors.Muted)
                    }
                    Text(group.sync.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = toneColor(model.saveTone(group.sync)))
                }
            }
            items(logs.reversed(), key = { it.id }) { log ->
                LogRow(model, log, onCorrect = { editing = log }, onDiscard = { scope.launch { group.discard(log.id) } })
            }
            item {
                Text(
                    if (logs.any { it.isEditable }) {
                        "Logs from the scan in progress can be corrected (species, length or grade) or discarded. Diameters cannot be edited. Logs already handed to upload are corrected in your system."
                    } else {
                        "Logs handed to upload are read-only here. Logs marked Final show the server's values; the others are device estimates."
                    },
                    fontSize = 14.sp, color = TimbereyeColors.Muted, modifier = Modifier.padding(vertical = 12.dp),
                )
            }
        }
    }
    editing?.let { log ->
        SpecEditor(
            model, initial = LogSpec(log.lengthM, log.species, log.grade), title = "Correct log", note = "This log only. Diameters cannot be edited.",
            onSave = { spec -> scope.launch { group.correct(log.id, spec) } }, onDismiss = { editing = null },
        )
    }
}

@Composable
@NonSkippableComposable
private fun LogRow(model: ScannerModel, log: ScannedLog, onCorrect: () -> Unit, onDiscard: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(TimbereyeColors.Surface, RoundedCornerShape(10.dp)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                if (log.diameterShortM != null) "${model.diameter(log.diameterShortM)} × ${model.diameter(log.diameterLongM)}" else (log.tag ?: "Tag"),
                fontSize = 15.sp, fontFamily = FontFamily.Monospace, color = TimbereyeColors.Ink,
            )
            val parts = ArrayList<String>()
            if (log.diameterShortM != null) log.tag?.let { parts += it }
            parts += log.species ?: "—"
            parts += model.length(log.lengthM)
            log.grade?.let { parts += it }
            Text(parts.joinToString(" · "), fontSize = 14.sp, color = TimbereyeColors.Muted, maxLines = 1)
        }
        if (log.isEditable) {
            Column(horizontalAlignment = Alignment.End) {
                Badge("On phone", Color(0xFFB45309))
                Row {
                    TextButton(onClick = onCorrect) { Text("Correct") }
                    TextButton(onClick = onDiscard) { Text("Discard", color = TimbereyeColors.Error) }
                }
            }
        } else {
            Badge(model.badge(log), if (log.isFinal) TimbereyeColors.Ok else TimbereyeColors.Muted)
        }
    }
}

// ---- spec editor ----

/** Species, length and grade: choices when the app supplied them, text fields otherwise. Length is typed in the display unit and stored in metres. */
@Composable
private fun SpecEditor(
    model: ScannerModel, initial: LogSpec, onSave: (LogSpec) -> Unit, onDismiss: () -> Unit, title: String = "Group spec", requireSpeciesAndLength: Boolean = false,
    note: String = "The group's spec for every log scanned from now on; logs already scanned keep theirs. Diameters are measured; these are not.",
) {
    val choices = model.options.choices
    var species by remember { mutableStateOf(initial.species.orEmpty()) }
    var length by remember { mutableStateOf(model.lengthInput(initial.lengthM)) }
    var grade by remember { mutableStateOf(initial.grade.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (choices.species.isEmpty()) OutlinedTextField(species, { species = it.uppercase() }, label = { Text("Species code") }, singleLine = true)
                else Choice("Species", choices.species, species) { species = it }
                if (choices.lengthsM.isEmpty()) {
                    OutlinedTextField(
                        length, { length = it }, label = { Text("Length (${model.lengthUnit})") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                } else {
                    Choice("Length", choices.lengthsM.map(model::lengthInput), length, label = { model.length(model.parseLength(it)) }) { length = it }
                }
                if (choices.grades.isEmpty()) OutlinedTextField(grade, { grade = it }, label = { Text("Grade") }, singleLine = true)
                else Choice("Grade", choices.grades, grade) { grade = it }
                Text(note, fontSize = 14.sp, lineHeight = 19.sp, color = TimbereyeColors.Muted)
            }
        },
        confirmButton = {
            // Before scanning: Scan needs a species and a length (every log needs them).
            TextButton(
                onClick = { onSave(LogSpec(model.parseLength(length), species.trim(), grade.trim())); onDismiss() },
                enabled = !requireSpeciesAndLength || (species.isNotBlank() && model.parseLength(length) != null),
            ) { Text(if (requireSpeciesAndLength) "Scan" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Choice(title: String, values: List<String>, selected: String, label: (String) -> String = { it }, onPick: (String) -> Unit) {
    Column {
        Text(title, fontSize = 15.sp, color = TimbereyeColors.Muted)
        for (v in listOf("") + values) {
            Row(Modifier.fillMaxWidth().clickable { onPick(v) }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected == v, onClick = { onPick(v) })
                Text(if (v.isEmpty()) "—" else label(v), fontSize = 15.sp)
            }
        }
    }
}
