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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.timbereye.device.SyncWorkPolicy
import com.timbereye.sync.Connectivity
import java.util.concurrent.TimeUnit

/** [Connectivity] over `ConnectivityManager`: an active network with INTERNET and VALIDATED (a captive portal is offline). */
public class AndroidConnectivity(private val context: Context) : Connectivity {
    override fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}

/**
 * Enqueues the sync worker. Unique work, never duplicated: [SyncWorkPolicy.UNIQUE_NOW] with KEEP
 * (a running pass is not cancelled; it picks up new work on its next pass), the follow-up
 * [SyncWorkPolicy.UNIQUE_NEXT] with REPLACE at the engine's own due time, and a 6-hour periodic safety
 * net. Network constraint always; battery-not-low (not "charging": field phones are rarely plugged in).
 * No foreground service (see [SyncWorkPolicy.shouldExpedite]).
 */
public class SyncScheduler(private val context: Context, private val network: SyncWorkPolicy.NetworkRequirement) {
    private val wm: WorkManager get() = WorkManager.getInstance(context)

    private fun constraints(batteryNotLow: Boolean = true): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (network == SyncWorkPolicy.NetworkRequirement.UNMETERED) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(batteryNotLow)
        .build()

    /** After a scan ends (user initiated: expedited on API 31+), at app start and on request. */
    public fun enqueueNow(userInitiated: Boolean) {
        val expedite = SyncWorkPolicy.shouldExpedite(Build.VERSION.SDK_INT, userInitiated)
        // Expedited work accepts only network and storage constraints: with battery-not-low, build() threw
        // IllegalArgumentException on API 31+ and a scan ended at the camera was not handed to upload until the
        // next launch (found on an emulator). The worker-initiated pass is short, so it runs on network alone.
        val b = OneTimeWorkRequestBuilder<TimbereyeSyncWorker>()
            .setConstraints(constraints(batteryNotLow = !expedite))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, SyncWorkPolicy.RETRY_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
        if (expedite) b.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        wm.enqueueUniqueWork(SyncWorkPolicy.UNIQUE_NOW, ExistingWorkPolicy.KEEP, b.build())
        ensurePeriodic()
    }

    public fun enqueueAfter(delayMillis: Long) {
        val req = OneTimeWorkRequestBuilder<TimbereyeSyncWorker>()
            .setConstraints(constraints())
            .setInitialDelay(maxOf(delayMillis, SyncWorkPolicy.MIN_DELAY_MILLIS), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, SyncWorkPolicy.RETRY_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
            .build()
        wm.enqueueUniqueWork(SyncWorkPolicy.UNIQUE_NEXT, ExistingWorkPolicy.REPLACE, req)
    }

    public fun ensurePeriodic() {
        val req = PeriodicWorkRequestBuilder<TimbereyeSyncWorker>(SyncWorkPolicy.PERIODIC_HOURS, TimeUnit.HOURS).setConstraints(constraints()).build()
        wm.enqueueUniquePeriodicWork(SyncWorkPolicy.UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
    }
}

/**
 * Runs one blocking [com.timbereye.sync.SyncEngine.syncPending] pass and maps the result with
 * [SyncWorkPolicy.decide]. Stopping (WorkManager's 10-minute limit, constraints lost) asks the engine
 * to stop between steps; the next run resumes from the store's committed offset.
 */
public class TimbereyeSyncWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val engine = TimbereyeAndroid.syncEngine(applicationContext) ?: return Result.success()
        val scheduler = TimbereyeAndroid.scheduler(applicationContext)
        // Three unique names (now, next, periodic) may overlap; one pass at a time per process.
        if (!PASS_LOCK.tryLock()) {
            scheduler.enqueueAfter(SyncWorkPolicy.MIN_DELAY_MILLIS)
            return Result.success()
        }
        holdsPass = true
        val pass = try {
            engine.syncPending()
        } finally {
            holdsPass = false
            PASS_LOCK.unlock()
        }
        return when (val d = SyncWorkPolicy.decide(pass, System.currentTimeMillis())) {
            SyncWorkPolicy.Decision.Done -> Result.success()
            SyncWorkPolicy.Decision.Retry -> Result.retry()
            is SyncWorkPolicy.Decision.RunAgainAfter -> { scheduler.enqueueAfter(d.delayMillis); Result.success() }
            SyncWorkPolicy.Decision.AuthRequired -> { TimbereyeAndroid.notifyAuthRequired(); Result.success() }
            SyncWorkPolicy.Decision.WaitForNetwork -> { scheduler.enqueueAfter(SyncWorkPolicy.MIN_DELAY_MILLIS); Result.success() }
        }
    }

    @Volatile
    private var holdsPass = false

    override fun onStopped() {
        if (holdsPass) TimbereyeAndroid.syncEngine(applicationContext)?.requestStop()
    }

    private companion object {
        val PASS_LOCK = java.util.concurrent.locks.ReentrantLock()
    }
}
