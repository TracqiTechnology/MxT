package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.screens.plsol.sensorsReadTo2100
import ui.screens.plsol.sensorsReadingTo2100
import ui.navigation.NavigationState
import kotlin.test.Test
import kotlin.test.assertEquals

/** Boost Request's sensor warning leads to Pressure Sensors and back, in the running app. */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class BoostRequestSensorReplayTest : ReplayTestBase() {

    @Test
    fun theWarningOpensPressureSensorsKeepsTheTypedBoostAndClearsWithALargerSensor() = PublicLog.only(emptyList()) {
        try {
            exercise()
        } catch (failure: Exception) {
            throw AssertionError(PublicLog.blank(failure.message ?: failure.javaClass.simpleName))
        } catch (failure: AssertionError) {
            throw AssertionError(PublicLog.blank(failure.message ?: "Boost Request sensor replay failed"))
        }
    }

    private fun exercise() {
        val tune = loadTune(
            EcuPlatform.MED17,
            PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
            PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
            "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { it.isNotEmpty() }, mapsReady = { it.isNotEmpty() },
        )
        val gateway = tune.fixture.binWriter
        val link = "plsol-open-pressure-sensors"
        val cell = "plsol-ds1-boost-cell-0-3"
        runReplayUiTest(size = Size(1440f, 940f)) {
            val nav = NavigationState()
            showCarApp(FakeFileChooser(), nav, fixture = tune.fixture)
            fun tables() = tune.fixture.calibration.state.value.tables
            // Sensors that read up to 2100 mbar, so that 2500 is past them and a 4 bar pair is not.
            gateway.writeBatchToDraft(tables().sensorsReadingTo2100())
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { tables().sensorsReadTo2100() }
            fun shown(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
            fun has(tag: String) = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
            fun openSensorsByTheLink() {
                onNodeWithTag(link).performClick()
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(hasText("Before the throttle")).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("step-${CalibrationStepId.PRESSURE_SENSORS.name}").assertIsSelected()
            }
            fun returnToTheRequest() {
                openStep(CalibrationStepId.BOOST_REQUEST)
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { has(cell) }
                assertEquals("2500", shown(cell), "The typed boost must still be there")
            }

            openStep(CalibrationStepId.BOOST_REQUEST)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { has(cell) }
            editCell(cell, "2500")
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { has(link) }

            openSensorsByTheLink()
            returnToTheRequest()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { has(link) }

            openSensorsByTheLink()
            val commits = gateway.commitCount.value
            onNodeWithTag("pressure-sensors-4-bar").performClick()
            waitForIdle()
            clickBandWrite("pressure-sensors-write-band")
            onNodeWithTag("write-confirm-yes").performClick()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                val state = tune.fixture.calibration.state.value
                gateway.commitCount.value == commits + 1 && state.readCommit == state.writeCommit
            }

            returnToTheRequest()
            waitForIdle()
            assertEquals(false, has(link), "A 4 bar pair reads past the typed boost")
            onNodeWithText("sensor limit", substring = true).assertDoesNotExist()
            onNode(hasClickAction() and hasAnyAncestor(hasTestTag("plsol-write-band")) and hasText("Write", substring = true))
                .assertIsEnabled()
        }
    }
}
