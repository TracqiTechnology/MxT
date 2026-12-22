package ecu.med9

import data.model.EcuPlatform
import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.EcuLogAdapter
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.api.EcuLoggerAdapter
import ecu.api.EcuMapCatalog
import ecu.api.EcuModule
import ecu.api.EcuOptimizerAdapter
import ecu.api.EcuPhysicsModel
import ecu.api.EcuSimulatorAdapter
import ecu.api.EcuWorkflowDescriptor
import ecu.api.KlineLoggerAdapter
import ecu.api.MapWriteTargetPolicy
import ecu.api.NativeSingleTablePolicy
import ecu.shared.BoschPidLaws
import ecu.shared.Me7StyleLogAdapter
import ecu.shared.Me7StyleSimulatorAdapter
import ecu.shared.StaticVeOptimizerPipeline

/**
 * Complete plug-in ECU module for Bosch MED9.x.
 */
object Med9Module : EcuModule {
    override val platform: EcuPlatform = EcuPlatform.MED9
    override val physics: EcuPhysicsModel = Med9PhysicsModel
    override val writeTargetPolicy: MapWriteTargetPolicy = NativeSingleTablePolicy
    override val workflow: EcuWorkflowDescriptor = Med9WorkflowDescriptor
    override val logs: EcuLogAdapter = Me7StyleLogAdapter(
        supportedConsumers = setOf(
            LogConsumer.LDRPID,
            LogConsumer.OPTIMIZER,
            LogConsumer.PLSOL,
            LogConsumer.WDKUGDN,
            LogConsumer.FKKVS,
            LogConsumer.KFZW_KNOCK,
            LogConsumer.SIMULATOR
        ),
        support5120Scaling = false
    )
    override val logger: EcuLoggerAdapter = KlineLoggerAdapter
    override val mapCatalog: EcuMapCatalog = Med9MapCatalog
    override val optimizer: EcuOptimizerAdapter = StaticVeOptimizerPipeline(EcuPlatform.MED9)
    override val simulator: EcuSimulatorAdapter = object : Me7StyleSimulatorAdapter(
        defaultProfileResourcePath = "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json",
        defaultLogPlotterPreset = VehicleDynoProfile.GOLF_R_S3,
        applyKftarx = false
    ) {
        override fun defaultGearRatios(): DoubleArray = Med9PhysicsModel.defaultGearRatios

        override fun computeClosedLoopPidStep(
            pidMode: PidSimulator.PidMode,
            timeSec: Double,
            dtSec: Double,
            rpm: Double,
            lde: Double,
            prevLde: Double,
            dynamicThreshold: Double,
            calibration: EcuCalibrationSnapshot,
            physics: EcuPhysicsModel
        ): EcuPhysicsModel.PidStepResult {
            val q0 = BoschPidLaws.normalizePidGain(calibration.pidGainAt(calibration.kfldrq0, rpm, lde), default = 40.0, maxGain = 200.0)
            val q1 = BoschPidLaws.normalizePidGain(calibration.pidGainAt(calibration.kfldrq1, rpm, lde), default = 15.0, maxGain = 200.0)
            val q2 = BoschPidLaws.normalizePidGain(calibration.pidGainAt(calibration.kfldrq2, rpm, lde), default = 6.0, maxGain = 200.0)
            return physics.computePidStep(
                mode = pidMode,
                stepIndex = if (timeSec > 0.0) 1 else 0,
                lde = lde,
                previousLde = if (timeSec > 0.0) prevLde else lde,
                q0 = q0,
                q1 = q1,
                q2 = q2,
                ldrq0s = q0 * 0.35,
                ldrq1st = q1 * 0.35,
                dtMs = dtSec * 1000.0,
                referenceCycleMs = 20.0
            )
        }
    }
}

/** [java.util.ServiceLoader] entry point exposing [Med9Module] to `:core`. */
class Med9ModuleProvider : EcuModule by Med9Module
