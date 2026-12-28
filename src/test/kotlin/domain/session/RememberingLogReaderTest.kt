package domain.session

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import di.FakeLogSessionRepository
import domain.port.FuelTrimLogOutcome
import domain.port.LogSessionRepository
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import ecu.registry.EcuModules
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** Every write starts a scan of all pages; the logs it reads are parsed again only when they would parse differently. */
class RememberingLogReaderTest {

    @TempDir
    lateinit var folder: File

    private val med17 = EcuModules.forPlatform(EcuPlatform.MED17)
    private val parses = mutableListOf<String>()
    private var headers = "time"
    private var fuelTrim: FuelTrimLogOutcome = FuelTrimLogOutcome.Failed("locked")

    private val parser = object : LogSessionRepository by FakeLogSessionRepository() {
        override suspend fun parseLdrpidLogs(
            ecuModule: EcuModule, files: List<File>, label: String, emptyMessage: String?,
            kfldimxXSlope: Double?, carIs5120: Boolean, onProgress: (Int, Int) -> Unit,
        ): EcuLogAdapter.ParsedLdrpidLogs {
            parses += "ldrpid ${files.map { it.name }} $kfldimxXSlope $carIs5120"
            return EcuLogAdapter.ParsedLdrpidLogs(mapOf(Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(3000.0)))
        }

        override suspend fun parseOptimizerLogs(
            ecuModule: EcuModule, files: List<File>, label: String, minThrottleAngle: Double,
        ): EcuLogAdapter.ParsedOptimizerLogs {
            parses += "optimizer"
            return EcuLogAdapter.ParsedOptimizerLogs(emptyMap(), fatalError = "no pull".takeIf { minThrottleAngle > 90.0 })
        }

        override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome = fuelTrim.also { parses += "fuel trim" }
    }
    private val reader = RememberingLogReader(parser) { headers }

    private fun log(name: String, text: String = "1") = File(folder, name).apply { writeText(text) }

    private suspend fun boost(files: List<File>, slope: Double? = 10.0, in5120: Boolean = false) =
        reader.parseLdrpidLogs(med17, files, "Boost Control", null, slope, in5120)

    @Test
    fun `the same logs are parsed once for every page and scan`() = runTest {
        val logs = listOf(log("pull 1.csv"), log("pull 2.csv"))
        val first = boost(logs)
        assertSame(first, boost(logs.toList()))
        reader.parseOptimizerLogs(med17, logs, "Signal Chain", 80.0)
        assertSame(first, boost(logs))
        reader.parseOptimizerLogs(med17, logs, "Signal Chain", 80.0)
        assertEquals(listOf("ldrpid [pull 1.csv, pull 2.csv] 10.0 false", "optimizer"), parses)
    }

    @Test
    fun `a changed log, selection, column name, axis slope or pressure scale is parsed again`() = runTest {
        val one = log("pull 1.csv")
        val two = log("pull 2.csv")
        val results = mutableListOf(boost(listOf(one)))
        results += boost(listOf(one, two))
        two.writeText("changed")
        results += boost(listOf(one, two))
        headers = "Time stamp"
        results += boost(listOf(one, two))
        results += boost(listOf(one, two), slope = 1.0)
        results += boost(listOf(one, two), slope = 1.0, in5120 = true)
        assertEquals(6, parses.size, "$parses")
        results.zipWithNext { before, after -> assertNotSame(before, after) }
    }

    @Test
    fun `a parse that failed is tried again`() = runTest {
        val logs = listOf(log("pull 1.csv"))
        repeat(2) { reader.parseOptimizerLogs(med17, logs, "Signal Chain", 95.0) }
        reader.loadFuelTrimFiles(logs)
        fuelTrim = FuelTrimLogOutcome.Loaded(emptyMap(), loadedCount = 1, skipped = emptyList())
        repeat(3) { assertSame(fuelTrim, reader.loadFuelTrimFiles(logs)) }
        assertEquals(listOf("optimizer", "optimizer", "fuel trim", "fuel trim"), parses)
    }
}
