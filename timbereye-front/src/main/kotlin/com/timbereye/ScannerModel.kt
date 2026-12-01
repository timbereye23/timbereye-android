// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import java.util.Locale

// The scanner's decisions, free of Compose so they are unit-tested on the JVM: which modes it offers and
// why one is off, what the worker may change, the display formatting. The Compose screens only draw this.

/** The worker-facing lines for a mode that is off (the iPhone's words). The developer's reason is in [ModeChoice.developerReason]. */
@InternalTimbereyeApi
public object WorkerText {
    public const val NOT_IN_THIS_APP: String = "Not available in this app"
    public const val NOT_ON_THIS_PHONE: String = "Not available on this phone"
    public const val NEEDS_DOWNLOAD: String = "Needs a download — connect to signal"
    public const val GETTING_READY: String = "Getting ready…"
    public const val DETECTOR_NOT_USED: String = "Needs the log detector, which this app doesn't use"
    public const val DETECTOR_NOT_OFFERED: String = "Needs the log detector, which the server isn't offering yet"
    public const val DETECTOR_DID_NOT_LOAD: String = "The log detector did not load on this phone"
    public const val DOWNLOADING_DETECTOR: String = "Downloading the log detector…"
    /** The measuring modes in the demo, which never measures (the iPhone's `detectorNotInDemo`). */
    public const val DETECTOR_NOT_IN_DEMO: String = "The demo doesn't measure. Sign in to use it."

    /** "Downloading the log detector… 42 %", or without the percentage when the size is unknown. */
    public fun downloading(fraction: Double?): String {
        if (fraction == null || fraction.isNaN()) return DOWNLOADING_DETECTOR
        val percent = (fraction * 100).toInt().coerceIn(0, 100)
        return "$DOWNLOADING_DETECTOR $percent %"
    }
}

/** One mode as the scanner lists it. */
@InternalTimbereyeApi
public data class ModeChoice(val mode: ScanMode, val isAvailable: Boolean, val reason: String?, val developerReason: String?) {
    val info: ModeAvailabilityInfo get() = ModeAvailabilityInfo(mode, isAvailable, reason, developerReason)

    public companion object {
        /** The Android rules: no AR scale (no ARCore), QR scale needs the detector, counting needs only a camera. */
        public fun evaluate(mode: ScanMode, detector: DetectorStatus, environment: DeviceEnvironment, isDemo: Boolean = false): ModeChoice {
            if (!environment.hasCamera) return ModeChoice(mode, false, WorkerText.NOT_ON_THIS_PHONE, "This device has no back camera.")
            return when (mode) {
                ScanMode.ArScale -> ModeChoice(
                    mode, false, WorkerText.NOT_ON_THIS_PHONE,
                    "AR scale needs ARKit world tracking (an iPhone). The Android SDK does not use ARCore; Android measures with QR tags.",
                )
                ScanMode.QrScale -> when (detector) {
                    is DetectorStatus.Ready -> ModeChoice(mode, true, null, null)
                    DetectorStatus.Off -> ModeChoice(
                        mode, false, if (isDemo) WorkerText.DETECTOR_NOT_IN_DEMO else WorkerText.DETECTOR_NOT_USED,
                        "Needs the log detector: depend on com.timbereye:timbereye-detector-tflite and pass detector = Detector.Download(…) to Timbereye.configure.",
                    )
                    DetectorStatus.Loading -> ModeChoice(mode, false, WorkerText.GETTING_READY, "The log detector is opening on this phone.")
                    is DetectorStatus.Downloading -> ModeChoice(mode, false, WorkerText.downloading(detector.fraction), "The log detector is downloading.")
                    DetectorStatus.NotPublished -> ModeChoice(
                        mode, false, WorkerText.DETECTOR_NOT_OFFERED,
                        "The server offers no log detector for Android (GET /models/detector answers 501, or 503 model_unavailable: no model file in this environment's storage). Timbereye.retryDetector() asks again.",
                    )
                    is DetectorStatus.Unavailable -> when (detector.cause) {
                        DetectorStatus.Unavailable.Cause.Download -> ModeChoice(
                            mode, false, WorkerText.NEEDS_DOWNLOAD, "Needs the log detector. ${detector.reason} Timbereye.retryDetector() tries again.",
                        )
                        DetectorStatus.Unavailable.Cause.Load -> ModeChoice(
                            mode, false, WorkerText.DETECTOR_DID_NOT_LOAD, "The log detector did not open. ${detector.reason}",
                        )
                    }
                }
                ScanMode.QrCount, ScanMode.PhotoCount -> ModeChoice(mode, true, null, null)
            }
        }
    }
}

