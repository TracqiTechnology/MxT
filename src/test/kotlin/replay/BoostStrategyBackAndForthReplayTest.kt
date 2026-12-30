package replay

import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import domain.model.optimizer.OptimizerCalculator
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertFeedForwardOffers
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.openView
import replay.OptimizerW9Interactions.selectBoostControlMode
import replay.OptimizerW9Interactions.writeFeedForwardKfldrlCheckedAgainstLogs
import support.runReplayUiTest
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Boost Control on a 551M whose KFLDIMX differs by engine speed: Feed-forward and back keeps what was typed and what
 * was left out of the write, and Feed-forward's KFLDRL is written as the logs ask.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class BoostStrategyBackAndForthReplayTest {

    @Test
    fun `551M takes Feed-forward on a KFLDIMX that differs by rpm and gives Bosch PID back as it was`() {
        val pair = OptimizerW9.me7Pairs.single { it.label == "551M stock" }
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = ReplayFixtures.file(pair.xdf)
                val open = DraftSessions.open(xdf, ReplayFixtures.file(pair.bin), family = pair.platform).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                val files = pair.logs.map(ReplayFixtures::file)
                val directory = OptimizerW9Interactions.logDirectory(files).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)

                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        val navigation = remember { NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true) }
                        MxTAppWithCar(navigation, fixture = open.fixture)
                    }
                    openStep(BOOST_CONTROL)
                    awaitAnalysis(pair.boostRows)
                    fun press(tag: String) = with(OptimizerW9Interactions) {
                        onNodeWithTag(tag).scrolledToIfScrollable().performClick()
                        waitForIdle()
                    }
                    fun cells(map: String): List<List<String>> {
                        openView(map)
                        waitUntil("Boost Control shows $map", timeoutMillis = 120_000) {
                            textUnder("ldrpid-${map.lowercase()}-calculated-cell-0-0") != null
                        }
                        val size = checkNotNull(open.fixture.findMap(domain.port.CalibrationMapSlot.valueOf(map))).second
                        return LdrpidW4Interactions.run {
                            cells("ldrpid-${map.lowercase()}-calculated", size.yAxis.size, size.xAxis.size)
                        }
                    }

                    // Under Bosch PID: a typed cell, and KFLDIMX left out of the write.
                    cells("KFLDRL")
                    ComposeInteractions.run { editCell("ldrpid-kfldrl-calculated-cell-0-1", "12.5") }
                    cells("KFLDIMX")
                    with(LdrpidW4Interactions) { awaitMapOffered("KFLDIMX") }
                    press("ldrpid-write-kfldimx-tick")
                    val boschDrl = cells("KFLDRL")
                    val boschImx = cells("KFLDIMX")

                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
                    assertFeedForwardOffers()
                    assertTrue(cells("KFLDRL") != boschDrl, "Feed-forward reads the logs its own way")

                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID)
                    assertEquals(boschDrl, cells("KFLDRL"), "KFLDRL, typed cell and all")
                    assertEquals(boschImx, cells("KFLDIMX"), "KFLDIMX")
                    val tick = onAllNodes(hasTestTag("ldrpid-write-kfldimx-tick")).fetchSemanticsNodes().single()
                    assertEquals(
                        androidx.compose.ui.state.ToggleableState.Off,
                        tick.config.getOrNull(SemanticsProperties.ToggleableState),
                        "KFLDIMX stays left out of the write"
                    )

                    selectBoostControlMode(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL)
                    cells("KFLDRL")
                    with(OptimizerW9Interactions) {
                        writeFeedForwardKfldrlCheckedAgainstLogs(open, "ME7", pair.label, xdf, ReplayFixtures.file(pair.bin), files)
                    }
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    private fun ComposeUiTest.textUnder(tag: String): String? = LdrpidW4Interactions.run { textUnder(tag) }
}
