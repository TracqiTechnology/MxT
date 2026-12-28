package ui.screens.dualinjection

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberDualInjectionViewModel
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.presets.EnginePresets
import domain.model.presets.FuelPresets
import domain.model.presets.InjectorPreset
import domain.model.presets.InjectorPresets
import domain.model.presets.InjectorType
import domain.model.pfi.Med17InjectorCalculator
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.MapSwitchPicker
import ui.components.OriginalAndCalculated
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.rememberWriteTarget
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPicker
import ui.components.tq.TqPillField
import ui.components.tq.TqViewPills
import ui.screens.logs.LogTool
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val AFTERMARKET_PFI_PRESETS = listOf(
    InjectorPreset("Bosch EV14 440 cc/min @ 3 bar", 440.0, 3.0, "EA855 2.5T", InjectorType.PFI),
    InjectorPreset("Bosch EV14 550 cc/min @ 3 bar", 550.0, 3.0, "EA855 2.5T", InjectorType.PFI),
    InjectorPreset("Bosch EV14 850 cc/min @ 3 bar", 850.0, 3.0, "EA855 2.5T", InjectorType.PFI),
    InjectorPreset("Bosch EV14 980 cc/min @ 3 bar", 980.0, 3.0, "EA855 2.5T", InjectorType.PFI),
    InjectorPreset("ID1300x 1300 cc/min @ 3 bar", 1300.0, 3.0, "EA855 2.5T", InjectorType.PFI),
)

