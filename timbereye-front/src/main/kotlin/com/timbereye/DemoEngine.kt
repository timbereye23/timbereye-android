// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.sync.Journal
import java.io.File

// The demo's scanner (the iPhone's TimbereyeDemo: a separate engine with its own journal under the caches, removed on
// leaving the demo). The demo engine is a FrontEngine over a throwaway directory that is never configured: it has no
// credential, no API client, no group calls and no sync engine, so nothing it holds can be uploaded, and its journal is
// not the process's journal, so nothing scanned in the demo is mixed into the real one. The scanner writes through the
// same CaptureCoordinator as ever (measuring is unchanged); only the journal it is given differs.

@InternalTimbereyeApi
public object DemoEngine {
    /** A fresh demo engine in [directory] (anything left there from an earlier demo is deleted first). */
    public fun create(directory: File, environment: DeviceEnvironment, openJournal: (File) -> Journal = { Journal(it) }): FrontEngine {
        directory.deleteRecursively()
        directory.mkdirs()
        return FrontEngine(directory, { openJournal(File(directory, "Journal")) }, environment, isDemo = true)
    }

    /** Leaving the demo: its directory, journal and all, is deleted. */
    public fun remove(directory: File) {
        directory.deleteRecursively()
    }
}

/**
 * The journal a scanner of this engine must write to instead of the process's own: the demo engine's throwaway journal,
 * or null for an ordinary engine (the process's journal, as always). Throws for a demo engine whose journal did not
 * open, so a demo scan can never fall back to the real journal.
 */
@InternalTimbereyeApi
public val FrontEngine.demoJournal: Journal?
    get() = if (!isDemo) null else journal ?: throw IllegalStateException("The demo's journal did not open; the demo does not scan into the real one.")
