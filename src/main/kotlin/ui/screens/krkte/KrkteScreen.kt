package ui.screens.krkte

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberKrkteViewModel
import domain.model.krkte.KrkteCalculator
import domain.model.presets.EnginePresets
import domain.model.presets.FuelPresets
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.LabeledParameterRow
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.parseDecimalOrNull
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

private val decimalFormat = DecimalFormat("#.####", DecimalFormatSymbols(Locale.ROOT))

@Composable
fun KrkteScreen(viewModel: KrkteViewModel? = null) {
    val vm = viewModel ?: rememberKrkteViewModel()
    val state by vm.uiState.collectAsState()
    val scrollState = rememberScrollState()
    val writeTarget = rememberWriteTarget()

    // Drive write-success toast auto-dismiss on Compose's frame clock for deterministic UI tests.
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    val writeStatus = when (val outcome = state.writeOutcome) {
        null -> BinWriteStatus.Idle
        is BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Motronic safety notice: M2.x/M3.x/M5.x uses dimensionless FGAT0, not ME7 ms/% KRKTE
        if (state.usesFgat0) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth().testTag("krkte-motronic-warning")
            ) {
                Text(
                    "Motronic M3.8 / M5.9 uses dimensionless injector constant FGAT0 (~1.0), not ME7 KRKTE (ms/%). " +
                        "Use the Injector Scaling tab to scale FGAT0 by Q_old / Q_new instead of writing ME7 KRKTE directly.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        // Result card(s)
        if (state.supportsDualFuelFlex && state.dualFuelMode) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                KrkteResultCard(state.e0Krkte, "${state.label} (E0 Gasoline)", modifier = Modifier.weight(1f))
                KrkteResultCard(state.e100Krkte, "${state.label} (E100 Ethanol)", modifier = Modifier.weight(1f))
            }
        } else {
            KrkteResultCard(state.adjustedKrkte, state.label)
        }

        // Injector offset slider
        InjectorOffsetSection(
            offsetPercent = state.offsetPercent,
            onOffsetChange = { vm.updateOffsetPercent(it) },
            dualFuelMode = state.dualFuelMode,
            hasDualInjection = state.hasDualInjection,
            supportsDualFuelFlex = state.supportsDualFuelFlex,
            onDualFuelToggle = { vm.setDualFuelMode(it) },
            targetGdiOnMed17 = state.targetGdiOnMed17,
            onTargetGdiChange = { vm.setTargetGdiOnMed17(it) },
            writeE100InDualMode = state.writeE100InDualMode,
            onWriteE100Change = { vm.setWriteE100InDualMode(it) }
        )

        // Two-column layout for inputs
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.height(IntrinsicSize.Min)
        ) {
            EngineParametersSection(
                airDensity = state.airDensity,
                displacement = state.displacement,
                numCylinders = state.numCylinders,
                cylinderDisplacement = state.cylinderDisplacement,
                onDisplacementChange = { vm.updateDisplacement(it) },
                onNumCylindersChange = { vm.updateNumCylinders(it) },
                label = state.label,
                modifier = Modifier.weight(1f)
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                FuelPropertiesSection(
                    gasolineDensity = state.gasolineDensity,
                    stoichiometricAfr = state.stoichiometricAfr,
                    e0Density = state.e0Density,
                    e0Afr = state.e0Afr,
                    e100Density = state.e100Density,
                    e100Afr = state.e100Afr,
                    onE0DensityChange = { vm.updateE0Density(it) },
                    onE0AfrChange = { vm.updateE0Afr(it) },
                    onE100DensityChange = { vm.updateE100Density(it) },
                    onE100AfrChange = { vm.updateE100Afr(it) },
                    onGasolineDensityChange = { vm.updateGasolineDensity(it) },
                    onStoichiometricAfrChange = { vm.updateStoichiometricAfr(it) },
                    onApplyBlend = { ethPct, expertMode -> vm.applyFuelBlend(ethPct, expertMode) },
                    label = state.label
                )

                InjectorSection(
                    fuelInjectorSize = state.fuelInjectorSize,
                    onFuelInjectorSizeChange = { vm.updateFuelInjectorSize(it) },
                    usePressureAdjustment = state.usePressureAdjustment,
                    onUsePressureAdjustmentChange = { vm.setUsePressureAdjustment(it) },
                    ratedPressureBar = state.ratedPressureBar,
                    onRatedPressureChange = { vm.updateRatedPressureBar(it) },
                    operatingPressureBar = state.operatingPressureBar,
                    onOperatingPressureChange = { vm.updateOperatingPressureBar(it) },
                    effectiveFlowCcMin = state.effectiveInjectorSize,
                    isAbsoluteRailPressure = state.hasDualInjection && state.targetGdiOnMed17
                )
            }
        }

        // Write to binary section
        WriteToBinarySection(
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            krkteMapConfigured = state.krkteMapConfigured,
            krkteMapName = state.krkteMapName,
            canWrite = state.canWrite,
            writeTarget = writeTarget,
            binValue = state.binValue,
            writeStatus = writeStatus,
            onWriteClick = { vm.requestSingleWrite(writeTarget) },
            label = state.activeLabel,
            ds1Slots = state.ds1Slots,
            canWriteDs1Slots = state.canWriteDs1Slots,
            onWriteDs1SlotsClick = { vm.requestDs1SlotsWrite(writeTarget) }
        )
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(onClick = { vm.confirmWrite() }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }
}

