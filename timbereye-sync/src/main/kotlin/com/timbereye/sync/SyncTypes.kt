// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

// The public vocabulary of the sync engine: configuration, connectivity, events and results. The
// protocol they implement is specified in the Android SDK

/** Whether the network is usable now. The Android layer implements it over `ConnectivityManager`; WorkManager's network constraint is the real gate. */
public fun interface Connectivity {
    public fun isOnline(): Boolean

    public companion object {
        public val ALWAYS_ONLINE: Connectivity = Connectivity { true }
    }
}

/** The steps of one scan's sync, in order (the sync notes section 3). [POLL] runs on `synced` scans only. */
public enum class SyncStep(public val raw: String) {
    CREATE_SCAN("create_scan"), GROUP_IMAGES("group_images"), ITEMS("items"), ITEM_IMAGES("item_images"),
    OBSERVATIONS("observations"), SUBMIT("submit"), POLL("poll"),
}

public data class SyncConfig(
    /** Images at or below this size (and without a started session) use the one-request multipart upload; larger ones a resumable session (protocol 7.1: 256 KiB). */
    val multipartMaxBytes: Long = 256 * 1024,
    /** First retry delay after a failed attempt (protocol 10.2: 15 s); doubles per consecutive failure up to [backoffMaxMillis] (1 h). Jittered to [50 %, 100 %). */
    val backoffBaseMillis: Long = 15_000,
    val backoffMaxMillis: Long = 3600L * 1000,
    /** After this many consecutive failures the scan stops retrying (`exhausted`) and needs `retryFailed`. */
    val maxConsecutiveFailures: Int = 24,
    /** Refinement polling: first delay, cap, and how long after submit to keep polling. */
    val pollBaseMillis: Long = 60_000,
    val pollMaxMillis: Long = 15L * 60 * 1000,
    val pollWindowMillis: Long = 24L * 3600 * 1000,
    /** Retention after confirmed upload plus grace (spec 4.4). Applied at the end of every pass. */
    val retention: RetentionPolicy = RetentionPolicy(),
)

/** Per-scan events for the host app's UI (honest state, spec 4.4). Delivered on the sync thread; exceptions thrown by the listener are swallowed. */
public sealed interface SyncEvent {
    public val scanId: String

    public class StateChanged(override val scanId: String, public val from: ScanState, public val to: ScanState) : SyncEvent
    public class StepCompleted(override val scanId: String, public val step: SyncStep) : SyncEvent
    public class ImageProgress(override val scanId: String, public val imageId: String, public val sentBytes: Long, public val totalBytes: Long) : SyncEvent
    public class ImageSkipped(override val scanId: String, public val imageId: String, public val reason: String) : SyncEvent
    public class AttemptFailed(
        override val scanId: String, public val step: SyncStep, public val message: String,
        /** When the scan is next due, or null for an auth failure (retry when the host has a token). */
        public val retryAtMillis: Long?, public val kind: FailureKind,
    ) : SyncEvent
    public class PermanentFailure(override val scanId: String, public val failure: SyncFailure) : SyncEvent
}

public fun interface SyncListener {
    public fun onEvent(event: SyncEvent)
}

/** What one call did to one scan. */
public sealed interface ScanSyncResult {
    public val scanId: String

    /** Every item and image is on the server and the scan was submitted: state `synced`. */
    public class Synced(override val scanId: String) : ScanSyncResult

    /** The server reported refined results: state `refined`. */
    public class Refined(override val scanId: String) : ScanSyncResult

    /** A refinement poll found the scan still processing; poll again at [nextPollAtMillis]. */
    public class Polled(override val scanId: String, public val serverStatus: String, public val nextPollAtMillis: Long) : ScanSyncResult

    /** Nothing to do now: offline, not yet due, polling finished, or no refinement for this method. */
    public class Skipped(override val scanId: String, public val reason: String, public val dueAtMillis: Long? = null) : ScanSyncResult

    /** The attempt failed in a way that can succeed later. The scan is `captured` again, due at [retryAtMillis] (null when [authRequired]). */
    public class Failed(
        override val scanId: String, public val step: SyncStep, public val message: String,
        public val retryAtMillis: Long?, public val kind: FailureKind,
    ) : ScanSyncResult {
        public val authRequired: Boolean get() = kind == FailureKind.AUTH
    }

    /** The engine gave up (4xx that cannot succeed, unusable local data, too many attempts). See `sync.failure`; `retryFailed` clears it. */
    public class PermanentlyFailed(override val scanId: String, public val failure: SyncFailure) : ScanSyncResult

    /** `requestStop` was honoured between steps; the scan is `captured` and due at once. */
    public class Cancelled(override val scanId: String) : ScanSyncResult
}

/** What kind of transient failure ended an attempt. */
public enum class FailureKind { NETWORK, AUTH, RATE_LIMITED, SERVER, OTHER }

/** Why a pass ended before visiting every due scan. */
public enum class StopReason { OFFLINE, AUTH_REQUIRED, NETWORK_ERROR, RATE_LIMITED, CANCELLED }

/**
 * The result of [SyncEngine.syncPending]. For a WorkManager `Worker`: if [hasPendingWork] return
 * `Result.retry()` (WorkManager's own backoff applies; [nextWakeUpAtMillis] says when the engine
 * itself will next find something due, so a periodic or delayed request can use it), else `Result.success()`.
 */
public class SyncPassResult(
    public val results: List<ScanSyncResult>,
    public val stoppedEarly: StopReason?,
    /** Earliest time any waiting scan (retry or poll) becomes due; null when nothing waits. `now` or earlier means "due already". */
    public val nextWakeUpAtMillis: Long?,
    /** True when some scan still needs a future pass: waiting, failed transiently, or not yet polled to completion. Permanent failures do not count. */
    public val hasPendingWork: Boolean,
    public val retention: RetentionReport,
)

/** What the host app shows for one scan. */
public data class ScanStatusView(
    val scanId: String,
    val state: ScanState,
    val serverStatus: String?,
    val attempts: Int,
    val nextAttemptAtMillis: Long?,
    val lastError: String?,
    val failure: SyncFailure?,
    val imagesConfirmed: Int,
    val imagesTotal: Int,
)

/**
 * Opens the server group of a `group_ref` scan and returns its id (`grp_...`): sync's step 0b
 * (the Timbereye sync protocol specification). Blocking, called on the sync thread before the scan is
 * created. The host (the front door) opens the local group once with `POST /groups/open` and the key
 * `<group_ref.local_id>:open`, with `:e<epoch>` when [epoch] (the scan's `sync.key_epoch`) is 1 or more.
 * Whatever it throws is classified as any step's failure (protocol 9); [GroupOpenException] carries a code.
 */
public fun interface GroupOpener {
    public fun open(ref: JournalGroupRef, defaults: JournalAttributes, epoch: Int): String
}

/**
 * A group opener's own refusal: [permanent] `group_unresolved` (the scan names no group the host knows), or a
 * transient one (sync backs off and tries again).
 */
public class GroupOpenException(public val code: String, public val permanent: Boolean, message: String) : Exception(message) {
    public companion object {
        public const val UNRESOLVED: String = "group_unresolved"
    }
}
