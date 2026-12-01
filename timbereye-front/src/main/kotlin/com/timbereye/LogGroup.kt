// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.capture.ItemAttributes
import com.timbereye.sync.JournalGroupRef
import com.timbereye.sync.ScanManifest
import com.timbereye.sync.ScanMethod
import com.timbereye.sync.ScanState
import com.timbereye.sync.UploadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * A group: what is being measured (one load of a container, one truck, one stack) and its logs, live.
 *
 * Get one with `Timbereye.group(id = "grp_…")` (a group your server created: the main path) or
 * `Timbereye.group(reference = …, kind = …, name = …)` (opened from the phone by your own reference). Every
 * log is on the phone before it is counted and uploads when there is signal: there is no save or upload
 * call, and nothing to finish: the server sends `group.measured` when the group's tally settles. The SDK records
 * each sitting at the camera as a scan; [scans] lists them for audit. The properties are snapshots; [changes] emits whenever any of them may have changed.
 */
@OptIn(InternalTimbereyeApi::class)
public class LogGroup internal constructor(record: GroupRecord, private val engine: FrontEngine) {
    @Volatile
    internal var record: GroupRecord = record
        private set

    /** Device-local identity: references are reused (a container ships many times); this is one group's. */
    @InternalTimbereyeApi
    public val localId: String = record.id

    private val revision = MutableStateFlow(0L)

    /** A counter that moves whenever the group's logs, sync state, spec or problem may have changed. Collect it to redraw. */
    public val changes: StateFlow<Long> = revision.asStateFlow()

    /** Timbereye's group id (`grp_…`); null until a group opened by reference reaches the server. */
    public val id: String? get() = record.groupId

    /** Your reference for the group (the one you opened it by, or the server's `external_ref`). */
    public val reference: String? get() = record.externalRef.ifEmpty { null } ?: record.serverRef

    public val kind: GroupKind get() = GroupKind(record.kind.ifEmpty { record.serverKind ?: "" })

    /** What the worker sees (the container number, say): yours, else the server's. */
    public val name: String? get() = record.name ?: record.serverName

    /** The group was opened by your reference on this phone, not given by id. */
    internal val openedByReference: Boolean get() = record.externalRef.isNotEmpty()

    /** Shown to the worker: its name, else its reference, else "Group" (the id is shown small, never as the title). */
    internal val title: String get() = name ?: reference ?: "Group"

    @Volatile
    private var manifests: List<ScanManifest> = emptyList()

    @Volatile
    private var isLoaded = false

    @Volatile
    private var active: CapturePass? = null

    @Volatile
    private var suppressSpecPush = false

    /** A problem the scanner ran into (camera, mode). Credential and upload problems come from the engine. */
    @Volatile
    internal var scannerProblem: TimbereyeProblem? = null
        set(value) {
            field = value
            bump()
        }

    @Volatile
    private var currentSpec: LogSpec = LogSpec()

    /**
     * The group's spec (species, length, grade) for logs scanned from now on. Setting it changes the group on
     * the server (its defaults, for new logs only; logs already scanned keep theirs) once there is signal, and
     * starts a new sitting at the camera so every log carries the spec it was scanned under.
     */
    public var spec: LogSpec
        get() = currentSpec
        set(value) {
            if (value == currentSpec) return
            currentSpec = value
            active?.let { engine.background.execute { runCatching { endPass() } } }
            if (!suppressSpecPush) {
                engine.update(localId) { it.copy(pendingSpec = value) }
                engine.pushPendingSpecs()
            }
            bump()
        }

    @InternalTimbereyeApi
    public val groupRef: JournalGroupRef get() = JournalGroupRef(kind.raw, record.externalRef, localId)

    private fun mine(m: ScanManifest): Boolean = m.scan.groupRef?.localId == localId

    /** What the app scans into this group: the worker's choice here, else the server's (`holds`); null when nobody chose. */
    public val product: GroupProduct? get() = record.product ?: record.serverProduct

    /** Records what the app scans into this group: here at once, on the server (`holds`) with the first open or by PATCH. */
    public fun setProduct(p: GroupProduct) {
        if (record.product == p) return
        engine.update(localId) { it.copy(product = p, productPending = it.serverProduct != p) }
        engine.pushPendingProducts()
    }

    /**
     * The tract this group (a load) is tied to: the worker's choice here, else the server's (a choice made elsewhere, or a
     * scan's location inside the tract's boundary); null when it is not tied to a tract. Every log first measured into the
     * group traces to it (the Timbereye origin specification).
     */
    public val origin: Tract? get() = record.origin ?: record.serverOrigin

    /**
     * Ties the group to a tract: here at once, on the server (`origin_place_id`) with the first open or by PATCH. One choice
     * per load, never required; a person's choice is never replaced by the server's location match.
     */
    public fun setOrigin(tract: Tract) {
        if (record.origin?.id == tract.id) return
        val chosen = Tract(tract.id, tract.name)
        engine.update(localId) { it.copy(origin = chosen, originPending = !(it.serverOrigin?.id == chosen.id && it.serverOrigin.fromLocation == false)) }
        engine.rememberTract(chosen)
        engine.pushPendingOrigins()
    }

    internal fun recordChanged(r: GroupRecord) {
        record = r
        bump()
    }

    private fun bump() {
        revision.value = revision.value + 1
    }

    /** The spec as the server has it, without sending it back. */
    internal fun adoptServerSpec(s: LogSpec) {
        if (!currentSpec.isEmpty) return
        suppressSpecPush = true
        try {
            spec = s
        } finally {
            suppressSpecPush = false
        }
    }

