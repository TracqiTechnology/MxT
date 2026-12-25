package ecu.med17

import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.plsol.Plsol
import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel
import ecu.shared.BoschPidLaws

/**
 * Bosch MED17.x physics and boost-control laws (Funktionsrahmen LDRPID parallel `%/1000 hPa`,
 * BGRLSOL Bild PSRS `psrs_w = rl / fupsrls_w + pbrints_w`, `MDNORM` torque normalization).
 */
object Med17PhysicsModel : EcuPhysicsModel {

    override val pidControlLaw: EcuPhysicsModel.PidControlLaw =
        EcuPhysicsModel.PidControlLaw.MED17_PARALLEL_PER_1000_HPA

    override val supportsMdnormScaling: Boolean = true
    override val usesAdaptiveVeModel: Boolean = true
    override val supportsNativeChecksums: Boolean = false
    override val defaultKfmiopRpmOnX: Boolean = false

    override val defaultDisplacementLiters: Double = 2.48
    override val defaultCylinders: Int = 5
    // Audi RS3 / TTRS DQ500 7-speed DSG total drive ratios (FD1=4.769 for G1/4/5; FD2=3.444 for G2/3/6/7)
    override val defaultGearRatios: DoubleArray = doubleArrayOf(5.78, 16.99, 8.70, 5.78, 4.87, 3.76, 2.62, 2.19)

    override fun computePidStep(
        mode: PidSimulator.PidMode,
        stepIndex: Int,
        lde: Double,
        previousLde: Double,
        q0: Double,
        q1: Double,
        q2: Double,
        ldrq0s: Double,
        ldrq1st: Double,
        dtMs: Double,
        referenceCycleMs: Double
    ): EcuPhysicsModel.PidStepResult = BoschPidLaws.parallelPer1000Step(
        stepIndex = stepIndex,
        lde = lde,
        previousLde = previousLde,
        q0 = q0,
        q1 = q1,
        q2 = q2,
        dtMs = dtMs,
        referenceCycleMs = referenceCycleMs
    )

    override fun validatePidDMap(kfldrq2: Map3d?, effectiveMaxP: Double): List<String> = emptyList()

    override fun isPidDForbiddenAtRpm(rpm: Double): Boolean = false

    // MED17.1.62 KFLDRQ0/Q1/Q2 are 16-bit unsigned with scaling X * 0.005 (65535 * 0.005 = 327.675).
    override val defaultMaxPidGain: Double = 327.675

    override fun enforcePidDConstraints(
        candidate: Double,
        rpm: Double,
        lde: Double,
        referencePMap: Map3d?
    ): Double = candidate

    override fun pressureToLoad(
        pressureMbar: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = if (params.useNativeMed17Model) {
        (pressureMbar - params.pbrintsMbar) * params.fupsrls
    } else {
        BoschPidLaws.staticVePressureToLoad(pressureMbar, params)
    }

    override fun loadToPressure(
        loadPercent: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = if (params.useNativeMed17Model) {
        Plsol.psrs(loadPercent, params.fupsrls, params.pbrintsMbar)
    } else {
        BoschPidLaws.staticVeLoadToPressure(loadPercent, params)
    }
}
