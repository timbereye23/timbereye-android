// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.json.IsoDates
import com.timbereye.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

// One file per group on the device (the front door specification): which reference it is for, how its group
// is opened on the server, and what the server knows of it. References are reused and any number of groups may
// share one, so the device-local id, not the reference, is the identity. A record is never "done".

/** `Groups/<local_id>.json` next to the journal. Field names and meanings are Swift's `GroupRecord`. Unknown keys (an older SDK's) are ignored. */
internal data class GroupRecord(
    /** Lowercase UUID; `scan.group_ref.local_id` in the journal. */
    val id: String,
    val kind: String,
    val externalRef: String,
    val name: String?,
    val createdAt: Long,
    /** The server group, once opened (or given, for `Timbereye.group(id)` or a continued server group). */
    val groupId: String? = null,
    /** A spec the worker chose that the server does not have yet (`PATCH /groups/{id}` when there is signal). */
    val pendingSpec: LogSpec? = null,
    /** The `defaults` of the first `POST /groups/open` attempt, sent unchanged on every repeat (one key, one body). */
    val openDefaults: LogSpec? = null,
    /** `existing` for `POST /groups/open` (`auto`, `continue` or `new`), fixed when the record is made or at the first attempt. */
    val openExisting: String? = null,
    /** `started_at` for `POST /groups/open`: when the worker started this group. Sent with [openExisting]. */
    val startedAt: Long? = null,
    val serverName: String? = null,
    val serverRef: String? = null,
    val serverKind: String? = null,
    /** The group's weighbridge ticket as the server last answered it (`capture_group.weight`), for display. */
    val serverWeight: ServerWeight? = null,
    /** What the worker chose to scan into the group on this phone (one product per group in the app). */
    val product: GroupProduct? = null,
    /** [product] is not on the server yet (`PATCH /groups/{id}` `holds` when there is signal). */
    val productPending: Boolean = false,
    /** `holds` of the first `POST /groups/open` attempt, sent unchanged on every repeat. */
    val openHolds: String? = null,
    /** What the server says the group holds (`capture_group.holds`). */
    val serverProduct: GroupProduct? = null,
    /** A diameter class (metres) the worker chose for the group's new tags that the server does not have yet (then the refused counts go again). */
    val pendingDiameterClassM: Double? = null,
    /** The group spec's diameter class as the server last answered it (`defaults.diameter_class_m`). */
    val serverDiameterClassM: Double? = null,
    /** How many times the group was opened again by its reference after the server lost it (or its species was refused): part of the open's key (`<local id>:n<count>:open`). */
    val reopenCount: Int? = null,
    /** A species the server refused as no longer on the organisation's list (400 `species_unknown`), until the worker chooses another. */
    val refusedSpecies: String? = null,
    /** The tract the worker tied the group (a load) to on this phone (the Timbereye origin specification). */
    val origin: Tract? = null,
    /** [origin] is not on the server yet (`PATCH /groups/{id}` `origin_place_id` when there is signal). */
    val originPending: Boolean = false,
    /** `origin_place_id` of the first `POST /groups/open` attempt, sent unchanged on every repeat. */
    val openOrigin: String? = null,
    /** The tract the server says the group is tied to (`capture_group.origin`). */
    val serverOrigin: Tract? = null,
) {
    fun toTree(): Map<String, Any?> = mapOf(
        "id" to id, "kind" to kind, "external_ref" to externalRef, "name" to name, "created_at" to IsoDates.format(createdAt),
        "group_id" to groupId, "pending_spec" to pendingSpec?.let(::specTree), "open_defaults" to openDefaults?.let(::specTree),
        "open_existing" to openExisting, "started_at" to startedAt?.let(IsoDates::format),
        "server_name" to serverName, "server_ref" to serverRef, "server_kind" to serverKind, "server_weight" to serverWeight?.tree(),
        "product" to product?.api, "product_pending" to productPending.takeIf { it }, "open_holds" to openHolds, "server_product" to serverProduct?.api,
        "pending_diameter_class_m" to pendingDiameterClassM, "server_diameter_class_m" to serverDiameterClassM,
        "reopen_count" to reopenCount?.toLong(), "refused_species" to refusedSpecies,
        "origin" to origin?.tree(), "origin_pending" to originPending.takeIf { it }, "open_origin" to openOrigin, "server_origin" to serverOrigin?.tree(),
    )

    companion object {
        fun specTree(s: LogSpec): Map<String, Any?> = mapOf("species" to s.species, "length_m" to s.lengthM, "grade" to s.grade)

        fun spec(v: Any?): LogSpec? = (v as? Map<*, *>)?.let { LogSpec((it["length_m"] as? Number)?.toDouble(), it["species"] as? String, it["grade"] as? String) }

        fun date(v: Any?): Long? = (v as? String)?.let(IsoDates::parse)

        fun fromTree(m: Map<*, *>): GroupRecord? {
            val id = m["id"] as? String ?: return null
            return GroupRecord(
                id = id, kind = m["kind"] as? String ?: "", externalRef = m["external_ref"] as? String ?: "", name = m["name"] as? String,
                createdAt = date(m["created_at"]) ?: return null, groupId = m["group_id"] as? String,
                pendingSpec = spec(m["pending_spec"]), openDefaults = spec(m["open_defaults"]),
                openExisting = m["open_existing"] as? String, startedAt = date(m["started_at"]),
                serverName = m["server_name"] as? String, serverRef = m["server_ref"] as? String, serverKind = m["server_kind"] as? String,
                serverWeight = ServerWeight.of(m["server_weight"]),
                product = GroupProduct.fromApi(m["product"] as? String), productPending = m["product_pending"] == true,
                openHolds = m["open_holds"] as? String, serverProduct = GroupProduct.fromApi(m["server_product"] as? String),
                pendingDiameterClassM = (m["pending_diameter_class_m"] as? Number)?.toDouble(),
                serverDiameterClassM = (m["server_diameter_class_m"] as? Number)?.toDouble(),
                reopenCount = (m["reopen_count"] as? Number)?.toInt(),
                refusedSpecies = m["refused_species"] as? String,
                origin = Tract.of(m["origin"]), originPending = m["origin_pending"] == true, openOrigin = m["open_origin"] as? String,
                serverOrigin = Tract.of(m["server_origin"]),
            )
        }

        /** References match as the server matches them: trimmed, ignoring case. */
        fun sameReference(a: String, b: String): Boolean = a.trim().equals(b.trim(), ignoreCase = true)
    }
}

