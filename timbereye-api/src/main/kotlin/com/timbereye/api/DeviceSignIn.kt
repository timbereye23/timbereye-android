// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

import com.timbereye.json.IsoDates
import com.timbereye.json.Json
import java.io.IOException

// A worker signing in to the app with an emailed code (the Swift SDK, "Worker sign-in"), and the reads a
// phone credential makes about itself: the open groups waiting to be scanned, what it may do (`GET /account`,
// `key`) and the final values of its own scans' logs (`GET /scans/{id}/items`). The sign-in calls carry no
// credential; everything after them carries the device sign-in (`te_<mode>_ds_…`) exactly like a publishable key.

/** `DeviceSignInOrganisation`. */
public data class SignInOrganisation(val id: String, val name: String)

/** `device_sign_in`: a phone signed in as one person, for one organisation, in one mode. */
public data class DeviceSignInObject(
    val id: String,
    val livemode: Boolean,
    val email: String,
    val organisation: SignInOrganisation,
    val deviceLabel: String?,
    /** `te_live_ds_…` / `te_test_ds_…`, only in the answer that signs the phone in. Never logged. */
    val secret: String?,
) {
    override fun toString(): String = "DeviceSignInObject(id=$id, livemode=$livemode, organisation=${organisation.id})"
}

/** `device_sign_in_choice`: the person may scan for several organisations. */
public data class DeviceSignInChoiceObject(
    val email: String,
    val organisations: List<SignInOrganisation>,
    val choiceToken: String,
    val expiresAtMillis: Long?,
) {
    override fun toString(): String = "DeviceSignInChoiceObject(organisations=${organisations.map { it.id }})"
}

/**
 * `device_sign_in_no_organisation`: the address belongs to no organisation (only when the app offered to start one). The
 * invitations waiting for it win; otherwise [newOrganisationToken] starts one with `POST /device_sign_in/organisation`.
 */
public data class DeviceSignInNoOrganisationObject(
    val email: String,
    val invitations: List<Invitation>,
    /** `invitation_pending`, `signup_closed`, or null when an organisation may be started. */
    val refusal: String?,
    /** Good for 30 minutes, for this installation; null when [refusal] is set. */
    val newOrganisationToken: String?,
) {
    /** An organisation that invited the address; `role` is `owner`, `developer`, `editor` or `viewer`. */
    public data class Invitation(val organisation: SignInOrganisation, val role: String)

    override fun toString(): String = "DeviceSignInNoOrganisationObject(invitations=${invitations.map { it.organisation.id }}, refusal=$refusal)"
}

/** What `POST /device_sign_in/verify` (and `/link`, `/organisation`) answers. */
public sealed class DeviceSignInVerifyResult {
    public data class SignedIn(val signIn: DeviceSignInObject) : DeviceSignInVerifyResult()

    public data class Choose(val choice: DeviceSignInChoiceObject) : DeviceSignInVerifyResult()

    /** Only when the app sent `offer_new_organisation`. */
    public data class NoOrganisation(val none: DeviceSignInNoOrganisationObject) : DeviceSignInVerifyResult()
}

/** `capture_group_summary`: a group as the worker's list shows it, never its figures. */
public data class CaptureGroupSummary(
    val id: String,
    val kind: String?,
    val externalRef: String?,
    val name: String?,
    val defaults: GroupDefaults?,
    val itemCount: Int,
    val createdAtMillis: Long?,
    val updatedAtMillis: Long?,
    /** `volume.m3` (JAS) as the server has it; null from an older server. */
    val volumeM3: Double? = null,
    /** What the Timbereye apps scan into the group (`sawlog`, `lumber`, `panel`); null when nobody chose. */
    val holds: String? = null,
)

public data class CaptureGroupSummaryList(val data: List<CaptureGroupSummary>, val hasMore: Boolean, val nextCursor: String?)

/** `KeyRights` from `GET /account`: what the calling phone credential may do. */
public data class KeyRightsObject(
    /** `publishable`, `capture` or `device`. */
    val kind: String,
    /** `write`: may change a group's spec. `read`: show it only. */
    val spec: String,
    /** `any`: every group of the organisation; `opened_only`: only groups this installation opened. */
    val groupAccess: String? = null,
    /** What is left of today's caps (`scans_per_day`, `items_per_day`, ...); null for a capture token. */
    val remainingToday: Map<String, Int>? = null,
    val resetsAtMillis: Long? = null,
    /** `GET /account`, its `lumber`: whether phones may tally lumber bundles and panel units. Null from an older server (logs only). */
    val lumber: AccountLumberObject? = null,
)

/** `GET /account` `lumber`: the organisation's lumber and panels setting, as a phone reads it. */
public data class AccountLumberObject(
    val enabled: Boolean,
    /** Which of `lumber` and `panel` phones may tally; null (an older server) means both, as [enabled] gates both. */
    val products: List<String>? = null,
    val photosRequired: Boolean? = null,
) {
    /** Whether phones may tally this product (`lumber` or `panel`). */
    public fun allows(product: String): Boolean = enabled && (products?.contains(product) ?: true)
}

