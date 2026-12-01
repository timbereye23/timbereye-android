// Copyright 2026 Timbereye, Inc.
// SPDX-License-Identifier: Apache-2.0
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
// except in compliance with the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in
// writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
package com.timbereye.capture.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.timbereye.capture.ItemAttributes
import com.timbereye.sync.ScanState
import com.timbereye.sync.ScanStatusView

/** The group spec (spec 2.4): what every item scanned into the group takes as its defaults. */
public data class GroupSpec(
    val species: String? = null,
    val lengthM: Double? = null,
    val grade: String? = null,
    /** Nominal diameter class (e.g. "12\"" or a local class name); informational on the device. */
    val diameterClass: String? = null,
) {
    public fun toAttributes(): ItemAttributes = ItemAttributes(species = species, lengthMeters = lengthM, grade = grade)
}

/**
 * Species, length, grade, diameter class. Editable only when the capture token was minted with
 * `spec: write`; otherwise read-only (the default, `spec: read`).
 */
@Composable
public fun GroupSpecSheet(spec: GroupSpec, editable: Boolean, onSave: (GroupSpec) -> Unit, onClose: () -> Unit) {
    var species by remember { mutableStateOf(spec.species.orEmpty()) }
    var length by remember { mutableStateOf(spec.lengthM?.toString().orEmpty()) }
    var grade by remember { mutableStateOf(spec.grade.orEmpty()) }
    var dclass by remember { mutableStateOf(spec.diameterClass.orEmpty()) }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.te_group_spec), style = MaterialTheme.typography.headlineSmall)
        if (!editable) Text(stringResource(R.string.te_spec_read_only), color = TimbereyeColors.Muted)
        Field(R.string.te_spec_species, species, editable) { species = it }
        Field(R.string.te_spec_length, length, editable, KeyboardType.Decimal) { length = it }
        Field(R.string.te_spec_grade, grade, editable) { grade = it }
        Field(R.string.te_spec_diameter_class, dclass, editable) { dclass = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onClose, modifier = Modifier.heightIn(min = LargeTouchTarget)) { Text(stringResource(R.string.te_close)) }
            if (editable) {
                Button(
                    onClick = {
                        onSave(GroupSpec(species.ifBlank { null }, length.replace(',', '.').toDoubleOrNull(), grade.ifBlank { null }, dclass.ifBlank { null }))
                    },
                    modifier = Modifier.weight(1f).heightIn(min = LargeTouchTarget),
                ) { Text(stringResource(R.string.te_save)) }
            }
        }
    }
}

@Composable
private fun Field(label: Int, value: String, editable: Boolean, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(stringResource(label)) }, readOnly = !editable, enabled = true, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard), modifier = Modifier.fillMaxWidth(),
    )
}

/** Honest per-scan upload state (spec 4.4). */
@Composable
public fun SyncStatusList(statuses: List<ScanStatusView>, titles: Map<String, String>, onRetry: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.te_sync_title), style = MaterialTheme.typography.titleLarge)
        if (statuses.isEmpty()) Text(stringResource(R.string.te_sync_none), color = TimbereyeColors.Muted)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(statuses.reversed(), key = { it.scanId }) { s -> SyncRow(s, titles[s.scanId] ?: s.scanId.take(8), onRetry) }
        }
    }
}

@Composable
private fun SyncRow(s: ScanStatusView, title: String, onRetry: (String) -> Unit) {
    Panel {
        Text(title, style = MaterialTheme.typography.titleMedium)
        val state = stringResource(
            when (s.state) {
                ScanState.CAPTURED -> R.string.te_sync_state_captured
                ScanState.SYNCING -> R.string.te_sync_state_syncing
                ScanState.SYNCED -> R.string.te_sync_state_synced
                ScanState.REFINED -> R.string.te_sync_state_refined
            },
        )
        Text(state, color = if (s.state == ScanState.SYNCED || s.state == ScanState.REFINED) TimbereyeColors.Ok else TimbereyeColors.Ink)
        if (s.imagesTotal > 0) {
            val res = androidx.compose.ui.platform.LocalContext.current.resources
            Text(res.getQuantityString(R.plurals.te_sync_images, s.imagesTotal, s.imagesConfirmed, s.imagesTotal), color = TimbereyeColors.Muted)
        }
        s.failure?.let { f ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.te_sync_failed, f.message), color = TimbereyeColors.Error, modifier = Modifier.weight(1f))
                Button(onClick = { onRetry(s.scanId) }, modifier = Modifier.heightIn(min = LargeTouchTarget)) { Text(stringResource(R.string.te_sync_retry)) }
            }
        }
    }
}

/** Camera permission (required) with the location note (optional). */
@Composable
public fun PermissionScreen(denied: Boolean, onAllow: () -> Unit) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
        Text(stringResource(R.string.te_permission_camera_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.te_permission_camera_body), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(R.string.te_permission_location_body), style = MaterialTheme.typography.bodyLarge, color = TimbereyeColors.Muted)
        if (denied) Text(stringResource(R.string.te_permission_denied), color = TimbereyeColors.Error, style = MaterialTheme.typography.bodyLarge)
        Button(onClick = onAllow, modifier = Modifier.fillMaxWidth().heightIn(min = LargeTouchTarget)) { Text(stringResource(R.string.te_permission_allow)) }
    }
}
