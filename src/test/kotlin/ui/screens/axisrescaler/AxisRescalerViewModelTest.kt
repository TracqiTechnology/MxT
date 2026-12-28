package ui.screens.axisrescaler

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeCalibrationExportGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogPlotterRepository
import di.FakeLogSessionRepository
import di.FakeLoggerGateway
import di.FakeProjectWorkspaceRepository
import di.FakeSharedAxisWorkspace
import di.FakeSimulationGateway
import di.LocalCarSession
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.model.axisrescaler.RescalerAxis
import domain.model.axisrescaler.RescalerSource
import domain.model.axisrescaler.RescalerWrite
import domain.model.range.RangeSyntheticBin
import domain.port.BinWriteOutcome
import domain.port.CalibrationRepository
import domain.session.CarFlow
import domain.session.CarFlowClosing
import domain.session.CarSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import data.adapter.FileBinWriteGateway
import org.junit.jupiter.api.Timeout
import support.TestCarFixture
import ui.navigation.LocalCarFlow
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Axis Rescaler's write over a hand-made BIN and the real writer, its draft and its file changing underneath. */
@Timeout(value = 2, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AxisRescalerViewModelTest {

    private val bin = RangeSyntheticBin()
    private val load = bin.axis("x", 0x100, listOf(10, 20, 30, 40, 50, 60, 70, 80))
    private val ownRpm = bin.axis("y", 0x400, listOf(3000, 4000))
    private val rpm = bin.axis("y", 0x300, listOf(1000, 2000))
    private val cells = listOf(0, 10, 20, 30, 40, 60, 80, 100)
    private val kfldimx = bin.map("KFLDIMX", 0x1200, load, ownRpm, listOf(cells, cells))
    private val fuel = bin.map("FUEL", 0x1300, load, rpm, listOf(cells, cells))

    /** 10..40, 60, 80, 90, 100: the old 80 is the sixth breakpoint. */
    private val stretched = listOf(10.0, 20.0, 30.0, 40.0, 60.0, 80.0, 90.0, 100.0)

    private val draft = WriteTarget.ToDraft(Draft("car", 3, 2, bin.file, Instant.EPOCH))
    private val target = MutableStateFlow<WriteTarget>(draft)
    private val gateway = FileBinWriteGateway(
        writeTargetFlow = target,
        knownDefinitionsProvider = { bin.definitions.toList() },
    )
    private val fake = FakeCalibrationRepository(bin.calibration().copy(mapSource = bin.file))

    /** The fake's state with reads that really decode the file. */
    private val calibration = object : CalibrationRepository by fake {
        override fun readTablesFromBin(binFile: File, definitions: List<TableDefinition>) = runCatching {
            FileInputStream(binFile).use { BinParser.parseToList(it, definitions) }
        }
    }

    private val session = CarSession(
        context = CarContext.forPlatform(EcuPlatform.ME7),
        calibration = calibration,
        binWriter = gateway,
        settings = FakeCarSettingsRepository(),
        logs = FakeLogSessionRepository(),
        sharedAxes = FakeSharedAxisWorkspace(),
        workspace = FakeProjectWorkspaceRepository(),
        simulator = FakeSimulationGateway(),
        plotter = FakeLogPlotterRepository(),
        loggerGateway = FakeLoggerGateway(),
        exporter = FakeCalibrationExportGateway(),
        dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
    )
    private val viewModel = AxisRescalerViewModel(session)

    @AfterTest
    fun close() {
        viewModel.close()
        session.close()
    }

    private val state get() = viewModel.uiState.value

    private fun stretchKfldimx() {
        viewModel.pick(kfldimx)
        viewModel.edit { it.withNewAxis(RescalerAxis.X, stretched) }
    }

    @Test
    fun `a car map is shown as the file holds it and leaves nothing to write`() {
        viewModel.pick(kfldimx)

        assertEquals(listOf(kfldimx, fuel), state.carMaps)
        assertEquals(listOf(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0), state.rescaler.xAxis)
        assertEquals(RescalerWrite.Nothing, state.currentWrite)

        val before = bin.file.readBytes()
        viewModel.write(draft)

        assertContentEquals(before, bin.file.readBytes())
        assertNull(state.outcome)
    }

    @Test
    fun `the write takes the map and every map on its moved axis`() {
        stretchKfldimx()
        assertEquals(listOf("KFLDIMX", "FUEL"), assertIs<RescalerWrite.Ready>(state.currentWrite).names)

        val before = bin.file.readBytes()
        viewModel.write(draft)
        val after = bin.file.readBytes()

        assertEquals(BinWriteOutcome.Success, state.outcome)
        assertEquals(listOf(10, 20, 30, 40, 60, 80, 90, 100), bin.counts(0x100, 8))
        val written = listOf(0x100 until 0x110, 0x1200 until 0x1220, 0x1300 until 0x1320)
        assertEquals(emptyList(), before.indices.filter { at -> before[at] != after[at] && written.none { at in it } })
    }

    @Test
    fun `a draft that changed since it was shown takes nothing and keeps what was typed`() {
        stretchKfldimx()
        val before = bin.file.readBytes()
        target.value = WriteTarget.ToDraft(Draft("car", 4, 3, bin.file, Instant.EPOCH))

        viewModel.write(draft)

        assertEquals(BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED), state.outcome)
        assertContentEquals(before, bin.file.readBytes())
        assertEquals(stretched, state.rescaler.xAxis)
    }

    @Test
    fun `a locked draft takes nothing`() {
        stretchKfldimx()
        val before = bin.file.readBytes()
        val locked = WriteTarget.Refused("Rev. 3 is locked")
        target.value = locked

        viewModel.write(locked)

        assertContentEquals(before, bin.file.readBytes())
        assertEquals(stretched, state.rescaler.xAxis)
    }

    @Test
    fun `values that changed in the file since the page showed them are not overwritten`() {
        stretchKfldimx()
        // Another tool writes one cell of the follower.
        val changed = bin.file.readBytes().also { it[0x1300] = 7 }
        bin.file.writeBytes(changed)

        viewModel.write(draft)

        assertEquals(BinWriteOutcome.Error("The file's values changed. Nothing was written."), state.outcome)
        assertContentEquals(changed, bin.file.readBytes())
    }

    @Test
    fun `a follower changed in the file before the write was planned keeps its new value`() {
        viewModel.pick(kfldimx)
        // Another tool writes one cell of the follower: the page still holds the maps as they were read.
        val changed = bin.file.readBytes().also { it[0x1300] = 7 }
        bin.file.writeBytes(changed)

        viewModel.edit { it.withNewAxis(RescalerAxis.X, stretched) }
        viewModel.write(draft)

        assertContentEquals(changed, bin.file.readBytes())
        assertEquals(RescalerWrite.Refused("The file's values changed. Nothing was written."), state.currentWrite)
    }

    @Test
    fun `the map itself changed in the file before the write was planned keeps its new value`() {
        viewModel.pick(kfldimx)
        val changed = bin.file.readBytes().also { it[0x1200] = 7 }
        bin.file.writeBytes(changed)

        viewModel.edit { it.withNewAxis(RescalerAxis.X, stretched) }
        viewModel.write(draft)

        assertContentEquals(changed, bin.file.readBytes())
        assertEquals(RescalerWrite.Refused("The file's values changed. Nothing was written."), state.currentWrite)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `while a breakpoint is being typed the result follows it and nothing can be written`() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalCarSession provides session) { AxisRescalerScreen(viewModel = viewModel) }
        }
        stretchKfldimx()
        waitForIdle()
        val button = onNode(hasText("Write axes and 2 maps", substring = true) and hasClickAction())
        button.assertIsEnabled()
        val before = bin.file.readBytes()

        onNodeWithTag("axis-output-x_cell_0_1").performScrollTo().performClick().performClick()
        waitForIdle()
        onNode(hasSetTextAction() and isFocused()).performTextReplacement("15")
        waitForIdle()

        // The result's second column is at 15: halfway from 0 to 10, shown with the cells' two decimals.
        onNodeWithTag("axis-output-map-cell-0-1").assertTextEquals("5")
        button.assertIsNotEnabled()
        button.performClick()
        waitForIdle()
        assertContentEquals(before, bin.file.readBytes())

        onNode(hasSetTextAction() and isFocused()).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        button.assertIsEnabled()
        assertEquals(stretched, state.rescaler.xAxis)
    }

    // What is typed and not entered: a field shows other text than the page holds.

    private var onPage by mutableStateOf(true)

    /** The page on KFLDIMX with its load axis stretched: a write of two maps is ready. */
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.pageWithAWriteReady() {
        setContent {
            CompositionLocalProvider(LocalCarSession provides session) {
                if (onPage) AxisRescalerScreen(viewModel = viewModel)
            }
        }
        stretchKfldimx()
        waitForIdle()
        writeButton().assertIsEnabled()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.writeButton() =
        onNode(hasText("Write axes and 2 maps", substring = true) and hasClickAction())

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.open(cell: String) {
        onNodeWithTag(cell).performScrollTo().performClick().performClick()
        waitForIdle()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.type(text: String) {
        onNode(hasSetTextAction() and isFocused()).performTextReplacement(text)
        waitForIdle()
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.press(key: Key) {
        onNode(isFocused()).performKeyInput { pressKey(key) }
        waitForIdle()
    }

    /** The button is off, pressing it stores nothing, and the draft holds [before]. */
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.cannotWrite(before: ByteArray) {
        writeButton().assertIsNotEnabled()
        writeButton().performClick()
        waitForIdle()
        assertContentEquals(before, bin.file.readBytes())
    }

    /** Presses the button, which is back, and reads the load axis the draft then holds. */
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.writesLoadAxis(vararg breakpoints: Int) {
        writeButton().assertIsEnabled()
        writeButton().performClick()
        waitForIdle()
        assertEquals(BinWriteOutcome.Success, state.outcome)
        assertEquals(breakpoints.toList(), bin.counts(0x100, 8))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a breakpoint typed past the next one keeps the write off`() = runComposeUiTest {
        pageWithAWriteReady()
        val before = bin.file.readBytes()

        open("axis-output-x_cell_0_1")
        type("35")

        cannotWrite(before)
        // The preview keeps the last result it could make.
        onNodeWithTag("axis-output-x_cell_0_2").assertTextEquals("30.00")

        press(Key.Escape)
        writesLoadAxis(10, 20, 30, 40, 60, 80, 90, 100)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the first digit of a breakpoint keeps the write off until it is entered`() = runComposeUiTest {
        pageWithAWriteReady()
        val before = bin.file.readBytes()

        open("axis-output-x_cell_0_1")
        type("1")
        cannotWrite(before)
        type("15")
        cannotWrite(before)

        press(Key.Enter)
        writesLoadAxis(10, 15, 30, 40, 60, 80, 90, 100)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `an emptied axis cell keeps the write off`() = runComposeUiTest {
        pageWithAWriteReady()
        val before = bin.file.readBytes()

        open("axis-output-x_cell_0_1")
        type("")
        cannotWrite(before)

        press(Key.Escape)
        writesLoadAxis(10, 20, 30, 40, 60, 80, 90, 100)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `text put back to what the cell shows is nothing typed`() = runComposeUiTest {
        pageWithAWriteReady()
        val before = bin.file.readBytes()

        open("axis-output-x_cell_0_1")
        type("15")
        cannotWrite(before)
        type("20")
        writeButton().assertIsEnabled()
        type("200")
        cannotWrite(before)
        type("20.00")
        writesLoadAxis(10, 20, 30, 40, 60, 80, 90, 100)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the write itself takes nothing while a cell shows other text`() = runComposeUiTest {
        pageWithAWriteReady()
        val before = bin.file.readBytes()

        open("axis-output-x_cell_0_1")
        type("35")
        viewModel.write(draft)
        waitForIdle()

        assertContentEquals(before, bin.file.readBytes())
        assertNull(state.outcome)
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.sizeThatCannotBeUsed(typed: String) {
        pageWithAWriteReady()
        val before = bin.file.readBytes()

        onNodeWithTag("axis-output-cols").performScrollTo().performClick()
        type(typed)
        cannotWrite(before)
        viewModel.write(draft)
        assertContentEquals(before, bin.file.readBytes())

        press(Key.Escape)
        onNodeWithTag("axis-output-cols").assertTextEquals("8")
        writeButton().assertIsEnabled()

        // Left for an axis row instead, the field goes back to the real size too.
        onNodeWithTag("axis-output-cols").performClick()
        type(typed)
        cannotWrite(before)
        onNodeWithTag("axis-output-x_cell_0_0").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("axis-output-cols").assertTextEquals("8")
        writesLoadAxis(10, 20, 30, 40, 60, 80, 90, 100)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a size past the limit keeps the write off`() = runComposeUiTest { sizeThatCannotBeUsed("60") }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a size of nought keeps the write off`() = runComposeUiTest { sizeThatCannotBeUsed("0") }

    /** The page on KFLDIMX as the file holds it, in a car whose draft is ready to be finished. */
    @OptIn(ExperimentalTestApi::class)
    private fun withNothingToWrite(test: ComposeUiTest.() -> Unit) = TestCarFixture().use { fixture ->
        fixture.openCar(bin = bin.file.copyTo(File(fixture.root, "open.bin")), openDraft = true)
        viewModel.pick(kfldimx)
        runComposeUiTest {
            setContent {
                fixture.ProvideKoin {
                    CompositionLocalProvider(
                        LocalCarSession provides session,
                        LocalCarFlow provides CarFlow(closing = CarFlowClosing.Finish(1)),
                    ) { AxisRescalerScreen(viewModel = viewModel) }
                }
            }
            waitForIdle()
            finishButton().assertIsEnabled()
            test()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.finishButton() = onNode(hasText("Finish Rev. 1") and hasClickAction())

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.offersNeitherFinishNorWrite() {
        finishButton().assertDoesNotExist()
        onNode(hasText("Write axes", substring = true) and hasClickAction()).assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the draft is not finished while an axis cell shows other text`() = withNothingToWrite {
        // Under the 10 before it, empty, and past the 30 after it.
        for (text in listOf("1", "", "300")) {
            open("axis-output-x_cell_0_1")
            type(text)
            offersNeitherFinishNorWrite()
            press(Key.Escape)
            finishButton().assertIsEnabled()
        }

        open("axis-output-x_cell_0_1")
        type("15")
        press(Key.Enter)
        writeButton().assertIsEnabled()
        finishButton().assertDoesNotExist()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the draft is not finished while a size field shows no size of the page`() = withNothingToWrite {
        onNodeWithTag("axis-output-cols").performScrollTo().performClick()
        for (text in listOf("", "0", "60")) {
            type(text)
            offersNeitherFinishNorWrite()
        }
        press(Key.Escape)
        finishButton().assertIsEnabled()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `an emptied size field keeps the write off`() = runComposeUiTest { sizeThatCannotBeUsed("") }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a page that was left holds nothing typed`() = runComposeUiTest {
        pageWithAWriteReady()

        open("axis-output-x_cell_0_1")
        type("35")
        writeButton().assertIsNotEnabled()
        onPage = false
        waitForIdle()
        onPage = true
        waitForIdle()

        writesLoadAxis(10, 20, 30, 40, 60, 80, 90, 100)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a source table cell counts as typed until it closes`() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalCarSession provides session) { AxisRescalerScreen(viewModel = viewModel) }
        }
        val pasted = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0)))
        viewModel.edit { it.withSource(RescalerSource.Pasted(pasted)) }
        waitForIdle()
        open("axis-input-map-cell-1-1")

        for (text in listOf("9x", "", "-", "7")) {
            type(text)
            assertTrue(state.typedNotEntered, text)
        }
        type("4")
        assertFalse(state.typedNotEntered)
        type("")
        press(Key.Escape)
        assertFalse(state.typedNotEntered)
        onNodeWithTag("axis-input-map-cell-1-1").assertTextEquals("4")
    }

    @Test
    fun `another read of the map takes the source with it`() {
        stretchKfldimx()
        bin.map("KFLDIMX", 0x1200, load, ownRpm, listOf(cells, cells.map { it + 1 }))
        bin.definitions.removeAt(bin.definitions.lastIndex)

        fake.updateState { it.copy(tables = bin.tables()) }

        val source = assertIs<RescalerSource.FromCar>(state.rescaler.source)
        assertEquals(101.0, source.map.zAxis[1][7])
        assertEquals(source.map.xAxis.toList(), state.rescaler.xAxis)
        assertEquals(RescalerWrite.Nothing, state.currentWrite)
    }
}
