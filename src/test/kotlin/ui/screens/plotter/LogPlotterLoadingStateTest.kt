package ui.screens.plotter

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import di.FakeLogPlotterRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.fakeMxTModule
import domain.model.logplotter.LogTable
import domain.model.logplotter.PullFilterConfig
import domain.model.logplotter.UniversalLogLoader
import domain.port.DispatcherProvider
import domain.port.LogPlotterRepository
import domain.session.CarSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runSkikoComposeUiTest
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.theme.MxTTheme
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@OptIn(ExperimentalTestApi::class)
class LogPlotterLoadingStateTest {

    private val me7WotCsv = File("example/me7/logs/me7/log_typical_20180722_131032.csv")

    private class GatedDispatcherProvider(
        override val io: CoroutineDispatcher,
        override val default: CoroutineDispatcher = Dispatchers.Unconfined,
        override val main: CoroutineDispatcher = Dispatchers.Unconfined,
    ) : DispatcherProvider

    private fun testCar(id: String = "car-s4"): Car = Car(
        id = id,
        customerId = "cust-1",
        name = "2000 Audi S4",
        family = EcuPlatform.ME7,
        createdAt = "2026-01-01T00:00:00Z",
    )

    private fun storedLog(carId: String, revision: Int, file: File): StoredLog = StoredLog(
        carId = carId,
        revision = revision,
        file = file,
        origin = LogOrigin.IMPORTED,
        originalName = file.name,
        addedAt = "2026-01-01T00:00:00Z",
        sha256 = "sha-${revision}-${file.name}",
        facts = LogFacts(kind = LogKind.ME7LOGGER_CSV),
    )

    private fun loadRealWotTable(file: File, id: String, revision: Int?): LogTable {
        assertTrue(me7WotCsv.isFile, "Expected bundled ME7 WOT fixture at ${me7WotCsv.path}")
        return UniversalLogLoader.load(me7WotCsv, id = id, label = file.name, revision = revision)
    }

    private fun buildCruiseOnlyTable(dir: File, name: String, id: String, revision: Int?): Pair<File, LogTable> {
        val csv = File(dir, name).apply {
            writeText(
                buildString {
                    appendLine("TIME,nmot,wdkba,pvdks_w,vfil_w")
                    for (i in 0 until 40) {
                        val t = i * 0.1
                        val rpm = 2200.0 + i * 5.0
                        appendLine("%.2f,%.1f,18.0,980.0,65.0".format(java.util.Locale.ROOT, t, rpm))
                    }
                }
            )
        }
        return csv to UniversalLogLoader.load(csv, id = id, label = name, revision = revision)
    }

    private val hasIndeterminateProgress = SemanticsMatcher("indeterminate progress indicator") { node ->
        node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate
    }

    private val hasPoliteLiveRegion = SemanticsMatcher("polite live region") { node ->
        node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
    }

    private fun loadingSpinnerMatcher(tag: String): SemanticsMatcher =
        hasTestTag(tag) and hasPoliteLiveRegion and hasAnyDescendant(hasIndeterminateProgress)

    private fun fixedFileChooser(filesToOpen: List<File> = emptyList()): FileChooser = object : FileChooser {
        override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = filesToOpen.firstOrNull()
        override fun openMultiple(title: String, filter: ((name: String) -> Boolean)?): List<File> = filesToOpen
        override fun save(title: String, suggestedName: String?): File? = null
    }

    @Test
    fun `shows indeterminate spinner instead of No WOT pulls while initial revision logs load`(@TempDir dir: File) {
        val car = testCar()
        val logFile = File(dir, "r0_pull.csv").apply { writeText("stub") }
        val plotterRepo = FakeLogPlotterRepository().apply {
            cars += car
            carLogs[car.id] = mutableMapOf(0 to listOf(storedLog(car.id, 0, logFile)))
            tablesByPath[logFile.absolutePath] = loadRealWotTable(logFile, "R0/${logFile.name}", revision = 0)
        }
        val ioDispatcher = StandardTestDispatcher()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
        )
        try {
            runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(
                        LocalMxTKoin provides koinApp.koin,
                        LocalFileChooser provides fixedFileChooser(),
                    ) {
                        MxTTheme(darkTheme = true) {
                            LogPlotterScreen(car)
                        }
                    }
                }
                mainClock.advanceTimeByFrame()

