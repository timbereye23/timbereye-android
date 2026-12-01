// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.sun.net.httpserver.HttpServer
import com.timbereye.capture.ModelDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A resumable object store as Google Cloud Storage behaves, with injectable drops. */
class FakeResumableStore : HttpTransport {
    val committed = ByteArrayOutputStream()
    var complete = false
    var total = -1L
    val puts = ArrayList<HttpRequest>()
    /** Called before the n-th PUT is applied (1-based); may throw to drop the connection or return a status. */
    var beforePut: (Int) -> HttpResponse? = { null }
    /** Drops the connection after applying the n-th PUT (the server got the bytes, the client did not hear). */
    var dropAfterApply: Set<Int> = emptySet()
    var gone = false

    override fun execute(request: HttpRequest): HttpResponse {
        require(request.method == "PUT")
        require("Authorization" !in request.headers) { "no credentials go to the object store" }
        puts += request
        val n = puts.size
        beforePut(n)?.let { return it }
        if (gone) return HttpResponse(404)
        val cr = request.headers["Content-Range"]!!
        val m = Regex("""bytes (\*|(\d+)-(\d+))/(\d+)""").matchEntire(cr)!!
        total = m.groupValues[4].toLong()
        if (m.groupValues[1] != "*") {
            val first = m.groupValues[2].toLong()
            if (first != committed.size().toLong()) return HttpResponse(400)
            committed.write(request.body!!)
            if (committed.size().toLong() == total) complete = true
            if (n in dropAfterApply) throw IOException("dropped after apply")
        }
        return when {
            complete -> HttpResponse(200)
            committed.size() == 0 -> HttpResponse(308)
            else -> HttpResponse(308, mapOf("Range" to "bytes=0-${committed.size() - 1}"))
        }
    }
}

class ResumableUploadTest {
    private lateinit var dir: File

    @BeforeTest fun setUp() { dir = Files.createTempDirectory("te-up-").toFile() }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private fun file(n: Int): File = File(dir, "f.jpg").also { f -> f.writeBytes(ByteArray(n) { (it * 7).toByte() }) }

    private fun uploader(store: HttpTransport, sleeper: RecordingSleeper = RecordingSleeper(), chunk: Int = 256 * 1024) =
        ResumableUploader(store, RetryPolicy(), sleeper, { 1.0 }, chunk)

    @Test
    fun uploadsInChunksAndReportsProgress() {
        val f = file(600_000)
        val store = FakeResumableStore()
        val progress = ArrayList<Long>()
        uploader(store).upload("https://store/s1", f, f.length()) { progress += it }
        assertTrue(store.complete)
        assertEquals(f.readBytes().toList(), store.committed.toByteArray().toList())
        assertEquals(0L, progress.first())
        assertEquals(600_000L, progress.last())
        assertEquals(3, store.puts.count { it.body!!.isNotEmpty() }, "256 KiB chunks: 262144 + 262144 + 75712")
    }

    @Test
    fun resumesFromTheCommittedOffsetInAFreshUploader() {
        val f = file(600_000)
        val store = FakeResumableStore()
        // First process: dies (a crash is not an IOException) after the first chunk.
        store.beforePut = { n -> if (n == 3) throw Error("process death") else null }
        assertFailsWith<Error> { uploader(store).upload("https://store/s1", f, f.length()) }
        assertEquals(262_144, store.committed.size())
        // Second process: nothing but the URI. It asks the store where it is, and sends only the rest.
        store.beforePut = { null }
        store.puts.clear()
        uploader(store).upload("https://store/s1", f, f.length())
        assertTrue(store.complete)
        assertEquals(f.readBytes().toList(), store.committed.toByteArray().toList())
        assertEquals("bytes */600000", store.puts.first().headers["Content-Range"])
        assertEquals("bytes 262144-524287/600000", store.puts[1].headers["Content-Range"])
    }

    @Test
    fun aDroppedChunkIsResumedFromWhatTheStoreCommitted() {
        val f = file(600_000)
        val store = FakeResumableStore()
        store.dropAfterApply = setOf(3)
        val sleeper = RecordingSleeper()
        uploader(store, sleeper).upload("https://store/s1", f, f.length())
        assertTrue(store.complete)
        assertEquals(f.readBytes().toList(), store.committed.toByteArray().toList(), "no byte is sent twice or skipped")
        assertEquals(listOf(500L), sleeper.sleeps)
    }

    @Test
    fun aCompleteObjectNeedsNoBytes() {
        val f = file(100)
        val store = FakeResumableStore()
        store.committed.write(f.readBytes()); store.complete = true
        uploader(store).upload("https://store/s1", f, f.length())
        assertEquals(1, store.puts.size)
    }

    @Test
    fun anExistingObjectIs412AndMeansCompleteIsNext() {
        val f = file(300_000)
        val store = FakeResumableStore()
        store.beforePut = { HttpResponse(412) }
        uploader(store).upload("https://store/s1", f, f.length())
        assertEquals(1, store.puts.size, "nothing more is sent once the store says the object exists")
    }