    internal fun rename(name: String) = engine.update(localId) { it.copy(name = name) }

    // ---- results ----

    /** Logs measured or counted for this group on this phone, in scan order. A tag counted twice appears once. */
    public val logs: List<ScannedLog>
        get() {
            val out = ArrayList<ScannedLog>()
            val tags = HashSet<String>()
            val open = active?.scanId
            for (m in manifests) {
                val scan = m.scan
                // Correctable while the sitting is open on this phone; once handed to upload, read-only.
                val editable = !m.isEnded && m.state == ScanState.CAPTURED && m.clientId == open
                val finals = engine.finals[m.clientId].orEmpty()
                when (scan.method) {
                    ScanMethod.QR_SCALE, ScanMethod.AR_SCALE -> for (item in m.items) {
                        val x = item.measurement ?: continue
                        item.tag?.payload?.let { tags += it }
                        val image = item.imageClientId?.let { id -> m.images.firstOrNull { it.clientId == id } }
                        // Display only: a log the server reports final shows the server's values; the journal keeps the device estimate as captured.
                        val final = finals[item.clientId]
                        val outline = outline(x, final, tagged = item.tag != null)
                        out += ScannedLog(
                            id = item.clientId, mode = if (scan.method == ScanMethod.AR_SCALE) ScanMode.ArScale else ScanMode.QrScale, tag = item.tag?.payload,
                            diameterShortM = final?.diameterShortM ?: x.diameterShortM, diameterLongM = final?.diameterLongM ?: x.diameterLongM,
                            species = item.attributes.species ?: scan.attributes.species, lengthM = item.attributes.lengthM ?: scan.attributes.lengthM,
                            grade = item.attributes.grade ?: scan.attributes.grade,
                            photo = image?.takeIf { it.localDeletedAtMillis == null }?.let { engine.journal?.imageFile(m.clientId, it.clientId) },
                            scannedAtMillis = item.createdAtMillis, isFinal = final != null, isRefinedOnServer = m.state == ScanState.REFINED || final?.refined == true,
                            isEditable = editable, estimateDiameterShortM = x.diameterShortM, estimateDiameterLongM = x.diameterLongM,
                            finalPerimeter = final?.perimeter, finalDiameterLines = final?.diameterLines,
                            outline = outline, photoWidth = image?.width, photoHeight = image?.height, isRemovedOnServer = final?.removed == true,
                            confidence = x.detectionConfidence, photoReference = photoReference(x, image?.upload?.serverId),
                        )
                    }
                    ScanMethod.QR_COUNT -> for (o in m.observations) {
                        if (!tags.add(o.payload)) continue
                        out += ScannedLog(
                            id = "${m.clientId}:${o.payload}", mode = ScanMode.QrCount, tag = o.payload, diameterShortM = null, diameterLongM = null,
                            species = scan.attributes.species, lengthM = scan.attributes.lengthM, grade = scan.attributes.grade, photo = null,
                            scannedAtMillis = o.firstSeenAtMillis, isFinal = false, isRefinedOnServer = m.state == ScanState.REFINED, isEditable = false,
                        )
                    }
                    ScanMethod.PHOTO_COUNT -> {}
                }
            }
            return out
        }

    /** Load-face photos taken in photo count. */
    public val photos: Int get() = manifests.filter { it.scan.method == ScanMethod.PHOTO_COUNT }.sumOf { it.images.size }

    /** The group's volume under [rule], on each measured log's values: the server's final values where it reported them, the device estimate elsewhere ([VolumeEstimate.finalLogs], [VolumeEstimate.isFinal]). */
    public fun volume(rule: VolumeRule = VolumeRule.Jas): VolumeEstimate = when (rule) {
        VolumeRule.Jas -> JasVolume.estimate(logs)
    }

    /** Asks the server now for the final values of this phone's uploaded logs (the SDK also asks by itself, with a backoff). Display only. */
    public suspend fun refreshFinalValues(): Unit = withContext(Dispatchers.IO) { engine.refreshFinals(force = true) }