                // While IO is suspended: indeterminate spinners MUST show; no duplicate summary banner; no empty text
                onNode(loadingSpinnerMatcher("plotter-rev-loading-0")).assertIsDisplayed()
                onNode(loadingSpinnerMatcher("plotter-chart-loading")).assertIsDisplayed()
                assertTrue(
                    onAllNodesWithTag("plotter-summary-loading").fetchSemanticsNodes().isEmpty(),
                    "Must not render duplicate summary loading banner when chart itself is empty and showing spinner"
                )
                assertTrue(
                    onAllNodesWithText("1 log · loading…", substring = true).fetchSemanticsNodes().isNotEmpty(),
                    "Revision group header must show loading state instead of '0 pulls'"
                )
                assertTrue(
                    onAllNodesWithText("Loading logs and detecting WOT pulls…").fetchSemanticsNodes().isNotEmpty(),
                    "Chart loading overlay must show the active loading message"
                )
                assertTrue(
                    onAllNodesWithText("No WOT pulls", substring = true).fetchSemanticsNodes().isEmpty(),
                    "Must not show 'No WOT pulls' while revision logs are still loading"
                )
                assertTrue(
                    onAllNodesWithText("0 pulls", substring = true).fetchSemanticsNodes().isEmpty(),
                    "Must not show '0 pulls' in revision header while revision logs are still loading"
                )
                assertTrue(
                    onAllNodesWithText("Nothing plotted", substring = true).fetchSemanticsNodes().isEmpty(),
                    "Must not show 'Nothing plotted' empty chart message while logs are still loading"
                )

                // Release IO and pump Compose frames -> spinners vanish and real WOT pull appears
                ioDispatcher.scheduler.advanceUntilIdle()
                mainClock.advanceTimeByFrame()
                mainClock.advanceTimeByFrame()

                assertTrue(onAllNodesWithTag("plotter-rev-loading-0").fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithTag("plotter-chart-loading").fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithText("No WOT pulls", substring = true).fetchSemanticsNodes().isEmpty())
                onNodeWithTag("plotter-pull-R0/r0_pull.csv#P1").assertIsDisplayed()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `clicking an unloaded revision shows its spinner and summary banner without disturbing already loaded revisions`(@TempDir dir: File) {
        val car = testCar()
        val f2 = File(dir, "r2_pull.csv").apply { writeText("stub") }
        val f1 = File(dir, "r1_pull.csv").apply { writeText("stub") }
        val f0 = File(dir, "r0_pull.csv").apply { writeText("stub") }
        val plotterRepo = FakeLogPlotterRepository().apply {
            cars += car
            carLogs[car.id] = mutableMapOf(
                2 to listOf(storedLog(car.id, 2, f2)),
                1 to listOf(storedLog(car.id, 1, f1)),
                0 to listOf(storedLog(car.id, 0, f0)),
            )
            tablesByPath[f2.absolutePath] = loadRealWotTable(f2, "R2/${f2.name}", revision = 2)
            tablesByPath[f1.absolutePath] = loadRealWotTable(f1, "R1/${f1.name}", revision = 1)
            tablesByPath[f0.absolutePath] = loadRealWotTable(f0, "R0/${f0.name}", revision = 0)
        }
        val ioDispatcher = StandardTestDispatcher()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
        )
        try {
            runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(
                        LocalMxTKoin provides koinApp.koin,
                        LocalFileChooser provides fixedFileChooser(),
                    ) {
                        MxTTheme(darkTheme = true) {
                            LogPlotterScreen(car)
                        }
                    }
                }
                // Let initial R2 & R1 load finish
                mainClock.advanceTimeByFrame()
                ioDispatcher.scheduler.advanceUntilIdle()
                mainClock.advanceTimeByFrame()
                mainClock.advanceTimeByFrame()

                // Click collapsed, unloaded R0 to load its logs while IO is paused
                onNodeWithTag("plotter-rev-group-0").performClick()
                mainClock.advanceTimeByFrame()

                onNode(loadingSpinnerMatcher("plotter-rev-loading-0")).assertIsDisplayed()
                onNode(loadingSpinnerMatcher("plotter-summary-loading")).assertIsDisplayed()
                assertTrue(
                    onAllNodesWithText("No WOT pulls", substring = true).fetchSemanticsNodes().isEmpty(),
                    "R0 must show indeterminate spinner instead of 'No WOT pulls' while loading"
                )
                assertTrue(
                    onAllNodesWithTag("plotter-rev-loading-2").fetchSemanticsNodes().isEmpty(),
                    "Already-loaded R2 must not flash a loading spinner when loading R0"
                )
                assertTrue(
                    onAllNodesWithTag("plotter-chart-loading").fetchSemanticsNodes().isEmpty(),
                    "Already-plotted chart must not be hidden behind empty-chart spinner"
                )

                // Release IO -> R0 spinner and summary banner clear and R0's pull is displayed
                ioDispatcher.scheduler.advanceUntilIdle()
                mainClock.advanceTimeByFrame()
                mainClock.advanceTimeByFrame()

