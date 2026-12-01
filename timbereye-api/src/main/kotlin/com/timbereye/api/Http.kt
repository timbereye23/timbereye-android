// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/** One HTTP request. Bodies are byte arrays: the largest is a 10 MB multipart image or a resumable chunk. */
public class HttpRequest(
    public val method: String,
    public val url: String,
    public val headers: Map<String, String> = emptyMap(),
    public val body: ByteArray? = null,
) {
    override fun toString(): String = "$method $url"
}

/** One HTTP response. Header names are matched case-insensitively. */
public class HttpResponse(
    public val status: Int,
    headers: Map<String, String> = emptyMap(),
    public val body: ByteArray = ByteArray(0),
) {
    private val lowered: Map<String, String> = headers.entries.associate { it.key.lowercase() to it.value }
    public val headers: Map<String, String> get() = lowered

    public fun header(name: String): String? = lowered[name.lowercase()]
    public val text: String get() = String(body, Charsets.UTF_8)
    public val isSuccess: Boolean get() = status in 200..299
}

/**
 * The seam between the client and the network. A network failure (no route, reset, TLS, timeout) is
 * an [IOException]; every HTTP status, including 4xx and 5xx, is a normal [HttpResponse]. The
 * client treats any other exception, and any `Error`, as a bug and lets it through.
 *
 * Implementations must not follow redirects and must not add credentials: the client sets every
 * header it wants sent.
 */
public interface HttpTransport {
    @Throws(IOException::class)
    public fun execute(request: HttpRequest): HttpResponse

    /**
     * Streams a response body into [sink] (a model file of several MB) and returns the response
     * without its body. The default buffers through [execute]; [HttpUrlConnectionTransport] streams.
     */
    @Throws(IOException::class)
    public fun download(request: HttpRequest, sink: OutputStream): HttpResponse {
        val r = execute(request)
        if (r.isSuccess) sink.write(r.body)
        return HttpResponse(r.status, r.headers)
    }
}

/**
 * The default transport on `java.net.HttpURLConnection`, present on every Android version with no
 * added dependency (spec 4.7: low-cost devices, small footprint). OkHttp would add about 1 MB and a
 * dependency per host app for features this client does not need: no HTTP/2 push, no interceptors,
 * no connection tuning; `HttpURLConnection` on Android already is OkHttp inside. Redirects are
 * disabled (the API does not redirect, and a 308 from resumable storage means "resume incomplete").
 */
public class HttpUrlConnectionTransport(
    private val connectTimeoutMillis: Int = 15_000,
    private val readTimeoutMillis: Int = 60_000,
) : HttpTransport {
    @Throws(IOException::class)
    override fun execute(request: HttpRequest): HttpResponse {
        val c = open(request)
        try {
            val status = c.responseCode
            val stream = if (status >= 400) c.errorStream else c.inputStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return HttpResponse(status, responseHeaders(c), bytes)
        } finally {
            c.disconnect()
        }
    }

    @Throws(IOException::class)
    override fun download(request: HttpRequest, sink: OutputStream): HttpResponse {
        val c = open(request)
        try {
            val status = c.responseCode
            if (status in 200..299) {
                c.inputStream.use { input ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                    }
                }
                return HttpResponse(status, responseHeaders(c))
            }
            val bytes = c.errorStream?.use { it.readBytes() } ?: ByteArray(0)
            return HttpResponse(status, responseHeaders(c), bytes)
        } finally {
            c.disconnect()
        }
    }

    private fun open(r: HttpRequest): HttpURLConnection {
        val c = URL(r.url).openConnection() as HttpURLConnection
        c.connectTimeout = connectTimeoutMillis
        c.readTimeout = readTimeoutMillis
        c.instanceFollowRedirects = false
        c.requestMethod = r.method
        c.useCaches = false
        for ((k, v) in r.headers) c.setRequestProperty(k, v)
        val body = r.body
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body) }
        }
        return c
    }

    private fun responseHeaders(c: HttpURLConnection): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in c.headerFields) if (k != null && v.isNotEmpty()) out[k] = v.last()
        return out
    }
}

/** A multipart/form-data body with a boundary derived from `seed`, so a retry is byte-identical. */
public class MultipartBody private constructor(public val boundary: String, public val bytes: ByteArray) {
    public val contentType: String get() = "multipart/form-data; boundary=$boundary"

    public class Builder(seed: String) {
        private val boundary = "----timbereye-" + seed.filter { it.isLetterOrDigit() || it == '-' }
        private val out = ByteArrayOutputStream()

        public fun field(name: String, value: String): Builder {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray(Charsets.UTF_8))
            out.write(value.toByteArray(Charsets.UTF_8))
            out.write("\r\n".toByteArray(Charsets.UTF_8))
            return this
        }

        public fun file(name: String, filename: String, contentType: String, data: ByteArray): Builder {
            out.write(
                ("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$filename\"\r\n" +
                    "Content-Type: $contentType\r\n\r\n").toByteArray(Charsets.UTF_8),
            )
            out.write(data)
            out.write("\r\n".toByteArray(Charsets.UTF_8))
            return this
        }

        public fun build(): MultipartBody {
            out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            return MultipartBody(boundary, out.toByteArray())
        }
    }
}

internal fun File.sha256Hex(): String {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    java.io.FileInputStream(this).use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
}

internal fun ByteArray.sha256Hex(): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
