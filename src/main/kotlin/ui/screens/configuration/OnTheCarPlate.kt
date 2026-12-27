package ui.screens.configuration

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.project.Car
import data.project.CarHardware
import di.rememberCalibrationRepository
import domain.model.me7.MapSensorWizard.MapSensorPill
import domain.model.presets.InjectorPresets
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import ui.components.parseDecimalOrNull
import ui.components.tq.Plate
import ui.components.tq.TqPicker
import ui.components.tq.TqPillField
import ui.components.tq.TqQuietLink
import ui.components.tq.TqTableRowDivider
import ui.screens.dualinjection.DualInjectionHelpers
import ui.screens.fueling.MafHousingPicker
import ui.screens.me7maps.pill
import ui.screens.me7maps.points
import ui.theme.TqTheme
import java.math.BigDecimal
import java.math.RoundingMode

private const val UNSPECIFIED = "Unspecified"
/** Holds "Unspecified" on one line; grows with the text size. */
private val NUMBER_FIELD_WIDTH = 120.dp

/** "349", "144.5": a size as a field shows it. */
internal fun sizeText(value: Double): String =
    BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

/** Setup's "On the car": the parts [car]'s family has a calculation for. Editing one saves `car.json` alone. */
@Composable
internal fun OnTheCarPlate(
    car: Car,
    state: ConfigurationUiState,
    onChange: ((CarHardware) -> CarHardware) -> Unit,
    modifier: Modifier = Modifier,
) {
    val module = EcuModules.forPlatform(car.family)
    val workflow = module.workflow
    val hardware = state.hardware
    Plate(modifier = modifier.testTag("setup-on-the-car")) {
        Text(
            text = "On the car",
            style = TqTheme.typography.titleMedium,
            color = TqTheme.colors.text,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        if (workflow.capabilities.hasDualInjection) {
            val calibration = rememberCalibrationRepository()
            val calibrationState by calibration.state.collectAsState()
            val hasPort = remember(calibrationState) {
                DualInjectionHelpers.hasPortInjection(calibration, module.writeTargetPolicy)
            }
            val definitionRead = calibrationState.tables.isNotEmpty() && !calibrationState.isReading
            if (hasPort || (!definitionRead && hardware.portCcMinAt3Bar != null)) {
                NumberRow("Port injectors at 3 bar", car.id, hardware.portCcMinAt3Bar, "setup-port-injectors") { size ->
                    onChange { it.copy(portCcMinAt3Bar = size) }
                }
                TqTableRowDivider()
            }
            if (hasPort) {
                // The presets' flows are the ones KRKATE_GDI is calibrated with, as the Injectors page applies them.
                val originals = mapOf(
                    InjectorPresets.DAZA_GDI.flowRateCcPerMin to "DAZA original",
                    InjectorPresets.DNWA_GDI.flowRateCcPerMin to "DNWA original",
                )
                PickerRow(
                    label = "Direct injectors",
                    selected = hardware.directCcMinAt100Bar,
                    options = originals.keys.toList(),
                    text = { originals[it] ?: "${sizeText(it)} cc/min" },
                    tag = "setup-direct-injectors",
                ) { size -> onChange { it.copy(directCcMinAt100Bar = size) } }
            } else {
                // No port injectors, or not known yet: MxT has no original flow to offer for such a file.
                NumberRow("Direct injectors at 100 bar", car.id, hardware.directCcMinAt100Bar, "setup-direct-injectors") { size ->
                    onChange { it.copy(directCcMinAt100Bar = size) }
                }
            }
        } else {
            NumberRow("Injectors", car.id, hardware.injectorCcMin, "setup-injectors") { size ->
                onChange { it.copy(injectorCcMin = size, legacyInjectorConflict = null) }
            }
            hardware.legacyInjectorConflict?.let { conflict ->
                Row(
                    modifier = Modifier.padding(bottom = 8.dp).testTag("setup-injector-conflict"),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Two sizes saved", style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn)
                    TqQuietLink(
                        text = "${sizeText(conflict.primaryCcMin)} (Injectors)",
                        onClick = { onChange { it.copy(injectorCcMin = conflict.primaryCcMin) } },
                        underline = true,
                        modifier = Modifier.testTag("setup-injector-conflict-primary"),
                    )
                    TqQuietLink(
                        text = "${sizeText(conflict.openLoopCcMin)} (Open Loop)",
                        onClick = { onChange { it.copy(injectorCcMin = conflict.openLoopCcMin) } },
                        underline = true,
                        modifier = Modifier.testTag("setup-injector-conflict-open-loop"),
                    )
                }
            }
            if (workflow.capabilities.hasMlhfmTable) {
                TqTableRowDivider()
                SetupKeyValueRow(label = "MAF housing", labelWidth = null) {
                    MafHousingPicker(
                        stateKey = car.id,
                        options = workflow.mafHousings,
                        selected = hardware.mafHousingMm,
                        tag = "setup-maf-housing",
                        offerUnspecified = true,
                    ) { mm -> onChange { it.copy(mafHousingMm = mm) } }
                }
            }
            if (workflow.calibrationGroups.any { CalibrationStepId.MAP_SENSOR in it.steps }) {
                TqTableRowDivider()
                PickerRow(
                    label = "MAP sensor",
                    selected = hardware.mapSensor,
                    options = MapSensorPill.entries.map { it.points() },
                    text = { it.pill()?.label ?: "Custom" },
                    tag = "setup-map-sensor",
                ) { points -> onChange { it.copy(mapSensor = points) } }
            }
        }
        if (workflow.calibrationGroups.any { CalibrationStepId.PRESSURE_SENSORS in it.steps }) {
            val ranges = state.pressureRanges
            val saved = hardware.pressureSensorsBar
            if (!ranges.isNullOrEmpty() || saved != null) {
                TqTableRowDivider()
                PickerRow(
                    label = "Pressure sensors",
                    selected = saved,
                    options = ranges.orEmpty(),
                    text = { "$it bar" },
                    tag = "setup-pressure-sensors",
                ) { bar -> onChange { it.copy(pressureSensorsBar = bar) } }
                if (saved != null && ranges != null && saved !in ranges) {
                    Text(
                        "Not available on this car",
                        style = TqTheme.typography.bodySmall,
                        color = TqTheme.colors.warn,
                        modifier = Modifier.padding(bottom = 8.dp).testTag("setup-pressure-sensors-unavailable"),
                    )
                }
            }
        }
    }
}

/** A pill picker whose first choice says nothing is said. A saved value outside [options] is listed too. */
@Composable
private fun <T : Any> PickerRow(
    label: String,
    selected: T?,
    options: List<T>,
    text: (T) -> String,
    tag: String,
    onSelect: (T?) -> Unit,
) {
    val all: List<T?> = listOf<T?>(null) + options + listOfNotNull(selected?.takeIf { it !in options })
    SetupKeyValueRow(label = label, labelWidth = null) {
        TqPicker(
            options = all,
            selected = selected,
            onSelect = onSelect,
            label = { option -> option?.let(text) ?: UNSPECIFIED },
            modifier = Modifier.testTag(tag),
            optionTag = { option -> "$tag-option-${option?.let(text) ?: UNSPECIFIED}" },
        )
    }
}

/**
 * A size in cc/min. A number above 0 is saved as it is typed; anything else is still being typed and saves nothing.
 * "Clear" takes the size back.
 */
@Composable
private fun NumberRow(label: String, carId: String, value: Double?, tag: String, onCommit: (Double?) -> Unit) {
    var draft by remember(carId, tag) { mutableStateOf(value?.let(::sizeText).orEmpty()) }
    LaunchedEffect(carId, value) {
        if (draft.parseDecimalOrNull() != value) draft = value?.let(::sizeText).orEmpty()
    }
    SetupKeyValueRow(label = label, labelWidth = null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (value != null) {
                TqQuietLink(text = "Clear", onClick = { draft = ""; onCommit(null) }, modifier = Modifier.testTag("$tag-clear"))
            }
            TqPillField(
                value = draft,
                onValueChange = { typed ->
                    draft = typed
                    typed.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let(onCommit)
                },
                placeholder = UNSPECIFIED,
                modifier = Modifier.width(NUMBER_FIELD_WIDTH * LocalDensity.current.fontScale.coerceAtLeast(1f))
                    .testTag(tag),
            )
            Text("cc/min", style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3)
        }
    }
}
