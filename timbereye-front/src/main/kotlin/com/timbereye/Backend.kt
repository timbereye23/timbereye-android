// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.api.CaptureGroupResponse
import com.timbereye.api.GroupDefaultsInput
import com.timbereye.api.GroupDefaultsUpdate
import com.timbereye.api.GroupLookup
import com.timbereye.api.HttpRequest
import com.timbereye.api.HttpResponse
import com.timbereye.api.HttpTransport
import com.timbereye.api.OpenGroupRequest
import com.timbereye.api.OriginChoices
import com.timbereye.api.TimbereyeApi
import com.timbereye.api.TimbereyeApiException
import com.timbereye.capture.LocationFix
import com.timbereye.json.Json
import com.timbereye.sync.SyncKeys
import java.io.File
import java.io.OutputStream
import java.util.UUID

// The front door's own network touchpoints: the credential, and the group calls (look up a reference, open by
// reference, read, change the spec). Everything else (scans, items, images, submit, polling, the detector download)
// is the existing sync engine and API client.

/** What the front needs of a group from the server. */
internal data class ServerGroup(
    val id: String,
    val kind: String? = null,
    val reference: String? = null,
    val name: String? = null,
    val spec: LogSpec = LogSpec(),
    /** The group's weighbridge ticket, when the server sent one. */
    val weight: com.timbereye.api.GroupWeightResponse? = null,
    /** What the apps scan into the group (`capture_group.holds`). */
    val product: GroupProduct? = null,
    /** The spec's nominal diameter class in metres (`defaults.diameter_class_m`): what a counted tag the server does not know yet is given. */
    val diameterClassM: Double? = null,
    /** The tract the group is tied to (`capture_group.origin`), for the app signed in as a worker. */
    val origin: Tract? = null,
) {
    constructor(g: CaptureGroupResponse) : this(
        g.id, g.kind, g.externalRef, g.name, LogSpec(g.defaults?.lengthM, g.defaults?.species, g.defaults?.grade), g.weight, GroupProduct.fromApi(g.holds),
        g.defaults?.diameterClassM,
        g.origin?.let { Tract(it.placeId, it.name ?: it.placeId, fromLocation = it.source == "location") },
    )
}

/** The seam. [LiveBackend] is the implementation; tests use a fake server under it. Blocking: call off the main thread. */
internal interface CaptureBackend {
    /** `POST /groups/open` with `Idempotency-Key` `<localId>:open[:e<epoch>]`; [existing] and [startedAt] omitted when null. */
    fun openGroup(
        localId: String, epoch: Int, kind: String, externalRef: String, name: String?, defaults: LogSpec, existing: String?, startedAt: Long?,
        holds: String? = null, originPlaceId: String? = null,
    ): ServerGroup

    /** `GET /groups/lookup`. */
    fun lookup(kind: String, externalRef: String): GroupLookup

    fun group(groupId: String): ServerGroup

    /** New logs only (`apply_to_existing: none`). */
    fun updateGroupSpec(groupId: String, spec: LogSpec)

    /** `PATCH /groups/{id}` `holds`: what the app scans into the group. */
    fun updateGroupHolds(groupId: String, holds: String)

    /**
     * The group's nominal diameter class, with the species and length the phone has (`apply_to_existing: none`): what the
     * server needs to make logs of counted tags it does not know (422 `assignment_required` otherwise).
     */
    fun updateGroupDiameterClass(groupId: String, spec: LogSpec, diameterClassM: Double)

    /** `PATCH /groups/{id}` `origin_place_id`: ties a load to a tract (the app signed in as a worker). */
    fun updateGroupOrigin(groupId: String, placeId: String): ServerGroup =
        throw TimbereyeApiException.TokenUnavailable("This backend cannot tie a group to a tract", null)

    /** `GET /origin_choices`: the tracts, and the one the fix lies inside. */
    fun originChoices(fix: LocationFix?): OriginChoices = throw TimbereyeApiException.TokenUnavailable("This backend has no tracts", null)
}

/** How the app authenticates. */
internal sealed class Credentials {
    /** `te_test_pk_...` / `te_live_pk_...`, safe to ship in an app, sent as it is on every request. */
    data class PublishableKey(val key: String) : Credentials()

    /** The app's own server mints capture tokens (`POST /capture_tokens` with a secret key). */
    class TokenProvider(val provide: suspend () -> String) : Credentials()

    companion object {
        /** Refuses what must never be in an app, and what is not a key at all, before any request. */
        fun validate(publishableKey: String): TimbereyeProblem? {
            val k = publishableKey.trim()
            if (listOf("te_live_sk_", "te_test_sk_", "te_live_rk_", "te_test_rk_").any { k.startsWith(it) }) {
                return TimbereyeProblem.InvalidKey(
                    "That is a secret or restricted key. It gives full access to the account and must never ship in an app. Use the publishable key (te_test_pk_… or te_live_pk_…).",
                )
            }
            if (!(k.startsWith("te_test_pk_") || k.startsWith("te_live_pk_")) || k.length <= 16 || k.contains(' ')) {
                return TimbereyeProblem.InvalidKey("Expected a publishable key, te_test_pk_… or te_live_pk_…, from the developer console.")
            }
            return null
        }

        /** The key id (`te_test_pk_<keyid>_<secret>`), which scopes the remembered key rights. */
        fun keyId(publishableKey: String): String = publishableKey.split('_').getOrNull(3) ?: publishableKey
    }
}

