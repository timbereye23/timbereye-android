// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.capture.ModelDescriptor
import com.timbereye.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

/** What [DetectorModelLoader.load] found. */
public sealed interface ModelLoadResult {
    /** A verified model file; [descriptor] is what the journal records (`id@version`, hash, licence). */
    public class Loaded(public val file: File, public val descriptor: ModelDescriptor, public val fromCache: Boolean) : ModelLoadResult

    /** The server has no detector model (501, or 503 `model_unavailable`): the host runs without one (tag-only capture). */
    public object NoModelAvailable : ModelLoadResult

    /** The server could not be reached or refused, and no verified model is cached. */
    public class Unavailable(public val reason: TimbereyeApiException) : ModelLoadResult
}

/**
 * The pure-JVM half of the detector (spec 4.3: "the SDK downloads it, checks the hash and caches it,
 * so swapping the model needs no app release"): asks `GET /models/detector`, downloads the signed
 * URL, verifies SHA-256 and size, and caches the file under `<cacheDir>/<id>/<version>/`. The
 * TensorFlow Lite `LogDetector` that loads the file is Android-only and lives in the Android module.
 *
 *  - 501 (`not_implemented`) and 503 `model_unavailable` mean "no model available", not an error (neither is retried).
 *  - The server's `layout` is written next to the model as `<model>.spec.json` (the sidecar
 *    `TfliteLogDetector.readSpec` reads), after the hash check and by temporary file and rename; a cached
 *    model without one keeps the reader's defaults. A cached model is given the advertised layout when it lacks one.
 *  - A verified cached copy of the advertised `id@version` is reused without downloading.
 *  - When the server cannot be reached, the newest verified cached model is returned (offline capture).
 *  - A download is written to a temporary file and renamed only after the hash matched; a bad hash
 *    deletes it and fails with [TimbereyeApiException.Integrity]. No partial file is ever served.
 *
 * The signed URL is fetched with no `Authorization` header.
 */
