// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
@file:OptIn(InternalTimbereyeApi::class)


// Test scans never become live data (founder, 25 November 2026). When an organisation goes live while a phone is signed
// in to its test mode, the server refuses the test sign-in new groups and the list (403 `organisation_now_live`) and
// still takes what that sign-in uploads, into test mode. The worker signs in again (the same email) to keep scanning
// live; whatever the test sign-in had not uploaded by then stays on the phone, marked "Made in test mode": never sent
// with the new sign-in, never deleted unless the worker asks. Kept in `test-mode-kept.json` (Swift).
package com.timbereye

import com.timbereye.json.Json
import com.timbereye.sync.ScanMethod
import com.timbereye.sync.ScanState
import com.timbereye.sync.SyncFailure
import java.io.File
import java.util.UUID

/** What this phone made in test mode and kept when the worker signed in again after the organisation went live. */
internal data class TestModeKept(
    val organisation: String?,
    val keptAtMillis: Long,
    val scans: List<String>,
    val groups: List<String>,
) {
    fun save(directory: File) {
        directory.mkdirs()
        val tree = mapOf("organisation" to organisation, "kept_at" to keptAtMillis, "scans" to scans, "groups" to groups)
        val temp = File(directory, "$FILE.tmp-${UUID.randomUUID()}")
        temp.writeText(Json.write(tree))
        if (!temp.renameTo(File(directory, FILE))) {
            temp.delete()
            throw IllegalStateException("test-mode-kept.json could not be written")
        }
    }

    companion object {
        const val FILE: String = "test-mode-kept.json"

        /** The journal failure that keeps a kept scan out of every upload pass. */
        const val FAILURE_CODE: String = "made_in_test_mode"

        fun load(directory: File): TestModeKept? = runCatching {
            val m = Json.parse(File(directory, FILE).readText()) as Map<*, *>
            TestModeKept(
                m["organisation"] as? String, (m["kept_at"] as? Number)?.toLong() ?: 0L,
                (m["scans"] as? List<*>).orEmpty().filterIsInstance<String>(), (m["groups"] as? List<*>).orEmpty().filterIsInstance<String>(),
            )
        }.getOrNull()
    }
}

internal fun FrontEngine.isKeptInTestMode(scan: String): Boolean = testModeKept?.scans?.contains(scan) == true
internal fun FrontEngine.isGroupKeptInTestMode(group: String): Boolean = testModeKept?.groups?.contains(group) == true

/** Marks every kept scan failed (`made_in_test_mode`), so no upload pass of any sign-in sends it. Idempotent; run before sync. */
internal fun FrontEngine.markTestModeKept() {
    val kept = testModeKept ?: return
    val journal = journal ?: return
    for (id in kept.scans) {
        val m = runCatching { journal.manifest(id) }.getOrNull() ?: continue
        if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) continue
        if (m.sync.failure?.code == TestModeKept.FAILURE_CODE) continue
        runCatching {
            journal.updateSync(id) {
                it.copy(failure = SyncFailure("permanent", "scan", null, TestModeKept.FAILURE_CODE, "Made in test mode before the organisation went live. Not uploaded.", null, clock()))
            }
        }
    }
}

/** Everything of the current sign-in not uploaded yet (scans, the groups' photos and weights) is kept as test mode. */
internal fun FrontEngine.keepWorkOnPhoneAsTestMode(organisation: String?) {
    val journal = journal ?: return
    val scans = LinkedHashSet(testModeKept?.scans.orEmpty())
    val groups = LinkedHashSet(testModeKept?.groups.orEmpty())
    for (m in journal.scans()) {
        if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) continue
        if (m.items.isEmpty() && m.observations.isEmpty() && m.images.isEmpty()) continue
        scans.add(m.clientId)
        m.scan.groupRef?.localId?.let { groups.add(it) }
    }
    for ((local, f) in outbox?.all().orEmpty()) if (f.hasWork) groups.add(local)
    if (scans.isEmpty() && groups.isEmpty()) return
    val kept = TestModeKept(organisation ?: testModeKept?.organisation, clock(), scans.sorted(), groups.sorted())
    kept.save(baseDirectory)
    testModeKept = kept
    markTestModeKept()
}

/** The kept work, per group, for the "Made in test mode" section. */
internal fun FrontEngine.testModeGroups(): List<UploadSummary.Group> {
    val kept = testModeKept ?: return emptyList()
    val journal = journal
    val out = LinkedHashMap<String, UploadSummary.Group>()
    fun entry(local: String): UploadSummary.Group = out.getOrPut(local) {
        val r = store?.get(local)
        UploadSummary.Group(local, r?.groupId, r?.name ?: r?.serverName, r?.let { it.externalRef.ifEmpty { null } ?: it.serverRef },
            GroupKind(r?.let { it.kind.ifEmpty { it.serverKind ?: "" } } ?: ""), 0, 0)
    }
    for (id in kept.scans) {
        val m = runCatching { journal?.manifest(id) }.getOrNull() ?: continue
        if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) continue
        val local = m.scan.groupRef?.localId ?: "-"
        val g = entry(local)
        val photo = m.scan.method == ScanMethod.PHOTO_COUNT
        out[local] = g.copy(logs = g.logs + if (photo) 0 else m.items.size + m.observations.size, photos = g.photos + if (photo) m.images.size else 0)
    }
    for (local in kept.groups) {
        val f = outbox?.all()?.get(local) ?: continue
        if (f.waitingPhotos + f.waitingWeights == 0) continue
        val g = entry(local)
        out[local] = g.copy(photos = g.photos + f.waitingPhotos, weights = g.weights + f.waitingWeights)
    }
    return out.values.filter { it.logs + it.photos + it.weights > 0 }
}

/** Deletes the kept work from the phone, at the worker's explicit request. Nothing else is touched. */
@InternalTimbereyeApi
public fun FrontEngine.removeTestModeScans() {
    val kept = testModeKept ?: return
    for (id in kept.scans) runCatching { journal?.deleteScan(id) }
    for (local in kept.groups) outbox?.remove(local)
    File(baseDirectory, TestModeKept.FILE).delete()
    testModeKept = null
    refreshUploads()
    changed()
}