/** `capture_group.weight` as kept with the record (Swift's `GroupWeightObject`, the same keys). */
internal data class ServerWeight(
    val grossKg: Double?,
    val tareKg: Double?,
    val netKg: Double?,
    val enteredGross: Double?,
    val enteredTare: Double?,
    val enteredNet: Double?,
    val enteredUnit: String?,
    val ticketRef: String?,
    val weighedAt: Long?,
    val ticketImageId: String?,
    val enteredBy: com.timbereye.api.ActorRef?,
    val enteredAt: Long?,
) {
    constructor(w: com.timbereye.api.GroupWeightResponse) : this(
        w.grossKg, w.tareKg, w.netKg, w.entered?.gross, w.entered?.tare, w.entered?.net, w.entered?.unit, w.ticketRef, w.weighedAtMillis,
        w.ticketImageId, w.enteredBy, w.enteredAtMillis,
    )

    fun tree(): Map<String, Any?> = mapOf(
        "gross_kg" to grossKg, "tare_kg" to tareKg, "net_kg" to netKg,
        "entered" to if (enteredUnit == null) null else mapOf("gross" to enteredGross, "tare" to enteredTare, "net" to enteredNet, "unit" to enteredUnit),
        "ticket_ref" to ticketRef, "weighed_at" to weighedAt?.let(IsoDates::format), "ticket_image_id" to ticketImageId,
        "entered_by" to enteredBy?.let { mapOf("type" to it.type, "id" to it.id, "installation_id" to it.installationId) },
        "entered_at" to enteredAt?.let(IsoDates::format),
    )

    companion object {
        fun of(v: Any?): ServerWeight? {
            val m = v as? Map<*, *> ?: return null
            fun d(k: String, x: Map<*, *>? = m): Double? = (x?.get(k) as? Number)?.toDouble()
            val e = m["entered"] as? Map<*, *>
            val by = m["entered_by"] as? Map<*, *>
            return ServerWeight(
                d("gross_kg"), d("tare_kg"), d("net_kg"), d("gross", e), d("tare", e), d("net", e), e?.get("unit") as? String,
                m["ticket_ref"] as? String, GroupRecord.date(m["weighed_at"]), m["ticket_image_id"] as? String,
                by?.let { com.timbereye.api.ActorRef(it["type"] as? String, it["id"] as? String, it["installation_id"] as? String) }, GroupRecord.date(m["entered_at"]),
            )
        }
    }
}

