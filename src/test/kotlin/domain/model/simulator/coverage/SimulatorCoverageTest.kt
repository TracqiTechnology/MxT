package domain.model.simulator.coverage

import data.model.EcuPlatform
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.Stock551m
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the simulated ECU read from the BIN, what it defaulted and what it leaves out. */
class SimulatorCoverageTest {

    private fun coverageOf(snapshot: EcuCalibrationSnapshot, logs: LoggedInputs = LoggedInputs()): SimulatorCoverage =
        (EcuModules.forPlatform(snapshot.platform).simulator as SimulatedEcu).coverage(snapshot, logs)

    private fun SimulatorCoverage.source(name: String): CoverageSource =
        assertNotNull(entries.firstOrNull { it.name == name }, "$name is not listed: ${entries.map { it.name }}").source

    @Test
    fun `a map the definition holds is listed with its name and address`() {
        // 8D0907551M-20190711.xdf: KFLDRQ2 is at 0x1D8EE.
        val source = coverageOf(Stock551m.snapshot).source("KFLDRQ2") as CoverageSource.FromBin
        assertEquals("KFLDRQ2", source.definitionName)
        assertEquals(0x1D8EEL, source.address)
    }

    @Test
    fun `a map missing from the definition is listed with the value used and marks its figures`() {
        // KFPBRKNW goes too: the catalog reads it where a definition has no KFPBRK, and the list would name it.
        val without = Stock551m.definitions.filterNot { it.tableName == "KFLDRQ2" || it.tableName.startsWith("KFPBRK") }
        val snapshot = EcuCalibrationSnapshot.fromBin(Stock551m.bin, without, EcuPlatform.ME7, label = "no Q2, no KFPBRK")
        val coverage = coverageOf(snapshot)

        assertEquals("0.6", (coverage.source("KFLDRQ2") as CoverageSource.Defaulted).value.substringBefore(' '))
        assertEquals("1.016", (coverage.source("KFPBRK") as CoverageSource.Defaulted).value.substringBefore(' '))
        assertTrue(SimulatedFigure.BOOST in coverage.defaultedFigures())
        assertTrue(SimulatedFigure.LOAD in coverage.defaultedFigures())
    }

    @Test
    fun `the 551M definition holds the altitude offset, threshold and ceiling but no I-term margins`() {
        val coverage = coverageOf(Stock551m.snapshot)
        for (name in listOf("UMDYLDR", "KFLDIOPU", "TVLDMX")) assertTrue(coverage.source(name) is CoverageSource.FromBin, name)
        for (name in listOf("LDDIMXN", "LDDIMNN")) assertTrue(coverage.source(name) is CoverageSource.Defaulted, name)
    }

    @Test
    fun `a comparison reports the coverage of both BINs`() {
        val without = Stock551m.definitions.filterNot { it.tableName == "KFLDRQ2" }
        val candidate = EcuCalibrationSnapshot.fromBin(Stock551m.bin, without, EcuPlatform.ME7, label = "no Q2")
        val result = ClosedLoopEngineSimulator.compareBins(Stock551m.plant, Stock551m.snapshot, candidate)

        assertTrue(result.baseCoverage.source("KFLDRQ2") is CoverageSource.FromBin)
        assertTrue(result.candidateCoverage.source("KFLDRQ2") is CoverageSource.Defaulted)
        assertEquals(result.baseCoverage.defaulted + 1, result.candidateCoverage.defaulted)
    }

    @Test
    fun `a map withheld on purpose is listed with its reason`() {
        val without = Stock551m.definitions.filterNot { it.tableName == "KFLDRQ2" }
        val snapshot = EcuCalibrationSnapshot.fromBin(Stock551m.bin, without, EcuPlatform.ME7, label = "withheld Q2")
        val entry = coverageOf(snapshot).withReasons(mapOf("kfldrq2" to "Two definitions disagree"))
            .source("KFLDRQ2") as CoverageSource.Defaulted
        assertEquals("Two definitions disagree", entry.reason)
    }

    @Test
    fun `every family lists each input of an empty BIN once and reads none of them`() {
        for (platform in EcuPlatform.entries) {
            val ecu = EcuModules.forPlatform(platform).simulator as SimulatedEcu
            val empty = EcuCalibrationSnapshot(label = "empty", platform = platform)
            val coverage = coverageOf(empty)

            // With no KFURL or KFZW2 there is no cam angle or cam factor to ask the logs for, and with no warm-up pair or
            // KFLDIBS no coolant temperature or battery voltage.
            val asked = ecu.inputs() - setOf(
                SimulatorInput.CAM_ANGLE, SimulatorInput.CAM_FACTOR,
                SimulatorInput.COOLANT_TEMPERATURE, SimulatorInput.BATTERY_VOLTAGE
            )
            assertEquals(asked.map { ecu.nameOf(it) }, coverage.entries.map { it.name }, "$platform")
            assertEquals(0, coverage.read, "$platform")
            assertEquals(coverage.entries.size, coverage.defaulted + coverage.notModelled, "$platform")
            for (entry in coverage.entries) {
                val source = entry.source
                if (source is CoverageSource.Defaulted) assertTrue(source.value.isNotBlank(), "$platform ${entry.name}")
            }
        }
    }
}
