// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.LogEstimate
import com.timbereye.capture.QRCountSession
import com.timbereye.capture.QRScaleSession
import com.timbereye.sync.ImageDraft
import com.timbereye.sync.ItemDraft
import com.timbereye.sync.Journal
import com.timbereye.sync.JournalException
import com.timbereye.sync.ScanDraft
import com.timbereye.sync.ScanMethod
import java.io.IOException

/** What the coordinator writes to. [JournalCaptureStore] is the real one; tests inject failures. */
public interface CaptureStore {
    public fun createScan(draft: ScanDraft): String

    public fun addItem(scan: String, item: ItemDraft, image: ImageDraft?): String

    public fun addGroupImage(scan: String, image: ImageDraft): String

    public fun recordObservations(scan: String, payloads: List<String>)

    public fun endScan(scan: String)

    /** Usable bytes on the journal's volume (`StatFs.availableBytes` on Android). */
    public fun freeBytes(): Long

    /** A worker's correction of an item's species, length or grade while the scan is open. */
    public fun updateItemAttributes(scan: String, item: String, attributes: ItemAttributes): Unit =
        throw UnsupportedOperationException("this store cannot correct items")

    /** A worker's discard of an item (and its image) while the scan is open. */
    public fun removeItem(scan: String, item: String): Unit = throw UnsupportedOperationException("this store cannot discard items")
}

public class JournalCaptureStore(private val journal: Journal, private val free: () -> Long) : CaptureStore {
    override fun createScan(draft: ScanDraft): String = journal.createScan(draft).clientId

    override fun addItem(scan: String, item: ItemDraft, image: ImageDraft?): String = journal.addItem(scan, item, image)

    override fun addGroupImage(scan: String, image: ImageDraft): String = journal.addGroupImage(scan, image)

    override fun recordObservations(scan: String, payloads: List<String>): Unit = journal.recordObservations(scan, payloads)

    override fun endScan(scan: String): Unit = journal.endScan(scan)

    override fun freeBytes(): Long = free()

    override fun updateItemAttributes(scan: String, item: String, attributes: ItemAttributes): Unit = journal.updateItemAttributes(scan, item, attributes)

    override fun removeItem(scan: String, item: String): Unit = journal.removeItem(scan, item)
}

/** Result of offering a capture. Only [Accepted] may tick the UI. */
public sealed class CaptureOutcome {
    /** On disk: the manifest write returned. */
    public data class Accepted(val clientId: String, val countInScan: Int) : CaptureOutcome()

    /** The engine's session rule or the mode refused it; nothing was written. */
    public data class Refused(val reason: RefusalReason) : CaptureOutcome()

    /** Not enough space; nothing was written (checked before writing, and recognised after a failed write). */
    public data class StorageFull(val freeBytes: Long) : CaptureOutcome()

    /** The write failed for another reason; the capture is NOT recorded and must not be ticked. */
    public data class WriteFailed(val message: String) : CaptureOutcome()
}

public enum class RefusalReason(public val raw: String) {
    NO_ACTIVE_SCAN("no_active_scan"),
    WRONG_MODE("wrong_mode"),

    /** QR scale: a tag measures at most one log per scan (`QRScaleSession`). */
    TAG_ALREADY_USED("tag_already_used"),
}

/** The coordinator's state, for the UI. */
public sealed class CoordinatorState {
    public object Idle : CoordinatorState()

    public data class Active(
        val scanId: String,
        val method: ScanMethod,
        val accepted: Int,
        val countedTags: List<String>,
        val lastEstimate: LogEstimate?,
        val storage: StorageState,
        val lastProblem: CaptureOutcome?,
    ) : CoordinatorState()

    public data class Ended(val scanId: String, val method: ScanMethod, val accepted: Int) : CoordinatorState()
}

/**
 * One scan at a time: opens it in the journal, applies the engine's session rules and journals every
 * accepted capture BEFORE reporting it (spec 4.4, "journal first"): an [CaptureOutcome.Accepted] is
 * returned only after `Journal` returned, and a session rule records the capture only after the
 * write (a failed write leaves the tag free to be measured again, like a failed anchor on the iPhone).
 *
 * Blocking and synchronized: call from the capture executor, never the main thread.
 */
