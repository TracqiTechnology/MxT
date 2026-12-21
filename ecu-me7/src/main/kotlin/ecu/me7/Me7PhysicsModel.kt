package ecu.me7

import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel
import ecu.shared.BoschPidLaws
import java.util.Locale

/**
 * Bosch ME7.x physics and boost-control laws (Funktionsrahmen LDRPID 25.10, BRLPSSOL, BRLRLSOL).
 */
object Me7PhysicsModel : EcuPhysicsModel {

    override val pidControlLaw: EcuPhysicsModel.PidControlLaw =
        EcuPhysicsModel.PidControlLaw.ME7_VELOCITY_PER_100_HPA

    override val supportsMdnormScaling: Boolean = false
    override val usesAdaptiveVeModel: Boolean = false
    override val supportsNativeChecksums: Boolean = true
    override val defaultKfmiopRpmOnX: Boolean = false

    override val defaultDisplacementLiters: Double = 2.7
    override val defaultDisplacementCc: Double = 2671.0
    override val defaultCylinders: Int = 6
    // Audi B5 S4 01E 6-speed manual ratios ([default, 1st..6th])
    override val defaultGearRatios: DoubleArray = BoschPidLaws.B5_S4_01E_GEAR_RATIOS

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
    ): EcuPhysicsModel.PidStepResult = BoschPidLaws.velocityPer100Step(
        mode = mode,
        stepIndex = stepIndex,
        lde = lde,
        previousLde = previousLde,
        q0 = q0,
        q1 = q1,
        q2 = q2,
        ldrq0s = ldrq0s,
        ldrq1st = ldrq1st,
        dtMs = dtMs,
        referenceCycleMs = referenceCycleMs
    )

    /**
     * ME7 FR Finding 10 (line 144453): "KFLDRQ2: bei n < 2500/min = 0;
     * bei n > 2500 schrittweise bis auf max. 0.6 x LDRQ0DY steigern".
     */
    override fun validatePidDMap(kfldrq2: Map3d?, effectiveMaxP: Double): List<String> {
        if (kfldrq2 == null) return emptyList()
        val warnings = mutableListOf<String>()

        for (rpmIdx in kfldrq2.yAxis.indices) {
            if (rpmIdx >= kfldrq2.zAxis.size) break
            val rpm = kfldrq2.yAxis[rpmIdx]
            if (rpm < 2500) {
                for (pIdx in kfldrq2.xAxis.indices) {
                    if (pIdx >= kfldrq2.zAxis[rpmIdx].size) break
                    if (kfldrq2.zAxis[rpmIdx][pIdx] > 0.001) {
                        warnings.add(
                            "WARNING: KFLDRQ2: D-gain ${String.format(Locale.ROOT, "%.3f", kfldrq2.zAxis[rpmIdx][pIdx])} at " +
                                "${rpm.toInt()} RPM — ME7 recommends 0 below 2500 RPM (line 144453)"
                        )
                        break
                    }
                }
            }
        }

        val maxQ2 = kfldrq2.zAxis.flatMap { it.toList() }.maxOrNull() ?: 0.0
        if (maxQ2 > 0.9 * effectiveMaxP) {
            warnings.add(
                "WARNING: KFLDRQ2: max D-gain ${String.format(Locale.ROOT, "%.3f", maxQ2)} exceeds 90% of " +
                    "LDRQ0DY (${String.format(Locale.ROOT, "%.3f", effectiveMaxP)}). ME7 recommends max 0.6 x LDRQ0DY = " +
                    "${String.format(Locale.ROOT, "%.3f", 0.6 * effectiveMaxP)} (line 144453)"
            )
        }

        return warnings
    }

    override fun isPidDForbiddenAtRpm(rpm: Double): Boolean = rpm < 2500.0

    override fun enforcePidDConstraints(
        candidate: Double,
        rpm: Double,
        lde: Double,
        referencePMap: Map3d?
    ): Double {
        if (rpm < 2500.0) return 0.0
        if (referencePMap != null) {
            val pCap = referencePMap.lookup(lde, rpm) * 0.6
            if (pCap.isFinite() && pCap > 0.0) {
                return candidate.coerceAtMost(pCap)
            }
        }
        return candidate
    }

    override fun pressureToLoad(
        pressureMbar: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = BoschPidLaws.staticVePressureToLoad(pressureMbar, params)

    override fun loadToPressure(
        loadPercent: Double,
        params: EcuPhysicsModel.LoadPressureParams
    ): Double = BoschPidLaws.staticVeLoadToPressure(loadPercent, params)
}
