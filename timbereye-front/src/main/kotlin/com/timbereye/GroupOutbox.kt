// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
@file:OptIn(InternalTimbereyeApi::class)

package com.timbereye

import com.timbereye.api.CreateImageRequest
import com.timbereye.api.GroupWeightRequest
import com.timbereye.api.ResumableUploader
import com.timbereye.api.TimbereyeApi
import com.timbereye.api.TimbereyeApiException
import com.timbereye.json.IsoDates
import com.timbereye.json.Json
import com.timbereye.sync.JournalGroupRef
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

// A group's photos and weight, taken without a scan: saved on the phone first, uploaded when the group is on the
// server. One outbox per group, beside the groups file and outside the journal (the Swift SDK's,
// the same files, states and keys):
//
//   Groups/Outbox/<local_id>/outbox.json          {format, version, local_id, photos[], weight}
//   Groups/Outbox/<local_id>/<photo client id>.jpg
//
// It never touches a scan: the journal, its manifests and the sync engine's queue are unchanged, so a photo or a
// weight can neither block nor reorder a scan's upload (a separate, single uploader on its own thread). A photo is
// accepted only once its JPEG and then outbox.json are durably written (temporary file, fsync, rename). Upload is the
// protocol's session path: `POST /images` with `client_id` = the photo's client id, PUT the bytes to the session URI,
// `POST /images/{id}/complete`. Keys: `<photo>:image`, `<photo>:session:g<n>`, `<photo>:complete[:g<n>]`,
// `<photo>:remove`, `<weight entry>:weight`. the sync notes.

internal data class OutboxFailure(val code: String, val message: String, val atMillis: Long, val permanent: Boolean) {
    fun tree(): Map<String, Any?> = mapOf("code" to code, "message" to message, "at" to IsoDates.format(atMillis), "permanent" to permanent)

    companion object {
        fun of(v: Any?): OutboxFailure? = (v as? Map<*, *>)?.let {
            OutboxFailure(it["code"] as? String ?: "", it["message"] as? String ?: "", date(it["at"]) ?: 0L, it["permanent"] as? Boolean ?: false)
        }
    }
}

internal enum class OutboxPhotoStatus(val raw: String) {
    /** Not on the server yet (or must be sent again). */
    PENDING("pending"),

    /** Every byte is in the store; `complete` has not answered yet. */
    UPLOADED("uploaded"),

    /** `POST /images/{id}/complete` succeeded. */
    CONFIRMED("confirmed");

    companion object {
        fun of(raw: Any?): OutboxPhotoStatus = entries.firstOrNull { it.raw == raw } ?: PENDING
    }
}

/** One photo taken on this phone. */
internal data class OutboxPhoto(
    val clientId: String,
    val kind: String,
    val caption: String?,
    val width: Int,
    val height: Int,
    val byteCount: Long,
    val sha256: String,
    val takenAt: Long,
    val addedAt: Long,
    /** `img_…` once `POST /images` answered. */
    val serverId: String? = null,
    val status: OutboxPhotoStatus = OutboxPhotoStatus.PENDING,
    /** Which upload of the bytes this is (absent: 1). */
    val generation: Int? = null,
    val confirmedAt: Long? = null,
    /** The bytes were released (7 days after confirmation, or after removal). */
    val localDeletedAt: Long? = null,
    /** The worker removed the photo; `DELETE /images/{id}` follows when it reached the server. */
    val removeRequestedAt: Long? = null,
    /** The server confirmed the removal (or it never reached the server). */
    val removedAt: Long? = null,
    val failure: OutboxFailure? = null,
    val attempts: Int? = null,
    val nextAttemptAt: Long? = null,
) {
    val generationValue: Int get() = generation ?: 1

    /** Something left to do for this photo: send it, or remove it on the server. */
    val hasWork: Boolean get() = removedAt == null && (removeRequestedAt != null || status != OutboxPhotoStatus.CONFIRMED)

    fun tree(): Map<String, Any?> = mapOf(
        "client_id" to clientId, "kind" to kind, "caption" to caption, "width" to width, "height" to height, "byte_count" to byteCount,
        "sha256" to sha256, "taken_at" to IsoDates.format(takenAt), "added_at" to IsoDates.format(addedAt), "server_id" to serverId,
        "status" to status.raw, "generation" to generation, "confirmed_at" to confirmedAt?.let(IsoDates::format),
        "local_deleted_at" to localDeletedAt?.let(IsoDates::format), "remove_requested_at" to removeRequestedAt?.let(IsoDates::format),
        "removed_at" to removedAt?.let(IsoDates::format), "failure" to failure?.tree(), "attempts" to attempts,
        "next_attempt_at" to nextAttemptAt?.let(IsoDates::format),
    ).filterValues { it != null }

    companion object {
        fun of(m: Map<*, *>): OutboxPhoto? {
            val id = m["client_id"] as? String ?: return null
            return OutboxPhoto(
                clientId = id, kind = m["kind"] as? String ?: "other", caption = m["caption"] as? String,
                width = (m["width"] as? Number)?.toInt() ?: 0, height = (m["height"] as? Number)?.toInt() ?: 0,
                byteCount = (m["byte_count"] as? Number)?.toLong() ?: 0L, sha256 = m["sha256"] as? String ?: "",
                takenAt = date(m["taken_at"]) ?: 0L, addedAt = date(m["added_at"]) ?: 0L, serverId = m["server_id"] as? String,
                status = OutboxPhotoStatus.of(m["status"]), generation = (m["generation"] as? Number)?.toInt(), confirmedAt = date(m["confirmed_at"]),
                localDeletedAt = date(m["local_deleted_at"]), removeRequestedAt = date(m["remove_requested_at"]), removedAt = date(m["removed_at"]),
                failure = OutboxFailure.of(m["failure"]), attempts = (m["attempts"] as? Number)?.toInt(), nextAttemptAt = date(m["next_attempt_at"]),
            )
        }
    }
}

