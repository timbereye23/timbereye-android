// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.json.Json
import java.net.URLDecoder

/** Whether the field user may edit the group spec (a capture token is minted with `spec: read` or `write`; default `read`). */
public enum class SpecPermission(public val raw: String) {
    READ("read"), WRITE("write");

    public companion object {
        public fun fromRaw(raw: String?): SpecPermission = if (raw == "write") WRITE else READ
    }
}

/**
 * What pairs the Capture app with a group. A capture token is opaque to the device, so whatever the
 * integrator's server knows about it (group, spec permission, API host) travels next to it.
 */
public data class Pairing(
    val token: String,
    val groupId: String? = null,
    val spec: SpecPermission = SpecPermission.READ,
    val apiBaseUrl: String? = null,
    val expiresAtMillis: Long? = null,
) {
    /** `te_test_` tokens act on test-mode data. */
    public val isTestMode: Boolean get() = token.startsWith("te_test_")

    /** Never print the secret. */
    override fun toString(): String = "Pairing(token=${token.take(11)}..., groupId=$groupId, spec=${spec.raw}, apiBaseUrl=$apiBaseUrl)"
}

/**
 * Parses what the user scans or pastes:
 *  - a bare capture token `te_live_ct_<keyid>_<secret>` / `te_test_ct_...`;
 *  - the canonical link `timbereye-capture://pair?token=...&group_id=grp_...&base_url=<url-encoded>&spec=read|write`
 *    (README, "Pairing link"), which both Capture apps read;
 *  - a JSON payload with the same keys, `{"token": "...", "group_id": "grp_...", "base_url": "https://...",
 *    "spec": "write"}`, optionally with `"timbereye_pairing": 1` and `"expires_at": "<ISO 8601>"`.
 *
 * Also accepted, so older codes keep working: the iPhone app's `group` for `group_id`, and Android's earlier
 * `api_base_url` for `base_url` (when both are present, `base_url` wins).
 */
public object PairingParser {
    private val TOKEN = Regex("^te_(live|test)_ct_[A-Za-z0-9]+_[A-Za-z0-9_-]+$")

    public sealed class Result {
        public data class Ok(val pairing: Pairing) : Result()

        public data class Invalid(val reason: String) : Result()
    }

    public fun isCaptureToken(s: String): Boolean = TOKEN.matches(s)

    public fun parse(input: String): Result {
        val text = input.trim()
        if (text.isEmpty()) return Result.Invalid("empty")
        if (isCaptureToken(text)) return Result.Ok(Pairing(text))
        if (text.startsWith("{")) return parseJson(text)
        if (text.startsWith("timbereye-capture://")) return parseLink(text)
        return Result.Invalid("not a capture token or pairing payload")
    }

    private fun parseJson(text: String): Result {
        val root = try {
            Json.parse(text) as? Map<*, *>
        } catch (e: Json.ParseException) {
            null
        } ?: return Result.Invalid("malformed JSON")
        val version = root["timbereye_pairing"]
        if (version != null && version != 1L && version != 1.0) return Result.Invalid("unsupported pairing version")
        return build(
            root["token"] as? String, (root["group_id"] ?: root["group"]) as? String, root["spec"] as? String,
            (root["base_url"] ?: root["api_base_url"]) as? String,
            (root["expires_at"] as? String)?.let { com.timbereye.json.IsoDates.parse(it) },
        )
    }

    private fun parseLink(text: String): Result {
        val q = text.substringAfter('?', "")
        if (!text.substringAfter("://").startsWith("pair")) return Result.Invalid("unknown link")
        val params = q.split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        return build(params["token"], params["group_id"] ?: params["group"], params["spec"], params["base_url"] ?: params["api_base_url"], null)
    }

    private fun build(token: String?, rawGroup: String?, spec: String?, rawApi: String?, expires: Long?): Result {
        val group = rawGroup?.takeIf { it.isNotEmpty() }
        val api = rawApi?.takeIf { it.isNotEmpty() }
        if (token == null || !isCaptureToken(token)) return Result.Invalid("missing or malformed capture token")
        if (group != null && !group.startsWith("grp_")) return Result.Invalid("malformed group id")
        if (api != null && !(api.startsWith("https://") || api.startsWith("http://"))) return Result.Invalid("malformed API base URL")
        return Result.Ok(Pairing(token, group, SpecPermission.fromRaw(spec), api?.trimEnd('/'), expires))
    }
}
