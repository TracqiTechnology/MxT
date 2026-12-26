package ui.screens.closedloop

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.parser.me7log.LogLoadProgress
import di.CarScopeOwner
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.LogSessionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.module
import support.TestCarFixture
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ClosedLoopLayoutAndStatesTest {

    private fun mlhfmPair(): Pair<data.parser.xdf.TableDefinition, Map3d> {
        val voltages = Array(4) { i -> 0.5 + i * 0.5 }
        val z = Array(4) { i -> arrayOf(10.0 + i * 20.0) }
        return di.fakeTableDef("MLHFM", "MAF curve", "kg/h", rows = 4, cols = 1) to Map3d(emptyArray(), voltages, z)
    }

    @Test
    fun `missing logs disables write button without band reason while fit controls stay visible`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val mlhfm = mlhfmPair()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfm) }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = false) { ClosedLoopScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("cl-tab-0").assertExists()
                onNodeWithTag("cl-tab-1").assertIsNotEnabled()
                onNodeWithTag("cl-tab-2").assertIsEnabled()
                onNodeWithTag("write-target-reason").assertDoesNotExist()
                onNodeWithTag("cl-poly-degree").assertExists()
                onNodeWithTag("cl-fit-monotone").assertExists()
                onNodeWithTag("cl-fit-mlhfm").assertIsNotEnabled()
                onNode(hasText("Write MLHFM to Rev. 1") and hasClickAction()).assertIsNotEnabled()
                onNodeWithTag("tool-logs-label").assertTextEquals("No logs yet")
            }
        }
    }

    @Test
    fun `issue 370 - configure filter and change logs do not move when background load progress clears`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val mlhfm = mlhfmPair()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfm) }
        val delegateLogs = FakeLogSessionRepository()
        val progressFlow = MutableStateFlow<LogLoadProgress?>(null)
        val logsRepo = object : LogSessionRepository by delegateLogs {
            override val closedLoopProgress: StateFlow<LogLoadProgress?> = progressFlow.asStateFlow()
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
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            val logFile = File(dir, "pull.csv").apply {
                writeText("ECU identified with following data:\nVW/Audi part number: 8D0907551M\nTimeStamp,nmot,wdkba\ns,rpm,%\n0.0,2000,50.0\n")
            }
            replay.CarLogs.open(listOf(logFile), fixture = fixture)

            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { ClosedLoopScreen() }
                    }
                }
                waitForIdle()
                val progressMatcher = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
                runOnIdle {
                    progressFlow.value = LogLoadProgress(1, 4)
                }
                waitForIdle()
                onNode(progressMatcher).assertExists()
                val filterDuring = onNodeWithTag("cl-configure-filter").fetchSemanticsNode().boundsInRoot
                val changeDuring = onNodeWithTag("tool-logs-change").fetchSemanticsNode().boundsInRoot

                runOnIdle {
                    progressFlow.value = null
                }
                waitForIdle()
                onNode(progressMatcher).assertDoesNotExist()
                waitForIdle()
                val filterAfter = onNodeWithTag("cl-configure-filter").fetchSemanticsNode().boundsInRoot
                val changeAfter = onNodeWithTag("tool-logs-change").fetchSemanticsNode().boundsInRoot

                assertEquals(filterDuring.left, filterAfter.left, 0f, "cl-configure-filter left shifted")
                assertEquals(filterDuring.top, filterAfter.top, 0f, "cl-configure-filter top shifted")
                assertEquals(filterDuring.right, filterAfter.right, 0f, "cl-configure-filter right shifted")
                assertEquals(filterDuring.bottom, filterAfter.bottom, 0f, "cl-configure-filter bottom shifted")
                assertEquals(changeDuring.left, changeAfter.left, 0f, "tool-logs-change left shifted")
                assertEquals(changeDuring.top, changeAfter.top, 0f, "tool-logs-change top shifted")
                assertEquals(changeDuring.right, changeAfter.right, 0f, "tool-logs-change right shifted")
                assertEquals(changeDuring.bottom, changeAfter.bottom, 0f, "tool-logs-change bottom shifted")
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
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            // A recorded ME7Logger log, and another drive of the car logged without fr_w.
            val good = File("example/me7/logs/me7/log_typical_20200825_141742.csv")
            val lines = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
                .readLines(Charsets.ISO_8859_1).toMutableList()
            val header = lines.indexOfFirst { it.startsWith("TimeStamp") }
            lines[header] = lines[header].split(",").joinToString(",") { if (it.trim() == "fr_w") "fr_w_x" else it }
            val bad = File(dir, "no_fr_w.csv").apply { writeText(lines.joinToString("\n"), Charsets.ISO_8859_1) }
            replay.CarLogs.open(listOf(good, bad), fixture = fixture)

            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { ClosedLoopScreen() }
                    }
                }
                // The usable log gives a correction, which is what enables the Correction view.
                waitUntil(timeoutMillis = 30_000) {
                    onAllNodes(hasTestTag("cl-tab-1") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("Skipped no_fr_w.csv: lacks fr_w.", substring = true).assertExists()
                // The other log is read: this is a note beside a result, not the refusal of the whole load.
                onNodeWithTag("cl-log-problem").assertDoesNotExist()
            }
        }
    }

    @Test
    fun `the MLHFM tables stand beside the chart and their rows show without scrolling`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val mlhfm = mlhfmPair()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfm) }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            replay.CarLogs.open(listOf(File("example/me7/logs/me7/log_typical_20200825_141742.csv")), fixture = fixture)

            for (width in listOf(1100, 1280)) {
                runDesktopComposeUiTest(width = width, height = 800) {
                    setContent {
                        fixture.ProvideKoin { MxTTheme(darkTheme = false) { InAppWindow { ClosedLoopScreen() } } }
                    }
                    waitUntil(timeoutMillis = 30_000) {
                        onAllNodes(hasTestTag("mlhfm-calculated-cell-0-0")).fetchSemanticsNodes().isNotEmpty()
                    }
                    assertMlhfmSideBySide(width, bandTag = "cl-write-band")
                    assertEditAndReset()
                }
            }
        }
    }

    @Test
    fun `MED9 hides write band and disables Correction and Logs views`(@TempDir dir: File) {
        val bin = File(dir, "med9.bin").apply { writeBytes(ByteArray(256)) }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.MED9, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { ClosedLoopScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("cl-platform-unavailable").assertExists()
                onNodeWithTag("cl-write-band").assertDoesNotExist()
                onNodeWithTag("cl-tab-1").assertIsNotEnabled()
                onNodeWithTag("cl-tab-2").assertIsNotEnabled()
            }
        }
    }
}