    /** Where the data is: on this phone, uploading, uploaded, or stopped with a reason. */
    public val sync: SaveStatus
        get() {
            val withData = manifests.filter { it.items.isNotEmpty() || it.observations.isNotEmpty() || it.images.isNotEmpty() }
            // The group's species was refused (its spec, or its open): the group screen asks for another, data or not.
            if (record.refusedSpecies != null) return SaveStatus.NeedsAttention(TimbereyeProblem.SpeciesNotOnList)
            if (withData.isEmpty()) return SaveStatus.Empty
            val unsent = withData.filter { it.state == ScanState.CAPTURED || it.state == ScanState.SYNCING }
            if (unsent.isEmpty()) return SaveStatus.Uploaded
            engine.storageProblem?.let { return SaveStatus.NeedsAttention(it) }
            // Made in test mode, kept when the worker signed in again after the organisation went live: not uploaded.
            if (unsent.all { engine.isKeptInTestMode(it.clientId) }) return SaveStatus.NeedsAttention(TimbereyeProblem.OrganisationNowLive)
            // The demo's journal never uploads: what was scanned there is on this phone, and nowhere else.
            if (engine.isDemo) return SaveStatus.SavedOnPhone
            if (!engine.isConfigured) return SaveStatus.NeedsAttention(engine.credentialProblem ?: TimbereyeProblem.NotConfigured)
            unsent.firstNotNullOfOrNull { it.sync.failure }?.let { f ->
                return SaveStatus.NeedsAttention(
                    when {
                        isSpecRefusal(f.code, f.message) -> TimbereyeProblem.LogsNeedSpec
                        // Counted tags refused for want of a diameter class: the group screen asks for one.
                        isDiameterClassRefusal(f.code) -> TimbereyeProblem.TagsNeedDiameterClass
                        // The group is gone from the server: the group screen offers a new one with the same reference.
                        isGroupGone(f.code, f.step) -> TimbereyeProblem.GroupNoLongerInTimbereye
                        // The species was taken off the organisation's list: the group screen asks for another.
                        isSpeciesRefusal(f.code, f.message) -> TimbereyeProblem.SpeciesNotOnList
                        f.code == "organisation_now_live" -> TimbereyeProblem.OrganisationNowLive
                        // A scanned tag's log is in another group (a server that names it): the group screen asks to move it here.
                        isMoveRefusal(f.code, f.details) -> TimbereyeProblem.LogInAnotherGroup
                        else -> when (f.code) {
                        "live_mode_not_enabled" -> TimbereyeProblem.LiveModeNotEnabled
                        "daily_cap_reached" -> TimbereyeProblem.DailyLimitReached
                        "app_not_allowed" -> TimbereyeProblem.AppNotAllowed
                        else -> TimbereyeProblem.UploadRefused(plainWords(f.code, f.step, f.message))
                        }
                    },
                )
            }
            val p = engine.credentialProblem
            if (p == TimbereyeProblem.DailyLimitReached || p == TimbereyeProblem.LiveModeNotEnabled || p == TimbereyeProblem.AppNotAllowed) {
                return SaveStatus.NeedsAttention(p)
            }
            val activities = unsent.mapNotNull { engine.activity(it.clientId) }
            if (FrontEngine.Activity.AUTH in activities) {
                return SaveStatus.NeedsAttention(p ?: TimbereyeProblem.CredentialsRejected("The token was refused"))
            }
            val syncing = unsent.filter { it.state == ScanState.SYNCING }
            if (syncing.isNotEmpty()) {
                var done = 0
                var total = 0
                for (m in syncing) {
                    done += m.sync.itemsPosted.size + m.images.count { it.upload.status == UploadStatus.CONFIRMED }
                    total += m.items.count { it.measurement != null } + m.images.size
                }
                return SaveStatus.Uploading(if (total == 0) 0.0 else done.toDouble() / total)
            }
            if (!engine.environment.isOnline() || FrontEngine.Activity.NETWORK in activities) return SaveStatus.WaitingForSignal
            return SaveStatus.SavedOnPhone
        }

    /** What needs someone, if anything: the scanner shows it, and so can your UI. */
    public val problem: TimbereyeProblem?
        get() {
            scannerProblem?.let { return it }
            (sync as? SaveStatus.NeedsAttention)?.let { return it.problem }
            return engine.storageProblem ?: engine.credentialProblem
        }

    /** The result so far. */
    public val result: GroupResult get() = GroupResult(id, reference, name, kind, logs, photos, volume(VolumeRule.Jas), sync)

    /** Each sitting at the camera, recorded by the SDK (when, on which phone, in which mode). Read-only, for audit. */
    public val scans: List<ScanRecord>
        get() = manifests.map { m ->
            ScanRecord(
                id = m.clientId, serverId = m.sync.serverScanId, mode = m.scan.method.mode, startedAtMillis = m.scan.startedAtMillis,
                endedAtMillis = m.scan.endedAtMillis, device = listOfNotNull(m.scan.device.model, m.scan.device.os).joinToString(", "),
                appVersion = m.scan.appVersion, logs = m.items.size + m.observations.size,
                photos = if (m.scan.method == ScanMethod.PHOTO_COUNT) m.images.size else 0,
                isUploaded = m.state == ScanState.SYNCED || m.state == ScanState.REFINED,
            )
        }

    /** Tries the uploads the server refused again now (after the office raised a limit, for example): scans, and this group's photos and weight. */
    public suspend fun retryUploads(): Unit = withContext(Dispatchers.IO) { retryUploadsBlocking() }

    /** Logs of this group still on this phone with no species or no length (the server refuses them); uploaded ones are not counted. */
    public val logsNeedingSpec: Int
        get() = manifests.filter { it.state == ScanState.CAPTURED || it.state == ScanState.SYNCING }.sumOf { m ->
            val posted = m.sync.itemsPosted.toSet()
            m.items.count { i ->
                i.clientId !in posted && i.measurement != null &&
                    ((i.attributes.species ?: m.scan.attributes.species) == null || (i.attributes.lengthM ?: m.scan.attributes.lengthM) == null)
            }
        }

    /**
     * The way out of [TimbereyeProblem.LogsNeedSpec]: sets the species and length on every log of this group still on this
     * phone that lacks them (a value the worker chose stays), and as the group's spec for the logs scanned from now on;
     * then the refused uploads are tried again (new idempotency keys). Diameters, photos and uploaded logs are untouched.
     */
    public suspend fun setSpeciesAndLength(species: String, lengthM: Double): Unit = withContext(Dispatchers.IO) {
        spec = spec.copy(species = species, lengthM = lengthM)
        val journal = engine.journal ?: return@withContext
        reload()
        for (m in manifests) if (m.state == ScanState.CAPTURED || m.state == ScanState.SYNCING) {
            runCatching { journal.fillMissingAttributes(m.clientId, species, lengthM) }
        }
        reload()
        for (m in manifests) {
            val f = m.sync.failure ?: continue
            if (!isSpecRefusal(f.code, f.message)) continue
            val sync = engine.sync
            if (sync != null) sync.retry(m.clientId) else if (engine.isDemo) runCatching { journal.updateSync(m.clientId) { it.copy(failure = null) } }
        }
        reload()
    }

