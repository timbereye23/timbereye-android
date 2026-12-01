// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import java.math.BigInteger

private val TWO_BI: BigInteger = BigInteger.valueOf(2)

/**
 * An exact rational number (numerator and a positive denominator in lowest terms), as the server's `Rat` and the
 * Swift front's `LumberRat`.
 */
public class LumberRat private constructor(public val n: BigInteger, public val d: BigInteger) : Comparable<LumberRat> {
    public companion object {
        public fun of(n: BigInteger, d: BigInteger = BigInteger.ONE): LumberRat {
            require(d.signum() != 0) { "division by zero" }
            val g = n.gcd(d).let { if (it.signum() == 0) BigInteger.ONE else it }
            val s = if (d.signum() < 0) BigInteger.ONE.negate() else BigInteger.ONE
            return LumberRat(s * n / g, s * d / g)
        }

        public fun of(n: Long, d: Long = 1): LumberRat = of(BigInteger.valueOf(n), BigInteger.valueOf(d))

        public val ZERO: LumberRat = of(0)
        public val ONE: LumberRat = of(1)
        public val HALF: LumberRat = of(1, 2)

        /** Parses a decimal as written ("9.3" is 93/10) or a fraction ("115/12"); null when malformed. */
        public fun parse(text: String): LumberRat? {
            val t = text.trim()
            val slash = t.indexOf('/')
            if (slash >= 0) {
                val a = t.substring(0, slash).toBigIntegerOrNull() ?: return null
                val b = t.substring(slash + 1).toBigIntegerOrNull() ?: return null
                return if (b.signum() == 0) null else of(a, b)
            }
            val m = Regex("^([+-]?)(\\d*)(?:\\.(\\d*))?(?:[eE]([+-]?\\d+))?$").matchEntire(t) ?: return null
            val (sign, whole, frac, exp) = m.destructured
            if (whole.isEmpty() && frac.isEmpty()) return null
            val digits = BigInteger((whole + frac).ifEmpty { "0" })
            val scale = frac.length - (exp.ifEmpty { "0" }).toInt()
            val signed = if (sign == "-") digits.negate() else digits
            return if (scale >= 0) of(signed, BigInteger.TEN.pow(scale)) else of(signed * BigInteger.TEN.pow(-scale))
        }

        public fun sum(values: Iterable<LumberRat>): LumberRat = values.fold(ZERO) { a, b -> a + b }
    }

    public operator fun plus(o: LumberRat): LumberRat = of(n * o.d + o.n * d, d * o.d)
    public operator fun minus(o: LumberRat): LumberRat = of(n * o.d - o.n * d, d * o.d)
    public operator fun times(o: LumberRat): LumberRat = of(n * o.n, d * o.d)
    public operator fun times(k: Int): LumberRat = of(n * BigInteger.valueOf(k.toLong()), d)
    public operator fun div(o: LumberRat): LumberRat = of(n * o.d, d * o.n)
    override fun compareTo(other: LumberRat): Int = (n * other.d).compareTo(other.n * d)
    override fun equals(other: Any?): Boolean = other is LumberRat && n == other.n && d == other.d
    override fun hashCode(): Int = 31 * n.hashCode() + d.hashCode()

    public val isInteger: Boolean get() = d == BigInteger.ONE

    /** The largest integer not above this value. */
    public val floor: LumberRat get() {
        val qr = n.divideAndRemainder(d)
        return of(if (n.signum() < 0 && qr[1].signum() != 0) qr[0] - BigInteger.ONE else qr[0])
    }

    /** The largest multiple of `step` not above this value. */
    public fun floorTo(step: LumberRat): LumberRat = (this / step).floor * step

    /** Half up to `places` decimals. */
    public fun roundedHalfUp(places: Int): LumberRat {
        val scale = BigInteger.TEN.pow(places)
        val scaled = this * of(scale)
        val fl = scaled.floor
        val rem = scaled - fl
        return of(fl.n + if (rem.n * TWO_BI >= rem.d) BigInteger.ONE else BigInteger.ZERO, scale)
    }

    /** Half up to `places` decimals, as fixed-point text ("82.50"). */
    public fun fixed(places: Int): String {
        val r = roundedHalfUp(places)
        val scaled = r.n * BigInteger.TEN.pow(places) / r.d
        var s = scaled.abs().toString()
        while (s.length < places + 1) s = "0$s"
        val body = if (places == 0) s else "${s.dropLast(places)}.${s.takeLast(places)}"
        return if (scaled.signum() < 0) "-$body" else body
    }