public class DetectorModelLoader(
    private val api: TimbereyeApi,
    private val cacheDir: File,
    /** Re-hash the cached file on every load (a few ms to ~100 ms for a few MB). Off trusts size and the marker. */
    private val verifyCachedHash: Boolean = true,
    /** Which model to ask for: the log detector (`GET /models/detector`), or the board-end counter ([boardEndCounter]). */
    private val describe: (TimbereyeApi) -> DetectorModelResponse = { it.getDetectorModel() },
) {
    public companion object {
        /**
         * The lumber board-end counter (`GET /models/board-end-counter?platform=android`, format `tflite`), downloaded,
         * checked by SHA-256 and cached the same way. Give it a [cacheDir] of its own: offline, the loader falls back to the
         * newest model in its directory, which must never be the log detector.
         */
        public fun boardEndCounter(api: TimbereyeApi, cacheDir: File, verifyCachedHash: Boolean = true): DetectorModelLoader =
            DetectorModelLoader(api, cacheDir, verifyCachedHash) { it.getBoardEndCounterModel() }
    }

    /**
     * [onDownload] is called only when a file is actually downloaded: with 0.0 when it starts and then with the
     * fraction received (at most about 100 calls), or with null throughout when the server sent no `size_bytes`.
     * It runs on the calling thread.
     */
    public fun load(onDownload: ((Double?) -> Unit)? = null): ModelLoadResult {
        val info = try {
            describe(api)
        } catch (e: TimbereyeApiException) {
            if (e.isNotImplemented || e.isModelUnavailable) return ModelLoadResult.NoModelAvailable
            return latestVerifiedCached()?.let { ModelLoadResult.Loaded(it.first, it.second, true) }
                ?: ModelLoadResult.Unavailable(e)
        }
        cached(info.id, info.version)?.let { hit ->
            if (info.layout != null && !sidecar(hit.first).isFile) writeSidecar(hit.first, info.layout)
            return ModelLoadResult.Loaded(hit.first, hit.second, true)
        }
        val loaded = download(info, onDownload)
        return ModelLoadResult.Loaded(loaded.first, loaded.second, false)
    }

    /** The verified cached model for this exact id and version, or null. */
    public fun cached(id: String, version: String): Pair<File, ModelDescriptor>? {
        val dir = versionDir(id, version)
        val meta = readMeta(File(dir, META)) ?: return null
        val file = File(dir, MODEL)
        if (!file.isFile) return null
        if (meta.sizeBytes != null && file.length() != meta.sizeBytes) return null
        if (verifyCachedHash && file.sha256Hex() != meta.descriptor.sha256) return null
        return file to meta.descriptor
    }

    /** Deletes every cached version of [id] except [keepVersion]. */
    public fun prune(id: String, keepVersion: String) {
        val idDir = File(cacheDir, segment(id))
        for (v in idDir.listFiles().orEmpty()) if (v.name != segment(keepVersion)) v.deleteRecursively()
    }

    private fun latestVerifiedCached(): Pair<File, ModelDescriptor>? {
        var best: Triple<Long, File, ModelDescriptor>? = null
        for (idDir in cacheDir.listFiles().orEmpty()) for (vDir in idDir.listFiles().orEmpty()) {
            val meta = readMeta(File(vDir, META)) ?: continue
            val hit = cached(meta.descriptor.id, meta.descriptor.version) ?: continue
            val t = File(vDir, META).lastModified()
            if (best == null || t > best.first) best = Triple(t, hit.first, hit.second)
        }
        return best?.let { it.second to it.third }
    }

    private fun download(info: DetectorModelResponse, onDownload: ((Double?) -> Unit)?): Pair<File, ModelDescriptor> {
        val dir = versionDir(info.id, info.version)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw TimbereyeApiException.Integrity("cannot create ${dir.name}")
        dir.listFiles()?.filter { it.name.contains(TMP) }?.forEach { it.delete() }
        val temp = File(dir, "$MODEL$TMP${UUID.randomUUID()}")
        val md = MessageDigest.getInstance("SHA-256")
        try {
            val res = try {
                val total = info.sizeBytes?.takeIf { it > 0 }
                onDownload?.invoke(if (total != null) 0.0 else null)
                DigestOutputStream(FileOutputStream(temp), md).use { file ->
                    val out = if (onDownload == null) file else ProgressStream(file, total, onDownload)
                    api.downloadSigned(info.downloadUrl, out)
                }
            } catch (e: IOException) {
                throw TimbereyeApiException.Connection("model download failed: ${e.message}", e)
            }
            if (!res.isSuccess) throw TimbereyeApiException.Storage(res.status, "model download returned ${res.status}")
            val actual = md.digest().joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
            if (actual != info.sha256.lowercase()) throw TimbereyeApiException.Integrity("model sha256 mismatch: expected ${info.sha256}, got $actual")
            if (info.sizeBytes != null && temp.length() != info.sizeBytes) {
                throw TimbereyeApiException.Integrity("model size mismatch: expected ${info.sizeBytes}, got ${temp.length()}")
            }
            val final = File(dir, MODEL)
            if (!temp.renameTo(final)) throw TimbereyeApiException.Integrity("cannot move the model into the cache")
            // The layout before the metadata: a cache entry marked complete always has the sidecar it was served with.
            val side = sidecar(final)
            if (info.layout != null) writeSidecar(final, info.layout) else side.delete()
            val descriptor = ModelDescriptor(info.id, info.version, actual, info.licence, info.inputWidth, info.inputHeight)
            writeMeta(File(dir, META), descriptor, final.length())
            return final to descriptor
        } finally {
            temp.delete()
        }
    }

    /** The sidecar `TfliteLogDetector.readSpec` reads: `<model file>.spec.json`. */
    private fun sidecar(model: File): File = File(model.path + SIDECAR)

    /** The server's `layout` object as given, by temporary file and rename. */
    private fun writeSidecar(model: File, layout: Map<String, Any?>) {
        val f = sidecar(model)
        val tmp = File(f.parentFile, "${f.name}$TMP${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(Json.write(layout).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) throw TimbereyeApiException.Integrity("cannot write the model layout")
        } catch (e: IOException) {
            throw TimbereyeApiException.Integrity("cannot write the model layout: ${e.message}")
        } finally {
            tmp.delete()
        }
    }

    /** Counts bytes on their way to the file and reports the fraction, at most once per whole percent. */
    private class ProgressStream(out: OutputStream, private val total: Long?, private val report: (Double?) -> Unit) : FilterOutputStream(out) {
        private var received = 0L
        private var lastPercent = 0L

        override fun write(b: Int) {
            out.write(b)
            advance(1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            advance(len.toLong())
        }

        private fun advance(n: Long) {
            received += n
            if (total == null) return
            val percent = minOf(100L, received * 100 / total)
            if (percent > lastPercent) {
                lastPercent = percent
                report(percent / 100.0)
            }
        }
    }

    private class Meta(val descriptor: ModelDescriptor, val sizeBytes: Long?)

    private fun readMeta(f: File): Meta? = try {
        @Suppress("UNCHECKED_CAST")
        val m = Json.parse(f.readText(Charsets.UTF_8)) as Map<String, Any?>
        Meta(
            ModelDescriptor(
                m["id"] as String, m["version"] as String, m["sha256"] as String, m["licence"] as String?,
                (m["input_width"] as? Number)?.toInt(), (m["input_height"] as? Number)?.toInt(),
            ),
            (m["size_bytes"] as? Number)?.toLong(),
        )
    } catch (_: Exception) {
        null
    }

    /** Written last, by temporary file and rename: its presence marks a complete, verified download. */
    private fun writeMeta(f: File, d: ModelDescriptor, size: Long) {
        val tree = mapOf(
            "id" to d.id, "version" to d.version, "sha256" to d.sha256, "licence" to d.licence,
            "input_width" to d.inputWidth?.toLong(), "input_height" to d.inputHeight?.toLong(), "size_bytes" to size,
        )
        val tmp = File(f.parentFile, "${f.name}$TMP${UUID.randomUUID()}")
        FileOutputStream(tmp).use { out ->
            out.write(Json.write(tree).toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(f)) throw TimbereyeApiException.Integrity("cannot write the model metadata")
    }

    private fun versionDir(id: String, version: String): File = File(File(cacheDir, segment(id)), segment(version))

    /** A path segment: letters, digits, `.`, `_` and `-` pass; everything else is percent-escaped, and dot-only names are escaped. */
    private fun segment(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = (b.toInt() and 0xFF).toChar()
            if (c.isLetterOrDigit() && c.code < 128 || c == '_' || c == '-' || c == '.') sb.append(c) else sb.append(String.format("%%%02X", b.toInt() and 0xFF))
        }
        val r = sb.toString()
        return if (r.isEmpty() || r.all { it == '.' }) r.replace(".", "%2E").ifEmpty { "%00" } else r
    }

}

private const val MODEL = "model.bin"
private const val META = "model.json"
private const val TMP = ".tmp-"
private const val SIDECAR = ".spec.json"