                assertTrue(onAllNodesWithTag("plotter-rev-loading-0").fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithTag("plotter-summary-loading").fetchSemanticsNodes().isEmpty())
                onNodeWithTag("plotter-pull-R0/r0_pull.csv#P1").assertIsDisplayed()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `cruise-only revision shows spinner while loading then transitions to No WOT pulls detected and empty chart`(@TempDir dir: File) {
        val car = testCar()
        val (cruiseFile, cruiseTable) = buildCruiseOnlyTable(dir, "cruise_only.csv", "R0/cruise_only.csv", revision = 0)
        val plotterRepo = FakeLogPlotterRepository().apply {
            cars += car
            carLogs[car.id] = mutableMapOf(0 to listOf(storedLog(car.id, 0, cruiseFile)))
            tablesByPath[cruiseFile.absolutePath] = cruiseTable
        }
        val ioDispatcher = StandardTestDispatcher()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
        )
        try {
            runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(
                        LocalMxTKoin provides koinApp.koin,
                        LocalFileChooser provides fixedFileChooser(),
                    ) {
                        MxTTheme(darkTheme = true) {
                            LogPlotterScreen(car)
                        }
                    }
                }
                mainClock.advanceTimeByFrame()

                onNode(loadingSpinnerMatcher("plotter-rev-loading-0")).assertIsDisplayed()
                onNode(loadingSpinnerMatcher("plotter-chart-loading")).assertIsDisplayed()
                assertTrue(onAllNodesWithText("No WOT pulls detected in Rev. 0.").fetchSemanticsNodes().isEmpty())

                ioDispatcher.scheduler.advanceUntilIdle()
                mainClock.advanceTimeByFrame()
                mainClock.advanceTimeByFrame()

                assertTrue(onAllNodesWithTag("plotter-rev-loading-0").fetchSemanticsNodes().isEmpty())
                assertTrue(onAllNodesWithTag("plotter-chart-loading").fetchSemanticsNodes().isEmpty())
                assertTrue(
                    onAllNodesWithText("No WOT pulls detected in Rev. 0.").fetchSemanticsNodes().isNotEmpty(),
                    "After cruise-only log finishes loading, 'No WOT pulls detected in Rev. 0.' must appear"
                )
                assertTrue(
                    onAllNodesWithText("Nothing plotted. Check a pull on the left.").fetchSemanticsNodes().isNotEmpty(),
                    "After cruise-only log finishes loading, empty chart message must replace loading spinner"
                )
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `adding external CSVs shows indeterminate spinner while loading then displays pulls or No WOT pulls`(@TempDir dir: File) {
        val car = testCar()
        val extFile = File(dir, "ext_pull.csv").apply { writeText("stub") }
        val (cruiseExt, cruiseExtTable) = buildCruiseOnlyTable(dir, "ext_cruise.csv", "ext:cruise", revision = null)
        val plotterRepo = FakeLogPlotterRepository().apply {
            cars += car
            tablesByPath[extFile.absolutePath] = loadRealWotTable(extFile, "ext:${extFile.absolutePath}", revision = null)
            tablesByPath[cruiseExt.absolutePath] = cruiseExtTable
        }

        // Case A: External WOT pull CSV
        run {
            val ioDispatcher = StandardTestDispatcher()
            val koinApp = MxTKoin.createApplication(
                listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
            )
            try {
                runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                    mainClock.autoAdvance = false
                    setContent {
                        CompositionLocalProvider(
                            LocalMxTKoin provides koinApp.koin,
                            LocalFileChooser provides fixedFileChooser(listOf(extFile)),
                        ) {
                            MxTTheme(darkTheme = true) {
                                LogPlotterScreen(car)
                            }
                        }
                    }
                    mainClock.advanceTimeByFrame()

                    // No car logs -> must NOT show a spurious loading spinner
                    assertTrue(onAllNodesWithTag("plotter-chart-loading").fetchSemanticsNodes().isEmpty())

                    onNodeWithTag("plotter-add-csv").performClick()
                    mainClock.advanceTimeByFrame()

                    onNode(loadingSpinnerMatcher("plotter-rev-loading-external")).assertIsDisplayed()
                    assertTrue(onAllNodesWithText("1 log · loading…", substring = true).fetchSemanticsNodes().isNotEmpty())
                    assertTrue(onAllNodesWithText("0 pulls", substring = true).fetchSemanticsNodes().isEmpty())

                    ioDispatcher.scheduler.advanceUntilIdle()
                    mainClock.advanceTimeByFrame()
                    mainClock.advanceTimeByFrame()

                    assertTrue(onAllNodesWithTag("plotter-rev-loading-external").fetchSemanticsNodes().isEmpty())
                    onNodeWithTag("plotter-pull-ext:${extFile.absolutePath}#P1").assertIsDisplayed()
                }
            } finally {
                koinApp.close()
            }
        }