/** `GET /groups/{id}/packing_list`, read by a phone: the group's bundles and units, one row each, as the server tallied them. */
public data class PackingListResponse(
    val groupId: String,
    /** Every bundle and unit under the group: the ones directly in it ([PackingListRow.inGroup] null) and those in a group inside it. */
    val rows: List<PackingListRow>,
    /** The groups inside it that hold rows (a shipment's containers); empty from an older server or when there are none. */
    val groups: List<PackingListGroup> = emptyList(),
)

/** A group inside the one whose packing list is read: its kind, name and reference. */
public data class PackingListGroup(val groupId: String, val kind: String?, val name: String?, val externalRef: String?)

/** One bundle (`product: lumber`) or panel unit (`product: panel`) of a packing list: its own group, its figures as reported. */
public data class PackingListRow(
    val groupId: String,
    /** `lumber` or `panel`; null from an older server (then [m2] or [panelType] tells a unit). */
    val product: String?,
    val externalRef: String?,
    val number: String?,
    val pieces: Int?,
    val boardFeet: Double?,
    val m3: Double?,
    val m2: Double?,
    val panelType: String?,
    val revision: Int?,
    /** null for a bundle or unit directly in the group (and from an older server); else the group inside it that holds this row. */
    val inGroup: PackingListGroup? = null,
) {
    /** A panel unit, not a lumber bundle. */
    public val isPanel: Boolean get() = if (product != null) product == "panel" else (m2 != null || panelType != null)
}

/** `ScanItemStatus`: one log as one of this phone's scans measured it, with `final` once refined. */
public data class ScanItemStatus(
    val itemId: String,
    /** The `client_id` this scan sent; null when the log existed already. */
    val clientId: String?,
    val status: String?,
    val measurement: Measurement?,
    /** The values will not change from this scan (refinement succeeded, or failed so the estimate stands). */
    val final: Boolean,
    /** The log detector's score, 0 to 1, for the measured box (`detection_confidence`); null from an older server. */
    val detectionConfidence: Double? = null,
    /** The log's photo (`photo_ref`); null from an older server or when none. */
    val photoRef: PhotoRef? = null,
) {
    /** `photo_ref`: the server image id and the log's box in it (normalised, origin top left). */
    public data class PhotoRef(val imageId: String, val x: Double, val y: Double, val width: Double, val height: Double)

    public data class Measurement(
        /** `device_estimate` or `server_refined`. */
        val stage: String,
        val diameterShortM: Double,
        val diameterLongM: Double,
        val effectiveShortM: Double,
        val effectiveLongM: Double,
        /** The log's outline, `[x, y]` points normalised to the log's photo (what this phone uploaded); null from an older server or when none was stored. */
        val perimeter: List<List<Double>>? = null,
        /** The two diameter segments `[[x1, y1], [x2, y2]]`, same space; null when none. */
        val diameterLines: List<List<List<Double>>>? = null,
    )
}

public data class ScanItemStatusList(val data: List<ScanItemStatus>, val hasMore: Boolean)

/**
 * The calls that sign a worker in: `POST /device_sign_in/code`, `/verify`, `/choose`, `/link`. They carry no
 * `Authorization`; bodies are JSON with sorted keys. No retries: the worker is looking at the screen and taps
 * again. A non-2xx answer is a [TimbereyeApiException.Api]; no response a [TimbereyeApiException.Connection].
 */
