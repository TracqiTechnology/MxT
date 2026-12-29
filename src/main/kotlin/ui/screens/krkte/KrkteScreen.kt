package ui.screens.krkte

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberKrkteViewModel
import domain.model.presets.EnginePresets
import domain.model.presets.FuelPresets
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.InfoTooltip
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.parseDecimalOrNull
import ui.components.rememberWriteTarget
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqQuietLink
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.theme.TqTheme
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

private val decimalFormat = DecimalFormat("#.####", DecimalFormatSymbols(Locale.ROOT))
private val bandBeforeFormat = DecimalFormat("0.0000##", DecimalFormatSymbols(Locale.ROOT))
private val bandAfterFormat = DecimalFormat("0.0000", DecimalFormatSymbols(Locale.ROOT))

@Composable
fun KrkteScreen(viewModel: KrkteViewModel? = null) {
    val vm = viewModel ?: rememberKrkteViewModel()
    val state by vm.uiState.collectAsState()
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

    TqKrkteScreen(state = state, writeTarget = writeTarget, writeStatus = writeStatus, vm = vm)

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
private fun TqKrkteScreen(
    state: KrkteUiState,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    vm: KrkteViewModel,
) {
    val nav = LocalNavigationState.current
    val tq = TqTheme.colors

    val bandValues = remember(state.usesFgat0, state.binValue, state.adjustedKrkte, state.activeRevisionLabel) {
        if (!state.adjustedKrkte.isFinite() || state.adjustedKrkte <= 0.0) {
            emptyList()
        } else {
            // Motronic's table holds FGAT0, not ms/%: the KRKTE result stands alone, under its own name.
            val binVal = state.binValue.takeUnless { state.usesFgat0 }
            val beforeText = binVal?.takeIf { it.isFinite() }?.let { bandBeforeFormat.format(it) }
            val afterText = bandAfterFormat.format(state.adjustedKrkte)
            val changeText = if (beforeText != null && binVal > 0.0) {
                val pct = ((state.adjustedKrkte - binVal) / binVal) * 100.0
                when {
                    abs(pct) < 0.05 -> "No change"
                    abs(pct) < 0.95 -> String.format(Locale.ROOT, "%+.1f %%", pct)
                    else -> String.format(Locale.ROOT, "%+.0f %%", pct)
                }
            } else null
            listOf(
                WriteBandValue(
                    label = if (beforeText != null) "In ${state.activeRevisionLabel}" else null,
                    before = beforeText,
                    after = afterText,
                    unit = "ms/%",
                    change = changeText,
                    afterLabel = if (state.usesFgat0) "Calculated ${state.label}" else "Calculated",
                )
            )
        }
    }

    val consumptionValue = state.consumption?.takeIf { it.changed }?.let {
        WriteBandValue(
            label = "Consumption display",
            before = String.format(Locale.ROOT, "%.0f", it.before),
            after = String.format(Locale.ROOT, "%.0f", it.stored),
            unit = "cm³/min",
        )
    }
    val showKrkteValue = state.singleWrites.isEmpty() || state.singleWrites.any { it.first == state.krkteMapPair?.first }

    PageWithWriteBand(
        band = {
            WriteBand(
                title = state.singleWriteTitle,
                what = state.singleWriteLabel,
                target = writeTarget,
                onWrite = { vm.requestSingleWrite(writeTarget) },
                enabled = if (state.hasDualInjection) vm.hasChangeToWrite(state) else state.canWrite,
                alwaysWrite = !state.hasDualInjection,
                writeRefused = !state.usesFgat0 && !state.canWrite,
                values = bandValues.takeIf { showKrkteValue }.orEmpty() + listOfNotNull(consumptionValue),
                reason = state.writeReason,
                controls = {
                    if (state.usesFgat0) {
                        state.binValue?.let { value ->
                            Column {
                                Text("In ${state.activeRevisionLabel}", style = TqTheme.typography.labelSmall, color = tq.text2)
                                Text(
                                    String.format(Locale.ROOT, "%.6f", value),
                                    style = TqTheme.typography.monoNumbers,
                                    color = tq.text,
                                    modifier = Modifier.testTag("fgat0-bin-value"),
                                )
                            }
                        }
                    }
                    state.consumptionMax?.let {
                        Text(
                            "KVB holds at most ${String.format(Locale.ROOT, "%.2f", it)} cm³/min",
                            color = tq.text2,
                            style = TqTheme.typography.bodySmall,
                        )
                    }
                },
                status = writeStatus,
                modifier = Modifier.testTag("krkte-write-band"),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (!state.usesFgat0 && state.binLoaded && !state.krkteMapConfigured) {
                Plate(
                    variant = PlateVariant.Amber,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = state.writeReason.orEmpty(),
                            style = TqTheme.typography.bodyMedium,
                            color = tq.text,
                        )
                        TqOutlineButton(
                            text = "Open Setup",
                            onClick = { nav?.openCarSection(CarSection.Setup) },
                            size = TqButtonSize.SMALL,
                        )
                    }
                }
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                if (maxWidth >= 680.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        TqEngineParametersPlate(state = state, vm = vm, modifier = Modifier.weight(1f).fillMaxHeight())
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            TqFuelPropertiesPlate(state = state, vm = vm)
                            TqFuelInjectorPlate(state = state, vm = vm)
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        TqEngineParametersPlate(state = state, vm = vm)
                        TqFuelPropertiesPlate(state = state, vm = vm)
                        TqFuelInjectorPlate(state = state, vm = vm)
                    }
                }
            }
        }
    }
}

