package ecu.med9

import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel
import ecu.shared.BoschPidLaws

/**
 * Bosch MED9.x physics and boost-control laws (parallel `%/1000 hPa` LDRPID,
 * transposed `KFMIOP` default `(RPM on X, Load on Y)`, and ME7-style `KFURL`/`KFPBRK` VE model).
 */
object Med9PhysicsModel : EcuPhysicsModel {

    override val pidControlLaw: EcuPhysicsModel.PidControlLaw =
        EcuPhysicsModel.PidControlLaw.MED17_PARALLEL_PER_1000_HPA

    override val supportsMdnormScaling: Boolean = false
    override val usesAdaptiveVeModel: Boolean = false
    override val supportsNativeChecksums: Boolean = false
    override val defaultKfmiopRpmOnX: Boolean = true

    // VW/Audi 02Q 6-speed manual ratios ([default=3rd, 1st..6th], matching BoschPidLaws index convention)
    private val GOLF_R_S3_02Q_GEAR_RATIOS = doubleArrayOf(1.333, 3.400, 2.050, 1.333, 0.950, 0.737, 0.595)

    override val defaultDisplacementLiters: Double = 1.984
    override val defaultCylinders: Int = 4
    override val defaultGearRatios: DoubleArray = GOLF_R_S3_02Q_GEAR_RATIOS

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

    override fun enforcePidDConstraints(
        candidate: Double,
        rpm: Double,
        lde: Double,
        referencePMap: Map3d?
    ): Double = candidate

    override fun pressureToLoad(
        pressureMbar: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = BoschPidLaws.staticVePressureToLoad(pressureMbar, params)

    override fun loadToPressure(
        loadPercent: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = BoschPidLaws.staticVeLoadToPressure(loadPercent, params)
}
