// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.json

/**
 * A small JSON tree reader and writer, so the journal needs no dependency (spec 4.4: the format is
 * plain files; the manifest is small and fully specified). Why not kotlinx-serialization-json: it
 * needs the serialization compiler plugin and adds a runtime to every host app for a document of
 * about twenty fixed shapes, and the journal must tolerate what the format document says readers
 * must tolerate (unknown keys, absent versus null) without annotations.
 *
 * Trees are `Map<String, Any?>`, `List<Any?>`, `String`, `Boolean`, `Long` (integer literals),
 * `Double` (everything else) and `null`.
 */
public object Json {
    public class ParseException(message: String) : Exception(message)

    /**
     * An explicit JSON `null` inside a map. A plain Kotlin `null` map value is omitted on write (the
     * journal and the API treat absent and null alike), but some request fields are `required` and
     * nullable (provenance), so they must be written as `null`.
     */
    public object Null

    public fun parse(text: String): Any? {
        val p = Reader(text)
        val v = p.value()
        p.ws()
        if (p.i != text.length) throw ParseException("trailing data at ${p.i}")
        return v
    }

    private class Reader(val s: String) {
        var i = 0

        fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
        }

        fun peek(): Char {
            if (i >= s.length) throw ParseException("unexpected end")
            return s[i]
        }

        fun value(): Any? {
            ws()
            return when (val c = peek()) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else throw ParseException("bad character '$c' at $i")
            }
        }

        fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) throw ParseException("bad literal at $i")
            i += word.length
            return v
        }

        fun obj(): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (peek() == '}') { i++; return m }
            while (true) {
                ws()
                val k = str()
                ws()
                if (peek() != ':') throw ParseException("expected ':' at $i")
                i++
                m[k] = value()
                ws()
                when (peek()) {
                    ',' -> i++
                    '}' -> { i++; return m }
                    else -> throw ParseException("expected ',' or '}' at $i")
                }
            }
        }

        fun arr(): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            ws()
            if (peek() == ']') { i++; return l }
            while (true) {
                l.add(value())
                ws()
                when (peek()) {
                    ',' -> i++
                    ']' -> { i++; return l }
                    else -> throw ParseException("expected ',' or ']' at $i")
                }
            }
        }

        fun str(): String {
            if (peek() != '"') throw ParseException("expected string at $i")
            i++
            val sb = StringBuilder()
            while (true) {
                val c = peek()
                i++
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        when (val e = peek()) {
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            'r' -> sb.append('\r')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'u' -> {
                                if (i + 5 > s.length) throw ParseException("bad escape")
                                sb.append(s.substring(i + 1, i + 5).toInt(16).toChar())
                                i += 4
                            }
                            '"', '\\', '/' -> sb.append(e)
                            else -> throw ParseException("bad escape '\\$e'")
                        }
                        i++
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun num(): Any {
            val st = i
            var integral = true
            while (i < s.length) {
                val c = s[i]
                if (c in '0'..'9' || c == '-' || c == '+') i++
                else if (c == '.' || c == 'e' || c == 'E') { integral = false; i++ }
                else break
            }
            val t = s.substring(st, i)
            return try {
                if (integral) t.toLongOrNull() ?: t.toDouble() else t.toDouble()
            } catch (e: NumberFormatException) {
                throw ParseException("bad number '$t'")
            }
        }
    }

    /** Pretty-prints with sorted keys, two-space indent; null map values are omitted (as Swift does). */
    public fun write(value: Any?): String {
        val sb = StringBuilder()
        emit(sb, value, 0)
        sb.append('\n')
        return sb.toString()
    }

    /**
     * Compact form for request bodies: no whitespace, keys sorted, null map values omitted. The same
     * tree always yields the same bytes, which keeps an `Idempotency-Key` retry byte-identical.
     */
    public fun writeCompact(value: Any?): String {
        val sb = StringBuilder()
        emitCompact(sb, value)
        return sb.toString()
    }

    private fun emitCompact(sb: StringBuilder, v: Any?) {
        when (v) {
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for (k in v.entries.filter { it.value != null }.map { it.key as String }.sorted()) {
                    if (!first) sb.append(',')
                    first = false
                    string(sb, k)
                    sb.append(':')
                    emitCompact(sb, v[k])
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                v.forEachIndexed { n, x -> if (n > 0) sb.append(','); emitCompact(sb, x) }
                sb.append(']')
            }
            else -> emit(sb, v, 0)
        }
    }

    private fun indent(sb: StringBuilder, n: Int) {
        for (k in 0 until n) sb.append("  ")
    }

    private fun emit(sb: StringBuilder, v: Any?, depth: Int) {
        when (v) {
            null, Null -> sb.append("null")
            is Boolean -> sb.append(v.toString())
            is Int -> sb.append(v.toString())
            is Long -> sb.append(v.toString())
            is Double -> {
                require(v.isFinite()) { "non-finite number in manifest" }
                sb.append(v.toString())
            }
            is String -> string(sb, v)
            is Map<*, *> -> {
                val keys = v.entries.filter { it.value != null }.map { it.key as String }.sorted()
                if (keys.isEmpty()) { sb.append("{}"); return }
                sb.append("{\n")
                keys.forEachIndexed { n, k ->
                    indent(sb, depth + 1)
                    string(sb, k)
                    sb.append(": ")
                    emit(sb, v[k], depth + 1)
                    if (n < keys.size - 1) sb.append(',')
                    sb.append('\n')
                }
                indent(sb, depth)
                sb.append('}')
            }
            is List<*> -> {
                if (v.isEmpty()) { sb.append("[]"); return }
                // Coordinate arrays stay on one line: they are numbers only.
                if (v.all { it is Double }) {
                    sb.append('[')
                    v.forEachIndexed { n, x -> if (n > 0) sb.append(", "); emit(sb, x, depth) }
                    sb.append(']')
                    return
                }
                sb.append("[\n")
                v.forEachIndexed { n, x ->
                    indent(sb, depth + 1)
                    emit(sb, x, depth + 1)
                    if (n < v.size - 1) sb.append(',')
                    sb.append('\n')
                }
                indent(sb, depth)
                sb.append(']')
            }
            else -> throw IllegalArgumentException("unsupported JSON value ${v::class}")
        }
    }

    private fun string(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }
}

