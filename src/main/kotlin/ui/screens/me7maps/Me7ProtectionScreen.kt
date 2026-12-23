package ui.screens.me7maps

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.model.StabilityLevel
import data.project.draft.WriteTarget
import di.rememberMe7ProtectionViewModel
import domain.model.me7.MapSensorWizard
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.StabilityBadge
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import java.util.Locale

internal fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

/**
 * ME7 MAP Sensor Linearization & Boost/Protection/WOT Fueling editor screen.
 *
 * Pure declarative Compose view backed by [Me7ProtectionViewModel] (injected via Koin `CarScope`
 * or supplied explicitly in fake-backed tests). Contains zero direct imports of `BinParser`,
 * `BinFilePreferences`, `CurrentProject`, or `BinWriter`.
 */
@Composable
fun Me7ProtectionScreen(
    initialTab: Int = 0,
    viewModel: Me7ProtectionViewModel? = null
) {
    val vm = viewModel ?: rememberMe7ProtectionViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    LaunchedEffect(initialTab) {
        if (initialTab != 0) vm.setInitialTab(initialTab)
    }

    LaunchedEffect(state.mapSensorWriteOutcome) {
        if (state.mapSensorWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearMapSensorSuccessOutcome()
        }
    }
    LaunchedEffect(state.protectionEditor.writeOutcome) {
        if (state.protectionEditor.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearEditorSuccessOutcome(isFuelingGroup = false)
        }
    }
    LaunchedEffect(state.fuelingEditor.writeOutcome) {
        if (state.fuelingEditor.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearEditorSuccessOutcome(isFuelingGroup = true)
        }
    }
    LaunchedEffect(state.intakeTemp.writeOutcome) {
        if (state.intakeTemp.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearIntakeTempSuccessOutcome()
        }
    }

    val tabs = listOf(
        "MAP Sensor" to "me7-maps-tab-map",
        "Boost & Protection" to "me7-maps-tab-protection",
        "WOT Fueling" to "me7-maps-tab-fueling",
        "Intake Temp" to "me7-maps-tab-iat"
    )

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = state.selectedTab) {
            tabs.forEachIndexed { idx, (label, tag) ->
                Tab(
                    selected = state.selectedTab == idx,
                    onClick = { vm.selectTab(idx) },
                    modifier = Modifier.testTag(tag),
                    text = { Text(label, maxLines = 1, softWrap = false) }
                )
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth().testTag("me7-maps-beta-note")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StabilityBadge(StabilityLevel.BETA, compact = true)
                Text(
                    "Cross-check MAP scaling (5120 mode), boost limits, and fueling tables in your editor and verify on low-boost logs before full-boost pulls.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            when (state.selectedTab) {
                0 -> MapSensorWizardTab(state = state, writeTarget = writeTarget, vm = vm)
                1 -> Me7MapEditorTab(
                    group = state.protectionEditor,
                    binLoaded = state.binLoaded,
                    isFuelingGroup = false,
                    writeTarget = writeTarget,
                    testTagPrefix = "me7-prot",
                    vm = vm
                )
                2 -> Me7MapEditorTab(
                    group = state.fuelingEditor,
                    binLoaded = state.binLoaded,
                    isFuelingGroup = true,
                    writeTarget = writeTarget,
                    testTagPrefix = "me7-fuelmap",
                    vm = vm
                )
                3 -> IntakeTempTab(state = state, writeTarget = writeTarget, vm = vm)
            }
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MapSensorWizardTab(
    state: Me7ProtectionUiState,
    writeTarget: WriteTarget,
    vm: Me7ProtectionViewModel
) {
    val scrollState = rememberScrollState()
    val calcResult = state.calcResult

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("ME7 MAP Sensor Linearization (DSLGRAD / DSLOFS)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Compute exact DSLGRAD (slope, hPa/V) and DSLOFS (offset, hPa) from a 2-point sensor datasheet curve " +
                        "and write both scalars atomically to the BIN.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text("Sensor Presets", style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MapSensorWizard.PRESETS.forEachIndexed { idx, preset ->
                        FilterChip(
                            selected = state.selectedPresetIdx == idx,
                            onClick = { vm.selectMapPreset(idx) },
                            label = { Text(String.format(Locale.ROOT, "%.1f bar", preset.maxPressureBar)) },
                            modifier = Modifier.testTag("map-preset-$idx")
                        )
                    }
                }
                state.selectedPresetIdx?.let { idx ->
                    val preset = MapSensorWizard.PRESETS[idx]
                    Text(
                        "${preset.name} — ${preset.notes}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = state.v1Text,
                        onValueChange = { vm.updateV1(it) },
                        label = { Text("V1 (V)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("map-wizard-v1")
                    )
                    OutlinedTextField(
                        value = state.p1Text,
                        onValueChange = { vm.updateP1(it) },
                        label = { Text("P1 (hPa abs)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("map-wizard-p1")
                    )
                    OutlinedTextField(
                        value = state.v2Text,
                        onValueChange = { vm.updateV2(it) },
                        label = { Text("V2 (V)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("map-wizard-v2")
                    )
                    OutlinedTextField(
                        value = state.p2Text,
                        onValueChange = { vm.updateP2(it) },
                        label = { Text("P2 (hPa abs)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("map-wizard-p2")
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(
                        checked = state.hack5120,
                        onCheckedChange = { vm.setHack5120(it) },
                        modifier = Modifier.testTag("map-wizard-5120")
                    )
                    Text(
                        "5120-Hack Mode (halves DSLGRAD & DSLOFS into ECU space so 3–5 bar sensors fit below 2560 hPa)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                state.binHint?.let { hint ->
                    Text(
                        hint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth().testTag("map-wizard-result")
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Computed Calibration Values", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                val curGrad = state.dslgradPair?.let(MapSensorWizard::ecuDslgrad)
                val curOfs = state.dslofsPair?.let(MapSensorWizard::ecuDslofs)

                Text(
                    text = if (curGrad != null && curOfs != null) {
                        String.format(
                            Locale.ROOT,
                            "Current BIN: DSLGRAD = %.3f hPa/V, DSLOFS = %.3f hPa",
                            curGrad, curOfs
                        )
                    } else {
                        "Current BIN: DSLGRAD / DSLOFS not found in active XDF"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (calcResult != null) {
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "Physical Sensor: slope = %.3f hPa/V, offset = %.3f hPa (0V = %.1f hPa, 5V = %.1f hPa)",
                            calcResult.realSlopeHpaPerV,
                            calcResult.realOffsetHpa,
                            calcResult.pressureAt0VHpa,
                            calcResult.pressureAt5VHpa
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "Target ECU Write (%s): DSLGRAD = %.3f hPa/V, DSLOFS = %.3f hPa",
                            if (calcResult.hack5120) "5120 halved" else "native",
                            calcResult.ecuDslgradHpaPerV,
                            calcResult.ecuDslofsHpa
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )

                    if (calcResult.warnings.isNotEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().testTag("map-wizard-warnings")
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                calcResult.warnings.forEach { warn ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Warning,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            warn,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onTertiaryContainer
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        "Enter valid calibration points with V2 > V1 and P2 > P1 ≥ 0.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Spacer(Modifier.height(4.dp))
                val canWrite = state.binLoaded && writeTarget.isWritable && calcResult != null &&
                    state.dslgradPair != null && state.dslofsPair != null
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = { vm.requestMapSensorWrite(writeTarget) },
                        enabled = canWrite,
                        modifier = Modifier.testTag("map-wizard-write")
                    ) {
                        Text(writeTarget.writeLabel("DSLGRAD + DSLOFS"))
                    }
                    WriteStatusLine(
                        status = state.mapSensorWriteOutcome.toWriteStatus(),
                        modifier = Modifier.testTag("map-wizard-status")
                    )
                }
                WriteTargetNote(writeTarget)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Me7MapEditorTab(
    group: Me7EditorGroupState,
    binLoaded: Boolean,
    isFuelingGroup: Boolean,
    writeTarget: WriteTarget,
    testTagPrefix: String,
    vm: Me7ProtectionViewModel
) {
    val scrollState = rememberScrollState()
    val activePair = group.activePair
    val editedMap = group.editedMap

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            group.specs.forEach { spec ->
                val found = group.resolvedBySpec[spec] != null
                FilterChip(
                    selected = group.selectedSpec == spec,
                    onClick = { vm.selectSpec(isFuelingGroup, spec) },
                    label = {
                        Text(if (found) spec.displayTitle else "${spec.displayTitle} (N/A)")
                    },
                    modifier = Modifier.testTag("me7-spec-${spec.key.lowercase()}")
                )
            }
        }

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(group.selectedSpec.displayTitle, style = MaterialTheme.typography.titleMedium)
                        Text(
                            group.selectedSpec.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (activePair != null) {
                        OutlinedButton(
                            onClick = { vm.resetToBin(isFuelingGroup) },
                            modifier = Modifier.testTag("$testTagPrefix-reset")
                        ) {
                            Text("Reset to BIN")
                        }
                    }
                }

                if (activePair == null || editedMap == null) {
                    Text(
                        "${group.selectedSpec.displayTitle} was not found in the active BIN/XDF.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val (def, origMap) = activePair
                    val zUnit = def.zAxis.unit.ifBlank { "raw" }
                    val encRange = group.encodableRange
                    Text(
                        text = buildString {
                            append("XDF table: ${def.tableName}  |  Unit: $zUnit")
                            if (encRange != null) {
                                append(
                                    String.format(
                                        Locale.ROOT,
                                        "  |  Encodable range: %.2f .. %.2f",
                                        encRange.start,
                                        encRange.endInclusive
                                    )
                                )
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (group.isScalar) {
                        val origVal = origMap.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Text(
                                String.format(Locale.ROOT, "Current BIN: %.3f %s", origVal, zUnit),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            OutlinedTextField(
                                value = group.scalarText,
                                onValueChange = { vm.updateScalarText(isFuelingGroup, it) },
                                label = { Text("Target ($zUnit)") },
                                singleLine = true,
                                modifier = Modifier.width(200.dp).testTag("$testTagPrefix-scalar-input")
                            )
                        }
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = group.scaleFactorText,
                                onValueChange = { vm.updateScaleFactorText(isFuelingGroup, it) },
                                label = { Text("Scale ×") },
                                singleLine = true,
                                modifier = Modifier.width(120.dp).testTag("$testTagPrefix-scale-input")
                            )
                            OutlinedButton(
                                onClick = { vm.applyScaleTable(isFuelingGroup) },
                                modifier = Modifier.testTag("$testTagPrefix-scale-apply")
                            ) {
                                Text("Scale Table")
                            }

                            Spacer(Modifier.width(8.dp))
                            OutlinedTextField(
                                value = group.capValueText,
                                onValueChange = { vm.updateCapValueText(isFuelingGroup, it) },
                                label = { Text("Set All ($zUnit)") },
                                singleLine = true,
                                modifier = Modifier.width(140.dp).testTag("$testTagPrefix-cap-input")
                            )
                            OutlinedButton(
                                onClick = { vm.applyFillTable(isFuelingGroup) },
                                modifier = Modifier.testTag("$testTagPrefix-cap-apply")
                            ) {
                                Text("Fill Table")
                            }
                        }

                        MapTable(
                            map = editedMap,
                            editable = true,
                            onMapChanged = { vm.updateEditedMap(isFuelingGroup, it) },
                            testTagPrefix = "$testTagPrefix-table"
                        )
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { vm.requestTableWrite(isFuelingGroup, writeTarget) },
                            enabled = binLoaded && writeTarget.isWritable && group.validScalar,
                            modifier = Modifier.testTag("$testTagPrefix-write")
                        ) {
                            Text(writeTarget.writeLabel(def.tableName))
                        }
                        WriteStatusLine(
                            status = group.writeOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("$testTagPrefix-status")
                        )
                    }
                    WriteTargetNote(writeTarget)
                }
            }
        }
    }
}
