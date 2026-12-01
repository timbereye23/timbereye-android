// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import java.io.File

// The value types of the front door (the Swift SDK, mirrored). Every type an app needs is in the
// package `com.timbereye`; nothing from the engine, journal, sync or API modules appears in an app's code.

/** Marks the wiring between the front's JVM core and its Android shell. Not for apps. */
@RequiresOptIn(message = "Internal to the Timbereye SDK; apps use Timbereye, TimbereyeScanner and LogGroup.", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
public annotation class InternalTimbereyeApi

/** What kind of group the logs belong to. The API's recommended `Group.kind` values; any other string works. */
@JvmInline
public value class GroupKind(public val raw: String) {
    /** "Container", "Truckload", "Vessel hold", ... (any other kind: its words, capitalised). */
    public val title: String
        get() {
            if (raw == "truck_load") return "Truckload"
            val words = raw.split('_').filter { it.isNotEmpty() }
            if (words.isEmpty()) return raw
            return (listOf(words[0].replaceFirstChar { it.uppercaseChar() }) + words.drop(1)).joinToString(" ")
        }

    override fun toString(): String = raw

    public companion object {
        public val Container: GroupKind = GroupKind("container")
        public val TruckLoad: GroupKind = GroupKind("truck_load")
        public val Stack: GroupKind = GroupKind("stack")
        /** Kept for API parity; not offered as something to scan into (a landing is a place). */
        public val Landing: GroupKind = GroupKind("landing")
        /** Kept for API parity: a parent your system places loads under; nobody scans into a hold. */
        public val VesselHold: GroupKind = GroupKind("vessel_hold")
        public val Other: GroupKind = GroupKind("other")
    }
}

/** How the worker scans. The scanner offers only the modes that can work on this phone right now. */
public enum class ScanMode(public val title: String, public val subtitle: String) {
    /** Measure untagged log ends, scaled by AR (an iPhone with ARKit; never available on Android). */
    ArScale("AR scale", "Measure untagged log ends."),

    /** Measure log ends scaled by their printed QR tag (needs the log detector). */
    QrScale("Scale with QR tag", "Measure log ends by their 6.2 cm QR tag."),

    /** Count QR-tagged logs into the group. No detector needed. */
    QrCount("Count QR tags", "Count tagged logs. Nothing is measured."),

    /** Photograph the load face; the count is made from the photos. No detector needed. */
    PhotoCount("Count from a photo", "Photograph the load face for the count.");

    /** Whether the mode measures diameters (and so contributes to volume). */
    public val measures: Boolean get() = this == ArScale || this == QrScale

    /**
     * Whether the mode makes logs on the server, which need a species and a length (from the log, or the group's spec;
     * 400 `spec_required` otherwise). Photo count makes none. A tag counted with [QrCount] that the server does not know
     * yet also needs the spec's diameter class (422 `assignment_required`).
     */
    public val makesLogs: Boolean get() = this != PhotoCount
}

/** Display units. Storage and upload are always metric; this changes only what the scanner shows and how a typed length is read. */
public enum class DisplayUnits { Metric, Imperial }

/** The spec applied to the logs being scanned: species code, nominal length in metres, grade. Empty strings mean none. */
public class LogSpec(lengthM: Double? = null, species: String? = null, grade: String? = null) {
    public val lengthM: Double? = lengthM
    public val species: String? = species?.takeIf { it.isNotEmpty() }
    public val grade: String? = grade?.takeIf { it.isNotEmpty() }

    public val isEmpty: Boolean get() = species == null && lengthM == null && grade == null

    /** Both a species and a length: what every log needs before it can upload, and before a scan that makes logs starts. */
    public val hasSpeciesAndLength: Boolean get() = species != null && lengthM != null

    public fun copy(lengthM: Double? = this.lengthM, species: String? = this.species, grade: String? = this.grade): LogSpec = LogSpec(lengthM, species, grade)

    override fun equals(other: Any?): Boolean = other is LogSpec && other.lengthM == lengthM && other.species == species && other.grade == grade
    override fun hashCode(): Int = listOf(lengthM, species, grade).hashCode()
    override fun toString(): String = "LogSpec(lengthM=$lengthM, species=$species, grade=$grade)"
}

/** Values the worker picks from instead of typing. Empty lists mean free entry. */
public data class SpecChoices(
    val species: List<String> = emptyList(),
    val lengthsM: List<Double> = emptyList(),
    val grades: List<String> = emptyList(),
)

/** What the developer presets or locks in the scanner. Everything is optional. */
public data class ScannerOptions(
    /** Modes the scanner may offer, in order of preference. The first that works here is selected. */
    val modes: List<ScanMode> = ScanMode.entries,
    /** The spec the scanner starts with; also the group's defaults when the scanner opens the group by reference. */
    val spec: LogSpec = LogSpec(),
    /** When true the worker sees the spec but cannot change it. */
    val lockSpec: Boolean = false,
    /** Lists to pick species, length and grade from. */
    val choices: SpecChoices = SpecChoices(),
    val units: DisplayUnits = DisplayUnits.Metric,
)

/**
 * Where a log is in its photo. [imageId] is the server image id (`img_...`) of the log's photo once uploaded, null until
 * then. [region] is the log's box in that photo, normalised 0 to 1, origin top left, in the photo's upright space (the
 * space of the outline and diameter lines): the bounding box of the device's two diameter lines.
 */
public data class LogPhotoReference(val imageId: String?, val region: OutlineBox)

/** One log (or one counted tag) in a group. */
public data class ScannedLog(
    /** Stable on this phone; the item's `client_id` on the server. */
    val id: String,
    val mode: ScanMode,
    /** The QR tag's payload, when the log has one. */
    val tag: String?,
    /** Device estimate of the shorter and longer end diameter, metres. Null for a counted tag. */
    val diameterShortM: Double?,
    val diameterLongM: Double?,
    val species: String?,
    val lengthM: Double?,
    val grade: String?,
    /** The log-end photo on this phone (released 7 days after the server confirmed it). */
    val photo: File?,
    val scannedAtMillis: Long,
    /**
     * True once the server reports this log's values final (`GET /scans/{id}/items`, `final`); the diameters
     * above are then the server's, for display only (the front door specification). False: the device estimate.
     */
    val isFinal: Boolean,
    /** The server reports refinement finished for this log's scan. */
    val isRefinedOnServer: Boolean,
    /** The log can still be corrected or discarded: it is in the sitting open on this phone, not yet handed to upload. */
    val isEditable: Boolean,
    /** The phone's own estimate, kept when the diameters above are the server's final values; null for a counted tag. */
    val estimateDiameterShortM: Double? = diameterShortM,
    val estimateDiameterLongM: Double? = diameterLongM,
    /**
     * The server's outline of the log, `[x, y]` points normalised to [photo] (the log's photo), when [isFinal] and the
     * server sent one (an older server does not). Draw it over the photo; display only, nothing is computed from it.
     */
    val finalPerimeter: List<List<Double>>? = null,
    /** The two diameter segments `[[x1, y1], [x2, y2]]` in the same space, with [finalPerimeter]. */
    val finalDiameterLines: List<List<List<Double>>>? = null,
    /**
     * What to draw over [photo]: the server's outline once final, else the box the phone measured in; the diameter
     * lines; the tag's corners (normalised to the photo). Display only; null for a counted tag.
     */
    val outline: LogOutline? = null,
    /** Pixels of [photo] (the log's crop), for fitting [outline] over it. */
    val photoWidth: Int? = null,
    val photoHeight: Int? = null,
    /** The server reports the log removed. */
    val isRemovedOnServer: Boolean = false,
    /**
     * The log detector's score, 0 to 1, for the box this log was measured in (the phone's last detection before
     * measuring). It says how sure the detector was that the box is a log end; it is not an accuracy of the diameters,
     * not a probability that the measurement is right, and it does not change when the server refines the log. Null for
     * a counted tag and for logs scanned by an SDK that did not record it.
     */
    val confidence: Double? = null,
    /**
     * A durable reference to the log's photo: the server image id once uploaded, and the log's box in it. The image id
     * stays valid after the phone releases its local [photo] (7 days after upload); read it with the organisation's
     * secret key: `GET /v1/images/{imageId}` (a fresh signed `download_url`), or `GET /v1/items/{id}?expand[]=photo`
     * (the item also carries `photo_ref` on the API). Null for a counted tag.
     */
    val photoReference: LogPhotoReference? = null,
) {
    /** This log's JAS volume in m³ on the values above (the same rule as `LogGroup.volume(Jas)`); null for a counted tag or a log without a length. */
    val jasVolumeM3: Double?
        get() {
            val s = diameterShortM ?: return null
            val l = diameterLongM ?: return null
            val len = lengthM ?: return null
            return JasVolume.volume(s, l, len)?.toDouble()
        }

    /** A short label for a log without a tag: the last six characters of its id, upper case ("#3F9A1C"). */
    val shortId: String get() = "#" + id.replace("-", "").takeLast(6).uppercase()
}

/** Where a group's data is. Saving is automatic: every log is on the phone before it is counted. */
public sealed class SaveStatus {
    public abstract val title: String

    /** Nothing scanned yet. */
    public object Empty : SaveStatus() {
        override val title: String = "Nothing scanned yet"
    }

    /** On this phone; scanning is still going on or upload has not started. */
    public object SavedOnPhone : SaveStatus() {
        override val title: String = "Saved on this phone"
    }

    /** On this phone, waiting for a connection. */
    public object WaitingForSignal : SaveStatus() {
        override val title: String = "Saved on this phone, waiting for signal"
    }

    /** Uploading; [progress] is 0 to 1. */
    public data class Uploading(val progress: Double) : SaveStatus() {
        override val title: String get() = "Saved — uploading ${Math.round(progress * 100)} %"
    }

    /** Everything is on the server. */
    public object Uploaded : SaveStatus() {
        override val title: String = "Uploaded"
    }

    /** Upload stopped and needs someone: [problem] says why. Nothing is lost. */
    public data class NeedsAttention(val problem: TimbereyeProblem) : SaveStatus() {
        override val title: String get() = problem.title
    }
}

public enum class VolumeRule { Jas }

/** A group's volume under a rule, computed on the phone: on the server's final values where it reported them, the device estimate elsewhere. */
public data class VolumeEstimate(
    val rule: VolumeRule,
    val m3: Double,
    /** Logs counted (measured and with a length). */
    val logs: Int,
    /** Measured logs left out because they have no length. */
    val logsWithoutLength: Int,
    /** Logs in [logs] whose values the server reported final. */
    val finalLogs: Int = 0,
) {
    /** Every counted log is final and none is left out for lack of a length: the volume will not change. */
    val isFinal: Boolean get() = logs > 0 && finalLogs == logs && logsWithoutLength == 0
}

/**
 * Which group a reference opens when it already has one (`Timbereye.group(reference, kind, existing = …)`).
 * [wire] is `existing` in `POST /groups/open`.
 */
public enum class ExistingGroupChoice(public val wire: String) {
    /** Continue the group last active within 12 hours, else start a new one. The default when nobody chose. */
    Auto("auto"),

    /** Continue the newest group with this reference (created when there is none). */
    Continue("continue"),

    /** Start a new group with this reference (any number of groups may share one). */
    New("new"),
}

/**
 * A group a typed reference already has (`Timbereye.lookupGroup`): what the worker sees before choosing "Continue
 * this one" or "Start a new one". From the server when there is signal, else from this phone's own records.
 */
public data class GroupMatch(
    /** Timbereye's group id, null for a group on this phone that has not reached the server. */
    val groupId: String?,
    val reference: String,
    val kind: GroupKind,
    val name: String?,
    /** Its logs (pieces). */
    val pieces: Int,
    /** When it was last scanned, null before its first scan. */
    val lastScannedAtMillis: Long?,
    val createdAtMillis: Long?,
    /** Its last scan, else its creation: what the 12-hour rule reads. */
    val lastActivityAtMillis: Long,
    /** The default choice: [ExistingGroupChoice.Continue] when last active within 12 hours, else [ExistingGroupChoice.New]. */
    val suggestion: ExistingGroupChoice,
    /** The server answered (else only this phone's records were read). */
    val isFromServer: Boolean,
) {
    /** "212 logs · last scanned 2 h ago" (or "started 3 d ago" before the first scan). */
    public fun summary(nowMillis: Long): String {
        val logs = if (pieces == 1) "1 log" else "$pieces logs"
        val at = lastScannedAtMillis
        return if (at != null) "$logs · last scanned ${ago(nowMillis - at)}" else "$logs · started ${ago(nowMillis - (createdAtMillis ?: lastActivityAtMillis))}"
    }

    private companion object {
        fun ago(ms: Long): String {
            val m = maxOf(0L, ms) / 60_000
            return when {
                m < 1 -> "just now"
                m < 60 -> "$m min ago"
                m < 48 * 60 -> "${m / 60} h ago"
                else -> "${m / (24 * 60)} d ago"
            }
        }
    }
}

/** What the scanner hands to its result callback when the worker leaves it. */
public data class GroupResult(
    /** Timbereye's group id, null until a group opened by reference reaches the server. */
    val id: String?,
    val reference: String?,
    val name: String?,
    val kind: GroupKind,
    val logs: List<ScannedLog>,
    /** Load-face photos taken in photo count. */
    val photos: Int,
    val volume: VolumeEstimate,
    val saveStatus: SaveStatus,
)

/** Something a developer or worker has to act on. Shown inside the scanner, and on `LogGroup.problem`. */
public sealed class TimbereyeProblem {
    public abstract val title: String
    public abstract val message: String

    /** `Timbereye.configure` was not called. Scans are saved; nothing uploads. */
    public object NotConfigured : TimbereyeProblem() {
        override val title: String = "Not connected to Timbereye"
        override val message: String =
            "Call Timbereye.configure(context, publishableKey = …) in Application.onCreate. Scans are kept on this phone and upload once it is configured."
    }

    /** The key is not a publishable key (a secret key must never ship in an app), or is malformed. */
    public data class InvalidKey(val reason: String) : TimbereyeProblem() {
        override val title: String get() = "This key cannot be used in an app"
        override val message: String get() = reason
    }

    /** The server refused the key or token (missing, revoked, expired and not renewable). */
    public data class CredentialsRejected(val reason: String) : TimbereyeProblem() {
        override val title: String get() = "Timbereye refused the app's key"
        override val message: String get() = "Scans are kept on this phone. Check the key in the developer console. ($reason)"
    }

    /** A live key, and live mode is not turned on for the organisation yet. */
    public object LiveModeNotEnabled : TimbereyeProblem() {
        override val title: String = "Live mode is not on yet"
        override val message: String =
            "Live keys work once Timbereye turns on live mode for the organisation. Use a te_test_ key until then. Scans are kept on this phone."
    }

    public object CameraDenied : TimbereyeProblem() {
        override val title: String = "Camera access is off"
        override val message: String = "Turn on camera access for this app in Settings to scan."
    }

    public object CameraRestricted : TimbereyeProblem() {
        override val title: String = "Camera is restricted"
        override val message: String = "This phone does not allow camera access (a device policy)."
    }

    /** The phone cannot run this mode (no camera, no detector, ...). */
    public data class ModeUnavailable(val mode: ScanMode, val reason: String) : TimbereyeProblem() {
        override val title: String get() = "${mode.title} is not available"
        override val message: String get() = reason
    }

    /** The server refused a scan for a reason retrying will not fix. */
    public data class UploadRefused(val reason: String) : TimbereyeProblem() {
        override val title: String get() = "Upload stopped"
        override val message: String get() = "Scans are kept on this phone. $reason"
    }

    /** The phone's storage could not be opened or written. */
    public data class Storage(val reason: String) : TimbereyeProblem() {
        override val title: String get() = "Cannot save on this phone"
        override val message: String get() = reason
    }

    /** The phone is nearly full: a capture was refused (nothing was counted) until space is freed. */
    public object StorageFull : TimbereyeProblem() {
        override val title: String = "Phone storage is full"
        override val message: String = "Nothing was saved. Free some space on this phone to continue scanning."
    }

    /** The key's daily limit is reached; uploads continue tomorrow (00:00 UTC) or when the limit is raised. */
    public object DailyLimitReached : TimbereyeProblem() {
        override val title: String = "Today's limit for this app is reached"
        override val message: String =
            "Scans are saved on this phone and upload automatically when the limit resets (midnight UTC), or sooner if your office raises it."
    }

    /** The key is restricted to other apps (`allowed_app_ids`). */
    public object AppNotAllowed : TimbereyeProblem() {
        override val title: String = "This app is not allowed to upload"
        override val message: String = "The app's key is limited to other apps. Scans are kept on this phone. Ask your office to allow this app."
    }

    /** The group's spec has no species or no length, so scanning logs cannot start ([SpecRequired]): set them first. */
    public object SpecNeeded : TimbereyeProblem() {
        override val title: String = "Set the species and length"
        override val message: String = "Every log needs a species and a length. Set them, then scan."
    }

    /** The server refused logs with no species or no length (400 `spec_required`). Nothing is lost: [LogGroup.setSpeciesAndLength]. */
    public object LogsNeedSpec : TimbereyeProblem() {
        override val title: String = "Species and length needed"
        override val message: String = "These logs need a species and a length before they can upload. Nothing is lost."
    }

    /**
     * The server refused counted tags it does not know yet: it makes their logs from the group's species, length and
     * diameter class, and the group has no diameter class (422 `assignment_required`). Nothing is lost: [LogGroup.setDiameterClass].
     */
    public object TagsNeedDiameterClass : TimbereyeProblem() {
        override val title: String = "New tags need a diameter class"
        override val message: String = "Some tags you counted are new to Timbereye. Choose their diameter class and the count uploads. Nothing is lost."
    }

    /**
     * The group is no longer in Timbereye (the server answered 404 for it): the office deleted it after this phone started
     * on it. Nothing is lost: [LogGroup.uploadToNewGroupWithSameReference].
     */
    public object GroupNoLongerInTimbereye : TimbereyeProblem() {
        override val title: String = "This group is no longer in Timbereye"
        override val message: String = "Nothing is lost. What is on this phone can upload to a new group with the same reference."
    }

    /** The species chosen for these logs was taken off the organisation's list (400 `species_unknown`): [LogGroup.chooseAnotherSpecies]. */
    public object SpeciesNotOnList : TimbereyeProblem() {
        override val title: String = "This species is no longer on your organisation's list"
        override val message: String = "Your office took it off the list after it was chosen here. Choose another species and the logs upload. Nothing is lost."
    }

    /**
     * A tag scanned here belongs to a log recorded in another group of the organisation (409 `item_move_not_allowed`).
     * Nothing is lost: [LogGroup.logsInOtherGroups] names them; [LogGroup.moveHere] or [LogGroup.leaveOut], then the rest uploads.
     */
    public object LogInAnotherGroup : TimbereyeProblem() {
        override val title: String = "A log you scanned is recorded in another group"
        override val message: String = "Moving it takes it out of the other group. Leaving it out keeps it there and uploads everything else."
    }

    /**
     * A test-mode sign-in of an organisation that has gone live (403 `organisation_now_live`): sign in again to keep
     * scanning ([signInAgainKeepingTestScans]). Test scans stay in test mode; they never become live data.
     */
    public object OrganisationNowLive : TimbereyeProblem() {
        override val title: String = "Your organisation is now live"
        override val message: String = "Sign in again to keep scanning. The scans on this phone were made in test mode and stay there."
    }

    /** The office signed this phone out of the app (or removed the person). Logs stay on the phone and upload after signing in again. */
    public object SignedOut : TimbereyeProblem() {
        override val title: String = "Signed out"
        override val message: String = "This phone was signed out. Logs are kept on this phone. Sign in again to upload them."
    }
}

/** Whether the log detector (needed by scale with QR tag) is on this phone. */
public sealed class DetectorStatus {
    /** The app did not ask for it (`configure(..., detector = Detector.Off)`, the default). */
    public object Off : DetectorStatus()

    /** Opening the model on this phone (downloaded or cached): "Getting ready…". */
    public object Loading : DetectorStatus()

    /** Downloading the model: [fraction] received, 0 to 1, or null when the server did not say its size. */
    public data class Downloading(val fraction: Double?) : DetectorStatus()

    /** Ready: [name] is `id@version` (the file name for a development model); [sizeBytes] the model file's size. */
    public data class Ready(val name: String, val sizeBytes: Long? = null) : DetectorStatus()

    /** Asked for; the server offers none (`GET /models/detector` answers 501, or 503 `model_unavailable`). */
    public object NotPublished : DetectorStatus()

    /** Asked for, and could not be downloaded ([Cause.Download]) or opened on this phone ([Cause.Load]): the reason in a line. */
    public data class Unavailable(val reason: String, val cause: Cause = Cause.Download) : DetectorStatus() {
        public enum class Cause {
            /** No signal, the server refused, or the download failed its check: retrying with signal may help. */
            Download,

            /** The model is here but did not open (runtime, memory, a bad file). */
            Load,
        }
    }
}

/** Whether a mode can run, for two readers: the worker ([workerMessage], what the scanner shows) and the developer ([developerReason], never shown to the worker). */
public data class ModeAvailabilityInfo(
    val mode: ScanMode,
    val isAvailable: Boolean,
    /** "Not available in this app", "Not available on this phone", "Needs a download — connect to signal", ... */
    val workerMessage: String?,
    val developerReason: String?,
)

/** One sitting at the camera, recorded by the SDK: read-only, for audit. */
public data class ScanRecord(
    /** The scan's `client_id` (on the phone and on the server). */
    val id: String,
    /** `scn_…` once uploaded. */
    val serverId: String?,
    val mode: ScanMode,
    val startedAtMillis: Long,
    val endedAtMillis: Long?,
    /** Model and OS of the phone. */
    val device: String,
    val appVersion: String?,
    val logs: Int,
    val photos: Int,
    val isUploaded: Boolean,
)

/** Thrown when a pass that makes logs ([ScanMode.makesLogs]) would start while the group's spec has no species or no length. */
public class SpecRequired(public val mode: ScanMode) : IllegalStateException(TimbereyeProblem.SpecNeeded.message)

/** A log scanned into a group whose tag the server found recorded in another group of the organisation. */
public data class LogInOtherGroup(
    val tag: String,
    /** The other group's id (`grp_…`), name and reference, as the server named them. */
    val groupId: String? = null,
    val groupName: String? = null,
    val groupReference: String? = null,
) {
    /** How the worker knows the other group: its name, else its reference. */
    val groupTitle: String get() = groupName ?: groupReference ?: "another group"
}