/** ISO 8601 UTC with milliseconds, without `java.time` (API 26) or `SimpleDateFormat` locale traps. */
public object IsoDates {
    public fun format(epochMillis: Long): String {
        val days = Math.floorDiv(epochMillis, 86_400_000L)
        val msOfDay = Math.floorMod(epochMillis, 86_400_000L)
        // Howard Hinnant's civil_from_days.
        val z = days + 719_468
        val era = Math.floorDiv(z, 146_097L)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val y0 = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        val y = if (m <= 2) y0 + 1 else y0
        val h = msOfDay / 3_600_000
        val mi = msOfDay / 60_000 % 60
        val s = msOfDay / 1000 % 60
        val ms = msOfDay % 1000
        return String.format(java.util.Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d.%03dZ", y, m, d, h, mi, s, ms)
    }

    /** Accepts `Z` or a numeric offset, with or without fractional seconds. Null when malformed. */
    public fun parse(text: String): Long? {
        val m = REGEX.matchEntire(text) ?: return null
        val ys = m.groupValues[1]
        val mos = m.groupValues[2]
        val ds = m.groupValues[3]
        val hs = m.groupValues[4]
        val mis = m.groupValues[5]
        val ss = m.groupValues[6]
        val frac = m.groupValues[7]
        val zone = m.groupValues[8]
        val y = ys.toLong()
        val mo = mos.toInt()
        val d = ds.toInt()
        if (mo !in 1..12 || d !in 1..31) return null
        // days_from_civil
        val yy = if (mo <= 2) y - 1 else y
        val era = Math.floorDiv(yy, 400L)
        val yoe = yy - era * 400
        val doy = (153 * (if (mo > 2) mo - 3 else mo + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val days = era * 146_097 + doe - 719_468
        val ms = if (frac.isEmpty()) 0L else (frac + "00").substring(0, 3).toLong()
        var t = days * 86_400_000L + hs.toLong() * 3_600_000 + mis.toLong() * 60_000 + ss.toLong() * 1000 + ms
        if (zone != "Z" && zone != "z") {
            val sign = if (zone[0] == '-') -1 else 1
            val oh = zone.substring(1, 3).toLong()
            val om = zone.substring(zone.length - 2).toLong()
            t -= sign * (oh * 60 + om) * 60_000
        }
        return t
    }

    private val REGEX = Regex("""(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(Z|z|[+-]\d{2}:?\d{2})""")
}