@Composable
private fun KrkteResultCard(krkteResult: Double, label: String = "KRKTE", modifier: Modifier = Modifier) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Calculated $label",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Primary fueling constant (injector open time per % load)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Text(
                    text = if (krkteResult.isFinite() && krkteResult > 0.0) decimalFormat.format(krkteResult) else "—",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("krkte-result")
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "ms/%",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun InjectorOffsetSection(
    offsetPercent: Float,
    onOffsetChange: (Float) -> Unit,
    dualFuelMode: Boolean,
    hasDualInjection: Boolean,
    supportsDualFuelFlex: Boolean,
    onDualFuelToggle: (Boolean) -> Unit,
    targetGdiOnMed17: Boolean = false,
    onTargetGdiChange: (Boolean) -> Unit = {},
    writeE100InDualMode: Boolean = false,
    onWriteE100Change: (Boolean) -> Unit = {}
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        "Injector Offset: ${if (offsetPercent >= 0) "+" else ""}${offsetPercent.toInt()}%",
                        style = MaterialTheme.typography.labelMedium
                    )
                    Text(
                        "Quick-adjust for measured injector variance",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (offsetPercent != 0f) {
                    TextButton(onClick = { onOffsetChange(0f) }) { Text("Reset") }
                }
            }
            Slider(
                value = offsetPercent,
                onValueChange = onOffsetChange,
                valueRange = -25f..25f,
                steps = 49
            )

            if (hasDualInjection) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    Text("Target map:", style = MaterialTheme.typography.labelMedium)
                    FilterChip(
                        selected = !targetGdiOnMed17,
                        onClick = { onTargetGdiChange(false) },
                        label = { Text("KRKATE_PFI") },
                        modifier = Modifier.testTag("krkte-target-pfi")
                    )
                    FilterChip(
                        selected = targetGdiOnMed17,
                        onClick = { onTargetGdiChange(true) },
                        label = { Text("KRKATE_GDI") },
                        modifier = Modifier.testTag("krkte-target-gdi")
                    )
                    if (supportsDualFuelFlex) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Checkbox(
                            checked = dualFuelMode,
                            onCheckedChange = onDualFuelToggle,
                            modifier = Modifier.testTag("krkte-dual-fuel-toggle")
                        )
                        Text("Dual Fuel Mode (E0 + E100)", style = MaterialTheme.typography.labelMedium)
                        if (dualFuelMode) {
                            FilterChip(
                                selected = !writeE100InDualMode,
                                onClick = { onWriteE100Change(false) },
                                label = { Text("Write E0") },
                                modifier = Modifier.testTag("krkte-write-e0")
                            )
                            FilterChip(
                                selected = writeE100InDualMode,
                                onClick = { onWriteE100Change(true) },
                                label = { Text("Write E100") },
                                modifier = Modifier.testTag("krkte-write-e100")
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EngineParametersSection(
    airDensity: String,
    displacement: String,
    numCylinders: String,
    cylinderDisplacement: Double,
    onDisplacementChange: (String) -> Unit,
    onNumCylindersChange: (String) -> Unit,
    label: String = "KRKTE",
    modifier: Modifier = Modifier
) {
    var engineDropdownExpanded by remember { mutableStateOf(false) }

    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = modifier.fillMaxHeight()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Engine Parameters",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Physical engine characteristics",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            // Engine preset dropdown
            Box {
                OutlinedButton(onClick = { engineDropdownExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Apply Engine Preset")
                }
                DropdownMenu(expanded = engineDropdownExpanded, onDismissRequest = { engineDropdownExpanded = false }) {
                    EnginePresets.all.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text(preset.name) },
                            onClick = {
                                onDisplacementChange((preset.displacementCc / 1000.0).toString())
                                onNumCylindersChange(preset.cylinderCount.toString())
                                engineDropdownExpanded = false
                            }
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))

            DerivedRow(
                label = "Air Density",
                value = airDensity,
                unit = "g/dm\u00B3",
                description = "Constant at 0\u00B0C and 1013 hPa"
            )

            LabeledParameterRow(
                label = "Engine Displacement",
                value = displacement,
                unit = "dm\u00B3",
                tooltip = "Total swept displacement of the engine in litres (dm³). Determines cylinder volume and is used directly in the $label fuel constant calculation.",
                onValueChange = onDisplacementChange
            )

            LabeledParameterRow(
                label = "Number of Cylinders",
                value = numCylinders,
                unit = "",
                tooltip = "Number of engine cylinders. Divides total displacement into per-cylinder volume for the $label calculation.",
                onValueChange = onNumCylindersChange
            )

            DerivedRow(
                label = "Cylinder Displacement",
                value = decimalFormat.format(cylinderDisplacement),
                unit = "dm\u00B3",
                description = "Displacement / Cylinders",
                valueTag = "krkte-cylinder-displacement"
            )
        }
    }
}