/**
 * MED17 `CalibrationStepId.INJECTORS` screen (`Med17Injectors` artboard).
 *
 * Views: `Port Injector`, `Direct Injector`, `Dead Time` (with `Port Injector` and `Dead Time`
 * hidden automatically when the loaded definition lacks port injection). Calculates E0 and E100
 * constants live via `Med17InjectorCalculator` and writes atomically from the pinned `WriteBand`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Med17InjectorsScreen(
    initialView: Med17InjectorsView = Med17InjectorsView.PORT_INJECTOR,
    onOpenSetup: (() -> Unit)? = null,
    viewModel: DualInjectionViewModel? = null,
) {
    val vm = viewModel ?: rememberDualInjectionViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()
    val currentRevLabel = shownRevisionLabel(writeTarget)
    val revLabelUpper = currentRevLabel.uppercase(Locale.ROOT)

    val availableViews = remember(state.hasPortInjection) {
        if (state.hasPortInjection) {
            listOf(
                Med17InjectorsView.PORT_INJECTOR,
                Med17InjectorsView.DIRECT_INJECTOR,
                Med17InjectorsView.DEAD_TIME,
            )
        } else {
            listOf(Med17InjectorsView.DIRECT_INJECTOR)
        }
    }
    var selectedView by remember(initialView) { mutableStateOf(initialView) }
    // The picked view stays: while a BIN is read again there are no maps, and so no port views.
    val activeView = if (selectedView in availableViews) selectedView else availableViews.first()

    val toolLogs = rememberToolLogs(LogTool.DUAL_INJECTION)
    LaunchedEffect(vm, toolLogs?.signature) {
        toolLogs?.let { vm.readLogsForMapSwitch(it.signature, it.files) }
    }

    LaunchedEffect(state.port.writeOutcome) {
        if (state.port.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearPortWriteSuccess()
        }
    }
    LaunchedEffect(state.port.tvubWriteOutcome) {
        if (state.port.tvubWriteOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearPortTvubWriteSuccess()
        }
    }
    LaunchedEffect(state.direct.writeOutcome) {
        if (state.direct.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearDirectWriteSuccess()
        }
    }

    PageWithWriteBand(
        modifier = Modifier.testTag("med17-injectors-page"),
        band = {
            Box(modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                when (activeView) {
                    Med17InjectorsView.PORT_INJECTOR -> PortInjectorWriteBand(
                        state = state,
                        writeTarget = writeTarget,
                        revLabelUpper = revLabelUpper,
                        vm = vm,
                    )
                    Med17InjectorsView.DIRECT_INJECTOR -> DirectInjectorWriteBand(
                        state = state,
                        writeTarget = writeTarget,
                        revLabelUpper = revLabelUpper,
                        vm = vm,
                    )
                    Med17InjectorsView.DEAD_TIME -> DeadTimeWriteBand(
                        state = state,
                        writeTarget = writeTarget,
                        revLabelUpper = revLabelUpper,
                        vm = vm,
                    )
                }
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TqViewPills(
                views = availableViews,
                selected = activeView,
                onSelect = { selectedView = it },
                label = { it.label },
                dividerBefore = { it == Med17InjectorsView.DEAD_TIME },
                optionTag = { "med17-injectors-view-${it.tag}" },
                modifier = Modifier.testTag("med17-injectors-views"),
            )

            when (activeView) {
                Med17InjectorsView.PORT_INJECTOR -> {
                    if (!state.port.hasDefinition && state.binLoaded && !state.binReading) {
                        MissingDefinitionPlate(
                            mapName = "KRKATE_PFI",
                            onOpenSetup = onOpenSetup,
                        )
                    }
                    InjectorCalculatorPlates(
                        isPort = true,
                        state = state,
                        vm = vm,
                    )
                }
                Med17InjectorsView.DIRECT_INJECTOR -> {
                    if (!state.direct.hasDefinition && state.binLoaded && !state.binReading) {
                        MissingDefinitionPlate(
                            mapName = "KRKATE_GDI",
                            onOpenSetup = onOpenSetup,
                        )
                    }
                    InjectorCalculatorPlates(
                        isPort = false,
                        state = state,
                        vm = vm,
                    )
                }
                Med17InjectorsView.DEAD_TIME -> DeadTimeContent(
                    state = state,
                    onOpenSetup = onOpenSetup,
                    vm = vm,
                )
            }
        }
    }
}

@Composable
private fun InjectorCalculatorPlates(
    isPort: Boolean,
    state: DualInjectionUiState,
    vm: DualInjectionViewModel,
) {
    val engineFuel = state.engineFuel
    val flowRate = if (isPort) state.port.flowRate else state.direct.flowRate
    val ratedPressure = if (isPort) state.port.ratedPressure else state.direct.ratedPressure
    val errorMessage = (if (isPort) state.port.errorMessage else state.direct.errorMessage) ?: state.hardwareError
    val cylDisp = if (isPort) state.port.result?.cylinderDisplacementDm3 else state.direct.result?.cylinderDisplacementDm3
    val warnings = if (isPort) state.port.result?.warnings.orEmpty() else state.direct.result?.warnings.orEmpty()

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val twoColumns = maxWidth >= 760.dp
        val enginePlate: @Composable (Modifier) -> Unit = { mod ->
            EngineInputsPlate(
                inputs = engineFuel,
                cylinderDisplacementDm3 = cylDisp,
                vm = vm,
                modifier = mod,
            )
        }
        val nativeOnly = if (isPort) state.port.isNativeOnly else state.direct.isNativeOnly
        val rightPlates: @Composable (Modifier) -> Unit = { mod ->
            Column(modifier = mod, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                FuelInputsPlate(inputs = engineFuel, nativeOnly = nativeOnly, vm = vm)
                InjectorSpecsPlate(
                    isPort = isPort,
                    flowRate = flowRate,
                    ratedPressure = ratedPressure,
                    fuel = engineFuel,
                    nativeOnly = nativeOnly,
                    errorMessage = errorMessage,
                    warnings = warnings,
                    vm = vm,
                )
            }
        }

        if (twoColumns) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.Top,
            ) {
                enginePlate(Modifier.weight(1f))
                rightPlates(Modifier.weight(1f))
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                enginePlate(Modifier.fillMaxWidth())
                rightPlates(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun EngineInputsPlate(
    inputs: Med17EngineFuelInputs,
    cylinderDisplacementDm3: Double?,
    vm: DualInjectionViewModel,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    var presetsOpen by remember { mutableStateOf(false) }

    Plate(modifier = modifier, contentPadding = PaddingValues(20.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Engine", style = TqTheme.typography.titleMedium, color = colors.text)
                Box {
                    TqPicker(
                        value = "Apply engine preset",
                        expanded = presetsOpen,
                        onExpandedChange = { presetsOpen = it },
                        size = TqButtonSize.SMALL,
                        modifier = Modifier.testTag("med17-engine-preset"),
                    ) {
                        EnginePresets.all.forEach { preset ->
                            DropdownMenuItem(
                                text = { Text("${preset.name} (${preset.displacementCc / 1000.0} L · ${preset.cylinderCount} cyl)") },
                                onClick = {
                                    vm.applyEnginePreset(preset)
                                    presetsOpen = false
                                },
                            )
                        }
                    }
                }
            }

            LabeledPillRow(
                label = "Air Density",
                value = inputs.airDensity,
                onValueChange = vm::updateAirDensity,
                unit = "g/dm³",
                fieldTag = "med17-air-density",
            )
            LabeledPillRow(
                label = "Engine Displacement",
                value = inputs.displacement,
                onValueChange = vm::updateDisplacement,
                unit = "dm³",
                fieldTag = "med17-displacement",
            )
            LabeledPillRow(
                label = "Number of Cylinders",
                value = inputs.cylinders,
                onValueChange = vm::updateCylinders,
                unit = "",
                fieldTag = "med17-cylinders",
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Cylinder Displacement", style = TqTheme.typography.bodyMedium, color = colors.text2)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = cylinderDisplacementDm3?.let { String.format(Locale.ROOT, "%.3f", it) } ?: "—",
                        style = TqTheme.typography.monoNumbers,
                        color = colors.text,
                        modifier = Modifier.testTag("med17-cylinder-displacement"),
                    )
                    Text("dm³", style = TqTheme.typography.bodySmall, color = colors.text3)
                }
            }
        }
    }
}

@Composable
private fun FuelInputsPlate(
    inputs: Med17EngineFuelInputs,
    nativeOnly: Boolean,
    vm: DualInjectionViewModel,
) {
    val colors = TqTheme.colors
    var presetsOpen by remember { mutableStateOf(false) }

    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Fuel", style = TqTheme.typography.titleMedium, color = colors.text)
                Box {
                    TqPicker(
                        value = "Presets",
                        expanded = presetsOpen,
                        onExpandedChange = { presetsOpen = it },
                        size = TqButtonSize.SMALL,
                        modifier = Modifier.testTag("med17-fuel-preset"),
                    ) {
                        if (nativeOnly) {
                            FuelPresets.all.forEach { preset ->
                                DropdownMenuItem(
                                    text = { Text("Set fuel → ${preset.name} (${preset.densityGPerCc} / ${preset.stoichAfr})") },
                                    onClick = {
                                        vm.updateNativeDensity(DualInjectionHelpers.formatCompact(preset.densityGPerCc))
                                        vm.updateNativeAfr(DualInjectionHelpers.formatCompact(preset.stoichAfr))
                                        presetsOpen = false
                                    },
                                )
                            }
                        } else {
                            FuelPresets.all.forEach { preset ->
                                DropdownMenuItem(
                                    text = { Text("Set E0 → ${preset.name} (${preset.densityGPerCc} / ${preset.stoichAfr})") },
                                    onClick = {
                                        vm.applyE0FuelPreset(preset)
                                        presetsOpen = false
                                    },
                                )
                            }
                            FuelPresets.all.forEach { preset ->
                                DropdownMenuItem(
                                    text = { Text("Set E100 → ${preset.name} (${preset.densityGPerCc} / ${preset.stoichAfr})") },
                                    onClick = {
                                        vm.applyE100FuelPreset(preset)
                                        presetsOpen = false
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (nativeOnly) {
                FuelRow(
                    label = "Density",
                    unit = "g/cc",
                    fields = listOf(FuelField(inputs.nativeDensity, vm::updateNativeDensity, "med17-fuel-density")),
                )
                FuelRow(
                    label = "Stoichiometric A/F Ratio",
                    unit = "",
                    fields = listOf(FuelField(inputs.nativeAfr, vm::updateNativeAfr, "med17-fuel-afr")),
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1.1f))
                    Box(modifier = Modifier.weight(1f)) { Kicker("E0") }
                    Box(modifier = Modifier.weight(1f)) { Kicker("E100") }
                    Box(modifier = Modifier.width(36.dp))
                }
                FuelRow(
                    label = "Density",
                    unit = "g/cc",
                    fields = listOf(
                        FuelField(inputs.e0Density, vm::updateE0Density, "med17-e0-density"),
                        FuelField(inputs.e100Density, vm::updateE100Density, "med17-e100-density"),
                    ),
                )
                FuelRow(
                    label = "Stoichiometric A/F Ratio",
                    unit = "",
                    fields = listOf(
                        FuelField(inputs.e0Afr, vm::updateE0Afr, "med17-e0-afr"),
                        FuelField(inputs.e100Afr, vm::updateE100Afr, "med17-e100-afr"),
                    ),
                )
            }
        }
    }
}

private class FuelField(val value: String, val onValueChange: (String) -> Unit, val tag: String)

@Composable
private fun FuelRow(label: String, unit: String, fields: List<FuelField>) {
    val colors = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = TqTheme.typography.bodyMedium, color = colors.text2, modifier = Modifier.weight(1.1f))
        fields.forEachIndexed { index, field ->
            TqPillField(
                value = field.value,
                onValueChange = field.onValueChange,
                // The column head names the fuel on screen; a screen reader needs it on the field.
                modifier = Modifier.weight(1f).testTag(field.tag).semantics { contentDescription = "$label ${if (index == 0) "E0" else "E100"}" },
            )
        }
        Text(unit, style = TqTheme.typography.bodySmall, color = colors.text3, modifier = Modifier.width(36.dp))
    }
}

@Composable
private fun InjectorSpecsPlate(
    isPort: Boolean,
    flowRate: String,
    ratedPressure: String,
    fuel: Med17EngineFuelInputs,
    nativeOnly: Boolean,
    errorMessage: String?,
    warnings: List<String>,
    vm: DualInjectionViewModel,
) {
    val colors = TqTheme.colors
    var presetsOpen by remember { mutableStateOf(false) }
    var adjustmentsOpen by remember { mutableStateOf(false) }
    if (adjustmentsOpen) {
        AdjustmentsDialog(fuel = fuel, nativeOnly = nativeOnly, vm = vm, onDismiss = { adjustmentsOpen = false })
    }
    val presets = remember(isPort) {
        if (isPort) InjectorPresets.byType(InjectorType.PFI) + AFTERMARKET_PFI_PRESETS
        else InjectorPresets.byType(InjectorType.GDI)
    }

    Plate(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(20.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (isPort) "Port Injector" else "Direct Injector",
                    style = TqTheme.typography.titleMedium,
                    color = colors.text,
                )
                TqOutlineButton(
                    text = adjustmentsLabel(fuel, nativeOnly),
                    onClick = { adjustmentsOpen = true },
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("med17-injector-adjustments"),
                )
                Box {
                    TqPicker(
                        value = "Presets",
                        expanded = presetsOpen,
                        onExpandedChange = { presetsOpen = it },
                        size = TqButtonSize.SMALL,
                        modifier = Modifier.testTag("med17-injector-preset"),
                    ) {
                        presets.forEach { preset ->
                            // A direct injector's flow is its flow at the pressure KRKATE_GDI is calibrated at.
                            val pressure = if (isPort) preset.fuelPressureBar else Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR
                            DropdownMenuItem(
                                text = { Text("${preset.name} (${preset.flowRateCcPerMin} cc/min @ $pressure bar)") },
                                onClick = {
                                    if (isPort) {
                                        vm.applyPortInjectorPreset(preset.flowRateCcPerMin, preset.fuelPressureBar)
                                    } else {
                                        vm.applyDirectInjectorPreset(preset.flowRateCcPerMin)
                                    }
                                    presetsOpen = false
                                },
                            )
                        }
                    }
                }
            }

            LabeledPillRow(
                label = "Injector Size",
                value = flowRate,
                onValueChange = { if (isPort) vm.updatePortFlowRate(it) else vm.updateDirectFlowRate(it) },
                unit = "cc/min",
                fieldTag = "med17-injector-flow",
            )
            LabeledPillRow(
                label = "Rated Pressure",
                value = ratedPressure,
                onValueChange = { if (isPort) vm.updatePortRatedPressure(it) else vm.updateDirectRatedPressure(it) },
                unit = "bar",
                fieldTag = "med17-injector-rated-pressure",
            )
            errorMessage?.let { err ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.testTag("med17-injector-error"),
                ) {
                    StatusDot(StatusKind.Bad, size = 8.dp)
                    Text(err, style = TqTheme.typography.bodySmall, color = colors.bad)
                }
            }
            warnings.forEach { warn ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusDot(StatusKind.Warn, size = 8.dp)
                    Text(warn, style = TqTheme.typography.bodySmall, color = colors.warn)
                }
            }
        }
    }
}

/** What the offset and blend button says: what is not neutral, since it changes what gets written. */
private fun adjustmentsLabel(fuel: Med17EngineFuelInputs, nativeOnly: Boolean): String {
    val parts = listOfNotNull(
        fuel.offsetPercent.takeIf { it != 0f }?.let { String.format(Locale.ROOT, "Offset %+.0f %%", it) },
        fuel.blendPercent.takeIf { nativeOnly && it != 0 }?.let { "E$it" },
    )
    return if (parts.isEmpty()) "Blend & offset..." else parts.joinToString(" · ")
}

