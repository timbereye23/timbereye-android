// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.

package com.timbereye.capture

/** A QR tag read in one buffer. Corners are in that buffer's detector space. */
public data class TagRead(
    val payload: String,
    val symbology: String = "qr",
    val topLeft: NormalizedPoint,
    val topRight: NormalizedPoint,
    val bottomRight: NormalizedPoint,
    val bottomLeft: NormalizedPoint,
    /** Axis-aligned bounds as the reader reports them; derived from the corners when null. */
    val boundingBox: NormalizedRect = boundsOf(topLeft, topRight, bottomRight, bottomLeft),
) {
    /** Corners in upright space in the order the app stores them: TL, TR, BR, BL. */
    public val uprightCorners: List<NormalizedPoint>
        get() = listOf(topLeft.upright, topRight.upright, bottomRight.upright, bottomLeft.upright)

    private companion object {
        fun boundsOf(a: NormalizedPoint, b: NormalizedPoint, c: NormalizedPoint, d: NormalizedPoint): NormalizedRect {
            val minX = minOf(a.x, b.x, c.x, d.x)
            val minY = minOf(a.y, b.y, c.y, d.y)
            return NormalizedRect(minX, minY, maxOf(a.x, b.x, c.x, d.x) - minX, maxOf(a.y, b.y, c.y, d.y) - minY)
        }
    }
}

/** How measured units convert to metres. */
public enum class ScaleSource(public val raw: String) { QR_TAG("qr_tag"), AR_RAYCAST("ar_raycast") }

/** Scale of one measurement (spec 2.3). */
public data class ScaleReference(
    val source: ScaleSource,
    /** Physical side of the tag in millimetres when [source] is [ScaleSource.QR_TAG]. */
    val tagSideMm: Double? = null,
    /** Metres per normalised unit of the measured crop. */
    val metersPerUnit: Double,
    val metersPerUnitHorizontal: Double? = null,
    val metersPerUnitVertical: Double? = null,
) {
    public val apiMetersPerUnitX: Double get() = metersPerUnitHorizontal ?: metersPerUnit
    public val apiMetersPerUnitY: Double get() = metersPerUnitVertical ?: metersPerUnit
}

/** QR-tag scale (capability 2, "Scale with QR tag"). */
public object QRTagScale {
    /** The printed tag side the app assumes: 6.2 cm. */
    public const val LEGACY_TAG_SIDE_CM: Double = 6.2

    /** Hand-tuned allowance added to the side before computing the scale. Effective side: 6.3 cm (D1, D19). */
    public const val LEGACY_GENEROUS_CM: Double = 0.1

    /** Relative tolerance between adjacent tag sides for the tag to count as head-on. */
    public const val LEGACY_HEAD_ON_TOLERANCE: Double = 0.1

    /**
     * Metres per normalised unit of the buffer the tag was read in. Six candidates (two diagonals
     * against sqrt(2) * side, four sides against side); the LARGEST wins (D1). The arithmetic is
     * single precision exactly as in the Swift engine (D2): the side is narrowed to `Float`,
     * multiplied by `Float(sqrt(2))`, every division is `Float / Float`, and the candidate is
     * widened to `Double` before the comparison and the division by 100.
     */
    public fun metersPerUnit(
        tag: TagRead,
        sideCm: Double = LEGACY_TAG_SIDE_CM,
        generousCm: Double = LEGACY_GENEROUS_CM,
    ): Double {
        val qrCm: Float = (sideCm + generousCm).toFloat()
        val sqrtTwo: Float = Math.pow(2.0, 0.5).toFloat()
        val diagonalCm: Float = sqrtTwo * qrCm
        val diagonalOne = tag.topLeft.distanceTo(tag.bottomRight)
        val diagonalTwo = tag.bottomLeft.distanceTo(tag.topRight)
        val sideOne = tag.topLeft.distanceTo(tag.bottomLeft)
        val sideTwo = tag.bottomLeft.distanceTo(tag.bottomRight)
        val sideThree = tag.bottomRight.distanceTo(tag.topRight)
        val sideFour = tag.topLeft.distanceTo(tag.topRight)
        val optionOne = (diagonalCm / diagonalOne.toFloat()).toDouble()
        val optionTwo = (diagonalCm / diagonalTwo.toFloat()).toDouble()
        val optionThree = (qrCm / sideOne.toFloat()).toDouble()
        val optionFour = (qrCm / sideTwo.toFloat()).toDouble()
        val optionFive = (qrCm / sideThree.toFloat()).toDouble()
        val optionSix = (qrCm / sideFour.toFloat()).toDouble()
        var generous = optionOne
        for (o in doubleArrayOf(optionTwo, optionThree, optionFour, optionFive, optionSix)) {
            if (o > generous) generous = o
        }
        return generous / 100
    }

    public fun reference(
        tag: TagRead,
        sideCm: Double = LEGACY_TAG_SIDE_CM,
        generousCm: Double = LEGACY_GENEROUS_CM,
    ): ScaleReference = ScaleReference(
        source = ScaleSource.QR_TAG, tagSideMm = sideCm * 10,
        metersPerUnit = metersPerUnit(tag, sideCm, generousCm),
    )

    /** `|value / base|` strictly inside `(1 - range, 1 + range)`. */
    public fun isWithinRange(base: Double, value: Double, range: Double): Boolean {
        val absolute = Math.abs(value / base)
        return absolute > 1 - range && absolute < 1 + range
    }

    /** Each side within 10 % of the next, going round the tag. */
    public fun isHeadOn(tag: TagRead, tolerance: Double = LEGACY_HEAD_ON_TOLERANCE): Boolean {
        val top = tag.topLeft.distanceTo(tag.topRight)
        val left = tag.topLeft.distanceTo(tag.bottomLeft)
        val bottom = tag.bottomLeft.distanceTo(tag.bottomRight)
        val right = tag.bottomRight.distanceTo(tag.topRight)
        if (!isWithinRange(top, left, tolerance)) return false
        if (!isWithinRange(left, bottom, tolerance)) return false
        if (!isWithinRange(bottom, right, tolerance)) return false
        if (!isWithinRange(right, top, tolerance)) return false
        return true
    }

    /** The tag's bounding box lies strictly inside the log box. */
    public fun isContained(tag: TagRead, log: NormalizedRect): Boolean {
        val b = tag.boundingBox
        return b.maxY < log.maxY && b.minX > log.minX && b.minY > log.minY && b.maxX < log.maxX
    }

    public enum class TagChoice { ACCEPTED, NO_TAG, NOT_HEAD_ON, NOT_IN_LOG }

    public data class TagSelection(val choice: TagChoice, val tag: TagRead?)

    /** Only the FIRST tag read is considered, as in the legacy code (D4). */
    public fun chooseTag(
        tags: List<TagRead>,
        log: NormalizedRect,
        tolerance: Double = LEGACY_HEAD_ON_TOLERANCE,
    ): TagSelection {
        val tag = tags.firstOrNull() ?: return TagSelection(TagChoice.NO_TAG, null)
        if (!isHeadOn(tag, tolerance)) return TagSelection(TagChoice.NOT_HEAD_ON, null)
        if (!isContained(tag, log)) return TagSelection(TagChoice.NOT_IN_LOG, null)
        return TagSelection(TagChoice.ACCEPTED, tag)
    }
}
