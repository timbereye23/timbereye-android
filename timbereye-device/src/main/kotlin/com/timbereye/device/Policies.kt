// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

/** The platform JPEG encoder and decoder, over the host's image type (`Bitmap` on Android). */
public interface JpegCodec<I> {
    public fun encode(image: I, quality: Int): ByteArray

    public fun decode(jpeg: ByteArray): I

    public fun release(image: I)
}

/**
 * How an uploaded item crop is JPEG-encoded. ONE named policy, so it can be found, recorded and, after a
 * measured comparison, changed deliberately (spec 3.10, "Capture behaviour").
 *
 * [IOS_PARITY_LOWEST_QUALITY_TWICE] does what the iPhone app does (D14,
 * encode at quality 0, decode, encode at quality 0 again. That is what the
 * server's segmentation model sees today. Android's encoder (libjpeg-turbo / Skia through
 * `Bitmap.compress`) is not Apple's, so the bytes cannot match; whether server refinement is as
 * accurate on these images is an OPEN question to measure on real logs (the device notes). Do not raise the
 * quality to "improve" it without that measurement.
 */
public enum class UploadJpegPolicy(public val raw: String, public val passes: Int, public val quality: Int) {
    IOS_PARITY_LOWEST_QUALITY_TWICE("ios_parity_q0_x2", 2, 0);

    public fun <I> encode(codec: JpegCodec<I>, image: I): ByteArray {
        var bytes = codec.encode(image, quality)
        for (pass in 2..passes) {
            val decoded = codec.decode(bytes)
            try {
                bytes = codec.encode(decoded, quality)
            } finally {
                codec.release(decoded)
            }
        }
        return bytes
    }
}

/**
 * Quality of full-frame group photos (`photo_count`). No iPhone predecessor pins it, and the server
 * counts small log ends on these frames, so it is not quality 0; a decision for the owner, recorded in
 * the scan metadata (`jpeg_policy`) so it can be compared later.
 */
public enum class GroupPhotoJpegPolicy(public val raw: String, public val quality: Int, public val maxLongSide: Int) {
    QUALITY_85_MAX_2560("q85_max2560", 85, 2560),
}

/** Free-space state of the journal volume. */
public enum class StorageState { OK, LOW, FULL }

/**
 * Journal space checks for low-cost phones (internal storage of 16-32 GB, often nearly full). A
 * capture is refused BEFORE anything is written when the volume cannot hold it plus a reserve, so the
 * journal never half-writes for lack of space and the user sees "storage full" rather than a tick.
 */
public data class StoragePolicy(
    /** Always left free for the system and the manifest rewrite (the manifest is replaced atomically, so a copy exists twice). */
    val reserveBytes: Long = 64L * 1024 * 1024,
    /** Below this the UI warns ("storage low") while still capturing. */
    val lowBytes: Long = 256L * 1024 * 1024,
    /** Manifest growth allowance per capture (the manifest is rewritten in full, twice on disk during rename). */
    val manifestAllowanceBytes: Long = 256L * 1024,
) {
    public fun state(freeBytes: Long): StorageState = when {
        freeBytes < reserveBytes -> StorageState.FULL
        freeBytes < lowBytes -> StorageState.LOW
        else -> StorageState.OK
    }

    /** True when a capture of [imageBytes] fits. */
    public fun canWrite(freeBytes: Long, imageBytes: Long): Boolean = freeBytes - imageBytes - manifestAllowanceBytes >= reserveBytes
}

/** Device memory class, from `ActivityManager.MemoryInfo.totalMem` and `isLowRamDevice`. */
public enum class MemoryClass { LOW, STANDARD }

/**
 * Camera stream sizes for 2-3 GB phones. The iPhone measures on the 1920x1440 ARKit video frame
 * (not a still photo); Android measures on the analysis frame too, 4:3. On phones with 3 GB or less
 * the analysis frame is 1280x960 (one ARGB copy 4.9 MB instead of 11 MB; at most three alive during a
 * capture: frame, step-1 crop, step-2 crop). Tag pixel size therefore differs from the iPhone's on
 * those phones: corner precision is a field check, not a measurement change (the engine is the same).
 */
public data class CaptureResolutionPolicy(
    val lowRamThresholdBytes: Long = 3L * 1024 * 1024 * 1024 + 512L * 1024 * 1024,
) {
    public data class Sizes(val analysis: BufferSize, val stillMaxLongSide: Int, val memoryClass: MemoryClass)

    public fun choose(totalRamBytes: Long, isLowRamDevice: Boolean): Sizes {
        val low = isLowRamDevice || totalRamBytes in 1 until lowRamThresholdBytes
        return if (low) Sizes(BufferSize(1280, 960), 2560, MemoryClass.LOW) else Sizes(BufferSize(1920, 1440), 2560, MemoryClass.STANDARD)
    }
}