/** State of one scanner on screen. */
@InternalTimbereyeApi
public class ScannerModel(group: LogGroup, public val options: ScannerOptions, public val engine: FrontEngine) {
    public val group: LogGroup = group

    @Volatile
    private var selectedMode: ScanMode? = null

    init {
        group.applyPreset(options)
        selectedMode = choices.firstOrNull { it.isAvailable }?.mode
    }

    public val title: String get() = group.title
    public val subtitle: String? get() = if (group.name != null) (group.reference ?: group.id) else group.id
    public val kindTitle: String? get() = group.kind.raw.takeIf { it.isNotEmpty() }?.let { group.kind.title }
    public val openedByReference: Boolean get() = group.openedByReference

    /** The problem the scanner shows (a blocker first), if any. */
    public val problem: TimbereyeProblem? get() = blocker ?: group.problem

    public fun setScannerProblem(p: TimbereyeProblem?) {
        group.scannerProblem = p
    }

    /** The allowed modes, in the developer's order, each available or off with a reason. */
    public val choices: List<ModeChoice>
        get() = options.modes.distinct().map { ModeChoice.evaluate(it, engine.detector, engine.environment, engine.isDemo) }

    /** The mode Start uses: the worker's choice while it is available, else the first available. */
    public val mode: ScanMode?
        get() {
            val c = choices
            selectedMode?.let { m -> if (c.any { it.mode == m && it.isAvailable }) return m }
            return c.firstOrNull { it.isAvailable }?.mode
        }

    public fun select(mode: ScanMode): Boolean {
        if (choices.none { it.mode == mode && it.isAvailable }) return false
        selectedMode = mode
        return true
    }

    /** The worker may change the spec: not locked by the app, and the key may write it (learned from a 403 `publishable_key_not_allowed`). */
    public val canEditSpec: Boolean get() = !options.lockSpec && engine.rights.specWrite != false

    /** Why the spec is read-only, for the card's badge. */
    public val specLockText: String get() = if (options.lockSpec) "Set by the app" else "Set by your office"

    /** Under the volume: "JAS, device estimate" while no log is final, "JAS, final" when every log is, "JAS · 38 of 42 final" in between. */
    public fun volumeLabel(v: VolumeEstimate): String = when {
        v.isFinal -> "JAS, final"
        v.finalLogs == 0 -> "JAS, device estimate"
        else -> "JAS · ${v.finalLogs} of ${v.logs} final"
    }

    /** Review's badge for a log that is no longer editable. */
    public fun badge(log: ScannedLog): String = when {
        log.diameterShortM == null -> "Counted"
        log.isFinal -> "Final"
        else -> "Estimate"
    }

    /** Applies the worker's spec. Refused (false) when the developer locked it or the key may not write it. */
    public fun setSpec(spec: LogSpec): Boolean {
        if (!canEditSpec) return false
        group.spec = spec
        return true
    }

    /** What stops Start, if anything, for the mode it would use. */
    public val blocker: TimbereyeProblem?
        get() {
            engine.storageProblem?.let { return it }
            if (engine.isStorageFull) return TimbereyeProblem.StorageFull
            if (mode == null) {
                val first = choices.firstOrNull()
                return TimbereyeProblem.ModeUnavailable(first?.mode ?: ScanMode.QrCount, first?.reason ?: "No scanning mode is allowed.")
            }
            return when (engine.environment.camera()) {
                CameraAccess.Denied -> TimbereyeProblem.CameraDenied
                CameraAccess.Restricted -> TimbereyeProblem.CameraRestricted
                // Logs need a species and a length (the server refuses them otherwise): Start asks for them first.
                else -> if (needsSpecToStart) TimbereyeProblem.SpecNeeded else null
            }
        }

