// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.ui.Modifier
import com.timbereye.capture.ui.TimbereyeTheme

/**
 * What to scan, for the Activity entry: a group your backend created (by id), or one opened by your reference.
 * The same options as the composable.
 */
public class ScannerRequest private constructor(
    public val groupId: String?,
    public val reference: String?,
    public val kind: GroupKind?,
    public val name: String?,
    public val options: ScannerOptions,
    /** For a reference: which of its groups (the default continues the one last active within 12 hours, else starts a new one). */
    public val existing: ExistingGroupChoice,
) {
    public constructor(groupId: String, options: ScannerOptions = ScannerOptions()) : this(groupId, null, null, null, options, ExistingGroupChoice.Auto)

    public constructor(
        reference: String, kind: GroupKind, name: String? = null, options: ScannerOptions = ScannerOptions(),
        existing: ExistingGroupChoice = ExistingGroupChoice.Auto,
    ) : this(null, reference, kind, name, options, existing)
}

/**
 * The scanner for View-based apps:
 *
 * ```kotlin
 * val scan = registerForActivityResult(TimbereyeScannerContract()) { result -> result?.let { show(it.logs.size, it.volume.m3) } }
 * scan.launch(ScannerRequest(groupId = "grp_7QxV3m"))
 * ```
 *
 * The result is the group's [GroupResult] as it is when the worker leaves the scanner (everything scanned is saved
 * and uploads when there is signal; opening the scanner again continues the group).
 */
public class TimbereyeScannerContract : ActivityResultContract<ScannerRequest, GroupResult?>() {
    override fun createIntent(context: Context, input: ScannerRequest): Intent {
        val o = input.options
        return Intent(context, TimbereyeScannerActivity::class.java)
            .putExtra(GROUP_ID, input.groupId).putExtra(REFERENCE, input.reference).putExtra(KIND, input.kind?.raw).putExtra(NAME, input.name).putExtra(EXISTING, input.existing.wire)
            .putExtra(MODES, o.modes.map { it.name }.toTypedArray())
            .putExtra(SPEC_SPECIES, o.spec.species).putExtra(SPEC_GRADE, o.spec.grade).putExtra(LOCK, o.lockSpec).putExtra(UNITS, o.units.name)
            .apply { o.spec.lengthM?.let { putExtra(SPEC_LENGTH, it) } }
            .putExtra(CHOICE_SPECIES, o.choices.species.toTypedArray()).putExtra(CHOICE_LENGTHS, o.choices.lengthsM.toDoubleArray())
            .putExtra(CHOICE_GRADES, o.choices.grades.toTypedArray())
    }

    override fun parseResult(resultCode: Int, intent: Intent?): GroupResult? {
        if (resultCode != Activity.RESULT_OK) return null
        val local = intent?.getStringExtra(RESULT_GROUP) ?: return null
        return Timbereye.engineOrNull()?.groupByLocalId(local)?.result
    }

    internal companion object {
        const val GROUP_ID = "com.timbereye.group_id"
        const val REFERENCE = "com.timbereye.reference"
        const val KIND = "com.timbereye.kind"
        const val NAME = "com.timbereye.name"
        const val EXISTING = "com.timbereye.existing"
        const val MODES = "com.timbereye.modes"
        const val SPEC_SPECIES = "com.timbereye.spec_species"
        const val SPEC_LENGTH = "com.timbereye.spec_length_m"
        const val SPEC_GRADE = "com.timbereye.spec_grade"
        const val LOCK = "com.timbereye.lock_spec"
        const val UNITS = "com.timbereye.units"
        const val CHOICE_SPECIES = "com.timbereye.choice_species"
        const val CHOICE_LENGTHS = "com.timbereye.choice_lengths_m"
        const val CHOICE_GRADES = "com.timbereye.choice_grades"
        const val RESULT_GROUP = "com.timbereye.result_local_group"

        fun options(i: Intent): ScannerOptions = ScannerOptions(
            modes = i.getStringArrayExtra(MODES)?.mapNotNull { n -> ScanMode.entries.firstOrNull { it.name == n } } ?: ScanMode.entries,
            spec = LogSpec(if (i.hasExtra(SPEC_LENGTH)) i.getDoubleExtra(SPEC_LENGTH, 0.0) else null, i.getStringExtra(SPEC_SPECIES), i.getStringExtra(SPEC_GRADE)),
            lockSpec = i.getBooleanExtra(LOCK, false),
            choices = SpecChoices(
                i.getStringArrayExtra(CHOICE_SPECIES)?.toList().orEmpty(), i.getDoubleArrayExtra(CHOICE_LENGTHS)?.toList().orEmpty(),
                i.getStringArrayExtra(CHOICE_GRADES)?.toList().orEmpty(),
            ),
            units = DisplayUnits.entries.firstOrNull { it.name == i.getStringExtra(UNITS) } ?: DisplayUnits.Metric,
        )
    }
}

/** Hosts the scanner for [TimbereyeScannerContract]. Declared in the SDK's manifest; apps do not start it directly. */
public class TimbereyeScannerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        val engine = Timbereye.engine(this)
        val groupId = i.getStringExtra(TimbereyeScannerContract.GROUP_ID)
        val group = if (groupId != null) engine.group(groupId)
        else engine.group(
            i.getStringExtra(TimbereyeScannerContract.REFERENCE).orEmpty(), i.getStringExtra(TimbereyeScannerContract.NAME),
            GroupKind(i.getStringExtra(TimbereyeScannerContract.KIND).orEmpty()),
            ExistingGroupChoice.entries.firstOrNull { it.wire == i.getStringExtra(TimbereyeScannerContract.EXISTING) } ?: ExistingGroupChoice.Auto,
        )
        val model = ScannerModel(group, TimbereyeScannerContract.options(i), engine)
        // Leaving the scanner (back) is the result: the group as it is then.
        setResult(Activity.RESULT_OK, Intent().putExtra(TimbereyeScannerContract.RESULT_GROUP, group.localId))
        setContent {
            TimbereyeTheme { ScannerRoot(model, Modifier, null) }
        }
    }
}
