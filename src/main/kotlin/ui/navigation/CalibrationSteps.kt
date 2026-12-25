package ui.navigation

import data.model.StabilityLevel
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

/** The rail label for a calibration group. */
val CalibrationGroupId.label: String
    get() = when (this) {
        CalibrationGroupId.RANGE -> "Range"
        CalibrationGroupId.FUELING -> "Fueling"
        CalibrationGroupId.AIR_MODEL -> "Air Model"
        CalibrationGroupId.TORQUE_TIMING -> "Torque & Timing"
        CalibrationGroupId.BOOST -> "Boost"
    }

/** The rail item representing this calibration group. */
val CalibrationGroupId.railItem: CarRailItem
    get() = when (this) {
        CalibrationGroupId.RANGE -> CarRailItem.RANGE
        CalibrationGroupId.FUELING -> CarRailItem.FUELING
        CalibrationGroupId.AIR_MODEL -> CarRailItem.AIR_MODEL
        CalibrationGroupId.TORQUE_TIMING -> CarRailItem.TORQUE_TIMING
        CalibrationGroupId.BOOST -> CarRailItem.BOOST
    }

/** The step-tab label for a calibration step. */
val CalibrationStepId.label: String
    get() = when (this) {
        CalibrationStepId.RANGE -> "Range"
        CalibrationStepId.INJECTORS -> "Injectors"
        CalibrationStepId.PFI_SHARE -> "PFI Share"
        CalibrationStepId.FUEL_TRIM -> "Fuel Trim"
        CalibrationStepId.CLOSED_LOOP -> "Closed Loop"
        CalibrationStepId.OPEN_LOOP -> "Open Loop"
        CalibrationStepId.MAP_SENSOR -> "MAP Sensor"
        CalibrationStepId.PRESSURE_SENSORS -> "Pressure Sensors"
        CalibrationStepId.VE_MODEL -> "VE Model"
        CalibrationStepId.ALPHA_N -> "Alpha-N"
        CalibrationStepId.TORQUE_TIMING -> "Torque & Timing"
        CalibrationStepId.SIGNAL_CHAIN -> "Signal Chain"
        CalibrationStepId.BOOST_REQUEST -> "Boost Request"
        CalibrationStepId.THROTTLE_HANDOFF -> "Throttle Handoff"
        CalibrationStepId.BOOST_CONTROL -> "Boost Control"
        CalibrationStepId.INTAKE_TEMP -> "Intake Temp"
    }

/** Feature stability badge shown on a calibration step tab. */
val CalibrationStepId.stability: StabilityLevel
    get() = when (this) {
        CalibrationStepId.PFI_SHARE,
        CalibrationStepId.FUEL_TRIM,
        CalibrationStepId.INTAKE_TEMP,
        CalibrationStepId.MAP_SENSOR -> StabilityLevel.BETA
        else -> StabilityLevel.STABLE
    }

/** Returns the group that lists [step] in this workflow, or null if the family does not list it. */
fun EcuWorkflowDescriptor.groupOf(step: CalibrationStepId): CalibrationGroupId? =
    calibrationGroups.firstOrNull { step in it.steps }?.id

/** Returns the steps of [group] that this workflow offers for [tables], in descriptor order. */
fun EcuWorkflowDescriptor.offeredSteps(
    group: CalibrationGroupId,
    tables: List<Pair<TableDefinition, Map3d>>,
): List<CalibrationStepId> =
    calibrationGroups.firstOrNull { it.id == group }
        ?.steps
        ?.filter { offersStep(it, tables) }
        .orEmpty()

/** True when this workflow lists [group] with at least one step offered for [tables]. */
fun EcuWorkflowDescriptor.offersGroup(
    group: CalibrationGroupId,
    tables: List<Pair<TableDefinition, Map3d>>,
): Boolean = offeredSteps(group, tables).isNotEmpty()

/** The two interim pills on [CalibrationStepId.INJECTORS] where the family has dual injection. */
internal const val FUELING_VIEW = "Fueling"
internal const val DUAL_INJECTION_VIEW = "Dual Injection"

/** Interim torque pill label on [CalibrationStepId.TORQUE_TIMING]. */
fun EcuWorkflowDescriptor.torquePillLabel(): String =
    listOfNotNull(nomenclature.kfmiopLabel, nomenclature.kfmirlLabel.takeIf { capabilities.hasKfmirl })
        .joinToString(" / ")

/** Interim timing pill label on [CalibrationStepId.TORQUE_TIMING]. */
fun EcuWorkflowDescriptor.timingPillLabel(): String =
    "${nomenclature.kfzwopLabel} / KFZW"

/** True when [view] equals [pillLabel] or one of its `" / "`-separated parts. */
internal fun matchesPillLabel(pillLabel: String, view: String): Boolean {
    val trimmed = view.trim()
    if (pillLabel.equals(trimmed, ignoreCase = true)) return true
    return pillLabel.split(" / ").any { it.trim().equals(trimmed, ignoreCase = true) }
}