    /** The exact value: a terminating decimal when there is one ("6.75"), else a fraction ("19/3"). */
    public val exactString: String get() {
        var dd = d
        while (dd.mod(TWO_BI).signum() == 0) dd /= TWO_BI
        while (dd.mod(BigInteger.valueOf(5)).signum() == 0) dd /= BigInteger.valueOf(5)
        if (dd != BigInteger.ONE) return "$n/$d"
        val whole = n.abs() / d
        var r = n.abs().mod(d)
        val digits = StringBuilder()
        while (r.signum() != 0) {
            r *= BigInteger.TEN
            digits.append(r / d)
            r = r.mod(d)
        }
        return (if (n.signum() < 0) "-" else "") + whole + (if (digits.isEmpty()) "" else ".$digits")
    }

    override fun toString(): String = exactString
}

/**
 * The lumber tally rules, a pure port of the server's canonical rules
 * (the server's rules,
 * `lumber_bf_width_length_tally`, `listTotals`;: the named board-foot methods) in exact rational arithmetic,
 * as the Swift front's `LumberRules`, checked against the one shared vector file
 * (the Swift SDK). The server's figure is the one that counts; this is a preview.
 */
public object LumberRules {
    /** One board foot in cubic metres, exactly: 144 in³ at 2.54 cm per inch. */
    public val BOARD_FOOT_M3: LumberRat = LumberRat.of(2_359_737_216L, 1_000_000_000_000L)
    private val TWELVE = LumberRat.of(12)
    private val FOUR = LumberRat.of(4)
    private val THOUSAND = LumberRat.of(1000)

    /** `width_step`: the width section in inches, rounded down to; NONE keeps the full width. */
    public enum class WidthStep(public val raw: String, public val inches: LumberRat?) {
        WHOLE("1", LumberRat.ONE), HALF("0.5", LumberRat.HALF), QUARTER("0.25", LumberRat.of(1, 4)), NONE("none", null);
        public companion object { public fun of(raw: String): WidthStep? = entries.firstOrNull { it.raw == raw } }
    }

    /** `sm_round`: half feet down (the mill rule), unrounded, or the nearest whole foot (NHLA). */
    public enum class SMRound(public val raw: String) {
        FLOOR_HALF("floor_half"), EXACT("exact"), NEAREST_WHOLE("nearest_whole");
        public companion object { public fun of(raw: String): SMRound? = entries.firstOrNull { it.raw == raw } }
    }

    /** `sm_tie`: how an exact half rounds; NHLA alternates, the first tie of a bundle up, in tally order. */
    public enum class Tie(public val raw: String) {
        ALTERNATE("alternate_in_tally_order"), HALF_UP("half_up"), HALF_EVEN("half_even");
        public companion object { public fun of(raw: String): Tie? = entries.firstOrNull { it.raw == raw } }
    }

    /** `bf_places`: AUTO shows 2 decimals when a thickness is not whole inches (5/4, 6/4); WHOLE ("0") a whole BF. */
    public enum class BFPlaces(public val raw: String) {
        AUTO("auto"), WHOLE("0");
        public companion object { public fun of(raw: String): BFPlaces? = entries.firstOrNull { it.raw == raw } }
    }

    public data class Policies(
        public val widthStep: WidthStep = WidthStep.HALF,
        public val smRound: SMRound = SMRound.FLOOR_HALF,
        public val smTie: Tie = Tie.ALTERNATE,
        public val underFourQuarterAsFour: Boolean = true,
        public val bfPlaces: BFPlaces = if (smRound == SMRound.FLOOR_HALF) BFPlaces.WHOLE else BFPlaces.AUTO,
    )

    /** The named board-foot methods (`board_foot_method`, `rule.method`). */
    public enum class Method(public val raw: String, public val label: String) {
        NHLA_BOARD_MEASURE("nhla_board_measure", "NHLA board measure"),
        NOMINAL_PIECE_TALLY("nominal_piece_tally", "Nominal piece tally"),
        WIDTH_LENGTH_TALLY("width_length_tally", "Width & length tally (export)"),
        EXACT("exact", "Exact (no rounding)"),
        MILL_HALF_FOOT_DOWN("mill_half_foot_down", "Mill rule: half-foot, round down");

        /** The surface-measure policies of the three methods that are `lumber_bf_surface_measure`. */
        public val surfaceMeasurePolicies: Policies?
            get() = when (this) {
                NHLA_BOARD_MEASURE -> Policies(WidthStep.NONE, SMRound.NEAREST_WHOLE, Tie.ALTERNATE, true, BFPlaces.AUTO)
                EXACT -> Policies(WidthStep.NONE, SMRound.EXACT, Tie.ALTERNATE, true, BFPlaces.AUTO)
                MILL_HALF_FOOT_DOWN -> Policies(WidthStep.HALF, SMRound.FLOOR_HALF, Tie.ALTERNATE, true, BFPlaces.WHOLE)
                NOMINAL_PIECE_TALLY, WIDTH_LENGTH_TALLY -> null
            }

