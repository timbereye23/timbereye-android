// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Sends a file to a resumable session URI from `POST /images` (spec 3.5: "PUT the bytes to the URI,
 * resuming with Content-Range after a drop"), using the Google Cloud Storage resumable protocol:
 *
 *  - chunks are `PUT` with `Content-Range: bytes first-last/total`; `308` with an optional
 *    `Range: bytes=0-last` means "continue after last", `200` or `201` means the object is complete;
 *  - the committed offset is asked with an empty `PUT` and `Content-Range: bytes * / total`.
 *
 * No `Authorization` header is sent: the session URI carries the grant ("No other credentials are
 * needed"), and a bearer token must never go to the object store. The committed offset always comes
 * from the server, so an interrupted upload resumes in a fresh process from nothing but the URI.
 * Every chunk except the last is a multiple of 256 KiB, as the protocol requires; the default is 512 KiB
 * (protocol 7.3 b). A `412` at any point means the object already exists in full (an earlier upload
 * completed): the upload returns normally and the caller goes on to `complete`.
 */
public class ResumableUploader(
    private val transport: HttpTransport,
    private val retry: RetryPolicy = RetryPolicy(),
    private val sleeper: Sleeper = Sleeper.THREAD,
    private val random: () -> Double = { Math.random() },
    chunkSizeBytes: Int = DEFAULT_CHUNK_BYTES,
) {
    private val chunkSize: Int = maxOf(CHUNK_MULTIPLE, chunkSizeBytes / CHUNK_MULTIPLE * CHUNK_MULTIPLE)

    /**
     * Uploads [file] (whose length must be [total]) and returns when the store reports it complete.
     * [progress] receives the committed byte count after each chunk. Throws
     * [TimbereyeApiException.UploadSessionExpired] when the session is gone,
     * [TimbereyeApiException.Storage] for unexpected statuses and [TimbereyeApiException.Connection]
     * when the network stays down past the retry budget of one chunk.
     */
    public fun upload(sessionUri: String, file: File, total: Long, progress: (Long) -> Unit = {}) {
        require(total > 0 && file.length() == total) { "file length ${file.length()} differs from $total" }
        var offset = committed(sessionUri, total) ?: return
        progress(offset)
        var stalls = 0
        RandomAccessFile(file, "r").use { raf ->
            while (offset < total) {
                val n = minOf(chunkSize.toLong(), total - offset).toInt()
                val buf = ByteArray(n)
                raf.seek(offset)
                raf.readFully(buf)
                val next: Long?
                try {
                    next = putChunk(sessionUri, buf, offset, total)
                } catch (e: Exception) {
                    // Only a dropped connection or a 429/5xx from the store is worth another try.
                    val transient = e is IOException || (e is TimbereyeApiException.Storage && (e.status == 408 || e.status == 429 || e.status >= 500))
                    if (!transient || ++stalls > retry.maxRetries) {
                        throw if (e is IOException) TimbereyeApiException.Connection("upload interrupted: ${e.message}", e) else e
                    }
                    sleeper.sleep(retry.backoffMillis(stalls - 1, random))
                    // The chunk may have been partly or fully committed before the drop: ask, then continue from there.
                    offset = committed(sessionUri, total) ?: run { progress(total); return }
                    continue
                }
                if (next == null) {
                    progress(total)
                    return
                }
                if (next > offset) stalls = 0
                offset = next
                progress(offset)
            }
        }
        // Everything was acknowledged by 308 only: ask once more so that a completed object is confirmed.
        committed(sessionUri, total)
    }

    /** The committed offset, or null when the object is complete. */
    private fun committed(sessionUri: String, total: Long): Long? {
        val r = withRetry { transport.execute(HttpRequest("PUT", sessionUri, mapOf("Content-Range" to "bytes */$total"), ByteArray(0))) }
        return interpret(r)
    }

    /** The new committed offset after sending the chunk, or null when the object is complete. Throws on any failure. */
    private fun putChunk(sessionUri: String, chunk: ByteArray, offset: Long, total: Long): Long? {
        val r = transport.execute(HttpRequest("PUT", sessionUri, mapOf("Content-Range" to "bytes $offset-${offset + chunk.size - 1}/$total"), chunk))
        return interpret(r)
    }

    private fun interpret(r: HttpResponse): Long? = when (r.status) {
        200, 201, 412 -> null
        308 -> r.header("Range")?.let { Regex("""bytes=0-(\d+)""").find(it)?.groupValues?.get(1)?.toLong()?.plus(1) } ?: 0L
        400, 403, 404, 410 -> throw TimbereyeApiException.UploadSessionExpired("upload session rejected with ${r.status}")
        else -> throw TimbereyeApiException.Storage(r.status, "storage returned ${r.status}")
    }

    private fun withRetry(call: () -> HttpResponse): HttpResponse {
        var attempt = 0
        while (true) {
            try {
                val r = call()
                if ((r.status in 500..599 || r.status == 429 || r.status == 408) && attempt < retry.maxRetries) {
                    // fall through to the backoff below
                } else {
                    return r
                }
            } catch (e: IOException) {
                if (attempt >= retry.maxRetries) throw TimbereyeApiException.Connection("upload interrupted: ${e.message}", e)
            }
            sleeper.sleep(retry.backoffMillis(attempt, random))
            attempt++
        }
    }

    public companion object {
        public const val DEFAULT_CHUNK_BYTES: Int = 512 * 1024
        private const val CHUNK_MULTIPLE = 256 * 1024
    }
}
