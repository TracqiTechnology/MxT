package data.adapter

import data.contract.LogHeaderConfig
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.model.simulator.plant.TestTurbo
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the simulator makes of a car's other revisions: real BIN, definition and CSV files, [TestTurbo] as the car. */
class SimulatorHistoryTest {

    private val car = TestTurbo()
    private val definitions = File(XDF).also { assertTrue(it.isFile, "missing $it") }.inputStream().use { XdfParser.parseToList(it) }.second

    private fun log(dir: File, revision: Int, vararg duties: Double): List<SimulationLogRef> = duties.map { duty ->
        SimulationLogRef("R$revision-$duty", "sha", revision, TestTurbo.me7Csv(File(dir, "R$revision-$duty.csv"), car.pull(duty).samples), kind = LogKind.ME7LOGGER_CSV)
    }

    private fun bin(dir: File, revision: Int) = File(dir, "R$revision.bin").let { SimulationBinChoice("rev-$revision", "R$revision", if (it.isFile) it else File(BIN).copyTo(it), hack5120 = false) }

    private fun request(
        dir: File, base: Int, logs: Map<Int, List<SimulationLogRef>>, effective: List<SimulationLogRef> = logs.getValue(base),
        history: Boolean = true, bins: Set<Int> = logs.keys
    ) = SimulationRunRequest(
        logHeaders = LogHeaderConfig.DEFAULT,
        platform = EcuPlatform.ME7, hack5120 = false, hasOpenCar = true, openCarProfileName = null, allProfiles = emptyList(),
        primaryDisplacementLiters = 2.7, primaryNumCylinders = 6, activeBinFile = null, activeTables = emptyList(), activeDefinitions = definitions,
        baseChoice = bin(dir, base), candidateChoice = bin(dir, base), baseRevisionNumber = base, effectiveLogs = effective, useCarHistory = history,
        sameEcuLogsByRevision = logs, baroOverrideMbar = null, iatOverrideC = null, injectorFlowRatio = 1.0, targetLoadOverridePct = null, gear = 3,
        ds1MapSwitchLabel = "Gasoline 0", revisionBins = bins.associateWith { bin(dir, it) }
    )

    private fun fittedOn(request: SimulationRunRequest): String? =
        PlantSimulationGateway().runComparison(request).plant.summary.notes.singleOrNull { it.startsWith("Turbo fitted on") }

    @Test
    fun `the turbo learns from the car's other revisions, the nearest first`(@TempDir dir: File) {
        val logs = mapOf(1 to log(dir, 1, 80.0), 2 to log(dir, 2, 15.0, 65.0), 3 to log(dir, 3, 40.0), 4 to log(dir, 4, 55.0))
        val taught = PlantSimulationGateway().runComparison(request(dir, 3, logs))
        assertEquals("Turbo fitted on this revision's logs and those of Rev. 2, Rev. 1, Rev. 4.", taught.plant.summary.notes.single { it.startsWith("Turbo fitted on") })
        val alone = PlantSimulationGateway().runComparison(request(dir, 3, logs, history = false))
        assertFalse(alone.plant.summary.notes.any { it.startsWith("Turbo fitted on") })
        val unseen = car.pull(85.0)
        assertTrue(TestTurbo.missOf(taught.plant.turbo.dynamics, unseen) < 50.0)
        assertTrue(TestTurbo.missOf(alone.plant.turbo.dynamics, unseen) > 100.0)
    }

    @Test
    fun `a revision whose logs stand in for the base's is no history of its own`(@TempDir dir: File) {
        val logs = mapOf(1 to log(dir, 1, 80.0), 2 to log(dir, 2, 15.0, 65.0))
        assertEquals("Turbo fitted on this revision's logs and those of Rev. 1.", fittedOn(request(dir, 3, logs, effective = logs.getValue(2))))
    }

    @Test
    fun `the simulator is checked on the base revision and the ones before it`(@TempDir dir: File) {
        val logs = mapOf(1 to log(dir, 1, 80.0), 2 to log(dir, 2, 15.0, 65.0), 3 to log(dir, 3, 40.0), 4 to log(dir, 4, 55.0))
        val gateway = PlantSimulationGateway()
        val accuracy = assertNotNull(gateway.heldOutAccuracy(request(dir, 3, logs)))
        assertEquals(listOf(2, 3), accuracy.revisions, "R1 has nothing before it and R4 comes later")
        assertEquals(3, accuracy.pulls)
        assertEquals(listOf(2), assertNotNull(gateway.heldOutAccuracy(request(dir, 2, logs))).revisions)
        assertEquals(listOf(3), assertNotNull(gateway.heldOutAccuracy(request(dir, 3, logs, bins = setOf(2, 3)))).revisions, "R1's BIN has another definition")

        assertNull(gateway.heldOutAccuracy(request(dir, 1, logs)), "one revision has nothing to be predicted from")
        assertNull(gateway.heldOutAccuracy(request(dir, 3, logs, history = false)), "logs picked by hand")
        assertNull(gateway.heldOutAccuracy(request(dir, 3, logs, bins = emptySet())))
    }

