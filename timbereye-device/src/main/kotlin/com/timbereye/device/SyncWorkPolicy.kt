// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.sync.StopReason
import com.timbereye.sync.SyncPassResult

/**
 * WorkManager decisions, factored out of the `Worker` so they are tested on the JVM. The sync
 * engine's persisted backoff (protocol section 10: 15 s doubling to 1 h, jittered, 24 failures) is the
 * source of truth; WorkManager's own backoff is only a floor for "due now but the network failed".
 */
public object SyncWorkPolicy {
    public const val UNIQUE_NOW: String = "timbereye-sync"
    public const val UNIQUE_NEXT: String = "timbereye-sync-next"
    public const val UNIQUE_PERIODIC: String = "timbereye-sync-periodic"

    /** Never schedule a follow-up sooner than this (WorkManager's minimum backoff is 10 s; the engine's first retry 15 s). */
    public const val MIN_DELAY_MILLIS: Long = 15_000

    /** `Result.retry()` floor, `BackoffPolicy.EXPONENTIAL`. */
    public const val RETRY_BACKOFF_MILLIS: Long = 30_000

    /** Safety net for vendors that drop one-time work on force-stop. */
    public const val PERIODIC_HOURS: Long = 6

    public sealed class Decision {
        /** Nothing left: `Result.success()`. */
        public object Done : Decision()

        /** Due now but the pass hit a transient network or rate limit: `Result.retry()`. */
        public object Retry : Decision()

        /** `Result.success()` and enqueue [UNIQUE_NEXT] with this initial delay (REPLACE). */
        public data class RunAgainAfter(val delayMillis: Long) : Decision()

        /** No usable token: `Result.success()`, tell the host; it enqueues again once it has a token. */
        public object AuthRequired : Decision()

        /** The engine saw no network; the CONNECTED constraint re-runs it: enqueue [UNIQUE_NEXT] with no delay. */
        public object WaitForNetwork : Decision()
    }

    public fun decide(pass: SyncPassResult, nowMillis: Long): Decision = when (pass.stoppedEarly) {
        StopReason.AUTH_REQUIRED -> Decision.AuthRequired
        StopReason.OFFLINE -> Decision.WaitForNetwork
        StopReason.NETWORK_ERROR, StopReason.RATE_LIMITED -> Decision.Retry
        StopReason.CANCELLED -> Decision.Retry
        null -> when {
            !pass.hasPendingWork -> Decision.Done
            else -> {
                val next = pass.nextWakeUpAtMillis
                if (next == null) Decision.RunAgainAfter(MIN_DELAY_MILLIS)
                else Decision.RunAgainAfter(maxOf(MIN_DELAY_MILLIS, next - nowMillis))
            }
        }
    }

    /**
     * Expedite only on API 31+, where an expedited request is a JobScheduler job. Below 31 WorkManager
     * runs expedited work as a FOREGROUND SERVICE (it needs `getForegroundInfo` and a notification); a
     * few kilobytes of manifest and small JPEGs do not justify that, so older phones get normal work.
     */
    public fun shouldExpedite(sdkInt: Int, userInitiated: Boolean): Boolean = userInitiated && sdkInt >= 31

    /** Metered networks are allowed by default (users must see "synced" the same day); a host may require unmetered. */
    public enum class NetworkRequirement { CONNECTED, UNMETERED }
}
