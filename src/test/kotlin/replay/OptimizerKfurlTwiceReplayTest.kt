package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasText
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.selectLink
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * The two 551M pressure views describe the same storage. The 5120 BIN selects
 * the matching views, so Signal Chain and VE Model can use both without a Setup assignment.
 *
 * Expected values: the PLSOL/VE numbers are the bound derived by hand in [OptimizerChain] ("551M, PLSOL and VE").
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerKfurlTwiceReplayTest {

    private companion object {
        val WINDOW = Size(1800f, 2400f)
        val KFURL_MAPS = setOf("kfurl", "kfprg", "kfpbrk")
    }

    @Test
    fun `551M dual pressure views use detected scale without assignments and keep the proposals`() {
        val pair = OptimizerW9.me7Pairs.single { it.label == "551M nyet 5120" }
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair, assignKfurl = false)
                val stock = open.bytes()
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map { ReplayFixtures.file(it) }).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(size = WINDOW, testTimeout = 20.minutes) {
                    setContent {
                        CompositionLocalProvider(LocalClipboardManager provides InMemoryClipboard()) {
                            MxTAppWithCar(NavigationState(), fixture = open.fixture)
                        }
                    }
                    waitForIdle()
                    useOpenCar(pair.platform)
                    openStep(CalibrationStepId.SIGNAL_CHAIN)
                    awaitAnalysis(pair.wotRows)

                    assertFalse(CalibrationMapSlot.KFURL.storageKey in open.fixture.calibration.selectedMapAssignments())
                    assertEquals(0, count("sc-kfurl-twice"))
                    val visibleKfurl = open.fixture.tables.single { it.first.tableName == "KFURL" }.first
                    assertEquals(0x1BDCA, visibleKfurl.zAxis.address)
                    assertTrue(visibleKfurl.zAxis.equation.startsWith("0.0000022888"), visibleKfurl.zAxis.equation)
                    assertEquals(KFURL_MAPS, offeredExports().filter { it in KFURL_MAPS }.toSet())
                    assertEquals(OptimizerChain.ME7.plsolCard.replace("1488", "1,488"), cardText("sc-ok-PLSOL"), "PLSOL card")
                    assertEquals(OptimizerChain.ME7.veCard.replace("1488", "1,488"), cardText("sc-ok-VE"), "VE card")
                    selectLink("PLSOL")
                    assertEquals(OptimizerChain.ME7.plsolFinding, textOfTag("sc-finding"), "PLSOL finding")
                    selectLink("PLSOL")
                    selectLink("VE")
                    assertEquals(OptimizerChain.ME7.veFinding, textOfTag("sc-finding"), "VE finding")
                    openStep(CalibrationStepId.VE_MODEL)
                    waitUntil("VE Model offers its write", timeoutMillis = 120_000) {
                        onAllNodes(veModelWrite).fetchSemanticsNodes().isNotEmpty()
                    }
                    waitUntil("VE Model offers KFURL, KFPRG and KFPBRK", timeoutMillis = 120_000) {
                        veModelBand().let { "KFURL" in it && "KFPRG" in it && "KFPBRK" in it }
                    }
                    assertContentEquals(stock, open.bytes(), "nothing is written before the tuner asks")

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

    // ── helpers ──────────────────────────────────────────────────────────

    private fun ComposeUiTest.veModelBand(): String = allNodes("vemodel-write-band").joinToString(" ") { allText(it) }

    private val veModelWrite
        get() = hasText("Write", substring = true) and hasClickAction() and isEnabled() and
            hasAnyAncestor(hasTestTag("vemodel-write-band"))

    private fun ComposeUiTest.count(tag: String): Int =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.allNodes(tag: String): List<SemanticsNode> =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes()

    private fun allText(node: SemanticsNode): String =
        (node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.map(::allText))
            .filter { it.isNotBlank() }.joinToString(" ")

    private fun ComposeUiTest.cardText(tag: String): String? =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
}
