// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.golden

import java.io.File
import kotlin.math.abs
import kotlin.math.max

/** Loads a suite from the Swift package's vector directory (single source of truth). */
internal fun loadSuite(name: String): Pair<Map<String, Any?>, List<Map<String, Any?>>> {
    val dir = File(System.getProperty("timbereye.vectors") ?: error("timbereye.vectors not set"))
    val file = File(dir, "$name.json")
    @Suppress("UNCHECKED_CAST")
    val root = Json.parse(file.readText(Charsets.UTF_8)) as Map<String, Any?>
    require(root["schema"] == "timbereye.golden/v1") { "unexpected schema" }
    require(root["suite"] == name)
    @Suppress("UNCHECKED_CAST")
    return root to (root["cases"] as List<Map<String, Any?>>)
}

/** Result of comparing one suite. */
internal class SuiteReport(val suite: String, val cases: Int) {
    val failures = ArrayList<String>()
    var worstStrict = 0.0
    var worstFloat32 = 0.0
    var inexactNumbers = 0
    var numbers = 0
    var failingCases = HashSet<String>()

    fun summary(): String =
        "GOLDEN $suite cases=$cases failed=${failingCases.size} numbers=$numbers inexact=$inexactNumbers " +
            "worst_rel_strict=$worstStrict worst_rel_float32_fields=$worstFloat32"
}

/**
 * Compares `expected` against `actual` as trees: same keys, same array lengths, numbers within
 * `|a - b| <= 1e-9 * max(1, |a|, |b|)`, or relative 1e-6 for keys listed in [float32Keys].
 * The metric reported as "worst" is `|a - b| / max(1, |a|, |b|)`.
 */
internal fun compare(report: SuiteReport, caseId: String, path: String, expected: Any?, actual: Any?, float32Keys: Set<String>, float32: Boolean = false) {
    fun fail(msg: String) {
        report.failingCases.add(caseId)
        if (report.failures.size < 40) report.failures.add("$caseId $path: $msg")
    }
    when {
        expected == null || actual == null -> if (expected != actual) fail("expected=$expected actual=$actual")
        expected is Map<*, *> -> {
            if (actual !is Map<*, *>) return fail("expected object, got $actual")
            if (expected.keys != actual.keys) return fail("keys differ: expected ${expected.keys} actual ${actual.keys}")
            for (k in expected.keys) {
                compare(report, caseId, "$path.$k", expected[k], actual[k], float32Keys, float32 || (k as String) in float32Keys)
            }
        }
        expected is List<*> -> {
            if (actual !is List<*>) return fail("expected array, got $actual")
            if (expected.size != actual.size) return fail("length ${expected.size} vs ${actual.size}")
            for (i in expected.indices) compare(report, caseId, "$path[$i]", expected[i], actual[i], float32Keys, float32)
        }
        expected is Number -> {
            if (actual !is Number) return fail("expected number $expected, got $actual")
            val a = expected.toDouble()
            val b = actual.toDouble()
            report.numbers++
            if (a.isNaN() && b.isNaN()) return
            if (a.toRawBits() != b.toRawBits()) report.inexactNumbers++
            if (a == b) return
            val diff = abs(a - b) / max(1.0, max(abs(a), abs(b)))
            val limit = if (float32) 1e-6 else 1e-9
            if (float32) report.worstFloat32 = max(report.worstFloat32, diff) else report.worstStrict = max(report.worstStrict, diff)
            if (diff.isNaN() || diff > limit) fail("expected $a actual $b rel $diff (limit $limit)")
        }
        else -> if (expected != actual) fail("expected=$expected actual=$actual")
    }
}

/** Runs every case of [name] through [runner] and compares with `expected`. */
internal fun runSuite(name: String, float32Keys: Set<String> = emptySet(), runner: (Map<String, Any?>) -> Any?): SuiteReport {
    val (_, cases) = loadSuite(name)
    val report = SuiteReport(name, cases.size)
    for (c in cases) {
        val id = c["id"] as String
        @Suppress("UNCHECKED_CAST")
        val input = c["input"] as Map<String, Any?>
        val actual = try {
            runner(input)
        } catch (e: Throwable) {
            report.failingCases.add(id)
            report.failures.add("$id: runner threw $e")
            continue
        }
        compare(report, id, "", c["expected"], actual, float32Keys)
    }
    println(report.summary())
    return report
}

// --- helpers to read vector inputs ---
internal fun Any?.arr(): List<Any?> = this as List<*>
@Suppress("UNCHECKED_CAST")
internal fun Any?.obj(): Map<String, Any?> = this as Map<String, Any?>
internal fun Any?.dbl(): Double = (this as Number).toDouble()
internal fun Any?.int(): Int = (this as Number).toInt()
internal fun Any?.optInt(): Int? = (this as Number?)?.toInt()
internal fun Any?.optDbl(): Double? = (this as Number?)?.toDouble()
internal fun Any?.str(): String = this as String
internal fun Any?.bool(): Boolean = this as Boolean
