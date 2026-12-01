// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import com.timbereye.api.HttpUrlConnectionTransport
import com.timbereye.api.ModelLoadResult
import com.timbereye.capture.LogDetector
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.android.AndroidConnectivity
import com.timbereye.capture.android.BitmapPixelBuffer
import com.timbereye.capture.android.TimbereyeAndroid
import com.timbereye.capture.android.TimbereyeConfig
import com.timbereye.capture.android.TraceRecorder
import com.timbereye.sync.SyncListener
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Configure once, in `Application.onCreate`, then scan:
 *
 * ```kotlin
 * Timbereye.configure(context, publishableKey = "te_test_pk_…")
 * TimbereyeScanner(groupId = "grp_7QxV3m")
 * ```
 *
 * It composes the existing modules and adds no measurement path: captures go through `CaptureCoordinator`,
 * saving through the journal, upload through the sync engine (WorkManager). See the front door specification.
 */
public object Timbereye {
    /** The production API. */
    public const val DEFAULT_BASE_URL: String = "https://api.timbereye.com/v1"

    @Volatile
    private var current: FrontEngine? = null
    private var listener: SyncListener? = null
    private var timer: ScheduledExecutorService? = null
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "timbereye-front-io").apply { isDaemon = true } }

    /**
     * Debug builds only: a recorder for device traces (one per scale capture, the device notes "Device traces"), for the
     * field verification protocol. Null (the default) records nothing. Not for production apps.
     */
    @InternalTimbereyeApi
    @Volatile
    public var traceRecorder: TraceRecorder? = null

    @Volatile
    internal var logDetector: LogDetector<BitmapPixelBuffer>? = null
        private set

    /**
     * Connects with a publishable key (`te_test_pk_…` or `te_live_pk_…`) from the developer console. Safe to
     * ship in an app. Calling again replaces the key; scans already on the phone are kept and upload with
     * the new key. A secret or restricted key is refused on the phone, before any request.
     */
    public fun configure(context: Context, publishableKey: String, baseUrl: String = DEFAULT_BASE_URL, detector: Detector = Detector.Off) {
        val ctx = context.applicationContext
        val e = engine(ctx)
        val wiring = e.configure(publishableKey, baseUrl, HttpUrlConnectionTransport(), installationDirectory(ctx), ctx.packageName)
        if (wiring == null) {
            TimbereyeAndroid.configure { null }
            return
        }
        install(ctx, e, wiring, detector)
    }

    /**
     * The stricter option: your server mints short-lived capture tokens with its secret key
     * (`POST /capture_tokens`), and [tokenProvider] fetches one. It is called when the SDK needs a token and
     * again after the server refuses one; nothing is stored on the phone.
     */
    public fun configure(context: Context, tokenProvider: suspend () -> String, baseUrl: String = DEFAULT_BASE_URL, detector: Detector = Detector.Off) {
        val ctx = context.applicationContext
        val e = engine(ctx)
        install(ctx, e, e.configure(tokenProvider, baseUrl, HttpUrlConnectionTransport()), detector)
    }

    // ---- worker sign-in (the front door specification) ----

    /**
     * For an app whose workers sign in (the Timbereye app): call once, in `Application.onCreate`. Returns the
     * device sign-in kept on this phone and connects with it, or null when nobody is signed in (show sign-in).
     * [baseUrl] and [detector] are also used for the sign-in that follows.
     */
    public fun configureForWorkerSignIn(context: Context, baseUrl: String = DEFAULT_BASE_URL, detector: Detector = Detector.Off): DeviceSignIn? {
        val ctx = context.applicationContext
        val e = engine(ctx)
        val setup = WorkerSignInSetup(
            baseUrl.trimEnd('/'), HttpUrlConnectionTransport(), installationDirectory(ctx), ctx.packageName, deviceLabel(),
            KeystoreSecretStore(File(installationDirectory(ctx), "device-sign-in")),
            connected = { w -> install(ctx, e, w, detector) },
            disconnected = { TimbereyeAndroid.configure { null } },
        )
        return e.configureForWorkerSignIn(setup)
    }

    /** Connects with a device sign-in your app keeps itself (most apps use [configureForWorkerSignIn] and the calls below). */
    public fun configure(context: Context, deviceSignIn: DeviceSignIn, detector: Detector = Detector.Off) {
        val ctx = context.applicationContext
        val e = engine(ctx)
        install(ctx, e, e.configure(deviceSignIn, HttpUrlConnectionTransport(), installationDirectory(ctx), ctx.packageName), detector)
    }

    /** Who is signed in, or null. */
    public val deviceSignIn: DeviceSignIn? get() = current?.deviceSignIn

    /** True once the server refused the device sign-in (the office signed the phone out or removed the person). Logs stay on the phone; show sign-in. */
    public val isSignedOutByServer: Boolean get() = current?.deviceSignInRefused == true

    /** Step 1: emails a 6-digit code to the address. Throws [SignInProblem]. */
    public suspend fun requestSignInCode(email: String): Unit = io { engine().requestSignInCode(email) }

    /**
     * Step 2: the code from the email. Signs in (kept on this phone), or asks which organisation. Throws [SignInProblem].
     * [offerNewOrganisation]: an email with no organisation answers [SignInStep.NoOrganisation] instead of [SignInProblem.NotOnATeam].
     */
    public suspend fun verifySignInCode(email: String, code: String, offerNewOrganisation: Boolean = false): SignInStep =
        io { engine().verifySignInCode(email, code, offerNewOrganisation) }

    /**
     * Step 3, for an email with no organisation: starts one in test mode with this person as its owner (what signing up on
     * the website does) and signs the phone in to it. Throws [SignInProblem].
     */
    public suspend fun startOrganisation(yourName: String, organisationName: String, offer: NewOrganisationOffer): SignInStep =
        io { engine().startOrganisation(yourName, organisationName, offer) }

    /** Step 2b: the organisation the worker picked; remembered on this phone. Throws [SignInProblem]. */
    public suspend fun chooseOrganisation(organisation: Organisation, choice: SignInChoice): DeviceSignIn = io { engine().chooseOrganisation(organisation, choice) }

    /** The app was opened from the sign-in email's link (`<scheme>://signed-in#…`; declare the scheme in an intent filter). */
    public fun isSignInLink(uri: Uri): Boolean = EmailLink.isSignInLink(uri.toString())

    /**
     * The worker tapped the link in the sign-in email on this phone. Signs in exactly as with the code, chooser
     * included; the link's tokens are handed to the server once and never kept. [SignInProblem.LinkDidNotWork]
     * for a link that was used, expired or asks for a second factor: show the code screen.
     */
    public suspend fun signInFromEmailLink(uri: Uri, offerNewOrganisation: Boolean = false): SignInStep =
        io { engine().signInFromEmailLink(uri.toString(), offerNewOrganisation) }

    /** Signs this phone out. Throws [SignOutRefused] while any log is still on the phone: nothing is lost by signing out. */
    public suspend fun signOut(): Unit = io { engine().signOut() }

    /**
     * The organisation went live while this phone was signed in to test mode: keeps what is not uploaded as "Made in test
     * mode" ([UploadSummary.madeInTestMode]; never uploaded, removed only by [removeTestModeScans]) and signs out, so the
     * worker signs in again (the same email, returned) and new work goes to live. Null unless signed in to test mode.
     */
    public suspend fun signInAgainKeepingTestScans(): String? = io { engine().signInAgainKeepingTestScans() }

    /** Deletes the work kept from test mode from this phone, only when the worker asks (with a confirmation). */
    public suspend fun removeTestModeScans(): Unit = io { engine().removeTestModeScans() }

    /** The groups waiting to be scanned, newest first, 50 a page (`GET /capture_groups`). Throws [OpenGroupsProblem]. */
    public suspend fun openGroups(search: String? = null, kind: GroupKind? = null, after: String? = null): OpenGroupsPage = io { engine().openGroups(search, kind, after) }

    /** The last unfiltered list fetched with signal, and when; null before the first. For when there is no signal. */
    public val lastOpenGroups: OpenGroupsPage? get() = current?.cachedOpenGroups()

    /** Where the logs on this phone are: the status line and per-group markers. Updated as uploads run. */
    public val uploads: UploadSummary get() = current?.uploads ?: UploadSummary()

    public suspend fun refreshUploads(): UploadSummary = io { current?.refreshUploads() ?: UploadSummary() }

    private val idle = MutableStateFlow(0L)

    /** Moves whenever [deviceSignIn], [isSignedOutByServer], [uploads] or [rights] may have changed: collect it to redraw. */
    public val changes: StateFlow<Long> get() = current?.changes ?: idle

    /** What the configured credential may do, read up front from `GET /account` (the scanner hides "Change" by it). */
    public val rights: CredentialRights get() = current?.credentialRights ?: CredentialRights(null, false, null)

    /** Reads the rights again now (the SDK reads them when configured and when a scanner appears). */
    public suspend fun refreshRights(): CredentialRights = io { current?.refreshKeyRights() ?: rights }

    /** What a group can hold in this organisation: logs, and lumber bundles and panel units when `GET /account` allows them. */
    public val products: List<GroupProduct> get() = rights.products

    /**
     * The group's lumber bundles and panel units, read now from the server (`GET /groups/{id}/packing_list` and their
     * photos), for display: tallied on another phone or in the office. Offline or refused: the last answer, or null.
     */
    public suspend fun groupContents(groupId: String): GroupContents? = io { current?.refreshGroupContents(groupId) }

    /** The server's printable packing list (HTML) for the group, to share; null offline or when refused. */
    public suspend fun packingListHtml(groupId: String): String? = io { current?.packingListHtml(groupId) }

    /** The server's packing list PDF for the group, made from its data now; null offline or when refused (the app draws its own). */
    public suspend fun packingListPdf(groupId: String): ByteArray? = io { current?.packingListPdf(groupId) }

    /** The group's bundles and units as last read, without asking the server. */
    public fun lastGroupContents(groupId: String): GroupContents? = current?.groupContents(groupId)

    /** Every group's bundles and units read so far (the list shows them on its rows). */
    public val knownGroupContents: List<GroupContents> get() = current?.knownGroupContents().orEmpty()

    // ---- the demo (the Timbereye app's "Try the demo") ----

    @Volatile
    private var demo: FrontEngine? = null

    private fun demoDirectory(ctx: Context): File = File(ctx.applicationContext.cacheDir, "TimbereyeDemo")

    /**
     * A demo engine (DemoEngine.kt): its own throwaway journal under the cache, never configured (no credential, no
     * uploads), so `TimbereyeDemoScanner` scans into it and never into this phone's real journal. The real engine is
     * left as it is. Not for production apps.
     */
    @InternalTimbereyeApi
    @Synchronized
    public fun startDemo(context: Context): FrontEngine {
        demo?.let { return it }
        val ctx = context.applicationContext
        val e = DemoEngine.create(demoDirectory(ctx), environment(ctx)) { dir -> com.timbereye.sync.Journal(dir, directorySync = com.timbereye.capture.android.OsDirectorySync) }
        demo = e
        return e
    }

    /** The demo engine while the demo is open, else null. */
    @InternalTimbereyeApi
    public val demoEngine: FrontEngine? get() = demo

    /** Leaving the demo: its engine is dropped and its directory (journal and all) deleted. */
    @InternalTimbereyeApi
    @Synchronized
    public fun endDemo(context: Context) {
        demo = null
        DemoEngine.remove(demoDirectory(context.applicationContext))
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    /** What the office sees on the Team page: "<maker> <model> · Android 15". */
    private fun deviceLabel(): String {
        val model = if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL else "${Build.MANUFACTURER} ${Build.MODEL}"
        return "$model · Android ${Build.VERSION.RELEASE}".take(100)
    }

    /**
     * The group with this Timbereye id (`grp_…`): the main path. Your backend creates the group (with your own
     * record id as its reference, and its spec) and passes the id to the app. The same id returns the same
     * group with its logs, also after the app was killed. Works offline.
     */
    public fun group(id: String): LogGroup = engine().group(id)

    /**
     * The shortcut: a group opened from the phone by your own reference, created on the server when there is
     * signal. Recommended: your own unique record id as [reference] and the container number as [name].
     * References are reused (a container ships many times), so [existing] says which group: [ExistingGroupChoice.Continue]
     * the newest group with this reference, [ExistingGroupChoice.New] a new one, [ExistingGroupChoice.Auto] (the
     * default) the group last active within 12 hours, else a new one. Ask [lookupGroup] first to let the worker choose.
     */
    public fun group(reference: String, kind: GroupKind, name: String? = null, existing: ExistingGroupChoice = ExistingGroupChoice.Auto): LogGroup =
        engine().group(reference, name, kind, existing)

    /**
     * The group a typed reference already has, if any, for a "Continue this one / Start a new one" choice: the server's
     * newest group with this kind and reference when there is signal, else this phone's newest one. Its
     * [GroupMatch.suggestion] is the default (continue when last active within 12 hours). Null: no group has it.
     */
    public suspend fun lookupGroup(reference: String, kind: GroupKind): GroupMatch? = io { engine().lookupGroup(reference, kind) }

    /**
     * The tracts a worker may tie a load to (the Timbereye origin specification), with the one the phone stands in when location is
     * already allowed (the last known fix, at most two minutes old; never asks for permission, never waits for a fix),
     * and the tract last used on this phone. Offline: the last list, no suggestion. Null: no tracts to offer.
     */
    public suspend fun tractChoicesHere(context: Context): TractChoices? = io { engine().tractChoices(lastKnownFix(context.applicationContext)) }

    /** The best last known fix (GPS or network) when location is allowed and the fix is recent; else null. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun lastKnownFix(ctx: Context): com.timbereye.capture.LocationFix? {
        val allowed = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return null
        val manager = ctx.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager ?: return null
        val now = System.currentTimeMillis()
        return listOf(android.location.LocationManager.GPS_PROVIDER, android.location.LocationManager.NETWORK_PROVIDER)
            .mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .filter { now - it.time <= 120_000 }
            .minByOrNull { if (it.hasAccuracy()) it.accuracy else Float.MAX_VALUE }
            ?.let { com.timbereye.capture.LocationFix(it.latitude, it.longitude, if (it.hasAccuracy()) it.accuracy.toDouble() else null, it.time) }
    }

    /** The account's species catalogue, read now (`GET /species`, every page) and kept on the phone; offline or refused, the last copy (may be empty). */
    public suspend fun speciesCatalogue(): List<SpeciesChoice> = io { current?.refreshSpecies() ?: emptyList() }

    /** The catalogue as last read, without asking the server. */
    public val lastSpeciesCatalogue: List<SpeciesChoice> get() = current?.species ?: emptyList()

    /** This SDK's version (`timbereye-kotlin <version>`). */
    public val sdkVersion: String get() = com.timbereye.capture.TimbereyeSDK.VERSION

    /** The log detector's state on this phone. */
    public val detector: DetectorStatus get() = current?.detector ?: DetectorStatus.Off

    /**
     * Loads the log detector again after it failed to download or open, or was not offered (a "Try again" button,
     * or when signal returns). Returns false, doing nothing, when there is nothing to retry: the detector is off,
     * loading, downloading or ready. [detector] and [changes] follow the new attempt.
     */
    public fun retryDetector(): Boolean = current?.retryDetector() ?: false

    /** Whether a mode can run in this app on this phone right now: the worker's line and the developer's reason (never shown to the worker). */
    public fun availability(mode: ScanMode): ModeAvailabilityInfo {
        val e = current ?: return ModeChoice.evaluate(mode, DetectorStatus.Off, DeviceEnvironment()).info
        return ModeChoice.evaluate(mode, e.detector, e.environment).info
    }

    // ---- wiring ----

    internal fun engineOrNull(): FrontEngine? = current

    private fun engine(): FrontEngine = current ?: error("Call Timbereye.configure(context, publishableKey = …) or configureForWorkerSignIn(context) in Application.onCreate first")

    /** The engine, created on first use; without configure it saves scans and says "Not connected to Timbereye". */
    @Synchronized
    internal fun engine(context: Context): FrontEngine {
        current?.let { return it }
        val ctx = context.applicationContext
        val e = FrontEngine(installationDirectory(ctx), { TimbereyeAndroid.journal(ctx) }, environment(ctx))
        current = e
        // Opening the journal runs recovery: do it off the main thread (configure runs in Application.onCreate).
        io.execute { e.journal }
        return e
    }

    private fun installationDirectory(ctx: Context): File = File(ctx.noBackupFilesDir, "timbereye")

    private fun install(ctx: Context, e: FrontEngine, w: Wiring, detector: Detector) {
        val config = TimbereyeConfig(
            apiBaseUrl = w.baseUrl, tokenProvider = w.tokenProvider, appVersion = appVersion(ctx), headers = w.headers,
            groupOpener = w.groupOpener, transport = w.transport,
        )
        TimbereyeAndroid.configure { config }
        synchronized(this) {
            listener?.let(TimbereyeAndroid::removeSyncListener)
            listener = SyncListener { e.onSyncEvent(it) }.also(TimbereyeAndroid::addSyncListener)
            if (timer == null) {
                timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "timbereye-front-timer").apply { isDaemon = true } }.also {
                    it.scheduleWithFixedDelay({ runCatching { current?.tick() } }, 60, 60, TimeUnit.SECONDS)
                    // Final values (display only): every 30 s, only for scans that are due (the front door specification).
                    it.scheduleWithFixedDelay({ runCatching { current?.refreshFinals() } }, 30, 30, TimeUnit.SECONDS)
                }
            }
        }
        val driver = object : SyncDriver {
            override fun retry(scanId: String) = io.execute {
                runCatching { TimbereyeAndroid.syncEngine(ctx)?.retryFailed(scanId) }
                TimbereyeAndroid.scheduler(ctx).enqueueNow(userInitiated = false)
            }

            override fun kick() = TimbereyeAndroid.scheduler(ctx).enqueueNow(userInitiated = false)
        }
        // The first service reads the journal: off the main thread. Then what the credential may do, up front.
        io.execute {
            e.attach(driver)
            runCatching { e.refreshKeyRights() }
            runCatching { e.refreshUploads() }
        }
        TimbereyeAndroid.scheduler(ctx).enqueueNow(userInitiated = false)
        loadDetector(ctx, e, detector)
    }

    private fun loadDetector(ctx: Context, e: FrontEngine, choice: Detector) {
        logDetector = null
        e.detectorReloader = if (choice == Detector.Off) null else ({ loadDetector(ctx, e, choice) })
        when (choice) {
            Detector.Off -> e.setDetector(DetectorStatus.Off)
            is Detector.Model -> {
                e.setDetector(DetectorStatus.Loading)
                io.execute {
                    try {
                        val d = choice.runtime.open(choice.file, ModelDescriptor("local", choice.file.name, licence = "unverified-local"))
                        logDetector = d
                        e.setDetector(DetectorStatus.Ready(choice.file.name, choice.file.length()))
                    } catch (x: Exception) {
                        e.setDetector(DetectorStatus.Unavailable("The model at ${choice.file.name} could not be loaded: ${x.message}", DetectorStatus.Unavailable.Cause.Load))
                    }
                }
            }
            is Detector.Download -> {
                e.setDetector(DetectorStatus.Loading)
                io.execute {
                    val loader = TimbereyeAndroid.modelLoader(ctx)
                    var failure: String? = null
                    // Progress only while a file is actually downloading; a cached model goes straight to opening.
                    val result = loader?.let {
                        runCatching { it.load { fraction -> e.setDetector(DetectorStatus.Downloading(fraction)) } }
                            .onFailure { x -> failure = x.message }.getOrNull()
                    }
                    when (result) {
                        is ModelLoadResult.Loaded -> try {
                            e.setDetector(DetectorStatus.Loading)
                            logDetector = choice.runtime.open(result.file, result.descriptor)
                            e.setDetector(DetectorStatus.Ready(result.descriptor.reference, result.file.length()))
                        } catch (x: Exception) {
                            e.setDetector(DetectorStatus.Unavailable("The log detector could not be loaded: ${x.message}", DetectorStatus.Unavailable.Cause.Load))
                        }
                        ModelLoadResult.NoModelAvailable -> e.setDetector(DetectorStatus.NotPublished)
                        is ModelLoadResult.Unavailable -> e.setDetector(DetectorStatus.Unavailable("The log detector could not be downloaded: ${result.reason.message}"))
                        null -> e.setDetector(
                            DetectorStatus.Unavailable(if (loader == null) "The log detector could not be downloaded: not connected to Timbereye." else "The log detector could not be downloaded: $failure"),
                        )
                    }
                }
            }
        }
    }

    private fun appVersion(ctx: Context): String? = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()

    private fun environment(ctx: Context): DeviceEnvironment {
        val connectivity = AndroidConnectivity(ctx)
        return DeviceEnvironment(
            hasCamera = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY),
            camera = {
                val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                when {
                    runCatching { dpm?.getCameraDisabled(null) == true }.getOrDefault(false) -> CameraAccess.Restricted
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED -> CameraAccess.Granted
                    else -> CameraAccess.NotDetermined
                }
            },
            freeBytes = { runCatching { TimbereyeAndroid.freeBytes(ctx) }.getOrNull() },
            isOnline = { runCatching { connectivity.isOnline() }.getOrDefault(false) },
            appVersion = appVersion(ctx),
            hasNetwork = {
                runCatching {
                    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                    cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                }.getOrDefault(false)
            },
        )
    }
}

/**
 * Whether to fetch the log detector that scale with QR tag needs. The runtime is a separate, opt-in artifact
 * (com.timbereye:timbereye-detector-tflite, LiteRT), so an app that only counts does not ship it:
 *
 * ```kotlin
 * Timbereye.configure(context, publishableKey = "te_test_pk_…", detector = Detector.Download { file, model -> TfliteLogDetector.open(file, model) })
 * ```
 */
public sealed class Detector {
    /** Default. Nothing is downloaded; the counting modes work, scale with QR tag is offered as unavailable with the reason. */
    public object Off : Detector()

    /** Download the published model (`GET /models/detector?platform=android`, checked by SHA-256, cached, with its layout). */
    public class Download(public val runtime: DetectorRuntime) : Detector()

    /** A model file on this phone (development only). */
    public class Model(public val file: File, public val runtime: DetectorRuntime) : Detector()
}

/** Opens a verified model file as a detector. `TfliteLogDetector.open(file, model)` is the one Timbereye ships. */
public fun interface DetectorRuntime {
    public fun open(file: File, model: ModelDescriptor): LogDetector<BitmapPixelBuffer>
}
