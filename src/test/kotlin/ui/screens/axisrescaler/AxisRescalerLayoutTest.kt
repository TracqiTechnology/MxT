package ui.screens.axisrescaler

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.project.CarContext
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
import domain.model.range.RangeSyntheticBin
import domain.session.CarSession
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Where the two plates stand, next to the app's 248 dp rail: beside each other only while the longest axis row
 * shows whole in half the page.
 */
@OptIn(ExperimentalTestApi::class)
class AxisRescalerLayoutTest {

    /** The rail and its divider. */
    private val rail = 249.dp

    private val columns = 16
    private val sixteenByTen = Map3d(
        Array(columns) { 100.0 + 100 * it },
        Array(10) { 1000.0 + 500 * it },
        Array(10) { row -> Array(columns) { column -> (row + column).toDouble() } },
    )

    private val rows = listOf("axis-input-x" to 16, "axis-input-y" to 10, "axis-output-x" to 16, "axis-output-y" to 10)

    private fun onPage(width: Int, test: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = width, height = 2400) {
            setContent {
                Row {
                    Spacer(Modifier.width(rail))
                    AxisRescalerScreen(preloadedMap = sixteenByTen)
                }
            }
            waitForIdle()
            test()
        }

    private fun ComposeUiTest.bounds(tag: String) = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.sideBySide() = bounds("axis-output-x_root").left > bounds("axis-input-x_root").left + 100f

    /** The last breakpoint of a row is inside the window and not clipped by its plate. */
    private fun ComposeUiTest.showsWhole(row: String, count: Int): Boolean {
        val last = onNodeWithTag("${row}_cell_0_${count - 1}", useUnmergedTree = true).fetchSemanticsNode()
        return last.boundsInRoot.width >= last.size.width - 0.5f
    }

    private fun ComposeUiTest.assertEveryBreakpointShows() {
        for ((row, count) in rows) assertTrue(showsWhole(row, count), "$row clips its breakpoints")
    }

    @Test
    fun `16 breakpoints at 1440 px stand stacked and all show`() = onPage(1440) {
        assertTrue(!sideBySide(), "the rows do not fit half of this page")
        assertEveryBreakpointShows()
    }

    @Test
    fun `16 breakpoints at 2000 px all show`() = onPage(2000) {
        assertEveryBreakpointShows()
    }

    @Test
    fun `16 breakpoints at 1100 px stand stacked and scroll to the last`() = onPage(1100) {
        assertTrue(!sideBySide())
        onNodeWithTag("axis-input-x_cell_0_15", useUnmergedTree = true).performScrollTo()
        waitForIdle()
        assertTrue(showsWhole("axis-input-x", 16))
    }

    @Test
    fun `short axes stand side by side at 1440 px`() =
        runDesktopComposeUiTest(width = 1440, height = 1600) {
            val small = Map3d(arrayOf(10.0, 20.0, 30.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 2.0, 3.0), arrayOf(4.0, 5.0, 6.0)))
            setContent {
                Row {
                    Spacer(Modifier.width(rail))
                    AxisRescalerScreen(preloadedMap = small)
                }
            }
            waitForIdle()
            assertTrue(sideBySide())
        }

    /** The plates change places while a size is typed; the field typed into stays. */
    @Test
    fun `a size that moves the plates keeps the field being typed in`() =
        runDesktopComposeUiTest(width = 1440, height = 2400) {
            val wide = Map3d(
                Array(columns) { 100.0 + 100 * it },
                arrayOf(1000.0, 2000.0),
                Array(2) { row -> Array(columns) { column -> (row + column).toDouble() } },
            )
            setContent {
                Row {
                    Spacer(Modifier.width(rail))
                    AxisRescalerScreen(preloadedMap = wide)
                }
            }
            waitForIdle()
            assertTrue(!sideBySide())
            val field = hasSetTextAction() and hasTestTag("axis-input-cols")
            onNode(field).performClick()
            onNode(field).performTextReplacement("3")
            waitForIdle()
            assertTrue(sideBySide())
            onNode(field).assertIsFocused()
        }

    @Test
    fun `a 50 x 50 map of the car keeps the write button in view`() {
        val bin = RangeSyntheticBin()
        val load = bin.axis("x", 0x100, List(50) { 10 * (it + 1) })
        val rpm = bin.axis("y", 0x200, List(50) { 100 * (it + 1) })
        val large = bin.map("KFLARGE", 0x1000, load, rpm, List(50) { row -> List(50) { row + it } })
        val session = CarSession(
            context = CarContext.forPlatform(EcuPlatform.ME7),
            calibration = FakeCalibrationRepository(bin.calibration().copy(mapSource = bin.file)),
            binWriter = bin.gateway(),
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
        val viewModel = AxisRescalerViewModel(session)
        try {
            viewModel.pick(large)
            viewModel.edit { it.withNewAxis(RescalerAxis.X, List(50) { step -> 10.0 + 12 * step }) }
            for (width in listOf(1100, 1440, 2000)) {
                runDesktopComposeUiTest(width = width, height = 800) {
                    setContent {
                        CompositionLocalProvider(LocalCarSession provides session) {
                            Row {
                                Spacer(Modifier.width(rail))
                                AxisRescalerScreen(viewModel = viewModel)
                            }
                        }
                    }
                    waitForIdle()
                    val button = onNode(hasText("Write axes and", substring = true) and hasClickAction())
                    button.assertIsDisplayed()
                    assertTrue(button.fetchSemanticsNode().boundsInRoot.bottom <= 800f, "button below the window")
                }
            }
        } finally {
            viewModel.close()
            session.close()
        }
    }
}