    /** R2's pull at 40 % is logged again at 85 %: 14 mbar per % is 630 mbar more. */
    @Test
    fun `a log that changes on disk is read again, by the run and by the check`(@TempDir dir: File) {
        val logs = mapOf(1 to log(dir, 1, 40.0), 2 to log(dir, 2, 40.0))
        val gateway = PlantSimulationGateway()
        val before = assertNotNull(gateway.heldOutAccuracy(request(dir, 2, logs)))
        val peak = gateway.runComparison(request(dir, 2, logs)).plant.summary.maxLoggedBoostMbar
        assertTrue(before.unchangedBoostErrorMbar < 10.0, "the same pull twice, read off at whole speeds: ${before.unchangedBoostErrorMbar}")

        val file = logs.getValue(2).single().file
        TestTurbo.me7Csv(file, car.pull(85.0).samples)
        assertTrue(file.setLastModified(file.lastModified() + 5000))
        assertTrue(assertNotNull(gateway.heldOutAccuracy(request(dir, 2, logs))).unchangedBoostErrorMbar > 200.0)
        assertTrue(gateway.runComparison(request(dir, 2, logs)).plant.summary.maxLoggedBoostMbar > peak + 300.0)
    }

    /** A change of the conditions asks again while the first check runs: the same check is not made twice. */
    @Test
    fun `the check is made once for the same logs and BINs, and again for another engine`(@TempDir dir: File) {
        val logs = mapOf(1 to log(dir, 1, 80.0), 2 to log(dir, 2, 15.0, 65.0), 3 to log(dir, 3, 40.0))
        val gateway = PlantSimulationGateway()
        val asked = request(dir, 3, logs)
        val answers = listOf(asked, asked.copy(iatOverrideC = 60.0), asked.copy(baroOverrideMbar = 900.0)).parallelStream().map { gateway.heldOutAccuracy(it) }.toList()
        assertNotNull(answers[0])
        assertTrue(answers.all { it === answers[0] })
        val other = assertNotNull(gateway.heldOutAccuracy(asked.copy(hasOpenCar = false, primaryDisplacementLiters = 4.2)))
        assertFalse(other === answers[0], "a 4.2 l engine is another check")
    }

    @Test
    fun `other conditions and another BIN mode change the run although the logs are read once`(@TempDir dir: File) {
        val logs = mapOf(1 to log(dir, 1, 40.0, 70.0))
        val gateway = PlantSimulationGateway()
        val run = gateway.runComparison(request(dir, 1, logs))
        assertEquals(run.baseResult.metrics, gateway.runComparison(request(dir, 1, logs)).baseResult.metrics)
        assertNotEquals(run.baseResult.metrics, gateway.runComparison(request(dir, 1, logs).copy(iatOverrideC = 60.0)).baseResult.metrics)

        // Without a barometer in the log only the mode tells that 900 hPa stored is 1800 hPa, over the 1013 hPa the reader then takes.
        val rows = car.pull(40.0).samples.map { it.copy(baroMbar = Double.NaN, actualMapMbar = 900.0, requestedMapMbar = 900.0) }
        val noBarometer = SimulationLogRef("n", "n", 1, TestTurbo.me7Csv(File(dir, "n.csv"), rows), kind = LogKind.ME7LOGGER_CSV)
        fun peak(hack: Boolean) = gateway.runComparison(request(dir, 1, logs, effective = listOf(noBarometer.copy(hack5120 = hack)))).plant.summary.maxLoggedBoostMbar
        assertEquals(-113.0, peak(false), 1.0)
        assertEquals(787.0, peak(true), 1.0)
    }

    /** The example drive of 30.12.2018 with its Zeitronix log filed under another revision. */
    @Test
    fun `a wideband log is found under whichever revision it was filed`(@TempDir dir: File) {
        val drive = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
        val zeitronix = File("example/me7/logs/ziet/zeitronix.csv")
        assertTrue(drive.isFile && zeitronix.isFile, "the example logs are missing")
        val logs = mapOf(
            0 to listOf(SimulationLogRef("z", "z", 0, zeitronix.copyTo(File(dir, "z.csv")), kind = LogKind.WIDEBAND_CSV)),
            1 to listOf(SimulationLogRef("d", "d", 1, drive.copyTo(File(dir, "d.csv")), kind = LogKind.ME7LOGGER_CSV))
        )
        fun measured(request: SimulationRunRequest) =
            PlantSimulationGateway().runComparison(request).plant.summary.notes.any { it.startsWith("Full-throttle lambda measured by a wideband on ") }
        assertTrue(measured(request(dir, 1, logs)))
        assertTrue(measured(request(dir, 1, logs, effective = logs.getValue(1) + logs.getValue(0).map { it.copy(kind = null) }, history = false)), "picked by hand")
        assertFalse(measured(request(dir, 1, logs, history = false)))
    }

    private companion object {
        const val BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    }
}