@Composable
private fun FuelPropertiesSection(
    gasolineDensity: String,
    stoichiometricAfr: String,
    e0Density: String,
    e0Afr: String,
    e100Density: String,
    e100Afr: String,
    onE0DensityChange: (String) -> Unit,
    onE0AfrChange: (String) -> Unit,
    onE100DensityChange: (String) -> Unit,
    onE100AfrChange: (String) -> Unit,
    onGasolineDensityChange: (String) -> Unit,
    onStoichiometricAfrChange: (String) -> Unit,
    onApplyBlend: (Float, Boolean) -> Unit,
    label: String = "KRKTE"
) {
    var fuelDropdownExpanded by remember { mutableStateOf(false) }
    var blendSliderValue by remember { mutableStateOf(0f) }
    var showBlendSlider by remember { mutableStateOf(false) }
    var expertMode by remember { mutableStateOf(false) }

    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Fuel Properties",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Fuel density and stoichiometric ratio",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            // Fuel preset dropdown
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(modifier = Modifier.weight(1f)) {
                    OutlinedButton(onClick = { fuelDropdownExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Apply Fuel Preset")
                    }
                    DropdownMenu(expanded = fuelDropdownExpanded, onDismissRequest = { fuelDropdownExpanded = false }) {
                        FuelPresets.all.forEach { preset ->
                            DropdownMenuItem(
                                text = { Text("${preset.name} (ρ=${preset.densityGPerCc}, AFR=${preset.stoichAfr})") },
                                onClick = {
                                    onGasolineDensityChange(preset.densityGPerCc.toString())
                                    onStoichiometricAfrChange(preset.stoichAfr.toString())
                                    fuelDropdownExpanded = false
                                    showBlendSlider = false
                                    expertMode = false
                                    blendSliderValue = if (preset.name.contains("E85")) 85f else 0f
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Ethanol Blend (E0–E100 slider)") },
                            onClick = {
                                showBlendSlider = true
                                fuelDropdownExpanded = false
                            }
                        )
                    }
                }
            }

            if (showBlendSlider) {
                Spacer(modifier = Modifier.height(8.dp))
                Text("Ethanol Blend: E${blendSliderValue.toInt()}", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = blendSliderValue,
                    onValueChange = {
                        blendSliderValue = it
                        onApplyBlend(it, expertMode)
                    },
                    valueRange = 0f..100f,
                    steps = 19
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Expert", style = MaterialTheme.typography.labelMedium)
                    Spacer(modifier = Modifier.width(4.dp))
                    Checkbox(
                        checked = expertMode,
                        onCheckedChange = {
                            expertMode = it
                            onApplyBlend(blendSliderValue, it)
                        },
                        modifier = Modifier.testTag("krkte-expert-toggle")
                    )
                }
            }

            AnimatedVisibility(visible = expertMode && showBlendSlider) {
                Column {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("E0 Endpoint", style = MaterialTheme.typography.labelLarge)
                    LabeledParameterRow(
                        label = "Gasoline Density",
                        value = e0Density,
                        unit = "g/cc",
                        tooltip = "E0 (pure gasoline) density for flex fuel blending. Default 0.755 g/cc per FR BGKV; " +
                            "some references use 0.7135 g/cc (see gasoline density tooltip for details).",
                        onValueChange = {
                            onE0DensityChange(it)
                            onApplyBlend(blendSliderValue, expertMode)
                        }
                    )
                    LabeledParameterRow(
                        label = "Stoichiometric AFR",
                        value = e0Afr,
                        unit = "",
                        tooltip = "E0 (pure gasoline) stoichiometric air-fuel ratio.",
                        onValueChange = {
                            onE0AfrChange(it)
                            onApplyBlend(blendSliderValue, expertMode)
                        }
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Text("E100 Endpoint", style = MaterialTheme.typography.labelLarge)
                    LabeledParameterRow(
                        label = "Ethanol Density",
                        value = e100Density,
                        unit = "g/cc",
                        tooltip = "E100 (pure ethanol) density for flex fuel blending.",
                        onValueChange = {
                            onE100DensityChange(it)
                            onApplyBlend(blendSliderValue, expertMode)
                        }
                    )
                    LabeledParameterRow(
                        label = "Stoichiometric AFR",
                        value = e100Afr,
                        unit = "",
                        tooltip = "E100 (pure ethanol) stoichiometric air-fuel ratio.",
                        onValueChange = {
                            onE100AfrChange(it)
                            onApplyBlend(blendSliderValue, expertMode)
                        }
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Current Blend (derived)", style = MaterialTheme.typography.labelLarge)
                    DerivedRow(
                        label = "Density",
                        value = gasolineDensity,
                        unit = "g/cc"
                    )
                    DerivedRow(
                        label = "Stoichiometric AFR",
                        value = stoichiometricAfr,
                        unit = ""
                    )
                }
            }

            // Only show manual density/AFR fields when NOT in expert blend mode
            if (!(expertMode && showBlendSlider)) {
                Spacer(modifier = Modifier.height(8.dp))

                LabeledParameterRow(
                    label = "Gasoline Density",
                    value = gasolineDensity,
                    unit = "g/cc",
                    tooltip = "Mass of gasoline per cubic centimetre (g/cc). Default: 0.755 g/cc per the Funktionsrahmen " +
                        "BGKV section (ρ₀ₖₛ = 755 g/dm³). Note: the ME7.5 guide and the FR KRKATE section derive " +
                        "the 1.05 valve correction factor from 0.7135 g/cc, creating a contradiction. " +
                        "Using 0.7135 produces a richer calibration (safer for modified injectors). " +
                        "Editable — enter any value to match your fuel or preference.",
                    onValueChange = onGasolineDensityChange
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)
                ) {
                    val curDensity = gasolineDensity.parseDecimalOrNull()
                    FilterChip(
                        selected = curDensity != null && kotlin.math.abs(curDensity - 0.755) < 0.001,
                        onClick = { onGasolineDensityChange("0.755") },
                        label = { Text("0.755 (FR BGKV)") },
                        modifier = Modifier.testTag("krkte-density-0755")
                    )
                    FilterChip(
                        selected = curDensity != null && kotlin.math.abs(curDensity - 0.7135) < 0.001,
                        onClick = { onGasolineDensityChange("0.7135") },
                        label = { Text("0.7135 (Bosch FR)") },
                        modifier = Modifier.testTag("krkte-density-07135")
                    )
                }

                LabeledParameterRow(
                    label = "Stoichiometric A/F Ratio",
                    value = stoichiometricAfr,
                    unit = "",
                    tooltip = "Mass ratio of air to fuel at complete combustion. Gasoline ≈ 14.7:1. Affects the calculated fuel mass per cycle in $label.",
                    onValueChange = onStoichiometricAfrChange
                )
            }
        }
    }
}

@Composable
private fun InjectorSection(
    fuelInjectorSize: String,
    onFuelInjectorSizeChange: (String) -> Unit,
    usePressureAdjustment: Boolean = false,
    onUsePressureAdjustmentChange: (Boolean) -> Unit = {},
    ratedPressureBar: String = "3.0",
    onRatedPressureChange: (String) -> Unit = {},
    operatingPressureBar: String = "3.0",
    onOperatingPressureChange: (String) -> Unit = {},
    effectiveFlowCcMin: Double = Double.NaN,
    isAbsoluteRailPressure: Boolean = false
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Fuel Injector",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Injector flow rate",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            LabeledParameterRow(
                label = "Injector Size",
                value = fuelInjectorSize,
                unit = "cc/min",
                tooltip = "Static injector flow rate (cc/min). If operating fuel rail pressure differs from the datasheet rated pressure (e.g. 4-bar rated PFI on 3-bar RS3 rail, or 3-bar rated injector on 4-bar ME7 FPR), enable the rail-pressure adjustment below.",
                onValueChange = onFuelInjectorSizeChange
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 6.dp)
            ) {
                Checkbox(
                    checked = usePressureAdjustment,
                    onCheckedChange = onUsePressureAdjustmentChange,
                    modifier = Modifier.testTag("krkte-pressure-adjust-toggle")
                )
                Text(
                    text = "Adjust for rail pressure (rated vs operating)",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            AnimatedVisibility(visible = usePressureAdjustment) {
                val pressureUnit = if (isAbsoluteRailPressure) "bar abs" else "bar gauge (ΔP)"
                Column(modifier = Modifier.padding(top = 6.dp)) {
                    LabeledParameterRow(
                        label = if (isAbsoluteRailPressure) "Rated Pressure (abs)" else "Rated Pressure (gauge)",
                        value = ratedPressureBar,
                        unit = pressureUnit,
                        tooltip = if (isAbsoluteRailPressure) {
                            "Datasheet test pressure (bar absolute) at which the GDI injector flow rate was rated (e.g. 240 bar abs)."
                        } else {
                            "Datasheet test differential pressure (bar gauge / ΔP) at which the injector size above was rated (e.g. 3.0 bar gauge standard)."
                        },
                        onValueChange = onRatedPressureChange
                    )
                    LabeledParameterRow(
                        label = if (isAbsoluteRailPressure) "Operating Rail (abs)" else "Operating Rail (gauge)",
                        value = operatingPressureBar,
                        unit = pressureUnit,
                        tooltip = if (isAbsoluteRailPressure) {
                            "Actual operating HPFP fuel rail pressure (bar absolute). Effective flow = Q_rated × √(P_operating / P_rated)."
                        } else {
                            "Actual operating fuel rail differential pressure (bar gauge / ΔP). Effective flow = Q_rated × √(P_operating / P_rated)."
                        },
                        onValueChange = onOperatingPressureChange
                    )
                    if (effectiveFlowCcMin.isFinite() && effectiveFlowCcMin > 0.0) {
                        DerivedRow(
                            label = "Effective Flow",
                            value = String.format(Locale.ROOT, "%.1f", effectiveFlowCcMin),
                            unit = "cc/min"
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WriteToBinarySection(
    binLoaded: Boolean,
    binFileName: String?,
    krkteMapConfigured: Boolean,
    krkteMapName: String?,
    canWrite: Boolean,
    writeTarget: WriteTarget,
    binValue: Double?,
    writeStatus: BinWriteStatus,
    onWriteClick: () -> Unit,
    label: String = "KRKTE",
    ds1Slots: KrkteCalculator.Ds1KrkteSlots = KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList()),
    canWriteDs1Slots: Boolean = false,
    onWriteDs1SlotsClick: () -> Unit = {}
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Write to Binary",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            PrerequisiteRow(
                label = "BIN file",
                detail = if (binLoaded) binFileName!! else "Not loaded",
                met = binLoaded
            )

            PrerequisiteRow(
                label = "$label map",
                detail = if (krkteMapConfigured) krkteMapName!! else "Not configured",
                met = krkteMapConfigured
            )

            if (binValue != null) {
                Text(
                    text = "In BIN: %.6f ms/%%".format(Locale.ROOT, binValue),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp).testTag("krkte-bin-value")
                )
            }

            if (ds1Slots.hasSlots) {
                Text(
                    text = "DS1 flex-fuel map-switch slots detected (${ds1Slots.gasolineSlots.size} Gasoline + ${ds1Slots.ethanolSlots.size} Ethanol). " +
                        "DS1 tunes read those active slots instead of the single stock scalar.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable
                ) {
                    Text(writeTarget.writeLabel(label))
                }

                if (ds1Slots.hasSlots) {
                    OutlinedButton(
                        onClick = onWriteDs1SlotsClick,
                        enabled = canWriteDs1Slots && writeTarget.isWritable,
                        modifier = Modifier.testTag("krkte-write-ds1-slots")
                    ) {
                        Text("Write All DS1 E0 + E100 Slots")
                    }
                }

                WriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("krkte-write-status")
                )
            }

            WriteTargetNote(writeTarget)

            if (!canWrite) {
                val message = when {
                    !binLoaded && !krkteMapConfigured -> "Load a BIN file and configure the $label map in Setup."
                    !binLoaded -> "Load a BIN file to write."
                    else -> "Configure the $label map definition in Setup."
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun PrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(80.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun DerivedRow(label: String, value: String, unit: String, description: String? = null, valueTag: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "$label:",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.End,
                modifier = Modifier.width(120.dp).then(if (valueTag != null) Modifier.testTag(valueTag) else Modifier)
            )
            if (unit.isNotEmpty()) {
                Text(
                    text = unit,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp).width(60.dp)
                )
            } else {
                Spacer(modifier = Modifier.width(68.dp))
            }
        }
        if (description != null) {
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}