@Composable
private fun TqEngineParametersPlate(
    state: KrkteUiState,
    vm: KrkteViewModel,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val tq = TqTheme.colors

    Plate(modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Engine Parameters", style = TqTheme.typography.titleMedium, color = tq.text)

            Box(modifier = Modifier.fillMaxWidth()) {
                TqOutlineButton(
                    text = "Apply Engine Preset",
                    onClick = { expanded = true },
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.fillMaxWidth(),
                )
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    EnginePresets.all.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text(preset.name) },
                            onClick = {
                                vm.updateDisplacement((preset.displacementCc / 1000.0).toString())
                                vm.updateNumCylinders(preset.cylinderCount.toString())
                                expanded = false
                            },
                        )
                    }
                }
            }

            TqDerivedRow(
                label = "Air Density",
                value = state.airDensity,
                unit = "g/dm\u00B3",
                sublabel = "Constant at 0\u00B0C and 1013 hPa",
            )

            TqParameterRow(
                label = "Engine Displacement",
                showTooltip = state.hasDualInjection,
                value = state.displacement,
                unit = "dm\u00B3",
                tooltip = "Total swept displacement of the engine in litres (dm³). Determines cylinder volume and is used directly in the ${state.label} fuel constant calculation.",
                onValueChange = { vm.updateDisplacement(it) },
            )

            TqParameterRow(
                label = "Number of Cylinders",
                showTooltip = state.hasDualInjection,
                value = state.numCylinders,
                unit = "",
                tooltip = "Number of engine cylinders. Divides total displacement into per-cylinder volume for the ${state.label} calculation.",
                onValueChange = { vm.updateNumCylinders(it) },
            )

            TqDerivedRow(
                label = "Cylinder Displacement",
                value = decimalFormat.format(state.cylinderDisplacement),
                unit = "dm\u00B3",
                valueTag = "krkte-cylinder-displacement",
            )
        }
    }
}

