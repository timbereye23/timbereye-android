// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.json.Json

/**
 * Everything the client throws on purpose, mirroring the TypeScript SDK (the TypeScript SDK).
 * [Api] carries the API error object `{ type, code, message, param, request_id, doc_url }`.
 */
public sealed class TimbereyeApiException(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** A response with a non-2xx status. */
    public open class Api(
        /** HTTP status. */
        public val status: Int,
        /** The API error `type` (`invalid_request_error`, `authentication_error`, ...), derived from the status when absent. */
        public val type: String,
        /** Stable machine-readable code; unknown codes may appear within v1, treat them as the generic case. */
        public val code: String?,
        message: String,
        public val param: String?,
        public val requestId: String?,
        public val docUrl: String?,
        /** The server's `Retry-After`, in milliseconds, when sent. */
        public val retryAfterMillis: Long?,
    ) : TimbereyeApiException(message) {
        /**
         * The error body's `details`, flattened to strings: string fields as they are, a nested object's as `<field>_<sub>`
         * (`group_id`, `group_name`), and `logs` (`item_move_not_allowed`) as one line per log, `tag<TAB>group id<TAB>group
         * name<TAB>group reference` (Swift `APIError.details`). Null when the body had none.
         */
        public var details: Map<String, String>? = null
            internal set

        override fun toString(): String = "TimbereyeApiException.Api(status=$status, code=$code, message=$message, requestId=$requestId)"
    }

    /** 400, 404, 409, 412, 413, 422 (type `invalid_request_error`). */
    public class InvalidRequest(status: Int, code: String?, message: String, param: String?, requestId: String?, docUrl: String?, retryAfterMillis: Long?) :
        Api(status, "invalid_request_error", code, message, param, requestId, docUrl, retryAfterMillis)

    /** 401. */
    public class Authentication(code: String?, message: String, param: String?, requestId: String?, docUrl: String?) :
        Api(401, "authentication_error", code, message, param, requestId, docUrl, null)

    /** 403. */
    public class Permission(code: String?, message: String, param: String?, requestId: String?, docUrl: String?) :
        Api(403, "permission_error", code, message, param, requestId, docUrl, null)

    /** 429. */
    public class RateLimit(code: String?, message: String, param: String?, requestId: String?, docUrl: String?, retryAfterMillis: Long?) :
        Api(429, "rate_limit_error", code, message, param, requestId, docUrl, retryAfterMillis)

    /** 5xx, including 501 (`not_implemented`: the server has not built the operation). */
    public class Server(status: Int, code: String?, message: String, param: String?, requestId: String?, docUrl: String?, retryAfterMillis: Long?) :
        Api(status, "api_error", code, message, param, requestId, docUrl, retryAfterMillis)

    /** No usable response: DNS, connection reset, TLS, timeout, or an unreadable body. */
    public open class Connection(message: String, cause: Throwable?) : TimbereyeApiException(message, cause)

    /** The response was 2xx but not the JSON this client expects. */
    public class BadResponse(message: String, public val status: Int, public val requestId: String?) : TimbereyeApiException(message)

    /** The host's [TokenProvider] failed or returned nothing usable (for example it is offline and has no cached token). */
    public class TokenUnavailable(message: String, cause: Throwable?) : TimbereyeApiException(message, cause)

    /** The resumable upload session is gone (404, 410, or a rejected signed URL): start a new session. */
    public class UploadSessionExpired(message: String) : TimbereyeApiException(message)

    /** The object store answered with a status the upload protocol does not expect (not an API error object). */
    public class Storage(public val status: Int, message: String) : TimbereyeApiException(message)

    /** A model or resumable-upload integrity failure detected on the client (hash or size mismatch). */
    public class Integrity(message: String) : TimbereyeApiException(message)

    /** The API said 501: the operation is not built yet. Clients treat it as "not available", never as a retry. */
    public val isNotImplemented: Boolean get() = this is Api && status == 501

    /**
     * 503 with code `model_unavailable`: `GET /models/detector` has no model file in this environment's storage.
     * Like 501, "no model available": not retried, not an error.
     */
    public val isModelUnavailable: Boolean get() = this is Api && status == 503 && code == MODEL_UNAVAILABLE

    public companion object {
        /** The error code of a 503 from `GET /models/detector` when the environment holds no model file. */
        public const val MODEL_UNAVAILABLE: String = "model_unavailable"

        /** Builds the error for a non-2xx response; [body] is the response text, which may not be JSON (a proxy's HTML page). */
        public fun fromResponse(status: Int, body: String, requestIdHeader: String?, retryAfterMillis: Long?): Api {
            var err: Map<*, *>? = null
            try {
                err = (Json.parse(body) as? Map<*, *>)?.get("error") as? Map<*, *>
            } catch (_: Json.ParseException) {
                // non-JSON error body: fall back to the status
            }
            val code = err?.get("code") as? String
            val message = err?.get("message") as? String ?: "Request failed with status $status"
            val param = err?.get("param") as? String
            val requestId = err?.get("request_id") as? String ?: requestIdHeader
            val docUrl = err?.get("doc_url") as? String
            val e = when {
                status == 401 -> Authentication(code, message, param, requestId, docUrl)
                status == 403 -> Permission(code, message, param, requestId, docUrl)
                status == 429 -> RateLimit(code, message, param, requestId, docUrl, retryAfterMillis)
                status >= 500 -> Server(status, code, message, param, requestId, docUrl, retryAfterMillis)
                else -> InvalidRequest(status, code, message, param, requestId, docUrl, retryAfterMillis)
            }
            (err?.get("details") as? Map<*, *>)?.let { e.details = flatten(it) }
            return e
        }

        /** See [Api.details]. */
        internal fun flatten(d: Map<*, *>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((k, v) in d) {
                if (k !is String) continue
                if (v is String) out[k] = v
                if (v is Map<*, *>) for ((k2, v2) in v) if (k2 is String && v2 is String) out["${k}_$k2"] = v2
            }
            (d["logs"] as? List<*>)?.let { logs ->
                out["logs"] = logs.mapNotNull { it as? Map<*, *> }.joinToString("\n") { l ->
                    val g = l["group"] as? Map<*, *>
                    listOf(l["tag"], g?.get("id"), g?.get("name"), g?.get("external_ref")).joinToString("\t") { (it as? String ?: "").replace('\t', ' ').replace('\n', ' ') }
                }
            }
            return out
        }
    }
}

/**
 * Retry policy for responses (protocol 10.1): 408, 429, 5xx except 501 and 503 `model_unavailable` (a
 * missing model file does not appear by retrying), and 409 only while a request with the same key is still
 * in flight. Never any other 4xx.
 */
public fun shouldRetryStatus(status: Int, code: String?): Boolean {
    if (status == 503 && code == TimbereyeApiException.MODEL_UNAVAILABLE) return false
    if (status == 408 || status == 429 || (status >= 500 && status != 501)) return true
    return status == 409 && code == "idempotency_request_in_progress"
}
