// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.api.ApiOptions
import com.timbereye.api.RetryPolicy
import com.timbereye.capture.ItemAttributes
import com.timbereye.capture.LocationFix
import com.timbereye.api.HttpTransport
import com.timbereye.api.TimbereyeApi
import com.timbereye.api.TimbereyeApiException
import com.timbereye.api.TokenProvider
import com.timbereye.device.StoragePolicy
import com.timbereye.json.Json
import com.timbereye.sync.FailureKind
import com.timbereye.sync.GroupOpenException
import com.timbereye.sync.GroupOpener
import com.timbereye.sync.Journal
import com.timbereye.sync.JournalGroupRef
import com.timbereye.sync.ScanState
import com.timbereye.sync.SyncEvent
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking

// The front door's engine (the front door specification): owns the groups, the credential, the key rights and the group calls,
// and composes the existing journal, sync engine and capture coordinator. It adds no measurement path.

/** Whether the app may use the camera. */
@InternalTimbereyeApi
public enum class CameraAccess { Granted, NotDetermined, Denied, Restricted }

/** What the phone can do. Injected so tests and previews can describe a phone that is not the one running. */
@InternalTimbereyeApi
public class DeviceEnvironment(
    public val hasCamera: Boolean = true,
    public val camera: () -> CameraAccess = { CameraAccess.Granted },
    /** Bytes free on the journal's volume, or null when unknown (the guard then does nothing). */
    public val freeBytes: () -> Long? = { null },
    public val isOnline: () -> Boolean = { true },
    public val appVersion: String? = null,
    /**
     * Whether the phone has a network at all (Wi-Fi or mobile data, validated or not), for telling "no signal" from "the
     * server did not answer". Null: [isOnline] decides.
     */
    public val hasNetwork: (() -> Boolean)? = null,
)

/** What the front asks of the platform's sync (WorkManager on Android, a direct engine in tests). */
@InternalTimbereyeApi
public interface SyncDriver {
    /** Clears a recorded failure (`SyncEngine.retryFailed`) and asks for a pass. */
    public fun retry(scanId: String)

    /** Asks for a pass soon. */
    public fun kick()
}

/** What the platform needs to build its sync engine for the configured credential. */
@InternalTimbereyeApi
public class Wiring(
    public val baseUrl: String,
    public val headers: Map<String, String>,
    /** The transport, observed: every API answer reaches the engine. */
    public val transport: HttpTransport,
    public val tokenProvider: TokenProvider,
    public val groupOpener: GroupOpener,
)

/** A camera run in one mode: one journal scan, written by the existing `CaptureCoordinator`. */
@InternalTimbereyeApi
public interface CapturePass {
    public val mode: ScanMode

    /** The journal scan this pass writes, once opened. */
    public val scanId: String?

    /** Ends the scan in the journal (blocking), handing it to upload. */
    public fun end()

    /** The coordinator's correction of a measured log's species, length or grade (blocking). True when journalled. */
    public fun correct(logId: String, attributes: ItemAttributes): Boolean

    /** The coordinator's discard of a measured log (blocking). True when journalled. */
    public fun discard(logId: String): Boolean
}

