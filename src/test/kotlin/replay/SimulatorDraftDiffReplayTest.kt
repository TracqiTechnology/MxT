package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import replay.TunerSession404e.textUnder
import data.model.EcuPlatform
import data.project.CarContext
import di.ProvideCarScope
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import support.runReplayUiTest
import ui.screens.simulator.SimulatorScreen
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
class SimulatorDraftDiffReplayTest : ReplayTestBase() {
    @Test
    fun `What differs names every map in the draft write`() {
        val steps = mapOf(
            "KFVPDKSD" to 0.003053, "KFZW2" to 0.75, "KFZWOP2" to 0.75, "KFTARXZK" to 0.000030517578125,
            "LDRXNZK" to 0.023438, "KFPED_0_A" to 0.003052, "WDKUGDN" to 0.00152587890625,
        )
        val tune = loadTune(
            EcuPlatform.ME7,
            ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf"),
            ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin"),
            "/profiles/MBox.mxtprofile.json",
            xdfReady = { definitions -> definitions.map { it.tableName }.containsAll(steps.keys) },
            mapsReady = { maps -> maps.map { it.first.tableName }.containsAll(steps.keys) }
        )
        val fixture = tune.fixture
        val draft = assertNotNull(draftCar)
        // Increase the first stored cell of each public XDF table by one count.
        val edits = steps.map { (name, increment) ->
            val (definition, before) = assertNotNull(tune.findMap(name))
            val after = Map3d(before)
            after.zAxis[0][0] += increment
            definition to after
        }
        val beforeCommit = fixture.calibration.state.value.readCommit
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeBatchToDraft(edits))
        awaitFlow(fixture.calibration.state, "draft re-read") { it.readCommit > beforeCommit }
        val written = assertNotNull(fixture.drafts.changedMaps(draft.car, fixture.defs))
        assertEquals(steps.keys, written.toSet())

        runReplayUiTest(size = Size(1440f, 1400f), testTimeout = 2.minutes) {
            val context = CarContext.forCar(assertNotNull(fixture.openCar))
            setFixtureContent {
                MxTTheme { ProvideCarScope(context, "simulate-draft-diff") { SimulatorScreen() } }
            }
            waitForIdle()
            val shown = textUnder("sim-changed-maps")
            val missing = written.filter { "$it (" !in shown }
            assertTrue(missing.isEmpty(), "Missing draft maps: $missing. What differs: $shown")
        }
    }
}
