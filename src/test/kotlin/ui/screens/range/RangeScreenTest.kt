package ui.screens.range

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeAppProjectRepository
import di.FakeCalibrationExportGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogPlotterRepository
import di.FakeLogSessionRepository
import di.FakeLoggerGateway
import di.FakeProjectWorkspaceRepository
import di.FakeSharedAxisWorkspace
import di.FakeSimulationGateway
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.model.kfmiop.Kfmiop
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeAxisSpec
import domain.model.range.RangeQuantity
import domain.model.range.RangeSpec
import domain.model.range.RangeSyntheticBin
import domain.port.BinWriteOutcome
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
import domain.session.CarSession
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import domain.port.LogSessionRepository
import domain.math.map.Map3d
import domain.port.DispatcherProvider
import ecu.api.EcuModule
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Timeout
import org.koin.dsl.module
import support.nodeText
import support.onAllNodesWithTagExists
import ui.theme.MxTTheme
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Range page over a hand-made BIN and the real writer. What the file holds after a write is read here as raw
 * counts, and compared with what the page showed.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
// A test that hangs fails by name with its stack, and does not hold up the whole suite.
@Timeout(value = 2, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RangeScreenTest {

    private val bin = RangeSyntheticBin()
    private val fuelLoad = bin.axis("fuel-load", 0x100, listOf(10, 20, 40, 60, 80, 100))
    private val ignLoad = bin.axis("ign-load", 0x200, listOf(10, 25, 45, 65, 85, 100))
    private val rpm = bin.axis("rpm", 0x300, listOf(1000, 2000, 3000))

    init {
        bin.map(
            "FUEL mass", 0x1000, fuelLoad, rpm,
            listOf(1000, 2000, 3000).map { n -> listOf(10, 20, 40, 60, 80, 100).map { it * 10 + n / 100 } },
            perCount = 0.001,
        )
        bin.map(
            "IGN main", 0x1100, ignLoad, rpm,
            listOf(listOf(40, 36, 30, 22, 16, 12), listOf(44, 40, 33, 26, 19, 15), listOf(48, 43, 37, 29, 22, 17)),
            perCount = 0.75, unit = "°CRK",
        )
    }

    private val spec = RangeSpec(
        axes = listOf(
            axisSpec("load-fuel", "Load · fuel mass", RangeQuantity.LOAD, "%", RangeAnchorAxis.X, "FUEL mass"),
            axisSpec("load-ign", "Load · ignition", RangeQuantity.LOAD, "%", RangeAnchorAxis.X, "IGN main"),
            axisSpec("load-lambda", "Load · lambda target", RangeQuantity.LOAD, "%", RangeAnchorAxis.X, "LAMBDA target"),
            axisSpec("rpm-fuel", "RPM · fuel mass", RangeQuantity.RPM, "rpm", RangeAnchorAxis.Y, "FUEL mass"),
        ),
        kindOf = RangeSyntheticBin::kindByName,
    )

    private val draft = WriteTarget.ToDraft(Draft("car", 3, 2, bin.file, Instant.EPOCH))
    private val gateway = bin.gateway(draft)
    private val calibration = FakeCalibrationRepository(bin.calibration())
    private val logs = FakeLogSessionRepository().apply { nextKfmiopEnvelope = envelope(130.0, 3400.0) }
    private val dispatchers = TestDispatcherProvider(Dispatchers.Unconfined)
    private val clipboard = object : ClipboardManager {
        var held: AnnotatedString? = null
        override fun getText() = held
        override fun setText(annotatedString: AnnotatedString) {
            held = annotatedString
        }
    }

    private fun axisSpec(
        id: String,
        label: String,
        quantity: RangeQuantity,
        unit: String,
        anchorAxis: RangeAnchorAxis,
        anchor: String,
    ) = RangeAxisSpec(
        id = id, label = label, quantity = quantity, unit = unit, anchorAxis = anchorAxis,
        anchors = { tables -> tables.filter { it.first.tableName == anchor } },
        missingMapName = anchor, previewTitle = anchor,
    )

    private fun envelope(load: Double, peakRpm: Double) = Kfmiop.LoggedEnvelopeSummary(
        wotSampleCount = 10, peakLoadPercent = load, p95LoadPercent = load, peakBoostMbarAbs = 2000.0,
        peakRpm = peakRpm, meanFupsrls = null, meanPbrintsMbar = null, currentLoadCeiling = null,
        currentRpmCeiling = null, exceedsCurrentLoadCeiling = false, exceedsCurrentRpmCeiling = false,
    )

    private fun viewModel(
        rows: RangeSpec = spec,
        writer: BinWriteGateway = gateway,
        logsRepository: LogSessionRepository = logs,
        dispatcherProvider: DispatcherProvider = dispatchers,
    ): RangeViewModel {
        val session = CarSession(
            context = CarContext.forPlatform(EcuPlatform.MED17),
            calibration = calibration,
            binWriter = writer,
            settings = FakeCarSettingsRepository(),
            logs = logsRepository,
            sharedAxes = FakeSharedAxisWorkspace(),
            workspace = FakeProjectWorkspaceRepository(),
            simulator = FakeSimulationGateway(),
            plotter = FakeLogPlotterRepository(),
            loggerGateway = FakeLoggerGateway(),
            exporter = FakeCalibrationExportGateway(),
            dispatchers = dispatcherProvider,
        )
        return RangeViewModel(session, rows)
    }

    private fun page(
        dark: Boolean = true,
        width: Int = 1100,
        car: Car? = null,
        rows: RangeSpec = spec,
        writer: BinWriteGateway = gateway,
        loadLogs: Boolean = true,
        logsRepository: LogSessionRepository = logs,
        onOpenSetup: () -> Unit = {},
        test: ComposeUiTest.(RangeViewModel) -> Unit,
    ) {
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(dispatchers = dispatchers, projects = FakeAppProjectRepository(car)),
                module { single<BinWriteGateway> { writer } },
            ),
            allowOverride = true,
        )
        if (car != null) koinApp.koin.get<AppProjectRepository>().openCar(car.id)
        val vm = viewModel(rows, logsRepository = logsRepository)
        try {
            runDesktopComposeUiTest(width = width, height = 1600) {
                setContent {
                    CompositionLocalProvider(
                        LocalMxTKoin provides koinApp.koin,
                        LocalClipboardManager provides clipboard,
                    ) {
                        MxTTheme(darkTheme = dark) { RangeScreen(viewModel = vm, onOpenSetup = onOpenSetup) }
                    }
                }
                if (loadLogs) vm.syncLogs("one", listOf(File("run.csv")))
                waitForIdle()
                test(vm)
            }
        } finally {
            vm.close()
            koinApp.close()
        }
    }

    private fun ComposeUiTest.writeButton() = onNode(hasText("Write", substring = true) and hasClickAction())

    private fun ComposeUiTest.write() {
        writeButton().performClick()
        waitForIdle()
        onNodeWithTag("write-confirm-yes").performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.cell(col: Int, row: String = "new") = nodeText("range-breakpoints-${row}_cell_0_$col")

    private fun ComposeUiTest.topFieldText() =
        onNodeWithTag("range-top-field").fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun ComposeUiTest.editorText() = onNode(
        hasSetTextAction() and hasAnyAncestor(hasTestTag("range-breakpoints-new_root"))
    ).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun ComposeUiTest.shownRow(count: Int = 6): List<Double> = List(count) { cell(it).toDouble() }

    private fun ComposeUiTest.select(id: String) {
        onNodeWithTag("range-axis-$id").performScrollTo().performClick()
        waitForIdle()
    }

    /** Clicks the cell at [col] of the Rescaled row, types [value] and presses Enter. */
    private fun ComposeUiTest.type(col: Int, value: String) {
        val cell = onNodeWithTag("range-breakpoints-new_cell_0_$col")
        cell.performScrollTo().performClick()
        cell.performClick()
        waitForIdle()
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("range-breakpoints-new_root")))
            .performTextReplacement(value)
        onNodeWithTag("range-breakpoints-new_root").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    private fun ComposeUiTest.paste(col: Int, text: String) {
        onNodeWithTag("range-breakpoints-new_cell_0_$col").performScrollTo().performClick()
        clipboard.setText(AnnotatedString(text))
        onNodeWithTag("range-breakpoints-new_root").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.V) } }
        mainClock.advanceTimeBy(300)
        waitForIdle()
    }

    private fun counts(address: Int, size: Int = 6) = bin.counts(address, size).map { it.toDouble() }

    private val MAPS_CHANGED = "The maps changed while the question was open. Nothing was written."

    private val untouched = bin.file.readBytes()

    private fun assertNothingWritten() = assertContentEquals(untouched, bin.file.readBytes())

    private fun ComposeUiTest.focusedIn(tag: String) = onAllNodes(isFocused()).fetchSemanticsNodes().any { node ->
        generateSequence(node) { it.parent }.any { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
    }

    /** Presses Tab until the Rescaled row has the focus, as a tuner without a mouse reaches it. */
    private fun ComposeUiTest.tabToRescaled() {
        var presses = 0
        while (!focusedIn("range-breakpoints-new_root")) {
            assertTrue(presses++ < 60, "Tab never reached the Rescaled row")
            onRoot().performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
        }
    }

    private fun ComposeUiTest.press(key: Key) {
        onAllNodes(isFocused()).onFirst().performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.isSelectedCell(col: Int, row: String = "new") =
        onNodeWithTag("range-breakpoints-${row}_cell_0_$col").fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected) == true

    private val editor =
        hasSetTextAction() and hasAnyAncestor(hasTestTag("range-breakpoints-new_root"))

    @Test
    fun `the keyboard selects a Rescaled cell, opens it with Enter or Space and writes what was typed`() = page {
        select("load-fuel")
        val proposed = shownRow()
        tabToRescaled()
        assertTrue(isSelectedCell(0), "the row that has the focus marks a cell")
        // Tab passed through the file's row on the way: its mark went with the focus.
        assertTrue(!isSelectedCell(0, "old"), "one cell is marked, where the keyboard is")

        press(Key.DirectionRight)
        press(Key.DirectionRight)
        press(Key.DirectionLeft)
        assertTrue(isSelectedCell(1))
        press(Key.Enter)
        // The whole value is selected, so what is typed replaces it.
        press(Key.Backspace)
        assertEquals("", editorText())
        onNode(editor).performTextReplacement("15")
        press(Key.Enter)

        assertEquals(15.0, cell(1).toDouble())
        // The row still has the focus, on the cell that was typed.
        assertTrue(focusedIn("range-breakpoints-new_root"))
        assertTrue(isSelectedCell(1))

        press(Key.DirectionRight)
        press(Key.Spacebar)
        onNode(editor).performTextReplacement("33")
        press(Key.Enter)

        val expected = proposed.toMutableList().also { it[1] = 15.0; it[2] = 33.0 }
        assertEquals(expected, shownRow())
        write()
        assertEquals(expected, counts(0x100))
    }

    @Test
    fun `Escape leaves the cell as it was and keeps the keyboard in the row`() = page {
        select("load-fuel")
        val proposed = shownRow()
        tabToRescaled()

        press(Key.DirectionRight)
        press(Key.Enter)
        onNode(editor).performTextReplacement("15")
        press(Key.Escape)

        onAllNodes(editor).assertCountEquals(0)
        assertEquals(proposed, shownRow())
        press(Key.DirectionRight)
        assertTrue(isSelectedCell(2))
    }

    @Test
    fun `the keyboard pastes a row into the Rescaled cells`() = page {
        select("load-fuel")
        tabToRescaled()
        clipboard.setText(AnnotatedString("24\t48\t72\t96\t125"))

        press(Key.DirectionRight)
        onNodeWithTag("range-breakpoints-new_root").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.V) } }
        mainClock.advanceTimeBy(300)
        waitForIdle()

        assertEquals(listOf(10.0, 24.0, 48.0, 72.0, 96.0, 125.0), shownRow())
    }

    @Test
    fun `a typed last breakpoint replaces the typed top on screen`() = page {
        select("load-fuel")
        onNodeWithTag("range-top-field").performTextReplacement("120")
        waitForIdle()

        type(5, "125")

        assertEquals("125", topFieldText())
        assertEquals("125", nodeText("range-new-load-fuel"))
        write()
        assertEquals(125.0, counts(0x100).last())
        // The ignition row has no typed top and keeps its own.
        assertEquals(130.0, counts(0x200).last())
    }

    /** A view model whose background work runs only when the queue is advanced. */
    private fun queued(writer: BinWriteGateway = gateway, test: (RangeViewModel, () -> Unit) -> Unit) {
        val queue = StandardTestDispatcher()
        val vm = viewModel(writer = writer, dispatcherProvider = TestDispatcherProvider(queue))
        try {
            vm.syncLogs("one", listOf(File("run.csv")))
            queue.scheduler.advanceUntilIdle()
            test(vm) { queue.scheduler.advanceUntilIdle() }
        } finally {
            vm.close()
        }
    }

    @Test
    fun `Write and Yes are worked out in the background`() = queued { vm, work ->
        vm.setTop("load-fuel", "140")

        vm.requestWrite(draft)
        assertNull(vm.uiState.value.pending, "the question waits for the rows of the new top")
        work()
        val pending = vm.uiState.value.pending
        assertEquals(140.0, pending!!.batch.first { it.first.tableName == "FUEL mass" }.second.xAxis.last())

        vm.confirmWrite()
        assertNothingWritten()
        work()
        assertEquals(140.0, counts(0x100).last())
    }

    /** Runs what was asked for last first, as a later, shorter job on another thread can end first. */
    private class LatestFirst : CoroutineDispatcher() {
        private val held = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            held.addLast(block)
        }
        fun run() {
            while (held.isNotEmpty()) held.removeLast().run()
        }
    }

    @Test
    fun `a choice made while the question is worked out drops the question`() {
        val queue = LatestFirst()
        val vm = viewModel(dispatcherProvider = TestDispatcherProvider(queue))
        try {
            vm.syncLogs("one", listOf(File("run.csv")))
            queue.run()

            vm.requestWrite(draft)
            vm.setTicked("load-ign", false)
            queue.run()

            assertNull(vm.uiState.value.pending)
            assertNothingWritten()
        } finally {
            vm.close()
        }
    }

    @Test
    fun `the rows the logs run past are ticked and Write puts exactly what the page shows into the file`() =
        page { vm ->
            assertEquals("3 of 4 run past", nodeText("range-run-past"))
            listOf("load-fuel", "load-ign", "rpm-fuel").forEach {
                onNodeWithTag("range-tick-$it").assertIsOn()
            }
            assertEquals("LAMBDA target is not in this definition", nodeText("range-missing-load-lambda"))
            assertTrue(!onAllNodesWithTagExists("range-tick-load-lambda"))
            assertEquals("100", nodeText("range-file-top-load-fuel"))
            assertEquals("130", nodeText("range-logged-load-fuel"))
            assertEquals("130", nodeText("range-new-load-fuel"))
            assertEquals("3400", nodeText("range-new-rpm-fuel"))

            select("load-fuel")
            val fuelRow = shownRow()
            val fuelPreview = vm.uiState.value.selected!!.preview!!.zAxis.map { it.toList() }
            select("load-ign")
            val ignRow = shownRow()
            val ignPreview = vm.uiState.value.selected!!.preview!!.zAxis.map { it.toList() }
            select("rpm-fuel")
            val rpmRow = shownRow(3)
            assertEquals(130.0, fuelRow.last())
            assertEquals(130.0, ignRow.last())
            assertEquals(3400.0, rpmRow.last())
            assertNothingWritten()

            writeButton().performClick()
            waitForIdle()
            onNodeWithText("Write 3 axes · 2 maps to Rev. 3?").assertIsDisplayed()
            assertTrue(onAllNodesWithTagExists("range-question-0"))
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()

            assertEquals(fuelRow, counts(0x100))
            assertEquals(ignRow, counts(0x200))
            assertEquals(rpmRow, counts(0x300, 3))
            assertEquals(ignPreview.flatten().map { it / 0.75 }, counts(0x1100, 18))
            // The fuel preview is the map of the fuel load axis, which the rpm axis also moves.
            assertEquals(
                fuelPreview.flatten().map { Math.round(it / 0.001).toDouble() },
                counts(0x1000, 18),
            )
        }

    @Test
    fun `a row the file already covers is not ticked until a higher top is typed`() {
        logs.nextKfmiopEnvelope = envelope(90.0, 2500.0)
        page {
            assertEquals("0 of 4 run past", nodeText("range-run-past"))
            assertTrue(!onAllNodesWithTagExists("range-tick-load-fuel"))
            writeButton().assertDoesNotExist()

            select("load-fuel")
            onNodeWithTag("range-top-field").performTextReplacement("120")
            waitForIdle()
            onNodeWithTag("range-tick-load-fuel").assertIsOff().performClick()
            waitForIdle()
            val row = shownRow()
            assertEquals(120.0, row.last())
            write()
            assertEquals(row, counts(0x100))
            assertEquals(listOf(10.0, 25.0, 45.0, 65.0, 85.0, 100.0), counts(0x200))
        }
    }

    @Test
    fun `a pasted falling row is refused by the row and Write still writes the row that is shown`() = page {
        select("load-fuel")
        val before = shownRow()

        paste(2, "90\t30")

        assertEquals("Axis values must be strictly increasing", nodeText("range-breakpoints-new_error"))
        assertEquals(before, shownRow())
        writeButton().assertIsEnabled()
        write()
        assertEquals(before, counts(0x100))
    }

    @Test
    fun `a pasted row that rises is shown and written`() = page {
        select("load-fuel")

        paste(0, "12\t24\t48\t72\t96\t125")

        assertEquals(listOf(12.0, 24.0, 48.0, 72.0, 96.0, 125.0), shownRow())
        assertEquals("125", nodeText("range-new-load-fuel"))
        write()
        assertEquals(listOf(12.0, 24.0, 48.0, 72.0, 96.0, 125.0), counts(0x100))
    }

    @Test
    fun `a row that does not rise once stored is refused in the band and can be unticked`() = page {
        select("load-fuel")

        // Rises as typed, and is the same count as its neighbour in the file.
        type(1, "10.2")

        val reason = nodeText("write-target-reason")
        assertTrue(reason.startsWith("Refusing to write 'FUEL mass'"), reason)
        assertTrue("do not rise" in reason, reason)
        writeButton().assertIsNotEnabled()
        assertEquals("10.2", cell(1).trimEnd('0'))

        onNodeWithTag("range-tick-load-fuel").performScrollTo().performClick()
        waitForIdle()
        writeButton().assertIsEnabled()
        assertNothingWritten()
    }

    @Test
    fun `a top the axis cannot store is refused and nothing is written`() = page { vm ->
        select("load-fuel")
        onNodeWithTag("range-top-field").performTextReplacement("70000")
        waitForIdle()

        val reason = nodeText("write-target-reason")
        assertTrue(reason.startsWith("Refusing to write 'FUEL mass'"), reason)
        writeButton().assertIsNotEnabled()
        vm.requestWrite(draft)
        assertNull(vm.uiState.value.pending)
        assertNothingWritten()
    }

    /** Logs whose summaries are answered by file name. */
    private fun logsBy(answer: suspend (String) -> Kfmiop.LoggedEnvelopeSummary?) =
        object : LogSessionRepository by logs {
            override suspend fun summarizeKfmiopEnvelope(
                ecuModule: EcuModule,
                files: List<File>,
                normalizedKfmiop: Map3d?,
            ): Kfmiop.LoggedEnvelopeSummary? = answer(files.single().name)
        }

    /** A view model whose page is only worked out when asked, so a question stays open while things change. */
    private fun stale(writer: BinWriteGateway = gateway, test: (RangeViewModel, () -> Unit) -> Unit) =
        queued(writer) { vm, work ->
            vm.requestWrite(draft)
            work()
            assertTrue(vm.uiState.value.pending != null, "the question is open")
            test(vm, work)
        }

    @Test
    fun `Yes writes nothing when the maps changed since the question`() = stale { vm, work ->
        halveEveryMap()
        assertTrue(vm.uiState.value.pending != null, "the page has not caught up yet")

        vm.confirmWrite()
        work()

        assertNothingWritten()
        assertEquals(BinWriteOutcome.Error(MAPS_CHANGED), vm.uiState.value.writeOutcome)
    }

    @Test
    fun `Yes writes nothing when the maps change while it is worked out`() = stale { vm, work ->
        vm.confirmWrite()
        halveEveryMap()
        work()

        assertNothingWritten()
        assertEquals(BinWriteOutcome.Error(MAPS_CHANGED), vm.uiState.value.writeOutcome)
    }

    @Test
    fun `a question the page drops because the maps changed says so`() = stale { vm, work ->
        halveEveryMap()
        work()

        assertNull(vm.uiState.value.pending)
        assertEquals(BinWriteOutcome.Error(MAPS_CHANGED), vm.uiState.value.writeOutcome)
    }

    private fun halveEveryMap() = calibration.updateState { state ->
        state.copy(
            tables = state.tables.map { (definition, map) ->
                definition to Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { r ->
                    Array(map.zAxis[r].size) { c -> map.zAxis[r][c] / 2 }
                })
            }
        )
    }

    @Test
    fun `Yes writes nothing when the draft changed since the question`() {
        var target: WriteTarget = draft
        val moving = object : BinWriteGateway by gateway {
            override fun resolveWriteTarget() = target
        }
        stale(writer = moving) { vm, work ->
            target = WriteTarget.ToDraft(Draft("car", 4, 3, bin.file, Instant.EPOCH))

            vm.confirmWrite()
            work()

            assertNothingWritten()
            assertEquals(BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED), vm.uiState.value.writeOutcome)
        }
    }

    @Test
    fun `a batch the writer cannot take is refused in the band`() {
        bin.map("OTHER short", 0x1200, bin.axis("x", 0x104, listOf(40, 60, 80, 100)), rpm, List(3) { listOf(1, 2, 3, 4) })
        calibration.updateState { bin.calibration() }
        page { vm ->
            val before = bin.file.readBytes()

            val reason = nodeText("write-target-reason")
            assertTrue(reason.startsWith("Refusing") && "OTHER short" in reason, reason)
            writeButton().assertIsNotEnabled()
            vm.requestWrite(draft)
            assertNull(vm.uiState.value.pending)
            assertContentEquals(before, bin.file.readBytes())
        }
    }

    @Test
    fun `the highest load and rpm of all the logs are taken`() = page(
        loadLogs = false,
        logsRepository = logsBy { if (it == "a.csv") envelope(130.0, 3100.0) else envelope(110.0, 3400.0) },
    ) { vm ->
        vm.syncLogs("two", listOf(File("a.csv"), File("b.csv")))
        waitForIdle()

        assertEquals("130", nodeText("range-logged-load-fuel"))
        assertEquals("3400", nodeText("range-logged-rpm-fuel"))
    }

    @Test
    fun `while the logs are read the page says so`() {
        val gate = CompletableDeferred<Unit>()
        page(loadLogs = false, logsRepository = logsBy { gate.await(); envelope(130.0, 3400.0) }) { vm ->
            vm.syncLogs("one", listOf(File("run.csv")))
            waitForIdle()

            onNodeWithTag("range-reading-logs").assertIsDisplayed()

            gate.complete(Unit)
            waitForIdle()
            assertTrue(!onAllNodesWithTagExists("range-reading-logs"))
        }
    }

    @Test
    fun `a log that cannot be read is named`() = page(
        loadLogs = false,
        logsRepository = logsBy { if (it == "bad.csv") error("not a log") else envelope(130.0, 3400.0) },
    ) { vm ->
        vm.syncLogs("two", listOf(File("run.csv"), File("bad.csv")))
        waitForIdle()

        assertEquals("No load or rpm read from bad.csv", nodeText("range-unread-logs"))
        assertEquals("130", nodeText("range-logged-load-fuel"))
    }

    /** What a parser gives for a file it cannot read: nothing, and no error. */
    @Test
    fun `a log that gives nothing is named`() = page(
        loadLogs = false,
        logsRepository = logsBy { if (it == "bad.csv") null else envelope(130.0, 3400.0) },
    ) { vm ->
        vm.syncLogs("two", listOf(File("run.csv"), File("bad.csv")))
        waitForIdle()

        assertEquals("No load or rpm read from bad.csv", nodeText("range-unread-logs"))
        assertEquals("130", nodeText("range-logged-load-fuel"))
    }

    @Test
    fun `a top less than half a step above the axis maximum is refused, not stored as the maximum`() = page { vm ->
        select("load-fuel")
        onNodeWithTag("range-top-field").performTextReplacement("65535.1")
        waitForIdle()

        val reason = nodeText("write-target-reason")
        assertTrue(reason.startsWith("Refusing to write 'FUEL mass': the axis cannot store"), reason)
        writeButton().assertIsNotEnabled()
        vm.requestWrite(draft)
        assertNull(vm.uiState.value.pending)
    }

    @Test
    fun `a top that is not a number is refused and says so`() = page { vm ->
        select("load-fuel")
        onNodeWithTag("range-top-field").performTextReplacement("14o")
        waitForIdle()

        val reason = nodeText("write-target-reason")
        assertEquals("Refusing to write 'FUEL mass': the new top is not a number", reason)
        writeButton().assertIsNotEnabled()
        vm.requestWrite(draft)
        assertNull(vm.uiState.value.pending)
    }

    @Test
    fun `breakpoints typed over an unreadable top replace it`() = page { vm ->
        select("load-fuel")
        val keys = vm.uiState.value.selected!!.breakpoints.first().keys
        vm.setTop("load-fuel", "")
        waitForIdle()

        vm.setBreakpoints("load-fuel", keys, listOf(10.0, 30.0, 50.0, 70.0, 90.0, 130.0))
        waitForIdle()

        assertEquals("30", cell(1).substringBefore('.'))
        writeButton().assertIsEnabled()
    }

    @Test
    fun `the selected axis is marked as selected`() = page {
        onNodeWithTag("range-axis-load-fuel").assertIsSelected()
        select("load-ign")

        onNodeWithTag("range-axis-load-ign").assertIsSelected()
        onNodeWithTag("range-axis-load-fuel").assertIsNotSelected()
    }

    @Test
    fun `while the BIN is re-read after a write the band says so`() = page { vm ->
        calibration.updateState { it.copy(writeCommit = it.readCommit + 1) }
        waitForIdle()

        assertEquals("Waiting for the BIN to re-read", nodeText("write-target-reason"))
        writeButton().assertIsNotEnabled()
        vm.requestWrite(draft)
        assertNull(vm.uiState.value.pending)
        assertNothingWritten()
    }

    @Test
    fun `what was chosen for one BIN goes when another is read after it`() = page { vm ->
        vm.setTicked("load-ign", false)
        val keys = vm.uiState.value.selected!!.breakpoints.first().keys
        vm.setBreakpoints("load-fuel", keys, listOf(10.0, 30.0, 50.0, 70.0, 90.0, 130.0))
        val read = calibration.state.value.tables

        // Another BIN is opened: there are no maps while it is read.
        calibration.updateState { it.copy(tables = emptyList()) }
        calibration.updateState { it.copy(tables = read.dropLast(1) + read.takeLast(1).map { (definition, map) ->
            definition to Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { r -> map.zAxis[r].map { it + 1 }.toTypedArray() })
        }) }
        waitForIdle()

        onNodeWithTag("range-tick-load-ign").assertIsOn()
        assertNotEquals("30", cell(1).substringBefore('.'))
    }

    @Test
    fun `without a draft the band says why and nothing is written`() {
        val refused = bin.gateway(WriteTarget.Refused("Open a draft first"))
        page(writer = refused) { vm ->
            assertEquals("Open a draft first", nodeText("write-target-reason"))
            writeButton().assertIsNotEnabled()
            vm.requestWrite(refused.resolveWriteTarget())
            assertNull(vm.uiState.value.pending)
            assertNothingWritten()
        }
    }

    @Test
    fun `an open question goes when the row, the top, a tick or the maps change`() = page { vm ->
        fun ask() {
            vm.requestWrite(draft)
            assertTrue(vm.uiState.value.pending != null, "the question is open")
        }

        ask()
        val keys = vm.uiState.value.selected!!.breakpoints.first().keys
        vm.setBreakpoints("load-fuel", keys, listOf(10.0, 30.0, 50.0, 70.0, 90.0, 130.0))
        assertNull(vm.uiState.value.pending)

        ask()
        vm.setTop("load-fuel", "140")
        assertNull(vm.uiState.value.pending)

        ask()
        vm.setTicked("load-ign", false)
        assertNull(vm.uiState.value.pending)

        ask()
        calibration.updateState { state -> state.copy(tables = state.tables.drop(1)) }
        assertNull(vm.uiState.value.pending)
        vm.confirmWrite()
        assertNothingWritten()
    }

    @Test
    fun `what was chosen for one file's maps does not carry to another's`() = page { vm ->
        vm.setTicked("load-fuel", false)
        vm.setTop("load-fuel", "140")

        bin.map("IGN main", 0x1100, ignLoad, rpm, List(3) { List(6) { 20 } }, perCount = 0.75, unit = "°CRK")
        bin.definitions.removeAt(bin.definitions.lastIndex)
        calibration.updateState { bin.calibration() }
        waitForIdle()

        onNodeWithTag("range-tick-load-fuel").assertIsOn()
        assertEquals("130", nodeText("range-new-load-fuel"))
    }

    @Test
    fun `the largest change of the selected row is shown and the question repeats it`() = page { vm ->
        select("load-ign")
        val shown = nodeText("range-change-0")
        assertTrue("°CRK · IGN main · " in shown, shown)

        vm.setTicked("load-fuel", false)
        vm.setTicked("rpm-fuel", false)
        vm.requestWrite(draft)
        waitForIdle()

        assertEquals(shown, nodeText("range-question-0"))
    }

    @Test
    fun `cells past the old axis are ringed in the preview`() = page {
        select("load-fuel")
        waitForIdle()

        fun ringed(tag: String) = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
            .config.getOrNull(ui.components.MapCellRingedKey) == true

        assertTrue(ringed("range-preview-map-cell-0-5"))
        assertTrue(!ringed("range-preview-map-cell-0-0"))
        // The Rescaled row rings the breakpoints that differ from the file's, and the file's row rings none.
        val changed = (0 until 6).filter { cell(it) != cell(it, "old") }
        assertNotEquals(emptyList(), changed)
        (0 until 6).forEach { col ->
            assertEquals(col in changed, ringed("range-breakpoints-new_cell_0_$col"), "column $col")
            assertTrue(!ringed("range-breakpoints-old_cell_0_$col"))
        }
    }

    @Test
    fun `keyboard focus reaches the tick, the axis link, the top field, the row and Write`() = page {
        val reached = mutableSetOf<String>()
        fun tags(node: SemanticsNode?): List<String> =
            if (node == null) emptyList()
            else listOfNotNull(node.config.getOrNull(SemanticsProperties.TestTag)) + tags(node.parent)

        repeat(60) {
            onRoot().performKeyInput { pressKey(Key.Tab) }
            waitForIdle()
            onAllNodes(isFocused()).fetchSemanticsNodes().forEach { node ->
                reached += tags(node)
                if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith("Write ") } == true) {
                    reached += "write"
                }
            }
        }

        listOf(
            "range-tick-load-fuel", "range-axis-load-ign", "range-top-field",
            "range-breakpoints-new_root", "write",
        ).forEach { assertTrue(it in reached, "Tab never reached $it, only $reached") }
    }

    @Test
    fun `the light theme at 1440 keeps every control on screen`() = controlsOnScreen(dark = false, width = 1440)

    @Test
    fun `the light theme at 1100 keeps every control on screen`() = controlsOnScreen(dark = false, width = 1100)

    private fun controlsOnScreen(dark: Boolean, width: Int) = page(dark = dark, width = width) {
        listOf(
            "range-tick-load-fuel", "range-axis-rpm-fuel", "range-new-load-fuel", "range-top-field",
            "range-breakpoints-new_cell_0_5", "range-preview",
        ).forEach { onNodeWithTag(it).performScrollTo().assertIsDisplayed() }
        writeButton().assertIsDisplayed()
    }

    @Test
    fun `a definition without any of the maps offers Setup`() {
        var opened = false
        calibration.updateState { it.copy(tables = it.tables.filter { table -> table.first.tableName == "none" }) }
        calibration.updateState { it.copy(tables = bin.tables().map { (def, map) -> def.copy(tableName = "other") to map }) }
        page(onOpenSetup = { opened = true }) {
            onNodeWithTag("med17-missing-definition").assertIsDisplayed()
            onNodeWithTag("med17-open-setup").performClick()
            assertTrue(opened)
            assertTrue(!onAllNodesWithTagExists("range-write-band"))
        }
    }

    @Test
    fun `a car without logs says so`() {
        val car = Car("car", "customer", "Test car", EcuPlatform.MED17, createdAt = "2026-01-01T00:00:00Z")
        page(car = car, loadLogs = false) {
            assertEquals("No logs yet", nodeText("range-no-logs"))
            assertTrue(!onAllNodesWithTagExists("range-axes-plate"))
            assertTrue(!onAllNodesWithTagExists("range-write-band"))
        }
    }
}
