package ui.screens.med17

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import support.runComposeUiTest
import support.runSkikoComposeUiTest
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.navigation.ToolsTab
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingScreen
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class Med17KfzwopScreenTest : Med17ScreenTestBase() {
    @Test
    fun profileResolvesKfzwopPreference() {
        val selected = assertNotNull(selectedMap(CalibrationMapSlot.KFZWOP))
        assertTrue(selected.first.tableName.contains(KFZWOP_TITLE, ignoreCase = true))
    }

    @Test
    fun torqueAndTimingDoesNotOfferKfzwopWithOrWithoutTheAssignment() = runComposeUiTest {
        setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFZWOP) }
        onNodeWithTag("torque-timing-pill-kfzwop").assertDoesNotExist()
        clearMap(CalibrationMapSlot.KFZWOP)
        waitForIdle()
        onNodeWithTag("torque-timing-pill-kfzwop").assertDoesNotExist()
        onNode(hasText("KFZWOP is not in this definition")).assertDoesNotExist()
    }

    @Test
    fun axisRescalerOpensTheKfzwopMapAtItsStoredAxesAndValues() = runSkikoComposeUiTest(size = Size(1440f, 1700f)) {
        val (definition, input) = assertNotNull(selectedMap(CalibrationMapSlot.KFZWOP))
        val decimals = DecimalFormatSymbols(Locale.ROOT)
        val cell = DecimalFormat("#.##", decimals).format(input.zAxis[0][0])
        val axis = DecimalFormat("0.00", decimals).format(input.xAxis[0])
        val nav = NavigationState().apply {
            syncEcuFamily(EcuPlatform.MED17)
            syncCar(checkNotNull(fixture.openCar).id)
            syncOpen(hasCustomer = true, hasCar = true)
            assertTrue(openStep(CalibrationStepId.TORQUE_TIMING, view = "KFZWOP"))
        }
        setFixtureContent { MxTApp(nav) }
        waitForIdle()

        onNodeWithTag("torque-timing-pill-kfmiop").assertIsDisplayed()
        onNodeWithTag("torque-timing-pill-kfzwop").assertDoesNotExist()
        runOnIdle { nav.navigateToTools(ToolsTab.AXIS_RESCALER) }

        onNodeWithTag("axis-car-map").performScrollTo().performClick()
        val tag = "map-picker-item-${definition.tableName}"
        onNodeWithTag("map-picker-list").performScrollToNode(hasTestTag(tag))
        onNodeWithTag(tag).performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()

        onNodeWithTag("axis-input-x_cell_0_0").assertTextEquals(axis)
        onNodeWithTag("axis-output-x_cell_0_0").assertTextEquals(axis)
        onNodeWithTag("axis-input-map-cell-0-0").assertTextEquals(cell)
        onNodeWithTag("axis-output-map-cell-0-0").assertTextEquals(cell)
        onNode(hasText("Write ", substring = true) and hasClickAction()).assertDoesNotExist()
        assertContentEquals(stockBinCopy.readBytes(), tempBinFile.readBytes())
    }
}
