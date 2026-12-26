package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import replay.LoggerInteractions.openLoggerConnection
import data.logger.MockLoggerProcess
import data.model.EcuPlatform
import ui.screens.logger.LoggerScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * Logger screen against [MockLoggerProcess] and the offline "Open Log File" path, on real
 * ME7-Logger v1.20 logs of 8D0907551M 0002 cars (public, committed, read as Latin-1).
 *
 * Every log has the same layout: line 22 `TimeStamp, dwkrz_1, …` names row, line 23 units row
 * (`  sec.ms , °KW, …`), line 24 aliases row (`"TIME","EngineSpeed",…`), data rows from line 25
 * to the last line. Per log (column indexes are 0-based positions in the names row; values are
 * the raw text of the last data row, copied with `sed -n <last line>p`):
 *
 *   log_typical_20201016_211141  80 cols, last line 64  → 64 − 24 = 40 samples, last time 1.950
 *       [27] nmot 760  [34] pus_w 816.719  [45] rl_w 31.8984  [53] tmot 75.75   (first row rl_w 31.4531)
 *   log_typical_20200829_210803  76 cols, last line 64  → 40 samples, last time 1.950
 *       [26] nmot 840  [31] pus_w 825.391  [42] rl_w 39.8438  [50] tmot 40.5    (first row rl_w 39.4219)
 *   log_typical_20190714_085416  70 cols, last line 84  → 60 samples, last time 2.950
 *       [26] nmot 760  [30] pus_w 830.313  [40] rl_w 40.7578  [48] tmot 85.5
 *   log_typical_20200906_111205  76 cols, last line 73  → 49 samples, last time 2.400
 *       [26] nmot 800  [31] pus_w 826.641  [42] rl_w 42.7969  [50] tmot 85.5
 *
 * Units (line 23) are rpm / mbar / (empty) / °C and aliases (line 24) EngineSpeed / BaroPressure /
 * EngineLoad / CoolantTemperature in every log.
 *
 * The Live Data tab prints whole numbers as integers and everything else with `%.2f`:
 * 760 → "760", 816.719 → "816.72", 31.8984 → "31.90", 75.75 → "75.75", 40.5 → "40.50".
 *
 * Export CSV writes whole numbers as integers and everything else with `%.3f`
 * (31.8984 → 31.898), a `; Samples: N` header line and the names/units/aliases rows ahead of the data.
 *
 * The quick scope runs the first log; the full scope (-PsweepScope=full) runs all four.
 */
@OptIn(ExperimentalTestApi::class)
class LoggerMockReplayTest : ReplayTestBase() {

    /** [raw] = last data row's text per signal (nmot, pus_w, rl_w, tmot); [shown] = Live Data text. */
    private class LogCase(val file: String, val samples: Int, val raw: List<String>, val shown: List<String>)

    private val allCases = listOf(
        LogCase("log_typical_20201016_211141.csv", 40, listOf("760", "816.719", "31.8984", "75.75"), listOf("760", "816.72", "31.90", "75.75")),
        LogCase("log_typical_20200829_210803.csv", 40, listOf("840", "825.391", "39.8438", "40.5"), listOf("840", "825.39", "39.84", "40.50")),
        LogCase("log_typical_20190714_085416.csv", 60, listOf("760", "830.313", "40.7578", "85.5"), listOf("760", "830.31", "40.76", "85.50")),
        LogCase("log_typical_20200906_111205.csv", 49, listOf("800", "826.641", "42.7969", "85.5"), listOf("800", "826.64", "42.80", "85.50")),
    )
    private val cases get() = if (BinSweepPairs.full) allCases else allCases.take(1)

    private val ecuSource = File(PROJECT_ROOT, "example/me7/ME7_06A906012AE.ecu")

    private val temps = mutableListOf<File>()

    private fun tempCopy(source: File, suffix: String): File {
        assertTrue(source.isFile, "Fixture missing: ${source.absolutePath}")
        return File.createTempFile("mxt-w12-", suffix).also { temps += it; source.copyTo(it, overwrite = true) }
    }

