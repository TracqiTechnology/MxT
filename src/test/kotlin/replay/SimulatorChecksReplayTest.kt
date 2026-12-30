package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import data.model.EcuPlatform
import data.project.CarContext
import di.ProvideCarScope
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import support.runReplayUiTest
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import replay.TunerSession404e.textUnder
import ui.screens.simulator.SimulatorScreen
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
class SimulatorChecksReplayTest : ReplayTestBase() {
    private fun stock() = loadTune(
        EcuPlatform.ME7,
        ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf"),
        ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin"),
        "/profiles/MBox.mxtprofile.json",
        xdfReady = { definitions -> definitions.any { it.tableName == "KFLDIMX" } },
        mapsReady = { maps -> maps.any { it.first.tableName == "KFLDIMX" } }
    )

    @Test
    fun `a worst case opens by keyboard and restores the previous view without blocking the draft actions`() {
        val tune = stock()
        val fixture = tune.fixture
        val car = assertNotNull(fixture.openCar)
        val logs = listOf("20180722_131032", "20190105_094614", "20190623_172212", "20200922_105012").map {
            ReplayFixtures.file("example/me7/logs/me7/log_typical_$it.csv")
        }
        fixture.logLibrary.import(car, 0, logs)
        val (definition, before) = assertNotNull(tune.findMap("KFLDIMX"))
        val low = Map3d(before.xAxis, before.yAxis, Array(before.yAxis.size) { Array(before.xAxis.size) { 10.0 } })
        val priorRead = fixture.calibration.state.value.readCommit
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, low))
        awaitFlow(fixture.calibration.state, "KFLDIMX draft re-read") { it.readCommit > priorRead }

        runReplayUiTest(size = Size(1440f, 1320f), testTimeout = 2.minutes) {
            setFixtureContent {
                MxTApp(NavigationState().also { it.navigateToSimulate() })
            }
            waitForIdle()
            onNodeWithTag("sim-target-load-input").performScrollTo().performTextReplacement("230")
            onNodeWithTag("sim-iat-input").performScrollTo().performTextReplacement("32")
            onNodeWithTag("sim-baro-input").performScrollTo().performTextReplacement("960")
            onNodeWithTag("sim-gear-4").performScrollTo().performClick()
            onNodeWithTag("sim-tab-3").performScrollTo().performClick()
            waitUntil(timeoutMillis = 30_000) {
                onAllNodesWithTag("sim-check-i_term", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(textUnder("sim-checks-title").contains("Checks over 60 conditions", ignoreCase = true))
            fun field(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            val normalIat = field("sim-iat-input")
            val normalBaro = field("sim-baro-input")
            onNodeWithTag("draft-export").assertIsEnabled()
            onNodeWithTag("draft-finish").assertIsEnabled()

            onNodeWithTag("sim-check-i_term").performScrollTo().requestFocus().assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            onNodeWithTag("sim-tab-0").assertIsSelected()
            onNodeWithTag("sim-check-i_term").assertIsSelected()
            val worst = onNodeWithTag("sim-check-i_term").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertTrue(worst.contains("Beyond the logs"))
            assertTrue(field("sim-iat-input") != normalIat || field("sim-baro-input") != normalBaro)
            onNodeWithTag("draft-export").assertIsEnabled()
            onNodeWithTag("draft-finish").assertIsEnabled()

            onNodeWithTag("sim-check-i_term").performScrollTo().performClick()
            onNodeWithTag("sim-tab-3").assertIsSelected()
            assertEquals(normalIat, field("sim-iat-input"))
            assertEquals(normalBaro, field("sim-baro-input"))
            onNodeWithTag("sim-gear-4").assertIsSelected()
        }
    }

    @Test
    fun `the 551M torque monitor reports margin with no logs`() {
        val tune = stock()
        runReplayUiTest(size = Size(1440f, 1050f), testTimeout = 2.minutes) {
            val context = CarContext.forCar(assertNotNull(tune.fixture.openCar))
            setFixtureContent { MxTTheme { ProvideCarScope(context, "monitor-no-logs") { SimulatorScreen() } } }
            waitForIdle()
            assertTrue(textUnder("sim-plant-status").contains("No logs"))
            onNodeWithTag("sim-checks-pass").performScrollTo().performClick()
            assertTrue(textUnder("sim-check-torque_monitor").contains("points clear", ignoreCase = true))
        }
    }

    @Test
    fun `expected knock chip and table heading stay silent for unchanged BIN and flag Same lambda as logged when lambda shifts`() {
        val tune = stock()
        val fixture = tune.fixture
        val car = assertNotNull(fixture.openCar)
        val logs = ReplayFixtures.file("example/me7/logs/me7")
            .listFiles { f -> f.isFile && f.extension == "csv" }.orEmpty().sortedBy { it.name }
        fixture.logLibrary.import(car, 0, logs)

        runReplayUiTest(size = Size(1440f, 1320f), testTimeout = 2.minutes) {
            setFixtureContent {
                MxTApp(NavigationState().also { it.navigateToSimulate() })
            }
            waitForIdle()
            onNodeWithTag("sim-tab-3").performScrollTo().performClick()
            waitUntil(timeoutMillis = 30_000) {
                onAllNodesWithTag("sim-checks-running", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() &&
                    (onAllNodesWithTag("sim-check-knock", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() ||
                        onAllNodesWithTag("sim-checks-pass", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            }
            if (onAllNodesWithTag("sim-check-knock", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
                onNodeWithTag("sim-checks-pass").performScrollTo().performClick()
            }
            val unchangedChip = textUnder("sim-check-knock")
            val unchangedState = onNodeWithTag("sim-check-knock").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            val unchangedTable = textUnder("sim-knock-table")
            assertFalse("as logged" in unchangedChip, unchangedChip)
            assertFalse("as logged" in unchangedState, unchangedState)
            assertFalse("as logged" in unchangedTable, unchangedTable)

            onNodeWithTag("sim-inj-ratio-input").performScrollTo().performTextReplacement("0.85")
            waitUntil(timeoutMillis = 30_000) {
                "Same lambda as logged" in textUnder("sim-knock-table") &&
                    onAllNodesWithTag("sim-checks-running", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
            if (onAllNodesWithTag("sim-check-knock", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
                onNodeWithTag("sim-checks-pass").performScrollTo().performClick()
            }
            val shiftedChip = textUnder("sim-check-knock")
            val shiftedState = onNodeWithTag("sim-check-knock").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertTrue("Same lambda as logged" in shiftedChip, shiftedChip)
            assertTrue("Same lambda as logged" in shiftedState, shiftedState)
            assertTrue("Same lambda as logged" in textUnder("sim-knock-table"))
        }
    }
}