    /** The group spec's nominal diameter class in metres: the worker's choice until the server has it, else the server's; null when none is set. */
    public val diameterClassM: Double? get() = record.pendingDiameterClassM ?: record.serverDiameterClassM

    /**
     * The way out of [TimbereyeProblem.TagsNeedDiameterClass]: records the diameter class (metres, more than 0) as the
     * group's, here at once and on the server when there is signal (with the group's species and length, for new logs
     * only); then the counts the server refused go again (new idempotency keys). The tags and everything uploaded are untouched.
     */
    public suspend fun setDiameterClass(metres: Double): Unit = withContext(Dispatchers.IO) {
        if (!metres.isFinite() || metres <= 0) return@withContext
        engine.update(localId) { it.copy(pendingDiameterClassM = metres) }
        if (engine.isDemo) {
            // The demo has no server: the counts now have what they need and wait on the phone.
            val journal = engine.journal
            for (m in manifests) if (isDiameterClassRefusal(m.sync.failure?.code)) {
                val sync = engine.sync
                if (sync != null) sync.retry(m.clientId) else if (journal != null) runCatching { journal.updateSync(m.clientId) { it.copy(failure = null) } }
            }
        }
        engine.pushPendingDiameterClasses()
        reload()
    }

    /** After the server took the diameter class: the counts it refused for want of one go again. */
    internal fun retryDiameterClassRefusals() {
        reload()
        for (m in manifests) if (isDiameterClassRefusal(m.sync.failure?.code)) engine.sync?.retry(m.clientId)
        reload()
    }

    // ---- a log recorded in another group ----