    /** True once [file] holds a names row, [samples] data rows, and a last row with every column. */
    private fun exportIsComplete(file: File, samples: Int): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val lines = runCatching { file.readText(Charsets.ISO_8859_1) }
            .getOrNull()?.takeIf { it.endsWith('\n') }?.lines() ?: return false
        val namesRow = lines.indexOfFirst { it.startsWith("TIME") || it.startsWith("TimeStamp") }
        if (namesRow < 0) return false
        val data = lines.drop(namesRow + 3).filter { it.isNotBlank() }
        return data.size == samples && data.last().split(",").size == lines[namesRow].split(",").size
    }

    private fun logOf(c: LogCase) = tempCopy(File(PROJECT_ROOT, "example/me7/logs/me7/${c.file}"), ".csv")

    @kotlin.test.AfterTest
    fun cleanTemps() { temps.forEach { it.deleteRecursively() }; temps.clear() }

    private val signals = listOf("nmot" to ("EngineSpeed" to "rpm"), "pus_w" to ("BaroPressure" to "mbar"),
        "rl_w" to ("EngineLoad" to ""), "tmot" to ("CoolantTemperature" to "°C"))

    private fun androidx.compose.ui.test.ComposeUiTest.assertLastRowOfTheLog(c: LogCase) {
        signals.forEachIndexed { i, (name, aliasUnit) ->
            // The Logger's tab strip scrolls too, so the list of signals is named by what only a list can do.
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText(name))
            waitForIdle()
            assertEquals(listOf(name, aliasUnit.first, c.shown[i], aliasUnit.second), rowTexts(name), "Live Data row for $name of ${c.file}")
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.replay(log: File, ecu: File, c: LogCase) {
        // The mock reads the ".cfg File" field as the CSV to replay.
        openLoggerConnection()
        typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
        typeInto(".ecu File", ecu.absolutePath)
        typeInto(".cfg File", log.absolutePath)
        click("Connect")
        awaitText("CONNECTED — Ready to replay: ${log.name}")
        click("Start logging")
        awaitText("CONNECTED — Replay complete. ${c.samples} samples.")
    }

    @Test
    fun mockReplayOfARealLogEndsOnItsLastRow() {
        val ecu = tempCopy(ecuSource, ".ecu")
        for (c in cases) {
            val log = logOf(c)
            runReplayUiTest {
                setContentWithChooser(FakeFileChooser()) {
                    LoggerScreen(EcuPlatform.ME7, loggerManager = MockLoggerProcess(replayDelayMs = 5))
                }
                replay(log, ecu, c)
                click("Live Data")
                assertLastRowOfTheLog(c)
            }
        }
    }

    @Test
    fun openLogFileShowsTheLastRowOfARealLog() {
        for (c in cases) {
            val log = logOf(c)
            runReplayUiTest {
                setContentWithChooser(FakeFileChooser(openAnswers = listOf(log))) {
                    LoggerScreen(EcuPlatform.ME7)
                }
                // "Open Log File" runs the production offline parser and jumps to Live Data.
                openLoggerConnection()
                click("Open Log File")
                awaitText("Signal")
                assertLastRowOfTheLog(c)
            }
        }
    }

    /**
     * Replay, export the session, reopen the export in a fresh screen. On disk: `; Samples: N`, a names
     * row naming the four signals, and a last data row equal to the log's last row (whole numbers as
     * integers, the rest to 3 decimals, so 31.8984 is 31.898 within 0.0005).
     */
    @Test
    fun exportedCsvHoldsTheLastRowAndReopensInAFreshScreen() {
        val ecu = tempCopy(ecuSource, ".ecu")
        for (c in cases) {
            val log = logOf(c)
            val outDir = File.createTempFile("mxt-w12-", "").also { it.delete(); it.mkdirs(); temps += it }
            val exported = File(outDir, "mxt_log_${c.file}")
            val chooser = FakeFileChooser(saveAnswers = listOf(exported))
            runReplayUiTest {
                setContentWithChooser(chooser) {
                    LoggerScreen(EcuPlatform.ME7, loggerManager = MockLoggerProcess(replayDelayMs = 5))
                }
                replay(log, ecu, c)
                click("Export CSV")
                // The export writes the file in place on a background thread: wait for it to be complete,
                // not merely non-empty, or a slow disk (seen on Windows) hands us a half-written last row.
                waitUntil(timeoutMillis = 15_000) { exportIsComplete(exported, c.samples) }
            }
            val lines = exported.readLines(Charsets.ISO_8859_1)
            assertTrue("; Samples: ${c.samples}" in lines, "Samples header of ${exported.name}: ${lines.take(5)}")
            val namesRow = lines.indexOfFirst { it.startsWith("TIME") || it.startsWith("TimeStamp") }
            assertTrue(namesRow >= 0, "No names row in the export: ${lines.take(8)}")
            val names = lines[namesRow].split(",").map { it.trim() }
            val last = lines.last { it.isNotBlank() }.split(",").map { it.trim() }
            assertEquals(names.size, last.size, "columns of the last exported row")
            signals.forEachIndexed { i, (name, _) ->
                assertEquals(c.raw[i].toDouble(), last[names.indexOf(name)].toDouble(), 0.0005, "$name in the exported last row of ${c.file}")
            }
            assertEquals(c.samples, lines.drop(namesRow + 3).count { it.isNotBlank() }, "data rows in ${exported.name}")

            // The exported file opens in the app like any ME7-Logger log.
            runReplayUiTest {
                setContentWithChooser(FakeFileChooser(openAnswers = listOf(exported))) { LoggerScreen(EcuPlatform.ME7) }
                openLoggerConnection()
                click("Open Log File")
                awaitText("Signal")
                assertLastRowOfTheLog(c)
            }
        }
    }

    @Test
    fun missingLogFileShowsItsPath() {
        val ecu = tempCopy(ecuSource, ".ecu")
        val missing = File(ecu.parentFile, "mxt-w12-no-such-log.csv")
        assertTrue(!missing.exists(), "$missing must not exist")
        runReplayUiTest {
            setContentWithChooser(FakeFileChooser()) {
                LoggerScreen(EcuPlatform.ME7, loggerManager = MockLoggerProcess(replayDelayMs = 5))
            }
            openLoggerConnection()
            typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
            typeInto(".ecu File", ecu.absolutePath)
            typeInto(".cfg File", missing.absolutePath)
            click("Connect")
            awaitText("ERROR — Log file not found: ${missing.absolutePath}")
        }
    }
}
