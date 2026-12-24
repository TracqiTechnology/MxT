package ecu.me7

import domain.model.logplotter.VehicleDynoProfile
import ecu.shared.Me7StyleSimulatorAdapter

/**
 * Closed-loop simulator adapter for Bosch ME7.x (`LDRXN * KFTARX`, `KFMIOP <-> KFMIRL`,
 * `KFURL`/`KFPRG`/`KFPBRK`, `KFLDHBN`, and `MLHFM` MAF scaling).
 */
object Me7SimulatorAdapter : Me7StyleSimulatorAdapter(
    defaultProfileResourcePath = "/profiles/MBox.mxtprofile.json",
    defaultLogPlotterPreset = VehicleDynoProfile.B5_S4,
    applyKftarx = true
) {
    override val throttleHoldsRequest: Boolean = true
}
