package data.adapter

import data.contract.LogHeaderConfig
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.plant.TestTurbo
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A run takes the car's own weight and gearbox from the request's dyno setup, and the platform's preset without one. */
class SimulatorDynoProfileTest {

    private val definitions = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it) }.second
    private val preset = VehicleDynoProfile.defaultFor(EcuPlatform.ME7)

    private fun request(dir: File, gear: Int, profile: VehicleDynoProfile? = null): SimulationRunRequest {
        val car = TestTurbo()
        val logs = listOf(40.0, 60.0).map { duty ->
            SimulationLogRef("$duty", "sha", 1, TestTurbo.me7Csv(File(dir, "$duty.csv"), car.pull(duty).samples), kind = LogKind.ME7LOGGER_CSV)
        }
        val bin = File(dir, "stock.bin").let { if (it.isFile) it else File("example/me7/bin/8D0907551M-0002.bin").copyTo(it) }
        val choice = SimulationBinChoice("rev-1", "R1", bin, hack5120 = false)
        return SimulationRunRequest(
            logHeaders = LogHeaderConfig.DEFAULT,
            platform = EcuPlatform.ME7, hack5120 = false, hasOpenCar = true, openCarProfileName = null, allProfiles = emptyList(),
            primaryDisplacementLiters = 2.7, primaryNumCylinders = 6, activeBinFile = null, activeTables = emptyList(), activeDefinitions = definitions,
            baseChoice = choice, candidateChoice = choice, baseRevisionNumber = 1, effectiveLogs = logs, useCarHistory = false,
            sameEcuLogsByRevision = mapOf(1 to logs), baroOverrideMbar = null, iatOverrideC = null, injectorFlowRatio = 1.0,
            targetLoadOverridePct = null, gear = gear, ds1MapSwitchLabel = "Gasoline 0", dynoProfile = profile
        )
    }

    private fun run(request: SimulationRunRequest) = PlantSimulationGateway().runComparison(request).baseResult

    /** The same speeds in a heavier car took more torque to pass in the logged time. */
    @Test
    fun `a heavier car's logs read as more torque`(@TempDir dir: File) {
        val light = run(request(dir, 3, preset)).metrics.peakTorqueNm
        val heavy = run(request(dir, 3, preset.copy(curbWeightKg = preset.curbWeightKg + 500.0))).metrics.peakTorqueNm
        assertTrue(heavy > light * 1.15, "$light Nm, 500 kg heavier $heavy Nm")
    }

    /** A fourth gear with third's ratio passes the speeds in third's time; a taller one takes longer, a shorter one less. */
    @Test
    fun `a pull in another gear runs on the car's own ratios`(@TempDir dir: File) {
        val third = preset.gearRatios.getValue(3)
        fun time(gear: Int, fourth: Double) = run(request(dir, gear, preset.copy(gearRatios = preset.gearRatios + (4 to fourth)))).metrics.pullTimeSec

        assertEquals(time(3, third), time(4, third), 1e-9)
        assertTrue(time(4, third * 0.9) > time(3, third) * 1.1, "${time(4, third * 0.9)} against ${time(3, third)}")
        assertTrue(time(4, third * 1.25) < time(3, third) * 0.8, "${time(4, third * 1.25)} against ${time(3, third)}")
    }

    /** Without a setup the calibration gear is read against the preset, as before. */
    @Test
    fun `no dyno setup is the platform's preset in the gear the logs ran`(@TempDir dir: File) {
        val without = run(request(dir, 3))
        val withPreset = run(request(dir, 3, preset))
        assertEquals(withPreset.steps, without.steps)
    }
}
