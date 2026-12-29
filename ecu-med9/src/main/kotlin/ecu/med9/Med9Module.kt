package ecu.med9

import data.model.EcuPlatform
import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.PidSimulator
import domain.model.simulator.coverage.SimulatorDefaults
import domain.model.simulator.coverage.SimulatorInput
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
    /** What only a controller with a dynamic and a quasi-stationary mode takes. */
    private val ONE_MODE = setOf(SimulatorInput.UMDYLDR, SimulatorInput.LDRQ0S, SimulatorInput.LDRQ1ST)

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
        applyKftarx = false,
        // LDRPID's sample time, from the private MED9 A2L (D915A_N43J050.A2L), #473.
        boostControllerCycleMs = 50.0
    ) {
        /** The one-mode controller has no floor under its I-term on overshoot. */
        override fun inputs(): List<SimulatorInput> =
            super.inputs() - SimulatorInput.OVERSHOOT_I_FLOOR + SimulatorInput.INJECTION_TIME

        override val injectsOnPort: Boolean = false

        /**
         * The I-term limits and the duty ceiling are read as on ME7: the MED9 A2L gives them the same roles. The
         * controller simulated has one mode, so there is no threshold or quasi-stationary gain to read.
         */
        override fun unread(): Set<SimulatorInput> =
            super.unread() - setOf(SimulatorInput.KFLDIOPU, SimulatorInput.LDDIMXN, SimulatorInput.LDDIMNN, SimulatorInput.TVLDMX) +
                ONE_MODE

        override fun absentNoteOf(input: SimulatorInput): String? =
            if (input in ONE_MODE) "one-mode controller" else super.absentNoteOf(input)

        override fun defaultTextOf(input: SimulatorInput): String? = if (input in ONE_MODE) null else when (input) {
            SimulatorInput.KFLDRQ0 -> "${SimulatorDefaults.MED9_Q0} %/100 hPa"
            SimulatorInput.KFLDRQ1 -> "${SimulatorDefaults.MED9_Q1} %/100 hPa"
            SimulatorInput.KFLDRQ2 -> "${SimulatorDefaults.MED9_Q2} %/100 hPa"
            else -> super.defaultTextOf(input)
        }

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
            // KFLDRQ0/1/2 are % per 100 hPa (D915A_N43J050.A2L:97448-97456), ten times that in the law's % per 1000 hPa.
            fun gain(map: domain.math.map.Map3d?, default: Double): Double = 10.0 * BoschPidLaws.normalizePidGain(
                calibration.pidGainAt(map, rpm, lde), default = default, maxGain = 200.0
            )
            val q0 = gain(calibration.kfldrq0, SimulatorDefaults.MED9_Q0)
            val q1 = gain(calibration.kfldrq1, SimulatorDefaults.MED9_Q1)
            val q2 = gain(calibration.kfldrq2, SimulatorDefaults.MED9_Q2)
            return physics.computePidStep(
                mode = pidMode,
                stepIndex = if (timeSec > 0.0) 1 else 0,
                lde = lde,
                previousLde = if (timeSec > 0.0) prevLde else lde,
                q0 = q0,
                q1 = q1,
                q2 = q2,
                ldrq0s = q0 * SimulatorDefaults.STATIONARY_SHARE,
                ldrq1st = q1 * SimulatorDefaults.STATIONARY_SHARE,
                dtMs = dtSec * 1000.0,
                referenceCycleMs = boostControllerCycleMs
            )
        }
    }
}

/** [java.util.ServiceLoader] entry point exposing [Med9Module] to `:core`. */
class Med9ModuleProvider : EcuModule by Med9Module
