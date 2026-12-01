// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.sync

import com.timbereye.capture.ItemAttributes

import com.timbereye.json.Json

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

public sealed class JournalException(message: String) : Exception(message) {
    public class UnknownScan(public val id: String) : JournalException("unknown scan $id")
    public class ScanEnded(public val id: String) : JournalException("scan $id is ended")
    public class ScanNotEnded(public val id: String) : JournalException("scan $id is not ended")
    public class ScanNotWritable(public val id: String, public val state: ScanState) : JournalException("scan $id is ${state.raw}")
    public class IllegalTransition(public val from: ScanState, public val to: ScanState) :
        JournalException("illegal transition ${from.raw} -> ${to.raw}")
    public class UnknownImage(public val id: String) : JournalException("unknown image $id")
    public class UnknownItem(public val id: String) : JournalException("unknown item $id")
    public class NotJpeg : JournalException("image bytes are not a JPEG")
    public class UnsupportedVersion(public val version: Int) : JournalException("unsupported journal version $version")
    public class Io(message: String) : JournalException(message)

    /** [Journal.assignGroup] with a different group than the scan already has, or after the server scan exists. */
    public class GroupAlreadyAssigned(public val id: String) : JournalException("scan $id already belongs to a server group")

    /** Raised by fault injection in tests to simulate a crash at a given point. */
    public class InjectedCrash(public val point: JournalFaultPoint) : JournalException("injected crash at $point")
}

/** Points at which tests can simulate a crash. */
public enum class JournalFaultPoint {
    /** Image bytes renamed into place, manifest not yet written. */
    AFTER_IMAGE_COMMITTED,

    /** Manifest written to its temporary file, not yet renamed over `manifest.json`. */
    AFTER_MANIFEST_TEMP_WRITTEN,

    /** Half of the manifest bytes written to the temporary file (a torn write). */
    TORN_MANIFEST_WRITE,
}

/** What opening the journal found and repaired. */
public data class RecoveryReport(
    /** Temporary files from interrupted writes, removed. */
    val removedTemporaryFiles: List<String> = emptyList(),
    /** Image files no manifest references (a capture that crashed before its manifest write), removed. */
    val removedOrphanImages: List<String> = emptyList(),
    /** Scans whose manifest cannot be read. Their directories are left untouched for inspection. */
    val damagedScans: List<String> = emptyList(),
    /** Referenced images whose file is missing although not deleted by retention. */
    val missingImages: List<String> = emptyList(),
    /** Scans left in `syncing`: an upload was interrupted and must be resumed. */
    val interruptedSyncs: List<String> = emptyList(),
)

public data class RetentionPolicy(
    /** Local JPEG bytes are deleted this long after the server confirmed them (milliseconds). Spec 4.4. */
    val imageGracePeriodMillis: Long = 7L * 24 * 3600 * 1000,
    /** Whole scans in `synced` or `refined` are deleted this long after reaching that state; null keeps them. */
    val scanRetentionMillis: Long? = 30L * 24 * 3600 * 1000,
)

public data class RetentionReport(
    val deletedImageFiles: List<String> = emptyList(),
    val deletedScans: List<String> = emptyList(),
)

/**
 * Flushes a directory entry to stable storage. Failure is never an error (the journal format specification 3.1 step 4).
 * Java cannot open a directory with `java.io`; the JVM default uses `java.nio.file` (Android API
 * 26+, caught and ignored below that) and an Android host can supply `android.system.Os.fsync`.
 */
public fun interface DirectorySync {
    public fun sync(dir: File)

    public companion object {
        /** Best effort through `java.nio.file`; a no-op wherever that is unavailable. */
        public val NIO_BEST_EFFORT: DirectorySync = DirectorySync { dir ->
            try {
                NioDirectorySync.sync(dir)
            } catch (_: Throwable) {
                // API < 26 (NoClassDefFoundError), Windows (cannot open a directory), ...
            }
        }

        public val NONE: DirectorySync = DirectorySync { }
    }
}

/**
 * Isolated so that `java.nio.file` is only loaded when [DirectorySync.NIO_BEST_EFFORT] runs. API 26+
 * on Android: below that the call throws `NoClassDefFoundError`, which [DirectorySync.NIO_BEST_EFFORT]
 * catches (a skipped directory flush is allowed, the journal format specification 3.1 step 4); Android hosts pass
 * `OsDirectorySync` from `timbereye-capture-android` instead. The suppression is the one accepted
 * NewApi finding of `:api24-check`.
 */