/**
 * What the key may do (`Groups/key-rights.json`): read up front from `GET /account` (`key`), or learned from a 403
 * when that read has not happened yet. Null: not known yet (assume allowed).
 */
internal data class KeyRights(
    val keyId: String? = null,
    val specWrite: Boolean? = null,
    /** The values came from `GET /account` (not only from a 403). */
    val fromServer: Boolean? = null,
    /** What is left of today's caps, when the server said. */
    val remainingToday: Map<String, Int>? = null,
    /** What phones may tally besides logs (`lumber`, `panel`), from `GET /account` `lumber`; null: not read yet (logs only). */
    val products: List<String>? = null,
) {
    fun toTree(): Map<String, Any?> = mapOf(
        "key_id" to keyId, "spec_write" to specWrite, "from_server" to fromServer,
        "remaining_today" to remainingToday?.mapValues { it.value.toLong() }, "products" to products,
    )

    companion object {
        fun fromTree(m: Map<*, *>): KeyRights = KeyRights(
            m["key_id"] as? String, m["spec_write"] as? Boolean, m["from_server"] as? Boolean,
            (m["remaining_today"] as? Map<*, *>)?.entries?.mapNotNull { e -> (e.value as? Number)?.let { e.key as String to it.toInt() } }?.toMap(),
            (m["products"] as? List<*>)?.filterIsInstance<String>(),
        )
    }
}

/** The records, durably written (temporary file, fsync, rename) so a choice survives a crash. */
internal class GroupStore(val directory: File) {
    private val records = LinkedHashMap<String, GroupRecord>()

    var rights: KeyRights? = null
        private set

    init {
        if (!directory.isDirectory && !directory.mkdirs()) throw java.io.IOException("cannot create $directory")
        for (f in directory.listFiles().orEmpty()) {
            if (f.name.contains(".tmp-")) { f.delete(); continue }
            val tree = runCatching { Json.parse(f.readText()) as? Map<*, *> }.getOrNull() ?: continue
            if (f.name == RIGHTS) { rights = KeyRights.fromTree(tree); continue }
            if (!f.name.endsWith(".json")) continue
            GroupRecord.fromTree(tree)?.let { records[it.id] = it }
        }
    }

    @Synchronized
    fun all(): List<GroupRecord> = records.values.toList()

    @Synchronized
    operator fun get(id: String): GroupRecord? = records[id]

    @Synchronized
    fun save(r: GroupRecord) {
        write("${r.id}.json", r.toTree())
        records[r.id] = r
    }

    @Synchronized
    fun saveRights(r: KeyRights) {
        write(RIGHTS, r.toTree())
        rights = r
    }

    /** Every record of this kind and reference (trimmed, ignoring case), newest first. */
    @Synchronized
    fun forReference(kind: String, externalRef: String): List<GroupRecord> =
        records.values.filter { it.kind == kind && it.externalRef.isNotEmpty() && GroupRecord.sameReference(it.externalRef, externalRef) }
            .sortedByDescending { it.createdAt }

    private fun write(name: String, tree: Map<String, Any?>) {
        val bytes = Json.write(tree).toByteArray(Charsets.UTF_8)
        val temp = File(directory, "$name.tmp-${UUID.randomUUID()}")
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!temp.renameTo(File(directory, name))) {
            temp.delete()
            throw java.io.IOException("cannot write $name")
        }
    }

    private companion object {
        const val RIGHTS = "key-rights.json"
    }
}
