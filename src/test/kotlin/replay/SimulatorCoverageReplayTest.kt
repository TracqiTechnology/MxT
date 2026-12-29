package replay

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import data.model.EcuPlatform
import domain.model.simulator.plant.Stock551m
import org.junit.jupiter.api.Tag
import support.TestCarFixture
import support.runReplayUiTest
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Simulate lists what the simulated ECU read from each BIN, and marks the figures that rest on a default. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class SimulatorCoverageReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val csv = File("example/me7/kp/8D0907551M-20190711.csv")
    private val log = File("example/me7/logs/me7/log_typical_20200922_105012.csv")

    /** The car's definition: the XDF, or the same XDF without the tables titled [without]. */
    private fun definition(fixture: TestCarFixture, without: Set<String>): File {
        val text = xdf.readText(Charsets.ISO_8859_1)
        val kept = Regex("(?s)<(XDFTABLE|XDFCONSTANT)\\b.*?</\\1>").replace(text) { block ->
            if (Regex("<title>([^<]*)</title>").find(block.value)?.groupValues?.get(1) in without) "" else block.value
        }
        return File(fixture.root, "551m.xdf").apply { writeText(kept, Charsets.ISO_8859_1) }
    }

    /** The stock BIN with every KFDLULS cell at [raw]: at 1 all but the smallest overshoot is over the cut, at 255 none. */
    private fun cutAt(fixture: TestCarFixture, raw: Int): File {
        val z = Stock551m.definitions.first { it.tableName == "KFDLULS" }.zAxis
        val bytes = bin.readBytes()
        bytes.fill(raw.toByte(), z.address, z.address + z.rowCount * z.columnCount * z.sizeBits / 8)
        return File(fixture.root, "551m.bin").apply { writeBytes(bytes) }
    }

    private fun openSimulate(
        window: Size = Size(1800f, 2200f),
        dark: Boolean = true,
        csvOnly: Boolean = false,
        without: Set<String> = emptySet(),
        cutMargin: Int? = null,
        test: SkikoComposeUiTest.() -> Unit
    ) {
        val fixture = TestCarFixture()
        ReplayHarness.setActiveFixture(fixture)
        val opened = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = if (cutMargin != null) cutAt(fixture, cutMargin) else bin.copyTo(File(fixture.root, "551m.bin")),
            xdf = if (csvOnly) null else definition(fixture, without),
            winOlsCsv = if (csvOnly) csv.copyTo(File(fixture.root, "551m.csv")) else null,
            carName = "coverage"
        )
        fixture.controller.openRevision(0)
        fixture.awaitCalibrationState { it.tables.isNotEmpty() }
        fixture.logLibrary.import(opened.car, 0, listOf(log))

        runReplayUiTest(size = window, testTimeout = 5.minutes) {
            val navState = NavigationState().apply { syncOpen(hasCustomer = true, hasCar = true) }
            setContent {
                MxTTheme(darkTheme = dark) {
                    fixture.ProvideKoin { MxTApp(navState = navState) }
                }
            }
            waitForIdle()
            onNodeWithTag("rail-sub-Simulate").performClick()
            waitUntil("the simulated pull", timeoutMillis = 90_000) {
                onAllNodesWithTag("sim-coverage", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()
            test()
        }
    }

    private fun SkikoComposeUiTest.textsOf(tag: String): List<String> {
        fun collect(node: androidx.compose.ui.semantics.SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap { collect(it) }
        return collect(onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode())
    }

    private fun SkikoComposeUiTest.shows(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun SkikoComposeUiTest.openListByKeyboard() {
        onNodeWithTag("sim-coverage-toggle").performScrollTo().requestFocus()
        onNodeWithTag("sim-coverage-toggle").assertIsFocused()
        onNodeWithTag("sim-coverage-toggle").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    private val counts = Regex("(Base|Candidate): (\\d+) from the BIN · (\\d+) defaulted · (\\d+) not modelled")

    @Test
    fun `the list opens from the keyboard and its rows add up to the counts for each BIN`() = openSimulate {
        assertTrue(!shows("sim-coverage-list"))
        openListByKeyboard()

        val rows = onAllNodes(
            androidx.compose.ui.test.SemanticsMatcher("a coverage row") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("sim-coverage-row-") == true
            }, useUnmergedTree = true
        ).fetchSemanticsNodes().map { row -> textsOf(row.config[SemanticsProperties.TestTag]) }

        for ((tag, column) in listOf("sim-coverage-base" to 1, "sim-coverage-candidate" to 2)) {
            val (_, read, defaulted, notModelled) = counts.matchEntire(textsOf(tag).single())!!.destructured
            val sources = rows.map { it[column] }.filter { it != "—" }
            assertEquals(defaulted.toInt(), sources.count { it.startsWith("Default ") }, "$tag defaulted")
            assertEquals(notModelled.toInt(), sources.count { it.startsWith("Not modelled") }, "$tag not modelled")
            assertEquals(read.toInt(), sources.size - defaulted.toInt() - notModelled.toInt(), "$tag from the BIN")
            assertTrue(read.toInt() > 20, "$tag read $read")
        }
        // 8D0907551M-20190711.xdf: KFLDRQ2 at 0x1D8EE; it has no LDDIMXN.
        assertEquals(listOf("KFLDRQ2", "KFLDRQ2 · 0x1D8EE", "KFLDRQ2 · 0x1D8EE"), textsOf("sim-coverage-row-KFLDRQ2"))
        assertTrue(textsOf("sim-coverage-row-LDDIMXN")[1].startsWith("Default 0"))

        onNodeWithTag("sim-coverage-toggle").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertTrue(!shows("sim-coverage-list"))
    }

    @Test
    fun `a figure is marked only when something behind it was defaulted`() {
        openSimulate {
            // The 551M definition has no LDDIMXN, so boost always rests on a default; the fuel trims do not.
            assertTrue(shows("sim-default-mark-BOOST"))
            assertTrue(!shows("sim-default-mark-FUEL_TRIM"), "fuel trim marked on the whole definition")
        }
        openSimulate(without = setOf("TVUB")) {
            assertTrue(shows("sim-default-mark-FUEL_TRIM"), "fuel trim not marked without TVUB")
        }
    }

    private fun SkikoComposeUiTest.inPullPlate(tag: String) =
        onAllNodes(hasTestTag(tag) and hasAnyAncestor(hasTestTag("sim-pull")), useUnmergedTree = true).fetchSemanticsNodes()

    @Test
    fun `the pull chart carries the default mark of its boost`() {
        for (width in listOf(1100f, 2000f)) openSimulate(window = Size(width, 1600f), dark = false) {
            val mark = assertNotNull(inPullPlate("sim-default-mark-BOOST").singleOrNull(), "$width: no mark on the pull chart")
            val plate = onNodeWithTag("sim-pull").fetchSemanticsNode().boundsInRoot
            val at = mark.boundsInRoot
            assertTrue(at.width > 0f && at.height > 0f && at.left >= plate.left && at.right <= plate.right, "$width: $at in $plate")
        }
    }

    @Test
    fun `a run past KFDLULS shows on the pull chart that the cut acts and where it starts`() {
        openSimulate(cutMargin = 255) {
            assertTrue(inPullPlate("sim-overboost-cut").isEmpty(), "a cut no overshoot reaches is shown as acting")
        }
        openSimulate(cutMargin = 1) {
            val shown = textsOf("sim-overboost-cut").joinToString("|")
            assertTrue(Regex("Overboost cut from \\d{4} rpm.*").matches(shown), shown)
            assertEquals(1, inPullPlate("sim-overboost-cut").size)
        }
        openSimulate(window = Size(1100f, 1600f), dark = false, cutMargin = 1) {
            val plate = onNodeWithTag("sim-pull").fetchSemanticsNode().boundsInRoot
            val at = inPullPlate("sim-overboost-cut").single().boundsInRoot
            assertTrue(at.width > 0f && at.height > 0f && at.left >= plate.left && at.right <= plate.right, "$at in $plate")
        }
    }

    @Test
    fun `the exhaust temperature the car logged is not listed as estimated`() = openSimulate {
        openListByKeyboard()
        // log_typical_20200922_105012.csv has tabgm_w.
        assertTrue(!shows("sim-coverage-row-exhaust temperature"))
        assertTrue(shows("sim-coverage-row-KFLBTS"))
    }

    @Test
    fun `a CSV-only car opens Simulate and a map its CSV holds back says why`() = openSimulate(csvOnly = true) {
        openListByKeyboard()
        val row = textsOf("sim-coverage-row-KFZWWLNM")
        assertTrue("no CSV temperature axis offset" in row[1], "$row")
    }

    @Test
    fun `the inputs card and its list stay clear of the other cards at 1100, 1440 and 2000 in the light theme`() {
        for (width in listOf(1100f, 1440f, 2000f)) {
            openSimulate(window = Size(width, 1600f), dark = false) {
                fun bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val card = bounds("sim-coverage")
                assertTrue(card.left >= 0f && card.right <= width, "$width: $card")
                assertTrue(card.bottom <= bounds("sim-kpi-boost").top, "$width: the card runs into the figures")
                for (tag in listOf("sim-coverage-base", "sim-coverage-candidate", "sim-coverage-toggle")) {
                    val inner = bounds(tag)
                    assertTrue(inner.left >= card.left && inner.right <= card.right, "$width: $tag $inner outside $card")
                }

                openListByKeyboard()
                val listed = bounds("sim-coverage")
                val list = bounds("sim-coverage-list")
                assertTrue(list.left >= listed.left && list.right <= listed.right, "$width: $list outside $listed")
                // The list pushes the figures down; a figure scrolled out of the window has no height here.
                val boost = bounds("sim-kpi-boost")
                assertTrue(boost.height == 0f || boost.top >= listed.bottom, "$width: the list runs into the figures")
            }
        }
    }
}