@Composable
private fun AdjustmentsDialog(
    fuel: Med17EngineFuelInputs,
    nativeOnly: Boolean,
    vm: DualInjectionViewModel,
    onDismiss: () -> Unit,
) {
    val colors = TqTheme.colors
    ToolDialog(
        title = "Blend & offset",
        onDismiss = onDismiss,
        tag = "med17-adjustments-dialog",
        maxWidth = 560.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                String.format(Locale.ROOT, "Injector offset %+.0f %%", fuel.offsetPercent),
                style = TqTheme.typography.bodyMedium,
                color = colors.text,
                modifier = Modifier.weight(1f).testTag("med17-offset-value"),
            )
            TqOutlineButton(text = "Reset", onClick = { vm.setInjectorOffset(0f) }, size = TqButtonSize.SMALL)
        }
        Slider(
            value = fuel.offsetPercent,
            onValueChange = vm::setInjectorOffset,
            valueRange = -25f..25f,
            steps = 49,
            modifier = Modifier.testTag("med17-offset-slider").semantics { contentDescription = "Injector offset" },
        )
        if (nativeOnly) {
            Text("Ethanol E${fuel.blendPercent}", style = TqTheme.typography.bodyMedium, color = colors.text)
            Slider(
                value = fuel.blendPercent.toFloat(),
                onValueChange = { vm.applyFuelBlend((it / 5f).roundToInt() * 5) },
                valueRange = 0f..100f,
                steps = 19,
                modifier = Modifier.testTag("med17-blend-slider").semantics { contentDescription = "Ethanol blend" },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialogField("E0 density (g/cc)", fuel.e0Density, vm::updateE0Density, Modifier.weight(1f), "med17-e0-density")
                DialogField("E0 A/F ratio", fuel.e0Afr, vm::updateE0Afr, Modifier.weight(1f), "med17-e0-afr")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialogField("E100 density (g/cc)", fuel.e100Density, vm::updateE100Density, Modifier.weight(1f), "med17-e100-density")
                DialogField("E100 A/F ratio", fuel.e100Afr, vm::updateE100Afr, Modifier.weight(1f), "med17-e100-afr")
            }
        }
    }
}