public class DeviceSignInClient(
    private val transport: HttpTransport,
    baseUrl: String,
    private val userAgent: String = "timbereye-kotlin",
) {
    private val base = baseUrl.trimEnd('/')

    /** `{email}`. The answer is the same whether or not anyone added the address. */
    public fun requestCode(email: String) {
        post("/device_sign_in/code", mapOf("email" to email))
    }

    /**
     * `{email, code, installation_id, device_label?, organisation_id?, offer_new_organisation?}`. [offerNewOrganisation]: the
     * app can start an organisation, so an address with none answers [DeviceSignInVerifyResult.NoOrganisation] instead of
     * 403 `not_a_member`.
     */
    public fun verify(
        email: String,
        code: String,
        installationId: String,
        deviceLabel: String?,
        organisationId: String?,
        offerNewOrganisation: Boolean = false,
    ): DeviceSignInVerifyResult =
        result(
            post(
                "/device_sign_in/verify",
                mapOf(
                    "email" to email, "code" to code, "installation_id" to installationId, "device_label" to deviceLabel?.take(100),
                    "organisation_id" to organisationId, "offer_new_organisation" to (if (offerNewOrganisation) true else null),
                ),
            ),
        )

    /** `{access_token, refresh_token?, installation_id, device_label?, organisation_id?}`: the link in the sign-in email, tapped on this phone. Answers like [verify]. */
    public fun link(
        accessToken: String,
        refreshToken: String?,
        installationId: String,
        deviceLabel: String?,
        organisationId: String?,
        offerNewOrganisation: Boolean = false,
    ): DeviceSignInVerifyResult =
        result(
            post(
                "/device_sign_in/link",
                mapOf(
                    "access_token" to accessToken, "refresh_token" to refreshToken, "installation_id" to installationId,
                    "device_label" to deviceLabel?.take(100), "organisation_id" to organisationId,
                    "offer_new_organisation" to (if (offerNewOrganisation) true else null),
                ),
            ),
        )

    /**
     * `{new_organisation_token, name, organisation_name, installation_id, device_label?}`: starts an organisation in test
     * mode with the person as its owner and signs the phone in to it. If the address was added to an organisation since,
     * answers like [verify].
     */
    public fun createOrganisation(token: String, name: String, organisationName: String, installationId: String, deviceLabel: String?): DeviceSignInVerifyResult =
        result(
            post(
                "/device_sign_in/organisation",
                mapOf(
                    "new_organisation_token" to token, "name" to name.take(120), "organisation_name" to organisationName.take(80),
                    "installation_id" to installationId, "device_label" to deviceLabel?.take(100),
                ),
            ),
        )

    /** `{choice_token, organisation_id, installation_id, device_label?}`. */
    public fun choose(choiceToken: String, organisationId: String, installationId: String, deviceLabel: String?): DeviceSignInObject =
        signIn(post("/device_sign_in/choose", mapOf("choice_token" to choiceToken, "organisation_id" to organisationId, "installation_id" to installationId, "device_label" to deviceLabel?.take(100))))

    private fun result(m: Map<String, Any?>): DeviceSignInVerifyResult = when (m["object"]) {
        "device_sign_in_choice" -> DeviceSignInVerifyResult.Choose(choice(m))
        "device_sign_in_no_organisation" -> DeviceSignInVerifyResult.NoOrganisation(noOrganisation(m))
        else -> DeviceSignInVerifyResult.SignedIn(signIn(m))
    }

    private fun post(path: String, body: Map<String, Any?>): Map<String, Any?> {
        val headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json", "User-Agent" to userAgent)
        val res = try {
            transport.execute(HttpRequest("POST", base + path, headers, Json.writeCompact(body).toByteArray(Charsets.UTF_8)))
        } catch (e: IOException) {
            throw TimbereyeApiException.Connection("Could not reach the Timbereye API: ${e.message}", e)
        }
        if (!res.isSuccess) throw TimbereyeApiException.fromResponse(res.status, res.text, res.header("Request-Id"), null)
        @Suppress("UNCHECKED_CAST")
        return try {
            Json.parse(res.text) as? Map<String, Any?>
        } catch (e: Json.ParseException) {
            null
        } ?: throw TimbereyeApiException.BadResponse("POST $path: response was not a JSON object", res.status, res.header("Request-Id"))
    }

    public companion object {
        private fun org(v: Any?): SignInOrganisation {
            val m = v as? Map<*, *> ?: throw IllegalStateException("missing organisation")
            return SignInOrganisation(m["id"] as? String ?: error("missing organisation.id"), m["name"] as? String ?: "")
        }

        internal fun signIn(m: Map<String, Any?>): DeviceSignInObject = try {
            DeviceSignInObject(
                m["id"] as? String ?: error("missing id"), m["livemode"] as? Boolean ?: false, m["email"] as? String ?: "",
                org(m["organisation"]), m["device_label"] as? String, m["secret"] as? String,
            )
        } catch (e: IllegalStateException) {
            throw TimbereyeApiException.BadResponse("device_sign_in: ${e.message}", 200, null)
        }

        internal fun choice(m: Map<String, Any?>): DeviceSignInChoiceObject = try {
            DeviceSignInChoiceObject(
                m["email"] as? String ?: "", (m["organisations"] as? List<*> ?: error("missing organisations")).map(::org),
                m["choice_token"] as? String ?: error("missing choice_token"), (m["expires_at"] as? String)?.let(IsoDates::parse),
            )
        } catch (e: IllegalStateException) {
            throw TimbereyeApiException.BadResponse("device_sign_in_choice: ${e.message}", 200, null)
        }

        internal fun noOrganisation(m: Map<String, Any?>): DeviceSignInNoOrganisationObject = try {
            DeviceSignInNoOrganisationObject(
                m["email"] as? String ?: "",
                (m["invitations"] as? List<*> ?: emptyList<Any?>()).map {
                    val i = it as? Map<*, *> ?: error("bad invitation")
                    DeviceSignInNoOrganisationObject.Invitation(org(i["organisation"]), i["role"] as? String ?: "")
                },
                m["refusal"] as? String,
                (m["new_organisation"] as? Map<*, *>)?.get("token") as? String,
            )
        } catch (e: IllegalStateException) {
            throw TimbereyeApiException.BadResponse("device_sign_in_no_organisation: ${e.message}", 200, null)
        }
    }
}
