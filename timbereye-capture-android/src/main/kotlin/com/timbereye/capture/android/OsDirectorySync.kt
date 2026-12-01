// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.android

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.timbereye.sync.DirectorySync
import java.io.File

/**
 * Directory fsync through `android.system.Os` (API 21+). The journal's JVM default uses
 * `java.nio.file`, which Android only has from API 26; this works on API 24-25 too. A failure is
 * never an error (the journal format specification 3.1 step 4).
 */
public object OsDirectorySync : DirectorySync {
    override fun sync(dir: File) {
        try {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        } catch (_: ErrnoException) {
            // Some file systems refuse fsync on a directory; the rename is still durable on ext4/f2fs.
        }
    }
}
