// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import com.timbereye.json.Json
import java.io.File

// The account's species catalogue (`GET /species`, allowed for phone credentials), for a species picker when the app
// gives no choices of its own. The last answer is kept on the phone (`species.json` beside the journal), so the picker
// works offline. Display only: a species is a code written on the group's spec, as before. (Swift.)

/** One species a worker can pick: its code (what is stored) and its name (what is shown). */
public data class SpeciesChoice(val code: String, val name: String) {
    internal companion object {
        fun load(f: File): List<SpeciesChoice> = runCatching {
            (Json.parse(f.readText()) as List<*>).mapNotNull { e -> (e as? Map<*, *>)?.let { m -> (m["code"] as? String)?.let { SpeciesChoice(it, m["name"] as? String ?: it) } } }
        }.getOrDefault(emptyList())
    }
}

/**
 * What a worker reads for a species [code]: its name in this catalogue ("Radiata pine" for `PIRA`), or the code itself
 * when the catalogue is empty (never read on this phone) or does not list it.
 */
public fun List<SpeciesChoice>.nameOf(code: String): String = firstOrNull { it.code == code }?.name ?: code
