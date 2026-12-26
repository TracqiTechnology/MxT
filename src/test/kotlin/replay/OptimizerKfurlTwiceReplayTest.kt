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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import domain.model.optimizer.SignalChain
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.selectLink
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import ui.screens.vemodel.VeModelViewModel
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #253: the 551M XDF holds KFURL twice (both at 0x1BDCA, 6 cam rows x 10 rpm columns, u16: "..." at Bosch's
 * 0.3 / 65536 and "...2x value" at half of it). With none assigned in the car's setup nothing picks one: Signal
 * Chain says so, does not judge PLSOL or VE, and offers no KFPBRK, and VE Model says why it writes nothing. Setup
 * lists both tables; with the "2x value" one (right for the 5120 hPa BIN, see [OptimizerW9Interactions.assignKfurl])
 * assigned, the cards judge PLSOL and VE and KFPBRK is offered again.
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
    fun `551M with KFURL defined twice and none assigned says so, offers no KFPBRK, and Setup assigns one`() {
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

                    // ── Unassigned: PLSOL and VE are not judged, and KFPBRK is not offered ──
                    assertEquals("KFURL is defined twice and none is assigned", textOfTag("sc-kfurl-twice"))
                    assertEquals(1, count("sc-kfurl-twice-link"), "Open Setup")
                    assertEquals(SignalChain.KFURL_DEFINED_TWICE, cardText("sc-ok-PLSOL"), "PLSOL card")
                    assertEquals(SignalChain.KFURL_DEFINED_TWICE, cardText("sc-ok-VE"), "VE card")
                    assertEquals(emptyList(), offeredExports().filter { it in KFURL_MAPS }, "Signal Chain offers no filling map")
                    openStep(CalibrationStepId.VE_MODEL)
                    waitUntil(timeoutMillis = 120_000) {
                        screenText().contains(VeModelViewModel.KFURL_TWICE_REASON)
                    }
                    assertEquals(0, onAllNodes(veModelWrite).fetchSemanticsNodes().size, "VE Model writes none of them")
                    assertContentEquals(stock, open.bytes(), "nothing was written")

                    // ── Setup lists both tables ──
                    openRail("Setup")
                    onNodeWithTag("config-map-row-KFURL").performScrollTo()
                    assertTrue(
                        "Until then VE Model and Signal Chain do not offer KFURL, KFPRG or KFPBRK." in screenText(),
                        "Setup says what waits for the choice"
                    )
                    onNodeWithTag("config-map-select-KFURL").performScrollTo().performClick()
                    waitForIdle()
                    val items = allNodes("map-picker-item-KFURL").map { allText(it) }
                    assertEquals(2, items.size, "the picker lists the two KFURL tables, got $items")
                    assertTrue(items.all { "0x1BDCA" in it }, "both show the address: $items")
                    // #192: the plain table is Bosch's 0.3/65536 (0.00000457763671875), not the rounded 0.000005
                    assertEquals(1, items.count { "0.0000045776" in it }, "one is scaled 0.0000045776: $items")
                    assertEquals(1, items.count { "0.0000022888" in it }, "one is scaled 0.0000022888: $items")
                    onNode(
                        hasTestTag("map-picker-item-KFURL") and hasText("2x value", substring = true)
                    ).performClick()
                    waitForIdle()
                    onNodeWithTag("map-picker-set").performClick()
                    waitForIdle()
                    val assigned = checkNotNull(open.fixture.findMap(CalibrationMapSlot.KFURL)) { "Setup did not assign a KFURL" }
                    assertTrue(
                        assigned.first.zAxis.equation.startsWith("0.0000022888"),
                        "the assigned table is the 2x value one: ${assigned.first.zAxis.equation}"
                    )

                    // ── Assigned: no warning, PLSOL and VE judged, KFPBRK offered ──
                    openStep(CalibrationStepId.SIGNAL_CHAIN)
                    awaitAnalysis(pair.wotRows)
                    assertEquals(0, count("sc-kfurl-twice"), "no warning once a KFURL is assigned")
                    // KFPRG is listed twice too and waits for its own choice.
                    assertEquals(setOf("kfurl", "kfpbrk"), offeredExports().filter { it in KFURL_MAPS }.toSet(), "offered: ${offeredExports()}")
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
                    waitUntil("VE Model offers KFURL and KFPBRK", timeoutMillis = 120_000) {
                        veModelBand().let { "KFURL" in it && "KFPBRK" in it }
                    }
                    assertContentEquals(stock, open.bytes(), "nothing is written before the tuner asks")

                    // ── KFPRG, listed twice too, once it is named ──
                    val kfprg = open.fixture.tables.map { it.first }
                        .single { it.tableName == "KFPRG" && "1/2 value" in it.tableDescription }
                    open.fixture.selectMap(CalibrationMapSlot.KFPRG, kfprg)
                    waitUntil("VE Model offers KFPRG", timeoutMillis = 120_000) { "KFPRG" in veModelBand() }
                    openStep(CalibrationStepId.SIGNAL_CHAIN)
                    awaitAnalysis(pair.wotRows)
                    assertEquals(KFURL_MAPS, offeredExports().filter { it in KFURL_MAPS }.toSet(), "offered: ${offeredExports()}")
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