    /** The mode Start would use makes logs and the group's spec has no species or no length. */
    public val needsSpecToStart: Boolean get() = mode?.makesLogs == true && !group.spec.hasSpeciesAndLength

    public val startTitle: String get() = if (group.activeMode != null && group.activeMode == mode) "Continue scanning" else "Start scanning"

    // ---- formatting ----

    public val units: DisplayUnits get() = options.units

    public fun diameter(m: Double?): String = when {
        m == null -> "—"
        units == DisplayUnits.Metric -> String.format(Locale.ROOT, "%.1f cm", m * 100)
        else -> String.format(Locale.ROOT, "%.1f in", m / 0.0254)
    }

    public fun length(m: Double?): String = when {
        m == null -> "—"
        units == DisplayUnits.Metric -> String.format(Locale.ROOT, "%.2f m", m)
        else -> String.format(Locale.ROOT, "%.1f ft", m / 0.3048)
    }

    /** A length typed in the display unit, in metres (storage is metric). */
    public fun parseLength(text: String): Double? {
        val v = text.replace(',', '.').trim().toDoubleOrNull() ?: return null
        if (!(v > 0)) return null
        return if (units == DisplayUnits.Metric) v else v * 0.3048
    }

    public fun lengthInput(m: Double?): String = when {
        m == null -> ""
        units == DisplayUnits.Metric -> String.format(Locale.ROOT, "%.2f", m)
        else -> String.format(Locale.ROOT, "%.1f", m / 0.3048)
    }

    public val lengthUnit: String get() = if (units == DisplayUnits.Metric) "m" else "ft"

    public fun volumeText(v: VolumeEstimate): String = String.format(Locale.ROOT, "%.3f m³", v.m3)

    public val tallyText: String
        get() {
            val logs = group.logs
            val measured = logs.count { it.diameterShortM != null }
            val counted = logs.size - measured
            val parts = ArrayList<String>()
            parts += if (logs.size == 1) "1 log" else "${logs.size} logs"
            if (measured > 0 && counted > 0) parts += "$measured measured, $counted counted"
            val photos = group.photos
            if (photos > 0) parts += if (photos == 1) "1 photo" else "$photos photos"
            return parts.joinToString(" · ")
        }

    /** "8 logs" and, under it, "5 measured, 3 counted" (or "Scanned"). */
    public val countText: String get() = group.logs.size.let { if (it == 1) "1 log" else "$it logs" }

    public val breakdownText: String
        get() {
            val logs = group.logs
            val measured = logs.count { it.diameterShortM != null }
            val parts = ArrayList<String>()
            if (measured > 0 && measured < logs.size) parts += "$measured measured, ${logs.size - measured} counted"
            val photos = group.photos
            if (photos > 0) parts += if (photos == 1) "1 photo" else "$photos photos"
            return if (parts.isEmpty()) "Scanned" else parts.joinToString(" · ")
        }

    /** Below 256 MiB free (and not yet full): the header warns. */
    public val storageLowLine: String? get() = if (engine.isStorageLow && !engine.isStorageFull) "Phone storage is low." else null

    public enum class Tone { Neutral, Warning, Info, Success, Danger }

    public fun saveTone(s: SaveStatus): Tone = when (s) {
        SaveStatus.Empty, SaveStatus.SavedOnPhone -> Tone.Neutral
        SaveStatus.WaitingForSignal -> Tone.Warning
        is SaveStatus.Uploading -> Tone.Info
        SaveStatus.Uploaded -> Tone.Success
        is SaveStatus.NeedsAttention -> Tone.Danger
    }
}