@Composable
private fun TqFuelPropertiesPlate(
    state: KrkteUiState,
    vm: KrkteViewModel,
) {
    var fuelDropdownExpanded by remember { mutableStateOf(false) }
    var blendSliderValue by remember { mutableStateOf(0f) }
    var showBlendSlider by remember { mutableStateOf(false) }
    var expertMode by remember { mutableStateOf(false) }
    val tq = TqTheme.colors

    Plate(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Fuel Properties", style = TqTheme.typography.titleMedium, color = tq.text)

            Box(modifier = Modifier.fillMaxWidth()) {
                TqOutlineButton(
                    text = "Apply Fuel Preset",
                    onClick = { fuelDropdownExpanded = true },
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.fillMaxWidth(),
                )
                DropdownMenu(expanded = fuelDropdownExpanded, onDismissRequest = { fuelDropdownExpanded = false }) {
                    FuelPresets.all.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text("${preset.name} (ρ=${preset.densityGPerCc}, AFR=${preset.stoichAfr})") },
                            onClick = {
                                vm.updateGasolineDensity(preset.densityGPerCc.toString())
                                vm.updateStoichiometricAfr(preset.stoichAfr.toString())
                                fuelDropdownExpanded = false
                                showBlendSlider = false
                                expertMode = false
                                blendSliderValue = if (preset.name.contains("E85")) 85f else 0f
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Ethanol Blend (E0–E100 slider)") },
                        onClick = {
                            showBlendSlider = true
                            fuelDropdownExpanded = false
                        },
                    )
                }
            }

            if (showBlendSlider) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Ethanol Blend: E${blendSliderValue.toInt()}", style = TqTheme.typography.labelMedium, color = tq.text)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Expert", style = TqTheme.typography.labelMedium, color = tq.text2)
                            Spacer(Modifier.width(4.dp))
                            Checkbox(
                                checked = expertMode,
                                onCheckedChange = {
                                    expertMode = it
                                    vm.applyFuelBlend(blendSliderValue, it)
                                },
                                modifier = Modifier.testTag("krkte-expert-toggle"),
                            )
                        }
                    }
                    Slider(
                        value = blendSliderValue,
                        onValueChange = {
                            blendSliderValue = it
                            vm.applyFuelBlend(it, expertMode)
                        },
                        valueRange = 0f..100f,
                        steps = 19,
                    )
                }
            }

            AnimatedVisibility(visible = expertMode && showBlendSlider) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("E0 Endpoint", style = TqTheme.typography.labelMedium, color = tq.text2)
                    TqParameterRow(
                        label = "Gasoline Density",
                        showTooltip = state.hasDualInjection,
                        value = state.e0Density,
                        unit = "g/cc",
                        tooltip = "E0 (pure gasoline) density for flex fuel blending. Default 0.755 g/cc per FR BGKV; some references use 0.7135 g/cc.",
                        onValueChange = {
                            vm.updateE0Density(it)
                            vm.applyFuelBlend(blendSliderValue, expertMode)
                        },
                    )
                    TqParameterRow(
                        label = "Stoichiometric AFR",
                        showTooltip = state.hasDualInjection,
                        value = state.e0Afr,
                        unit = "",
                        tooltip = "E0 (pure gasoline) stoichiometric air-fuel ratio.",
                        onValueChange = {
                            vm.updateE0Afr(it)
                            vm.applyFuelBlend(blendSliderValue, expertMode)
                        },
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("E100 Endpoint", style = TqTheme.typography.labelMedium, color = tq.text2)
                    TqParameterRow(
                        label = "Ethanol Density",
                        showTooltip = state.hasDualInjection,
                        value = state.e100Density,
                        unit = "g/cc",
                        tooltip = "E100 (pure ethanol) density for flex fuel blending.",
                        onValueChange = {
                            vm.updateE100Density(it)
                            vm.applyFuelBlend(blendSliderValue, expertMode)
                        },
                    )
                    TqParameterRow(
                        label = "Stoichiometric AFR",
                        showTooltip = state.hasDualInjection,
                        value = state.e100Afr,
                        unit = "",
                        tooltip = "E100 (pure ethanol) stoichiometric air-fuel ratio.",
                        onValueChange = {
                            vm.updateE100Afr(it)
                            vm.applyFuelBlend(blendSliderValue, expertMode)
                        },
                    )
                    TqDerivedRow(label = "Density", value = state.gasolineDensity, unit = "g/cc")
                    TqDerivedRow(label = "Stoichiometric AFR", value = state.stoichiometricAfr, unit = "")
                }
            }

            if (!(expertMode && showBlendSlider)) {
                TqParameterRow(
                    label = "Gasoline Density",
                    showTooltip = state.hasDualInjection,
                    value = state.gasolineDensity,
                    unit = "g/cc",
                    tooltip = "Mass of gasoline per cubic centimetre (g/cc). Default: 0.755 g/cc per the Funktionsrahmen " +
                        "BGKV section (ρ₀ₖₛ = 755 g/dm³). Note: the ME7.5 guide and the FR KRKATE section derive " +
                        "the 1.05 valve correction factor from 0.7135 g/cc, creating a contradiction. " +
                        "Using 0.7135 produces a richer calibration (safer for modified injectors). " +
                        "Editable — enter any value to match your fuel or preference.",
                    onValueChange = { vm.updateGasolineDensity(it) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val curDensity = state.gasolineDensity.parseDecimalOrNull()
                    FilterChip(
                        selected = curDensity != null && abs(curDensity - 0.755) < 0.001,
                        onClick = { vm.updateGasolineDensity("0.755") },
                        label = { Text("0.755 (FR BGKV)", style = TqTheme.typography.labelSmall) },
                        modifier = Modifier.testTag("krkte-density-0755"),
                    )
                    FilterChip(
                        selected = curDensity != null && abs(curDensity - 0.7135) < 0.001,
                        onClick = { vm.updateGasolineDensity("0.7135") },
                        label = { Text("0.7135 (Bosch FR)", style = TqTheme.typography.labelSmall) },
                        modifier = Modifier.testTag("krkte-density-07135"),
                    )
                }
                TqParameterRow(
                    label = "Stoichiometric A/F Ratio",
                    showTooltip = state.hasDualInjection,
                    value = state.stoichiometricAfr,
                    unit = "",
                    tooltip = "Mass ratio of air to fuel at complete combustion. Gasoline ≈ 14.7:1. Affects the calculated fuel mass per cycle in ${state.label}.",
                    onValueChange = { vm.updateStoichiometricAfr(it) },
                )
            }
        }
    }
}

