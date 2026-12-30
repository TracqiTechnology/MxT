package domain.session

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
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
import kotlin.test.assertTrue

/** Every write starts a scan of all pages; the logs it reads are parsed again only when they would parse differently. */
class RememberingLogReaderTest {

    @TempDir
    lateinit var folder: File

    private val med17 = EcuModules.forPlatform(EcuPlatform.MED17)
    private val parses = mutableListOf<String>()
    private val workspace = FakeProjectWorkspaceRepository()

    private val parser = object : LogSessionRepository by FakeLogSessionRepository() {
        override suspend fun parseLdrpidLogs(
            ecuModule: EcuModule, files: List<File>, label: String, emptyMessage: String?,
            kfldimxXSlope: Double?, carIs5120: Boolean, onProgress: (Int, Int) -> Unit, minThrottleAngle: Double,
        ): EcuLogAdapter.ParsedLdrpidLogs {
            parses += "ldrpid ${files.map { it.name }} $kfldimxXSlope $carIs5120"
            return EcuLogAdapter.ParsedLdrpidLogs(mapOf(Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(3000.0)))
        }

        override suspend fun parseOptimizerLogs(
            ecuModule: EcuModule, files: List<File>, label: String, minThrottleAngle: Double,
        ): EcuLogAdapter.ParsedOptimizerLogs {
            parses += "optimizer"
            return EcuLogAdapter.ParsedOptimizerLogs(emptyMap())
        }

        override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome {
            parses += "fuel trim"
            return FuelTrimLogOutcome.Loaded(emptyMap(), files.count(File::exists), emptyList())
        }

        override suspend fun summarizeKfmiopEnvelope(
            ecuModule: EcuModule, files: List<File>, normalizedKfmiop: Map3d?,
        ): Kfmiop.LoggedEnvelopeSummary {
            parses += "envelope of ${files.single().name}"
            return Kfmiop.LoggedEnvelopeSummary(1, 190.0, 185.0, 2_400.0, 7_000.0, null, null, null, null, false, false)
        }
    }
    private val reader = RememberingLogReader(parser, workspace)

    private fun log(name: String, text: String = "1") = File(folder, name).apply { writeText(text) }

    private suspend fun boost(files: List<File>, slope: Double? = 10.0, in5120: Boolean = false) =
        reader.parseLdrpidLogs(med17, files, "Boost Control", null, slope, in5120)

    @Test
    fun `the same logs are parsed once for every page and scan`() = runTest {
        val logs = listOf(log("pull 1.csv"), log("pull 2.csv"))
        val first = boost(logs)
        assertSame(first, boost(logs.toList()))
        reader.parseOptimizerLogs(med17, logs, "Boost Control", 80.0)
        assertSame(first, boost(logs))
        reader.parseOptimizerLogs(med17, logs, "Boost Control", 80.0)
        assertEquals(listOf("ldrpid [pull 1.csv, pull 2.csv] 10.0 false", "optimizer"), parses)
    }

    @Test
    fun `a changed log, selection, column name, axis slope, pressure scale or platform is parsed again`() = runTest {
        val one = log("pull 1.csv")
        val two = log("pull 2.csv")
        val results = mutableListOf(boost(listOf(one)))
        results += boost(listOf(one, two))
        two.writeText("changed")
        results += boost(listOf(one, two))
        assertTrue(two.setLastModified(two.lastModified() + 60_000), "same length, saved a minute later")
        results += boost(listOf(one, two))
        workspace.updateState { it.copy(logHeaders = it.logHeaders + (Me7LogFileContract.Header.RPM_COLUMN_HEADER to "rpm")) }
        results += boost(listOf(one, two))
        workspace.updateState {
            it.copy(med17LogHeaders = it.med17LogHeaders + (Med17LogFileContract.Header.RPM_COLUMN_HEADER to "rpm"))
        }
        results += boost(listOf(one, two))
        workspace.updateState { it.copy(openCarHack5120 = !it.openCarHack5120) }
        results += boost(listOf(one, two))
        results += boost(listOf(one, two), slope = 1.0)
        results += boost(listOf(one, two), slope = 1.0, in5120 = true)
        results += reader.parseLdrpidLogs(
            EcuModules.forPlatform(EcuPlatform.ME7), listOf(one, two), "Boost Control", null, 1.0, true,
        )
        assertEquals(results.size, parses.size, "$parses")
        results.zipWithNext { before, after -> assertNotSame(before, after) }
    }

    @Test
    fun `a parse without a file that could not be opened is not kept`() = runTest {
        val logs = listOf(log("pull 1.csv"), File(folder, "locked.csv"))
        repeat(2) { assertEquals(1, (reader.loadFuelTrimFiles(logs) as FuelTrimLogOutcome.Loaded).loadedCount) }
        assertEquals(listOf("fuel trim", "fuel trim"), parses)
    }

    @Test
    fun `many logs that Range asks for one by one stay kept beside the parses`() = runTest {
        val logs = List(30) { log("pull $it.csv") }
        repeat(2) {
            boost(logs)
            logs.forEach { reader.summarizeKfmiopEnvelope(med17, listOf(it), null) }
        }
        assertEquals(1 + logs.size, parses.size, "$parses")
    }
}
