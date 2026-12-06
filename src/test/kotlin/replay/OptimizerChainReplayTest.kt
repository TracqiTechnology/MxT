package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.assertKfldimxCells
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.exportSelected
import replay.OptimizerW9Interactions.loadLogDirectory
import replay.OptimizerW9Interactions.logDirectoryWithoutPvdg1
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.openTab
import replay.OptimizerW9Interactions.selectLink
import replay.OptimizerW9Interactions.uncheckExport
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.ChartSeries
import ui.components.ChartSeriesKey
import ui.components.LocalFileChooser
import ui.screens.optimizer.OptimizerScreen
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The Optimizer's Signal chain tab on real logs and BINs: the chain of each family, the load
 * reached against LDRXN, each link's share of rows OK, the kickers, the selected link's chart,
 * and the changes written into the BIN. Expected values and how they were derived are in
 * [OptimizerChain]; the writes' cell words are the hand-derived ones of [OptimizerW9].
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerChainReplayTest {

    @Test
    fun `551M chain, link cards, charts and the write of KFLDIMX into the draft`() {
        sessions(OptimizerW9.me7Pairs) { ReplayFixtures.file(it) }
    }

    @Test
    @RequiresPrivateTestData
    fun `404E chain with pvdg1_w, link cards, charts and the write of KFLDIMX into the draft`() {
        sessions(OptimizerW9.med17Pairs) { PrivateTestData.file(it) }
    }

    /** The same DS1 log without pvdg1_w: the chain's boost node and link say psrg_w. */
    @Test
    @RequiresPrivateTestData
    fun `404E chain without pvdg1_w names psrg_w`() {
        val pair = OptimizerW9.med17Pairs.first()
        val globalState = GlobalTestStateSnapshot.capture()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                session = ReplayHarness.open(PrivateTestData.file(pair.xdf), PrivateTestData.file(pair.bin))
                applyProfile(pair)
                val log = PrivateTestData.file(pair.logs.single { it.endsWith(OptimizerW9.PVDG1_LOG) })
                val directory = logDirectoryWithoutPvdg1(log).also { logs = it }
                val chooser = FakeFileChooser()
                runComposeUiTest(testTimeout = 5.minutes) {
                    setContent { CompositionLocalProvider(LocalFileChooser provides chooser) { OptimizerScreen() } }
                    waitForIdle()
                    loadLogDirectory(chooser, directory)
                    awaitAnalysis(OptimizerChain.MED17_PSRG.wotRows)
                    val problems = mutableListOf<String>()
                    chainProblems(OptimizerChain.MED17_PSRG, problems)
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                globalState.restore()
            }
        }
    }

    /** MED9 has the code's four links and the MAF check before any log is loaded; Motronic has no chain. */
    @Test
    fun `MED9 shows its chain without logs and Motronic says it has none`() {
        val globalState = GlobalTestStateSnapshot.capture()
        try {
            EcuPlatformPreference.platform = EcuPlatform.MED9
            runComposeUiTest {
                setContent { OptimizerScreen() }
                waitForIdle()
                assertEquals(OptimizerChain.ME7.nodes, nodes(), "MED9 chain nodes")
                for (link in listOf("TORQUE", "PLSOL", "BOOST", "VE")) assertExists("opt-chain-link-$link")
                assertEquals(
                    "Load a log directory to see how many WOT rows each link gets right.",
                    textOfTag("opt-chain-empty"), "MED9 empty state"
                )
                assertTrue(count("opt-chain-ok-TORQUE") == 0, "no % of rows OK before a log is loaded")
            }
            EcuPlatformPreference.platform = EcuPlatform.MOTRONIC
            runComposeUiTest {
                setContent { OptimizerScreen() }
                waitForIdle()
                assertEquals(OptimizerChain.MOTRONIC, textOfTag("opt-chain-unsupported"), "Motronic message")
                assertTrue(count("opt-chain-node-0") == 0, "Motronic must not show a chain")
                assertTrue(count("opt-chain-link-TORQUE") == 0, "Motronic must not show a link")
            }
        } finally {
            globalState.restore()
        }
    }

    // Plain tests over the BINs in scope (not a factory): scripts/verify-test-catches-bug
    // matches results by method name.
    private fun sessions(pairs: List<OptimizerW9.Pair>, file: (String) -> File) {
        val failures = pairs.mapNotNull { pair ->
            runCatching { session(pair, file) }.exceptionOrNull()?.let { pair.label to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (label, cause) -> "$label: ${cause.message}" }, failures.first().second
            )
        }
    }

    private fun session(pair: OptimizerW9.Pair, file: (String) -> File) {
        val expect = if (pair.platform == EcuPlatform.MED17) OptimizerChain.MED17_PVDG1 else OptimizerChain.ME7
        val globalState = GlobalTestStateSnapshot.capture()
        val snapshots = Files.createTempDirectory("mxt-chain").toFile()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val xdf = file(pair.xdf)
                val open = ReplayHarness.open(xdf, file(pair.bin)).also { session = it }
                assertTrue(open.xdfLoaded, "the app must load ${xdf.name}")
                applyProfile(pair)
                val stock = open.bytes()
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map(file)).also { logs = it }
                val chooser = FakeFileChooser()
                val generation = mutableStateOf(0)
                runComposeUiTest(testTimeout = 10.minutes) {
                    setContent {
                        CompositionLocalProvider(LocalFileChooser provides chooser) {
                            key(generation.value) { OptimizerScreen() }
                        }
                    }
                    waitForIdle()

                    // ── The chain before any log: its shape, no counts ──
                    assertEquals(expect.nodes.size, nodes().size, "nodes before a log is loaded")
                    assertTrue(count("opt-chain-ok-TORQUE") == 0, "no % of rows OK before a log is loaded")

                    // ── The chain on the logs ──
                    loadLogDirectory(chooser, directory)
                    awaitAnalysis(pair.wotRows)
                    val problems = mutableListOf<String>()
                    chainProblems(expect, problems)
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))

                    // ── Changes for the draft: what is offered, the refusal, the write ──
                    selectLink("BOOST")
                    assertFixAndChanges(pair, problems)
                    assertTrue(problems.isEmpty(), problems.joinToString("\n"))

                    val offered = offeredExports()
                    if (pair.platform == EcuPlatform.ME7) {
                        assertEquals(listOf("kfmiop", "kfmirl", "kfpbrk", "kfldimx"), offered, "maps offered")
                        uncheckExport("kfpbrk")
                    } else {
                        assertEquals(listOf("kfmiop", "kfmirl", "kfldimx"), offered, "maps offered")
                    }
                    val refusal = exportSelected(3)
                    val prefix = if (pair.platform == EcuPlatform.ME7) OptimizerW9.ME7_KFMIOP_REFUSAL else OptimizerW9.KFMIOP_REFUSAL
                    assertTrue(refusal.startsWith(prefix), "the refusal shows the writer's reason: $refusal")
                    assertTrue("outside 16-bit unsigned range" in refusal, "the refusal gives the u16 range: $refusal")
                    assertTrue(stock.contentEquals(open.bytes()), "a refused batch must leave the BIN byte-identical")

                    uncheckExport("kfmiop")
                    uncheckExport("kfmirl")
                    assertEquals(OptimizerW9.written(1), exportSelected(1), "status of the write of KFLDIMX")
                    val written = open.bytes()
                    val wrong = pair.cells.mapNotNull { cell ->
                        val at = OptimizerW9.cellAddress(pair, cell.row, cell.col)
                        val word = OptimizerW9.u16(written, at)
                        if (word == cell.raw8) null else "0x${at.toString(16)} (${cell.row},${cell.col}) holds $word, expected ${cell.raw8}"
                    }
                    assertTrue(wrong.isEmpty(), "KFLDIMX words after the write:\n${wrong.joinToString("\n")}")
                    val outside = ReplayOracles.changedOffsets(stock, written)
                        .filter { it !in pair.z until pair.z + OptimizerW9.Z_BYTES }
                    assertTrue(outside.isEmpty(), "the write changed ${outside.size} bytes outside KFLDIMX z")
                    assertTrue(ReplayOracles.changedOffsets(stock, written).isNotEmpty(), "the write changed nothing")

                    // ── The app re-parses the BIN and shows the written words ──
                    open.awaitShownMatchesDisk()
                    waitForIdle()
                    openTab("Boost Control")
                    assertKfldimxCells("Current KFLDIMX after the write", "opt-kfldimx-current", pair) { it.raw8 * OptimizerW9.Z_FACTOR }

                    // ── Reopen the written BIN in a fresh session ──
                    val copy = File(snapshots, "written-${File(pair.bin).name}").apply { writeBytes(written) }
                    open.close()
                    session = ReplayHarness.open(xdf, copy)
                    applyProfile(pair)
                    generation.value++
                    waitForIdle()
                    loadLogDirectory(chooser, directory)
                    awaitAnalysis(pair.wotRows)
                    openTab("Boost Control")
                    assertKfldimxCells("Current KFLDIMX, reopened", "opt-kfldimx-current", pair) { it.raw8 * OptimizerW9.Z_FACTOR }
                    assertTrue(written.contentEquals(session!!.bytes()), "reopening must not change the BIN")
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                snapshots.deleteRecursively()
                globalState.restore()
            }
        }
    }

    // ── What the Signal chain tab shows ─────────────────────────────────

    /** Opens the Signal chain tab and collects every difference from [expect] into [problems]. */
    private fun ComposeUiTest.chainProblems(expect: OptimizerChain.Expect, problems: MutableList<String>) {
        openTab("Signal chain")
        fun check(what: String, expected: Any?, actual: Any?) {
            if (expected != actual) problems += "${expect.label} $what: shows $actual, expected $expected"
        }
        check("headline", expect.headline, textOfTag("opt-chain-headline"))
        check("nodes", expect.nodes, nodes())
        check("Torque % of rows OK", "${expect.torquePercent} % of ${expect.torqueRows} rows OK", cardText("opt-chain-ok-TORQUE"))
        check("Boost % of rows OK", "${expect.boostPercent} % of ${expect.boostRows} rows OK", cardText("opt-chain-ok-BOOST"))

        // Torque is at 80 % or more: no kicker. Boost is below: the only MED17 link to fix is "Fix first".
        check("Torque kicker", null, cardText("opt-chain-kicker-TORQUE"))
        if (expect.nodes.contains("pvdg1_w") || expect.nodes.contains("psrg_w")) {
            check("Boost kicker", "Fix first", cardText("opt-chain-kicker-BOOST"))
            check("PLSOL card", 0, count("opt-chain-link-PLSOL"))
            check("VE card", 0, count("opt-chain-link-VE"))
            check("dashed steps", 2, count("opt-chain-adapted-1") + count("opt-chain-adapted-3"))
        } else {
            // ME7: Boost (7 %) is below 80 %, so it carries a kicker; one link is "Fix first".
            check("Boost has a kicker", true, cardText("opt-chain-kicker-BOOST") != null)
            val firsts = listOf("TORQUE", "PLSOL", "BOOST", "VE").count { cardText("opt-chain-kicker-$it") == "Fix first" }
            check("links marked Fix first", 1, firsts)
            check("first limit", expect.firstLimit, textOfTag("opt-chain-limit-0"))
        }

        selectLink("TORQUE")
        check("Torque finding", expect.torqueFinding, textOfTag("opt-link-finding"))
        plotProblems(expect, expect.torquePlots, problems)
        selectLink("BOOST")
        check("Boost finding", expect.boostFinding, textOfTag("opt-link-finding"))
        plotProblems(expect, expect.boostPlots, problems)
        if (expect.nodes.contains("pvdg1_w") || expect.nodes.contains("psrg_w")) {
            check("MED17 note", true, textOfTag("opt-chain-note")?.startsWith("Dashed steps are adapted by MED17 itself") == true)
        } else {
            val plsol = cardText("opt-chain-ok-PLSOL")
            check("PLSOL card shows a share", true, plsol != null && plsol.endsWith(" % of ${expect.wotRows} rows OK"))
            selectLink("PLSOL")
            check("PLSOL denominator", true, textOfTag("opt-link-finding")?.contains(" of ${expect.wotRows} WOT rows have a simulated pssol") == true)
            selectLink("VE")
            // The VE card's rows are those the VE model gives a load for (not hand-derived): "N of M ...", "No WOT row has ..." or nothing to check.
            val ve = textOfTag("opt-link-finding").orEmpty()
            val unchecked = ve.startsWith("No WOT row has a VE model load")
            check(
                "VE finding '$ve'", true,
                unchecked || ve.startsWith("No WOT row has a logged rl_w") ||
                    Regex("\\d+ of \\d+ WOT rows have a logged rl_w").containsMatchIn(ve)
            )
            // A link no row can be checked on says so, with no percent and no kicker.
            if (unchecked) {
                check("VE card without rows", "No rows to check", cardText("opt-chain-norows-VE"))
                check("VE percent", null, cardText("opt-chain-ok-VE"))
                check("VE kicker", null, cardText("opt-chain-kicker-VE"))
            }
        }
    }

    /** Every series of [plots] is on the selected link's chart with its hand-derived size, mean and a named point. */
    private fun ComposeUiTest.plotProblems(
        expect: OptimizerChain.Expect, plots: List<OptimizerChain.Plot>, problems: MutableList<String>
    ) {
        val shown = onAllNodes(SemanticsMatcher.keyIsDefined(ChartSeriesKey), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { it.config[ChartSeriesKey] }
        for (plot in plots) {
            val series: ChartSeries? = shown.firstOrNull { it.name == plot.name }
            if (series == null) {
                problems += "${expect.label}: no chart series '${plot.name}'; the charts draw ${shown.map { it.name }}"
                continue
            }
            if (series.points.size != plot.points) {
                problems += "${expect.label} '${plot.name}': ${series.points.size} points, expected ${plot.points}"
            }
            val mean = series.points.map { it.second }.average()
            if (plot.meanY != null && abs(mean - plot.meanY) > 0.0005) {
                problems += "${expect.label} '${plot.name}': mean ${"%.4f".format(mean)}, expected ${plot.meanY}"
            }
            plot.point?.let { (x, y) ->
                if (series.points.none { abs(it.first - x) < 1e-9 && abs(it.second - y) < 1e-9 }) {
                    problems += "${expect.label} '${plot.name}': no point ($x, $y)"
                }
            }
        }
    }

    /** The Boost link plate offers KFLDIMX as its fix, not KFLDRL; the Changes plate lists KFLDIMX with its cell count. */
    private fun ComposeUiTest.assertFixAndChanges(pair: OptimizerW9.Pair, problems: MutableList<String>) {
        val fix = textOfTag("opt-link-fix-KFLDIMX")
        if (fix == null || !fix.startsWith("KFLDIMX") || !fix.endsWith("% duty")) problems += "${pair.label}: Boost fix shows $fix"
        if (count("opt-link-fix-KFLDRL") != 0) problems += "${pair.label}: the Boost link offers a KFLDRL fix"
        if (textOfTag("opt-link-fixnote") != OptimizerW9.NO_KFLDRL_SUGGESTION) {
            problems += "${pair.label}: the KFLDRL refusal shows ${textOfTag("opt-link-fixnote")}"
        }
        if (count("opt-export-kfldimx") != 1) problems += "${pair.label}: Changes for draft does not offer KFLDIMX"
    }

    /** The text of a part of a link card: the card is one clickable node, so its parts live in the unmerged tree. */
    private fun ComposeUiTest.cardText(tag: String): String? =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun ComposeUiTest.nodes(): List<String> =
        (0..9).mapNotNull { textOfTag("opt-chain-node-$it") }

    private fun ComposeUiTest.count(tag: String): Int =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.assertExists(tag: String) {
        assertTrue(count(tag) >= 1, "no node tagged $tag")
    }
}