/** The latest weighbridge ticket entered on this phone. A new entry replaces it (the latest entry wins). */
internal data class OutboxWeight(
    val clientId: String,
    val gross: Double,
    val tare: Double,
    val unit: String,
    val ticketRef: String?,
    val weighedAt: Long?,
    /** The ticket's photo taken on this phone (an [OutboxPhoto]): its server id is sent once it uploaded. */
    val ticketPhotoClientId: String?,
    /** The ticket's photo when it was already on the server (`img_…`). */
    val ticketImageId: String?,
    val enteredAt: Long,
    val sentAt: Long? = null,
    val failure: OutboxFailure? = null,
    val attempts: Int? = null,
    val nextAttemptAt: Long? = null,
) {
    fun tree(): Map<String, Any?> = mapOf(
        "client_id" to clientId, "gross" to gross, "tare" to tare, "unit" to unit, "ticket_ref" to ticketRef,
        "weighed_at" to weighedAt?.let(IsoDates::format), "ticket_photo_client_id" to ticketPhotoClientId, "ticket_image_id" to ticketImageId,
        "entered_at" to IsoDates.format(enteredAt), "sent_at" to sentAt?.let(IsoDates::format), "failure" to failure?.tree(),
        "attempts" to attempts, "next_attempt_at" to nextAttemptAt?.let(IsoDates::format),
    ).filterValues { it != null }

    companion object {
        fun of(v: Any?): OutboxWeight? {
            val m = v as? Map<*, *> ?: return null
            return OutboxWeight(
                clientId = m["client_id"] as? String ?: return null, gross = (m["gross"] as? Number)?.toDouble() ?: return null,
                tare = (m["tare"] as? Number)?.toDouble() ?: return null, unit = m["unit"] as? String ?: "kg", ticketRef = m["ticket_ref"] as? String,
                weighedAt = date(m["weighed_at"]), ticketPhotoClientId = m["ticket_photo_client_id"] as? String, ticketImageId = m["ticket_image_id"] as? String,
                enteredAt = date(m["entered_at"]) ?: 0L, sentAt = date(m["sent_at"]), failure = OutboxFailure.of(m["failure"]),
                attempts = (m["attempts"] as? Number)?.toInt(), nextAttemptAt = date(m["next_attempt_at"]),
            )
        }
    }
}

