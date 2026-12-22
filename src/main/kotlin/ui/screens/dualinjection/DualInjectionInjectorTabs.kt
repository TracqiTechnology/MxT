package ui.screens.dualinjection

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.presets.InjectorPresets
import domain.model.presets.InjectorType
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.writeLabel
import ui.theme.TqTheme
import java.util.Locale

// ── Port Injector Scaling Tab ─────────────────────────────────────────

@Composable
internal fun PortInjectorTab(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    vm: DualInjectionViewModel
) {
    val scrollState = rememberScrollState()
    val port = state.port

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Port Injector (PFI) Scaling", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "MED17 2.5T dual-fuel: port injectors deliver fuel into the intake manifold. " +
                        "Compute KRKATE_PFI scale factor when upgrading port injectors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "te_pfi = rk_w × KRKATE_PFI × portShare + TVUB_PFI(ubat)",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // Old injector
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Stock Port Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    var pfiPresetExpanded by remember { mutableStateOf(false) }
                    Box {
                        OutlinedButton(onClick = { pfiPresetExpanded = true }) { Text("Presets") }
                        DropdownMenu(expanded = pfiPresetExpanded, onDismissRequest = { pfiPresetExpanded = false }) {
                            InjectorPresets.engines.forEach { engine ->
                                val presets = InjectorPresets.byEngineAndType(engine, InjectorType.PFI)
                                if (presets.isNotEmpty()) {
                                    DropdownMenuItem(text = { Text(engine, fontWeight = FontWeight.Bold) }, onClick = {}, enabled = false)
                                    presets.forEach { preset ->
                                        DropdownMenuItem(
                                            text = { Text("  ${preset.name} (${preset.flowRateCcPerMin} cc/min @ ${preset.fuelPressureBar} bar gauge)") },
                                            onClick = {
                                                vm.applyPortPreset(preset.flowRateCcPerMin, preset.fuelPressureBar)
                                                pfiPresetExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = port.oldFlowRate, onValueChange = { vm.updatePortOldFlowRate(it) }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = port.oldPressure, onValueChange = { vm.updatePortOldPressure(it) }, label = { Text("Fuel Pressure (bar, gauge)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = port.oldDeadTime, onValueChange = { vm.updatePortOldDeadTime(it) }, label = { Text("Dead Time @ 14V (ms)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
            }
        }

        // New injector
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("New Port Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = port.newFlowRate, onValueChange = { vm.updatePortNewFlowRate(it) }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = port.newPressure, onValueChange = { vm.updatePortNewPressure(it) }, label = { Text("Fuel Pressure (bar, gauge)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = port.newDeadTime, onValueChange = { vm.updatePortNewDeadTime(it) }, label = { Text("Dead Time @ 14V (ms)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = port.newTvubPairs,
                    onValueChange = { vm.updatePortNewTvubPairs(it) },
                    label = { Text("TVUB_PFI Voltage Table (optional, e.g. 8:1.8, 12:1.0, 14:0.78)") },
                    modifier = Modifier.fillMaxWidth().testTag("dual-injection-tvub-pairs"),
                    singleLine = true
                )
            }
        }

        // Calculate button
        Button(onClick = { vm.calculatePortScaling() }) {
            Text("Calculate Port KRKATE Scale Factor")
        }
        port.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        port.scalingResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Result", style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "KRKATE_PFI scale factor: %.6f".format(Locale.ROOT, result.scaleFactor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )
                    val cur = port.currentKrktePfi
                    if (cur != null) {
                        val newValue = cur * result.scaleFactor
                        Text(
                            "Current KRKATE_PFI: %.6f  →  New: %.6f".format(Locale.ROOT, cur, newValue),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace
                        )
                    } else {
                        Text(
                            "KRKATE_PFI_new = KRKATE_PFI_old × %.6f".format(Locale.ROOT, result.scaleFactor),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (result.warnings.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        result.warnings.forEach { warning ->
                            Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // Write to Binary
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Write to Binary", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 12.dp))

                WritePfiPrerequisiteRow("BIN file", if (state.binLoaded) state.binFileName!! else "Not loaded", state.binLoaded)
                WritePfiPrerequisiteRow("KRKATE_PFI map", if (port.pfiMapConfigured) port.pfiMap!!.first.tableName else "Not configured", port.pfiMapConfigured)
                WritePfiPrerequisiteRow("Scale factor", if (port.scalingResult != null) "%.6f".format(Locale.ROOT, port.scalingResult.scaleFactor) else "Not calculated", port.scalingResult != null)
                if (port.currentKrktePfi != null) {
                    Text(
                        "KRKATE_PFI in BIN: %.6f ms/%%".format(Locale.ROOT, port.currentKrktePfi),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp).testTag("dual-injection-pfi-current")
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { vm.requestPortKrkteWrite(writeTarget) },
                        enabled = state.canWritePortKrkte && writeTarget.isWritable
                    ) {
                        Text(writeTarget.writeLabel("KRKATE_PFI"))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    WriteStatusLine(
                        status = port.writeOutcome.toWriteStatus(),
                        modifier = Modifier.testTag("dual-injection-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (port.ds1Slots.hasSlots) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Text(
                        "DS1 Map-Switch KRKATE_PFI Slots (${port.ds1Slots.totalCount} detected: " +
                            "${port.ds1Slots.gasolineSlots.size} Gasoline + ${port.ds1Slots.ethanolSlots.size} Ethanol)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "On DS1, map-switch KRKATE_PFI scalars overwrite the native scalar. Each slot scales " +
                            "from its own current BIN value × scaleFactor, preserving E0 vs E100 ratios.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 6.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = port.ds1Scope == Ds1KrkateSlotScope.ALL_GASOLINE,
                            onClick = { vm.setPortDs1Scope(Ds1KrkateSlotScope.ALL_GASOLINE) },
                            label = { Text("Gasoline (${port.ds1Slots.gasolineSlots.size})") },
                            modifier = Modifier.testTag("dual-injection-pfi-ds1-scope-gas")
                        )
                        FilterChip(
                            selected = port.ds1Scope == Ds1KrkateSlotScope.ALL_ETHANOL,
                            onClick = { vm.setPortDs1Scope(Ds1KrkateSlotScope.ALL_ETHANOL) },
                            label = { Text("Ethanol (${port.ds1Slots.ethanolSlots.size})") },
                            modifier = Modifier.testTag("dual-injection-pfi-ds1-scope-eth")
                        )
                        FilterChip(
                            selected = port.ds1Scope == Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
                            onClick = { vm.setPortDs1Scope(Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE) },
                            label = { Text("All Slots + Native (${port.ds1TargetCount})") },
                            modifier = Modifier.testTag("dual-injection-pfi-ds1-scope-all")
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = { vm.requestPortDs1Write(writeTarget) },
                            enabled = state.binLoaded && port.scalingResult != null && port.ds1TargetCount > 0 && writeTarget.isWritable,
                            modifier = Modifier.testTag("dual-injection-pfi-write-ds1")
                        ) {
                            Text(writeTarget.writeLabel("DS1 KRKATE_PFI (${port.ds1TargetCount})"))
                        }
                        WriteStatusLine(
                            status = port.ds1WriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("dual-injection-pfi-ds1-status")
                        )
                    }
                }

                if (port.tvubResult != null && port.tvubPfiMap != null) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Text(
                        "TVUB_PFI table in BIN: ${port.tvubPfiMap.first.tableName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = { vm.requestPortTvubWrite(writeTarget) },
                            enabled = state.binLoaded && writeTarget.isWritable,
                            modifier = Modifier.testTag("dual-injection-write-tvub")
                        ) {
                            Text(writeTarget.writeLabel("TVUB_PFI"))
                        }
                        WriteStatusLine(
                            status = port.tvubWriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("dual-injection-tvub-write-status")
                        )
                    }
                }

                if (!state.canWritePortKrkte) {
                    val message = when {
                        !state.binLoaded -> "Load a BIN file to write."
                        !port.pfiMapConfigured -> "Configure the KRKATE_PFI map definition in Setup."
                        port.scalingResult == null -> "Calculate a scale factor first."
                        else -> ""
                    }
                    if (message.isNotEmpty()) {
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun WritePfiPrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text("$label:", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(100.dp))
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ── Direct Injector Scaling Tab ───────────────────────────────────────

@Composable
internal fun DirectInjectorTab(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    vm: DualInjectionViewModel
) {
    val scrollState = rememberScrollState()
    val direct = state.direct

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Direct Injector (GDI) Scaling", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "MED17 2.5T dual-fuel: direct injectors deliver fuel into the combustion chamber " +
                        "at high pressure (nominal 240 bar abs at full load). Compute KRKATE_GDI scale factor when upgrading DI injectors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "te_gdi = rk_w × KRKATE_GDI × (1 − portShare)",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Note: DI dead time (TVUB_GDI) is not tunable on MED17. " +
                        "The DI driver firmware handles injector timing internally.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }

        // Old DI injector
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Stock Direct Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    var gdiPresetExpanded by remember { mutableStateOf(false) }
                    Box {
                        OutlinedButton(onClick = { gdiPresetExpanded = true }) { Text("Presets") }
                        DropdownMenu(expanded = gdiPresetExpanded, onDismissRequest = { gdiPresetExpanded = false }) {
                            InjectorPresets.engines.forEach { engine ->
                                val presets = InjectorPresets.byEngineAndType(engine, InjectorType.GDI)
                                if (presets.isNotEmpty()) {
                                    DropdownMenuItem(text = { Text(engine, fontWeight = FontWeight.Bold) }, onClick = {}, enabled = false)
                                    presets.forEach { preset ->
                                        DropdownMenuItem(
                                            text = { Text("  ${preset.name} (${preset.flowRateCcPerMin} cc/min @ ${preset.fuelPressureBar} bar abs)") },
                                            onClick = {
                                                vm.applyDirectPreset(preset.flowRateCcPerMin, preset.fuelPressureBar)
                                                gdiPresetExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = direct.oldFlowRate, onValueChange = { vm.updateDirectOldFlowRate(it) }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = direct.oldPressure, onValueChange = { vm.updateDirectOldPressure(it) }, label = { Text("Fuel Pressure (bar, absolute)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
            }
        }

        // New DI injector
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("New Direct Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = direct.newFlowRate, onValueChange = { vm.updateDirectNewFlowRate(it) }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = direct.newPressure, onValueChange = { vm.updateDirectNewPressure(it) }, label = { Text("Fuel Pressure (bar, absolute)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
            }
        }

        // Calculate
        Button(onClick = { vm.calculateDirectScaling() }) {
            Text("Calculate DI KRKATE Scale Factor")
        }

        direct.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        direct.scalingResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Result", style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "KRKATE_GDI scale factor: %.6f".format(Locale.ROOT, result.scaleFactor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )
                    val cur = direct.currentKrkteGdi
                    if (cur != null) {
                        val newValue = cur * result.scaleFactor
                        Text(
                            "Current KRKATE_GDI: %.6f  →  New: %.6f".format(Locale.ROOT, cur, newValue),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace
                        )
                    } else {
                        Text(
                            "KRKATE_GDI_new = KRKATE_GDI_old × %.6f".format(Locale.ROOT, result.scaleFactor),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (result.warnings.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        result.warnings.forEach { warning ->
                            Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // Write to Binary
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Write to Binary", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 12.dp))

                WritePfiPrerequisiteRow("BIN file", if (state.binLoaded) state.binFileName!! else "Not loaded", state.binLoaded)
                WritePfiPrerequisiteRow("KRKATE_GDI map", if (direct.gdiMapConfigured) direct.gdiMap!!.first.tableName else "Not configured", direct.gdiMapConfigured)
                WritePfiPrerequisiteRow("Scale factor", if (direct.scalingResult != null) "%.6f".format(Locale.ROOT, direct.scalingResult.scaleFactor) else "Not calculated", direct.scalingResult != null)
                if (direct.currentKrkteGdi != null) {
                    Text(
                        "KRKATE_GDI in BIN: %.6f ms/%%".format(Locale.ROOT, direct.currentKrkteGdi),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp).testTag("dual-injection-gdi-current")
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { vm.requestDirectKrkteWrite(writeTarget) },
                        enabled = state.canWriteDirectKrkte && writeTarget.isWritable
                    ) {
                        Text(writeTarget.writeLabel("KRKATE_GDI"))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    WriteStatusLine(
                        status = direct.writeOutcome.toWriteStatus(),
                        modifier = Modifier.testTag("dual-injection-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (direct.ds1Slots.hasSlots) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Text(
                        "DS1 Map-Switch KRKATE_GDI Slots (${direct.ds1Slots.totalCount} detected: " +
                            "${direct.ds1Slots.gasolineSlots.size} Gasoline + ${direct.ds1Slots.ethanolSlots.size} Ethanol)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "On DS1, map-switch KRKATE_GDI scalars overwrite the native scalar. Each slot scales " +
                            "from its own current BIN value × scaleFactor, preserving E0 vs E100 ratios.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 6.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = direct.ds1Scope == Ds1KrkateSlotScope.ALL_GASOLINE,
                            onClick = { vm.setDirectDs1Scope(Ds1KrkateSlotScope.ALL_GASOLINE) },
                            label = { Text("Gasoline (${direct.ds1Slots.gasolineSlots.size})") },
                            modifier = Modifier.testTag("dual-injection-gdi-ds1-scope-gas")
                        )
                        FilterChip(
                            selected = direct.ds1Scope == Ds1KrkateSlotScope.ALL_ETHANOL,
                            onClick = { vm.setDirectDs1Scope(Ds1KrkateSlotScope.ALL_ETHANOL) },
                            label = { Text("Ethanol (${direct.ds1Slots.ethanolSlots.size})") },
                            modifier = Modifier.testTag("dual-injection-gdi-ds1-scope-eth")
                        )
                        FilterChip(
                            selected = direct.ds1Scope == Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
                            onClick = { vm.setDirectDs1Scope(Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE) },
                            label = { Text("All Slots + Native (${direct.ds1TargetCount})") },
                            modifier = Modifier.testTag("dual-injection-gdi-ds1-scope-all")
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = { vm.requestDirectDs1Write(writeTarget) },
                            enabled = state.binLoaded && direct.scalingResult != null && direct.ds1TargetCount > 0 && writeTarget.isWritable,
                            modifier = Modifier.testTag("dual-injection-gdi-write-ds1")
                        ) {
                            Text(writeTarget.writeLabel("DS1 KRKATE_GDI (${direct.ds1TargetCount})"))
                        }
                        WriteStatusLine(
                            status = direct.ds1WriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("dual-injection-gdi-ds1-status")
                        )
                    }
                }

                if (!state.canWriteDirectKrkte) {
                    val message = when {
                        !state.binLoaded -> "Load a BIN file to write."
                        !direct.gdiMapConfigured -> "Configure the KRKATE_GDI map definition in Setup."
                        direct.scalingResult == null -> "Calculate a scale factor first."
                        else -> ""
                    }
                    if (message.isNotEmpty()) {
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }
}
