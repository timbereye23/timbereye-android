// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.api

// The group operations a device calls: look up a reference, open by reference, read, change the spec. With a
// publishable key (and a capture token) each answers the slim `capture_group` object
// `{id, object: "capture_group", livemode, kind, external_ref, name, defaults, version}`.

/** `GroupDefaults` as the device reads it: the group spec for new logs. */
public data class GroupDefaults(
    val species: String?,
    val lengthM: Double?,
    val grade: String?,
    /** The nominal diameter class in metres: what a counted tag the server does not know yet is given. */
    val diameterClassM: Double? = null,
)

/** `CaptureGroup`: what the capture screen needs and nothing else. A full `group` decodes into it too. */
public data class CaptureGroupResponse(
    val id: String,
    val kind: String?,
    val externalRef: String?,
    val name: String?,
    val defaults: GroupDefaults?,
    val version: Int?,
    /** The group's weighbridge ticket (`weight`), null when none or when an older server does not send it. */
    val weight: GroupWeightResponse? = null,
    /** What the Timbereye apps scan into the group (`sawlog`, `lumber`, `panel`); null when nobody chose. */
    val holds: String? = null,
    /**
     * The tract the group (a load) is tied to, by name: only for the app signed in as a worker, never a publishable key.
     * Null when it is not tied to a tract, or the caller may not see it (the Timbereye origin specification).
     */
    val origin: CaptureGroupOrigin? = null,
)

/** `capture_group.origin`: the tract, and whether a person chose it (`assigned`) or a scan's location set it (`location`). */
public data class CaptureGroupOrigin(val placeId: String, val name: String?, val source: String)

/**
 * `GET /origin_choices` (the app signed in as a worker): the organisation's tracts by name, and the one the phone's
 * location lies inside, which the app pre-selects when a load is tied to a tract.
 */
public data class OriginChoices(val suggestedPlaceId: String?, val match: String, val data: List<Tract>) {
    public data class Tract(val id: String, val name: String, val externalRef: String?, val hasBoundary: Boolean)
}

/** `PATCH /groups/{id}` with `origin_place_id` only: ties a load to a tract (the app signed in as a worker). */
public data class GroupOriginUpdate(val originPlaceId: String) {
    public fun toTree(): Map<String, Any?> = mapOf("origin_place_id" to originPlaceId)
}

/** The newest group with a kind and reference, as `GET /groups/lookup` answers it. */
public data class LookupGroup(
    val id: String,
    val kind: String?,
    val name: String?,
    val externalRef: String?,
    /** The group's active logs. */
    val pieces: Int,
    /** When its newest scan was made; null before the first scan. */
    val lastScannedAtMillis: Long?,
    val createdAtMillis: Long?,
)

/**
 * `GroupLookup`: the newest group with [kind] and [externalRef] (matched trimmed and ignoring case), or null, and
 * the server's [suggestion]: `continue` when that group was last active (its last scan, else its creation) within
 * 12 hours, else `new` (always `new` when there is no group).
 */
public data class GroupLookup(val kind: String, val externalRef: String, val group: LookupGroup?, val suggestion: String)

/** Who did something (`captured_by`, `removed_by`, `entered_by`): `type` is `user`, `key`, `system` (or a newer value), `id` and the app installation of a phone. */
public data class ActorRef(val type: String?, val id: String?, val installationId: String?)

/**
 * `GroupWeight`: a weighbridge ticket. Kilograms are the server's; [entered] is as written on the ticket. Every field
 * but [netKg] may be null (and an older server sends neither [ticketImageId], [enteredBy] nor [enteredAtMillis]).
 */
public data class GroupWeightResponse(
    val grossKg: Double?,
    val tareKg: Double?,
    val netKg: Double?,
    val entered: Entered?,
    val ticketRef: String?,
    val weighedAtMillis: Long?,
    /** A group image of this group (kind `weigh_ticket`), or null. */
    val ticketImageId: String?,
    val enteredBy: ActorRef?,
    val enteredAtMillis: Long?,
) {
    /** The values as entered, in one [unit]; `net` is null when it was derived as gross less tare. */
    public data class Entered(val gross: Double?, val tare: Double?, val net: Double?, val unit: String?)
}

/** `GroupDefaultsInput` for the fields a device sets: `{species?, length?: {value_m}, grade?}`; null fields are omitted (unchanged). */
public data class GroupDefaultsInput(
    val species: String? = null,
    val lengthM: Double? = null,
    val grade: String? = null,
    /** The nominal diameter class in metres (`diameter_class_m`). */
    val diameterClassM: Double? = null,
) {
    public val isEmpty: Boolean get() = species == null && lengthM == null && grade == null && diameterClassM == null

    public fun toTree(): Map<String, Any?> =
        mapOf("species" to species, "length" to lengthM?.let { mapOf("value_m" to it) }, "grade" to grade, "diameter_class_m" to diameterClassM)
}

/**
 * `GroupOpen`: a group for `kind` and `external_ref`, with `name` and `defaults` when it is created. [existing] says
 * which: `continue` (the newest group with this reference; created when there is none), `new` (always a new
 * group), or `auto` (the server's default: `continue` when the newest group was last active within 12 hours of
 * [startedAtMillis], else `new`). Null fields are omitted.
 */
public data class OpenGroupRequest(
    val kind: String,
    val externalRef: String,
    val name: String? = null,
    val defaults: GroupDefaultsInput? = null,
    val existing: String? = null,
    val startedAtMillis: Long? = null,
    /** What the app scans into the group (`sawlog`, `lumber`, `panel`): set on a group this creates, or on one without it. */
    val holds: String? = null,
    /** The tract a new group (a load) is tied to (`origin_place_id`): applied only when the call creates the group. */
    val originPlaceId: String? = null,
) {
    public fun toTree(): Map<String, Any?> = mapOf(
        "kind" to kind, "external_ref" to externalRef, "name" to name,
        "defaults" to defaults?.takeIf { !it.isEmpty }?.toTree(),
        "existing" to existing, "started_at" to startedAtMillis?.let(com.timbereye.json.IsoDates::format),
        "holds" to holds, "origin_place_id" to originPlaceId,
    )
}

/** `PATCH /groups/{id}` with `holds` only: what the app scans into the group (a phone needs no `spec: write` for it). */
public data class GroupHoldsUpdate(val holds: String) {
    public fun toTree(): Map<String, Any?> = mapOf("holds" to holds)
}

/** `GroupUpdate` restricted to what a publishable key may send: `defaults` and `apply_to_existing` (`none`: new logs only). */
public data class GroupDefaultsUpdate(val defaults: GroupDefaultsInput, val applyToExisting: String = "none") {
    public fun toTree(): Map<String, Any?> = mapOf("defaults" to defaults.toTree(), "apply_to_existing" to applyToExisting)
}
