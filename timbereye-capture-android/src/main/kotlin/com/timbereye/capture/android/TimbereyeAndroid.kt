// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.android

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import com.timbereye.api.DetectorModelLoader
import com.timbereye.api.HttpTransport
import com.timbereye.api.HttpUrlConnectionTransport
import com.timbereye.api.ApiOptions
import com.timbereye.api.ResumableUploader
import com.timbereye.api.TimbereyeApi
import com.timbereye.api.TokenProvider
import com.timbereye.device.SyncWorkPolicy
import com.timbereye.sync.DeviceInfo
import com.timbereye.sync.GroupOpener
import com.timbereye.sync.Journal
import com.timbereye.sync.SyncConfig
import com.timbereye.sync.SyncEngine
import com.timbereye.sync.SyncEvent
import com.timbereye.sync.SyncListener
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** What the host supplies. [tokenProvider] is blocking and called on the sync thread (spec 4.4: the journal stores no secrets). */
public data class TimbereyeConfig(
    val apiBaseUrl: String,
    val tokenProvider: TokenProvider,
    val sync: SyncConfig = SyncConfig(),
    val network: SyncWorkPolicy.NetworkRequirement = SyncWorkPolicy.NetworkRequirement.CONNECTED,
    val appVersion: String? = null,
    /** Sent on every API request (the front door: `Timbereye-Installation-Id`, `Timbereye-App-Id`). */
    val headers: Map<String, String> = emptyMap(),
    /** Sync's step 0b for scans with a `group_ref` (the front door's groups). */
    val groupOpener: GroupOpener? = null,
    /** The HTTP transport; null: a plain [HttpUrlConnectionTransport]. */
    val transport: HttpTransport? = null,
)

/**
 * Process-wide entry point. ONE [Journal] per process (it is single-writer, the journal format specification 1), shared by the
 * capture UI and the sync worker, rooted in `noBackupFilesDir/timbereye/journal` (never in cloud
 * backups) with directory fsync through [OsDirectorySync]. The host calls [configure] in
 * `Application.onCreate` so a worker started by WorkManager in a fresh process finds it.
 */
public object TimbereyeAndroid {
    @Volatile
    private var configProvider: (() -> TimbereyeConfig?)? = null
    private var journal: Journal? = null
    private var engine: Pair<TimbereyeConfig, SyncEngine>? = null
    private val listeners = CopyOnWriteArrayList<SyncListener>()
    private val main = Handler(Looper.getMainLooper())

    /** Called by the sync worker when no token could be had; the host shows "sign in / pair again". */
    @Volatile
    public var onAuthRequired: (() -> Unit)? = null

    /** [provider] returns null while the app is not paired (sync then does nothing). */
    public fun configure(provider: () -> TimbereyeConfig?) {
        configProvider = provider
    }

    public fun config(): TimbereyeConfig? = configProvider?.invoke()

    public fun journalRoot(context: Context): File = File(context.applicationContext.noBackupFilesDir, "timbereye/journal")

    /** Opens (and recovers) the journal on first use. Blocking: call off the main thread the first time. */
    @Synchronized
    public fun journal(context: Context): Journal =
        journal ?: Journal(journalRoot(context), directorySync = OsDirectorySync).also { journal = it }

    /** Usable bytes on the journal's volume. */
    public fun freeBytes(context: Context): Long {
        val root = journalRoot(context)
        root.mkdirs()
        return StatFs(root.path).availableBytes
    }

    public fun api(config: TimbereyeConfig): TimbereyeApi =
        TimbereyeApi(config.transport ?: HttpUrlConnectionTransport(), config.tokenProvider, ApiOptions(baseUrl = config.apiBaseUrl, headers = config.headers))

    /** The sync engine for the current configuration, or null when not configured. Rebuilt when the configuration changes. */
    @Synchronized
    public fun syncEngine(context: Context): SyncEngine? {
        val cfg = config() ?: return null
        engine?.let { (c, e) -> if (c == cfg) return e }
        val transport = cfg.transport ?: HttpUrlConnectionTransport()
        val api = TimbereyeApi(transport, cfg.tokenProvider, ApiOptions(baseUrl = cfg.apiBaseUrl, headers = cfg.headers))
        val e = SyncEngine(
            journal(context), api, ResumableUploader(transport), AndroidConnectivity(context.applicationContext), cfg.sync,
            SyncListener { event -> dispatch(event) }, groupOpener = cfg.groupOpener,
        )
        engine = cfg to e
        return e
    }

    /** The detector model loader (`platform=android`, format `tflite`); cache in `noBackupFilesDir/timbereye/models`. */
    public fun modelLoader(context: Context): DetectorModelLoader? {
        val cfg = config() ?: return null
        return DetectorModelLoader(api(cfg), File(context.applicationContext.noBackupFilesDir, "timbereye/models"))
    }

    /**
     * The lumber board-end counter's loader (`GET /models/board-end-counter?platform=android`, format `tflite`); its own
     * cache in `noBackupFilesDir/timbereye/board-end-counter`, so an offline fallback never hands over the log detector.
     */
    public fun boardEndCounterLoader(context: Context): DetectorModelLoader? {
        val cfg = config() ?: return null
        return DetectorModelLoader.boardEndCounter(api(cfg), File(context.applicationContext.noBackupFilesDir, "timbereye/board-end-counter"))
    }

    public fun scheduler(context: Context): SyncScheduler = SyncScheduler(context.applicationContext, config()?.network ?: SyncWorkPolicy.NetworkRequirement.CONNECTED)

    /** UI listeners get sync events on the main thread. */
    public fun addSyncListener(l: SyncListener) {
        listeners.add(l)
    }

    public fun removeSyncListener(l: SyncListener) {
        listeners.remove(l)
    }

    private fun dispatch(event: SyncEvent) {
        if (listeners.isEmpty()) return
        main.post { listeners.forEach { runCatching { it.onEvent(event) } } }
    }

    internal fun notifyAuthRequired() {
        val cb = onAuthRequired ?: return
        main.post { cb() }
    }

    public fun deviceInfo(): DeviceInfo =
        DeviceInfo(platform = "android", model = "${Build.MANUFACTURER} ${Build.MODEL}".trim(), os = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
}