@Composable
private fun LabeledPillRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    unit: String,
    fieldTag: String,
) {
    val colors = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = TqTheme.typography.bodyMedium,
            color = colors.text2,
            modifier = Modifier.weight(1.2f),
        )
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f).testTag(fieldTag).semantics { contentDescription = label },
        )
        Text(
            text = unit,
            style = TqTheme.typography.bodySmall,
            color = colors.text3,
            modifier = Modifier.width(48.dp),
        )
    }
}

@Composable
private fun DeadTimeContent(
    state: DualInjectionUiState,
    onOpenSetup: (() -> Unit)?,
    vm: DualInjectionViewModel,
) {
    val colors = TqTheme.colors
    val port = state.port

    if (!port.hasTvubDefinition) {
        MissingDefinitionPlate(
            mapName = "TVUB_PFI",
            onOpenSetup = onOpenSetup,
        )
        return
    }

    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Port Dead Time (TVUB_PFI)", style = TqTheme.typography.titleMedium, color = colors.text)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1.6f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Kicker("VOLTAGE : MS PAIRS")
                    TqPillField(
                        value = port.tvubPairs,
                        onValueChange = vm::updatePortTvubPairs,
                        placeholder = "10:1.45, 12:1.12, 14:0.88, 16:0.74",
                        modifier = Modifier.fillMaxWidth().testTag("med17-tvub-pairs").semantics { contentDescription = "Voltage and dead time pairs" },
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Kicker("DEAD TIME AT 14 V")
                    TqPillField(
                        value = port.tvubDeadTime14v,
                        onValueChange = vm::updatePortTvub14v,
                        placeholder = "0.88",
                        trailing = { Text("ms", style = TqTheme.typography.bodySmall, color = colors.text3) },
                        modifier = Modifier.fillMaxWidth().testTag("med17-tvub-14v").semantics { contentDescription = "Dead time at 14 V" },
                    )
                }
            }
            port.tvubError?.let { err ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.testTag("med17-tvub-error"),
                ) {
                    StatusDot(StatusKind.Bad, size = 8.dp)
                    Text(err, style = TqTheme.typography.bodySmall, color = colors.bad)
                }
            }
        }
    }

    val original = port.tvubPfiMap?.second
    val calculated = port.tvubCalculatedMap
    Plate(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
        OriginalAndCalculated(
            name = "TVUB_PFI",
            original = original,
            calculated = calculated,
            onEdited = vm::editTvubMap,
            onReset = if (port.tvubEdited) vm::resetTvubMap else null,
            onMapPasted = vm::pasteTvubMap,
            tag = "med17-tvub",
            ringed = { r, c ->
                val origVal = original?.zAxis?.getOrNull(r)?.getOrNull(c)
                val calcVal = calculated?.zAxis?.getOrNull(r)?.getOrNull(c)
                origVal != null && calcVal != null && abs(origVal - calcVal) > 1e-4
            },
            modifier = Modifier.fillMaxWidth().height(200.dp),
        )
    }
}