@Composable
private fun TqFuelInjectorPlate(
    state: KrkteUiState,
    vm: KrkteViewModel,
) {
    val tq = TqTheme.colors
    Plate(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Fuel Injector", style = TqTheme.typography.titleMedium, color = tq.text)

            TqParameterRow(
                label = "Injector Size",
                showTooltip = state.hasDualInjection,
                value = state.fuelInjectorSize,
                unit = "cc/min",
                tooltip = "Static injector flow rate (cc/min). If operating fuel rail pressure differs from the datasheet rated pressure (e.g. 3-bar rated injector on 4-bar ME7 FPR), enable the rail-pressure adjustment below.",
                onValueChange = { vm.updateFuelInjectorSize(it) },
            )
            state.hardwareError?.let { Text(it, style = TqTheme.typography.bodySmall, color = tq.bad) }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = state.usePressureAdjustment,
                    onCheckedChange = { vm.setUsePressureAdjustment(it) },
                    modifier = Modifier.testTag("krkte-pressure-adjust-toggle"),
                )
                Text(
                    text = "Adjust for rail pressure (rated vs operating)",
                    style = TqTheme.typography.bodySmall,
                    color = tq.text,
                )
            }

            AnimatedVisibility(visible = state.usePressureAdjustment) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TqParameterRow(
                        label = "Rated Pressure (gauge)",
                        showTooltip = state.hasDualInjection,
                        value = state.ratedPressureBar,
                        unit = "bar gauge",
                        tooltip = "Datasheet test differential pressure (bar gauge / ΔP) at which the injector size above was rated (e.g. 3.0 bar gauge standard).",
                        onValueChange = { vm.updateRatedPressureBar(it) },
                    )
                    TqParameterRow(
                        label = "Operating Rail (gauge)",
                        showTooltip = state.hasDualInjection,
                        value = state.operatingPressureBar,
                        unit = "bar gauge",
                        tooltip = "Actual operating fuel rail differential pressure (bar gauge / ΔP). Effective flow = Q_rated × √(P_operating / P_rated).",
                        onValueChange = { vm.updateOperatingPressureBar(it) },
                    )
                    if (state.effectiveInjectorSize.isFinite() && state.effectiveInjectorSize > 0.0) {
                        TqDerivedRow(
                            label = "Effective Flow",
                            value = String.format(Locale.ROOT, "%.1f", state.effectiveInjectorSize),
                            unit = "cc/min",
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Injector Offset: ${if (state.offsetPercent >= 0) "+" else ""}${state.offsetPercent.toInt()}%",
                        style = TqTheme.typography.labelMedium,
                        color = tq.text,
                    )
                    if (state.offsetPercent != 0f) {
                        TqQuietLink(
                            text = "Reset",
                            onClick = { vm.updateOffsetPercent(0f) },
                        )
                    }
                }
                Slider(
                    value = state.offsetPercent,
                    onValueChange = { vm.updateOffsetPercent(it) },
                    valueRange = -25f..25f,
                    steps = 49,
                )
            }
        }
    }
}

@Composable
private fun TqParameterRow(
    label: String,
    value: String,
    unit: String,
    tooltip: String,
    showTooltip: Boolean = true,
    onValueChange: (String) -> Unit,
) {
    val tq = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = label, style = TqTheme.typography.bodyMedium, color = tq.text, modifier = Modifier.weight(1f, fill = false))
            if (showTooltip) InfoTooltip(title = label, text = tooltip)
        }
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.width(120.dp).semantics { contentDescription = label },
        )
        Text(
            text = unit,
            style = TqTheme.typography.bodySmall,
            color = tq.text3,
            modifier = Modifier.width(64.dp),
        )
    }
}

@Composable
private fun TqDerivedRow(
    label: String,
    value: String,
    unit: String,
    sublabel: String? = null,
    valueTag: String? = null,
) {
    val tq = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = TqTheme.typography.bodyMedium, color = tq.text2)
            if (sublabel != null) {
                Text(text = sublabel, style = TqTheme.typography.bodySmall, color = tq.text3)
            }
        }
        Text(
            text = value,
            style = TqTheme.typography.monoNumbers,
            color = tq.text,
            textAlign = TextAlign.End,
            modifier = Modifier.width(120.dp).then(if (valueTag != null) Modifier.testTag(valueTag) else Modifier),
        )
        Text(
            text = unit,
            style = TqTheme.typography.bodySmall,
            color = tq.text3,
            modifier = Modifier.width(64.dp),
        )
    }
}
