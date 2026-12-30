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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import domain.model.med17.PressureSensorConstant
import domain.model.med17.PressureSensorKey
import domain.model.med17.PressureSensorPosition
import domain.model.med17.resolvePressureSensors
import domain.model.med17.highestSensorReadingMbar
import ui.navigation.NavigationState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Boost Request's sensor warning holds over a visit to Pressure Sensors and goes with a larger sensor. */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class BoostRequestSensorReplayTest : ReplayTestBase() {

    @Test
    fun theWarningKeepsTheTypedBoostOverPressureSensorsAndClearsWithALargerSensor() = PublicLog.only(emptyList()) {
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
        val field = "plsol-ds1-boost"
        runReplayUiTest(size = Size(1440f, 940f)) {
            val nav = NavigationState()
            showCarApp(FakeFileChooser(), nav, fixture = tune.fixture)
            fun tables() = tune.fixture.calibration.state.value.tables
            // Sensors that read up to about 2100 mbar, so that 2500 is past them: every offset 900 hPa lower. The stored
            // limits stay, because Pressure Sensors does not write them.
            val sensors = resolvePressureSensors(tables(), tune.fixture.calibration.state.value.allTableDefinitions)
            val stockOffsets = PressureSensorPosition.entries.associateWith { position ->
                sensors.fields(position).single { it.key.constant == PressureSensorConstant.Offset }.value
            }
            gateway.writeBatchToDraft(assertNotNull(sensors.writes(stockOffsets.entries.associate { (position, offset) ->
                PressureSensorKey(position, PressureSensorConstant.Offset) to offset - 900.0
            })))
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { (highestSensorReadingMbar(tables()) ?: 0.0) < 2200.0 }
            fun shown(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().config
                .getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
            fun warned() = onAllNodes(hasText("sensor limit", substring = true)).fetchSemanticsNodes().isNotEmpty()
            fun has(tag: String) = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
            fun openSensors() {
                openStep(CalibrationStepId.PRESSURE_SENSORS)
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(hasText("Before the throttle")).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("step-${CalibrationStepId.PRESSURE_SENSORS.name}").assertIsSelected()
            }
            fun returnToTheRequest() {
                openStep(CalibrationStepId.BOOST_REQUEST)
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { has(field) }
                assertEquals("2500", shown(field), "The typed boost must still be there")
            }

            openStep(CalibrationStepId.BOOST_REQUEST)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { has(field) }
            onNodeWithTag(field).performScrollTo().performTextReplacement("2500")
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { warned() }

            openSensors()
            returnToTheRequest()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { warned() }

            openSensors()
            val commits = gateway.commitCount.value
            for ((position, offset) in stockOffsets) {
                val card = if (position == PressureSensorPosition.Manifold) "manifold" else "throttle"
                onNodeWithTag("pressure-sensors-$card-offset").performScrollTo()
                    .performTextReplacement(offset.toBigDecimal().toPlainString())
            }
            waitForIdle()
            clickBandWrite("pressure-sensors-write-band")
            onNodeWithTag("write-confirm-yes").performClick()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                val state = tune.fixture.calibration.state.value
                gateway.commitCount.value == commits + 1 && state.readCommit == state.writeCommit
            }

            returnToTheRequest()
            waitForIdle()
            assertEquals(false, warned(), "The sensors read past the typed boost again")
            onNodeWithText("sensor limit", substring = true).assertDoesNotExist()
            onNode(hasClickAction() and hasAnyAncestor(hasTestTag("plsol-write-band")) and hasText("Write", substring = true))
                .assertIsEnabled()
        }
    }
}
