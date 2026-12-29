package ecu.me7

import domain.math.map.Map3d
import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.checks.Me7TorqueMonitorSupport
import domain.model.simulator.coverage.IgnitionAngles
import domain.model.simulator.coverage.IgnitionRequest
import domain.model.simulator.coverage.SimulatorDefaults
import domain.model.simulator.coverage.SimulatorInput
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.shared.Me7StyleSimulatorAdapter

/**
 * Closed-loop simulator adapter for Bosch ME7.x (`LDRXN * KFTARX`, `KFMIOP <-> KFMIRL`,
 * `KFURL`/`KFPRG`/`KFPBRK`, `KFLDHBN`, and `MLHFM` MAF scaling).
 */
object Me7SimulatorAdapter : Me7StyleSimulatorAdapter(
    defaultProfileResourcePath = "/profiles/MBox.mxtprofile.json",
    defaultLogPlotterPreset = VehicleDynoProfile.B5_S4,
    applyKftarx = true,
    // LDRPID's sample time (me7-raw.txt:144467).
    boostControllerCycleMs = 50.0
), Me7TorqueMonitorSupport {
    override val throttleHoldsRequest: Boolean = true

    override fun unread(): Set<SimulatorInput> = emptySet()

    override val ignitionInputs: Set<SimulatorInput> = setOf(
        SimulatorInput.KFZW, SimulatorInput.KFZW2, SimulatorInput.KFZWWLNM, SimulatorInput.KFZWWLRL,
        SimulatorInput.FZWWLRLN, SimulatorInput.CAM_FACTOR
    )

    /**
     * ME7's path: KFZW, moved to KFZW2 by the cam factor on a two-position cam (%ZWGRU, me7-raw.txt:151343-151346), plus
     * the warm-up offset (%ZWWL, me7-raw.txt:151471-151557) of KFZWWLRL and the FZWWLRLN-weighted KFZWWLNM. KFZWOP and
     * KFZWOP2 are blended the same way.
     */
    override fun ignition(request: IgnitionRequest): IgnitionAngles {
        val calibration = request.calibration
        val rpm = request.rpm
        val load = request.loadPct
        val factor = request.camFactor?.coerceIn(0.0, 1.0) ?: 0.0

        fun blended(atRest: Double?, switched: Map3d?): Double? {
            atRest ?: return null
            val other = switched?.let { EcuCalibrationSnapshot.lookupByRpmAndSecondary(it, rpm, load) } ?: return atRest
            return atRest + factor * (other - atRest)
        }

        val base = blended(calibration.kfzwAt(rpm, load), calibration.kfzw2) ?: SimulatorDefaults.KFZW_DEG
        val byLoad = calibration.kfzwwlrl?.lookup(request.coolantC, load) ?: SimulatorDefaults.WARM_UP_DEG
        val byIntake = calibration.kfzwwlnm?.let { EcuCalibrationSnapshot.lookupByRpmAndSecondary(it, rpm, request.iatC) }
            ?: SimulatorDefaults.WARM_UP_DEG
        val weight = calibration.fzwwlrln?.let { EcuCalibrationSnapshot.lookupByRpmAndSecondary(it, rpm, load) }
            ?: SimulatorDefaults.FZWWLRLN
        val warmUp = byLoad + weight * byIntake
        return IgnitionAngles(base, warmUp, base + warmUp, blended(calibration.kfzwopAt(rpm, load), calibration.kfzwop2))
    }
}
