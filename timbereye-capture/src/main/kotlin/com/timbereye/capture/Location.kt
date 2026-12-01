// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.

package com.timbereye.capture

/** SDK identity recorded in provenance and the journal. */
public object TimbereyeSDK {
    public const val NAME: String = "timbereye-kotlin"
    /** The release version of this SDK. */
    public const val VERSION: String = "0.1.0"
}

/**
 * A device location fix (API `Location`). Time is epoch milliseconds (UTC): `java.time` is not
 * available below API 26 without desugaring, and the journal only needs millisecond precision.
 */
public data class LocationFix(
    val lat: Double,
    val lon: Double,
    val accuracyM: Double? = null,
    val capturedAtMillis: Long,
)