    /** The logs of this group's uploads whose tags the server found recorded in another group of the organisation. */
    public val logsInOtherGroups: List<LogInOtherGroup>
        get() {
            val out = LinkedHashMap<String, LogInOtherGroup>()
            for (m in manifests) {
                if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) continue
                val f = m.sync.failure ?: continue
                val d = f.details ?: continue
                if (!isMoveRefusal(f.code, d)) continue
                var rows = (d["logs"] ?: "").split('\n').mapNotNull { line ->
                    val p = line.split('\t')
                    val tag = p.getOrNull(0)?.ifEmpty { null } ?: return@mapNotNull null
                    LogInOtherGroup(tag, p.getOrNull(1)?.ifEmpty { null }, p.getOrNull(2)?.ifEmpty { null }, p.getOrNull(3)?.ifEmpty { null })
                }
                if (rows.isEmpty()) rows = listOfNotNull(d["tag"]?.let { LogInOtherGroup(it, d["group_id"], d["group_name"], d["group_external_ref"]) })
                for (r in rows) out.putIfAbsent(r.tag, r)
            }
            return out.values.toList()
        }

    /** "Move it here": the logs with these tags move into this group (the server records it); the refused uploads go again under new keys. */
    public suspend fun moveHere(tags: List<String>): Unit = withContext(Dispatchers.IO) { resolveMoves(tags) { j, scan, t -> j.allowMoves(scan, t) } }

    /** "Leave it out": the logs with these tags are dropped from this group's upload (they stay where they are recorded); the rest uploads. */
    public suspend fun leaveOut(tags: List<String>): Unit = withContext(Dispatchers.IO) { resolveMoves(tags) { j, scan, t -> j.leaveOut(scan, t) } }

    private fun resolveMoves(tags: List<String>, change: (com.timbereye.sync.Journal, String, Set<String>) -> Int) {
        val journal = engine.journal ?: return
        if (tags.isEmpty()) return
        reload()
        for (m in manifests) if (m.state == ScanState.CAPTURED || m.state == ScanState.SYNCING) runCatching { change(journal, m.clientId, tags.toSet()) }
        reload()
        for (m in manifests) {
            val f = m.sync.failure ?: continue
            if (!isMoveRefusal(f.code, f.details)) continue
            val sync = engine.sync
            if (sync != null) sync.retry(m.clientId) else runCatching { journal.updateSync(m.clientId) { it.copy(failure = null) } }
        }
        reload()
    }

    // ---- a group the server no longer has ----

    /**
     * The server no longer has this group (it answered 404 for it: the office deleted it after this phone started on it).
     * Nothing is lost: [uploadToNewGroupWithSameReference].
     */
    public val isNoLongerInTimbereye: Boolean
        get() {
            val unsent = manifests.filter { it.state == ScanState.CAPTURED || it.state == ScanState.SYNCING }
            if (unsent.any { f -> f.sync.failure.let { it != null && isGroupGone(it.code, it.step) } }) return true
            val f = engine.outbox?.all()?.get(localId) ?: return false
            fun gone(x: OutboxFailure?) = x != null && x.permanent && x.code == "resource_missing"
            return f.photos.any { it.status != OutboxPhotoStatus.CONFIRMED && it.removedAt == null && gone(it.failure) } ||
                (f.weight != null && f.weight.sentAt == null && gone(f.weight.failure))
        }

    /** Whether this phone may start a group itself (a capture token, limited to the groups it was made for, may not). */
    public val mayStartGroups: Boolean get() = engine.owner?.kind != "capture_token"

    /**
     * The way out of [TimbereyeProblem.GroupNoLongerInTimbereye]: opens a new group with the same reference (else its name),
     * kind, name, product and species and length, through the route New group uses (`POST /groups/open`, `existing: new`),
     * under a key of its own; then the scans, photos and weight still on this phone go to it under new idempotency keys.
     * Nothing captured changes and nothing is sent twice.
     */
    public suspend fun uploadToNewGroupWithSameReference(): Unit = withContext(Dispatchers.IO) {
        val journal = engine.journal ?: return@withContext
        val ref = listOf(reference, name, id).firstOrNull { !it.isNullOrBlank() }?.trim() ?: title
        engine.openAgainByReference(localId, ref, kind, name, spec, product)
        reload()
        for (m in manifests) if (m.state == ScanState.CAPTURED || m.state == ScanState.SYNCING) {
            runCatching { journal.regroup(m.clientId) }
            val sync = engine.sync
            if (sync != null) sync.retry(m.clientId) else runCatching { journal.updateSync(m.clientId) { it.copy(failure = null) } }
        }
        engine.outbox?.let { o ->
            if (o.all().containsKey(localId)) runCatching {
                o.update(localId) { f ->
                    f.copy(
                        keyEpoch = (f.keyEpoch ?: 0) + 1,
                        photos = f.photos.map {
                            if (it.status == OutboxPhotoStatus.CONFIRMED || it.removedAt != null) it
                            else it.copy(status = OutboxPhotoStatus.PENDING, serverId = null, generation = null, failure = null, attempts = null, nextAttemptAt = null)
                        },
                        weight = f.weight?.let { w -> if (w.sentAt != null) w else w.copy(failure = null, attempts = null, nextAttemptAt = null, ticketImageId = null) },
                    )
                }
            }
            engine.outboxChanged()
        }
        engine.kickOutbox()
        reload()
    }

    // ---- a species no longer on the organisation's list ----

    /** The species the server refused as no longer on the organisation's list (400 `species_unknown`); null when none was. */
    public val speciesNotOnList: String?
        get() {
            record.refusedSpecies?.let { return it }
            for (m in manifests) {
                if (m.state != ScanState.CAPTURED && m.state != ScanState.SYNCING) continue
                val f = m.sync.failure ?: continue
                if (isSpeciesRefusal(f.code, f.message)) return refusedSpeciesCode(f.message) ?: spec.species
            }
            return null
        }

    /**
     * The way out of [TimbereyeProblem.SpeciesNotOnList]: [species] (from the organisation's list) takes the refused one's
     * place on the group's spec and on every log of this group still on the phone that carries it (each noting the species
     * it replaced, `metadata.species_replaced`); then the refused uploads go again under new idempotency keys. Measurements,
     * lengths and photos are untouched; uploaded logs keep theirs.
     */
    public suspend fun chooseAnotherSpecies(species: String): Unit = withContext(Dispatchers.IO) {
        val old = speciesNotOnList
        engine.update(localId) { r ->
            val d = r.openDefaults
            if (r.groupId == null && d != null && (old == null || d.species == old)) {
                // The group's open carried it: the open goes again with the new species, under a key of its own.
                r.copy(refusedSpecies = null, openDefaults = d.copy(species = species), reopenCount = (r.reopenCount ?: 0) + 1)
            } else {
                r.copy(refusedSpecies = null)
            }
        }
        spec = spec.copy(species = species)
        val journal = engine.journal ?: return@withContext
        reload()
        if (old != null) for (m in manifests) if (m.state == ScanState.CAPTURED || m.state == ScanState.SYNCING) {
            runCatching { journal.replaceSpecies(m.clientId, old, species) }
        }
        reload()
        for (m in manifests) {
            val f = m.sync.failure ?: continue
            if (!isSpeciesRefusal(f.code, f.message)) continue
            val sync = engine.sync
            if (sync != null) sync.retry(m.clientId) else runCatching { journal.updateSync(m.clientId) { it.copy(failure = null) } }
        }
        engine.pushPendingSpecs()
        engine.kickOutbox()
        reload()
    }

    internal fun retryUploadsBlocking() {
        // Never what was kept from test mode: it is not uploaded with this sign-in.
        for (m in manifests) m.sync.failure?.let { f -> if (f.code != TestModeKept.FAILURE_CODE) engine.sync?.retry(m.clientId) }
        engine.outbox?.let { o ->
            runCatching {
                o.update(localId) { f ->
                    f.copy(
                        photos = f.photos.map { it.copy(failure = null, nextAttemptAt = null, attempts = null) },
                        weight = f.weight?.copy(failure = null, nextAttemptAt = null, attempts = null),
                    )
                }
            }
            engine.kickOutbox()
        }
        if (id != null) engine.loadServerGroup(this)
        reload()
    }

    // ---- photos (GroupOutbox.kt): any time, without a scan ----

    /**
     * The group's photos, oldest first: those taken on this phone (until removed) and, after [refreshPhotos], those
     * added elsewhere (another phone, the office, your system). Scan frames are not included.
     */
    public val groupPhotos: List<GroupPhoto>
        get() {
            val outbox = engine.outbox
            val local = outbox?.file(localId)?.photos.orEmpty()
            val server = engine.serverPhotos(localId)
            val byServerId = server.associateBy { it.id }
            val out = ArrayList<Pair<Long, GroupPhoto>>()
            val shown = HashSet<String>()
            for (p in local) {
                if (p.removeRequestedAt != null || p.removedAt != null) continue
                val remote = p.serverId?.let { byServerId[it] }
                val file = if (p.localDeletedAt == null) outbox?.photoFile(localId, p.clientId) else null
                out += p.addedAt to GroupPhoto(
                    p.clientId, p.serverId, GroupPhotoKind(p.kind), p.caption, p.width, p.height, file, remote?.downloadUrl, p.takenAt,
                    Contributor.ThisPhone, state(p), canRemove = true,
                )
                p.serverId?.let { shown += it }
                shown += p.clientId
            }
            val removedHere = local.filter { it.removeRequestedAt != null || it.removedAt != null }.mapNotNull { it.serverId }.toSet()
            for (img in server) {
                if (img.id in shown || (img.clientId != null && img.clientId in shown) || img.id in removedHere) continue
                if (img.kind == GroupPhotoKind.Frame.raw || img.status == "pending_upload") continue
                val by = engine.contributor(img.capturedBy)
                out += (img.createdAtMillis ?: img.capturedAtMillis ?: 0L) to GroupPhoto(
                    img.id, img.id, GroupPhotoKind(img.kind ?: "other"), img.caption, img.width, img.height, null, img.downloadUrl,
                    img.capturedAtMillis ?: img.createdAtMillis, by, UploadState.Uploaded, canRemove = by == Contributor.ThisPhone,
                )
            }
            return out.sortedBy { it.first }.map { it.second }
        }

    private fun state(p: OutboxPhoto): UploadState {
        if (p.status == OutboxPhotoStatus.CONFIRMED) return UploadState.Uploaded
        val f = p.failure
        if (f != null && f.permanent) return UploadState.NeedsAttention(if (f.code == "local_image_missing") "The photo is no longer on this phone" else "Upload stopped: ${f.message}")
        if (engine.outboxSending == p.clientId) return UploadState.Uploading
        return UploadState.OnThisPhone
    }

    /**
     * Adds a photo to the group: saved on this phone at once (a JPEG; its first bytes must be FF D8 FF), uploaded when
     * the group is on the server and there is signal. Works offline and while scanning; never waits for, or holds up,
     * the logs' uploads. Returns the photo as the strip shows it. Throws [PhotoProblem] or [TimbereyeProblem]'s storage lines as an exception.
     */
    public suspend fun addPhoto(jpeg: ByteArray, kind: GroupPhotoKind = GroupPhotoKind.Overview, caption: String? = null, takenAtMillis: Long? = null): GroupPhoto =
        withContext(Dispatchers.IO) { addPhotoBlocking(jpeg, kind, caption, takenAtMillis ?: engine.clock()) }

    internal fun addPhotoBlocking(jpeg: ByteArray, kind: GroupPhotoKind, caption: String?, takenAtMillis: Long): GroupPhoto {
        val outbox = engine.outbox ?: throw PhotoProblem(engine.storageProblem?.message ?: "Photos cannot be saved on this phone.")
        val free = engine.environment.freeBytes()
        if (free != null && !FrontEngine.STORAGE.canWrite(free, jpeg.size.toLong())) throw PhotoProblem(TimbereyeProblem.StorageFull.message)
        val (w, h) = Jpeg.uprightSize(jpeg) ?: throw PhotoProblem(PhotoProblem.NotAJpeg)
        val id = java.util.UUID.randomUUID().toString().lowercase()
        outbox.addPhoto(localId, id, jpeg, w, h, kind.raw, caption, takenAtMillis)
        engine.outboxChanged()
        engine.kickOutbox()
        return groupPhotos.first { it.id == id }
    }

    /**
     * Removes a photo this phone added ([GroupPhoto.canRemove]). One not uploaded yet is dropped from the phone; one on
     * the server is removed there (softly: the office can still see it was removed) once there is signal.
     */
    public fun removePhoto(id: String) {
        val outbox = engine.outbox ?: throw PhotoProblem(PhotoProblem.UnknownPhoto)
        val now = engine.clock()
        if (outbox.file(localId).photos.any { it.clientId == id }) {
            outbox.updatePhoto(localId, id) { it.copy(removeRequestedAt = it.removeRequestedAt ?: now) }
        } else {
            val img = engine.serverPhotos(localId).firstOrNull { it.id == id }
            if (img == null || engine.contributor(img.capturedBy) != Contributor.ThisPhone) throw PhotoProblem(PhotoProblem.NotYours)
            // Taken by this installation, its local record gone (retention): remember the removal in the outbox.
            outbox.update(localId) { f ->
                f.copy(
                    photos = f.photos + OutboxPhoto(
                        img.clientId ?: java.util.UUID.randomUUID().toString().lowercase(), img.kind ?: "other", img.caption, img.width ?: 0, img.height ?: 0,
                        0L, "", img.capturedAtMillis ?: now, img.createdAtMillis ?: now, serverId = img.id, status = OutboxPhotoStatus.CONFIRMED,
                        localDeletedAt = now, removeRequestedAt = now,
                    ),
                )
            }
        }
        engine.outboxChanged()
        engine.kickOutbox()
    }

    /** Reads the group's photos from the server (`GET /groups/{id}/images`): those added elsewhere, and fresh 15-minute links. Offline, the strip keeps what it had. */
    public suspend fun refreshPhotos(): Unit = withContext(Dispatchers.IO) {
        engine.refreshServerPhotos(this@LogGroup)
        if (id != null) engine.loadServerGroup(this@LogGroup)
        engine.kickOutbox()
    }

    // ---- the weighbridge ticket ----

    /**
     * The group's weighbridge ticket: the latest entry made on this phone until the server has it, else the server's
     * (`capture_group.weight`, read when the group loads). Null when there is none.
     */
    public val weight: GroupWeight?
        get() {
            val photos = engine.outbox?.file(localId)?.photos.orEmpty()
            fun photoId(server: String?): String? = server?.let { s -> photos.firstOrNull { it.serverId == s }?.clientId ?: s }
            val local = engine.outbox?.file(localId)?.weight
            fun localWeight(w: OutboxWeight, state: UploadState): GroupWeight {
                val unit = WeightUnit.of(w.unit) ?: WeightUnit.Kg
                return GroupWeight(
                    w.gross, w.tare, w.gross - w.tare, unit, (w.gross - w.tare) * unit.kilograms, w.ticketRef, w.weighedAt,
                    w.ticketPhotoClientId ?: w.ticketImageId, Contributor.ThisPhone, w.enteredAt, state,
                )
            }
            if (local != null && local.sentAt == null) {
                val f = local.failure
                val state = if (f != null && f.permanent) UploadState.NeedsAttention("Not saved on the server: ${f.message}")
                else if (engine.outboxSending == local.clientId) UploadState.Uploading else UploadState.OnThisPhone
                return localWeight(local, state)
            }
            record.serverWeight?.let { s ->
                val unit = WeightUnit.of(s.enteredUnit) ?: WeightUnit.Kg
                val k = unit.kilograms
                return GroupWeight(
                    s.enteredGross ?: s.grossKg?.div(k), s.enteredTare ?: s.tareKg?.div(k), s.enteredNet ?: s.netKg?.div(k), unit, s.netKg, s.ticketRef,
                    s.weighedAt, photoId(s.ticketImageId), engine.contributor(s.enteredBy), s.enteredAt, UploadState.Uploaded,
                )
            }
            return local?.let { localWeight(it, UploadState.Uploaded) }
        }

    /**
     * Records the group's weighbridge ticket: saved on this phone at once, sent (`PUT /groups/{id}/weight`) when the
     * group is on the server, after the ticket's photo has uploaded so its id goes with it. A new entry replaces the
     * previous one (the latest entry wins). Throws [WeightProblem] before saving anything when the numbers cannot be a ticket.
     */
    public fun setWeight(entry: WeightEntry) {
        if (!entry.gross.isFinite() || !entry.tare.isFinite() || entry.gross < 0 || entry.tare < 0) throw WeightProblem.NotAWeight
        if (entry.tare > entry.gross) throw WeightProblem.TareAboveGross
        val outbox = engine.outbox ?: throw PhotoProblem("The weight cannot be saved on this phone.")
        val photos = outbox.file(localId).photos
        var localPhoto: String? = null
        var serverImage: String? = null
        entry.ticketPhotoId?.let { id ->
            val p = photos.firstOrNull { it.clientId == id }
            if (p != null) {
                if (p.status == OutboxPhotoStatus.CONFIRMED && p.serverId != null) serverImage = p.serverId else localPhoto = id
            } else {
                serverImage = id
            }
        }
        val w = OutboxWeight(
            java.util.UUID.randomUUID().toString().lowercase(), entry.gross, entry.tare, entry.unit.raw, entry.ticketRef, entry.weighedAtMillis,
            localPhoto, serverImage, engine.clock(),
        )
        outbox.update(localId) { it.copy(weight = w) }
        engine.outboxChanged()
        engine.kickOutbox()
    }

    // ---- corrections ----

    /**
     * Changes one log's species, length or grade while it is still on the phone ([ScannedLog.isEditable]).
     * Diameters cannot be edited. False when the log is no longer editable.
     */
    public suspend fun correct(logId: String, spec: LogSpec): Boolean = withContext(Dispatchers.IO) {
        val ok = active?.correct(logId, ItemAttributes(spec.species, spec.lengthM, spec.grade)) ?: false
        reload()
        ok
    }

    /** Removes one log while it is still on the phone ([ScannedLog.isEditable]). False when it is no longer editable. */
    public suspend fun discard(logId: String): Boolean = withContext(Dispatchers.IO) {
        val ok = active?.discard(logId) ?: false
        reload()
        ok
    }

    // ---- journal ----

    /** First load: reads the journal, and hands to upload any scanning left open by a killed app (its logs are kept). */
    internal fun load() {
        synchronized(this) {
            if (isLoaded) return
            val journal = engine.journal ?: return
            for (m in journal.scans().filter(::mine)) {
                if (m.isEnded || m.state != ScanState.CAPTURED || m.clientId == active?.scanId) continue
                if (m.items.isEmpty() && m.images.isEmpty() && m.observations.isEmpty()) runCatching { journal.deleteScan(m.clientId) }
                else if (runCatching { journal.endScan(m.clientId) }.isSuccess) engine.sync?.kick()
            }
            isLoaded = true
        }
        reload()
        if (id != null) engine.loadServerGroup(this)
        val pending = record.pendingSpec
        if (currentSpec.isEmpty && pending != null) {
            adoptQuietly(pending)
        } else if (currentSpec.isEmpty) {
            manifests.lastOrNull { it.items.isNotEmpty() }?.let { last ->
                val a = last.items.last().attributes
                adoptQuietly(LogSpec(a.lengthM ?: last.scan.attributes.lengthM, a.species ?: last.scan.attributes.species, a.grade ?: last.scan.attributes.grade))
            }
        }
    }

    private fun adoptQuietly(s: LogSpec) {
        suppressSpecPush = true
        try {
            spec = s
        } finally {
            suppressSpecPush = false
        }
    }

    /** Re-reads the group's scans from the journal (after a capture). */
    @InternalTimbereyeApi
    public fun reload() {
        val journal = engine.journal ?: return
        manifests = journal.scans().filter(::mine)
        bump()
    }

    // ---- passes (one camera run in one mode = one journal scan) ----

    /** The attributes a new pass is opened with: the group's current spec is the scan's group spec and is written on every log. */
    @InternalTimbereyeApi
    public val attributes: ItemAttributes get() = ItemAttributes(currentSpec.species, currentSpec.lengthM, currentSpec.grade)

    internal fun applyPreset(options: ScannerOptions) {
        if (options.lockSpec || (currentSpec.isEmpty && !options.spec.isEmpty)) spec = options.spec
    }

    /** Starts a pass (ending a pass in another mode first). The pass's coordinator writes the scan. */
    @InternalTimbereyeApi
    public fun begin(pass: CapturePass) {
        load()
        // The camera never runs for logs without a species and a length: the server would refuse them.
        if (pass.mode.makesLogs && !currentSpec.hasSpeciesAndLength) throw SpecRequired(pass.mode)
        val current = active
        if (current != null && current !== pass) endPass()
        active = pass
        reload()
    }

    /** Ends the open pass: it is saved, then uploaded. */
    @InternalTimbereyeApi
    public fun endPass() {
        val a = active ?: return
        active = null
        a.end()
        reload()
    }

    @InternalTimbereyeApi
    public val activeMode: ScanMode? get() = active?.mode

    @InternalTimbereyeApi
    public val activePass: CapturePass? get() = active
}

