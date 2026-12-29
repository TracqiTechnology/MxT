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
import data.model.EcuPlatform
import data.project.Car
import data.project.CarHardware
import di.rememberCalibrationRepository
import domain.model.me7.shownMapSensorRange
import domain.model.me7.withMapSensorRange
import domain.model.presets.InjectorPresets
import domain.port.DualInjectionSettings
import ecu.registry.EcuModules
import ui.components.parseDecimalOrNull
import ui.components.tq.Plate
import ui.components.tq.TqPicker
import ui.components.tq.TqPillField
import ui.components.tq.TqQuietLink
import ui.components.tq.TqTableRowDivider
import ui.screens.dualinjection.DualInjectionHelpers
import ui.screens.fueling.MafHousingPicker
import ui.theme.TqTheme
import java.math.BigDecimal
import java.math.RoundingMode

private const val UNSPECIFIED = "Unspecified"
/** Holds "Unspecified" on one line; grows with the text size. */
private val NUMBER_FIELD_WIDTH = 120.dp

/** "349", "144.5": a size as a field shows it. */
internal fun sizeText(value: Double): String =
    BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

/** Hardware size when recorded, else the settings size when it differs from the app's default. */
private fun shownDualSize(hardwareSize: Double?, settingsSize: Double, defaultSize: Double): Double? =
    hardwareSize ?: settingsSize.takeIf { it.isFinite() && it > 0.0 && it != defaultSize }

/** Setup's "On the car": the parts [car]'s family has a calculation for. Editing one saves `car.json` alone. */
@Composable
internal fun OnTheCarPlate(
    car: Car,
    state: ConfigurationUiState,
    onChange: ((CarHardware) -> CarHardware) -> Unit,
    modifier: Modifier = Modifier,
    onClearPortInjector: () -> Unit = { onChange { it.copy(portCcMinAt3Bar = null) } },
    onClearDirectInjector: () -> Unit = { onChange { it.copy(directCcMinAt100Bar = null) } },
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
            val dualDefaults = DualInjectionSettings()
            val shownPort = shownDualSize(
                hardware.portCcMinAt3Bar,
                state.dualInjection.portInjectorFlowRateCcMin,
                dualDefaults.portInjectorFlowRateCcMin,
            )
            val shownDirect = shownDualSize(
                hardware.directCcMinAt100Bar,
                state.dualInjection.directInjectorFlowRateCcMin,
                dualDefaults.directInjectorFlowRateCcMin,
            )
            if (hasPort || (!definitionRead && shownPort != null)) {
                NumberRow("Port injectors at 3 bar", car.id, shownPort, "setup-port-injectors") { size ->
                    if (size == null) onClearPortInjector() else onChange { it.copy(portCcMinAt3Bar = size) }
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
                    selected = shownDirect,
                    options = originals.keys.toList(),
                    text = { originals[it] ?: "${sizeText(it)} cc/min" },
                    tag = "setup-direct-injectors",
                ) { size ->
                    if (size == null) onClearDirectInjector() else onChange { it.copy(directCcMinAt100Bar = size) }
                }
            } else {
                // No port injectors, or not known yet: MxT has no original flow to offer for such a file.
                NumberRow("Direct injectors at 100 bar", car.id, shownDirect, "setup-direct-injectors") { size ->
                    if (size == null) onClearDirectInjector() else onChange { it.copy(directCcMinAt100Bar = size) }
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
            if (car.family == EcuPlatform.ME7) {
                TqTableRowDivider()
                NumberRow("MAP sensor range", car.id, shownMapSensorRange(hardware), "setup-map-sensor", unit = "mbar abs") { range ->
                    onChange { it.withMapSensorRange(range) }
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
private fun NumberRow(
    label: String,
    carId: String,
    value: Double?,
    tag: String,
    unit: String = "cc/min",
    onCommit: (Double?) -> Unit,
) {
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
            Text(unit, style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3)
        }
    }
}