@Composable
private fun PortInjectorWriteBand(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    revLabelUpper: String,
    vm: DualInjectionViewModel,
) {
    val port = state.port
    val result = port.result
    val values = buildInjectorBandValues(
        hasDualFuelSlots = port.hasDualFuelSlots,
        revLabelUpper = revLabelUpper,
        beforeE0 = port.beforeE0,
        beforeE100 = port.beforeE100,
        afterE0 = result?.krkteE0MsPerPct,
        afterE100 = result?.krkteE100MsPerPct,
    )
    val reason = when {
        state.binReading || state.rereadPending -> "Waiting for the BIN to re-read"
        !port.hasDefinition -> "KRKATE_PFI is not in this definition"
        port.errorMessage != null -> port.errorMessage
        else -> null
    }

    WriteBand(
        title = "KRKATE_PFI",
        what = "KRKATE_PFI",
        target = writeTarget,
        onWrite = { vm.writePortInjector(writeTarget) },
        enabled = state.canWritePortKrkte && vm.portInjectorHasChanges(state),
        values = values,
        pending = state.binReading || state.rereadPending,
        reason = reason,
        status = port.writeOutcome.toWriteStatus(),
        modifier = Modifier.testTag("med17-port-write-band"),
        options = {
            MapSwitchPicker(
                switches = port.switches,
                selected = port.selectedSwitch,
                all = port.allSwitches,
                onSelect = vm::selectPortMapSwitch,
                onAll = vm::setAllPortMapSwitches,
                allLabel = "All ${port.switches.size} map switches",
            )
        },
    )
}