    @Test
    fun theDefaultChunkIs512KiBAndAStoreTimeoutIsRetried() {
        assertEquals(512 * 1024, ResumableUploader.DEFAULT_CHUNK_BYTES)
        val f = file(600_000)
        val store = FakeResumableStore()
        store.beforePut = { n -> if (n == 2) HttpResponse(408) else null }
        ResumableUploader(store, RetryPolicy(), RecordingSleeper(), { 1.0 }).upload("https://store/s1", f, f.length())
        assertTrue(store.complete)
        assertEquals(listOf(524_288, 75_712), store.puts.map { it.body!!.size }.filter { it > 0 }.distinct().sortedDescending())
    }

    @Test
    fun aGoneSessionIsReportedAsExpired() {
        val f = file(100)
        val store = FakeResumableStore().also { it.gone = true }
        assertFailsWith<TimbereyeApiException.UploadSessionExpired> { uploader(store).upload("https://store/s1", f, f.length()) }
    }

    @Test
    fun aDeadNetworkGivesUpAfterTheRetryBudget() {
        val f = file(600_000)
        val store = FakeResumableStore()
        store.beforePut = { n -> if (n >= 2) throw IOException("down") else null }
        assertFailsWith<TimbereyeApiException.Connection> { uploader(store).upload("https://store/s1", f, f.length()) }
    }

    @Test
    fun serverErrorsFromTheStoreAreRetried() {
        val f = file(300_000)
        val store = FakeResumableStore()
        store.beforePut = { n -> if (n == 2) HttpResponse(503) else null }
        uploader(store).upload("https://store/s1", f, f.length())
        assertTrue(store.complete)
    }
}

class DetectorModelLoaderTest {
    private lateinit var dir: File

    @BeforeTest fun setUp() { dir = Files.createTempDirectory("te-model-").toFile() }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private val bytes = ByteArray(5000) { (it % 251).toByte() }
    private val sha = bytes.sha256Hex()
    private fun modelJson(size: Long = 5000, hash: String = sha, version: String = "2.1.0") =
        """{"object":"model","id":"log-detector","version":"$version","size_bytes":$size,"sha256":"$hash","licence":"Apache-2.0","input_size":{"width":640,"height":640},"download_url":"https://dl.example/m","download_url_expires_at":"2026-11-22T10:00:00Z"}"""

    private fun loader(t: HttpTransport) = DetectorModelLoader(
        TimbereyeApi(t, TokenProvider { "tok" }, ApiOptions(sleeper = RecordingSleeper(), random = { 1.0 })), File(dir, "cache"),
    )

    private fun bin(status: Int = 200, body: ByteArray = bytes): () -> HttpResponse = { HttpResponse(status, emptyMap(), body) }

    @Test
    fun noModelOnTheServerIsNotAnError() {
        val t = ScriptedTransport.of(ScriptedTransport.error(501, "not_implemented"))
        assertIs<ModelLoadResult.NoModelAvailable>(loader(t).load())
        assertEquals(1, t.requests.size, "501 is not retried")
        assertTrue(t.requests.single().url.endsWith("/models/detector?platform=android"), "the Android build (format tflite) is asked for")
    }

    @Test
    fun downloadsVerifiesCachesAndReusesWithoutDownloading() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()), bin(), ScriptedTransport.json(200, modelJson()))
        val l = loader(t)
        val first = assertIs<ModelLoadResult.Loaded>(l.load())
        assertFalse(first.fromCache)
        assertEquals(bytes.toList(), first.file.readBytes().toList())
        assertEquals("log-detector@2.1.0", first.descriptor.reference)
        assertEquals(sha, first.descriptor.sha256)
        assertEquals(640, first.descriptor.inputWidth)
        assertEquals("Apache-2.0", first.descriptor.licence)
        assertTrue(first.file.path.contains("log-detector") && first.file.path.contains("2.1.0"), "keyed by id and version")
        val dl = t.requests[1]
        assertEquals("https://dl.example/m", dl.url)
        assertFalse("Authorization" in dl.headers, "the signed URL is fetched without credentials")
        val second = assertIs<ModelLoadResult.Loaded>(l.load())
        assertTrue(second.fromCache)
        assertEquals(3, t.requests.size, "second load asked the API only")
    }

    @Test
    fun aHashMismatchIsRejectedAndLeavesNothingInTheCache() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson(hash = "0".repeat(64))), bin())
        val l = loader(t)
        assertFailsWith<TimbereyeApiException.Integrity> { l.load() }
        assertTrue(File(dir, "cache").walkTopDown().none { it.isFile }, "no partial or unverified file is kept")
        assertEquals(null, l.cached("log-detector", "2.1.0"))
    }

    @Test
    fun aSizeMismatchIsRejected() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson(size = 4999)), bin())
        assertFailsWith<TimbereyeApiException.Integrity> { loader(t).load() }
    }

    @Test
    fun aCorruptedCacheEntryIsDownloadedAgain() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()), bin(), ScriptedTransport.json(200, modelJson()), bin())
        val l = loader(t)
        val first = assertIs<ModelLoadResult.Loaded>(l.load())
        first.file.writeBytes(ByteArray(5000))
        val again = assertIs<ModelLoadResult.Loaded>(l.load())
        assertFalse(again.fromCache)
        assertEquals(bytes.toList(), again.file.readBytes().toList())
    }

    @Test
    fun offlineFallsBackToTheNewestVerifiedCachedModel() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()), bin(), ScriptedTransport.drop(), ScriptedTransport.drop(), ScriptedTransport.drop())
        val l = loader(t)
        l.load()
        val offline = assertIs<ModelLoadResult.Loaded>(l.load())
        assertTrue(offline.fromCache)
        assertEquals("2.1.0", offline.descriptor.version)
    }

    @Test
    fun offlineWithNothingCachedIsUnavailable() {
        val t = ScriptedTransport.of(ScriptedTransport.drop(), ScriptedTransport.drop(), ScriptedTransport.drop())
        assertIs<ModelLoadResult.Unavailable>(loader(t).load())
    }

    @Test
    fun aNewVersionIsDownloadedAndOldOnesCanBePruned() {
        val t = ScriptedTransport.of(ScriptedTransport.json(200, modelJson()), bin(), ScriptedTransport.json(200, modelJson(version = "2.2.0")), bin())
        val l = loader(t)
        l.load()
        val v2 = assertIs<ModelLoadResult.Loaded>(l.load())
        assertEquals("2.2.0", v2.descriptor.version)
        assertNotNull(l.cached("log-detector", "2.1.0"))
        l.prune("log-detector", "2.2.0")
        assertEquals(null, l.cached("log-detector", "2.1.0"))
        assertNotNull(l.cached("log-detector", "2.2.0"))
    }

    @Test
    fun hostileIdsCannotEscapeTheCacheDirectory() {
        val json = modelJson().replace("\"log-detector\"", "\"../../evil\"")
        val t = ScriptedTransport.of(ScriptedTransport.json(200, json), bin())
        val r = assertIs<ModelLoadResult.Loaded>(loader(t).load())
        assertTrue(r.file.canonicalPath.startsWith(File(dir, "cache").canonicalPath))
    }
}

