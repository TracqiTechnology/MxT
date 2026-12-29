package domain.model.simulator

import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.replay.ReplayReport
import domain.port.SimulationGateway
import domain.port.SimulationRunRequest

/**
 * A [SimulationGateway] that reads the intake cam angle under the column Setup → Log Headers names, as the WDKUGDN
 * calculation does.
 */
interface ConfiguredColumnsGateway : SimulationGateway {
    fun runComparison(request: SimulationRunRequest, camAngleColumn: String): BinComparisonResult

    fun heldOutAccuracy(request: SimulationRunRequest, camAngleColumn: String): HeldOutAccuracy?

    override fun replayReport(request: SimulationRunRequest, camAngleColumn: String): ReplayReport =
        ReplayReport(heldOutAccuracy(request, camAngleColumn))
}
