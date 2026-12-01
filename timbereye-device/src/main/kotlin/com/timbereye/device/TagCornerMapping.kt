// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.TagRead

/**
 * ML Kit barcode corners to the engine's [TagRead] (see the Android SDK, "Tag corners").
 *
 * **What ML Kit documents.** `Barcode.getCornerPoints()`: "four corner points in clockwise direction
 * starting with top-left" (the code's own top-left), integer pixels. The coordinate space under a
 * non-zero `rotationDegrees` is not documented, so the adapters never rely on it: they hand ML Kit
 * a buffer with rotation **0** (ML Kit decodes QR codes at any angle), so the points are pixels of
 * exactly that buffer. "Clockwise" in a top-left-origin, y-down pixel grid is a POSITIVE shoelace
 * area.
 *
 * **What the engine's vectors assume.** The `qr_scale_measurement` generator builds TL, TR, BR, BL
 * "y up, Vision", and Vision reads the buffer `.downMirrored`, so
 * in detector-space numbers the cycle TL -> TR -> BR -> BL has a NEGATIVE shoelace area in every
 * vector (248 of 250; the other two are degenerate). The iPhone reads a vertically mirrored image,
 * which is why the handedness is reversed relative to a plain reader.
 *
 * **The mapping.** Reverse the cycle, keeping the code's top-left: `TL = p[0], TR = p[3],
 * BR = p[2], BL = p[1]`. Mirroring a QR code keeps the finder-pattern corner at the right angle
 * (the code's top-left) and the corner opposite it, and swaps the other two, so if Vision labels
 * corners by the symbol this is the same label on the same physical corner as the iPhone. If Vision
 * instead labels by the image, the handedness still agrees (any y-up labelling read in y-down numbers
 * is negative) and only the starting corner may differ.
 *
 * **Why that is enough for identical numbers.** `QRTagScale.metersPerUnit` takes the largest of the
 * two diagonals and four sides: the same set for every cyclic labelling. `isHeadOn` compares each
 * side with the next; a different starting corner gives the same four ordered pairs, a reversed
 * cycle swaps numerator and denominator in each (the 10 % window is not symmetric), so matching
 * handedness makes it identical too. Containment uses the bounding box, which is derived from the
 * corners exactly as the vectors derive it. Only the stored `tag_corners` order can depend on the
 * starting corner: a device check (the device notes, field checklist).
 */
public object MlKitCornerMapping {
    /**
     * [corners] are ML Kit's four points in pixels of the buffer it was given with rotation 0, and
     * [bufferToDetector] is the clockwise turn from that buffer to detector space (R0 when the buffer
     * already is the detector-space bitmap, `FrameGeometry.sensorToDetector` for a sensor buffer).
     * Returns null for an empty payload or anything but four points (the engine ignores both).
     */
    public fun toTagRead(payload: String?, corners: List<PixelPoint>?, buffer: BufferSize, bufferToDetector: QuarterTurn = QuarterTurn.R0): TagRead? {
        if (payload.isNullOrEmpty() || corners == null || corners.size != 4) return null
        val detector = buffer.rotated(bufferToDetector)
        fun map(p: PixelPoint): NormalizedPoint {
            val q = rotatePixel(p, buffer, bufferToDetector)
            return NormalizedPoint(q.x / detector.width, q.y / detector.height)
        }
        val p = corners.map(::map)
        return TagRead(payload = payload, symbology = "qr", topLeft = p[0], topRight = p[3], bottomRight = p[2], bottomLeft = p[1])
    }

    /** A sensor-buffer read (`InputImage.fromMediaImage(image, 0)`), mapped through the frame's rotation. */
    public fun fromSensor(payload: String?, corners: List<PixelPoint>?, frame: FrameGeometry): TagRead? =
        toTagRead(payload, corners, frame.sensor, frame.sensorToDetector)

    /** Twice the signed area of TL, TR, BR, BL in detector-space numbers (negative for the iPhone convention). */
    public fun signedArea2(tag: TagRead): Double {
        val p = listOf(tag.topLeft, tag.topRight, tag.bottomRight, tag.bottomLeft)
        var s = 0.0
        for (i in 0 until 4) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            s += a.x * b.y - b.x * a.y
        }
        return s
    }

    /**
     * The inverse, for tests and trace synthesis: the points ML Kit would report (clockwise from the
     * code's top-left, in pixels of a buffer that turns into detector space by [bufferToDetector]).
     */
    public fun toMlKitCorners(tag: TagRead, buffer: BufferSize, bufferToDetector: QuarterTurn = QuarterTurn.R0): List<PixelPoint> {
        val detector = buffer.rotated(bufferToDetector)
        val back = bufferToDetector.inverse
        fun unmap(n: NormalizedPoint): PixelPoint =
            rotatePixel(PixelPoint(n.x * detector.width, n.y * detector.height), detector, back)
        return listOf(tag.topLeft, tag.bottomLeft, tag.bottomRight, tag.topRight).map(::unmap)
    }
}