/**
 * What to draw over a log's photo: the server's outline and lines once final, else the phone's own evidence (its
 * diameter lines, and the box they span). Display only; the journal's measurement is not touched.
 */
internal fun outline(x: com.timbereye.sync.JournalMeasurement, final: LogFinal?, tagged: Boolean): LogOutline {
    fun pt(a: List<Double>): OutlinePoint? = if (a.size >= 2) OutlinePoint(a[0], a[1]) else null
    val deviceLines = listOf(x.points.diameterOne, x.points.diameterTwo).map { l -> l.mapNotNull(::pt) }.filter { it.size == 2 }
    val serverLines = final?.diameterLines?.map { l -> l.mapNotNull(::pt) }?.filter { it.size == 2 }
    val perimeter = final?.perimeter?.mapNotNull(::pt)?.takeIf { it.size >= 3 }
    val lines = serverLines?.takeIf { it.isNotEmpty() } ?: deviceLines
    var box: OutlineBox? = null
    val all = deviceLines.flatten()
    if (perimeter == null && all.isNotEmpty()) {
        val xs = all.map { it.x }
        val ys = all.map { it.y }
        box = OutlineBox(xs.min(), ys.min(), xs.max() - xs.min(), ys.max() - ys.min())
    }
    return LogOutline(perimeter, box, lines, if (tagged) x.points.tagCorners.mapNotNull(::pt) else emptyList(), isFromServer = perimeter != null)
}

