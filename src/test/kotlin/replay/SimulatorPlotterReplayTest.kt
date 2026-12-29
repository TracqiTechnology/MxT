package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import domain.port.BinWriteOutcome
import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import support.runReplayUiTest
import ui.components.MultiPaneTraceCountKey
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes

/** A run opened from Simulate, in the panes of the car's own logs. */
@OptIn(ExperimentalTestApi::class)
class SimulatorPlotterReplayTest : ReplayTestBase() {

    private fun SkikoComposeUiTest.press(tag: String) {
        runCatching { onNodeWithTag(tag).performScrollTo() }
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.count(tag: String) = onAllNodesWithTag(tag).fetchSemanticsNodes().size

    private fun SkikoComposeUiTest.traces(): Int =
        onNodeWithTag("plotter-chart-container", useUnmergedTree = true).fetchSemanticsNode()
            .config.getOrNull(MultiPaneTraceCountKey) ?: 0

    /** The channels ticked in the command bar's dropdown, which is open. */
    private fun SkikoComposeUiTest.ticked(): List<String> = onAllNodes(SemanticsMatcher("a ticked channel") {
        it.config.getOrNull(SemanticsProperties.TestTag).orEmpty().startsWith(ITEM) &&
            it.config.getOrNull(SemanticsProperties.ToggleableState) == androidx.compose.ui.state.ToggleableState.On
    }).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag].removePrefix(ITEM) }

    /** Ticks or unticks [channel] in the open dropdown, found through its filter. */
    private fun SkikoComposeUiTest.tick(channel: String) {
        onNodeWithTag("plotter-channel-dropdown-filter").performTextReplacement(channel)
        waitForIdle()
        press(ITEM + channel)
    }

    @Test
    fun `an opened run plots base and candidate beside a real pull of the same revision and stores nothing`() {
        val tune = loadTune(
            EcuPlatform.ME7,
            ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf"),
            ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin"),
            "/profiles/MBox.mxtprofile.json",
            xdfReady = { definitions -> definitions.any { it.tableName == "KFLDIMX" } },
            mapsReady = { maps -> maps.any { it.first.tableName == "KFLDIMX" } }
        )
        val fixture = tune.fixture
        val car = assertNotNull(fixture.openCar)
        fixture.logLibrary.import(car, 0, listOf(ReplayFixtures.file("example/me7/logs/me7/log_typical_20200922_105012.csv")))
        val (definition, before) = assertNotNull(tune.findMap("KFLDIMX"))
        val low = Map3d(before.xAxis, before.yAxis, Array(before.yAxis.size) { Array(before.xAxis.size) { 10.0 } })
        val priorRead = fixture.calibration.state.value.readCommit
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, low))
        awaitFlow(fixture.calibration.state, "KFLDIMX draft re-read") { it.readCommit > priorRead }
        fun stored() = fixture.logLibrary.list(car.id, 0).map { it.id to it.sha256 }
        val logsBefore = stored()

        val nav = NavigationState().also { it.navigateToSimulate() }
        runReplayUiTest(size = Size(1440f, 1320f), testTimeout = 4.minutes) {
            setFixtureContent { MxTApp(nav) }
            waitUntil(timeoutMillis = 60_000) { count("sim-open-plotter") == 1 }
            press("sim-open-plotter")

            waitUntil("both sides and the real log have pulls", timeoutMillis = 60_000) {
                count("plotter-log-row-sim:base") == 1 && count("plotter-log-row-sim:candidate") == 1 &&
                    count("plotter-chart-container") == 1 && traces() > 0
            }

            // One pane and nothing in it, then one signal at a time.
            while (count("plotter-remove-pane-1") == 1) press("plotter-remove-pane-1")
            press("plotter-channel-dropdown")
            ticked().forEach { press(ITEM + it) }
            assertEquals(0, traces())

            for (channel in listOf("pvdks_w", "ldtvm", "zwout", "lamsbg_w", "ti_b1")) {
                tick(channel)
                assertEquals(3, traces(), "$channel: the real, base and candidate pull")
                assertEquals(0, count("plotter-pane-header-1"), "$channel shares one pane")
                tick(channel)
                assertEquals(0, traces(), "$channel unticked")
            }

            tick("ldtvm")
            press("plotter-channel-dropdown")
            for (side in listOf("sim:base", "sim:candidate")) {
                press("plotter-log-row-$side")
                waitUntil("$side leaves the pane", timeoutMillis = 30_000) { traces() == 2 }
                press("plotter-log-row-$side")
                waitUntil("$side is back", timeoutMillis = 30_000) { traces() == 3 }
            }

            // The Plotter opened from the rail is the car's logs alone, and nothing was added to them.
            press("rail-sub-Simulate")
            press("rail-sub-Plotter")
            waitUntil(timeoutMillis = 30_000) { count("log-plotter-screen") == 1 }
            assertEquals(0, count("plotter-log-row-sim:base") + count("plotter-log-row-sim:candidate"))
            assertEquals(logsBefore, stored())
        }
    }

    private companion object {
        const val ITEM = "plotter-channel-dropdown-item-"
    }
}