@InternalTimbereyeApi
public class FrontEngine(
    /** Holds `Groups/` (next to the journal), `credential-owner.json`, `last-organisation` and `open-groups.json`. */
    internal val baseDirectory: File,
    /** Opens (and recovers) the journal; called once, on first use, off the main thread when the platform warms it up. */
    private val openJournal: () -> Journal,
    public val environment: DeviceEnvironment,
    internal val clock: () -> Long = { System.currentTimeMillis() },
    /** Network calls and loads. Tests pass a direct executor. */
    internal val background: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "timbereye-front").apply { isDaemon = true } },
    /** The photo and weight outbox's own uploader thread (never the scans' sync, never [background]). Tests pass a direct executor. */
    outboxExecutor: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "timbereye-outbox").apply { isDaemon = true } },
    /**
     * The demo's engine (DemoEngine.kt): its own throwaway directory and journal, never configured, so it has no
     * credential, no API client and no sync; what is scanned stays in its journal and is deleted with it.
     */
    public val isDemo: Boolean = false,
) {
    private val lock = Any()
    internal val store: GroupStore?

    @Volatile
    private var journalError: String? = null

    /** The journal, opened on first use; null when it cannot be opened (then nothing is ever counted). */
    public val journal: Journal? by lazy {
        try {
            openJournal()
        } catch (e: Exception) {
            journalError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    @Volatile
    private var groupsProblem: TimbereyeProblem? = null

    public val storageProblem: TimbereyeProblem?
        get() {
            if (journal == null) return TimbereyeProblem.Storage("Scans cannot be saved on this phone: $journalError")
            return groupsProblem
        }

    /** The account-level answer the server last gave (key refused, live mode off, app not allowed, daily limit); cleared by the next success. */
    @Volatile
    public var credentialProblem: TimbereyeProblem? = null
        private set

    @Volatile
    public var detector: DetectorStatus = DetectorStatus.Off
        private set

    @Volatile
    internal var rights: KeyRights = KeyRights()
        private set

    @Volatile
    private var backend: CaptureBackend? = null
    @Volatile
    private var driver: SyncDriver? = null
    private val groups = HashMap<String, LogGroup>()
    private val pushing = HashSet<String>()
    /** The server's answer of the last [lookupGroup] per kind and reference, for [group] with `existing = Continue`. */
    private val serverMatches = HashMap<String, GroupMatch>()

    /** What sync last reported per scan (from its events): uploading, refused credential, no network. */
    internal enum class Activity { SYNCING, AUTH, NETWORK, BACKOFF }

    private val activity = HashMap<String, Activity>()

    // ---- worker sign-in state (WorkerSignInEngine.kt) ----

    /** The worker's device sign-in, when the app is configured with one. */
    @Volatile
    public var deviceSignIn: DeviceSignIn? = null
        internal set

    /** The server refused the device sign-in (401): the office signed the phone out or removed the person. */
    @Volatile
    public var deviceSignInRefused: Boolean = false
        internal set

    /** Who the logs on the phone belong to (the credential last configured), `credential-owner.json`. */
    @Volatile
    internal var owner: CredentialOwner? = runCatching { CredentialOwner.fromJson(File(baseDirectory, "credential-owner.json").readText()) }.getOrNull()

    /** How to sign a worker in, from `configureForWorkerSignIn`; null for an app that does not. */
    @Volatile
    internal var signInSetup: WorkerSignInSetup? = null

    /** The current credential's client without retries, for the reads a screen waits on (list, rights, final values, sign out). */
    @Volatile
    internal var api: TimbereyeApi? = null

    /** Final values the server reported for logs of this phone's scans: scan client id -> item client id. Display only. */
    @Volatile
    internal var finals: Map<String, Map<String, LogFinal>> = LogFinal.load(File(baseDirectory, "Groups/finals.json"))
    internal val finalsChecks = HashMap<String, FinalsCheck>()

    /** What is still on the phone (`Timbereye.uploads`), refreshed on every sync event. */
    @Volatile
    public var uploads: UploadSummary = UploadSummary()
        internal set

    private val frontRevision = MutableStateFlow(0L)

    /** Moves whenever the sign-in, the uploads summary, the rights or a credential problem may have changed. */
    public val changes: StateFlow<Long> = frontRevision.asStateFlow()

    /** Photos and weights taken without a scan, per group (GroupOutbox.kt). Separate from the journal and the scans' sync engine. */
    internal val outbox: GroupOutboxStore? = try {
        GroupOutboxStore(File(baseDirectory, "Groups/Outbox"), clock)
    } catch (_: Exception) {
        null
    }

    internal val outboxUploader: GroupOutboxUploader = GroupOutboxUploader(this, outboxExecutor)

    /** The outbox item being sent now. */
    internal val outboxSending: String? get() = outboxUploader.sending

    /** The transport of the current credential, for the outbox's uploads to session URIs (no credential is sent there). */
    @Volatile
    internal var uploadTransport: HttpTransport? = null
        private set

    /** Where this installation's id is kept, once configured (to tell this phone's photos from another phone's). */
    @Volatile
    internal var installationDirectory: File? = null

    /** What this phone made in test mode and kept when the worker signed in again after go-live (TestModeScans.kt). */
    @Volatile
    internal var testModeKept: TestModeKept? = TestModeKept.load(baseDirectory)

    /** Each group's photos as the server last listed them (`GET /groups/{id}/images`), by local group id. */
    private val serverPhotos = HashMap<String, List<com.timbereye.api.GroupImageResponse>>()

    /** Each group's bundles and units as the server last listed them (GroupContents.kt), by group id. Display only. */
    internal val contents: GroupContentsCache = GroupContentsCache()

    /** The account's species catalogue as last read (`species.json`). */
    @Volatile
    public var species: List<SpeciesChoice> = SpeciesChoice.load(File(baseDirectory, "species.json"))
        internal set

    init {
        store = try {
            GroupStore(File(baseDirectory, "Groups"))
        } catch (e: Exception) {
            groupsProblem = TimbereyeProblem.Storage("Groups cannot be saved on this phone: ${e.message}")
            null
        }
        rights = store?.rights ?: KeyRights()
    }

    public val isConfigured: Boolean get() = backend != null

    /** Below the reserve: captures are refused until space is freed. */
    public val isStorageFull: Boolean get() = environment.freeBytes()?.let { it < STORAGE.reserveBytes } ?: false

    /** Below the warning line: still capturing. */
    public val isStorageLow: Boolean get() = environment.freeBytes()?.let { it < STORAGE.lowBytes } ?: false

    // ---- credentials ----

    /**
     * A publishable key: refused on the device when it is not one ([TimbereyeProblem.InvalidKey], no request
     * is made); otherwise every API request carries it as `Authorization: Bearer`, plus
     * `Timbereye-Installation-Id` and `Timbereye-App-Id`. Returns what the platform's sync needs, or null.
     */
    public fun configure(
        publishableKey: String,
        baseUrl: String,
        transport: HttpTransport,
        installationDirectory: File,
        appId: String?,
        options: ApiOptions = ApiOptions(),
    ): Wiring? {
        val key = publishableKey.trim()
        Credentials.validate(key)?.let { p ->
            synchronized(lock) {
                credentialProblem = p
                backend = null
                api = null
            }
            changed()
            return null
        }
        deviceSignIn = null
        recordOwner(CredentialOwner("publishable"))
        this.installationDirectory = installationDirectory
        return connect(Credentials.keyId(key), baseUrl, keyHeaders(installationDirectory, appId), transport, TokenProvider { key }, options)
    }

    internal fun keyHeaders(installationDirectory: File, appId: String?): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["Timbereye-Installation-Id"] = InstallationId.load(installationDirectory)
        if (!appId.isNullOrEmpty()) headers["Timbereye-App-Id"] = appId
        return headers
    }

    /**
     * A worker's device sign-in (`te_<mode>_ds_…`): on the wire exactly a publishable key (Bearer, the installation
     * and app headers), plus the list of open groups. Most apps use the sign-in calls, which call this.
     */
    public fun configure(signIn: DeviceSignIn, transport: HttpTransport, installationDirectory: File, appId: String?, options: ApiOptions = ApiOptions()): Wiring {
        deviceSignIn = signIn
        deviceSignInRefused = false
        lastOrganisationId = signIn.organisation.id
        recordOwner(signIn.owner)
        this.installationDirectory = installationDirectory
        val secret = signIn.secret
        return connect(Credentials.keyId(secret), signIn.baseUrl, keyHeaders(installationDirectory, appId), transport, TokenProvider { secret }, options)
    }

    internal fun recordOwner(o: CredentialOwner) {
        if (o == owner) return
        owner = o
        runCatching {
            baseDirectory.mkdirs()
            val f = File(baseDirectory, "credential-owner.json")
            val temp = File(baseDirectory, "credential-owner.json.tmp-${UUID.randomUUID()}")
            temp.writeText(o.toJson())
            if (!temp.renameTo(f)) temp.delete()
        }
    }

    /** The organisation chosen last on this phone (kept after sign-out, so the chooser is asked once). */
    internal var lastOrganisationId: String?
        get() = runCatching { File(baseDirectory, "last-organisation").readText().trim() }.getOrNull()?.ifEmpty { null }
        set(v) {
            val f = File(baseDirectory, "last-organisation")
            runCatching { if (v == null) f.delete() else { baseDirectory.mkdirs(); f.writeText(v) } }
        }

    /** Stops uploading and forgets the credential (signing out). Scans on the phone are kept. */
    internal fun deconfigure() {
        synchronized(lock) {
            backend = null
            api = null
            uploadTransport = null
            credentialProblem = TimbereyeProblem.NotConfigured
            activity.clear()
        }
        changed()
    }

    /** Capture tokens from the app's own server: [provider] is asked when a token is needed and again after a 401. */
    public fun configure(provider: suspend () -> String, baseUrl: String, transport: HttpTransport, options: ApiOptions = ApiOptions()): Wiring {
        val tp = TokenProvider {
            try {
                runBlocking { provider() }
            } catch (e: TimbereyeApiException.Api) {
                if (e.status == 401 || e.status == 403) observe(e.status, e.code)
                throw e
            }
        }
        deviceSignIn = null
        recordOwner(CredentialOwner("capture_token"))
        return connect("token-provider", baseUrl, headers = emptyMap(), transport, tp, options)
    }

    private fun connect(keyId: String, baseUrl: String, headers: Map<String, String>, transport: HttpTransport, tp: TokenProvider, options: ApiOptions): Wiring {
        // Test-mode work kept on the phone is marked before any sync runs, so no other sign-in ever sends it.
        markTestModeKept()
        val observed = ObservingTransport(transport, baseUrl) { status, code -> observe(status, code) }
        val api = TimbereyeApi(observed, tp, options.copy(baseUrl = baseUrl, headers = headers))
        synchronized(lock) {
            credentialProblem = null
            if (rights.keyId != keyId) setRights(KeyRights(keyId = keyId))
            backend = LiveBackend(api)
            uploadTransport = observed
            this.api = TimbereyeApi(observed, tp, options.copy(baseUrl = baseUrl, headers = headers, retry = RetryPolicy(maxRetries = 0)))
        }
        return Wiring(baseUrl, headers, observed, tp, GroupOpener { ref, defaults, epoch -> openForSync(ref, epoch, LogSpec(defaults.lengthM, defaults.species, defaults.grade)) })
    }

    /** For tests: a backend without HTTP. */
    internal fun install(b: CaptureBackend) {
        synchronized(lock) { backend = b; credentialProblem = null }
    }

    /** Connects the platform's sync; spec pushes and timed retries start. */
    public fun attach(d: SyncDriver) {
        driver = d
        changed()
        service()
    }

    /** Every API answer passes here: account-level refusals become the credential problem; a success clears it. */
    internal fun observe(status: Int, code: String?) {
        val before = credentialProblem
        synchronized(lock) {
            if (status in 200..299) {
                val p = credentialProblem
                if (p != null && p != TimbereyeProblem.NotConfigured && p !is TimbereyeProblem.InvalidKey && !deviceSignInRefused) credentialProblem = null
            } else if (status == 401 && deviceSignIn != null) {
                // A device sign-in is long-lived: a 401 means the office signed the phone out. Logs stay on the phone.
                deviceSignInRefused = true
                credentialProblem = TimbereyeProblem.SignedOut
            } else {
                ServerAnswer(status, code).problem?.let { credentialProblem = it }
            }
        }
        if (before != credentialProblem) changed()
    }

    internal fun setRights(r: KeyRights) {
        rights = r
        runCatching { store?.saveRights(r) }
    }

    public fun setDetector(status: DetectorStatus) {
        detector = status
        changed()
    }

    /** How to load the detector again (set by the Android front when it starts a load); null: nothing to retry. */
    @Volatile
    public var detectorReloader: (() -> Unit)? = null

    /**
     * Loads the log detector again after it failed ([DetectorStatus.Unavailable]) or was not offered
     * ([DetectorStatus.NotPublished]), for a "Try again" or when signal returns. False, doing nothing, in any
     * other state (off, loading, downloading, ready) or before a load was ever started.
     */
    public fun retryDetector(): Boolean {
        val d = detector
        if (d !is DetectorStatus.Unavailable && d != DetectorStatus.NotPublished) return false
        val reload = detectorReloader ?: return false
        reload()
        return true
    }

    // ---- sync events ----

    /** Sync's events (on any thread): what each scan is doing, then a refresh of every group and the service. */
    public fun onSyncEvent(e: SyncEvent) {
        synchronized(lock) {
            when (e) {
                is SyncEvent.StateChanged -> if (e.to == ScanState.SYNCING) activity[e.scanId] = Activity.SYNCING else activity.remove(e.scanId)
                is SyncEvent.AttemptFailed -> activity[e.scanId] = when (e.kind) {
                    FailureKind.AUTH -> Activity.AUTH
                    FailureKind.NETWORK -> Activity.NETWORK
                    else -> Activity.BACKOFF
                }
                is SyncEvent.PermanentFailure -> activity.remove(e.scanId)
                else -> {}
            }
        }
        reloadGroups()
        refreshUploads()
        service()
    }

    internal val isUploading: Boolean get() = synchronized(lock) { activity.values.any { it == Activity.SYNCING } }

    internal fun activity(scanId: String): Activity? = synchronized(lock) { activity[scanId] }

    // ---- groups ----

    /**
     * A group opened by reference. [existing] says which: [ExistingGroupChoice.Continue] the newest group with this
     * reference (this phone's newest record, or the server's group from the last [lookupGroup]); [ExistingGroupChoice.New]
     * always a new group; [ExistingGroupChoice.Auto] this phone's newest record when it was last active within 12 hours,
     * else a new record that the server opens with `existing: auto` (continuing a group that another phone used within
     * 12 hours of when this one was started).
     */
    public fun group(reference: String, name: String?, kind: GroupKind, existing: ExistingGroupChoice = ExistingGroupChoice.Auto): LogGroup {
        val local = store?.forReference(kind.raw, reference)?.firstOrNull()
        val now = clock()
        val chosen: GroupRecord? = when (existing) {
            ExistingGroupChoice.New -> null
            ExistingGroupChoice.Auto -> local?.takeIf { now - lastActivity(it) <= CONTINUE_WINDOW_MILLIS }
            ExistingGroupChoice.Continue -> {
                val server = synchronized(lock) { serverMatches[matchKey(kind, reference)] }
                when {
                    local == null -> null
                    server == null || server.groupId == local.groupId || lastActivity(local) >= server.lastActivityAtMillis -> local
                    else -> null
                }
            }
        }
        if (chosen != null) {
            val g = group(chosen)
            if (name != null && g.name != name) g.rename(name)
            return g
        }
        val server = if (existing == ExistingGroupChoice.Continue) synchronized(lock) { serverMatches[matchKey(kind, reference)] } else null
        val r = GroupRecord(
            UUID.randomUUID().toString().lowercase(), kind.raw, reference, name, createdAt = now,
            groupId = server?.groupId, serverName = server?.name,
            openExisting = if (server != null) null else existing.wire, startedAt = if (server != null) null else now,
        )
        save(r)
        return group(r)
    }

    /**
     * The group a reference already has, for the worker to choose between continuing it and starting a new one: the
     * server's newest group with this kind and reference (`GET /groups/lookup`; when there is signal), else this
     * phone's newest record of it. Null when neither knows one. [GroupMatch.suggestion] is the default: continue when
     * the group was last active (its last scan, else its creation) within 12 hours, else new. Blocking: call off the main thread.
     */
    public fun lookupGroup(reference: String, kind: GroupKind): GroupMatch? {
        val ref = reference.trim()
        if (ref.isEmpty()) return null
        val now = clock()
        val local = store?.forReference(kind.raw, ref)?.firstOrNull()
        val localMatch = local?.let { localMatch(it, now) }
        val answer = backend?.let { b -> runCatching { b.lookup(kind.raw, ref) }.getOrNull() }
        val g = answer?.group
        val match = if (g != null && (localMatch == null || local?.groupId == g.id || (g.lastScannedAtMillis ?: g.createdAtMillis ?: 0L) >= localMatch.lastActivityAtMillis)) {
            val same = localMatch != null && local?.groupId == g.id
            val lastScanned = listOfNotNull(g.lastScannedAtMillis, if (same) localMatch?.lastScannedAtMillis else null).maxOrNull()
            val activity = lastScanned ?: g.createdAtMillis ?: now
            val suggestion = if (answer.suggestion == "continue" || now - activity <= CONTINUE_WINDOW_MILLIS) ExistingGroupChoice.Continue else ExistingGroupChoice.New
            GroupMatch(
                groupId = g.id, reference = g.externalRef ?: ref, kind = GroupKind(g.kind ?: kind.raw), name = g.name ?: local?.name,
                pieces = maxOf(g.pieces, if (same) localMatch?.pieces ?: 0 else 0), lastScannedAtMillis = lastScanned, createdAtMillis = g.createdAtMillis,
                lastActivityAtMillis = activity, suggestion = suggestion, isFromServer = true,
            ).also { synchronized(lock) { serverMatches[matchKey(kind, ref)] = it } }
        } else {
            localMatch
        }
        return match
    }

    private fun matchKey(kind: GroupKind, reference: String): String = "${kind.raw}\u0000${reference.trim().lowercase()}"

    /** This record's last activity: its newest scan's start, else its creation. */
    internal fun lastActivity(r: GroupRecord): Long =
        journal?.scans()?.filter { it.scan.groupRef?.localId == r.id }?.maxOfOrNull { it.scan.startedAtMillis } ?: r.createdAt

    private fun localMatch(r: GroupRecord, now: Long): GroupMatch {
        val scans = journal?.scans().orEmpty().filter { it.scan.groupRef?.localId == r.id }
        val lastScanned = scans.maxOfOrNull { it.scan.startedAtMillis }
        val activity = lastScanned ?: r.createdAt
        return GroupMatch(
            groupId = r.groupId, reference = r.externalRef, kind = GroupKind(r.kind), name = r.name ?: r.serverName,
            pieces = scans.sumOf { it.items.size + it.observations.size }, lastScannedAtMillis = lastScanned, createdAtMillis = r.createdAt,
            lastActivityAtMillis = activity,
            suggestion = if (now - activity <= CONTINUE_WINDOW_MILLIS) ExistingGroupChoice.Continue else ExistingGroupChoice.New, isFromServer = false,
        )
    }

    /** The newest local record of this server group, or a new one bound to it. */
    public fun group(id: String): LogGroup {
        store?.all()?.filter { it.groupId == id }?.maxByOrNull { it.createdAt }?.let { return group(it) }
        // What the kept list knows of it (offline too): its product, and its spec so the scanner does not ask again.
        val listed = cachedOpenGroups()?.groups?.firstOrNull { it.id == id }
        val r = GroupRecord(UUID.randomUUID().toString().lowercase(), "", "", null, createdAt = clock(), groupId = id, serverProduct = listed?.product)
        save(r)
        val g = group(r)
        listed?.spec?.takeIf { !it.isEmpty }?.let(g::adoptServerSpec)
        return g
    }

    /** A group already on this phone by its device-local id (the Activity entry's result). */
    public fun groupByLocalId(localId: String): LogGroup? = store?.get(localId)?.let(::group)

    private fun group(r: GroupRecord): LogGroup {
        var created: LogGroup? = null
        val g = synchronized(lock) { groups.getOrPut(r.id) { LogGroup(r, this).also { created = it } } }
        created?.let { c -> background.execute { c.load() } }
        return g
    }

    internal fun record(localId: String): GroupRecord? = store?.get(localId)

    internal fun save(r: GroupRecord) {
        try {
            store?.save(r)
        } catch (e: Exception) {
            groupsProblem = TimbereyeProblem.Storage("A group could not be saved on this phone: ${e.message}")
        }
        synchronized(lock) { groups[r.id] }?.recordChanged(r)
    }

    internal fun update(localId: String, change: (GroupRecord) -> GroupRecord) {
        val r = synchronized(lock) { store?.get(localId)?.let(change) } ?: return
        save(r)
    }

    internal val sync: SyncDriver? get() = driver

    // ---- the group's lifetime on the server ----

    /** Sync's step 0b, wrapped so the opener throws only what sync classifies. */
    private fun openForSync(ref: JournalGroupRef, epoch: Int, defaults: LogSpec): String = try {
        openGroup(ref, epoch, defaults)
    } catch (e: TimbereyeApiException) {
        throw e
    } catch (e: GroupOpenException) {
        throw e
    } catch (e: Exception) {
        throw GroupOpenException("group_open_failed", permanent = false, message = e.message ?: e.javaClass.simpleName)
    }

    /**
     * The group of a scan, opened once with the key `<local_id>:open[:e<epoch>]` and the same body every time
     * (`open_defaults`, `existing` and `started_at`, fixed at the first attempt). A record from an SDK that sent no
     * `existing` keeps sending none.
     */
    internal fun openGroup(ref: JournalGroupRef, epoch: Int, defaults: LogSpec): String {
        val id = ref.localId
        val store = store
        val record = if (id != null && store != null) store[id] else null
        if (id == null || store == null || record == null) {
            throw GroupOpenException(GroupOpenException.UNRESOLVED, permanent = true, message = "The scan names no group on this phone")
        }
        record.groupId?.let { return it }
        val backend = backend ?: throw TimbereyeApiException.TokenUnavailable("Timbereye is not configured", null)
        val firstAttempt = record.openDefaults == null
        val body = record.openDefaults ?: defaults
        val existing = record.openExisting ?: if (firstAttempt) ExistingGroupChoice.Auto.wire else null
        val startedAt = record.startedAt ?: if (existing != null) record.createdAt else null
        val holds = if (firstAttempt) record.product?.api else record.openHolds
        val originPlace = if (firstAttempt) record.origin?.id else record.openOrigin
        if (firstAttempt || existing != record.openExisting || startedAt != record.startedAt) {
            update(id) { it.copy(openDefaults = body, openExisting = existing, startedAt = startedAt, openHolds = holds, openOrigin = originPlace) }
        }
        // A group opened again after the server lost it (or after its species was refused) has a key of its own,
        // `<local id>:n<count>:open`, shared by every scan (one group, never two), never an earlier one.
        val n = record.reopenCount
        val g = try {
            backend.openGroup(if (n == null) id else "$id:n$n", if (n == null) epoch else 0, record.kind, record.externalRef, record.name, body, existing, startedAt, holds, originPlace)
        } catch (e: TimbereyeApiException.Api) {
            // The species was taken off the organisation's list after it was chosen: the group's screen asks for another.
            if (isSpeciesRefusal(e.code, e.message)) update(id) { it.copy(refusedSpecies = body.species) }
            throw e
        }
        update(id) {
            it.copy(groupId = g.id, serverName = g.name, serverProduct = g.product, productPending = it.productPending && it.product != g.product,
                serverDiameterClassM = g.diameterClassM ?: it.serverDiameterClassM, serverOrigin = g.origin,
                // The open carried the tract (it applies when the open creates the group); a continued group with another gets it next.
                originPending = it.originPending && it.origin?.id != g.origin?.id)
        }
        pushPendingSpecs()
        pushPendingProducts()
        pushPendingOrigins()
        pushPendingDiameterClasses()
        return g.id
    }

    /** Sends what the worker chose to scan into a group (`holds`), once the group is on the server. Offline it stays queued. */
    internal fun pushPendingProducts() {
        val backend = backend ?: return
        val due = store?.all().orEmpty().filter { it.productPending && it.groupId != null }
        for (r in due) {
            val claimed = synchronized(lock) { pushing.add("p:" + r.id) }
            if (!claimed) continue
            background.execute {
                try {
                    val current = store?.get(r.id) ?: return@execute
                    val p = current.product ?: return@execute
                    val g = current.groupId ?: return@execute
                    try {
                        backend.updateGroupHolds(g, p.api)
                        update(r.id) { if (it.product == p) it.copy(productPending = false, serverProduct = p) else it }
                    } catch (e: TimbereyeApiException.Api) {
                        // Refused (an older server): the phone keeps its choice; a server problem is retried by the service timer.
                        if (e.status in 400..499 && e.status != 429) update(r.id) { it.copy(productPending = false) }
                    } catch (_: TimbereyeApiException) {
                        // offline: kept
                    }
                } finally {
                    synchronized(lock) { pushing.remove("p:" + r.id) }
                    changed()
                }
            }
        }
    }

    /**
     * Sends the diameter class the worker chose for a group's new tags (with the species and length the phone has), once
     * the group is on the server; then the counts the server refused for want of it go again. Offline it stays queued. A
     * key that may not change the spec keeps the refusal: the office sets it.
     */
    internal fun pushPendingDiameterClasses() {
        val backend = backend ?: return
        val due = store?.all().orEmpty().filter { it.pendingDiameterClassM != null && it.groupId != null }
        for (r in due) {
            val claimed = synchronized(lock) { pushing.add("d:" + r.id) }
            if (!claimed) continue
            background.execute {
                try {
                    val current = store?.get(r.id) ?: return@execute
                    val d = current.pendingDiameterClassM ?: return@execute
                    val g = current.groupId ?: return@execute
                    val spec = synchronized(lock) { groups[r.id] }?.spec ?: current.pendingSpec ?: LogSpec()
                    try {
                        backend.updateGroupDiameterClass(g, spec, d)
                        update(r.id) { (if (it.pendingDiameterClassM == d) it.copy(pendingDiameterClassM = null) else it).copy(serverDiameterClassM = d) }
                        if (rights.specWrite != true) setRights(rights.copy(specWrite = true))
                        synchronized(lock) { groups[r.id] }?.retryDiameterClassRefusals()
                    } catch (e: TimbereyeApiException.Api) {
                        if (e.status == 403 && e.code == "publishable_key_not_allowed") {
                            // A `spec: read` key: only the office can give the group a diameter class.
                            update(r.id) { it.copy(pendingDiameterClassM = null) }
                            setRights(rights.copy(specWrite = false))
                        } // else kept; retried by the service timer
                    } catch (_: TimbereyeApiException) {
                        // offline: kept; retried when there is signal
                    }
                } finally {
                    synchronized(lock) { pushing.remove("d:" + r.id) }
                    changed()
                }
            }
        }
    }

    /** Sends a spec the worker changed to the group (new logs only), once the group is on the server. Offline it stays queued. */
    internal fun pushPendingSpecs() {
        val backend = backend ?: return
        val due = store?.all().orEmpty().filter { it.pendingSpec != null && it.groupId != null }
        for (r in due) {
            val claimed = synchronized(lock) { pushing.add(r.id) }
            if (!claimed) continue
            background.execute {
                try {
                    val current = store?.get(r.id) ?: return@execute
                    val spec = current.pendingSpec ?: return@execute
                    val g = current.groupId ?: return@execute
                    try {
                        backend.updateGroupSpec(g, spec)
                        update(r.id) { if (it.pendingSpec == spec) it.copy(pendingSpec = null) else it }
                        if (rights.specWrite != true) setRights(rights.copy(specWrite = true))
                    } catch (e: TimbereyeApiException.Api) {
                        when {
                            e.status == 403 && e.code == "publishable_key_not_allowed" -> {
                                // A `spec: read` key: the group keeps its spec; the logs carry what the worker chose.
                                update(r.id) { it.copy(pendingSpec = null) }
                                setRights(rights.copy(specWrite = false))
                            }
                            isSpeciesRefusal(e.code, e.message) -> {
                                // No longer on the organisation's list: kept as the refusal until the worker chooses another.
                                update(r.id) { (if (it.pendingSpec == spec) it.copy(pendingSpec = null) else it).copy(refusedSpecies = spec.species) }
                            }
                            else -> {} // kept; retried by the service timer
                        }
                    } catch (_: TimbereyeApiException) {
                        // offline: kept; retried when there is signal
                    }
                } finally {
                    synchronized(lock) { pushing.remove(r.id) }
                    changed()
                }
            }
        }
    }

    /** Sends the tract a worker tied a load to, once the group is on the server. Offline it stays queued. */
    internal fun pushPendingOrigins() {
        val backend = backend ?: return
        val due = store?.all().orEmpty().filter { it.originPending && it.groupId != null }
        for (r in due) {
            val claimed = synchronized(lock) { pushing.add("o:" + r.id) }
            if (!claimed) continue
            background.execute {
                try {
                    val current = store?.get(r.id) ?: return@execute
                    val o = current.origin ?: return@execute
                    val g = current.groupId ?: return@execute
                    try {
                        val s = backend.updateGroupOrigin(g, o.id)
                        update(r.id) { if (it.origin?.id == o.id) it.copy(originPending = false, serverOrigin = s.origin ?: o) else it }
                    } catch (e: TimbereyeApiException.Api) {
                        // Refused (a publishable key, or the tract was deleted): the phone keeps its choice to show.
                        if (e.status in 400..499 && e.status != 429) update(r.id) { it.copy(originPending = false) }
                    } catch (_: TimbereyeApiException) {
                        // offline: kept
                    }
                } finally {
                    synchronized(lock) { pushing.remove("o:" + r.id) }
                    changed()
                }
            }
        }
    }

    // Tracts (the Timbereye origin specification)

    /** The organisation's tracts as last answered, kept on the phone for choosing offline, and the tract last used. */
    @Volatile private var knownTracts: List<Tract> = emptyList()

    @Volatile private var lastTract: Tract? = null
    private var tractsLoaded = false

    private val tractsFile: File? get() = store?.let { File(it.directory, "tracts.cache") }

    /**
     * The tracts a worker may tie a load to, and the one [fix] lies inside (asked of the server; offline, the last list with
     * no suggestion). Null when there are none to offer. Blocking: call off the main thread.
     */
    public fun tractChoices(fix: LocationFix?): TractChoices? {
        loadTracts()
        val backend = backend
        val answer = if (backend == null) null else try { backend.originChoices(fix) } catch (_: TimbereyeApiException) { null }
        if (answer != null) {
            knownTracts = answer.data.map { Tract(it.id, it.name) }
            saveTracts()
            return TractChoices(knownTracts, answer.suggestedPlaceId?.let { id -> knownTracts.firstOrNull { it.id == id } }, lastTract)
        }
        if (knownTracts.isEmpty() && lastTract == null) return null
        return TractChoices(knownTracts, null, lastTract)
    }

    internal fun rememberTract(tract: Tract) {
        loadTracts()
        lastTract = tract
        saveTracts()
    }

    private fun loadTracts() {
        if (tractsLoaded) return
        tractsLoaded = true
        val m = tractsFile?.takeIf { it.exists() }?.let { runCatching { Json.parse(it.readText()) as? Map<*, *> }.getOrNull() } ?: return
        knownTracts = (m["tracts"] as? List<*>).orEmpty().mapNotNull(Tract::of)
        lastTract = Tract.of(m["last"])
    }

    private fun saveTracts() {
        val file = tractsFile ?: return
        runCatching { file.writeText(Json.writeCompact(mapOf("tracts" to knownTracts.map { it.tree() }, "last" to lastTract?.tree()))) }
    }

    /**
     * The way out of a group the server no longer has (404): the record is opened again by its reference, as a new group
     * (`POST /groups/open`, `existing: new`) with the same kind, name, product (`holds`) and spec, under a key of its own.
     * The caller re-points the scans and the outbox at it.
     */
    internal fun openAgainByReference(localId: String, reference: String, kind: GroupKind, name: String?, spec: LogSpec, product: GroupProduct?) {
        update(localId) {
            it.copy(
                groupId = null, externalRef = reference, kind = it.kind.ifEmpty { kind.raw }, name = it.name ?: name,
                openExisting = ExistingGroupChoice.New.wire, openDefaults = spec, openHolds = product?.api, startedAt = clock(),
                reopenCount = (it.reopenCount ?: 0) + 1, productPending = false,
                openOrigin = it.origin?.id, originPending = false,
            )
        }
    }

    /** A group opened by id: its name and reference from the server, and its spec unless the worker set one. */
    internal fun loadServerGroup(g: LogGroup) {
        val backend = backend ?: return
        val id = g.id ?: return
        try {
            val s = backend.group(id)
            update(g.localId) {
                it.copy(serverName = s.name, serverRef = s.reference, serverKind = s.kind, serverWeight = s.weight?.let(::ServerWeight) ?: it.serverWeight,
                    serverProduct = s.product ?: it.serverProduct, serverDiameterClassM = s.diameterClassM, serverOrigin = s.origin)
            }
            if (!s.spec.isEmpty) g.adoptServerSpec(s.spec)
        } catch (_: TimbereyeApiException) {
            // Offline: the record keeps what it had.
        }
    }

    // ---- service: specs, and retries of failures that time or the office resolves ----

    /** Pushes queued specs and retries the failures that clear by themselves. After every sync event and once a minute. */
    public fun service() {
        if (backend == null) return
        pushPendingSpecs()
        pushPendingProducts()
        pushPendingDiameterClasses()
        retrySelfHealing()
        kickOutbox()
    }

    // ---- the photo and weight outbox (GroupOutbox.kt) ----

    /** Sends what the outboxes hold, when configured. Never waits for, nor holds up, the scans' uploads. */
    internal fun kickOutbox() {
        if (backend == null || api == null) return
        val o = outbox ?: return
        if (o.all().values.none { it.hasWork }) return
        outboxUploader.kick()
    }

    /** The outbox changed (an item was added, sent or refused): the groups and the status line follow. */
    internal fun outboxChanged() {
        refreshUploads()
        changed()
    }

    /** Who did it, from the server's `captured_by` / `entered_by` (this installation's id: `Timbereye-Installation-Id`). */
    internal fun contributor(c: com.timbereye.api.ActorRef?): Contributor {
        if (c == null) return Contributor.Unknown
        c.installationId?.let { i ->
            val mine = installationDirectory?.let { InstallationId.load(it) }
            return if (i == mine) Contributor.ThisPhone else Contributor.AnotherPhone
        }
        return when (c.type) {
            "user" -> Contributor.Office
            "key", "system" -> Contributor.YourSystem
            else -> Contributor.Unknown
        }
    }

    internal fun serverPhotos(localId: String): List<com.timbereye.api.GroupImageResponse> = synchronized(lock) { serverPhotos[localId].orEmpty() }

    /** Tests and the demo: the server's photos without a server. */
    internal fun setServerPhotos(localId: String, photos: List<com.timbereye.api.GroupImageResponse>) {
        synchronized(lock) { serverPhotos[localId] = photos }
        changed()
    }

    /** `GET /groups/{id}/images` for one group (display only). Offline, the strip keeps what it had. */
    internal fun refreshServerPhotos(g: LogGroup) {
        val api = api ?: return
        val id = g.id ?: return
        val all = try {
            api.allGroupImages(id)
        } catch (_: TimbereyeApiException) {
            return
        }
        setServerPhotos(g.localId, all.filter { it.removedAtMillis == null })
    }

    /** The account's species catalogue (`GET /species`, every page), kept on the phone; offline or refused, the last copy. */
    public fun refreshSpecies(): List<SpeciesChoice> {
        val api = api ?: return species
        val all = try {
            api.allSpecies().map { SpeciesChoice(it.code, it.tradeName ?: it.code) }.sortedBy { it.name.lowercase() }
        } catch (_: TimbereyeApiException) {
            return species
        }
        species = all
        runCatching { GroupOutboxStore.durableWrite(Json.write(all.map { mapOf("code" to it.code, "name" to it.name) }).toByteArray(), File(baseDirectory, "species.json")) }
        return all
    }

    /** The minute timer: [service], and a refused credential is asked for again (a revoked key stays refused). */
    public fun tick() {
        service()
        val auth = synchronized(lock) { activity.values.any { it == Activity.AUTH } }
        if (auth) driver?.kick()
    }

    private fun retrySelfHealing() {
        val journal = journal ?: return
        val d = driver ?: return
        val now = clock()
        for (m in journal.scans()) {
            val f = m.sync.failure ?: continue
            val wait = SELF_HEALING[f.code] ?: continue
            if (now - f.atMillis >= wait) d.retry(m.clientId)
        }
    }

    internal fun changed() {
        reloadGroups()
        bumpFront()
    }

    internal fun bumpFront() = frontRevision.update { it + 1 }

    private fun reloadGroups() {
        for (g in synchronized(lock) { groups.values.toList() }) g.reload()
    }

    internal companion object {
        /** The coordinator's own storage rule (`StoragePolicy`): the scanner's "storage full / low" lines use the same numbers. */
        val STORAGE: StoragePolicy = StoragePolicy()

        /**
         * Failure codes that are not the scan's fault and clear on their own or by an action elsewhere, with how
         * long to wait before trying again: a daily limit (hourly), and live mode or an app id being allowed (every 15 minutes).
         */
        val SELF_HEALING: Map<String, Long> = mapOf(
            "daily_cap_reached" to 3_600_000L, "live_mode_not_enabled" to 900_000L, "app_not_allowed" to 900_000L,
        )

        /** A group last active within this long is continued by default (12 hours). */
        const val CONTINUE_WINDOW_MILLIS: Long = 12 * 3_600_000L
    }
}