/** The group requests over [TimbereyeApi] (whose options carry the publishable-key headers). */
internal class LiveBackend(private val api: TimbereyeApi) : CaptureBackend {
    override fun openGroup(
        localId: String, epoch: Int, kind: String, externalRef: String, name: String?, defaults: LogSpec, existing: String?, startedAt: Long?,
        holds: String?, originPlaceId: String?,
    ): ServerGroup =
        ServerGroup(api.openGroup(OpenGroupRequest(kind, externalRef, name, defaults.input(), existing, startedAt, holds, originPlaceId), SyncKeys.openGroup(localId, epoch)))

    override fun updateGroupOrigin(groupId: String, placeId: String): ServerGroup =
        ServerGroup(api.updateCaptureGroupOrigin(groupId, com.timbereye.api.GroupOriginUpdate(placeId), "$groupId:origin:$placeId"))

    override fun originChoices(fix: LocationFix?): OriginChoices = api.originChoices(fix?.lat, fix?.lon, fix?.accuracyM)

    override fun lookup(kind: String, externalRef: String): GroupLookup = api.lookupGroup(kind, externalRef)

    override fun group(groupId: String): ServerGroup = ServerGroup(api.getCaptureGroup(groupId))

    override fun updateGroupSpec(groupId: String, spec: LogSpec) {
        api.updateCaptureGroupDefaults(groupId, GroupDefaultsUpdate(spec.input(), "none"), "$groupId:spec:${UUID.randomUUID().toString().lowercase()}")
    }

    override fun updateGroupHolds(groupId: String, holds: String) {
        api.updateCaptureGroupHolds(groupId, com.timbereye.api.GroupHoldsUpdate(holds), "$groupId:holds:${UUID.randomUUID().toString().lowercase()}")
    }

    override fun updateGroupDiameterClass(groupId: String, spec: LogSpec, diameterClassM: Double) {
        api.updateCaptureGroupDefaults(
            groupId, GroupDefaultsUpdate(GroupDefaultsInput(spec.species, spec.lengthM, spec.grade, diameterClassM), "none"),
            "$groupId:class:${UUID.randomUUID().toString().lowercase()}",
        )
    }

    private fun LogSpec.input() = GroupDefaultsInput(species, lengthM, grade)
}

/**
 * `Timbereye-Installation-Id`: a lowercase UUID created once per install and kept in [directory]
 * (`noBackupFilesDir/timbereye` on Android, so a restored phone is a new installation). Sent only as that
 * header to the Timbereye API; never shown or logged.
 */
@InternalTimbereyeApi
public object InstallationId {
    private val FORMAT = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    @Synchronized
    public fun load(directory: File): String {
        val file = File(directory, "installation-id")
        runCatching { file.readText().trim() }.getOrNull()?.takeIf { FORMAT.matches(it) }?.let { return it }
        val id = UUID.randomUUID().toString().lowercase()
        directory.mkdirs()
        val temp = File(directory, "installation-id.tmp-${UUID.randomUUID()}")
        runCatching {
            temp.writeText(id)
            if (!temp.renameTo(file)) temp.delete()
        }
        return id
    }
}

/** One API answer, as the engine needs it. */
internal data class ServerAnswer(val status: Int, val code: String?) {
    /** The account-level problems a worker and a developer must see. */
    val problem: TimbereyeProblem?
        get() = when {
            status == 401 -> TimbereyeProblem.CredentialsRejected(code ?: "authentication")
            status == 403 && code == "live_mode_not_enabled" -> TimbereyeProblem.LiveModeNotEnabled
            status == 403 && code == "app_not_allowed" -> TimbereyeProblem.AppNotAllowed
            status == 400 && code == "installation_id_required" -> TimbereyeProblem.CredentialsRejected("installation_id_required")
            status == 429 && code == "daily_cap_reached" -> TimbereyeProblem.DailyLimitReached
            else -> null
        }
}

/**
 * Reports every answer of the Timbereye API (requests under [apiBaseUrl]) to the engine, then passes it on
 * unchanged. Uploads to session URIs share the transport but are not reported.
 */
@InternalTimbereyeApi
public class ObservingTransport(
    private val base: HttpTransport,
    apiBaseUrl: String,
    private val report: (status: Int, errorCode: String?) -> Unit,
) : HttpTransport {
    private val prefix = apiBaseUrl.trimEnd('/') + "/"

    override fun execute(request: HttpRequest): HttpResponse {
        val r = base.execute(request)
        if (request.url.startsWith(prefix)) report(r.status, if (r.status >= 400) errorCode(r) else null)
        return r
    }

    override fun download(request: HttpRequest, sink: OutputStream): HttpResponse = base.download(request, sink)

    internal companion object {
        fun errorCode(r: HttpResponse): String? = runCatching { ((Json.parse(r.text) as? Map<*, *>)?.get("error") as? Map<*, *>)?.get("code") as? String }.getOrNull()
    }
}