/** The default transport against a loopback server from the JDK (no external network). */
class HttpUrlConnectionTransportTest {
    private lateinit var server: HttpServer
    private val seen = ArrayList<Triple<String, Map<String, String>, ByteArray>>()

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/echo") { ex ->
            val body = ex.requestBody.readBytes()
            seen += Triple(ex.requestMethod, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, body)
            ex.responseHeaders.add("Request-Id", "req_7")
            ex.sendResponseHeaders(200, body.size.toLong().coerceAtLeast(0).let { if (it == 0L) -1 else it })
            ex.responseBody.write(body)
            ex.close()
        }
        server.createContext("/err") { ex ->
            val b = """{"error":{"type":"x","code":"resource_missing","message":"no","param":null,"request_id":"r","doc_url":null}}""".toByteArray()
            ex.sendResponseHeaders(404, b.size.toLong())
            ex.responseBody.write(b)
            ex.close()
        }
        server.createContext("/redirect") { ex ->
            ex.responseHeaders.add("Location", "/echo")
            ex.sendResponseHeaders(308, -1)
            ex.close()
        }
        server.start()
    }

    @AfterTest fun stop() { server.stop(0) }

    private val base get() = "http://127.0.0.1:${server.address.port}"

    @Test
    fun sendsHeadersAndBodyAndReadsStatusHeadersAndBody() {
        val r = HttpUrlConnectionTransport().execute(HttpRequest("POST", "$base/echo", mapOf("Authorization" to "Bearer t", "Idempotency-Key" to "k"), "hello".toByteArray()))
        assertEquals(200, r.status)
        assertEquals("hello", r.text)
        assertEquals("req_7", r.header("request-id"))
        assertEquals("Bearer t", seen.single().second["authorization"])
        assertEquals("k", seen.single().second["idempotency-key"])
    }

    @Test
    fun errorBodiesAreReadAndRedirectsAreNotFollowed() {
        val t = HttpUrlConnectionTransport()
        val e = t.execute(HttpRequest("GET", "$base/err"))
        assertEquals(404, e.status)
        assertTrue(e.text.contains("resource_missing"))
        val rd = t.execute(HttpRequest("PUT", "$base/redirect", mapOf("Content-Range" to "bytes */5"), ByteArray(0)))
        assertEquals(308, rd.status, "a 308 from a resumable store means resume incomplete, not redirect")
        assertTrue(seen.isEmpty())
    }

    @Test
    fun streamsDownloads() {
        val out = ByteArrayOutputStream()
        val payload = ByteArray(200_000) { it.toByte() }
        val r = HttpUrlConnectionTransport().download(HttpRequest("POST", "$base/echo", emptyMap(), payload), out)
        assertEquals(200, r.status)
        assertEquals(payload.toList(), out.toByteArray().toList())
    }

    @Test
    fun aRefusedConnectionIsAnIOException() {
        val port = server.address.port
        server.stop(0)
        assertFailsWith<IOException> { HttpUrlConnectionTransport(connectTimeoutMillis = 500).execute(HttpRequest("GET", "http://127.0.0.1:$port/echo")) }
    }
}