@Composable
private fun DirectInjectorWriteBand(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    revLabelUpper: String,
    vm: DualInjectionViewModel,
) {
    val direct = state.direct
    val result = direct.result
    val values = buildInjectorBandValues(
        hasDualFuelSlots = direct.hasDualFuelSlots,
        revLabelUpper = revLabelUpper,
        beforeE0 = direct.beforeE0,
        beforeE100 = direct.beforeE100,
        afterE0 = result?.krkteE0MsPerPct,
        afterE100 = result?.krkteE100MsPerPct,
    )
    val reason = when {
        state.binReading || state.rereadPending -> "Waiting for the BIN to re-read"
        !direct.hasDefinition -> "KRKATE_GDI is not in this definition"
        direct.errorMessage != null -> direct.errorMessage
        else -> null
    }

    WriteBand(
        title = "KRKATE_GDI",
        what = "KRKATE_GDI",
        target = writeTarget,
        onWrite = { vm.writeDirectInjector(writeTarget) },
        enabled = state.canWriteDirectKrkte && vm.directInjectorHasChanges(state),
        values = values,
        pending = state.binReading || state.rereadPending,
        reason = reason,
        status = direct.writeOutcome.toWriteStatus(),
        modifier = Modifier.testTag("med17-direct-write-band"),
        options = {
            MapSwitchPicker(
                switches = direct.switches,
                selected = direct.selectedSwitch,
                all = direct.allSwitches,
                onSelect = vm::selectDirectMapSwitch,
                onAll = vm::setAllDirectMapSwitches,
                allLabel = "All ${direct.switches.size} map switches",
            )
        },
    )
}

