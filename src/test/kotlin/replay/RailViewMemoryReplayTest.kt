package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.VE_MODEL
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import support.runReplayUiTest
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/** The rail opens a page on the view it was left on. Driven through the app's own rail and step tabs. */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class RailViewMemoryReplayTest {

    private val me7 = OptimizerW9.me7Pairs.single { it.label == "551M stock" }

    @Test
    fun `the rail opens a page on the view it was left on`() = session {
        openStep(BOOST_CONTROL)
        pick("ldrpid-view-1")
        openStep(VE_MODEL)
        pick("vemodel-view-kfpbrk")
        openStep(TORQUE_TIMING)
        pick("torque-timing-pill-kfzw")
        openStep(INJECTORS)

        openStep(BOOST_CONTROL)
        onNodeWithTag("ldrpid-view-1").assertIsSelected()
        openStep(VE_MODEL)
        onNodeWithTag("vemodel-view-kfpbrk").assertIsSelected()
        openStep(TORQUE_TIMING)
        onNodeWithTag("torque-timing-pill-kfzw").assertIsSelected()
    }

    private fun ComposeUiTest.pick(tag: String) {
        waitUntil("no $tag", timeoutMillis = 60_000) { onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(tag).assertIsSelected()
    }

    private fun session(test: ComposeUiTest.() -> Unit) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(me7.xdf), ReplayFixtures.file(me7.bin), family = me7.platform)
                    .also { session = it }
                applyProfile(me7)
                logs = OptimizerW9Interactions.logDirectory(me7.logs.map { ReplayFixtures.file(it) })
                OptimizerW9Interactions.openCarWithLogs(logs!!)
                val navigation = NavigationState(initialEcuPlatform = me7.platform, initialCarOpen = true)
                runReplayUiTest(size = Size(1600f, 1600f), testTimeout = 10.minutes) {
                    setContent { MxTAppWithCar(navigation, fixture = open.fixture) }
                    waitForIdle()
                    test()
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
}
