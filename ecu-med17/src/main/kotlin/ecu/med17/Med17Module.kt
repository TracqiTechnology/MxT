package ecu.med17

import data.model.EcuPlatform
import ecu.api.CalibrationStrategies
import ecu.api.EcuLogAdapter
import ecu.api.EcuLoggerAdapter
import ecu.api.EcuMapCatalog
import ecu.api.EcuModule
import ecu.api.EcuOptimizerAdapter
import ecu.api.EcuPhysicsModel
import ecu.api.EcuSimulatorAdapter
import ecu.api.EcuWorkflowDescriptor
import ecu.api.MapWriteTargetPolicy
import ecu.api.UdsCanLoggerAdapter
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.lambdatarget.LambdaTargetResolver
import domain.port.CalibrationState

/**
 * Complete plug-in ECU module for Bosch MED17.x (including DS1 flex/map-switching policy).
 */
object Med17Module : EcuModule {
    override val calibrationStrategies: CalibrationStrategies = Ds1MapWriteTargetPolicy
    override val platform: EcuPlatform = EcuPlatform.MED17
    override val physics: EcuPhysicsModel = Med17PhysicsModel
    override val writeTargetPolicy: MapWriteTargetPolicy = Ds1MapWriteTargetPolicy
    override val workflow: EcuWorkflowDescriptor = Med17WorkflowDescriptor
    override val logs: EcuLogAdapter = Med17LogAdapter
    override val logger: EcuLoggerAdapter = UdsCanLoggerAdapter
    override val mapCatalog: EcuMapCatalog = Med17MapCatalog
    override val optimizer: EcuOptimizerAdapter = Med17OptimizerAdapter
    override val simulator: EcuSimulatorAdapter = Med17SimulatorAdapter
}

/** Native Bosch MED17 policy (no DS1 switch slots; discovers canonical native Bosch tables directly). */
internal object OemMed17WriteTargetPolicy : MapWriteTargetPolicy {
    override val supportsMapSwitching: Boolean = false

    override fun discoverTargets(
        family: MapWriteTargetPolicy.CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
    ): MapWriteTargetPolicy.SwitchCatalog = MapWriteTargetPolicy.SwitchCatalog(
        family = family,
        nativeTables = Ds1MapWriteTargetPolicy.discoverTargets(family, maps).nativeTables,
        gasolineSlots = emptyList(),
        ethanolSlots = emptyList(),
    )

    override fun resolveActiveTargets(
        family: MapWriteTargetPolicy.CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
        mapSwitch: Int?,
        ethanolPercent: Double?,
    ): List<Pair<TableDefinition, Map3d>> = discoverTargets(family, maps).nativeTables

    override fun nativeWriteOverwriteWarning(
        family: MapWriteTargetPolicy.CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
    ): String? = null
}

/** Native Bosch workflow selected from the active definition and the binary. */
internal object OemMed17Module : EcuModule by Med17Module {
    override val writeTargetPolicy: MapWriteTargetPolicy = OemMed17WriteTargetPolicy
    override val mapCatalog: EcuMapCatalog = object : EcuMapCatalog by Med17MapCatalog {
        override fun resolveCanonicalMap(name: String, mapList: List<Pair<TableDefinition, Map3d>>, hack5120: Boolean) =
            Med17MapCatalog.resolveCanonicalMap(name, mapList.filterNot { Ds1MapWriteTargetPolicy.isSwitchDefinition(it.first) }, hack5120)

        override fun resolveSnapshotExtras(ctx: EcuMapCatalog.SnapshotResolutionContext) =
            Med17MapCatalog.resolveSnapshotExtras(ctx, useSwitchTables = false)

        override fun hasActiveMapSwitchCalibration(mapList: List<Pair<TableDefinition, Map3d>>) = false
    }
    override val workflow = object : EcuWorkflowDescriptor by Med17WorkflowDescriptor {
        override val capabilities = Med17WorkflowDescriptor.capabilities.copy(
            hasDs1FlexMapSwitch = false, hasMultiSwitchKfzw = false,
        )
        override val lambdaTarget: LambdaTargetResolver = Med17LambdaTargetResolver(allowSwitches = false)
        override fun offersStep(
            step: EcuWorkflowDescriptor.CalibrationStepId,
            tables: List<Pair<TableDefinition, Map3d>>,
        ): Boolean = if (step == EcuWorkflowDescriptor.CalibrationStepId.LAMBDA_TARGET) {
            lambdaTarget.resolve(CalibrationState(tables = tables, hasMed17Switches = false), false).hasAnyWritable
        } else {
            Med17WorkflowDescriptor.offersStep(step, tables)
        }
    }
}

/** [java.util.ServiceLoader] entry point exposing [Med17Module] to `:core`. */
class Med17ModuleProvider : EcuModule by Med17Module