        /** A bundle tallied board by board under this method (thickness in quarters, lines in tally order). */
        public fun compute(lines: List<Line>, quarters: LumberRat): BundleResult {
            surfaceMeasurePolicies?.let { return surfaceMeasure(lines, quarters, it) }
            if (this == WIDTH_LENGTH_TALLY) return widthLengthTally(lines, quarters)
            val t = quarters / FOUR
            return nominalPieces(lines.map { NominalLine(it.count, t, it.widthIn ?: LumberRat.ZERO, it.lengthFt) })
        }

        public companion object { public fun of(raw: String): Method? = entries.firstOrNull { it.raw == raw } }
    }

    /** One tally line: `count` boards of one width (inches) and length (feet), in tally order. */
    public data class Line(public val count: Int, public val widthIn: LumberRat?, public val lengthFt: LumberRat, public val surfaceMeasure: LumberRat? = null)

    /** One line of the nominal piece tally: `count` pieces of one nominal size. */
    public data class NominalLine(public val count: Int, public val thicknessIn: LumberRat, public val widthIn: LumberRat, public val lengthFt: LumberRat)

    public data class Quantity(public val exact: LumberRat, public val reported: LumberRat, public val places: Int)

    public data class LineResult(
        public val count: Int,
        public val tallyWidthIn: LumberRat?,
        public val tallyLengthFt: LumberRat,
        public val surfaceMeasure: LumberRat?,
        public val boardFeet: LumberRat,
        public val tie: Boolean,
    )

    public data class LengthRow(public val lengthFt: LumberRat, public val pieces: Int, public val surfaceMeasure: LumberRat?, public val boardFeet: LumberRat)

    public data class BundleResult(
        public val pieces: Int,
        public val boardFeet: Quantity,
        public val mbf: Quantity,
        public val m3: Quantity,
        public val surfaceMeasure: LumberRat?,
        public val lines: List<LineResult>,
        public val byLength: List<LengthRow>,
        public val linealFeet: LumberRat?,
        public val ties: Int,
    )

    /** Board feet, MBF and nominal m³ from exact board feet: BF half up to `places`, m³ from the reported BF to 3 dp. */
    public fun quantities(exactBoardFeet: LumberRat, places: Int = 0): Triple<Quantity, Quantity, Quantity> {
        val reported = exactBoardFeet.roundedHalfUp(places)
        return Triple(
            Quantity(exactBoardFeet, reported, places),
            Quantity(exactBoardFeet / THOUSAND, reported / THOUSAND, 3),
            Quantity(exactBoardFeet * BOARD_FOOT_M3, (reported * BOARD_FOOT_M3).roundedHalfUp(3), 3),
        )
    }

    private class Rounder(private val tie: Tie) {
        private var nextUp = true
        var ties = 0

        fun round(exact: LumberRat): Pair<LumberRat, Boolean> {
            val fl = exact.floor
            val frac = exact - fl
            if (frac < LumberRat.HALF) return fl to false
            if (frac > LumberRat.HALF) return (fl + LumberRat.ONE) to false
            ties++
            return when (tie) {
                Tie.HALF_UP -> (fl + LumberRat.ONE) to true
                Tie.HALF_EVEN -> (if (fl.n.mod(TWO_BI).signum() == 0) fl else fl + LumberRat.ONE) to true
                Tie.ALTERNATE -> {
                    val up = nextUp
                    nextUp = !nextUp
                    (if (up) fl + LumberRat.ONE else fl) to true
                }
            }
        }
    }

    /** `lumber_bf_surface_measure` v1: hardwood board by board. Thickness in quarters (8 is 8/4). */
    public fun surfaceMeasure(lines: List<Line>, quarters: LumberRat, policies: Policies = Policies()): BundleResult {
        val q = if (policies.underFourQuarterAsFour && quarters < FOUR) FOUR else quarters
        val rounder = Rounder(policies.smTie)
        val results = lines.map { line ->
            val lengthFt = line.lengthFt.floor
            var sm = LumberRat.ZERO
            var tie = false
            var tallyWidth: LumberRat? = null
            if (line.surfaceMeasure != null) {
                sm = line.surfaceMeasure * line.count
            } else {
                val raw = line.widthIn ?: LumberRat.ZERO
                val width = policies.widthStep.inches?.let { raw.floorTo(it) } ?: raw
                tallyWidth = width
                val exact = width * lengthFt / TWELVE
                when (policies.smRound) {
                    SMRound.FLOOR_HALF -> sm = exact.floorTo(LumberRat.HALF) * line.count
                    SMRound.EXACT -> sm = exact * line.count
                    SMRound.NEAREST_WHOLE -> repeat(line.count) {
                        val (v, t) = rounder.round(exact)
                        tie = tie || t
                        sm += v
                    }
                }
            }
            LineResult(line.count, tallyWidth, lengthFt, sm, sm * q / FOUR, tie)
        }
        val places = if (policies.bfPlaces == BFPlaces.AUTO && !(q / FOUR).isInteger) 2 else 0
        val (bf, mbf, m3) = quantities(LumberRat.sum(results.map { it.boardFeet }), places)
        return BundleResult(
            lines.sumOf { it.count }, bf, mbf, m3, LumberRat.sum(results.map { it.surfaceMeasure!! }), results, lengthRows(results),
            LumberRat.sum(results.map { it.tallyLengthFt * it.count }), rounder.ties,
        )
    }

