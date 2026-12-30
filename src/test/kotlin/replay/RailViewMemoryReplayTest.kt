package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.VE_MODEL
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import replay.OptimizerW9Interactions.applyProfile
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** A page keeps its view and what was typed there while the car is open. Driven through the app's own rail and step tabs. */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class RailViewMemoryReplayTest {

    private val me7 = OptimizerW9.me7Pairs.single { it.label == "551M stock" }

    @Test
    fun `typed cells stay with the open car across views and steps`() = session {
        val target = "kfmiop-target-boost-pressure"
        openStep(TORQUE_TIMING)
        type(target, "1900")
        pick("torque-timing-pill-kfzw")

        val duty = "ldrpid-kfldrl-calculated-cell-12-5"
        openStep(BOOST_CONTROL)
        awaitTag(duty)
        editCell(duty, "60.00")
        pick("ldrpid-view-1")

        val kfpbrk = "vemodel-kfpbrk-calculated-cell-0-0"
        val kfurl = "vemodel-kfurl-calculated-cell-0-0"
        openStep(VE_MODEL)
        pick("vemodel-view-kfpbrk")
        awaitTag(kfpbrk)
        editCell(kfpbrk, "1.05")
        pick("vemodel-view-kfurl")
        awaitTag(kfurl)
        editCell(kfurl, "0.11")
        openStep(INJECTORS)

        openStep(TORQUE_TIMING)
        pick("torque-timing-pill-kfmiop")
        assertEquals("1900", text(target), "the typed target")
        openStep(BOOST_CONTROL)
        pick("ldrpid-view-0")
        assertEquals("60", text(duty), "the typed duty")
        openStep(VE_MODEL)
        assertEquals("0.11", text(kfurl), "the typed KFURL")
        pick("vemodel-view-kfpbrk")
        assertEquals("1.05", text(kfpbrk), "the typed KFPBRK")
    }

    @Test
    @RequiresPrivateTestData
    fun `a typed MED17 max load stays with the open car across steps`() =
        session(OptimizerW9.med17Pairs.first(), PrivateTestData::file) {
            val target = "med17-max-load"
            openStep(TORQUE_TIMING)
            type(target, "190")
            openStep(BOOST_CONTROL)
            openStep(TORQUE_TIMING)
            assertEquals("190", text(target), "the typed target")
        }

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
        awaitTag(tag)
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(tag).assertIsSelected()
    }

    private fun ComposeUiTest.type(tag: String, value: String) {
        awaitTag(tag)
        onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
        waitForIdle()
    }

    private fun ComposeUiTest.awaitTag(tag: String) =
        waitUntil("no $tag", timeoutMillis = 60_000) { onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }

    /** The text a cell or field shows. */
    private fun ComposeUiTest.text(tag: String): String? {
        awaitTag(tag)
        val node = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().first()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    }

    private fun session(
        pair: OptimizerW9.Pair = me7,
        file: (String) -> File = ReplayFixtures::file,
        test: ComposeUiTest.() -> Unit,
    ) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(file(pair.xdf), file(pair.bin), family = pair.platform).also { session = it }
                applyProfile(pair)
                logs = OptimizerW9Interactions.logDirectory(pair.logs.map { file(it) })
                OptimizerW9Interactions.openCarWithLogs(logs!!)
                val navigation = NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true)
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
