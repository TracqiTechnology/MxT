package ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import data.parser.xdf.TableDefinition
import di.rememberBinWriteGateway
import di.rememberDraftRepository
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
        CalibrationGroupId.ENGINE_SPEED -> "Engine Speed"
        CalibrationGroupId.DRIVETRAIN -> "Drivetrain"
    }

/** The rail item representing this calibration group. */
val CalibrationGroupId.railItem: CarRailItem
    get() = when (this) {
        CalibrationGroupId.RANGE -> CarRailItem.RANGE
        CalibrationGroupId.FUELING -> CarRailItem.FUELING
        CalibrationGroupId.AIR_MODEL -> CarRailItem.AIR_MODEL
        CalibrationGroupId.TORQUE_TIMING -> CarRailItem.TORQUE_TIMING
        CalibrationGroupId.BOOST -> CarRailItem.BOOST
        CalibrationGroupId.ENGINE_SPEED -> CarRailItem.ENGINE_SPEED
        CalibrationGroupId.DRIVETRAIN -> CarRailItem.DRIVETRAIN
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
        CalibrationStepId.REV_LIMIT -> "Rev Limit"
        CalibrationStepId.IDLE -> "Idle"
        CalibrationStepId.SPEED_LIMIT -> "Speed Limit"
        CalibrationStepId.WHEELS_GEARS -> "Wheels & Gears"
        CalibrationStepId.TRACTION -> "Traction"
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

/** True when [view] equals [pillLabel] or one of its `" / "`-separated parts. */
internal fun matchesPillLabel(pillLabel: String, view: String): Boolean {
    val trimmed = view.trim()
    if (pillLabel.equals(trimmed, ignoreCase = true)) return true
    return pillLabel.split(" / ").any { it.trim().equals(trimmed, ignoreCase = true) }
}

/**
 * Quiet settings pages whose constants currently differ between the open draft and its parent
 * revision, derived from [domain.port.DraftRepository.changedMaps]. Clears automatically on
 * draft discard, finish, or revert to parent bytes.
 */
@Composable
internal fun rememberWrittenQuietSteps(
    workflow: EcuWorkflowDescriptor,
    definitions: List<TableDefinition>,
    readCommit: Long,
): Set<CalibrationStepId> {
    val draftRepo = rememberDraftRepository()
    val binWriter = rememberBinWriteGateway()
    val draftCar by draftRepo.car.collectAsState()
    val draftVersion by draftRepo.version.collectAsState()
    val commitCount by binWriter.commitCount.collectAsState()
    val quietPages = remember(workflow) { workflow.settingsPages.filter { it.quiet } }
    if (quietPages.isEmpty() || definitions.isEmpty()) return emptySet()
    val currentCar = draftCar ?: return emptySet()
    val changed = remember(currentCar, draftVersion, commitCount, readCommit, definitions) {
        draftRepo.changedMaps(currentCar, definitions).orEmpty()
    }
    if (changed.isEmpty()) return emptySet()
    return remember(quietPages, changed) {
        quietPages.filter { page ->
            val prefix = "${page.title}: "
            changed.any { it.startsWith(prefix) }
        }.mapTo(HashSet()) { it.step }
    }
}
