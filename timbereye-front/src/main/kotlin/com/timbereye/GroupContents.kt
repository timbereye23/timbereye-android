// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.api.TimbereyeApiException

// What a group holds besides its logs, read from the server for display (the Swift SDK, "A group"): any group can
// hold lumber bundles and panel units (each a child group, `parent_id`), tallied on an iPhone, another phone or in the
// office. Android does not tally them yet; it shows them, read only, with their figures as the server reports them
// (`GET /groups/{id}/packing_list`) and their photos (`GET /groups/{bundle}/images`), so a mixed group is never shown as
// logs alone. Display only: nothing here is written to the journal or sent.

/** What a group can hold. */
public enum class GroupProduct(public val raw: String, public val api: String) {
    Logs("logs", "sawlog"),
    Lumber("lumber", "lumber"),
    Panels("panels", "panel");

    public companion object {
        /** The API's name (`holds`, `product`: `sawlog`, `lumber`, `panel`), or null. */
        public fun fromApi(value: String?): GroupProduct? = entries.firstOrNull { it.api == value }

        /** Logs always, then what `GET /account` `lumber` allows (`lumber`, `panel`), in that order. */
        public fun of(accountProducts: List<String>?): List<GroupProduct> =
            listOf(Logs) + listOfNotNull(Lumber.takeIf { accountProducts?.contains("lumber") == true }, Panels.takeIf { accountProducts?.contains("panel") == true })
    }
}

/** A bundle or panel unit of a group, as the server has it. */
public data class ServerPiece(
    /** The bundle's (unit's) own group, `grp_…`. */
    val groupId: String,
    val product: GroupProduct,
    /** "B-02", "U-07"; else its reference. */
    val number: String?,
    val reference: String?,
    /** Boards in a bundle, sheets in a unit. */
    val pieces: Int?,
    val boardFeet: Double?,
    val m3: Double?,
    val m2: Double?,
    val panelType: String?,
    /** The tally's revision (1 for the first submit); null or 0 when none is submitted yet. */
    val revision: Int?,
    /** Its photos, oldest first (a photo is optional: it may have none). */
    val photos: List<GroupPhoto>,
    /** null for a row directly in the group; else the group inside it that holds this row (a shipment's container). */
    val inGroup: ServerGroupRef? = null,
) {
    /** The number, else the reference, else a dash. */
    val title: String get() = number ?: reference ?: "—"
}

/** A group inside the one read: its kind, name and reference. */
public data class ServerGroupRef(val groupId: String, val kind: String?, val name: String?, val externalRef: String?)

/**
 * A group's bundles and units as the server last answered, newest read first. [pieces] are only the ones directly in the
 * group (what its screen and its list row show); [inner] are those in the groups inside it, which only the packing list shows.
 */
public data class GroupContents(val groupId: String, val pieces: List<ServerPiece>, val readAtMillis: Long, val inner: List<ServerPiece> = emptyList()) {
    /** Every row of the packing list: the direct ones first, then each inner group's. */
    val allPieces: List<ServerPiece> get() = pieces + inner

    val bundles: List<ServerPiece> get() = pieces.filter { it.product == GroupProduct.Lumber }
    val units: List<ServerPiece> get() = pieces.filter { it.product == GroupProduct.Panels }
}

/** The contents last read per group id (memory only: read again when a group's screen appears). */
internal class GroupContentsCache {
    private val byGroup = HashMap<String, GroupContents>()

    @Synchronized
    fun get(groupId: String): GroupContents? = byGroup[groupId]

    @Synchronized
    fun put(c: GroupContents) {
        byGroup[c.groupId] = c
    }

    @Synchronized
    fun all(): List<GroupContents> = byGroup.values.toList()
}

/** The group's bundles and units as last read, without asking the server; null before the first read. */
@InternalTimbereyeApi
public fun FrontEngine.groupContents(groupId: String): GroupContents? = contents.get(groupId)

/** Every group's contents read so far (for the list's rows). */
@InternalTimbereyeApi
public fun FrontEngine.knownGroupContents(): List<GroupContents> = contents.all()

/**
 * Reads the group's bundles and units now (`GET /groups/{id}/packing_list`, then each one's photos). Offline, refused
 * or not configured: the last answer (or null). An organisation with no lumber or panels: nothing is asked.
 */
@InternalTimbereyeApi
public fun FrontEngine.refreshGroupContents(groupId: String): GroupContents? {
    val api = api ?: return contents.get(groupId)
    if (GroupProduct.of(rights.products).size == 1 && contents.get(groupId) == null) return null
    val list = try {
        api.getPackingList(groupId)
    } catch (_: TimbereyeApiException) {
        return contents.get(groupId)
    }
    val before = contents.get(groupId)
    val (direct, inner) = list.rows.partition { it.inGroup == null }
    // Inner rows are listed on the packing list only: their photos are not read.
    val innerPieces = inner.map { r ->
        ServerPiece(
            r.groupId, if (r.isPanel) GroupProduct.Panels else GroupProduct.Lumber, r.number, r.externalRef, r.pieces, r.boardFeet, r.m3, r.m2,
            r.panelType, r.revision, emptyList(), r.inGroup?.let { ServerGroupRef(it.groupId, it.kind, it.name, it.externalRef) },
        )
    }
    val pieces = direct.map { r ->
        val images = try {
            api.allGroupImages(r.groupId).filter { it.removedAtMillis == null && it.kind != GroupPhotoKind.Frame.raw && it.status != "pending_upload" }
        } catch (_: TimbereyeApiException) {
            null
        }
        // Its photos could not be read now: the ones read before stand.
        val photos = images?.map { img ->
            val by = contributor(img.capturedBy)
            GroupPhoto(
                img.id, img.id, GroupPhotoKind(img.kind ?: "other"), img.caption, img.width, img.height, null, img.downloadUrl,
                img.capturedAtMillis ?: img.createdAtMillis, by, UploadState.Uploaded, canRemove = false,
            )
        } ?: before?.pieces?.firstOrNull { it.groupId == r.groupId }?.photos.orEmpty()
        ServerPiece(
            r.groupId, if (r.isPanel) GroupProduct.Panels else GroupProduct.Lumber, r.number, r.externalRef, r.pieces, r.boardFeet, r.m3, r.m2,
            r.panelType, r.revision, photos,
        )
    }
    val c = GroupContents(groupId, pieces, clock(), innerPieces)
    contents.put(c)
    changed()
    return c
}

/**
 * The server's printable packing list for the group (`GET /groups/{id}/packing_list?format=html`), for Share; null when
 * offline, refused or not configured (the app then shares its own rendering of the rows it has).
 */
@InternalTimbereyeApi
public fun FrontEngine.packingListHtml(groupId: String): String? {
    val api = api ?: return null
    return try {
        api.getPackingListHtml(groupId)
    } catch (_: TimbereyeApiException) {
        null
    }
}

/**
 * The server's packing list PDF for the group (`GET /groups/{id}/packing_list?format=pdf`): its logs, bundles and units
 * and those of the groups inside it. Null when offline, refused or not configured (the app then draws its own).
 */
@InternalTimbereyeApi
public fun FrontEngine.packingListPdf(groupId: String): ByteArray? {
    val api = api ?: return null
    return try {
        api.getPackingListPdf(groupId)
    } catch (_: TimbereyeApiException) {
        null
    }
}