        // Case B: External cruise-only CSV -> transitions to "No WOT pulls detected in External."
        run {
            val ioDispatcher = StandardTestDispatcher()
            val koinApp = MxTKoin.createApplication(
                listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
            )
            try {
                runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                    mainClock.autoAdvance = false
                    setContent {
                        CompositionLocalProvider(
                            LocalMxTKoin provides koinApp.koin,
                            LocalFileChooser provides fixedFileChooser(listOf(cruiseExt)),
                        ) {
                            MxTTheme(darkTheme = true) {
                                LogPlotterScreen(car)
                            }
                        }
                    }
                    mainClock.advanceTimeByFrame()
                    onNodeWithTag("plotter-add-csv").performClick()
                    mainClock.advanceTimeByFrame()

                    onNode(loadingSpinnerMatcher("plotter-rev-loading-external")).assertIsDisplayed()
                    assertTrue(onAllNodesWithText("No WOT pulls detected in External.").fetchSemanticsNodes().isEmpty())

                    ioDispatcher.scheduler.advanceUntilIdle()
                    mainClock.advanceTimeByFrame()
                    mainClock.advanceTimeByFrame()

                    assertTrue(onAllNodesWithTag("plotter-rev-loading-external").fetchSemanticsNodes().isEmpty())
                    assertTrue(onAllNodesWithText("No WOT pulls detected in External.").fetchSemanticsNodes().isNotEmpty())
                }
            } finally {
                koinApp.close()
            }
        }
    }

    @Test
    fun `aggregate sets shows spinner only for assigned sets, suppresses empty plate, isolates modes, and works in light and dark themes`(@TempDir dir: File) {
        for (darkTheme in listOf(true, false)) {
            val car = testCar("car-sets-$darkTheme")
            val logFile = File(dir, "set_r0_$darkTheme.csv").apply { writeText("stub") }
            val plotterRepo = FakeLogPlotterRepository().apply {
                cars += car
                carLogs[car.id] = mutableMapOf(0 to listOf(storedLog(car.id, 0, logFile)))
                tablesByPath[logFile.absolutePath] = loadRealWotTable(logFile, "R0/${logFile.name}", revision = 0)
            }
            val ioDispatcher = StandardTestDispatcher()
            val koinApp = MxTKoin.createApplication(
                listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
            )
            try {
                runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                    mainClock.autoAdvance = false
                    setContent {
                        CompositionLocalProvider(
                            LocalMxTKoin provides koinApp.koin,
                            LocalFileChooser provides fixedFileChooser(),
                        ) {
                            MxTTheme(darkTheme = darkTheme) {
                                LogPlotterScreen(car)
                            }
                        }
                    }
                    mainClock.advanceTimeByFrame()
                    ioDispatcher.scheduler.advanceUntilIdle()
                    mainClock.advanceTimeByFrame()

                    // Switch to Aggregate Sets while cohort IO is paused (Set A has R0, Set B is unassigned)
                    onNodeWithTag("plotter-mode-AGGREGATE_SETS").performClick()
                    mainClock.advanceTimeByFrame()

                    onNode(loadingSpinnerMatcher("plotter-cohort-loading-0")).assertIsDisplayed()
                    assertTrue(
                        onAllNodesWithTag("plotter-cohort-loading-1").fetchSemanticsNodes().isEmpty(),
                        "Unassigned Set B must NOT show a loading spinner (darkTheme=$darkTheme)"
                    )
                    assertTrue(
                        onAllNodesWithText("No logs assigned yet").fetchSemanticsNodes().isNotEmpty(),
                        "Unassigned Set B must still show 'No logs assigned yet'"
                    )
                    onNode(loadingSpinnerMatcher("plotter-chart-loading")).assertIsDisplayed()
                    assertTrue(
                        onAllNodesWithTag("plotter-summary-loading").fetchSemanticsNodes().isEmpty(),
                        "Initial empty Aggregate Sets chart must not duplicate loading spinner in summary plate"
                    )
                    assertTrue(
                        onAllNodesWithText("Assign revisions, folders of CSV logs", substring = true).fetchSemanticsNodes().isEmpty(),
                        "Must suppress 'Assign revisions...' empty plate while cohorts are loading"
                    )

                    // Mode isolation: switching back to Pulls while cohort load is still in flight must NOT leak cohort spinner
                    onNodeWithTag("plotter-mode-WOT_PULLS").performClick()
                    mainClock.advanceTimeByFrame()
                    assertTrue(
                        onAllNodesWithTag("plotter-summary-loading").fetchSemanticsNodes().isEmpty(),
                        "In-flight cohort load must not show summary loading banner on Pulls mode"
                    )
                    assertTrue(
                        onAllNodesWithTag("plotter-chart-loading").fetchSemanticsNodes().isEmpty(),
                        "In-flight cohort load must not show chart loading spinner on Pulls mode"
                    )

                    // Switch back to Aggregate Sets and complete cohort IO
                    onNodeWithTag("plotter-mode-AGGREGATE_SETS").performClick()
                    mainClock.advanceTimeByFrame()
                    onNode(loadingSpinnerMatcher("plotter-cohort-loading-0")).assertIsDisplayed()

                    ioDispatcher.scheduler.advanceUntilIdle()
                    mainClock.advanceTimeByFrame()
                    mainClock.advanceTimeByFrame()

                    assertTrue(onAllNodesWithTag("plotter-cohort-loading-0").fetchSemanticsNodes().isEmpty())
                    assertTrue(onAllNodesWithTag("plotter-chart-loading").fetchSemanticsNodes().isEmpty())
                    assertTrue(
                        onAllNodesWithText("pulls used", substring = true).fetchSemanticsNodes().isNotEmpty(),
                        "Expected aggregated cohort pull count after cohort IO finishes (darkTheme=$darkTheme)"
                    )
                }
            } finally {
                koinApp.close()
            }
        }

        // Assigned cohort whose source yields no parseable logs -> shows "No WOT pulls detected", not "No logs assigned yet"
        run {
            val car = testCar("car-sets-empty-source")
            val missingFile = File(dir, "missing_r0.csv").apply { writeText("stub") }
            val plotterRepo = FakeLogPlotterRepository().apply {
                cars += car
                carLogs[car.id] = mutableMapOf(0 to listOf(storedLog(car.id, 0, missingFile)))
                // Deliberately omit tablesByPath -> loadLogTable returns null (0 loaded logs/pulls)
            }
            val ioDispatcher = StandardTestDispatcher()
            val koinApp = MxTKoin.createApplication(
                listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
            )
            try {
                runSkikoComposeUiTest(size = Size(1440f, 900f)) {
                    mainClock.autoAdvance = false
                    setContent {
                        CompositionLocalProvider(
                            LocalMxTKoin provides koinApp.koin,
                            LocalFileChooser provides fixedFileChooser(),
                        ) {
                            MxTTheme(darkTheme = true) {
                                LogPlotterScreen(car)
                            }
                        }
                    }
                    mainClock.advanceTimeByFrame()
                    ioDispatcher.scheduler.advanceUntilIdle()
                    mainClock.advanceTimeByFrame()

                    onNodeWithTag("plotter-mode-AGGREGATE_SETS").performClick()
                    mainClock.advanceTimeByFrame()
                    onNode(loadingSpinnerMatcher("plotter-cohort-loading-0")).assertIsDisplayed()

                    ioDispatcher.scheduler.advanceUntilIdle()
                    mainClock.advanceTimeByFrame()
                    mainClock.advanceTimeByFrame()

                    assertTrue(onAllNodesWithTag("plotter-cohort-loading-0").fetchSemanticsNodes().isEmpty())
                    assertTrue(
                        onAllNodesWithText("No WOT pulls detected").fetchSemanticsNodes().isNotEmpty(),
                        "Assigned cohort with 0 loaded pulls must show 'No WOT pulls detected'"
                    )
                }
            } finally {
                koinApp.close()
            }
        }
    }

    @Test
    fun `LogPlotterViewModel never publishes an unloaded selection or stale derived state with loading false`(@TempDir dir: File) {
        val car = testCar()
        val f2 = File(dir, "r2.csv").apply { writeText("stub") }
        val f1 = File(dir, "r1.csv").apply { writeText("stub") }
        val f0 = File(dir, "r0.csv").apply { writeText("stub") }
        val ext = File(dir, "ext.csv").apply { writeText("stub") }
        val plotterRepo = FakeLogPlotterRepository().apply {
            cars += car
            carLogs[car.id] = mutableMapOf(
                2 to listOf(storedLog(car.id, 2, f2)),
                1 to listOf(storedLog(car.id, 1, f1)),
                0 to listOf(storedLog(car.id, 0, f0)),
            )
            tablesByPath[f2.absolutePath] = loadRealWotTable(f2, "R2/${f2.name}", revision = 2)
            tablesByPath[f1.absolutePath] = loadRealWotTable(f1, "R1/${f1.name}", revision = 1)
            tablesByPath[f0.absolutePath] = loadRealWotTable(f0, "R0/${f0.name}", revision = 0)
            tablesByPath[ext.absolutePath] = loadRealWotTable(ext, "ext:${ext.absolutePath}", revision = null)
        }
        val ioDispatcher = StandardTestDispatcher()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
        )
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val scope = koinApp.koin.createScope<di.CarScopeOwner>("plotter-loading-atomicity")
        try {
            val session = scope.get<CarSession> { parametersOf(CarContext.forCar(car)) }
            val vm = LogPlotterViewModel(session)
            val snapshots = mutableListOf<LogPlotterUiState>()
            collectorScope.launch(start = CoroutineStart.UNDISPATCHED) {
                vm.uiState.collect { snapshots += it }
            }

            // 1. Initial bindCar -> IO completes
            vm.bindCar(car)
            assertTrue(vm.uiState.value.isLoadingLogs, "bindCar with default logs must immediately be loading")
            ioDispatcher.scheduler.advanceUntilIdle()
            assertFalse(vm.uiState.value.isLoadingLogs)
            assertEquals(setOf("R2/r2.csv", "R1/r1.csv"), vm.uiState.value.allDetectedPulls.map { it.logId }.toSet())

            // 2. Load unloaded revision R0 -> IO completes
            vm.loadRevisionLogs(0)
            assertTrue(vm.uiState.value.isLoadingLogs, "loadRevisionLogs must immediately be loading")
            ioDispatcher.scheduler.advanceUntilIdle()
            assertFalse(vm.uiState.value.isLoadingLogs)
            assertEquals(setOf("R2/r2.csv", "R1/r1.csv", "R0/r0.csv"), vm.uiState.value.allDetectedPulls.map { it.logId }.toSet())

            // 3. Add external CSV -> IO completes
            vm.addExternalCsvFiles(listOf(ext))
            assertTrue(vm.uiState.value.isLoadingLogs, "addExternalCsvFiles must immediately be loading")
            ioDispatcher.scheduler.advanceUntilIdle()
            assertFalse(vm.uiState.value.isLoadingLogs)

            // 4. Switch to Aggregate Sets -> IO completes
            vm.selectPlotMode(PlotMode.AGGREGATE_SETS)
            assertTrue(vm.uiState.value.isLoadingCohorts, "Switching to Aggregate Sets must immediately be loading")
            ioDispatcher.scheduler.advanceUntilIdle()
            assertFalse(vm.uiState.value.isLoadingCohorts)
            assertTrue(vm.uiState.value.nonEmptyCohortResults.isNotEmpty())

            // 5. Clear all logs -> must clear synchronously without flashing isLoadingLogs = true
            val beforeClearCount = snapshots.size
            vm.clearAllLogs()
            val afterClearSnapshots = snapshots.drop(beforeClearCount)
            assertTrue(
                afterClearSnapshots.none { it.isLoadingLogs },
                "clearAllLogs must not trigger a spurious isLoadingLogs = true flash"
            )
            assertEquals(emptySet<String>(), vm.uiState.value.selectedLogIds)
            assertEquals(emptyList<LogTable>(), vm.uiState.value.loadedTables)

            // Invariant check across EVERY emitted snapshot:
            snapshots.forEachIndexed { idx, s ->
                val hasUnloadedSelected = s.selectedLogIds.any { it !in s.tablesById }
                if (hasUnloadedSelected) {
                    assertTrue(
                        s.isLoadingLogs,
                        "Snapshot #$idx exposed selectedLogIds=${s.selectedLogIds} without tablesById=${s.tablesById.keys} while isLoadingLogs=false"
                    )
                }
                if (s.loadedTables.isNotEmpty() && !s.isLoadingLogs) {
                    assertEquals(
                        s.tablesById.keys,
                        s.allDetectedPulls.map { it.logId }.toSet(),
                        "Snapshot #$idx flipped isLoadingLogs=false before computing allDetectedPulls for every loaded table"
                    )
                }
                val hasCohortSources = s.cohorts.any {
                    it.revisions.isNotEmpty() || it.otherCarIds.isNotEmpty() || it.folders.isNotEmpty() || it.files.isNotEmpty()
                }
                if (s.plotMode == PlotMode.AGGREGATE_SETS && hasCohortSources && s.allCohortTables.isEmpty()) {
                    assertTrue(
                        s.isLoadingCohorts,
                        "Snapshot #$idx entered AGGREGATE_SETS with cohort sources while isLoadingCohorts=false"
                    )
                }
                if (s.allCohortTables.isNotEmpty() && !s.isLoadingCohorts) {
                    assertTrue(
                        s.nonEmptyCohortResults.isNotEmpty(),
                        "Snapshot #$idx flipped isLoadingCohorts=false before computing cohortResults"
                    )
                }
            }
            vm.close()
        } finally {
            collectorScope.cancel()
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `ViewModel handles in-flight cancellations, empty cohorts, addCohort ID stability, IO errors, and concurrent refreshes without stuck spinners`(@TempDir dir: File) {
        val carA = testCar("car-a")
        val carB = testCar("car-b")
        val f0 = File(dir, "r0.csv").apply { writeText("stub") }
        val f1 = File(dir, "r1.csv").apply { writeText("stub") }
        val wotTable = loadRealWotTable(f0, "R0/${f0.name}", revision = 0)

        // 1. In-flight clearAllLogs, empty-cohort fast path, car switch cancellation, and addCohort ID stability
        run {
            val plotterRepo = FakeLogPlotterRepository().apply {
                cars += listOf(carA, carB)
                carLogs[carA.id] = mutableMapOf(0 to listOf(storedLog(carA.id, 0, f0)))
                tablesByPath[f0.absolutePath] = wotTable
            }
            val ioDispatcher = StandardTestDispatcher()
            val koinApp = MxTKoin.createApplication(
                listOf(fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher), plotter = plotterRepo))
            )
            val scope = koinApp.koin.createScope<di.CarScopeOwner>("plotter-cancel-and-cohorts")
            try {
                val session = scope.get<CarSession> { parametersOf(CarContext.forCar(carA)) }
                val vm = LogPlotterViewModel(session)

                // Clear logs WHILE initial load is in flight -> cancels job and resets isLoadingLogs immediately
                vm.bindCar(carA)
                assertTrue(vm.uiState.value.isLoadingLogs)
                vm.clearAllLogs()
                assertFalse(vm.uiState.value.isLoadingLogs, "clearAllLogs must immediately clear in-flight isLoadingLogs")
                ioDispatcher.scheduler.advanceUntilIdle()
                assertFalse(vm.uiState.value.isLoadingLogs)
                assertEquals(emptyList<LogTable>(), vm.uiState.value.loadedTables)

                // Switch to AGGREGATE_SETS with sources, let load finish, then addCohort + rename + filter
                vm.selectPlotMode(PlotMode.AGGREGATE_SETS)
                assertTrue(vm.uiState.value.isLoadingCohorts)
                ioDispatcher.scheduler.advanceUntilIdle()
                assertFalse(vm.uiState.value.isLoadingCohorts)

                vm.addCohort()
                ioDispatcher.scheduler.advanceUntilIdle()
                assertFalse(vm.uiState.value.isLoadingCohorts)
                val addedSet = vm.uiState.value.cohorts.last()
                assertTrue(
                    addedSet.id in vm.uiState.value.cohortTablesById,
                    "Added cohort ID ${addedSet.id} must match cohortTablesById keys ${vm.uiState.value.cohortTablesById.keys}"
                )

                val loadsBeforeRename = plotterRepo.loadCalls.size
                vm.updateCohort(addedSet.copy(name = "Set C Renamed"))
                vm.updatePullFilter(PullFilterConfig(gearFilter = 3))
                assertFalse(
                    vm.uiState.value.isLoadingCohorts,
                    "Pure rename / pull filter change after addCohort must not re-trigger cohort loading"
                )
                assertEquals(loadsBeforeRename, plotterRepo.loadCalls.size)

                // Clearing all sources from cohorts -> cancels / clears synchronously without spinning
                vm.uiState.value.cohorts.forEach { c ->
                    vm.updateCohort(c.copy(revisions = emptySet(), otherCarIds = emptySet(), folders = emptyList(), files = emptyList()))
                }
                assertFalse(vm.uiState.value.isLoadingCohorts)
                assertEquals(emptyList<LogTable>(), vm.uiState.value.allCohortTables)

                // Switching cars while logs are in flight cancels old car's load
                vm.loadRevisionLogs(0)
                assertTrue(vm.uiState.value.isLoadingLogs)
                vm.bindCar(carB) // carB has 0 logs -> must not spin and old carA job must not populate carB
                assertFalse(vm.uiState.value.isLoadingLogs)
                ioDispatcher.scheduler.advanceUntilIdle()
                assertFalse(vm.uiState.value.isLoadingLogs)
                assertEquals(emptyList<LogTable>(), vm.uiState.value.loadedTables)

                // Switching to AGGREGATE_SETS on empty carB (0 sources) must not spin
                vm.selectPlotMode(PlotMode.AGGREGATE_SETS)
                assertFalse(vm.uiState.value.isLoadingCohorts)

                vm.close()
            } finally {
                scope.close()
                koinApp.close()
            }
        }

        // 2. IOException in loadLogTable and listRevisionLogs must never leave loading flags stuck true
        run {
            val baseRepo = FakeLogPlotterRepository().apply {
                cars += carA
                carLogs[carA.id] = mutableMapOf(0 to listOf(storedLog(carA.id, 0, f0)))
            }
            var failLogLoad = true
            var failCohortList = true
            val throwingRepo = object : LogPlotterRepository by baseRepo {
                override fun loadLogTable(file: File, id: String, label: String, revision: Int?, hack5120: Boolean, carId: String?): LogTable? {
                    if (failLogLoad) throw IOException("Disk read failed")
                    return wotTable.copy(id = id, label = label, revision = revision)
                }

                override fun listRevisionLogs(carId: String, revision: Int): List<StoredLog> {
                    if (failCohortList) throw IOException("Folder unreadable")
                    return baseRepo.listRevisionLogs(carId, revision)
                }
            }
            val ioDispatcher = StandardTestDispatcher()
            val koinApp = MxTKoin.createApplication(
                listOf(
                    fakeMxTModule(dispatchers = GatedDispatcherProvider(io = ioDispatcher)),
                    org.koin.dsl.module { single<LogPlotterRepository> { throwingRepo } },
                )
            )
            val scope = koinApp.koin.createScope<di.CarScopeOwner>("plotter-io-errors")
            try {
                val session = scope.get<CarSession> { parametersOf(CarContext.forCar(carA)) }
                val vm = LogPlotterViewModel(session)

                vm.bindCar(carA)
                assertTrue(vm.uiState.value.isLoadingLogs)
                ioDispatcher.scheduler.advanceUntilIdle()
                assertFalse(vm.uiState.value.isLoadingLogs, "IOException during log load must clear isLoadingLogs")
                assertTrue(vm.uiState.value.statusNotice?.contains("Disk read failed") == true)
                vm.dismissStatusNotice()

                // Retry after transient failure succeeds because lastLogLoadKey was reset
                failLogLoad = false
                vm.loadRevisionLogs(0)
                ioDispatcher.scheduler.advanceUntilIdle()
                assertFalse(vm.uiState.value.isLoadingLogs)
                assertEquals(1, vm.uiState.value.loadedTables.size)

                // Cohort IOException clears isLoadingCohorts and allows retry
                vm.selectPlotMode(PlotMode.AGGREGATE_SETS)
                assertTrue(vm.uiState.value.isLoadingCohorts)
                ioDispatcher.scheduler.advanceUntilIdle()
                assertFalse(vm.uiState.value.isLoadingCohorts, "IOException during cohort load must clear isLoadingCohorts")
                assertTrue(vm.uiState.value.statusNotice?.contains("Folder unreadable") == true)

                failCohortList = false
                vm.selectPlotMode(PlotMode.WOT_PULLS)
                vm.selectPlotMode(PlotMode.AGGREGATE_SETS)
                ioDispatcher.scheduler.advanceUntilIdle()
                assertFalse(vm.uiState.value.isLoadingCohorts)
                assertTrue(vm.uiState.value.nonEmptyCohortResults.isNotEmpty())

                vm.close()
            } finally {
                scope.close()
                koinApp.close()
            }
        }

        // 3. Concurrent background refreshFromRepository + UI mutations never cancel newer load and leave spinner stuck
        run {
            val baseRepo = FakeLogPlotterRepository().apply {
                cars += carA
                carLogs[carA.id] = mutableMapOf(
                    0 to listOf(storedLog(carA.id, 0, f0)),
                    1 to listOf(storedLog(carA.id, 1, f1)),
                )
            }
            val threadSafeRepo = object : LogPlotterRepository by baseRepo {
                override fun loadLogTable(file: File, id: String, label: String, revision: Int?, hack5120: Boolean, carId: String?): LogTable? =
                    wotTable.copy(id = id, label = label, revision = revision)
            }
            val realDispatchers = object : DispatcherProvider {
                override val main: CoroutineDispatcher = Dispatchers.Default
                override val io: CoroutineDispatcher = Dispatchers.IO
                override val default: CoroutineDispatcher = Dispatchers.Default
            }
            val koinApp = MxTKoin.createApplication(
                listOf(
                    fakeMxTModule(dispatchers = realDispatchers),
                    org.koin.dsl.module { single<LogPlotterRepository> { threadSafeRepo } },
                )
            )
            val scope = koinApp.koin.createScope<di.CarScopeOwner>("plotter-concurrent-dispatch")
            try {
                val session = scope.get<CarSession> { parametersOf(CarContext.forCar(carA)) }
                val vm = LogPlotterViewModel(session)
                vm.bindCar(carA)
                vm.selectPlotMode(PlotMode.AGGREGATE_SETS)

                val startGate = CountDownLatch(1)
                val doneGate = CountDownLatch(2)
                val t1 = thread {
                    startGate.await(5, TimeUnit.SECONDS)
                    repeat(40) { baseRepo.bumpChanges() }
                    doneGate.countDown()
                }
                val t2 = thread {
                    startGate.await(5, TimeUnit.SECONDS)
                    repeat(40) { idx ->
                        val revs = if (idx % 2 == 0) setOf(0) else setOf(0, 1)
                        vm.uiState.value.cohorts.firstOrNull()?.let { c ->
                            vm.updateCohort(c.copy(revisions = revs))
                        }
                    }
                    doneGate.countDown()
                }
                startGate.countDown()
                assertTrue(doneGate.await(15, TimeUnit.SECONDS))
                t1.join(5_000)
                t2.join(5_000)

                val deadline = System.currentTimeMillis() + 10_000
                while ((vm.uiState.value.isLoadingLogs || vm.uiState.value.isLoadingCohorts) &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(20)
                }
                assertFalse(vm.uiState.value.isLoadingLogs, "isLoadingLogs must settle to false after concurrent refreshes")
                assertFalse(vm.uiState.value.isLoadingCohorts, "isLoadingCohorts must settle to false after concurrent refreshes")
                assertTrue(vm.uiState.value.nonEmptyCohortResults.isNotEmpty())
                vm.close()
            } finally {
                scope.close()
                koinApp.close()
            }
        }
    }
}
