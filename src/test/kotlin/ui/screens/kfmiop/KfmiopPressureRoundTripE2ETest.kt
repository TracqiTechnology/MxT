package ui.screens.kfmiop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import kotlin.test.Test
import kotlin.test.assertEquals
import domain.model.me7.withMapSensorRange
import support.nodeText
import support.runSkikoComposeUiTest
import ui.screens.me7.Me7TestBase
import ui.screens.med17.Med17ScreenTestBase
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingScreen

/** The pressure conversion is visible as the last load breakpoint of the editable grid. */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.assert5200MbarLoadBreakpoint(column: Int) {
    onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
    waitForIdle()
    // rl(5200 mbar) = (5200 * 1.016 - 71.175) * 0.096925 = 505.18% load.
    assertEquals(505.18, nodeText("kfmiop-shared-x_cell_0_$column").toDouble(), 0.04)
    onNodeWithTag("torque-timing-mode-charts").assertDoesNotExist()
}

@OptIn(ExperimentalTestApi::class)
class Med17KfmiopMaxLoadE2ETest : Med17ScreenTestBase() {
    @Test
    fun `typing Max Load on MED17 shows the new load breakpoint`() = runSkikoComposeUiTest(size = Size(1800f, 1400f)) {
        setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
        waitForIdle()
        val raw = replay.RawXdf(XDF_FILE)
        val bytes = stockBinCopy.readBytes()
        val iop = raw.tables.first { it.description.startsWith("KFMIOP ") }
        val target = replay.med17MaxLoadTarget(raw, iop, bytes, 1.10)
        onNodeWithTag("med17-max-load").performTextReplacement(target.toString())
        waitForIdle()
        assertEquals(target, nodeText("kfmiop-shared-x_cell_0_13").toDouble(), iop.otherAxis(bytes).oneCount(bytes) + 0.005)
        onNodeWithTag("torque-timing-mode-charts").assertDoesNotExist()
    }
}

@OptIn(ExperimentalTestApi::class)
class Me7KfmiopPressureRoundTripE2ETest : Me7TestBase() {
    @Test
    fun `the sensor range is read only and 5200 mbar shows the corresponding load breakpoint`() = runSkikoComposeUiTest(size = Size(1800f, 1400f)) {
        setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
        fixture.settings.updateHardware { it.withMapSensorRange(5200.0) }
        waitForIdle()
        assertEquals("5200", nodeText("kfmiop-target-map-pressure"))
        onNode(hasTestTag("kfmiop-target-map-pressure") and hasSetTextAction()).assertDoesNotExist()
        assert5200MbarLoadBreakpoint(10)
    }
}
