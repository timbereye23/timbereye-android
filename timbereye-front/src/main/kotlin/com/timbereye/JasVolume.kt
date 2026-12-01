// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.api.MeasurementBody
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * JAS log volume, a port of the shared volume rules (`jasClassCm`, `jasVolume`, `normalizeJasInput`)
 * in exact decimal arithmetic, as the Swift front's `JASVolume`, checked against
 * the shared volume rules. It computes on measurements and never changes one: the inputs are the
 * diameters exactly as the sync engine uploads them (rounded to the millimetre, `MeasurementBody.roundMeters`),
 * or the server's final values where it reported them (display only).
 */
internal object JasVolume {
    private val TWO = BigDecimal(2)
    private val FOUR = BigDecimal(4)
    private val SIX = BigDecimal(6)
    private val EIGHT = BigDecimal(8)
    private val TEN = BigDecimal(10)
    private val FOURTEEN = BigDecimal(14)
    private val FORTY = BigDecimal(40)
    private val HUNDRED = BigDecimal(100)

    /** A JS number "is read as the decimal it prints as": the shortest decimal of the double. */
    fun decimal(x: Double): BigDecimal = BigDecimal(x.toString())

    private fun floor(x: BigDecimal): BigDecimal = x.setScale(0, RoundingMode.FLOOR)

    data class Normalized(val short: BigDecimal, val long: BigDecimal, val length: BigDecimal)

    /** `normalizeJasInput`: order the diameters, half-even to 0.1 cm and 0.01 m. */
    fun normalize(shortCm: BigDecimal, longCm: BigDecimal, lengthM: BigDecimal): Normalized {
        val lo = shortCm.min(longCm)
        val hi = shortCm.max(longCm)
        return Normalized(lo.setScale(1, RoundingMode.HALF_EVEN), hi.setScale(1, RoundingMode.HALF_EVEN), lengthM.setScale(2, RoundingMode.HALF_EVEN))
    }

    /** `jasClassCm`, the rounded short-diameter class. */
    fun classCm(short: BigDecimal, long: BigDecimal): BigDecimal {
        var rs = floor(short)
        if (rs >= FOURTEEN && rs.toBigInteger().testBit(0)) rs -= BigDecimal.ONE
        val diff = long - rs
        var multiplier = BigDecimal.ZERO
        if (diff.signum() > 0) {
            if (rs >= FOURTEEN && rs <= FORTY) multiplier = floor(diff.divide(SIX, 12, RoundingMode.FLOOR))
            if (rs > FORTY) multiplier = floor(diff.divide(EIGHT, 12, RoundingMode.FLOOR))
        }
        return rs + multiplier * TWO
    }

    /** `jasVolume` on normalised input, rounded half-even to 0.001 m3. */
    fun volume(short: BigDecimal, long: BigDecimal, length: BigDecimal): BigDecimal {
        var rs = classCm(short, long)
        var lengthFloor = floor(length)
        if (rs.signum() == 0) rs = TEN
        if (lengthFloor.signum() == 0) lengthFloor = TWO
        val raw = if (length < SIX) {
            rs * rs * length
        } else {
            val effective = rs + (lengthFloor - FOUR).divide(TWO)
            effective * effective * length
        }
        return raw.movePointLeft(4).setScale(3, RoundingMode.HALF_EVEN)
    }

    /** One log from its device estimate: the diameters as uploaded (millimetres), then normalised. Null without a usable input. */
    fun volume(diameterShortM: Double, diameterLongM: Double, lengthM: Double): BigDecimal? {
        if (!(diameterShortM > 0) || !(diameterLongM > 0) || !(lengthM > 0)) return null
        fun cm(m: Double): BigDecimal = decimal(MeasurementBody.roundMeters(m)) * HUNDRED
        val n = normalize(cm(diameterShortM), cm(diameterLongM), decimal(lengthM))
        return volume(n.short, n.long, n.length)
    }

    fun estimate(logs: List<ScannedLog>): VolumeEstimate {
        var total = BigDecimal.ZERO
        var counted = 0
        var withoutLength = 0
        var finals = 0
        for (log in logs) {
            val s = log.diameterShortM ?: continue
            val l = log.diameterLongM ?: continue
            val v = log.lengthM?.let { volume(s, l, it) }
            if (v == null) {
                withoutLength++
                continue
            }
            total += v
            counted++
            if (log.isFinal) finals++
        }
        return VolumeEstimate(VolumeRule.Jas, total.toDouble(), counted, withoutLength, finals)
    }
}
