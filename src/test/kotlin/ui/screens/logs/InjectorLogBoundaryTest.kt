package ui.screens.logs

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logs.FuelChangeBoundary
import data.logs.ImportResult
import data.model.EcuPlatform
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CarLogLibraryRepository.ToolLogChoice
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import replay.RevisionLogsInteractions
import replay.RevisionLogsInteractions.keepOnly
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.screens.fueling.FuelingScreen
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class InjectorLogBoundaryTest {
    @Test
    fun `saved fueling changes individually exclude on-car logs from injector and MAF corrections`(@TempDir dir: File) {
        // MBox XDF Z addresses, including the unrelated KFMIOP torque request as a control.
        val edits = listOf(
            "FKKVS" to 0x1C08E,
            "TVUB" to 0x14EEE,
            "MLHFM" to 0x14254,
            "KFMIOP" to 0x12B24,
            "KFKHFM" to 0x10CA1,
        )
        for ((symbol, offset) in edits) {
            withChangedRevision(File(dir, symbol), offset) { fixture, carId, log ->
                val car = fixture.controller.openCar.value!!
                val stockLog = (fixture.logLibrary.import(car, 0, listOf(log)).single() as ImportResult.Imported).log
                awaitLogAnalysis(fixture)
                for (tool in listOf(LogTool.FKKVS, LogTool.MAF)) {
                    val selected = resolveToolLogs(car, tool, fixture.logLibrary)
                    if (symbol == "KFMIOP") {
                        assertEquals(listOf(stockLog.id), selected.logs.map { it.id }, tool.name)
                    } else {
                        assertTrue(selected.logs.isEmpty(), "${tool.name} reused the log after $symbol changed")
                        assertEquals(listOf("Rev. 0 · Fueling differs"), selected.leftOutBadges)
                        (listOf(tool.key) + tool.mirrorKeys)
                            .forEach { fixture.logLibrary.setChoice(carId, it, ToolLogChoice(0, setOf(stockLog.id))) }
                        assertEquals(listOf(stockLog.id), resolveToolLogs(car, tool, fixture.logLibrary).logs.map { it.id })
                    }
                }
            }
        }
    }

    @Test
    fun `FKKVS skips the first drive after a saved FKKVS TVUB or KFKHFM change`(@TempDir dir: File) {
        for ((symbol, offset) in listOf("FKKVS" to 0x1C08E, "TVUB" to 0x14EEE, "KFKHFM" to 0x10CA1)) {
            withChangedRevision(File(dir, symbol), offset) { fixture, _, log ->
                fixture.controller.markRevisionOnTheCar(1)
                val car = fixture.controller.openCar.value!!
                val firstDrive = (fixture.logLibrary.import(car, 1, listOf(log)).single() as ImportResult.Imported).log
                awaitLogAnalysis(fixture)
                assertEquals(setOf(1), fixture.logLibrary.analysisSnapshot(car).fuelChangeRevisions, symbol)
                assertEquals(setOf(firstDrive.id), fixture.logLibrary.analysisSnapshot(car).stillAdapting)
                val picked = resolveToolLogs(car, LogTool.FKKVS, fixture.logLibrary)
                assertTrue(picked.logs.isEmpty())
                assertTrue("1 still adapting" in picked.leftOutBadges)
            }
        }
    }

    @Test
    fun `Change Logs keeps a manual selection and offers FKKVS after the draft changes MLHFM`(@TempDir dir: File) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "stock.xdf"))
        val source = File(dir, "steady-idle.csv").apply {
            writeText(buildString {
                appendLine("TimeStamp,nmot,ti_b1,fr_w,fra_w,b_lr,lamsbg_w,tmot")
                appendLine("s,rpm,ms,-,-,-,-,C")
                repeat(10) { appendLine("$it,720,1.00,1.125,1.0,1,1.0,90") }
            })
        }
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.ME7, bin, xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val imported = fixture.logLibrary.import(opened.car, 0, listOf(source)).single() as ImportResult.Imported
            val (definition, current) = checkNotNull(fixture.findMap(CalibrationMapSlot.MLHFM))
            val updated = Map3d(emptyArray(), emptyArray(), current.zAxis).also { it.zAxis[0][0] += 3.0 }
            val commit = fixture.binWriter.commitCount.value
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, updated))
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isRereadPending }

            runDesktopComposeUiTest(width = 1440, height = 900) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { FuelingScreen() } } }
                onNodeWithTag("fueling-tab-fkkvs").performClick()
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithText("Fueling differs", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("fkkvs-summary").assertDoesNotExist()
                keepOnly(source.name)
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithText("1 modified FKKVS cell", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                with(RevisionLogsInteractions) {
                    assertEquals("1 log from Rev. 0", toolLogsLabel())
                }
                onNodeWithTag("tool-logs-label").performClick()
                onNodeWithTag("change-logs-check-${imported.log.id}", useUnmergedTree = true).assertIsOn()
            }
        }
    }

    @Test
    fun `MED17 fueling selection ignores names borrowed from the legacy injector pages`() {
        val port = fakeTableDef("KRKATE_PFI", "Port injection constant", "ms/%", rows = 1, cols = 1, zAddress = 0x38)
        val tvub = fakeTableDef("TVUB", "Dead time", "ms", rows = 1, cols = 1, zAddress = 0x40)
        val fkkvs = fakeTableDef("FKKVS", "Fuel supply linearization", "-", rows = 1, cols = 1, zAddress = 0x44)
        val value = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(1.0)))
        val primary = listOf(port to value)
        val withLegacyNames = primary + listOf(tvub to value, fkkvs to value)

        val med17 = FuelChangeBoundary.selectFuelDefinitions(EcuPlatform.MED17, withLegacyNames, emptyMap())
        assertEquals(FuelChangeBoundary.selectFuelDefinitions(EcuPlatform.MED17, primary, emptyMap()), med17)
        assertTrue(tvub !in med17)
        assertTrue(fkkvs !in med17)
    }

    private fun withChangedRevision(dir: File, offset: Int, use: (TestCarFixture, String, File) -> Unit) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "stock.xdf"))
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.ME7, bin, xdf)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val carId = opened.car.id
            fixture.controller.markRevisionOnTheCar(0)
            val tune = File(dir, "one-edited-cell.bin").apply {
                writeBytes(bin.readBytes().also { it[offset] = (it[offset].toInt() xor 1).toByte() })
            }
            fixture.store.importRevision(carId, tune, "One edited cell", null, onTheCar = false, parent = 0)
            fixture.controller.openRevision(1)
            val rev1 = fixture.store.revisionBin(carId, 1)
            fixture.awaitCalibrationState { it.mapSource?.canonicalFile == rev1.canonicalFile && !it.isReading }
            val log = File(dir, "short-drive.csv").apply {
                writeText(
                    "Log started at: 02.12.2026 09:00:00.000\n" +
                        "TimeStamp,nmot,ti_b1,fr_w,fra_w,wdkba\n" +
                        "s,rpm,ms,-,-,%\n" +
                        "0.0,2000,2.0,1.05,1.00,15\n" +
                        "25.0,2200,2.0,1.05,1.09,15\n"
                )
            }
            use(fixture, carId, log)
        }
    }

    private fun awaitLogAnalysis(fixture: TestCarFixture) = runBlocking {
        val car = fixture.controller.openCar.value!!
        withTimeout(15_000) {
            fixture.logLibrary.changes.first {
                fixture.logLibrary.analysisSnapshot(car).let { it.ready && !it.definitionsPending }
            }
        }
    }
}
