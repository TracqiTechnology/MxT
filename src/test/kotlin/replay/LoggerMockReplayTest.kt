package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import data.logger.MockLoggerProcess
import data.model.EcuPlatform
import ui.screens.logger.LoggerScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Logger screen against [MockLoggerProcess] and the offline "Open Log File" path, on a real
 * ME7-Logger v1.20 log of an 8D0907551M 0002 car (public, committed).
 *
 * Fixture: `example/me7/logs/me7/log_typical_20201016_211141.csv` (read as Latin-1).
 *   Line 22  `TimeStamp, dwkrz_1, … ` names row (80 columns)
 *   Line 23  `  sec.ms , °KW, …`      units row
 *   Line 24  `"TIME","EngineSpeed",…` alias row
 *   Lines 25-64 are the data rows: 64 - 24 = **40 samples**, `0.000` … `1.950` s.
 *
 * Last data row (line 64, 0-based column in brackets), copied from the file with
 * `sed -n 64p`:  `[0] 1.950  [27] nmot 760  [34] pus_w 816.719  [45] rl_w 31.8984  [53] tmot 75.75`
 * with units (line 23) rpm / mbar / (empty) / °C and aliases (line 24) EngineSpeed /
 * BaroPressure / EngineLoad / CoolantTemperature. The first data row (line 25) has
 * rl_w 31.5, so a screen that kept an early row shows a different number.
 *
 * The Live Data tab prints whole numbers as integers and everything else with `%.2f`:
 * 760 → "760", 816.719 → "816.72", 31.8984 → "31.90", 75.75 → "75.75".
 */
@OptIn(ExperimentalTestApi::class)
class LoggerMockReplayTest : ReplayTestBase() {

    private val logSource = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20201016_211141.csv")
    private val ecuSource = File(PROJECT_ROOT, "example/me7/ME7_06A906012AE.ecu")

    private val temps = mutableListOf<File>()

    private fun tempCopy(source: File, suffix: String): File {
        assertTrue(source.isFile, "Fixture missing: ${source.absolutePath}")
        return File.createTempFile("mxt-w12-", suffix).also { temps += it; source.copyTo(it, overwrite = true) }
    }

    @kotlin.test.AfterTest
    fun cleanTemps() { temps.forEach { it.delete() }; temps.clear() }

    private fun androidx.compose.ui.test.ComposeUiTest.assertLiveRow(name: String, alias: String, value: String, unit: String) {
        assertEquals(listOf(name, alias, value, unit), rowTexts(name), "Live Data row for $name")
    }

    private fun androidx.compose.ui.test.ComposeUiTest.assertLastRowOfTheLog() {
        assertLiveRow("nmot", "EngineSpeed", "760", "rpm")
        assertLiveRow("pus_w", "BaroPressure", "816.72", "mbar")
        assertLiveRow("rl_w", "EngineLoad", "31.90", "")
        assertLiveRow("tmot", "CoolantTemperature", "75.75", "°C")
    }

    @Test
    fun mockReplayOfARealLogEndsOnItsLastRow() {
        val log = tempCopy(logSource, ".csv")
        val ecu = tempCopy(ecuSource, ".ecu")
        runComposeUiTest {
            setContentWithChooser(FakeFileChooser()) {
                LoggerScreen(EcuPlatform.ME7, loggerManager = MockLoggerProcess(replayDelayMs = 5))
            }
            // The mock reads the ".cfg File" field as the CSV to replay.
            typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
            typeInto(".ecu File", ecu.absolutePath)
            typeInto(".cfg File", log.absolutePath)
            click("Connect")
            awaitText("CONNECTED — Ready to replay: ${log.name}")

            click("Start Logging")
            awaitText("CONNECTED — Replay complete. 40 samples.")

            click("Live Data")
            assertLastRowOfTheLog()
        }
    }

    @Test
    fun openLogFileShowsTheLastRowOfARealLog() {
        val log = tempCopy(logSource, ".csv")
        runComposeUiTest {
            setContentWithChooser(FakeFileChooser(openAnswers = listOf(log))) {
                LoggerScreen(EcuPlatform.ME7)
            }
            // "Open Log File" runs the production offline parser and jumps to Live Data.
            click("Open Log File")
            awaitText("Signal")
            assertLastRowOfTheLog()
        }
    }

    @Test
    fun missingLogFileShowsItsPath() {
        val ecu = tempCopy(ecuSource, ".ecu")
        val missing = File(ecu.parentFile, "mxt-w12-no-such-log.csv")
        assertTrue(!missing.exists(), "$missing must not exist")
        runComposeUiTest {
            setContentWithChooser(FakeFileChooser()) {
                LoggerScreen(EcuPlatform.ME7, loggerManager = MockLoggerProcess(replayDelayMs = 5))
            }
            typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
            typeInto(".ecu File", ecu.absolutePath)
            typeInto(".cfg File", missing.absolutePath)
            click("Connect")
            awaitText("ERROR — Log file not found: ${missing.absolutePath}")
        }
    }
}