@Composable
private fun DeadTimeWriteBand(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    revLabelUpper: String,
    vm: DualInjectionViewModel,
) {
    val port = state.port
    val origMap = port.tvubPfiMap?.second
    val calcMap = port.tvubCalculatedMap
    val before14v = origMap?.let { sampleAt14v(it) }
    val after14v = calcMap?.let { sampleAt14v(it) }
    val values = if (before14v != null && after14v != null) {
        listOf(
            WriteBandValue(
                label = "14 V IN $revLabelUpper",
                before = String.format(Locale.ROOT, "%.3f", before14v),
                after = String.format(Locale.ROOT, "%.3f", after14v),
                unit = "ms",
                change = DualInjectionHelpers.formatDeltaPercent(before14v, after14v),
            ),
        )
    } else {
        emptyList()
    }
    val reason = when {
        state.binReading || state.rereadPending -> "Waiting for the BIN to re-read"
        !port.hasTvubDefinition -> "TVUB_PFI is not in this definition"
        port.tvubError != null -> port.tvubError
        else -> null
    }

    WriteBand(
        title = "TVUB_PFI",
        what = "TVUB_PFI",
        target = writeTarget,
        onWrite = { vm.writePortTvub(writeTarget) },
        enabled = state.canWritePortTvub,
        alwaysWrite = state.port.tvubPfiMap != null,
        values = values,
        pending = state.binReading || state.rereadPending,
        reason = reason,
        status = port.tvubWriteOutcome.toWriteStatus(),
        modifier = Modifier.testTag("med17-tvub-write-band"),
    )
}

private fun buildInjectorBandValues(
    hasDualFuelSlots: Boolean,
    revLabelUpper: String,
    beforeE0: Double?,
    beforeE100: Double?,
    afterE0: Double?,
    afterE100: Double?,
): List<WriteBandValue> {
    if (afterE0 == null) return emptyList()
    return if (hasDualFuelSlots && afterE100 != null) {
        listOf(
            WriteBandValue(
                label = "E0 IN $revLabelUpper",
                before = beforeE0?.let(DualInjectionHelpers::format6) ?: "—",
                after = DualInjectionHelpers.format6(afterE0),
                unit = "ms/%",
                change = DualInjectionHelpers.formatDeltaPercent(beforeE0, afterE0),
            ),
            WriteBandValue(
                label = "E100 IN $revLabelUpper",
                before = beforeE100?.let(DualInjectionHelpers::format6) ?: "—",
                after = DualInjectionHelpers.format6(afterE100),
                unit = "ms/%",
                change = DualInjectionHelpers.formatDeltaPercent(beforeE100, afterE100),
            ),
        )
    } else {
        listOf(
            WriteBandValue(
                label = "IN $revLabelUpper",
                before = beforeE0?.let(DualInjectionHelpers::format6) ?: "—",
                after = DualInjectionHelpers.format6(afterE0),
                unit = "ms/%",
                change = DualInjectionHelpers.formatDeltaPercent(beforeE0, afterE0),
            ),
        )
    }
}

private fun sampleAt14v(map: Map3d): Double? {
    if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
    val isColumn = map.zAxis.size > 1 && map.zAxis[0].size == 1
    val axis = if (isColumn) map.yAxis else map.xAxis
    if (axis.isEmpty()) return map.zAxis[0][0]
    val idx = axis.indices.minByOrNull { abs(axis[it] - 14.0) } ?: 0
    return if (isColumn) map.zAxis.getOrNull(idx)?.firstOrNull() else map.zAxis[0].getOrNull(idx)
}

@Composable
internal fun MissingDefinitionPlate(
    mapName: String,
    onOpenSetup: (() -> Unit)?,
) {
    val colors = TqTheme.colors
    Plate(
        modifier = Modifier.fillMaxWidth().testTag("med17-missing-definition"),
        variant = PlateVariant.Amber,
        contentPadding = PaddingValues(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                StatusDot(StatusKind.Warn, size = 8.dp)
                Text(
                    "$mapName is not in this definition",
                    style = TqTheme.typography.bodyMedium,
                    color = colors.text,
                )
            }
            if (onOpenSetup != null) {
                TqOutlineButton(
                    text = "Open Setup",
                    onClick = onOpenSetup,
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("med17-open-setup"),
                )
            }
        }
    }
}
