package ui.screens.openloop

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import domain.model.openloopfueling.align.OpenLoopMe7Log

import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import data.model.EcuPlatform
import di.CarScopeOwner
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.LogSessionRepository
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.port.OpenLoopLogsOutcome
import domain.port.WidebandLogsOutcome
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.module
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.screens.closedloop.InAppWindow
import ui.screens.closedloop.assertMlhfmSideBySide
import ui.screens.closedloop.assertWhole
import ui.screens.maf.MafScreen
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
/** The MAF page as open loop reaches it: its states and layout. */
class OpenLoopLayoutAndStatesTest {

    private val WIDEBAND_COLUMNS = listOf(
        AfrLogFileContract.TIMESTAMP, AfrLogFileContract.RPM_HEADER, AfrLogFileContract.TPS_HEADER,
        AfrLogFileContract.AFR_HEADER, AfrLogFileContract.BOOST_HEADER,
    ).associateWith { emptyList<Double>() }

    private fun mlhfmPair(): Pair<data.parser.xdf.TableDefinition, Map3d> {
        val voltages = Array(4) { i -> 0.5 + i * 0.5 }
        val z = Array(4) { i -> arrayOf(10.0 + i * 20.0) }
        return di.fakeTableDef("MLHFM", "MAF curve", "kg/h", rows = 4, cols = 1) to Map3d(emptyArray(), voltages, z)
    }

