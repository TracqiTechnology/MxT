package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.onAncestors
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.assertGrid
import replay.AxisRescalerKfzwSession.axis
import replay.AxisRescalerKfzwSession.axisTexts
import replay.AxisRescalerKfzwSession.grid
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.table
import replay.ComposeInteractions.editCell
import replay.TunerSession404e.Expected
import replay.TunerSession404e.Variant
import replay.TunerSession404e.Window
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.assertClose
import replay.TunerSession404e.assertImage
import replay.TunerSession404e.awaitTag
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.fieldText
import replay.TunerSession404e.headers
import replay.TunerSession404e.listedSharers
import replay.TunerSession404e.sha256
import replay.TunerSession404e.showApp
import replay.TunerSession404e.textUnder
import support.RequiresPrivateTestData
import ui.navigation.NavigationState
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import support.runReplayUiTest

/**
 * The tuner's MED17 404E session in the real app: rescale
 * KFMIOP with Max Load and the KFMIRL that follows it, edit the KFZW load and RPM axes, then reopen the
 * BIN. Everything goes through the app shell and its real wiring; the XDF and BIN are loaded through
 * the file preferences and every write is followed by the app's own re-parse.
 *
 * Expected values come from [TunerSession404e] (derived without MxT code). After every write the
 * status line, the whole BIN image, and the re-parsed screen are checked.
 *
 * Quick scope runs 404E stock and 404E OTS stage-1; `-PsweepScope=full` runs all 22 MED17 404x pairs.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class TunerSession404eTest {

    private companion object {
        val QUICK = setOf("404E stock", "404E OTS stage-1")
        val SURFACE = Size(1800f, 2600f)
        const val LAST_RPM_CELL = "kfmirl-output-y_cell_0_15"

        val med17: List<BinPair> get() = BinSweepPairs.all.filter { it.platform == "MED17" && it.label.startsWith("404") }
        val quickPairs: List<BinPair> get() = med17.filter { it.label in QUICK }.also { assertEquals(2, it.size) }
        val sessionPairs: List<BinPair>
            get() = if (BinSweepPairs.full) med17.also { assertEquals(22, it.size, "MED17 404x pairs") } else quickPairs

        /** One count of KFMIOP torque and load, plus what rounding to the shown decimals can add. */
        const val SHOWN_TORQUE = 0.00152587890625 + 0.005
        const val SHOWN_LOAD = 0.0234375 + 0.005
    }

    private fun eachPair(pairs: List<BinPair>, session: (BinPair) -> Unit) {
        assertTrue(pairs.isNotEmpty(), "no BIN pair in scope")
        val failures = mutableListOf<String>()
        for (pair in pairs) {
            val started = System.currentTimeMillis()
            try {
                session(pair)
            } catch (e: org.opentest4j.TestAbortedException) {
                throw e
            } catch (e: Throwable) {
                failures += "$pair: ${e.message ?: e.toString()}"
            }
            println("$pair: ${(System.currentTimeMillis() - started) / 1000} s")
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${pairs.size} BIN pairs failed:\n" + failures.joinToString("\n"))
    }

    private fun app(test: ComposeUiTest.(Window) -> Unit) {
        val navState = NavigationState() // after the platform preference, which it reads once
        val window = Window()
        runReplayUiTest(size = SURFACE) {
            showApp(window, navState)
            test(window)
        }
    }

    // ── the session ───────────────────────────────────────────────────────

    @Test
    fun `KFMIOP, KFMIRL and KFZW are rescaled, written and read back after reopening`() =
        eachPair(sessionPairs) { session(it) }

    private fun session(pair: BinPair) {
        val variant = TunerSession404e.variantOf(pair)
        val expected = TunerSession404e.expectedOf(pair)
        TunerSession404e.session(pair) { s ->
            val stock = s.bytes()
            assertPremise(pair, variant, expected, stock)
            app { window ->
                openStep(CalibrationStepId.INJECTORS)
                // Write KFZW first and then verify the separate torque write preserves its axes.
                kfzwStep(pair, variant, expected, s, stock)
                val afterIop = kfmiopStep(pair, variant, window, s)
                kflmirlStep(pair, variant, afterIop)
            }
            val written = s.bytes()
            // The same car after a restart: the draft is open again and shows what was written
            DraftSessions.reopenSameCar(s)
            assertContentEquals(written, s.bytes(), "$pair: reopening the car must not change its draft")
            app { _ -> reopenStep(pair, variant, written) }
            TunerSession404e.reopened(pair, s.binFile) { app { _ -> reopenStep(pair, variant, written) } }
        }
    }

    private fun assertPremise(pair: BinPair, variant: Variant, expected: Expected, bin: ByteArray) {
        assertEquals(expected.iopBefore, sha256(TunerSession404e.iopBytes(variant, bin)), "$pair: KFMIOP bytes before")
        TunerSession404e.LITERALS[pair.label]?.let {
            assertContentEquals(it.xBefore, variant.iop.x.raws(bin), "$pair: KFMIOP load axis before")
            assertContentEquals(it.yBefore, variant.iop.y.raws(bin), "$pair: KFMIOP rpm axis before")
            assertContentEquals(it.zBefore, variant.iop.z.raws(bin), "$pair: KFMIOP torque before")
        }
        assertEquals(11093, variant.zw.x.raw(bin, 15), "$pair: KFZW load[15] (259.99 %)")
        assertEquals(28000, variant.zw.y.raw(bin, 19), "$pair: KFZW rpm[19] (7000)")
        assertContentEquals(variant.iop.y.raws(bin), variant.irl.y.raws(bin), "$pair: KFMIRL rpm axis equals KFMIOP's")
    }

    // ── KFMIOP ───────────────────────────────────────────────────────────

    private fun ComposeUiTest.openKfmiopWithTarget(pair: BinPair, variant: Variant, bin: ByteArray): Double {
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        assertEquals(variant.iop.z.bytes.first, ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFMIOP)?.first?.zAxis?.address, "KFMIOP selected")
        assertGrid("KFMIOP input", variant.iop.table(bin), grid("kfmiop-output", 16, 14))
        val raw = RawXdf(File(pair.xdfPath))
        val target = med17MaxLoadTarget(raw, raw.med17TorqueTable("KFMIOP"), bin, 1.10)
        typeMed17MaxLoad(target)
        return target
    }

    private fun ComposeUiTest.assertWritten(pair: BinPair) {
        val status = pageStatus()
        assertTrue(status.contains("Written successfully"), "$pair: '$status'")
    }

    private fun ComposeUiTest.kfmiopStep(pair: BinPair, variant: Variant, window: Window, session: ReplaySession): ByteArray {
        val raw = RawXdf(File(pair.xdfPath))
        val iop = raw.med17TorqueTable("KFMIOP")
        val pre = session.bytes()
        val target = openKfmiopWithTarget(pair, variant, pre)
        assertEquals(target, axisTexts("kfmiop-shared-x", 14).last().toDouble(), SHOWN_LOAD)
        assertTrue(onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isNotEmpty(), pageStatus())

        editCell("kfmiop-output-y_cell_0_15", "9000")
        val shownZ = grid("kfmiop-output", 16, 14)
        val shownX = axisTexts("kfmiop-shared-x", 14)
        val extendedColumns = shownX.count { it.toDouble() > variant.iop.x.decode(pre).last() }
        assertEquals(14 + 15 * extendedColumns, dashedCells("kfmiop-output"), "$pair: cells beyond the original load or RPM edge")

        val kfmiop = session.fixture.findMap(CalibrationMapSlot.KFMIOP)!!.first
        val kfmirl = session.fixture.findMap(CalibrationMapSlot.KFMIRL)!!.first
        assertEquals(variant.irl.z.bytes.first, kfmirl.zAxis.address, "$pair: KFMIRL selected")
        openSmallKflmirl(window)
        assertWriteButtonOnScreen()
        clickPageWrite()
        confirmMed17TorqueWrite(raw, target) { session.bytes() }
        window.large()
        waitForIdle()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        val after = session.bytes()
        val rpm = variant.irl.y.raws(pre).also { it[15] = 36000 }
        assertContentEquals(rpm, variant.irl.y.raws(after), "$pair: KFMIRL RPM follows KFMIOP")
        TunerSession404e.inverseViolation(variant, after)?.let { fail("$pair: $it") }
        assertUnreachableKflmirlCells(pair, variant, pre, after)

        for ((r, row) in variant.iop.rows(after).withIndex()) {
            assertClose("$pair: KFMIOP (Rescaled) row $r", row, shownZ[r], SHOWN_TORQUE)
        }
        assertClose("$pair: rescaled load axis", variant.iop.x.decode(after), shownX, SHOWN_LOAD)
        session.awaitShownMatchesDisk(listOf(kfmiop, kfmirl))
        waitForIdle()
        assertKflmiopInput("$pair after re-parse", variant, after)
        assertMed17MaxLoadShown(iop, after)
        return after
    }

    private fun ComposeUiTest.assertKflmiopInput(what: String, variant: Variant, image: ByteArray) {
        assertGrid("$what: KFMIOP input", variant.iop.table(image), grid("kfmiop-output", 16, 14))
        assertEquals(variant.iop.x.decode(image).map(::table), headers("kfmiop-output-x-", 14), "$what: load axis")
        assertEquals(variant.iop.y.decode(image).map(::table), headers("kfmiop-output-y-", 16), "$what: rpm axis")
    }

    // ── KFMIRL ───────────────────────────────────────────────────────────

    /** Opens KFMIRL in a 1024 x 768 window with a 1.15 font scale. */
    private fun ComposeUiTest.openSmallKflmirl(window: Window) {
        window.small()
        waitForIdle()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
    }

    private fun ComposeUiTest.assertWriteButtonOnScreen() {
        val host = onNodeWithTag(TunerSession404e.HOST_TAG).fetchSemanticsNode().boundsInRoot
        val node = pageWriteButton().fetchSemanticsNode()
        val shown = node.boundsInRoot
        assertTrue(
            shown.width > 0 && shown.height > 0 && shown.width >= node.size.width && shown.height >= node.size.height &&
                shown.left >= host.left && shown.top >= host.top && shown.right <= host.right && shown.bottom <= host.bottom,
            "The write button must be fully visible in the 1024x768 window: visible bounds $shown, " +
                "laid out ${node.size}, window $host"
        )
        assertTrue(
            onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isNotEmpty(),
            "The write button must be enabled"
        )
    }

    /** KFMIRL went into the file with KFMIOP ([expectedTorque] checks its bytes): the page shows it, and nothing is left to do. */
    private fun ComposeUiTest.kflmirlStep(pair: BinPair, variant: Variant, image: ByteArray) {
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
        assertKflmirlAxes("$pair after re-parse", variant, image)
        assertGrid("$pair: just-written KFMIRL", variant.irl.table(image), grid("kfmirl-calculated", 16, 14))
    }

    /**
     * Column 0 is kept. Above the reachable torque, the file's request stays within the new Max Load
     * and follows the largest filling already calculated for the row.
     */
    private fun assertUnreachableKflmirlCells(pair: BinPair, variant: Variant, pre: ByteArray, after: ByteArray) {
        val loads = variant.iop.rows(after)
        val iopRpm = variant.iop.y.decode(after)
        val torques = variant.irl.x.decode(after)
        val rpms = variant.irl.y.decode(after)
        val ceiling = variant.iop.x.decode(after).last()
        val irlStep = variant.irl.z.scale
        val ceilingWord = kotlin.math.floor(ceiling / irlStep + 1e-8).toInt()
        for (r in 0 until 16) {
            assertEquals(variant.irl.z.raw(pre, r * 14), variant.irl.z.raw(after, r * 14), "$pair: KFMIRL[$r][0]")
            val i = (0 until 15).last { iopRpm[it] <= rpms[r] }
            val f = (rpms[r] - iopRpm[i]) / (iopRpm[i + 1] - iopRpm[i])
            val reachable = (0 until 14).maxOf { loads[i][it] + (loads[i + 1][it] - loads[i][it]) * f }
            for (j in 1 until 14) {
                if (torques[j] <= reachable + 0.0016) continue
                val kept = variant.irl.z.raw(pre, r * 14 + j)
                val rowSoFar = (1 until j).maxOfOrNull { variant.irl.z.raw(after, r * 14 + it) } ?: 0
                assertTrue(maxOf(minOf(kept, ceilingWord), rowSoFar) == variant.irl.z.raw(after, r * 14 + j),
                    "unreachable KFMIRL request at row $r, column $j")
            }
        }
    }

    private fun ComposeUiTest.assertKflmirlAxes(what: String, variant: Variant, image: ByteArray) {
        assertEquals(variant.irl.x.decode(image).map(::table), headers("kfmirl-calculated-x-", 14), "$what: torque axis")
        assertEquals(variant.irl.y.decode(image).map(::table), headers("kfmirl-calculated-y-", 16), "$what: rpm axis")
    }

    // ── KFZW ──────────────────────────────────────────────────────────────

    /**
     * Selects KFZW in the Configuration picker where the profile leaves it Undefined, and comes back to
     * Calibration. Added with the fix for the name-prefix match, which used to fill the slot with that table.
     */
    private fun ComposeUiTest.selectKfzwTheProfileLeaves(variant: Variant) {
        if (!variant.profileLeavesKfzw || ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFZW) != null) return
        openRail("Setup")
        onNodeWithTag("config-map-select-KFZW").performScrollTo().performClick()
        waitForIdle()
        onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(variant.zwTitle)
        waitForIdle()
        onAllNodes(hasTestTag("map-picker-item-${variant.zwTitle}"))[0].performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
        openStep(CalibrationStepId.INJECTORS)
    }

    private fun ComposeUiTest.openKfzw(variant: Variant, image: ByteArray, what: String) {
        selectKfzwTheProfileLeaves(variant)
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        val selected = ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFZW)?.first ?: fail("$what: no KFZW selected")
        assertEquals(variant.zwTitle, selected.tableName, "$what: KFZW map")
        assertEquals(variant.zw.z.bytes.first, selected.zAxis.address, "$what: KFZW storage")
        assertTrue(allTexts().contains(variant.zwTitle), "$what: the screen names '${variant.zwTitle}'")
        assertKfzwInput(what, variant, image)
    }

    private fun ComposeUiTest.assertKfzwInput(what: String, variant: Variant, image: ByteArray) {
        assertGrid("$what: KFZW input", variant.zw.table(image), grid("kfzw-calculated", 20, 16))
        assertEquals(variant.zw.x.decode(image).map(::axis), axisTexts("kfzw-input-x", 16), "$what: KFZW load axis")
        assertEquals(variant.zw.y.decode(image).map(::axis), axisTexts("kfzw-output-y", 20), "$what: KFZW rpm axis")
    }

    private fun ComposeUiTest.dashedCells(prefix: String): Int = onAllNodes(
        androidx.compose.ui.test.SemanticsMatcher.expectValue(ui.components.MapCellDashedKey, true) and
            androidx.compose.ui.test.SemanticsMatcher("$prefix cells") { node ->
                node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("$prefix-cell-") == true
            },
        useUnmergedTree = true,
    ).fetchSemanticsNodes().size

    private fun ComposeUiTest.kfzwStep(pair: BinPair, variant: Variant, expected: Expected, s: ReplaySession, pre: ByteArray) {
        openKfzw(variant, pre, "$pair before the rescale")
        onNodeWithTag("kfzw-sync-x-reference").assertDoesNotExist()
        editCell("kfzw-input-x_cell_0_15", "475")
        assertEquals(20, dashedCells("kfzw-calculated"))
        editCell("kfzw-output-y_cell_0_19", "9000")
        assertEquals(35, dashedCells("kfzw-calculated"))

        val after = TunerSession404e.kfzwWritten(variant, expected, pre, File(pair.xdfPath))
        val calculated = grid("kfzw-calculated", 20, 16)
        val onDisk = variant.zw.rows(after)
        for (r in 0 until 20) {
            // Columns 0..14 are copied; column 15 is extrapolated and stored on the 0.75 degree grid below it.
            assertEquals(onDisk[r].take(15).map(::table), calculated[r].take(15), "$pair: calculated KFZW row $r")
            assertClose("$pair: calculated KFZW[$r][15]", doubleArrayOf(onDisk[r][15]), listOf(calculated[r][15]), 0.755)
        }

        val kfzw = s.fixture.findMap(CalibrationMapSlot.KFZW)!!.first
        clickPageWrite()
        val sharers = listedSharers()
        confirm("Write anyway")
        assertWritten(pair)
        assertImage("$pair after the KFZW write", after, s.bytes())
        TunerSession404e.assertKfzwSharers(variant, File(pair.xdfPath), pre, sharers)

        s.awaitShownMatchesDisk(listOf(kfzw))
        waitForIdle()
        assertKfzwInput("$pair after re-parse", variant, after)
        assertEquals("475.01", axisTexts("kfzw-input-x", 16)[15], "$pair: 475 reads back as the nearest count")
    }

    // ── reopen ────────────────────────────────────────────────────────────

    private fun ComposeUiTest.reopenStep(pair: BinPair, variant: Variant, written: ByteArray) {
        val what = "$pair after reopening"
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        assertKflmiopInput(what, variant, written)
        assertMed17MaxLoadShown(RawXdf(File(pair.xdfPath)).med17TorqueTable("KFMIOP"), written)

        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
        assertKflmirlAxes(what, variant, written)
        val file = checkNotNull(ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFMIRL)).second
        val proposal = grid("kfmirl-calculated", 16, 14)
        for ((r, row) in variant.irl.rows(written).withIndex()) {
            assertContentEquals(row.toTypedArray(), file.zAxis[r], "$what: stored KFMIRL row $r")
            assertClose("$what: KFMIRL proposal row $r", row, proposal[r], SHOWN_LOAD)
        }
        pageWriteButton().assertDoesNotExist()

        openKfzw(variant, written, what)
    }

    @Test
    fun `stored Max Load is shown when opening an existing file`() = eachPair(quickPairs) { pair ->
        val variant = TunerSession404e.variantOf(pair)
        val raw = RawXdf(File(pair.xdfPath))
        TunerSession404e.session(pair) { session ->
            val image = session.bytes()
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                assertKflmiopInput("$pair", variant, image)
                assertMed17MaxLoadShown(raw.med17TorqueTable("KFMIOP"), image)
            }
        }
    }

    @Test
    fun `KFMIOP opens on a blank map and refuses to scale it`() = eachPair(quickPairs) { pair ->
        val variant = TunerSession404e.variantOf(pair)
        TunerSession404e.session(pair) { session ->
            val blank = session.bytes()
            variant.iop.x.put(blank, IntArray(14))
            variant.iop.z.put(blank, IntArray(224))
            val file = File(session.binFile.parentFile, "blank-kfmiop.bin").apply { writeBytes(blank) }
            TunerSession404e.reopened(pair, file) { reopened ->
                app {
                    openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                    assertKflmiopInput("$pair", variant, blank)
                    assertEquals("", fieldText("med17-max-load"))
                    assertEquals(emptyList(), allTexts().filter { it.contains("exceeds the maximum") })
                    typeMed17MaxLoad(300.0)
                    assertTrue("Max Load must be a finite positive percentage" in pageStatus(), pageStatus())
                    assertTrue(onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isEmpty())
                }
                assertEquals(sha256(blank), sha256(reopened.bytes()), "$pair: the BIN is left alone")
            }
        }
    }

    // ── focused: the KFZW notice (D2) ─────────────────────────────────────

    @Test
    fun `the KFZW screen dashes every cell past its stock axes`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            TunerSession404e.session(pair) { s ->
                val pre = s.bytes()
                app {
                    openStep(CalibrationStepId.INJECTORS)
                    openKfzw(variant, pre, "$pair")
                    assertEquals(0, dashedCells("kfzw-calculated"), "$pair: stock axes")
                    editCell("kfzw-input-x_cell_0_15", "475")
                    assertEquals(20, dashedCells("kfzw-calculated"))
                    editCell("kfzw-output-y_cell_0_19", "9000")
                    assertEquals(35, dashedCells("kfzw-calculated"))
                    editCell("kfzw-input-x_cell_0_15", "259.9921875") // 11093 counts, the stock breakpoint
                    assertEquals(16, dashedCells("kfzw-calculated"))
                }
            }
        }

    // ── focused: the KFMIRL layout ───────────────────────────────────────

    @Test
    fun `the write button of the KFMIRL view is usable in a 1024 by 768 window with a larger font`() {
        val pair = quickPairs.first { it.label == "404E stock" }
        val variant = TunerSession404e.variantOf(pair)
        TunerSession404e.session(pair) { s ->
            val pre = s.bytes()
            app { window ->
                openStep(CalibrationStepId.INJECTORS)
                val target = openKfmiopWithTarget(pair, variant, pre)
                openSmallKflmirl(window)
                assertWriteButtonOnScreen()
                clickPageWrite()
                confirmMed17TorqueWrite(RawXdf(File(pair.xdfPath)), target) { s.bytes() }
            }
        }
    }

    // ── errors are results ────────────────────────────────────────────────

    @Test
    fun `KFMIOP torque one count above the maximum is written at the maximum`() = eachPair(quickPairs) { pair ->
        val raw = RawXdf(File(pair.xdfPath))
        val torque = raw.med17TorqueTable("KFMIOP")
        TunerSession404e.session(pair) { session ->
            val before = session.bytes()
            val boundary = raw.med17TorqueBoundary(before, 0.0..1.0)
            app {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                typeMed17MaxLoad(boundary.target)
                assertTrue(allTexts().any { "${boundary.cells.size} cell" in it && "16-bit maximum" in it }, pageStatus())
                clickPageWrite()
                confirmMed17TorqueWrite(raw, boundary.target) { session.bytes() }
                val after = session.bytes()
                for (cell in boundary.cells) assertEquals(torque.z.largest(), torque.z.values(after)[cell.row][cell.column])
                TunerSession404e.inverseViolation(TunerSession404e.variantOf(pair), after)?.let { fail(it) }
            }
        }
    }

    @Test
    fun `KFMIOP refusals name all cells above the storage range and leave the BIN untouched`() = eachPair(quickPairs) { pair ->
        val raw = RawXdf(File(pair.xdfPath))
        TunerSession404e.session(pair) { session ->
            val before = session.bytes()
            for (counts in listOf(2.0..25.0, 30.0..200.0)) {
                val boundary = raw.med17TorqueBoundary(before, counts)
                app {
                    openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                    typeMed17MaxLoad(boundary.target)
                    val status = pageStatus()
                    assertTrue("exceeds the maximum encodable" in status && "Reduce Max Load" in status, status)
                    assertTrue("in ${boundary.cells.size} cell(s)" in status, status)
                    for (cell in boundary.cells) assertTrue(cell.description in status, "the refusal identifies row ${cell.row}, column ${cell.column}")
                    assertTrue(allTexts().none { "16-bit maximum" in it }, status)
                    assertTrue(onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isEmpty())
                }
                assertEquals(sha256(before), sha256(session.bytes()), "$pair: a refused write leaves the BIN as it was")
            }
        }
    }

    /**
     * 475.01 and 475 are different numbers but the same count (20267) of the load axis, so the axis that
     * would reach the BIN does not rise. The write is refused with that reason and nothing changes.
     */
    @Test
    fun `a KFZW load axis that would not rise on disk is refused and the BIN is left alone`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            TunerSession404e.session(pair) { s ->
                val pre = s.bytes()
                app {
                    openStep(CalibrationStepId.INJECTORS)
                    openKfzw(variant, pre, "$pair")
                    editCell("kfzw-input-x_cell_0_15", "475.01")
                    editCell("kfzw-input-x_cell_0_14", "475")
                    val status = pageStatus()
                    assertTrue("Refusing to write" in status && "rise" in status, status)
                    assertTrue(onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isEmpty())
                }
                assertEquals(sha256(pre), sha256(s.bytes()), "$pair: a refused write leaves the BIN as it was")
            }
        }

    // ── KFMIRL RPM axis at 1024 x 768, font scale 1.15 (#159) ────────────

    /**
     * #159. The axis row is wider than the window, so the last cells start out past the edge.
     */
    private fun ComposeUiTest.lastRpmCellState(): Pair<Boolean, String> {
        val host = onNodeWithTag(TunerSession404e.HOST_TAG).fetchSemanticsNode().boundsInRoot
        val node = onNodeWithTag(LAST_RPM_CELL).fetchSemanticsNode()
        val shown = node.boundsInRoot
        val whole = shown.width >= node.size.width - 0.5f && shown.height > 0 &&
            shown.left >= host.left && shown.right <= host.right
        return whole to "visible bounds $shown, laid out ${node.size}, window $host"
    }

    private fun ComposeUiTest.openSmallKflmirlRpmAxis(window: Window) {
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        openSmallKflmirl(window)
        // The page scrolls vertically. The cell's nearest scrollable ancestor is the axis row itself, so
        // performScrollTo on the cell would only scroll that row sideways: scroll the label (outside the row) into view,
        // then the page's own scroll action down until the row is on screen (a mouse wheel is not delivered under xvfb).
        val label = onNode(hasText("RPM Axis (Editable)"))
        label.performScrollTo()
        waitForIdle()
        val card = label.onAncestors()
            .filter(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .onFirst()
        var tries = 0
        while (onNodeWithTag("kfmirl-output-y_cell_0_0").fetchSemanticsNode().boundsInRoot.width <= 0f && tries++ < 20) {
            card.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 60f) }
            waitForIdle()
        }
        val first = onNodeWithTag("kfmirl-output-y_cell_0_0").fetchSemanticsNode()
        assertTrue(first.boundsInRoot.width > 0, "the rpm axis' first cell must be on screen: ${first.boundsInRoot}")
    }

    @Test
    fun `KFMIRL rpm axis in a small window - Tab reaches the last breakpoint, it can be edited and written`() {
        val pair = quickPairs.first { it.label == "404E stock" }
        val variant = TunerSession404e.variantOf(pair)
        TunerSession404e.session(pair) { s ->
            val pre = s.bytes()
            val beforeRpm = variant.irl.y.decode(pre)
            assertTrue(beforeRpm.last() == variant.zw.y.decode(pre).last(), "$pair: the stock RPM axes end at the same point")
            app { window ->
                openSmallKflmirlRpmAxis(window)
                onNodeWithTag("kfmirl-output-y_cell_0_0").performClick()
                waitForIdle()
                repeat(15) {
                    onNodeWithTag("kfmirl-output-y_root").performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                }
                val (whole, detail) = lastRpmCellState()
                assertTrue(whole, "$pair: after Tab to rpm[15] the cell must be fully visible: $detail")
                assertTrue(axis(beforeRpm.last()) == textUnder(LAST_RPM_CELL), "$pair: the last KFMIRL RPM cell shows the stock value")

                editCell(LAST_RPM_CELL, "7200")
                clickPageWrite()
                confirm("Yes")
                assertWritten(pair)
                val after = s.bytes()
                assertTrue(variant.irl.y.decode(after).last() == 7200.0, "$pair: the last KFMIRL RPM cell holds the typed value")
                for (i in 0 until 15) assertEquals(variant.irl.y.raw(pre, i), variant.irl.y.raw(after, i), "$pair: rpm[$i]")
                assertImage(
                    "$pair after the KFMIRL write",
                    TunerSession404e.withRegions(pre, after, variant.irl.z, variant.irl.y), after
                )

                window.large()
                waitForIdle()
                s.awaitShownMatchesDisk(listOf(s.fixture.findMap(CalibrationMapSlot.KFMIRL)!!.first))
                waitForIdle()
                assertEquals(
                    variant.irl.y.decode(after).map(::table), headers("kfmirl-calculated-y-", 16),
                    "$pair: re-parsed rpm axis"
                )
            }
        }
    }

    @Test
    fun `KFMIRL rpm axis in a small window - its scrollbar brings the last breakpoint into view`() {
        val pair = quickPairs.first { it.label == "404E stock" }
        TunerSession404e.session(pair) {
            app { window ->
                openSmallKflmirlRpmAxis(window)
                val (before, detail) = lastRpmCellState()
                println("#159 before scrolling: rpm[15] whole=$before, $detail")
                assertTrue(
                    onAllNodes(hasTestTag("kfmirl-output-y_scrollbar")).fetchSemanticsNodes().isNotEmpty(),
                    "$pair: the rpm axis needs a scrollbar, rpm[15] is ${if (before) "visible" else "cut off"}: $detail"
                )
                onNodeWithTag("kfmirl-output-y_scrollbar").performMouseInput {
                    moveTo(Offset(4f, center.y))
                    press()
                    moveTo(Offset(width - 1f, center.y))
                    release()
                }
                waitForIdle()
                val (after, afterDetail) = lastRpmCellState()
                assertTrue(after, "$pair: dragging the scrollbar to the end must show rpm[15] whole: $afterDetail")
            }
        }
    }

}