public class CaptureCoordinator(
    private val store: CaptureStore,
    private val storage: StoragePolicy = StoragePolicy(),
    /** Called once a scan is ended in the journal: the hand-off to sync (enqueue the worker). */
    private val onScanEnded: (String) -> Unit = {},
    private val listener: (CoordinatorState) -> Unit = {},
) {
    public var state: CoordinatorState = CoordinatorState.Idle
        private set

    private var scaleSession = QRScaleSession()
    private var countSession = QRCountSession()

    /** The tag of each item measured in the open scan, so a discard frees it to measure again. */
    private val itemTags = HashMap<String, String?>()

    @Synchronized
    public fun start(draft: ScanDraft): CaptureOutcome {
        val current = state
        if (current is CoordinatorState.Active) return CaptureOutcome.Refused(RefusalReason.WRONG_MODE)
        val free = store.freeBytes()
        if (storage.state(free) == StorageState.FULL) return CaptureOutcome.StorageFull(free)
        val id = try {
            store.createScan(draft)
        } catch (e: Exception) {
            return writeFailure(e)
        }
        scaleSession = QRScaleSession()
        countSession = QRCountSession()
        itemTags.clear()
        publish(CoordinatorState.Active(id, draft.method, 0, emptyList(), null, storage.state(store.freeBytes()), null))
        return CaptureOutcome.Accepted(id, 0)
    }

    /** QR scale (or any scale method): one measured log and its upright crop. */
    @Synchronized
    public fun acceptMeasurement(estimate: LogEstimate, attributes: ItemAttributes, image: ImageDraft?): CaptureOutcome {
        val s = active() ?: return CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN)
        if (s.method != ScanMethod.QR_SCALE && s.method != ScanMethod.AR_SCALE) return CaptureOutcome.Refused(RefusalReason.WRONG_MODE)
        val payload = estimate.tag?.payload
        if (payload != null && !scaleSession.isUnused(payload)) return CaptureOutcome.Refused(RefusalReason.TAG_ALREADY_USED)
        val size = image?.jpeg?.size?.toLong() ?: 0L
        spaceProblem(size)?.let { return problem(s, it) }
        val id = try {
            store.addItem(s.scanId, ItemDraft.of(estimate, attributes), image)
        } catch (e: Exception) {
            return problem(s, writeFailure(e))
        }
        if (payload != null) scaleSession.accept(payload)
        itemTags[id] = payload
        val accepted = s.accepted + 1
        publish(s.copy(accepted = accepted, lastEstimate = estimate, storage = storage.state(store.freeBytes()), lastProblem = null))
        return CaptureOutcome.Accepted(id, accepted)
    }

    /** Whether a tag may still measure a log in this scan (for the targeting overlay). */
    @Synchronized
    public fun isTagUnused(payload: String): Boolean = scaleSession.isUnused(payload)

    /**
     * QR count without AR anchors: payloads read in one frame. New payloads are journalled as
     * observations first and counted only after the write returned; a failed write leaves them
     * uncounted so a later frame retries them. Returns the outcome for the new payloads (or null when
     * the frame brought nothing new).
     */
    @Synchronized
    public fun acceptTags(payloads: List<String>): CaptureOutcome? {
        val s = active() ?: return CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN)
        if (s.method != ScanMethod.QR_COUNT) return CaptureOutcome.Refused(RefusalReason.WRONG_MODE)
        val fresh = countSession.observe(payloads)
        if (fresh.isEmpty()) return null
        spaceProblem(0)?.let { return problem(s, it) }
        try {
            store.recordObservations(s.scanId, fresh)
        } catch (e: Exception) {
            return problem(s, writeFailure(e))
        }
        for (p in fresh) countSession.accept(p)
        val counted = countSession.counted
        publish(s.copy(accepted = counted.size, countedTags = counted, storage = storage.state(store.freeBytes()), lastProblem = null))
        return CaptureOutcome.Accepted(fresh.last(), counted.size)
    }

    /** Photo count (or a group frame in any mode). */
    @Synchronized
    public fun acceptGroupImage(image: ImageDraft): CaptureOutcome {
        val s = active() ?: return CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN)
        spaceProblem(image.jpeg.size.toLong())?.let { return problem(s, it) }
        val id = try {
            store.addGroupImage(s.scanId, image)
        } catch (e: Exception) {
            return problem(s, writeFailure(e))
        }
        val accepted = if (s.method == ScanMethod.PHOTO_COUNT) s.accepted + 1 else s.accepted
        publish(s.copy(accepted = accepted, storage = storage.state(store.freeBytes()), lastProblem = null))
        return CaptureOutcome.Accepted(id, accepted)
    }

    /**
     * The worker corrects a measured log's species, length or grade before the scan is sent (Swift
     * `CaptureCoordinator.correct`). The measurement is not touched. Only while the scan is open.
     */
    @Synchronized
    public fun correct(itemId: String, attributes: ItemAttributes): CaptureOutcome {
        val s = active() ?: return CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN)
        if (itemId !in itemTags) return CaptureOutcome.Refused(RefusalReason.WRONG_MODE)
        try {
            store.updateItemAttributes(s.scanId, itemId, attributes)
        } catch (e: Exception) {
            return problem(s, writeFailure(e))
        }
        publish(s.copy(lastProblem = null))
        return CaptureOutcome.Accepted(itemId, s.accepted)
    }

    /**
     * The worker discards a measured log before the scan is sent (Swift `CaptureCoordinator.discard`): it is
     * removed from the journal first, then uncounted, and its tag may measure a log again. The other session
     * rules keep what they saw.
     */
    @Synchronized
    public fun discard(itemId: String): CaptureOutcome {
        val s = active() ?: return CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN)
        if (itemId !in itemTags) return CaptureOutcome.Refused(RefusalReason.WRONG_MODE)
        try {
            store.removeItem(s.scanId, itemId)
        } catch (e: Exception) {
            return problem(s, writeFailure(e))
        }
        val payload = itemTags.remove(itemId)
        if (payload != null) {
            val fresh = QRScaleSession()
            for (p in scaleSession.usedPayloads) if (p != payload) fresh.accept(p)
            scaleSession = fresh
        }
        val accepted = maxOf(0, s.accepted - 1)
        publish(s.copy(accepted = accepted, lastProblem = null))
        return CaptureOutcome.Accepted(itemId, accepted)
    }

    /** Ends the scan in the journal, then hands it to sync. A failed end leaves the scan active (retry). */
    @Synchronized
    public fun end(): CaptureOutcome {
        val s = active() ?: return CaptureOutcome.Refused(RefusalReason.NO_ACTIVE_SCAN)
        try {
            store.endScan(s.scanId)
        } catch (e: Exception) {
            return problem(s, writeFailure(e))
        }
        publish(CoordinatorState.Ended(s.scanId, s.method, s.accepted))
        onScanEnded(s.scanId)
        return CaptureOutcome.Accepted(s.scanId, s.accepted)
    }

    @Synchronized
    public fun reset() {
        if (state !is CoordinatorState.Active) publish(CoordinatorState.Idle)
    }

    private fun active(): CoordinatorState.Active? = state as? CoordinatorState.Active

    private fun spaceProblem(bytes: Long): CaptureOutcome? {
        val free = store.freeBytes()
        return if (!storage.canWrite(free, bytes)) CaptureOutcome.StorageFull(free) else null
    }

    private fun writeFailure(e: Exception): CaptureOutcome {
        val free = try {
            store.freeBytes()
        } catch (_: Exception) {
            -1L
        }
        val io = e is JournalException.Io || e is IOException
        return if (io && free >= 0 && storage.state(free) != StorageState.OK) CaptureOutcome.StorageFull(free)
        else CaptureOutcome.WriteFailed(e.message ?: e.javaClass.simpleName)
    }

    private fun problem(s: CoordinatorState.Active, outcome: CaptureOutcome): CaptureOutcome {
        val st = if (outcome is CaptureOutcome.StorageFull) StorageState.FULL else s.storage
        publish(s.copy(storage = st, lastProblem = outcome))
        return outcome
    }

    private fun publish(next: CoordinatorState) {
        state = next
        listener(next)
    }
}
