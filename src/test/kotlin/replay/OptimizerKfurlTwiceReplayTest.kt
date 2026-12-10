package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.parser.xdf.XdfParser
import data.preferences.kfurl.KfurlPreferences
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.selectLink
import support.GlobalTestStateSnapshot
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #253: the 551M XDF holds KFURL twice (both at 0x1BDCA, 6 cam rows x 10 rpm columns, u16: "..." scaled
 * 0.000005 * X and "...2x value" scaled 0.000003 * X). With none assigned in the car's setup the Optimizer does
 * not pick one. Every output that depends on the KFURL table says so (the notice above the tabs, the Details
 * warning, the VE Model and Calibration cards, the XDF patch's status, the HTML report), and KFPBRK, the one map
 * fitted through the KFURL model, is not offered anywhere. Setup lists both tables; with the "2x value" one
 * (right for the 5120 hPa BIN, see [OptimizerW9Interactions.assignKfurl]) assigned, the cards judge PLSOL and VE
 * and KFPBRK is offered again.
 *
 * Expected values: the PLSOL/VE numbers are the bound derived by hand in [OptimizerChain] ("551M, PLSOL and VE").
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerKfurlTwiceReplayTest {

    private companion object {
        val WINDOW = Size(1800f, 2400f)
        const val NOTICE = "opt-kfurl-twice"
    }

    @Test
    fun `551M with KFURL defined twice and none assigned says so on every tab, the patch and the report, and Setup assigns one`() {
        val pair = OptimizerW9.me7Pairs.single { "5120" in it.bin }
        val globalState = GlobalTestStateSnapshot.capture()
        var logs: File? = null
        var session: ReplaySession? = null
        val out = Files.createTempDirectory("mxt-kfurl-twice").toFile()
        try {
            OptimizerW9Interactions.withDefaultParameters {
                session = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                applyProfile(pair, assignKfurl = false)
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map { ReplayFixtures.file(it) }).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                val chooser = FakeFileChooser(
                    saveAnswers = listOf(
                        File(out, "unassigned.xdf"), File(out, "unassigned.html"),
                        File(out, "assigned.xdf"), File(out, "assigned.html")
                    )
                )
                runSkikoComposeUiTest(size = WINDOW, testTimeout = 20.minutes) {
                    setContent {
                        CompositionLocalProvider(
                            LocalClipboardManager provides InMemoryClipboard(),
                            LocalFileChooser provides chooser
                        ) { MxTAppWithCar(NavigationState()) }
                    }
                    waitForIdle()
                    useOpenCar(pair.platform)
                    openRail("Optimizer")
                    awaitAnalysis(pair.wotRows)

                    // ── Unassigned: every tab says KFURL is defined twice and KFPBRK is not offered ──
                    for (tab in listOf("Signal chain", "Details", "Boost Control", "VE Model", "Calibration", "Prediction", "Pulls", "Export")) {
                        openTab(tab)
                        val notice = textOfTag(NOTICE)
                        assertTrue(
                            notice != null && "defined twice" in notice && "Setup" in notice,
                            "$tab: the notice says KFURL is defined twice and where to assign one, got: $notice\n" +
                                "KFURL assigned: ${KfurlPreferences.getSelectedMap()?.first?.zAxis?.equation}\n${screenText().take(1500)}"
                        )
                    }
                    openTab("Signal chain")
                    assertTrue("kfpbrk" !in offeredExports(), "Signal chain offers KFPBRK: ${offeredExports()}")
                    openTab("Details")
                    assertTrue(
                        (0..9).filter { count("opt-warning-$it") > 0 }.map { tagText("opt-warning-$it") }.any { "defined twice" in it },
                        "Details lists the KFURL warning"
                    )
                    openTab("VE Model")
                    assertEquals(0, count("opt-kfpbrk-write"), "VE Model offers a KFPBRK write")
                    assertEquals(0, count("opt-kfpbrk-suggested-cell-0-0"), "VE Model shows a suggested KFPBRK")
                    assertTrue(
                        "defined twice" in tagText("opt-kfpbrk-suggested-reason"),
                        "the suggested column gives the KFURL reason: ${tagText("opt-kfpbrk-suggested-reason")}"
                    )
                    openTab("Calibration")
                    assertEquals(0, count("opt-cal-kfpbrk-suggested-cell-0-0"), "Calibration shows a KFPBRK card")
                    assertTrue(count("opt-cal-kfldimx-suggested-cell-0-0") == 1, "the other maps are still there")

                    openTab("Export")
                    val patch = exportAndRead("Export XDF Patch", "opt-export-reports-status")
                    assertTrue("KFURL" in patch && "defined twice" in patch, "the patch status names KFURL: $patch")
                    val patchNames = patchTitles(File(out, "unassigned.xdf"))
                    assertTrue(patchNames.isNotEmpty() && patchNames.any { it.startsWith("KFLDIMX") }, "the patch holds the other maps: $patchNames")
                    assertTrue(patchNames.none { it.startsWith("KFPBRK") }, "the patch holds KFPBRK: $patchNames")
                    exportAndRead("Export HTML Report", "opt-export-reports-status")
                    val report = File(out, "unassigned.html").readText()
                    assertTrue("KFURL is defined twice" in report, "the report says KFURL is defined twice")
                    assertTrue("<td>KFLDIMX</td>" in report, "the report's map rows are the other maps (control)")
                    assertTrue("<td>KFPBRK</td>" !in report, "the report lists a KFPBRK row")

                    // ── Setup lists both tables ──
                    openRail("Setup")
                    onNodeWithTag("config-map-row-KFURL").performScrollTo()
                    onNodeWithTag("config-map-select-KFURL").performScrollTo().performClick()
                    waitForIdle()
                    val items = allNodes("map-picker-item-KFURL").map { allText(it) }
                    assertEquals(2, items.size, "the picker lists the two KFURL tables, got $items")
                    assertTrue(items.all { "0x1BDCA" in it }, "both show the address: $items")
                    // #192: the plain table is Bosch's 0.3/65536 (0.00000457763671875), not the rounded 0.000005
                    assertEquals(1, items.count { "0.0000045776" in it }, "one is scaled 0.0000045776: $items")
                    assertEquals(1, items.count { "0.000003" in it }, "one is scaled 0.000003: $items")
                    onNode(
                        hasTestTag("map-picker-item-KFURL") and hasText("2x value", substring = true)
                    ).performClick()
                    waitForIdle()
                    onNodeWithTag("map-picker-set").performClick()
                    waitForIdle()
                    val assigned = checkNotNull(KfurlPreferences.getSelectedMap()) { "Setup did not assign a KFURL" }
                    assertTrue(
                        assigned.first.zAxis.equation.startsWith("0.000003"),
                        "the assigned table is the 2x value one: ${assigned.first.zAxis.equation}"
                    )

                    // ── Assigned: no notice, PLSOL and VE judged, KFPBRK offered and exported ──
                    openRail("Optimizer")
                    awaitAnalysis(pair.wotRows)
                    for (tab in listOf("Signal chain", "VE Model", "Export")) {
                        openTab(tab)
                        assertEquals(0, count(NOTICE), "$tab: no notice once a KFURL is assigned")
                    }
                    openTab("Signal chain")
                    assertTrue("kfpbrk" in offeredExports(), "KFPBRK is offered: ${offeredExports()}")
                    val rows = pair.wotRows
                    assertEquals("0 % of $rows rows OK", cardText("opt-chain-ok-PLSOL"), "PLSOL card")
                    assertEquals("0 % of $rows rows OK", cardText("opt-chain-ok-VE"), "VE card")
                    selectLink("PLSOL")
                    assertEquals(
                        "$rows of $rows WOT rows have a simulated pssol more than 30 mbar from the logged one.",
                        textOfTag("opt-link-finding"), "PLSOL finding"
                    )
                    selectLink("VE")
                    assertEquals(
                        "$rows of $rows WOT rows have a logged rl more than 3 % off the VE model's load.",
                        textOfTag("opt-link-finding"), "VE finding"
                    )
                    openTab("VE Model")
                    assertEquals(1, count("opt-kfpbrk-write"), "VE Model offers the KFPBRK write")
                    openTab("Export")
                    exportAndRead("Export XDF Patch", "opt-export-reports-status")
                    assertTrue(patchTitles(File(out, "assigned.xdf")).any { it.startsWith("KFPBRK") }, "the patch holds KFPBRK")
                    exportAndRead("Export HTML Report", "opt-export-reports-status")
                    val assignedReport = File(out, "assigned.html").readText()
                    assertTrue("<td>KFPBRK</td>" in assignedReport, "the report lists the KFPBRK row")
                    assertTrue("defined twice" !in assignedReport, "the report no longer says KFURL is defined twice")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                out.deleteRecursively()
                globalState.restore()
            }
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────

    /** Presses [button] and returns the status line [statusTag] shows once the export is done. */
    private fun ComposeUiTest.exportAndRead(button: String, statusTag: String): String {
        val before = if (count(statusTag) > 0) tagText(statusTag) else ""
        onNode(hasText(button) and hasClickAction()).performScrollTo().performClick()
        waitForIdle()
        waitUntil(timeoutMillis = 60_000) { count(statusTag) > 0 && tagText(statusTag) != before }
        return tagText(statusTag)
    }

    /** A tab of the Optimizer's strip: the rail has an entry of the same name (Calibration), which carries a tag. */
    private fun ComposeUiTest.openTab(title: String) {
        onNode(hasText(title) and hasClickAction() and SemanticsMatcher.keyNotDefined(SemanticsProperties.TestTag))
            .performScrollTo().performClick()
        waitForIdle()
    }

    private fun patchTitles(file: File): List<String> {
        assertTrue(file.exists(), "${file.name} was not written")
        return XdfParser.parseToList(ByteArrayInputStream(file.readBytes())).second.map { it.tableName }
    }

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
