package ecu.med17

import data.model.EcuPlatform
import ecu.api.CalibrationStrategies
import ecu.api.CalibrationStrategy
import ecu.api.EcuLogAdapter
import ecu.api.EcuLoggerAdapter
import ecu.api.EcuMapCatalog
import ecu.api.EcuModule
import ecu.api.EcuOptimizerAdapter
import ecu.api.EcuPhysicsModel
import ecu.api.EcuSimulatorAdapter
import ecu.api.EcuWorkflowDescriptor
import ecu.api.MapWriteTargetPolicy
import ecu.api.NativeSingleTablePolicy
import ecu.api.UdsCanLoggerAdapter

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

/** Manual native assignments only. Keep per-car policy separate from the registry singleton. */
internal object OemMed17Module : EcuModule by Med17Module {
    override val writeTargetPolicy: MapWriteTargetPolicy = NativeSingleTablePolicy
    override val workflow = object : EcuWorkflowDescriptor by Med17WorkflowDescriptor {
        override val capabilities = Med17WorkflowDescriptor.capabilities.copy(
            hasDs1FlexMapSwitch = false, hasMultiSwitchKfzw = false,
        )
    }
}

/** [java.util.ServiceLoader] entry point exposing [Med17Module] to `:core`. */
class Med17ModuleProvider : EcuModule by Med17Module