@Suppress("NewApi")
internal object NioDirectorySync {
    fun sync(dir: File) {
        java.nio.channels.FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
    }
}

/**
 * The offline journal (spec 4.4): one directory per scan, an atomically replaced JSON manifest and
 * one JPEG per image. A capture is accepted only once its manifest write returned.
 *
 * Single process, single writer: open one `Journal` per directory. Methods are blocking and
 * synchronized; call them off the main thread. The format is in the Swift SDK
 */
public class Journal(
    public val directory: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val faults: Set<JournalFaultPoint> = emptySet(),
    private val directorySync: DirectorySync = DirectorySync.NIO_BEST_EFFORT,
) {
    /** What opening found and repaired. */
    public val recovery: RecoveryReport

    /** Test seam: runs after every manifest write has been renamed into place (a crash point for sync tests). */
    internal var afterCommit: (() -> Unit)? = null
    private val cache = LinkedHashMap<String, ScanManifest>()

    init {
        val (report, manifests) = openAndRecover()
        recovery = report
        cache.putAll(manifests)
    }

    // ---- paths ----

    private fun scanDir(id: String): File = File(File(directory, SCANS_DIR), id)

    public fun imageFile(scan: String, image: String): File = File(File(scanDir(scan), "images"), "$image.jpg")

    // ---- reading ----

    @Synchronized
    public fun manifest(scan: String): ScanManifest = cache[scan] ?: throw JournalException.UnknownScan(scan)

    /** Every readable scan, oldest first. */
    @Synchronized
    public fun scans(): List<ScanManifest> =
        cache.values.sortedWith(compareBy<ScanManifest> { it.scan.startedAtMillis }.thenBy { it.clientId })

    /** Interrupted syncs first, then ended scans still in `captured`, each oldest first. */
    @Synchronized
    public fun pendingSync(): List<ScanManifest> {
        val all = scans()
        return all.filter { it.state == ScanState.SYNCING } + all.filter { it.state == ScanState.CAPTURED && it.isEnded }
    }

    // ---- writing ----

    @Synchronized
    public fun createScan(draft: ScanDraft): ScanManifest {
        val now = clock()
        val id = newClientId()
        val scan = JournalScan(
            clientId = id, method = draft.method, intent = draft.intent, groupId = draft.groupId, startedAtMillis = now,
            endedAtMillis = null, location = draft.location?.let(::JournalLocation), device = draft.device, sdk = draft.sdk,
            appVersion = draft.appVersion, detector = draft.detector?.let(::JournalModel),
            attributes = JournalAttributes(draft.attributes),
            metadata = draft.metadata.map { MetadataEntry(it.key, it.value) }.sortedBy { it.key },
            groupRef = draft.groupRef,
        )
        val m = ScanManifest(
            format = JournalFormat.SCAN_MARKER, version = JournalFormat.VERSION, revision = 1, scan = scan, state = ScanState.CAPTURED,
            stateHistory = listOf(JournalStateChange(ScanState.CAPTURED, now, null)), items = emptyList(), images = emptyList(),
            observations = emptyList(), sync = SyncProgress(),
        )
        ensureDir(File(scanDir(id), "images"))
        return writeManifest(m)
    }

    /**
     * Journals one accepted capture: the item, its measurement and (optionally) its item image.
     * Returns the item's client id. When this returns, the capture survives a crash.
     */
    @Synchronized
    public fun addItem(scan: String, item: ItemDraft, image: ImageDraft? = null): String {
        val m = writable(scan)
        val now = clock()
        val itemId = newClientId()
        var images = m.images
        var imageId: String? = null
        if (image != null) {
            val record = commitImage(scan, image, ImageSubject.ITEM, itemId, now)
            images = images + record
            imageId = record.clientId
        }
        val measurement = item.estimate?.let { JournalMeasurement.from(newClientId(), it, m.scan.detector, now) }
        val journalItem = JournalItem(
            clientId = itemId, createdAtMillis = now,
            tag = item.tag?.let { JournalTag(it.payload, it.symbology, item.tagSideMm) },
            attributes = JournalAttributes(item.attributes), measurement = measurement, imageClientId = imageId,
        )
        commit(m.copy(items = m.items + journalItem, images = images))
        return itemId
    }

    /**
     * Changes an item's worker-entered attributes (species, length, grade) while its scan is still open
     * (Swift `Journal.updateItemAttributes`). The measurement is never touched. Refused once the scan is ended:
     * from then on the item belongs to upload.
     */
    @Synchronized
    public fun updateItemAttributes(scan: String, item: String, attributes: ItemAttributes) {
        val m = writable(scan)
        val i = m.items.indexOfFirst { it.clientId == item }
        if (i < 0) throw JournalException.UnknownItem(item)
        commit(m.copy(items = m.items.toMutableList().also { it[i] = it[i].copy(attributes = JournalAttributes(attributes)) }))
    }

    /**
     * Fills in a missing species or length on a scan not uploaded yet, open or ended (a scan the server refused for want
     * of them: `spec_required`). Only what is missing is filled; items the server already has, uploaded scans and the
     * measurements are untouched. Returns how many items changed.
     */
    @Synchronized
    public fun fillMissingAttributes(scan: String, species: String?, lengthM: Double?): Int {
        val m = manifest(scan)
        if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) return 0
        val a = m.scan.attributes
        val scanAttributes = a.copy(species = a.species ?: species, lengthM = a.lengthM ?: lengthM)
        val posted = m.sync.itemsPosted.toSet()
        var changed = 0
        val items = m.items.map { i ->
            if (i.clientId in posted) return@map i
            val next = i.attributes.copy(species = i.attributes.species ?: species, lengthM = i.attributes.lengthM ?: lengthM)
            if (next != i.attributes) changed++
            i.copy(attributes = next)
        }
        if (changed > 0 || scanAttributes != a) commit(m.copy(scan = m.scan.copy(attributes = scanAttributes), items = items))
        return changed
    }

    /**
     * A species the office took off the account's list after the worker chose it (400 `species_unknown`): [to] takes its
     * place on the scan's group spec and on every item not posted yet that carries it (its own, or the scan's), each such
     * item noting the species it replaced (`metadata.species_replaced`). Measurements are untouched; an uploaded scan is
     * not changed (Swift `Journal.replaceSpecies`). Returns how many items changed.
     */
    @Synchronized
    public fun replaceSpecies(scan: String, from: String, to: String): Int {
        val m = manifest(scan)
        if ((m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) || from == to) return 0
        val scanSpecies = m.scan.attributes.species
        val posted = m.sync.itemsPosted.toSet()
        var changed = 0
        val items = m.items.map { i ->
            if (i.clientId in posted || (i.attributes.species ?: scanSpecies) != from) return@map i
            changed++
            val meta = (i.metadata ?: emptyMap()).toMutableMap()
            meta.putIfAbsent("species_replaced", from)
            i.copy(attributes = i.attributes.copy(species = to), metadata = meta)
        }
        val scanChanged = scanSpecies == from
        if (changed > 0 || scanChanged) {
            commit(m.copy(scan = if (scanChanged) m.scan.copy(attributes = m.scan.attributes.copy(species = to)) else m.scan, items = items))
        }
        return changed
    }

    /**
     * The worker confirmed moving the logs with these tags here from another group of the account: every item and
     * observation not posted yet with one of them is sent with `allow_move` (Swift `Journal.allowMoves`).
     */
    @Synchronized
    public fun allowMoves(scan: String, tags: Set<String>): Int {
        val m = manifest(scan)
        if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) return 0
        val posted = m.sync.itemsPosted.toSet()
        var changed = 0
        val items = m.items.map { i ->
            if (i.clientId in posted || i.allowMove || i.tag?.payload !in tags) i else i.copy(allowMove = true).also { changed++ }
        }
        val observations = m.observations.mapIndexed { n, o ->
            if (n < m.sync.observationsPosted || o.allowMove || o.payload !in tags) o else o.copy(allowMove = true).also { changed++ }
        }
        if (changed > 0) commit(m.copy(items = items, observations = observations))
        return changed
    }

    /**
     * The worker left these logs out of this upload (their tags are recorded in another group, where they stay): every
     * item and observation not posted yet with one of these tags is taken off the scan, with its image (Swift
     * `Journal.leaveOut`). Nothing else changes.
     */
    @Synchronized
    public fun leaveOut(scan: String, tags: Set<String>): Int {
        val m = manifest(scan)
        if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) return 0
        val posted = m.sync.itemsPosted.toSet()
        val dropped = m.items.filter { it.clientId !in posted && it.tag?.payload in tags }
        val images = dropped.mapNotNull { it.imageClientId }.toSet()
        val observations = m.observations.filterIndexed { n, o -> n < m.sync.observationsPosted || o.payload !in tags }
        val n = dropped.size + (m.observations.size - observations.size)
        if (n == 0) return 0
        val droppedIds = dropped.map { it.clientId }.toSet()
        commit(m.copy(items = m.items.filter { it.clientId !in droppedIds }, images = m.images.filter { it.clientId !in images }, observations = observations))
        for (image in images) imageFile(scan, image).delete()
        return n
    }

    /**
     * The scan's group is no longer on the server (404): the scan goes to another group, from the start (Swift
     * `Journal.regroup`). Its server group and server scan are forgotten, nothing posted counts as posted, every image still
     * on the phone is uploaded again, and a scan tried before gets a new key epoch so no earlier key is sent again. What
     * was captured is untouched. Only for a scan that is not uploaded.
     */
    @Synchronized
    public fun regroup(id: String) {
        val m = manifest(id)
        if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) return
        val tried = m.sync.attempts > 0 || m.sync.serverScanId != null || m.sync.failure != null
        commit(
            m.copy(
                scan = m.scan.copy(groupId = null),
                sync = m.sync.copy(
                    keyEpoch = m.sync.keyEpoch + if (tried) 1 else 0, serverScanId = null, itemsPosted = emptyList(), itemServerIds = emptyMap(),
                    observationsPosted = 0, serverStatus = null,
                ),
                images = m.images.map { if (it.localDeletedAtMillis != null) it else it.copy(upload = JournalUpload(UploadStatus.PENDING, null, null, null)) },
            ),
        )
    }

    /**
     * Removes an item and its image while the scan is still open (a worker discarding a capture before it is
     * sent; Swift `Journal.removeItem`). The image file goes after the manifest no longer names it; a crash in
     * between leaves an orphan file that recovery deletes.
     */
    @Synchronized
    public fun removeItem(scan: String, item: String) {
        val m = writable(scan)
        val target = m.items.firstOrNull { it.clientId == item } ?: throw JournalException.UnknownItem(item)
        val imageId = target.imageClientId
        commit(m.copy(items = m.items.filter { it.clientId != item }, images = m.images.filter { it.clientId != imageId }))
        if (imageId != null) imageFile(scan, imageId).delete()
    }

    /** Journals a group image (a frame, load face, ...). Returns the image's client id. */
    @Synchronized
    public fun addGroupImage(scan: String, image: ImageDraft): String {
        val m = writable(scan)
        val record = commitImage(scan, image, ImageSubject.GROUP, null, clock())
        commit(m.copy(images = m.images + record))
        return record.clientId
    }

    /** Records tag payloads seen by a `qr_count` scan (deduplicated, with sighting counts). */
    @Synchronized
    public fun recordObservations(scan: String, payloads: List<String>) {
        val m = writable(scan)
        val now = clock()
        val obs = m.observations.toMutableList()
        for (p in payloads) {
            if (p.isEmpty()) continue
            val i = obs.indexOfFirst { it.payload == p }
            if (i >= 0) obs[i] = obs[i].copy(sightings = obs[i].sightings + 1)
            else obs.add(JournalObservation(p, now, 1))
        }
        commit(m.copy(observations = obs))
    }

    /** Ends capture. No item or image can be added afterwards; sync may start. */
    @Synchronized
    public fun endScan(id: String) {
        val m = writable(id)
        commit(m.copy(scan = m.scan.copy(endedAtMillis = clock())))
    }

    @Synchronized
    public fun transition(id: String, to: ScanState, note: String? = null) {
        val m = manifest(id)
        if (!m.state.canTransitionTo(to)) throw JournalException.IllegalTransition(m.state, to)
        if (to == ScanState.SYNCING && !m.isEnded) throw JournalException.ScanNotEnded(id)
        val now = clock()
        var sync = m.sync
        when (to) {
            ScanState.SYNCING -> sync = sync.copy(attempts = sync.attempts + 1, lastAttemptAtMillis = now)
            ScanState.CAPTURED -> sync = sync.copy(lastError = note)
            ScanState.SYNCED -> sync = sync.copy(submittedAtMillis = sync.submittedAtMillis ?: now, lastError = null)
            ScanState.REFINED -> sync = sync.copy(refinedAtMillis = now)
        }
        commit(m.copy(state = to, stateHistory = m.stateHistory + JournalStateChange(to, now, note), sync = sync))
    }

    /**
     * Records the server group a `group_ref` scan belongs to, once sync has opened it (protocol 17, step 0b):
     * the only change allowed to an ended scan's `scan` object, and only until the server scan exists.
     * The same id again is a no-op; a different one is refused (the scan would move between groups).
     */
    @Synchronized
    public fun assignGroup(id: String, groupId: String) {
        val m = manifest(id)
        if (m.scan.groupId == groupId) return
        if (m.scan.groupId != null || m.sync.serverScanId != null) throw JournalException.GroupAlreadyAssigned(id)
        commit(m.copy(scan = m.scan.copy(groupId = groupId)))
    }

    /** Records upload progress (server scan id, items posted). Allowed in any state. */
    @Synchronized
    public fun updateSync(id: String, change: (SyncProgress) -> SyncProgress) {
        val m = manifest(id)
        commit(m.copy(sync = change(m.sync)))
    }

    @Synchronized
    public fun markImage(id: String, image: String, status: UploadStatus, serverId: String? = null) {
        val m = manifest(id)
        val i = m.images.indexOfFirst { it.clientId == image }
        if (i < 0) throw JournalException.UnknownImage(image)
        val now = clock()
        var up = m.images[i].upload.copy(status = status)
        if (serverId != null) up = up.copy(serverId = serverId)
        if (status == UploadStatus.UPLOADED || status == UploadStatus.CONFIRMED) up = up.copy(uploadedAtMillis = up.uploadedAtMillis ?: now)
        if (status == UploadStatus.CONFIRMED) up = up.copy(confirmedAtMillis = now)
        val images = m.images.toMutableList()
        images[i] = images[i].copy(upload = up)
        commit(m.copy(images = images))
    }

    /**
     * Starts a re-upload of an image (sync protocol 7.4): status back to `pending`, `upload.generation`
     * incremented, in one manifest write. Returns the new generation. The caller bounds the count.
     */
    @Synchronized
    public fun restartUpload(id: String, image: String): Int {
        val m = manifest(id)
        val i = m.images.indexOfFirst { it.clientId == image }
        if (i < 0) throw JournalException.UnknownImage(image)
        val up = m.images[i].upload
        val images = m.images.toMutableList()
        images[i] = images[i].copy(upload = up.copy(status = UploadStatus.PENDING, generation = up.generation + 1))
        commit(m.copy(images = images))
        return up.generation + 1
    }

    // ---- retention and deletion ----

    /**
     * Deletes confirmed image bytes after the grace period and old finished scans. Never touches a
     * scan in `captured` or `syncing`, nor an image that is not `confirmed`.
     */
    @Synchronized
    public fun applyRetention(policy: RetentionPolicy, now: Long = clock()): RetentionReport {
        val deletedImages = ArrayList<String>()
        val deletedScans = ArrayList<String>()
        for (m0 in scans()) {
            var m = m0
            val keep = policy.scanRetentionMillis
            if (keep != null && (m.state == ScanState.SYNCED || m.state == ScanState.REFINED)) {
                val reached = m.stateHistory.lastOrNull { it.state == m.state }?.atMillis
                if (reached != null && now - reached >= keep) {
                    deleteScan(m.clientId)
                    deletedScans.add(m.clientId)
                    continue
                }
            }
            val changed = ArrayList<String>()
            val images = m.images.toMutableList()
            for (i in images.indices) {
                val img = images[i]
                val confirmed = img.upload.confirmedAtMillis
                if (img.localDeletedAtMillis != null || img.upload.status != UploadStatus.CONFIRMED || confirmed == null) continue
                if (now - confirmed < policy.imageGracePeriodMillis) continue
                images[i] = img.copy(localDeletedAtMillis = now)
                changed.add(img.clientId)
            }
            if (changed.isEmpty()) continue
            // Manifest first, then bytes: a crash in between leaves a file that recovery removes.
            m = commit(m.copy(images = images))
            for (image in changed) {
                imageFile(m.clientId, image).delete()
                deletedImages.add(image)
            }
        }
        return RetentionReport(deletedImages, deletedScans)
    }

    /**
     * Deletes a scan and its images. The directory is first renamed into `trash/` (atomic), so a
     * crash mid-delete never leaves a half-deleted scan in `scans/`.
     */
    @Synchronized
    public fun deleteScan(id: String) {
        if (cache[id] == null && !scanDir(id).exists()) throw JournalException.UnknownScan(id)
        val trash = File(directory, TRASH_DIR)
        ensureDir(trash)
        val target = File(trash, "$id-${newClientId()}")
        rename(scanDir(id), target)
        directorySync.sync(File(directory, SCANS_DIR))
        cache.remove(id)
        target.deleteRecursively()
    }

    // ---- internals ----

    private fun writable(id: String): ScanManifest {
        val m = manifest(id)
        if (m.state != ScanState.CAPTURED) throw JournalException.ScanNotWritable(id, m.state)
        if (m.isEnded) throw JournalException.ScanEnded(id)
        return m
    }

    private fun commit(m: ScanManifest): ScanManifest = writeManifest(m.copy(revision = m.revision + 1))

    /** Writes the manifest durably and returns it as read back, so the cache always equals disk. */
    private fun writeManifest(m: ScanManifest): ScanManifest {
        val bytes = ManifestCodec.encode(m).toByteArray(Charsets.UTF_8)
        val dir = scanDir(m.clientId)
        val final = File(dir, MANIFEST_FILE)
        val temp = File(dir, MANIFEST_FILE + TEMP_INFIX + newClientId())
        if (JournalFaultPoint.TORN_MANIFEST_WRITE in faults) {
            writeDurably(bytes.copyOf(bytes.size / 2), temp)
            throw JournalException.InjectedCrash(JournalFaultPoint.TORN_MANIFEST_WRITE)
        }
        writeDurably(bytes, temp)
        if (JournalFaultPoint.AFTER_MANIFEST_TEMP_WRITTEN in faults) throw JournalException.InjectedCrash(JournalFaultPoint.AFTER_MANIFEST_TEMP_WRITTEN)
        rename(temp, final)
        directorySync.sync(dir)
        val stored = ManifestCodec.decode(bytes.toString(Charsets.UTF_8))
        cache[m.clientId] = stored
        afterCommit?.invoke()
        return stored
    }

    private fun commitImage(scan: String, draft: ImageDraft, subject: ImageSubject, itemClientId: String?, now: Long): JournalImage {
        val b = draft.jpeg
        if (b.size < 3 || b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte() || b[2] != 0xFF.toByte()) throw JournalException.NotJpeg()
        val imageId = newClientId()
        val final = imageFile(scan, imageId)
        val parent = final.parentFile!!
        ensureDir(parent)
        val temp = File(parent, "$imageId.jpg" + TEMP_INFIX + newClientId())
        writeDurably(b, temp)
        rename(temp, final)
        directorySync.sync(parent)
        if (JournalFaultPoint.AFTER_IMAGE_COMMITTED in faults) throw JournalException.InjectedCrash(JournalFaultPoint.AFTER_IMAGE_COMMITTED)
        val hash = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        return JournalImage(
            clientId = imageId, file = "images/$imageId.jpg", subject = subject, kind = draft.kind, itemClientId = itemClientId,
            sourceImageClientId = draft.sourceImageClientId, region = draft.region?.toArray()?.toList(),
            width = draft.width, height = draft.height, byteCount = b.size, sha256 = hash, contentType = "image/jpeg",
            capturedAtMillis = draft.capturedAtMillis ?: now, location = draft.location?.let(::JournalLocation),
            upload = JournalUpload(UploadStatus.PENDING, null, null, null), localDeletedAtMillis = null,
            detections = draft.detections?.takeIf { it.isNotEmpty() },
        )
    }

    private fun ensureDir(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw JournalException.Io("cannot create ${dir.name}")
    }

    /**
     * Recovery, run once when the journal is opened (the journal format specification section 6).
     */
    private fun openAndRecover(): Pair<RecoveryReport, Map<String, ScanManifest>> {
        val removedTemp = ArrayList<String>()
        val removedOrphans = ArrayList<String>()
        val damaged = ArrayList<String>()
        val missing = ArrayList<String>()
        val interrupted = ArrayList<String>()
        val manifests = LinkedHashMap<String, ScanManifest>()
        val scans = File(directory, SCANS_DIR)
        ensureDir(scans)
        val marker = File(directory, ROOT_FILE)
        if (marker.isFile) {
            val v = try {
                (Json.parse(marker.readText(Charsets.UTF_8)) as? Map<*, *>)?.get("version") as? Long
            } catch (_: Exception) {
                null
            }
            if (v != null && v > JournalFormat.VERSION) throw JournalException.UnsupportedVersion(v.toInt())
        } else {
            val body = "{\n  \"format\": \"${JournalFormat.ROOT_MARKER}\",\n  \"version\": ${JournalFormat.VERSION}\n}\n"
            writeDurably(body.toByteArray(Charsets.UTF_8), marker)
        }
        // Deletions that crashed after the rename into trash.
        File(directory, TRASH_DIR).listFiles()?.forEach { it.deleteRecursively() }
        val ids = (scans.list() ?: emptyArray()).sorted()
        for (id in ids) {
            if (id.startsWith(".")) continue
            val dir = File(scans, id)
            if (!dir.isDirectory) continue
            val images = File(dir, "images")
            // 1. Temporary files from interrupted writes.
            for ((folder, prefix) in listOf(dir to "", images to "images/")) {
                for (name in (folder.list() ?: emptyArray()).sorted()) {
                    if (name.contains(TEMP_INFIX)) {
                        File(folder, name).delete()
                        removedTemp.add("$id/$prefix$name")
                    }
                }
            }
            // 2. The manifest.
            val m = try {
                ManifestCodec.decode(File(dir, MANIFEST_FILE).readText(Charsets.UTF_8))
            } catch (_: Exception) {
                null
            }
            if (m == null || m.format != JournalFormat.SCAN_MARKER) {
                damaged.add(id)
                continue
            }
            if (m.version > JournalFormat.VERSION) throw JournalException.UnsupportedVersion(m.version)
            manifests[id] = m
            // 3. Orphan images: bytes committed but the manifest write never happened.
            val referenced = m.images.map { "${it.clientId}.jpg" }.toSet()
            for (name in (images.list() ?: emptyArray()).sorted()) {
                if (name !in referenced) {
                    File(images, name).delete()
                    removedOrphans.add("$id/images/$name")
                }
            }
            // 4. Bytes retention already released in the manifest but did not delete before a crash.
            for (img in m.images) if (img.localDeletedAtMillis != null) File(images, "${img.clientId}.jpg").delete()
            for (img in m.images) {
                if (img.localDeletedAtMillis == null && !File(images, "${img.clientId}.jpg").exists()) missing.add("$id/${img.file}")
            }
            if (m.state == ScanState.SYNCING) interrupted.add(id)
        }
        return RecoveryReport(removedTemp, removedOrphans, damaged, missing, interrupted) to manifests
    }

    private companion object {
        const val ROOT_FILE = "journal.json"
        const val MANIFEST_FILE = "manifest.json"
        const val SCANS_DIR = "scans"
        const val TRASH_DIR = "trash"
        const val TEMP_INFIX = ".tmp-"

        fun newClientId(): String = UUID.randomUUID().toString().lowercase()

        /** Writes, flushes to stable storage and closes. */
        fun writeDurably(bytes: ByteArray, file: File) {
            try {
                FileOutputStream(file).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
            } catch (e: IOException) {
                throw JournalException.Io("write ${file.name}: ${e.message}")
            }
        }

        /** `rename(2)` over the target: atomic on the same volume on Android and on POSIX JVMs. */
        fun rename(from: File, to: File) {
            if (!from.renameTo(to)) throw JournalException.Io("rename ${from.name} failed")
        }
    }
}
