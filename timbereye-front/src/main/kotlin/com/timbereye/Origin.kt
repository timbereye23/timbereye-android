// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

// Origin: a load tied to a tract (the Timbereye origin specification). The worker ties a load to a tract once, when it is made or
// later; the phone pre-selects the tract its location lies inside, else the one it last used. Never required. Swift's
// is the same.

/** A tract (a harvest plot: the API's place of type `tract`) a load can be tied to. */
public data class Tract(
    /** The place id (`plc_...`). */
    val id: String,
    val name: String,
    /** The server tied the load to it because a scan's location lay inside its boundary (no person chose it). */
    val fromLocation: Boolean = false,
) {
    internal fun tree(): Map<String, Any?> = mapOf("id" to id, "name" to name, "from_location" to fromLocation.takeIf { it })

    internal companion object {
        fun of(v: Any?): Tract? {
            val m = v as? Map<*, *> ?: return null
            val id = m["id"] as? String ?: return null
            return Tract(id, m["name"] as? String ?: id, m["from_location"] == true)
        }
    }
}

/** What New group offers for its Tract choice. */
public data class TractChoices(
    /** The organisation's tracts by name. */
    val tracts: List<Tract>,
    /** The tract the phone's location lies inside (by more than the fix's accuracy), if any. */
    val suggested: Tract?,
    /** The tract this phone last tied a load to. */
    val last: Tract?,
) {
    /** The one to pre-select: where the phone is, else the last one used. */
    val preselected: Tract? get() = suggested ?: last
}