internal data class GroupOutboxFile(
    val localId: String,
    val photos: List<OutboxPhoto> = emptyList(),
    val weight: OutboxWeight? = null,
    val version: Int = CURRENT_VERSION,
    /** Part of every key of this group's photos and weight once it is 1 or more: raised when they go to another group (the server lost theirs). */
    val keyEpoch: Int? = null,
) {
    /** Photos and a weight that have not reached the server. */
    val waitingPhotos: Int get() = photos.count { it.removedAt == null && it.removeRequestedAt == null && it.status != OutboxPhotoStatus.CONFIRMED }
    val waitingWeights: Int get() = if (weight != null && weight.sentAt == null) 1 else 0

    val hasWork: Boolean get() = photos.any { it.hasWork } || (weight != null && weight.sentAt == null)

    fun tree(): Map<String, Any?> = mapOf(
        "format" to FORMAT, "version" to version, "local_id" to localId, "photos" to photos.map { it.tree() }, "weight" to weight?.tree(),
        "key_epoch" to keyEpoch,
    ).filterValues { it != null }

    companion object {
        const val FORMAT: String = "timbereye.group-outbox"
        const val CURRENT_VERSION: Int = 1

        fun of(m: Map<*, *>): GroupOutboxFile? {
            val id = m["local_id"] as? String ?: return null
            val photos = (m["photos"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.let(OutboxPhoto::of) }
            return GroupOutboxFile(id, photos, OutboxWeight.of(m["weight"]), (m["version"] as? Number)?.toInt() ?: CURRENT_VERSION,
                (m["key_epoch"] as? Number)?.toInt())
        }
    }
}

private fun date(v: Any?): Long? = (v as? String)?.let(IsoDates::parse)

/** A failure that retrying will not fix (kept with the item until `retryUploads()`). */
internal class OutboxStop(val code: String, override val message: String) : Exception(message)

/** Why a photo could not be added or removed. */
public class PhotoProblem(override val message: String) : Exception(message) {
    public companion object {
        internal val NotAJpeg = "Only JPEG photos can be added."
        internal val UnknownPhoto = "That photo is not on this phone."
        internal val NotYours = "Only photos taken on this phone can be removed here."
    }
}

/** The outboxes on this phone: read at open, written durably, one writer at a time. */
internal class GroupOutboxStore(val directory: File, private val clock: () -> Long) {
    private val lock = Any()
    private val files = HashMap<String, GroupOutboxFile>()

    /** How long confirmed photo bytes stay on the phone (as the journal's image grace period). */
    var retentionMillis: Long = 7 * 86_400_000L

    init {
        directory.mkdirs()
        if (!directory.isDirectory) throw java.io.IOException("cannot create ${directory.path}")
        for (dir in directory.listFiles().orEmpty().filter { it.isDirectory }) {
            val entries = dir.listFiles().orEmpty()
            // 1. Transient files of an interrupted write.
            entries.filter { it.name.contains(".tmp-") }.forEach { it.delete() }
            val outbox = File(dir, "outbox.json")
            val file = runCatching { GroupOutboxFile.of(Json.parse(outbox.readText()) as Map<*, *>) }.getOrNull()
            if (file == null) {
                // No outbox.json: photos written before their outbox write were never accepted.
                if (!outbox.exists()) entries.filter { it.name.endsWith(".jpg") }.forEach { it.delete() }
                continue
            }
            // A newer format is left untouched (never rewritten by an older reader).
            if (file.version > GroupOutboxFile.CURRENT_VERSION) continue
            // 2. JPEGs no entry references: accepted never.
            val referenced = file.photos.filter { it.localDeletedAt == null }.map { "${it.clientId}.jpg" }.toSet()
            entries.filter { it.name.endsWith(".jpg") && it.name !in referenced }.forEach { it.delete() }
            files[file.localId] = file
        }
        releaseBytes()
    }

    fun photoFile(localId: String, photo: String): File = File(File(directory, localId), "$photo.jpg")

    fun file(localId: String): GroupOutboxFile = synchronized(lock) { files[localId] } ?: GroupOutboxFile(localId)

    fun all(): Map<String, GroupOutboxFile> = synchronized(lock) { HashMap(files) }

    /** Writes the photo's bytes, then the outbox that names it. Only then is the photo accepted. */
    fun addPhoto(localId: String, clientId: String, jpeg: ByteArray, width: Int, height: Int, kind: String, caption: String?, takenAt: Long): OutboxPhoto {
        if (!Jpeg.isJpeg(jpeg)) throw PhotoProblem(PhotoProblem.NotAJpeg)
        val dir = File(directory, localId).also { it.mkdirs() }
        val target = File(dir, "$clientId.jpg")
        durableWrite(jpeg, target)
        val sha = MessageDigest.getInstance("SHA-256").digest(jpeg).joinToString("") { "%02x".format(it) }
        val c = caption?.trim()?.ifEmpty { null }
        val photo = OutboxPhoto(clientId, kind, c, width, height, jpeg.size.toLong(), sha, takenAt, clock())
        try {
            update(localId) { it.copy(photos = it.photos + photo) }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        return photo
    }

    /** One durable rewrite of a group's outbox. */
    fun update(localId: String, change: (GroupOutboxFile) -> GroupOutboxFile) {
        synchronized(lock) {
            val before = files[localId] ?: GroupOutboxFile(localId)
            val after = change(before)
            if (after == before && files.containsKey(localId)) return
            val dir = File(directory, localId).also { it.mkdirs() }
            durableWrite(Json.write(after.tree()).toByteArray(Charsets.UTF_8), File(dir, "outbox.json"))
            files[localId] = after
        }
    }

    /** Deletes a group's outbox and its photos from the phone (test-mode work the worker asked to remove). */
    fun remove(localId: String) {
        synchronized(lock) {
            File(directory, localId).deleteRecursively()
            files.remove(localId)
        }
    }

    fun updatePhoto(localId: String, photo: String, change: (OutboxPhoto) -> OutboxPhoto) =
        update(localId) { f -> f.copy(photos = f.photos.map { if (it.clientId == photo) change(it) else it }) }

    /** Retention: the bytes of a confirmed photo after the grace period, and of a removed one at once. The record stays (with `local_deleted_at`). */
    fun releaseBytes() {
        val now = clock()
        for ((localId, f) in all()) {
            for (p in f.photos) {
                if (p.localDeletedAt != null) continue
                val expired = p.status == OutboxPhotoStatus.CONFIRMED && p.confirmedAt != null && now - p.confirmedAt >= retentionMillis
                if (!expired && p.removedAt == null) continue
                runCatching {
                    updatePhoto(localId, p.clientId) { it.copy(localDeletedAt = now) }
                    photoFile(localId, p.clientId).delete()
                }
            }
        }
    }

    companion object {
        /** Temporary file in the same folder, fsync, rename over the target (the journal format specification 3.1). */
        fun durableWrite(data: ByteArray, target: File) {
            val tmp = File(target.parentFile, "${target.name}.tmp-${UUID.randomUUID().toString().lowercase()}")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(data)
                    out.flush()
                    out.fd.sync()
                }
                // rename(2) in the same folder: atomic, and it replaces the target (java.nio.file needs API 26; the SDK runs on 24).
                if (!tmp.renameTo(target)) throw java.io.IOException("cannot write ${target.name}")
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
    }
}

/** The size of a JPEG without decoding it: the SOF marker, and the EXIF orientation (5 to 8 swap width and height). */
internal object Jpeg {
    fun isJpeg(b: ByteArray): Boolean = b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()

    /** Upright pixel size, or null when it is not a readable JPEG. */
    fun uprightSize(b: ByteArray): Pair<Int, Int>? {
        if (!isJpeg(b)) return null
        var i = 2
        var orientation = 1
        fun u16(at: Int, little: Boolean = false): Int =
            if (little) (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) else ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
        while (i + 4 <= b.size) {
            if (b[i] != 0xFF.toByte()) return null
            val marker = b[i + 1].toInt() and 0xFF
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) { i += 2; continue }
            if (marker == 0xFF) { i += 1; continue }
            val len = u16(i + 2)
            if (len < 2 || i + 2 + len > b.size) return null
            val seg = i + 4
            if (marker == 0xE1 && len >= 16 && String(b, seg, 4, Charsets.ISO_8859_1) == "Exif") {
                orientation = runCatching { exifOrientation(b, seg + 6, ::u16) }.getOrNull() ?: 1
            }
            val sof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (sof && len >= 7) {
                val h = u16(seg + 1)
                val w = u16(seg + 3)
                if (w <= 0 || h <= 0) return null
                return if (orientation >= 5) h to w else w to h
            }
            i += 2 + len
        }
        return null
    }

    private fun exifOrientation(b: ByteArray, tiff: Int, u16: (Int, Boolean) -> Int): Int? {
        val little = b[tiff] == 'I'.code.toByte()
        fun u32(at: Int): Int = if (little) u16(at, true) or (u16(at + 2, true) shl 16) else (u16(at, false) shl 16) or u16(at + 2, false)
        val ifd = tiff + u32(tiff + 4)
        val n = u16(ifd, little)
        for (k in 0 until n) {
            val e = ifd + 2 + k * 12
            if (u16(e, little) == 0x0112) return u16(e + 8, little)
        }
        return null
    }
}

/** The outbox's idempotency keys: the photo's client id (also its `client_id`) or the weight entry's, then the step. */
public object GroupOutboxKeys {
    /** `POST /images` (generation 1). */
    private fun e(epoch: Int): String = if (epoch >= 1) ":e$epoch" else ""

    public fun image(photo: String, epoch: Int = 0): String = "$photo:image" + e(epoch)

    /** `POST /images/{id}/session`, generation 2 and up. */
    public fun session(photo: String, generation: Int, epoch: Int = 0): String = "$photo:session:g$generation" + e(epoch)

    public fun complete(photo: String, generation: Int = 1, epoch: Int = 0): String = "$photo:complete" + (if (generation >= 2) ":g$generation" else "") + e(epoch)

    /** `DELETE /images/{id}`. */
    public fun remove(photo: String): String = "$photo:remove"

    /** `PUT /groups/{id}/weight`: one key per entry, so a repeat after a crash is the same request. */
    public fun weight(entry: String, epoch: Int = 0): String = "$entry:weight" + e(epoch)
}

/**
 * Sends the outboxes, one item at a time, on its own thread: separate from the scans' sync engine, which runs as before.
 * A group opened by reference that has no server id yet is opened first (the same `POST /groups/open` and key as
 * sync's step 0b).
 */
internal class GroupOutboxUploader(private val engine: FrontEngine, private val executor: Executor) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var again = false

    /** The photo or weight being sent now (for [UploadState.Uploading]). */
    @Volatile
    var sending: String? = null
        private set

    /** Starts a pass unless one is running (then one more follows it). */
    fun kick() {
        again = true
        if (!running.compareAndSet(false, true)) return
        executor.execute {
            try {
                while (again) {
                    again = false
                    runCatching { pass() }
                }
            } finally {
                running.set(false)
            }
            // A kick that arrived between the loop's last check and the release.
            if (again) kick()
        }
    }

    /** One pass over every group with something to send. Stops at a refused credential (nothing is marked failed). */
    private fun pass() {
        val outbox = engine.outbox ?: return
        val api = engine.api ?: return
        val store = engine.store ?: return
        val now = engine.clock()
        for (localId in outbox.all().keys.sorted()) {
            if (!outbox.file(localId).hasWork) continue
            val record = store[localId] ?: continue
            // Made in test mode and kept after the organisation went live: never sent with another sign-in.
            if (engine.isGroupKeptInTestMode(localId)) continue
            var groupId = record.groupId
            if (groupId == null) {
                // Nothing taken here reached the server: a photo marked removed is simply dropped.
                dropUnsentRemovals(localId)
                if (!outbox.file(localId).hasWork || record.externalRef.isEmpty()) continue
                groupId = try {
                    engine.openGroup(JournalGroupRef(record.kind, record.externalRef, localId), 0, record.pendingSpec ?: LogSpec())
                } catch (_: Exception) {
                    continue // offline, or not configured: tried again later
                }
            }
            for (p in outbox.file(localId).photos.filter { it.hasWork }) {
                if (!due(p.failure, p.nextAttemptAt, now)) continue
                if (!sendPhoto(p.clientId, localId, groupId, api, outbox)) return
            }
            val w = outbox.file(localId).weight
            if (w != null && w.sentAt == null && due(w.failure, w.nextAttemptAt, now)) {
                if (!sendWeight(w, localId, groupId, api, outbox)) return
            }
        }
    }

    private fun due(failure: OutboxFailure?, next: Long?, now: Long): Boolean {
        if (failure?.permanent == true) return false
        if (next != null && next > now) return false
        return true
    }

    private fun dropUnsentRemovals(localId: String) {
        val outbox = engine.outbox ?: return
        for (p in outbox.file(localId).photos) {
            if (p.removeRequestedAt != null && p.removedAt == null && p.serverId == null) {
                runCatching { outbox.updatePhoto(localId, p.clientId) { it.copy(removedAt = engine.clock()) } }
            }
        }
        outbox.releaseBytes()
    }

    // ---- a photo ----

    /** False when the pass must stop (the credential was refused). */
    private fun sendPhoto(id: String, localId: String, groupId: String, api: TimbereyeApi, outbox: GroupOutboxStore): Boolean {
        sending = id
        engine.outboxChanged()
        try {
            upload(id, localId, groupId, api, outbox)
            return true
        } catch (e: Exception) {
            return record(e) { change -> outbox.updatePhoto(localId, id) { p -> change(Triple(p.failure, p.attempts, p.nextAttemptAt)).let { (f, a, n) -> p.copy(failure = f, attempts = a, nextAttemptAt = n) } } }
        } finally {
            sending = null
            engine.outboxChanged()
        }
    }

    private fun upload(id: String, localId: String, groupId: String, api: TimbereyeApi, outbox: GroupOutboxStore) {
        while (true) {
            val p = outbox.file(localId).photos.firstOrNull { it.clientId == id } ?: return
            if (p.removedAt != null) return
            if (p.removeRequestedAt != null) {
                p.serverId?.let { serverId ->
                    try {
                        api.removeImage(serverId, GroupOutboxKeys.remove(id))
                    } catch (e: TimbereyeApiException.Api) {
                        if (e.status != 404) throw e // 404: gone already
                    }
                }
                outbox.updatePhoto(localId, id) { it.copy(removedAt = engine.clock(), failure = null) }
                outbox.releaseBytes()
                return
            }
            val gen = p.generationValue
            val file = outbox.photoFile(localId, id)
            when (p.status) {
                OutboxPhotoStatus.CONFIRMED -> return
                OutboxPhotoStatus.PENDING -> {
                    if (p.localDeletedAt != null || !file.exists()) throw OutboxStop("local_image_missing", "The photo is no longer on this phone.")
                    val serverId = p.serverId
                    val session = if (gen >= 2 && serverId != null) {
                        api.createImageSession(serverId, GroupOutboxKeys.session(id, gen, outbox.file(localId).keyEpoch ?: 0))
                    } else {
                        api.createImageUploadSession(
                            CreateImageRequest(
                                subject = "group", kind = p.kind, clientId = p.clientId, scanId = null, groupId = groupId, itemId = null, sha256 = p.sha256,
                                contentLength = p.byteCount, contentType = "image/jpeg", width = p.width, height = p.height, location = null,
                                capturedAtMillis = p.takenAt, sourceImageId = null, region = null, caption = p.caption,
                            ),
                            GroupOutboxKeys.image(id, outbox.file(localId).keyEpoch ?: 0),
                        )
                    }
                    outbox.updatePhoto(localId, id) { it.copy(serverId = session.image.id) }
                    val uri = session.sessionUri
                    if (uri == null) {
                        confirm(id, localId, outbox)
                        return
                    }
                    if (!(uri.startsWith("https://", true) || uri.startsWith("http://", true))) {
                        throw OutboxStop("session_uri_unsupported", "The upload session URI is not an http(s) URL.")
                    }
                    try {
                        ResumableUploader(engine.uploadTransport ?: return).upload(uri, file, p.byteCount)
                        outbox.updatePhoto(localId, id) { it.copy(status = OutboxPhotoStatus.UPLOADED) }
                    } catch (_: TimbereyeApiException.UploadSessionExpired) {
                        reupload(id, localId, outbox, gen)
                    }
                }
                OutboxPhotoStatus.UPLOADED -> {
                    val serverId = p.serverId
                    if (serverId == null) {
                        outbox.updatePhoto(localId, id) { it.copy(status = OutboxPhotoStatus.PENDING) }
                        continue
                    }
                    try {
                        api.completeImageUpload(serverId, GroupOutboxKeys.complete(id, gen, outbox.file(localId).keyEpoch ?: 0))
                    } catch (e: TimbereyeApiException.Api) {
                        if (e.status == 409 && (e.code == "upload_incomplete" || e.code == "upload_hash_mismatch")) {
                            reupload(id, localId, outbox, gen)
                            continue
                        }
                        throw e
                    }
                    confirm(id, localId, outbox)
                    return
                }
            }
        }
    }

    private fun confirm(id: String, localId: String, outbox: GroupOutboxStore) =
        outbox.updatePhoto(localId, id) { it.copy(status = OutboxPhotoStatus.CONFIRMED, confirmedAt = engine.clock(), failure = null, attempts = null, nextAttemptAt = null) }

    /** Protocol 7.4: at most 3 re-uploads, then a permanent failure. */
    private fun reupload(id: String, localId: String, outbox: GroupOutboxStore, gen: Int) {
        if (gen >= 4) {
            outbox.updatePhoto(localId, id) { it.copy(status = OutboxPhotoStatus.PENDING) }
            throw OutboxStop("upload_verification_failed", "The photo was refused after 3 re-uploads.")
        }
        outbox.updatePhoto(localId, id) { it.copy(status = OutboxPhotoStatus.PENDING, generation = gen + 1) }
    }

    // ---- the weight ----

    private fun sendWeight(w: OutboxWeight, localId: String, groupId: String, api: TimbereyeApi, outbox: GroupOutboxStore): Boolean {
        var ticket = w.ticketImageId
        val photo = w.ticketPhotoClientId?.let { c -> outbox.file(localId).photos.firstOrNull { it.clientId == c } }
        if (photo != null) {
            ticket = when {
                photo.removeRequestedAt != null || photo.removedAt != null -> null
                photo.status == OutboxPhotoStatus.CONFIRMED && photo.serverId != null -> photo.serverId
                photo.failure?.permanent == true -> null // the photo stays on the phone with its problem; the weight goes without it
                else -> return true // sent after the ticket's photo
            }
        }
        sending = w.clientId
        engine.outboxChanged()
        try {
            val g = api.setGroupWeight(groupId, GroupWeightRequest(unit = w.unit, gross = w.gross, tare = w.tare, ticketRef = w.ticketRef, weighedAtMillis = w.weighedAt, ticketImageId = ticket), GroupOutboxKeys.weight(w.clientId, outbox.file(localId).keyEpoch ?: 0))
            // A newer entry made meanwhile stays to be sent.
            outbox.update(localId) { f -> if (f.weight?.clientId == w.clientId) f.copy(weight = f.weight.copy(sentAt = engine.clock(), failure = null)) else f }
            g.weight?.let { sw -> engine.update(localId) { it.copy(serverWeight = ServerWeight(sw)) } }
            return true
        } catch (e: Exception) {
            return record(e) { change ->
                outbox.update(localId) { f ->
                    val entry = f.weight
                    if (entry == null || entry.clientId != w.clientId) f
                    else change(Triple(entry.failure, entry.attempts, entry.nextAttemptAt)).let { (fl, a, n) -> f.copy(weight = entry.copy(failure = fl, attempts = a, nextAttemptAt = n)) }
                }
            }
        } finally {
            sending = null
            engine.outboxChanged()
        }
    }

    // ---- failures ----

    /**
     * Section 9 of the protocol, for the outbox: transient failures back off (30 s doubling to 30 min, or the server's
     * wait), account-level refusals wait for time or the office, a refused credential stops the pass, and anything else
     * is kept with its reason until `retryUploads()`. False: stop the pass.
     */
    private fun record(error: Exception, write: ((Triple<OutboxFailure?, Int?, Long?>) -> Triple<OutboxFailure?, Int?, Long?>) -> Unit): Boolean {
        val now = engine.clock()
        if (error is OutboxStop) {
            runCatching { write { (_, a, n) -> Triple(OutboxFailure(error.code, error.message, now, permanent = true), a, n) } }
            return true
        }
        if (error is TimbereyeApiException.Api && error.status == 401) return false
        if (error is TimbereyeApiException.TokenUnavailable) return false
        val api = error as? TimbereyeApiException.Api
        val code = api?.code
        val selfHealing = code?.let { FrontEngine.SELF_HEALING[it] }
        val transient = selfHealing != null || api == null || api.status >= 500 || api.status == 429 || api.status == 408 ||
            (api.status == 409 && code == "idempotency_request_in_progress")
        runCatching {
            write { (_, attempts, _) ->
                val n = (attempts ?: 0) + 1
                if (transient) {
                    val backoff = minOf(30_000L * (1L shl minOf(n - 1, 20)), 1_800_000L)
                    val wait = selfHealing ?: api?.retryAfterMillis?.let { minOf(it, 3_600_000L) } ?: backoff
                    Triple(OutboxFailure(code ?: kindOf(error), error.message ?: kindOf(error), now, permanent = false), n, now + wait)
                } else {
                    Triple(OutboxFailure(code ?: "http_${api.status}", error.message ?: "refused", now, permanent = true), n, null)
                }
            }
        }
        return true
    }

    private fun kindOf(e: Exception): String = when (e) {
        is TimbereyeApiException.Connection -> "connection"
        is TimbereyeApiException.Storage -> "storage"
        is TimbereyeApiException.BadResponse -> "decoding"
        is TimbereyeApiException.Api -> "api"
        else -> "connection"
    }
}
