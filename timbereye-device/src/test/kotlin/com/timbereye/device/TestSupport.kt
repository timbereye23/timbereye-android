// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.device

import com.timbereye.capture.LogBox
import com.timbereye.capture.LogDetector
import com.timbereye.capture.ModelDescriptor
import com.timbereye.capture.NormalizedPoint
import com.timbereye.capture.NormalizedRect
import com.timbereye.capture.TagRead
import com.timbereye.json.Json
import java.io.File

internal fun loadVectors(suite: String): List<Map<*, *>> {
    val dir = File(System.getProperty("timbereye.vectors") ?: error("timbereye.vectors not set"))
    val root = Json.parse(File(dir, "$suite.json").readText()) as Map<*, *>
    return (root["cases"] as List<*>).map { it as Map<*, *> }
}

internal fun num(v: Any?): Double = when (v) {
    is Long -> v.toDouble()
    is Double -> v
    is Map<*, *> -> when (v["\$float"]) { "Infinity" -> Double.POSITIVE_INFINITY; "-Infinity" -> Double.NEGATIVE_INFINITY; else -> Double.NaN }
    else -> error("not a number: $v")
}

internal fun nums(v: Any?): List<Double> = (v as List<*>).map(::num)

internal fun pt(v: Any?): NormalizedPoint = nums(v).let { NormalizedPoint(it[0], it[1]) }

internal fun rect(v: Any?): NormalizedRect = nums(v).let { NormalizedRect(it[0], it[1], it[2], it[3]) }

internal fun tagOf(t: Map<*, *>): TagRead = TagRead(
    payload = t["payload"] as String, topLeft = pt(t["tl"]), topRight = pt(t["tr"]), bottomRight = pt(t["br"]), bottomLeft = pt(t["bl"]),
    boundingBox = rect(t["bbox"]),
)

internal fun boxes(v: Any?): List<LogBox>? = (v as? List<*>)?.map {
    it as Map<*, *>
    LogBox(rect(it["rect"]), num(it["confidence"]).toFloat(), it["label"] as String)
}

/** The vectors' comparison; equal non-finite values (a degenerate tag's infinite scale) compare equal. */
internal fun relClose(a: Double, b: Double, tol: Double): Boolean =
    a == b || (a.isNaN() && b.isNaN()) || Math.abs(a - b) <= tol * maxOf(1.0, Math.abs(a), Math.abs(b))

/** A buffer that only knows its size; crops record where they came from. */
internal class FakeBuffer(override val width: Int, override val height: Int, val origin: List<Int> = emptyList()) : PixelBuffer {
    var released = false
    val children = ArrayList<FakeBuffer>()

    override fun crop(x: Int, y: Int, width: Int, height: Int): PixelBuffer =
        FakeBuffer(width, height, listOf(x, y, width, height)).also { children.add(it) }

    override fun release() {
        released = true
    }
}

/** Answers detector calls in order from a script (null: nothing found). */
internal class ScriptedDetector(private val script: List<List<LogBox>?>) : LogDetector<PixelBuffer> {
    override val model: ModelDescriptor = ModelDescriptor("scripted", "1")
    val inputs = ArrayList<Pair<Int, Int>>()

    override fun detect(frame: PixelBuffer): List<LogBox> {
        inputs.add(frame.width to frame.height)
        return script.getOrNull(inputs.size - 1) ?: emptyList()
    }
}
