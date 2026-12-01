// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import com.timbereye.capture.LocationFix
import com.timbereye.device.LocationPolicy

/**
 * A when-in-use location fix per scan and per image (spec 4.5) from the PLATFORM `LocationManager`
 * (GPS and network providers), not Google Play services' fused provider: many phones in the target
 * markets have no or outdated Play services, the fused provider would add a Play services dependency
 * and its runtime check, and a log yard is outdoors where raw GPS is what fused location would use
 * anyway. Updates run only while the capture screen is visible ([start]/[stop]); a capture never
 * waits for a fix: it takes the best recent one or null ([LocationPolicy]).
 */
public class PlatformLocationProvider(context: Context, private val policy: LocationPolicy = LocationPolicy()) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    @Volatile
    private var best: LocationPolicy.PlatformFix? = null
    private var running = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            offer(location)
        }

        // Implemented explicitly: before API 30 these are abstract on the device even though android.jar 35 has defaults.
        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

        override fun onProviderEnabled(provider: String) {}

        override fun onProviderDisabled(provider: String) {}
    }

    public fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    public fun start() {
        if (running || !hasPermission()) return
        running = true
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (!manager.isProviderEnabled(p)) continue
                manager.getLastKnownLocation(p)?.let(::offer)
                manager.requestLocationUpdates(p, UPDATE_MILLIS, 0f, listener, Looper.getMainLooper())
            } catch (_: SecurityException) {
                // Permission revoked meanwhile: no fix.
            } catch (_: IllegalArgumentException) {
                // Provider absent on this device.
            }
        }
    }

    public fun stop() {
        if (!running) return
        running = false
        manager.removeUpdates(listener)
    }

    /** The fix for a scan or image now: real, recent, else null. */
    public fun current(nowMillis: Long = System.currentTimeMillis()): LocationFix? = if (!hasPermission()) null else policy.accept(best, nowMillis)

    private fun offer(l: Location) {
        val mock = if (Build.VERSION.SDK_INT >= 31) l.isMock else @Suppress("DEPRECATION") l.isFromMockProvider
        val fix = LocationPolicy.PlatformFix(l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy else null, l.time, l.provider, mock)
        best = policy.better(best, fix)
    }

    private companion object {
        const val UPDATE_MILLIS = 5_000L
    }
}
