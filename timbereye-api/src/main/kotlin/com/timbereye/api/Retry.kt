// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

/**
 * Supplies the bearer token (a capture token, spec 3.2) to the client. Blocking: the Android layer
 * wraps whatever the host app does (a call to its own server, a cached token) behind it. The journal
 * and this library never store the token.
 */
public fun interface TokenProvider {
    /**
     * Returns a token. [forceRefresh] is true when the previous token was just rejected with 401, so
     * the host must mint a new one rather than hand back its cache. Throw any exception when no token
     * can be had now (offline, signed out); the client reports it as [TimbereyeApiException.TokenUnavailable].
     */
    public fun token(forceRefresh: Boolean): String
}

/** Blocks the calling thread; replaced in tests so no test sleeps. */
public fun interface Sleeper {
    @Throws(InterruptedException::class)
    public fun sleep(millis: Long)

    public companion object {
        public val THREAD: Sleeper = Sleeper { Thread.sleep(it) }
    }
}

/**
 * Per-call retry behaviour, equal to the TypeScript SDK defaults: 2 retries after the first attempt,
 * exponential backoff from 500 ms capped at 8 s with jitter in [0.5, 1.0] of the ceiling, and a
 * `Retry-After` honoured up to 60 s.
 */
public data class RetryPolicy(
    val maxRetries: Int = 2,
    val baseBackoffMillis: Long = 500,
    val maxBackoffMillis: Long = 8_000,
    val maxRetryAfterMillis: Long = 60_000,
) {
    public fun backoffMillis(attempt: Int, random: () -> Double): Long {
        val ceiling = minOf(maxBackoffMillis, baseBackoffMillis shl minOf(attempt, 20))
        return Math.round(ceiling * (0.5 + 0.5 * random()))
    }
}

/** `Retry-After` as milliseconds: delta-seconds (possibly fractional) or an HTTP date; null when absent or unparseable. */
public fun parseRetryAfter(value: String?, nowMillis: Long): Long? {
    val v = value?.trim() ?: return null
    if (v.isEmpty()) return null
    if (Regex("""\d+(\.\d+)?""").matches(v)) return Math.round(v.toDouble() * 1000)
    val at = parseHttpDate(v) ?: return null
    return maxOf(0L, at - nowMillis)
}

/** RFC 7231 IMF-fixdate (`Sun, 06 Nov 1994 08:49:37 GMT`), the only form servers send in practice. */
private fun parseHttpDate(v: String): Long? {
    val m = Regex("""[A-Za-z]{3}, (\d{2}) ([A-Za-z]{3}) (\d{4}) (\d{2}):(\d{2}):(\d{2}) GMT""").matchEntire(v) ?: return null
    val months = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    val mo = months.indexOf(m.groupValues[2].lowercase()) + 1
    if (mo == 0) return null
    val iso = String.format(
        java.util.Locale.ROOT, "%s-%02d-%sT%s:%s:%sZ", m.groupValues[3], mo, m.groupValues[1], m.groupValues[4], m.groupValues[5], m.groupValues[6],
    )
    return com.timbereye.json.IsoDates.parse(iso)
}
