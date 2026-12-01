// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.LocationFix

/**
 * Which platform fix becomes the scan's or the image's `LocationFix` (spec 4.5): a real fix, never
 * inferred or interpolated; null when permission is denied or nothing recent exists. The fix's own
 * time (`Location.getTime()`) is recorded, not the time it was received.
 */
public data class LocationPolicy(
    /** A cached fix older than this is not used for a new scan or image. */
    val maxAgeMillis: Long = 2 * 60 * 1000,
    /** How long a capture waits for a fresh fix before going on without (never blocks the capture itself). */
    val requestTimeoutMillis: Long = 10_000,
) {
    public data class PlatformFix(
        val lat: Double,
        val lon: Double,
        val accuracyM: Float?,
        val timeMillis: Long,
        val provider: String?,
        val isMock: Boolean,
    )

    public fun accept(fix: PlatformFix?, nowMillis: Long): LocationFix? {
        if (fix == null) return null
        if (fix.lat.isNaN() || fix.lon.isNaN() || (fix.lat == 0.0 && fix.lon == 0.0)) return null
        if (nowMillis - fix.timeMillis > maxAgeMillis) return null
        return LocationFix(fix.lat, fix.lon, fix.accuracyM?.toDouble(), fix.timeMillis)
    }

    /** The better of two fixes: the newer unless it is much less accurate. */
    public fun better(a: PlatformFix?, b: PlatformFix?): PlatformFix? {
        if (a == null) return b
        if (b == null) return a
        val newer = if (b.timeMillis >= a.timeMillis) b else a
        val older = if (newer === b) a else b
        val na = newer.accuracyM ?: Float.MAX_VALUE
        val oa = older.accuracyM ?: Float.MAX_VALUE
        return if (newer.timeMillis - older.timeMillis < 30_000 && oa * 2 < na) older else newer
    }
}
