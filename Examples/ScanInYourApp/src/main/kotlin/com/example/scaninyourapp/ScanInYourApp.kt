// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0

package com.example.scaninyourapp

import android.app.Application
import androidx.compose.runtime.Composable
import com.timbereye.Timbereye
import com.timbereye.TimbereyeScanner

/** Configure once, at launch. The publishable key can capture into groups but cannot read your data. */
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Timbereye.configure(this, publishableKey = "te_test_pk_…")
    }
}

/** The scanner for the group your backend created for its own record. */
@Composable
fun ScanScreen(groupId: String, onLeave: () -> Unit) {
    TimbereyeScanner(groupId = groupId) { result ->
        println("${result.logs.size} logs") // the logs are saved and upload by themselves
        onLeave()
    }
}
