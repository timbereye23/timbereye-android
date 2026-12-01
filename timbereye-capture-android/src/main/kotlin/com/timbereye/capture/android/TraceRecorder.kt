// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.android

import android.graphics.Bitmap
import com.timbereye.device.CaptureTrace
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Debug builds only. One directory per capture under [root]: `trace.json` (CaptureTrace), `frame.png`
 * (the analysis frame, lossless, detector orientation), `upload.jpg` (the exact uploaded bytes).
 * Bounded to [maxTraces] (oldest deleted) because a PNG is 1-3 MB. [exportZip] bundles everything for
 * sharing; `TraceReplay` (JVM) re-runs them.
 */
public class TraceRecorder(public val root: File, private val maxTraces: Int = 60) {
    @Synchronized
    public fun record(name: String, trace: CaptureTrace, frame: Bitmap?, uploadJpeg: ByteArray?): File {
        val dir = File(root, name)
        dir.mkdirs()
        if (frame != null && !frame.isRecycled) FileOutputStream(File(dir, "frame.png")).use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (uploadJpeg != null) File(dir, "upload.jpg").writeBytes(uploadJpeg)
        File(dir, "trace.json").writeText(trace.toJson(), Charsets.UTF_8)
        prune()
        return dir
    }

    @Synchronized
    public fun list(): List<File> = (root.listFiles()?.filter { File(it, "trace.json").isFile } ?: emptyList()).sortedBy { it.name }

    @Synchronized
    public fun exportZip(dest: File): File {
        dest.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(dest)).use { zip ->
            for (dir in list()) for (f in dir.listFiles() ?: emptyArray()) {
                zip.putNextEntry(ZipEntry("${dir.name}/${f.name}"))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return dest
    }

    @Synchronized
    public fun clear() {
        root.deleteRecursively()
    }

    private fun prune() {
        val all = list()
        if (all.size <= maxTraces) return
        all.take(all.size - maxTraces).forEach { it.deleteRecursively() }
    }
}