    /** `lumber_bf_nominal` v1 on several lines: Σ count × T × W × L / 12, no rounding per piece; a whole BF. */
    public fun nominalPieces(lines: List<NominalLine>, underOneInchAsOne: Boolean = true): BundleResult {
        val results = lines.map {
            val t = if (underOneInchAsOne && it.thicknessIn < LumberRat.ONE) LumberRat.ONE else it.thicknessIn
            LineResult(it.count, it.widthIn, it.lengthFt, null, t * it.widthIn * it.lengthFt * it.count / TWELVE, false)
        }
        val (bf, mbf, m3) = quantities(LumberRat.sum(results.map { it.boardFeet }))
        return BundleResult(lines.sumOf { it.count }, bf, mbf, m3, null, results, lengthRows(results), null, 0)
    }

    /**
     * `lumber_bf_width_length_tally` v1 (the export tally): each board's width to the nearest whole inch, an exact half
     * alternately up and down in tally order; lengths down to whole feet; BF exact, the bundle reported to a whole BF.
     */
    public fun widthLengthTally(lines: List<Line>, quarters: LumberRat, underFourQuarterAsFour: Boolean = true): BundleResult {
        val q = if (underFourQuarterAsFour && quarters < FOUR) FOUR else quarters
        val rounder = Rounder(Tie.ALTERNATE)
        val results = ArrayList<LineResult>()
        for (line in lines) {
            val lengthFt = line.lengthFt.floor
            val raw = line.widthIn ?: LumberRat.ZERO
            val classes = LinkedHashMap<LumberRat, Pair<Int, Boolean>>()
            repeat(line.count) {
                val (w, t) = rounder.round(raw)
                val c = classes[w]
                classes[w] = if (c == null) 1 to t else (c.first + 1) to c.second
            }
            for ((w, c) in classes) {
                results += LineResult(c.first, w, lengthFt, null, w * c.first * lengthFt / TWELVE * q / FOUR, c.second)
            }
        }
        val (bf, mbf, m3) = quantities(LumberRat.sum(results.map { it.boardFeet }))
        return BundleResult(lines.sumOf { it.count }, bf, mbf, m3, null, results, lengthRows(results), null, rounder.ties)
    }

    /**
     * A packing list's board feet under a convention: `exact` sums the unrounded bundle figures and rounds once (to
     * `places`), `reported` sums the figures as printed. Returns board feet, MBF and nominal m³.
     */
    public fun listTotals(bundles: List<Pair<LumberRat, LumberRat>>, exact: Boolean, places: Int = 0): Triple<LumberRat, LumberRat, LumberRat> {
        val bf = if (exact) LumberRat.sum(bundles.map { it.first }).roundedHalfUp(places) else LumberRat.sum(bundles.map { it.second })
        val m3s = bundles.map { quantities(it.first).third }
        val m3 = if (exact) LumberRat.sum(m3s.map { it.exact }).roundedHalfUp(3) else LumberRat.sum(m3s.map { it.reported })
        return Triple(bf, bf / THOUSAND, m3)
    }

    private fun lengthRows(results: List<LineResult>): List<LengthRow> {
        val rows = LinkedHashMap<LumberRat, LengthRow>()
        for (r in results) {
            val row = rows[r.tallyLengthFt] ?: LengthRow(r.tallyLengthFt, 0, r.surfaceMeasure?.let { LumberRat.ZERO }, LumberRat.ZERO)
            rows[r.tallyLengthFt] = LengthRow(
                r.tallyLengthFt, row.pieces + r.count,
                if (r.surfaceMeasure == null) row.surfaceMeasure else (row.surfaceMeasure ?: LumberRat.ZERO) + r.surfaceMeasure,
                row.boardFeet + r.boardFeet,
            )
        }
        return rows.values.sortedByDescending { it.lengthFt }
    }
}
