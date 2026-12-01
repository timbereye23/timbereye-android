// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A group is never closed, locked or finished: a worker will not reliably do it, so nothing may depend on it. This
 * reads the SDK's own sources (the API client, sync, the front, the Android front door and the app) and fails on
 * any way back to it.
 */
class NoCloseSourceTest {
    private val forbidden = listOf("finish(", "canClose", "isClosed", "group_closed", "can_close_groups", "any_open", "FinishedElsewhere", "reopen(")

    @Test
    fun noSourceClosesFinishesOrReopensAGroup() {
        // Gradle runs a module's tests in the module's directory.
        val root = File("..").canonicalFile
        // The app is read when it is there (this repository); the SDK's public export has no app.
        val app = File(root, "capture-app/src/main").takeIf { it.isDirectory }
        val dirs = listOf("timbereye-api", "timbereye-sync", "timbereye-front", "timbereye").map { File(root, "$it/src/main") } + listOfNotNull(app)
        assertTrue(dirs.all { it.isDirectory }, "sources not found from ${File(".").canonicalPath}")
        val hits = dirs.flatMap { d ->
            d.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { f ->
                f.readLines().mapIndexedNotNull { i, line -> forbidden.firstOrNull { it in line }?.let { "${f.relativeTo(root)}:${i + 1}: $it" } }
            }
        }
        assertTrue(hits.isEmpty(), "close/finish is gone from the SDK:\n" + hits.joinToString("\n"))
    }
}