/** The log's photo reference: the device's two diameter lines' bounding box (upright space) and the uploaded image's server id. */
internal fun photoReference(x: com.timbereye.sync.JournalMeasurement, imageId: String?): LogPhotoReference? {
    val pts = listOf(x.points.diameterOne, x.points.diameterTwo).flatten().filter { it.size >= 2 }
    if (pts.isEmpty()) return null
    val xs = pts.map { it[0] }
    val ys = pts.map { it[1] }
    return LogPhotoReference(imageId, OutlineBox(xs.min(), ys.min(), xs.max() - xs.min(), ys.max() - ys.min()))
}

internal val ScanMethod.mode: ScanMode
    get() = when (this) {
        ScanMethod.AR_SCALE -> ScanMode.ArScale
        ScanMethod.QR_SCALE -> ScanMode.QrScale
        ScanMethod.QR_COUNT -> ScanMode.QrCount
        ScanMethod.PHOTO_COUNT -> ScanMode.PhotoCount
    }

/** A refusal of counted tags the server does not know, for want of the group's diameter class: 422 `assignment_required`. */
internal fun isDiameterClassRefusal(code: String?): Boolean = code == "assignment_required"

/** What a worker reads when the server refused an upload the phone cannot fix by itself: plain words for the refusals a worker can meet, else the server's sentence. */
internal fun plainWords(code: String?, step: String?, message: String): String = when {
    code == "item_move_not_allowed" -> "A tagged log here is in another group. Ask your office to move it to this group, then try uploading again."
    code == "group_not_allowed" -> "This phone may not add to this group. Ask your office to allow it, then try uploading again."
    else -> message
}

/** A refusal of a scanned tag whose log is in another group, naming it (a phone signed in to the app). */
internal fun isMoveRefusal(code: String?, details: Map<String, String>?): Boolean = code == "item_move_not_allowed" && details?.get("tag") != null

/** The server no longer has the scan's group (404 `resource_missing` creating the scan or opening the group). */
internal fun isGroupGone(code: String?, step: String?): Boolean = code == "resource_missing" && (step == "scan" || step == "group")

/** A species the server refused as not on the organisation's list: 400 `species_unknown`, or (an older server) its message. */
internal fun isSpeciesRefusal(code: String?, message: String?): Boolean = code == "species_unknown" || (message ?: "").startsWith("Unknown species code")

/** The code in the server's `Unknown species code "PIRA".`, if it names one. */
internal fun refusedSpeciesCode(message: String): String? = Regex("Unknown species code \"([^\"]+)\"").find(message)?.groupValues?.get(1)

/** A refusal of logs with no species or no length: 400 `spec_required`, or (an older server, and scans refused before it) its message. */
internal fun isSpecRefusal(code: String?, message: String?): Boolean =
    code == "spec_required" || (message ?: "").contains("needs a species and a length", ignoreCase = true)
