// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.api.ApiLimits
import com.timbereye.api.ImageResponse
import com.timbereye.api.ResumableUploader
import com.timbereye.api.TimbereyeApi
import com.timbereye.api.TimbereyeApiException
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Uploads the offline journal (spec 4.4): create scan, upload images, post item batches, submit,
 * then poll for refinement. A plain blocking worker: call [syncPending] from one thread (an Android
 * `Worker`'s `doWork`), one scan at a time. Every step is idempotent through client ids and
 * journal-derived `Idempotency-Key`s ([SyncKeys]) and its completion is written to the journal
 * before the next step, so a process death at any point is repaired by running again from the
 * reopened journal. The protocol is specified in the Android SDK; read it before changing this.
 *
 * Not thread-safe: use one engine per journal and call it from one thread at a time (except
 * [requestStop], which may be called from any thread).
 */
public class SyncEngine(
    private val journal: Journal,
    private val api: TimbereyeApi,
    private val uploader: ResumableUploader,
    private val connectivity: Connectivity = Connectivity.ALWAYS_ONLINE,
    private val config: SyncConfig = SyncConfig(),
    private val listener: SyncListener? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Jitter source in [0, 1). */
    private val random: () -> Double = { Math.random() },
    /** Step 0b for scans with a `group_ref` and no `group_id` (protocol 17); null: such a scan fails `group_unresolved`. */
    private val groupOpener: GroupOpener? = null,
) {
    @Volatile
    private var stopRequested = false

    /** Asks the running pass to stop between steps (a Worker being stopped). The current scan returns to `captured`, due at once. */
    public fun requestStop() {
        stopRequested = true
    }

    // ---- public API ----

    /**
     * One pass: every due scan in journal order (interrupted `syncing` scans first, then ended
     * `captured` scans oldest first, then `synced` scans due for a refinement poll), then retention.
     * Stops early when offline, when the token is refused, or when the network or rate limit makes
     * the rest pointless.
     */
    public fun syncPending(): SyncPassResult {
        stopRequested = false
        val results = ArrayList<ScanSyncResult>()
        var stopped: StopReason? = null
        for (id in dueScanIds(clock())) {
            if (stopRequested) { stopped = StopReason.CANCELLED; break }
            if (!connectivity.isOnline()) { stopped = StopReason.OFFLINE; break }
            val r = syncScan(id, force = false)
            results += r
            stopped = when {
                r is ScanSyncResult.Cancelled -> StopReason.CANCELLED
                r is ScanSyncResult.Failed && r.kind == FailureKind.AUTH -> StopReason.AUTH_REQUIRED
                r is ScanSyncResult.Failed && r.kind == FailureKind.NETWORK -> StopReason.NETWORK_ERROR
                r is ScanSyncResult.Failed && r.kind == FailureKind.RATE_LIMITED -> StopReason.RATE_LIMITED
                else -> null
            }
            if (stopped != null) break
        }
        val retention = journal.applyRetention(config.retention, clock())
        val (wake, pending) = pendingWork()
        return SyncPassResult(results, stopped, wake, pending, retention)
    }

    /**
     * Syncs (or polls) one scan now. With [force] the retry delay is ignored (a "sync now" button);
     * a scan with a recorded failure still needs [retryFailed].
     */
    public fun syncScan(id: String, force: Boolean = true): ScanSyncResult {
        var m = journal.manifest(id)
        if (m.sync.failure != null) {
            if (m.state == ScanState.SYNCING) setState(id, ScanState.CAPTURED, "failed: ${m.sync.failure!!.code ?: m.sync.failure!!.kind}")
            return ScanSyncResult.Skipped(id, "failed")
        }
        return when (m.state) {
            ScanState.REFINED -> ScanSyncResult.Skipped(id, "refined")
            ScanState.SYNCED -> {
                // The journal follows the server: a scan whose submit said `refined` (qr_count) but crashed before the move.
                if (m.sync.serverStatus == "refined") {
                    setState(id, ScanState.REFINED, null)
                    ScanSyncResult.Refined(id)
                } else {
                    poll(m, force)
                }
            }
            ScanState.CAPTURED, ScanState.SYNCING -> {
                if (!m.isEnded) return ScanSyncResult.Skipped(id, "capture not ended")
                val due = m.sync.nextAttemptAtMillis
                if (m.state == ScanState.CAPTURED && !force && due != null && due > clock()) return ScanSyncResult.Skipped(id, "not due", due)
                if (!connectivity.isOnline()) return ScanSyncResult.Skipped(id, "offline")
                if (m.state == ScanState.CAPTURED) {
                    setState(id, ScanState.SYNCING, null)
                    m = journal.manifest(id)
                }
                upload(id)
            }
        }
    }

    /**
     * Protocol 9.3: clears a recorded failure, resets `consecutive_failures` and `next_attempt_at`, so the
     * scan is tried again at the next pass. After a `permanent` failure the idempotency keys change
     * (`key_epoch + 1`), because the server replays a stored 4xx for 24 hours under the old key; an
     * `exhausted` failure keeps the epoch (its causes were never stored).
     */
    public fun retryFailed(id: String) {
        val f = journal.manifest(id).sync.failure ?: return
        journal.updateSync(id) {
            it.copy(failure = null, nextAttemptAtMillis = null, consecutiveFailures = 0, keyEpoch = if (f.kind == "permanent") it.keyEpoch + 1 else it.keyEpoch)
        }
    }

    /** What to show the user for every scan: honest state, server status, failure, upload counts. */
    public fun scanStatuses(): List<ScanStatusView> = journal.scans().map { m ->
        val live = m.images.filter { it.localDeletedAtMillis == null || it.upload.status == UploadStatus.CONFIRMED }
        ScanStatusView(
            m.clientId, m.state, m.sync.serverStatus, m.sync.attempts, m.sync.nextAttemptAtMillis, m.sync.lastError, m.sync.failure,
            m.images.count { it.upload.status == UploadStatus.CONFIRMED }, live.size,
        )
    }

    /** Runs retention now (also done at the end of every pass). */
    public fun applyRetention(): RetentionReport = journal.applyRetention(config.retention, clock())

    // ---- scheduling ----

    private fun dueScanIds(now: Long): List<String> {
        val pending = journal.pendingSync().filter { m ->
            m.sync.failure == null && (m.state == ScanState.SYNCING || m.sync.nextAttemptAtMillis.let { it == null || it <= now })
        }
        val synced = journal.scans().filter { it.state == ScanState.SYNCED && it.sync.failure == null && (it.sync.serverStatus == "refined" || pollDue(it, now)) }
        return (pending + synced).map { it.clientId }
    }

    /** Polling applies to scale scans in `synced`, until refined, failed, unavailable or the window after submit ends (protocol 11.1). */
    private fun pollable(m: ScanManifest): Boolean =
        m.state == ScanState.SYNCED && SyncMapping.refines(m.scan.method) && m.sync.failure == null &&
            m.sync.serverStatus != "failed" && m.sync.serverStatus != "unavailable" &&
            clock() - (m.sync.submittedAtMillis ?: 0L) <= config.pollWindowMillis

    private fun pollDue(m: ScanManifest, now: Long): Boolean = pollable(m) && m.sync.nextPollAtMillis.let { it == null || it <= now }

    /** The earliest time anything waiting becomes due, and whether anything still needs a future pass. */
    private fun pendingWork(): Pair<Long?, Boolean> {
        var wake: Long? = null
        var pending = false
        for (m in journal.scans()) {
            if (m.sync.failure != null) continue
            val at: Long = when {
                (m.state == ScanState.CAPTURED && m.isEnded) -> m.sync.nextAttemptAtMillis ?: clock()
                m.state == ScanState.SYNCING -> clock()
                m.state == ScanState.SYNCED && m.sync.serverStatus == "refined" -> clock()
                pollable(m) -> m.sync.nextPollAtMillis ?: clock()
                else -> continue
            }
            pending = true
            wake = if (wake == null) at else minOf(wake, at)
        }
        return wake to pending
    }

    // ---- one scan ----

    private class StopRequested : Exception()

    /** Local data or a server answer the engine cannot repair: permanent for this scan, with a stable code. */
    private class LocalFailure(val code: String, message: String) : Exception(message)

    /** The bytes must be uploaded again (protocol 7.4). */
    private class NeedsReupload(message: String) : Exception(message)

    /** The protocol step name (section 5.1) of the request in flight, recorded in `failure.step`. */
    private var stepName = "scan"

    private fun checkStop() {
        if (stopRequested) throw StopRequested()
    }

    private fun upload(id: String): ScanSyncResult {
        var step = SyncStep.CREATE_SCAN
        try {
            step = SyncStep.CREATE_SCAN
            openGroupStep(id)
            createScanStep(id)
            step = SyncStep.GROUP_IMAGES
            imagesStep(id, ImageSubject.GROUP)
            step = SyncStep.ITEMS
            itemsStep(id)
            step = SyncStep.ITEM_IMAGES
            imagesStep(id, ImageSubject.ITEM)
            step = SyncStep.OBSERVATIONS
            observationsStep(id)
            step = SyncStep.SUBMIT
            submitStep(id)
            return ScanSyncResult.Synced(id)
        } catch (e: StopRequested) {
            setState(id, ScanState.CAPTURED, "cancelled")
            return ScanSyncResult.Cancelled(id)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            setState(id, ScanState.CAPTURED, "interrupted")
            return ScanSyncResult.Cancelled(id)
        } catch (e: TimbereyeApiException) {
            return failAttempt(id, step, classify(e))
        } catch (e: LocalFailure) {
            return failAttempt(id, step, classify(e))
        } catch (e: GroupOpenException) {
            return failAttempt(id, step, classify(e))
        } catch (e: JournalException.Io) {
            // The journal itself cannot be written (disk full): nothing can be recorded, nothing is claimed.
            return ScanSyncResult.Failed(id, step, "journal write failed: ${e.message}", null, FailureKind.OTHER)
        }
    }

    /** Records progress and resets the consecutive-failure count: any success of a step ends a failing streak. */
    private fun progress(id: String, change: (SyncProgress) -> SyncProgress) {
        journal.updateSync(id) { change(it).copy(consecutiveFailures = 0) }
    }

    private fun clearFailureStreak(id: String) {
        if (journal.manifest(id).sync.consecutiveFailures != 0) journal.updateSync(id) { it.copy(consecutiveFailures = 0) }
    }

    /**
     * Step 0b (protocol 17): a scan captured for a group named only on the device gets its `group_id` before
     * the scan is created, so the scan, its items and its group images land in that group. Never creates an
     * ungrouped scan in its place.
     */
    private fun openGroupStep(id: String) {
        val m = journal.manifest(id)
        val ref = m.scan.groupRef ?: return
        if (m.scan.groupId != null || m.sync.serverScanId != null) return
        stepName = "group"
        val opener = groupOpener
            ?: throw LocalFailure(GroupOpenException.UNRESOLVED, "the scan names group ${ref.kind} ${ref.externalRef}, and no group opener is configured")
        val groupId = try {
            opener.open(ref, m.scan.attributes, m.sync.keyEpoch)
        } catch (e: GroupOpenException) {
            if (e.permanent) throw LocalFailure(e.code, e.message ?: e.code)
            throw e
        }
        journal.assignGroup(id, groupId)
        clearFailureStreak(id)
    }

    private fun createScanStep(id: String) {
        stepName = "scan"
        val m = journal.manifest(id)
        if (m.sync.serverScanId != null) return
        val r = api.createScan(SyncMapping.scanCreate(m), SyncKeys.createScan(id, m.sync.keyEpoch))
        progress(id) { it.copy(serverScanId = r.id) }
        emit(SyncEvent.StepCompleted(id, SyncStep.CREATE_SCAN))
    }

    private fun itemsStep(id: String) {
        stepName = "batch"
        val m = journal.manifest(id)
        val sid = m.sync.serverScanId!!
        for ((n, batch) in SyncMapping.itemBatches(m).withIndex()) {
            checkStop()
            val cur = journal.manifest(id).sync
            if (batch.all { it.clientId in cur.itemsPosted && it.clientId in cur.itemServerIds }) continue
            val res = api.addScanItems(sid, SyncMapping.items(m, batch), SyncKeys.itemBatch(id, n, cur.keyEpoch))
            // One entry per input, in input order, each echoing the input's client_id; anything else is a proxy's answer.
            if (res.items.size != batch.size || batch.indices.any { res.items[it].clientId != null && res.items[it].clientId != batch[it].clientId }) {
                throw TimbereyeApiException.BadResponse("the item batch response does not match the ${batch.size} items sent", 200, null)
            }
            // One manifest write records both: a crash can never leave an item posted but unmapped.
            progress(id) { s ->
                s.copy(
                    itemsPosted = (s.itemsPosted + batch.map { it.clientId }).distinct(),
                    itemServerIds = s.itemServerIds + batch.indices.associate { batch[it].clientId to res.items[it].id },
                )
            }
        }
        emit(SyncEvent.StepCompleted(id, SyncStep.ITEMS))
    }

    private fun observationsStep(id: String) {
        stepName = "observations"
        val m = journal.manifest(id)
        val sid = m.sync.serverScanId!!
        val total = m.observations.size
        for ((n, batch) in SyncMapping.observationBatches(m).withIndex()) {
            checkStop()
            val cur = journal.manifest(id).sync
            val after = minOf((n + 1) * ApiLimits.MAX_OBSERVATIONS_PER_BATCH, total)
            if (cur.observationsPosted >= after) continue
            api.addScanObservations(sid, SyncMapping.observations(batch), SyncKeys.observationBatch(id, n, cur.keyEpoch))
            progress(id) { it.copy(observationsPosted = maxOf(it.observationsPosted, after)) }
        }
        emit(SyncEvent.StepCompleted(id, SyncStep.OBSERVATIONS))
    }

    private fun imagesStep(id: String, subject: ImageSubject) {
        for (imageId in journal.manifest(id).images.filter { it.subject == subject }.map { it.clientId }) {
            checkStop()
            val m = journal.manifest(id)
            val img = m.images.first { it.clientId == imageId }
            if (img.upload.status == UploadStatus.CONFIRMED || img.localDeletedAtMillis != null) continue
            var itemServerId: String? = null
            if (subject == ImageSubject.ITEM) {
                itemServerId = img.itemClientId?.let { m.sync.itemServerIds[it] }
                if (itemServerId == null) {
                    // The item was not posted (a method without items, or an item without a measurement): the API has nothing to attach the image to.
                    emit(SyncEvent.ImageSkipped(id, imageId, "its item is not posted for method ${m.scan.method.raw}"))
                    continue
                }
            } else if (m.scan.groupId == null) {
                emit(SyncEvent.ImageSkipped(id, imageId, "a group image needs the scan to have a group_id"))
                continue
            }
            uploadImage(id, imageId, itemServerId)
            clearFailureStreak(id)
        }
        emit(SyncEvent.StepCompleted(id, if (subject == ImageSubject.GROUP) SyncStep.GROUP_IMAGES else SyncStep.ITEM_IMAGES))
    }

    /**
     * Uploads one image (protocol 7). The path (multipart or session) is chosen from the image's size
     * and whether a session was ever started; a refused or lost upload bumps `upload.generation`
     * durably and starts again, at most [MAX_GENERATION] - 1 times.
     */
    private fun uploadImage(id: String, imageId: String, itemServerId: String?) {
        val file = journal.imageFile(id, imageId)
        val first = journal.manifest(id).images.first { it.clientId == imageId }
        if (!file.isFile) throw LocalFailure("local_image_missing", "image $imageId is gone from the device before upload")
        if (file.length() != first.byteCount.toLong() || sha256Hex(file) != first.sha256) {
            throw LocalFailure("local_image_corrupt", "image $imageId no longer matches the hash recorded when it was captured")
        }
        while (true) {
            checkStop()
            val m = journal.manifest(id)
            val img = m.images.first { it.clientId == imageId }
            try {
                if (img.upload.serverId == null && img.byteCount <= config.multipartMaxBytes) {
                    uploadMultipart(id, m, img, file, itemServerId)
                } else {
                    uploadSession(id, m, img, file, itemServerId)
                }
                return
            } catch (e: NeedsReupload) {
                if (img.upload.generation >= MAX_GENERATION) {
                    throw LocalFailure("upload_verification_failed", "image $imageId was refused ${MAX_GENERATION - 1} times after being uploaded again: ${e.message}")
                }
                journal.restartUpload(id, imageId)
            }
        }
    }

    private fun sourceServerId(m: ScanManifest, img: JournalImage): String? =
        img.sourceImageClientId?.let { src -> m.images.firstOrNull { it.clientId == src }?.upload?.serverId }

    private fun uploadMultipart(id: String, m: ScanManifest, img: JournalImage, file: File, itemServerId: String?) {
        stepName = "image"
        val sid = m.sync.serverScanId!!
        val epoch = m.sync.keyEpoch
        val gen = img.upload.generation
        val r = try {
            api.uploadScanImage(sid, SyncMapping.multipart(img, itemServerId, sourceServerId(m, img), file.readBytes()), SyncKeys.imageMultipart(id, img.clientId, gen, epoch))
        } catch (e: TimbereyeApiException.Api) {
            if (e.status == 409 && e.code == "upload_hash_mismatch") throw NeedsReupload("the server received different bytes")
            throw e
        }
        if (r.sha256 != null && r.sha256 != img.sha256) throw NeedsReupload("the server's hash differs from the journal's")
        val done = if (r.isUploaded) r else complete(id, img, r.id, epoch)
        journal.markImage(id, img.clientId, UploadStatus.CONFIRMED, done.id)
    }

    private fun complete(id: String, img: JournalImage, serverImageId: String, epoch: Int): ImageResponse {
        stepName = "complete"
        try {
            return api.completeImageUpload(serverImageId, SyncKeys.imageComplete(id, img.clientId, img.upload.generation, epoch))
        } catch (e: TimbereyeApiException.Api) {
            if (e.status == 409 && (e.code == "upload_incomplete" || e.code == "upload_hash_mismatch")) throw NeedsReupload("complete refused: ${e.code}")
            throw e
        }
    }

    private fun uploadSession(id: String, m: ScanManifest, img: JournalImage, file: File, itemServerId: String?) {
        val sid = m.sync.serverScanId!!
        val epoch = m.sync.keyEpoch
        val gen = img.upload.generation
        if (img.upload.status != UploadStatus.UPLOADED) {
            stepName = "session"
            val known = img.upload.serverId
            val key = SyncKeys.imageSession(id, img.clientId, gen, epoch)
            val session = if (known != null && gen >= 2) {
                api.createImageSession(known, key)
            } else {
                api.createImageUploadSession(SyncMapping.createImage(m, img, sid, itemServerId, sourceServerId(m, img)), key)
            }
            // Remember the server's image id before sending bytes: a crash now still knows which image to complete.
            if (known != session.image.id) journal.markImage(id, img.clientId, UploadStatus.PENDING, session.image.id)
            val uri = session.sessionUri
            if (uri == null) {
                // Already uploaded on the server (a repeated create after the window): nothing to send.
                journal.markImage(id, img.clientId, UploadStatus.CONFIRMED, session.image.id)
                return
            }
            if (!uri.startsWith("https://") && !uri.startsWith("http://")) {
                throw LocalFailure("session_uri_unsupported", "the server issued an upload session that is not an http(s) URL")
            }
            try {
                uploader.upload(uri, file, img.byteCount.toLong()) { sent ->
                    checkStop()
                    emit(SyncEvent.ImageProgress(id, img.clientId, sent, img.byteCount.toLong()))
                }
            } catch (e: TimbereyeApiException.UploadSessionExpired) {
                throw NeedsReupload("the upload session is gone")
            }
            journal.markImage(id, img.clientId, UploadStatus.UPLOADED)
        }
        val serverId = journal.manifest(id).images.first { it.clientId == img.clientId }.upload.serverId!!
        val done = complete(id, img, serverId, epoch)
        journal.markImage(id, img.clientId, UploadStatus.CONFIRMED, done.id)
    }

    private fun submitStep(id: String) {
        stepName = "submit"
        val m = journal.manifest(id)
        val sid = m.sync.serverScanId!!
        checkStop()
        // Idempotent on the server: a repeat, inside or beyond the 24-hour window, returns the scan with 200.
        val status = api.submitScan(sid, m.scan.endedAtMillis, SyncKeys.submit(id, m.sync.keyEpoch)).status
        val now = clock()
        progress(id) {
            val at = it.submittedAtMillis ?: now
            it.copy(
                submittedAtMillis = at, serverStatus = status, pollAttempts = 0,
                nextPollAtMillis = if (SyncMapping.refines(m.scan.method)) at + config.pollBaseMillis else null,
            )
        }
        setState(id, ScanState.SYNCED, null)
        // The journal follows the server: qr_count never refines and the server answers `refined` at submit.
        if (status == "refined") setState(id, ScanState.REFINED, null)
        emit(SyncEvent.StepCompleted(id, SyncStep.SUBMIT))
    }

    // ---- refinement polling ----

    private fun poll(m: ScanManifest, force: Boolean): ScanSyncResult {
        val id = m.clientId
        if (!SyncMapping.refines(m.scan.method)) return ScanSyncResult.Skipped(id, "no refinement for ${m.scan.method.raw}")
        if (m.sync.serverStatus == "failed" || m.sync.serverStatus == "unavailable") return ScanSyncResult.Skipped(id, "polling stopped: ${m.sync.serverStatus}")
        if (clock() - (m.sync.submittedAtMillis ?: 0L) > config.pollWindowMillis) return ScanSyncResult.Skipped(id, "poll window over")
        val due = m.sync.nextPollAtMillis
        if (!force && due != null && due > clock()) return ScanSyncResult.Skipped(id, "not due", due)
        if (!connectivity.isOnline()) return ScanSyncResult.Skipped(id, "offline")
        try {
            val scan = api.getScan(m.sync.serverScanId ?: return ScanSyncResult.Skipped(id, "no server scan id"))
            val now = clock()
            val p = m.sync.pollAttempts + 1
            return when (scan.status) {
                "refined" -> {
                    journal.updateSync(id) { it.copy(serverStatus = "refined", nextPollAtMillis = null, pollAttempts = p) }
                    setState(id, ScanState.REFINED, null)
                    ScanSyncResult.Refined(id)
                }
                "failed" -> {
                    // A polling outcome, not an upload failure: the device estimate stays effective and nothing is retryable.
                    journal.updateSync(id) { it.copy(serverStatus = "failed", nextPollAtMillis = null, pollAttempts = p) }
                    ScanSyncResult.Skipped(id, "the server reported scan status failed")
                }
                else -> {
                    val next = now + pollDelay(p)
                    journal.updateSync(id) { it.copy(serverStatus = scan.status, nextPollAtMillis = next, pollAttempts = p) }
                    ScanSyncResult.Polled(id, scan.status, next)
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return ScanSyncResult.Cancelled(id)
        } catch (e: TimbereyeApiException) {
            val c = classify(e)
            val now = clock()
            if (c.permanent) {
                journal.updateSync(id) { it.copy(serverStatus = "unavailable", nextPollAtMillis = null) }
                return ScanSyncResult.Skipped(id, "polling stopped: ${c.message}")
            }
            // The scan is already `synced`: nothing goes back, and poll failures never count toward consecutive_failures.
            val p = m.sync.pollAttempts + 1
            val next = if (c.kind == FailureKind.AUTH) null else now + maxOf(pollDelay(p), c.retryAfterMillis ?: 0)
            journal.updateSync(id) { it.copy(nextPollAtMillis = next ?: it.nextPollAtMillis, pollAttempts = if (c.kind == FailureKind.AUTH) it.pollAttempts else p) }
            emit(SyncEvent.AttemptFailed(id, SyncStep.POLL, c.message, next, c.kind))
            return ScanSyncResult.Failed(id, SyncStep.POLL, c.message, next, c.kind)
        }
    }

    /** The wait after the p-th poll (p >= 1): `min(15 min, 60 s * 2^p) * j` (protocol 11.1). */
    private fun pollDelay(p: Int): Long = jitter(minOf(config.pollMaxMillis, config.pollBaseMillis shl minOf(p, 20)))

    // ---- failure handling ----

    private class Classified(
        val permanent: Boolean, val kind: FailureKind, val status: Int?, val code: String?, val message: String,
        val requestId: String?, val retryAfterMillis: Long?, val details: Map<String, String>? = null,
    )

    private fun classify(e: Exception): Classified = when (e) {
        is LocalFailure -> Classified(true, FailureKind.OTHER, null, e.code, e.message ?: e.code, null, null)
        is GroupOpenException -> Classified(e.permanent, FailureKind.SERVER, null, e.code, e.message ?: e.code, null, null)
        is TimbereyeApiException.Authentication -> Classified(false, FailureKind.AUTH, 401, e.code, "the token was refused: ${e.message}", e.requestId, null)
        is TimbereyeApiException.TokenUnavailable -> Classified(false, FailureKind.AUTH, null, "token_unavailable", e.message ?: "no token", null, null)
        is TimbereyeApiException.Connection -> Classified(false, FailureKind.NETWORK, null, null, e.message ?: "network error", null, null)
        is TimbereyeApiException.UploadSessionExpired -> Classified(false, FailureKind.OTHER, null, "upload_session_expired", e.message ?: "upload session expired", null, null)
        is TimbereyeApiException.Storage -> Classified(false, if (e.status == 429) FailureKind.RATE_LIMITED else FailureKind.SERVER, e.status, null, e.message ?: "storage error", null, null)
        is TimbereyeApiException.BadResponse -> Classified(false, FailureKind.SERVER, e.status, null, e.message ?: "bad response", e.requestId, null)
        is TimbereyeApiException.Integrity -> Classified(false, FailureKind.OTHER, null, "integrity", e.message ?: "integrity", null, null)
        is TimbereyeApiException.Api -> {
            val s = e.status
            val permanent = (s in 400..499 && s != 408 && s != 429 && !(s == 409 && e.code == "idempotency_request_in_progress")) || s == 501
            val kind = when {
                s == 429 -> FailureKind.RATE_LIMITED
                s >= 500 || s == 409 || s == 408 -> FailureKind.SERVER
                else -> FailureKind.OTHER
            }
            Classified(permanent, kind, s, e.code, e.message ?: "HTTP $s", e.requestId, e.retryAfterMillis?.coerceAtMost(MAX_RETRY_AFTER_MILLIS), e.details)
        }
        else -> throw e
    }

    private fun failAttempt(id: String, step: SyncStep, c: Classified): ScanSyncResult {
        val now = clock()
        val m = journal.manifest(id)
        if (c.permanent) return recordFailure(id, "permanent", c, now)
        if (c.kind == FailureKind.AUTH) {
            // Not the scan's fault and not counted: the host has to supply a working token, then call again.
            journal.updateSync(id) { it.copy(attempts = maxOf(0, it.attempts - 1), nextAttemptAtMillis = null) }
            setState(id, ScanState.CAPTURED, "auth: ${c.message}".take(200))
            emit(SyncEvent.AttemptFailed(id, step, c.message, null, FailureKind.AUTH))
            return ScanSyncResult.Failed(id, step, c.message, null, FailureKind.AUTH)
        }
        val n = m.sync.consecutiveFailures + 1
        if (n >= config.maxConsecutiveFailures) {
            journal.updateSync(id) { it.copy(consecutiveFailures = n) }
            return recordFailure(id, "exhausted", c, now)
        }
        val retryAt = now + maxOf(backoff(n), c.retryAfterMillis ?: 0)
        journal.updateSync(id) { it.copy(consecutiveFailures = n, nextAttemptAtMillis = retryAt) }
        setState(id, ScanState.CAPTURED, "$stepName: ${c.message}".take(200))
        emit(SyncEvent.AttemptFailed(id, step, c.message, retryAt, c.kind))
        return ScanSyncResult.Failed(id, step, c.message, retryAt, c.kind)
    }

    private fun recordFailure(id: String, kind: String, c: Classified, now: Long): ScanSyncResult {
        val f = SyncFailure(kind, stepName, c.status, c.code, c.message, c.requestId, now, c.details)
        // The failure is recorded before the state moves: a crash in between leaves `syncing` + failure, which the next call normalises.
        journal.updateSync(id) { it.copy(failure = f, nextAttemptAtMillis = null) }
        setState(id, ScanState.CAPTURED, "$kind: ${c.code ?: c.message}".take(200))
        emit(SyncEvent.PermanentFailure(id, f))
        return ScanSyncResult.PermanentlyFailed(id, f)
    }

    /** Protocol 10.2: `min(1 h, 15 s * 2^(n-1))` times a jitter in [0.5, 1). */
    private fun backoff(n: Int): Long = jitter(minOf(config.backoffMaxMillis, config.backoffBaseMillis shl minOf(maxOf(n, 1) - 1, 20)))

    private fun jitter(ceiling: Long): Long = Math.round(ceiling * (0.5 + 0.5 * random()))

    // ---- helpers ----

    private fun setState(id: String, to: ScanState, note: String?) {
        val from = journal.manifest(id).state
        journal.transition(id, to, note)
        emit(SyncEvent.StateChanged(id, from, to))
    }

    private fun emit(e: SyncEvent) {
        try {
            listener?.onEvent(e)
        } catch (_: Exception) {
            // A listener must not break a sync.
        }
    }

    private companion object {
        /** `upload.generation` reaches this after three re-uploads; one more refusal is permanent `upload_verification_failed`. */
        const val MAX_GENERATION = 4
        const val MAX_RETRY_AFTER_MILLIS = 3600L * 1000

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        }
    }
}