    @Test
    fun `the MLHFM view surfaces missing-column warnings once there is a wideband log to measure against`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val mlhfm = mlhfmPair()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfm) }
        val logsRepo = FakeLogSessionRepository().apply {
            nextOpenLoopOutcome = OpenLoopLogsOutcome(
                logs = emptyList(),
                problems = listOf("bad.csv lacks lamsbg_w. Column names are set in Setup → Log Headers."),
            )
            nextWidebandOutcome = WidebandLogsOutcome(listOf(OpenLoopWidebandLog("afr", "second.csv", WIDEBAND_COLUMNS)))
        }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(
                module {
                    single<CalibrationRepository> { cal }
                    scope<CarScopeOwner> {
                        scoped<LogSessionRepository> { logsRepo }
                    }
                }
            ),
        ).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            // A draft's correction starts from its parent revision's curve.
            cal.revisionBins[opened.car.id to 0] = bin
            cal.binTables[bin] = listOf(mlhfm)
            val badLog = File(dir, "bad.csv").apply {
                writeText(
                    "ECU identified with following data:\n" +
                        "VW/Audi part number: 8D0907551M\n" +
                        "TimeStamp,nmot,wdkba\n" +
                        "s,rpm,%\n" +
                        "0.0,2000,50.0\n"
                )
            }
            val wideband = File("example/me7/logs/ziet/zeitronix.csv").copyTo(File(dir, "second.csv"))
            replay.CarLogs.open(listOf(badLog, wideband), fixture = fixture)

            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { MafScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("maf-tab-0").assertExists()
                onNodeWithTag("maf-tab-1").assertIsEnabled()
                onNodeWithTag("maf-tab-2").assertIsEnabled()
                onNodeWithTag("ol-log-problem").assertExists()
                onNodeWithText("bad.csv lacks lamsbg_w", substring = true).assertExists()
                // While the logs are still being read the band says so; then it has no reason left to give.
                waitUntil(timeoutMillis = 30_000) {
                    onAllNodes(hasTestTag("write-target-reason")).fetchSemanticsNodes().isEmpty()
                }
                onNodeWithTag("maf-fit-mlhfm").assertIsNotEnabled()
                onNode(hasText("Write MLHFM to Rev. 1") and hasClickAction()).assertDoesNotExist()
            }
        }
    }

    @Test
    fun `an ME7 log with its own wideband brings up what open loop could not read`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val mlhfm = mlhfmPair()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfm) }
        val ownWideband = OpenLoopMe7Log(
            "first", "first.csv",
            Me7LogFileContract.Header.entries.associateWith { emptyList<Double>() } +
                (Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to listOf(0.85)),
        )
        val logsRepo = FakeLogSessionRepository().apply {
            nextOpenLoopOutcome = OpenLoopLogsOutcome(listOf(ownWideband), listOf("bad.csv lacks lamsbg_w."))
        }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(
                module {
                    single<CalibrationRepository> { cal }
                    scope<CarScopeOwner> { scoped<LogSessionRepository> { logsRepo } }
                }
            ),
        ).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            cal.revisionBins[opened.car.id to 0] = bin
            cal.binTables[bin] = listOf(mlhfm)
            val first = File("example/me7/logs/me7/log_typical_20181230_101420.csv").copyTo(File(dir, "first.csv"))
            replay.CarLogs.open(listOf(first), fixture = fixture)

            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = true) { MafScreen() } } }
                waitUntil(timeoutMillis = 30_000) {
                    onAllNodes(hasText("bad.csv lacks lamsbg_w", substring = true)).fetchSemanticsNodes().isNotEmpty()
                }
            }
        }
    }

    @Test
    fun `a skipped log is named with what it lacks beside the one that loaded (issue 307)`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val mlhfm = mlhfmPair()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfm) }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            // A draft's correction starts from its parent revision's curve.
            cal.revisionBins[opened.car.id to 0] = bin
            cal.binTables[bin] = listOf(mlhfm)
            val good = File("example/me7/logs/me7/log_typical_20200825_141742.csv")
            val lines = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
                .readLines(Charsets.ISO_8859_1).toMutableList()
            val header = lines.indexOfFirst { it.startsWith("TimeStamp") }
            lines[header] = lines[header].split(",").joinToString(",") { if (it.trim() == "nmot") "nmot_x" else it }
            val bad = File(dir, "no_nmot.csv").apply { writeText(lines.joinToString("\n"), Charsets.ISO_8859_1) }
            // Open loop says what it could not use once there is a wideband export to measure against.
            val wideband = File("example/me7/logs/ziet/zeitronix.csv").copyTo(File(dir, "second.csv"))
            replay.CarLogs.open(listOf(good, bad, wideband), fixture = fixture)

            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { MafScreen() }
                    }
                }
                onNodeWithTag("maf-tab-2").performClick()
                // The usable log has its line of pulls, so it was read.
                waitUntil(timeoutMillis = 30_000) {
                    onAllNodes(hasText("log_typical_20200825_141742.csv: ", substring = true)).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("No usable log data in no_nmot.csv: it lacks nmot.", substring = true).assertExists()
            }
        }
    }

    private fun withLoadedLogs(dir: File, block: (TestCarFixture) -> Unit) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val mlhfm = mlhfmPair()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfm) }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            // A draft's correction starts from its parent revision's curve.
            cal.revisionBins[opened.car.id to 0] = bin
            cal.binTables[bin] = listOf(mlhfm)
            // Neutral names: the file name must not be what tells the two bars apart.
            val first = File("example/me7/logs/me7/log_typical_20181230_101420.csv").copyTo(File(dir, "first.csv"))
            val second = File("example/me7/logs/ziet/zeitronix.csv").copyTo(File(dir, "second.csv"))
            replay.CarLogs.open(listOf(first, second), fixture = fixture)
            block(fixture)
        }
    }

    @Test
    fun `the MLHFM tables stand beside the chart and their rows show without scrolling`(@TempDir dir: File) {
        withLoadedLogs(dir) { fixture ->
            for (width in listOf(1100, 1280)) {
                runDesktopComposeUiTest(width = width, height = 800) {
                    setContent {
                        fixture.ProvideKoin { MxTTheme(darkTheme = false) { InAppWindow { MafScreen() } } }
                    }
                    waitUntil(timeoutMillis = 30_000) {
                        onAllNodes(hasTestTag("mlhfm-calculated-cell-0-0")).fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithTag("ol-log-problem").assertDoesNotExist()
                    onNodeWithTag("ol-afr-log-problem").assertDoesNotExist()
                    assertMlhfmSideBySide(width, bandTag = "maf-write-band")
                }
            }
        }
    }

    @Test
    fun `each loaded log bar says whether it holds ME7 or Zeitronix logs`(@TempDir dir: File) {
        withLoadedLogs(dir) { fixture ->
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = true) { InAppWindow { MafScreen() } } } }
                waitForIdle()
                for ((name, countTag) in listOf("ME7" to "tool-logs-label", "Zeitronix" to "tool-logs-afr-label")) {
                    onNodeWithText(name).assertWhole(name)
                    val label = onNodeWithText(name).fetchSemanticsNode().boundsInRoot
                    val count = onNodeWithTag(countTag).fetchSemanticsNode().boundsInRoot
                    assertTrue(
                        label.right <= count.left && label.center.y in count.top..count.bottom,
                        "$name is not beside its own bar: label $label, bar $count",
                    )
                    onNodeWithTag(countTag).assertTextEquals("1 log from Rev. 0")
                }
            }
        }
    }
}
