// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture

/** What a `qr_count` scan does against its group (API `QrCountIntent`). */
public enum class QRCountIntent(public val raw: String) {
    ADD("add"), REMOVE("remove"), VERIFY("verify");

    public companion object {
        public fun fromRaw(raw: String): QRCountIntent? = entries.firstOrNull { it.raw == raw }
    }
}

/**
 * Payload dedup across frames for "Count QR-tagged logs" (capability 3). A payload is committed
 * only by [accept] (legacy: after its AR anchor was placed), so a tag whose anchor fails is
 * retried on later frames. First-seen order and sighting counts are kept for the journal.
 */
public class QRCountSession {
    public data class Sighting(val payload: String, val firstSeenFrame: Int, val sightings: Int, val accepted: Boolean)

    public var frameIndex: Int = 0
        private set
    private val order = ArrayList<String>()
    private val byPayload = HashMap<String, Sighting>()

    /** Payloads seen in one frame that are not yet accepted, in reading order and deduplicated. */
    public fun observe(payloads: List<String>): List<String> {
        frameIndex += 1
        val fresh = ArrayList<String>()
        for (payload in payloads) {
            if (payload.isEmpty()) continue
            val s = byPayload[payload]
            if (s != null) {
                byPayload[payload] = s.copy(sightings = s.sightings + 1)
            } else {
                byPayload[payload] = Sighting(payload, frameIndex, 1, false)
                order.add(payload)
            }
            if (byPayload[payload]?.accepted == false && !fresh.contains(payload)) fresh.add(payload)
        }
        return fresh
    }

    /** Commits a payload. Returns false if already counted. */
    public fun accept(payload: String): Boolean {
        val s = byPayload[payload]
        if (s == null) {
            byPayload[payload] = Sighting(payload, frameIndex, 0, true)
            order.add(payload)
            return true
        }
        if (s.accepted) return false
        byPayload[payload] = s.copy(accepted = true)
        return true
    }

    /** Accepted payloads in first-seen order: the count. */
    public val counted: List<String> get() = order.filter { byPayload[it]?.accepted == true }
    public val sightings: List<Sighting> get() = order.mapNotNull { byPayload[it] }
}

/**
 * Reconciliation of the tags a `qr_count` scan saw against the group's current items, as the
 * server does on submit. The device runs the same rule offline; the server's is final.
 */
public object QRCountReconciler {
    public data class GroupItem(val itemId: String, val tagPayload: String)

    public data class Result(
        val intent: QRCountIntent,
        /** Seen tags that belong to a group item, in seen order. */
        val matchedTags: List<String>,
        /** Seen tags with no item in the group, in seen order. */
        val unknownTags: List<String>,
        /** Group items whose tag was not seen, in group order. */
        val missingTags: List<String>,
        /** `add` creates items for unknown tags. */
        val itemsToCreate: List<String>,
        /** `remove` removes matched items. */
        val itemIdsToRemove: List<String>,
    ) {
        public val matched: Int get() = matchedTags.size
        public val unknown: Int get() = unknownTags.size
        public val missing: Int get() = missingTags.size
    }

    /** `seen` may contain repeats; each payload counts once. Empty payloads are ignored. */
    public fun reconcile(seen: List<String>, group: List<GroupItem>, intent: QRCountIntent): Result {
        val seenOrdered = ArrayList<String>()
        val seenSet = HashSet<String>()
        for (p in seen) if (p.isNotEmpty() && seenSet.add(p)) seenOrdered.add(p)
        val groupTags = group.map { it.tagPayload }.toSet()
        val matched = seenOrdered.filter { groupTags.contains(it) }
        val unknown = seenOrdered.filter { !groupTags.contains(it) }
        val missing = ArrayList<String>()
        val missingSet = HashSet<String>()
        for (item in group) if (!seenSet.contains(item.tagPayload) && missingSet.add(item.tagPayload)) missing.add(item.tagPayload)
        val toCreate = if (intent == QRCountIntent.ADD) unknown else emptyList()
        val toRemove = if (intent == QRCountIntent.REMOVE) group.filter { seenSet.contains(it.tagPayload) }.map { it.itemId } else emptyList()
        return Result(intent, matched, unknown, missing, toCreate, toRemove)
    }
}
