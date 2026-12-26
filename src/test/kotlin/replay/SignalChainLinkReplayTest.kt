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
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.SIGNAL_CHAIN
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
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * Signal Chain's links open a page on the view they are about, whatever view was open there last, and what the tuner
 * typed on that page stays. The rail opens a page on its last view. Driven through the app's own rail and step tabs.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class SignalChainLinkReplayTest {

    private val me7 = OptimizerW9.me7Pairs.single { it.label == "551M stock" }

    @Test
    fun `each link on the 551M opens its view and keeps what was typed there`() =
        session(me7, me7.logs.map { ReplayFixtures.file(it) }, ReplayFixtures::file) {
            val target = "kfmiop-target-boost-pressure"
            openStep(TORQUE_TIMING)
            type(target, "1900")
            pick("torque-timing-pill-kfzw")
            followLink("sc-link-TORQUE")
            onNodeWithTag("torque-timing-pill-kfmiop").assertIsSelected()
            assertEquals("1900", text(target), "the typed target")

            val duty = "ldrpid-kfldrl-calculated-cell-12-5"
            openStep(BOOST_CONTROL)
            pick("ldrpid-view-1")
            awaitTag(duty)
            editCell(duty, "60.00")
            followLink("sc-link-BOOST")
            onNodeWithTag("ldrpid-view-0").assertIsSelected()
            pick("ldrpid-view-1")
            assertEquals("60", text(duty), "the typed duty")

            val kfpbrk = "vemodel-kfpbrk-calculated-cell-0-0"
            val kfurl = "vemodel-kfurl-calculated-cell-0-0"
            openStep(VE_MODEL)
            pick("vemodel-view-kfpbrk")
            awaitTag(kfpbrk)
            editCell(kfpbrk, "1.05")
            followLink("sc-link-PLSOL")
            onNodeWithTag("vemodel-view-kfurl").assertIsSelected()
            awaitTag(kfurl)
            editCell(kfurl, "0.11")
            followLink("sc-link-VE")
            onNodeWithTag("vemodel-view-kfpbrk").assertIsSelected()
            assertEquals("1.05", text(kfpbrk), "the typed KFPBRK")
            followLink("sc-link-PLSOL")
            assertEquals("0.11", text(kfurl), "the typed KFURL")
        }

    /** A copy of the logs with the wastegate held near full duty while boost stays short: the Turbo limit. */
    @Test
    fun `the turbo limit opens Boost Control on Measured`() {
        val directory = Files.createTempDirectory("mxt-turbo").toFile()
        try {
            val logs = me7.logs.map { fullDuty(ReplayFixtures.file(it), File(directory, File(it).name)) }
            session(me7, logs, ReplayFixtures::file) {
                openStep(BOOST_CONTROL)
                pick("ldrpid-view-1")
                openStep(SIGNAL_CHAIN)
                val link = limitLink("Turbo short")
                onNodeWithTag(link).performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("ldrpid-view-0").assertIsSelected()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `the rail opens a page on the view it was left on`() =
        session(me7, me7.logs.map { ReplayFixtures.file(it) }, ReplayFixtures::file) {
            openStep(BOOST_CONTROL)
            pick("ldrpid-view-1")
            openStep(VE_MODEL)
            pick("vemodel-view-kfpbrk")
            openStep(TORQUE_TIMING)
            pick("torque-timing-pill-kfzw")
            openStep(SIGNAL_CHAIN)

            openStep(BOOST_CONTROL)
            onNodeWithTag("ldrpid-view-1").assertIsSelected()
            openStep(VE_MODEL)
            onNodeWithTag("vemodel-view-kfpbrk").assertIsSelected()
            openStep(TORQUE_TIMING)
            onNodeWithTag("torque-timing-pill-kfzw").assertIsSelected()
        }

    @Test
    @RequiresPrivateTestData
    fun `each link on the 404E opens its view and keeps what was typed there`() {
        val pair = OptimizerW9.med17Pairs.first()
        session(pair, pair.logs.map { PrivateTestData.file(it) }, PrivateTestData::file) {
            val target = "kfmiop-target-boost-pressure"
            openStep(TORQUE_TIMING)
            type(target, "1900")
            pick("torque-timing-pill-kfzwop")
            followLink("sc-link-TORQUE")
            onNodeWithTag("torque-timing-pill-kfmiop").assertIsSelected()
            assertEquals("1900", text(target), "the typed target")

            openStep(BOOST_CONTROL)
            pick("ldrpid-view-1")
            followLink("sc-link-BOOST")
            onNodeWithTag("ldrpid-view-0").assertIsSelected()

            // PFI Share has one view; the direct injectors' limit leads there.
            openStep(SIGNAL_CHAIN)
            onNodeWithTag(limitLink("Direct injectors past")).performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("step-PFI_SHARE").assertIsSelected()
        }
    }

    private fun ComposeUiTest.pick(tag: String) {
        awaitTag(tag)
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(tag).assertIsSelected()
    }

    private fun ComposeUiTest.followLink(tag: String) {
        openStep(SIGNAL_CHAIN)
        awaitTag(tag)
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.type(tag: String, value: String) {
        awaitTag(tag)
        onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
        waitForIdle()
    }

    private fun ComposeUiTest.awaitTag(tag: String) = waitUntil("no $tag", timeoutMillis = 60_000) {
        onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    }

    /** The text a cell or field shows. */
    private fun ComposeUiTest.text(tag: String): String? {
        awaitTag(tag)
        val node = onAllNodes(hasTestTag(tag), useUnmergedTree = false).fetchSemanticsNodes().first()
        return node.config.getOrNull(SemanticsProperties.EditableText)?.text
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    }

    /** The tag of the link beside the limit whose words start with [message]. */
    private fun ComposeUiTest.limitLink(message: String): String {
        fun index() = (0 until 10).firstOrNull { index ->
            onAllNodes(hasTestTag("sc-limit-$index"), useUnmergedTree = true).fetchSemanticsNodes().any { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(message) }
            }
        }
        waitUntil("no limit \"$message\"", timeoutMillis = 60_000) { index() != null }
        return "sc-limit-${index()}-link"
    }

    private fun fullDuty(source: File, target: File): File {
        val lines = source.readLines(Charsets.ISO_8859_1)
        val header = lines.indexOfFirst { it.startsWith("TimeStamp,") }
        val column = lines[header].split(',').map { it.trim() }.indexOf("ldtvm")
        if (column < 0) return source.copyTo(target)
        target.writeText(
            lines.mapIndexed { index, line ->
                val cells = line.split(',')
                if (index <= header || cells.getOrNull(column)?.trim()?.toDoubleOrNull() == null) line
                else cells.toMutableList().also { it[column] = " 95.00000" }.joinToString(",")
            }.joinToString("\n"),
            Charsets.ISO_8859_1,
        )
        return target
    }

    private fun session(
        pair: OptimizerW9.Pair,
        logFiles: List<File>,
        file: (String) -> File,
        test: ComposeUiTest.() -> Unit,
    ) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(file(pair.xdf), file(pair.bin), family = pair.platform).also { session = it }
                applyProfile(pair)
                logs = OptimizerW9Interactions.logDirectory(logFiles)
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
