package replay

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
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
import replay.AxisRescalerKfzwSession.openTab
import replay.AxisRescalerKfzwSession.table
import replay.ComposeInteractions.editCell
import replay.TunerSession404e.Expected
import replay.TunerSession404e.Variant
import replay.TunerSession404e.Window
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.analyzedPressures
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
 * KFLMIOP for a 5200 mbar MAP sensor and 5200 mbar boost and write it, hand the result to KFLMIRL and
 * write that, extend KFZW's load axis to 475 % and its rpm axis to 9000 and write it, then reopen the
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

        const val LOAD_ONLY =
            "20 of 320 cells are past the original axis range. Past the load axis: extrapolated linearly, floored at −13.5°."
        const val BOTH =
            "35 of 320 cells are past the original axis range. Past the load axis: extrapolated linearly, floored at −13.5°. " +
                "Past the RPM axis: edge values held constant."
        const val RPM_ONLY = "16 of 320 cells are past the original axis range. Past the RPM axis: edge values held constant."

        /**
         * Analyzed MAP sensor max and boost max of the BIN as the 5200/5200 write leaves it: load axis top
         * raw 21903 = 513.3516 %, torque maximum raw 0xFFFF = 99.998474 %, so 100 % torque is reached at
         * 513.3516 / 99.998474 * 100 = 513.3594 % load, which rlsol gives at 5199.909 mbar
         * (derive_tuner_session.py --kotlin): 5200 to the nearest mbar.
         */
        val ANALYZED_AFTER_WRITE = listOf("5200", "5200")

        /** One count of KFLMIOP torque and load, plus what rounding to the shown decimals can add. */
        const val SHOWN_TORQUE = 0.00152587890625 + 0.005
        const val SHOWN_LOAD = 0.0234375 + 0.005
    }

    /** The write section's line for [count] cells written at the maximum (D1). */
    private fun maximumNotice(count: Int) =
        "$count ${if (count == 1) "cell" else "cells"} at 100.000 % written as 99.998 %, the 16-bit maximum"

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
    fun `KFLMIOP, KFLMIRL and KFZW are rescaled, written and read back after reopening`() =
        eachPair(sessionPairs) { session(it) }

    private fun session(pair: BinPair) {
        val variant = TunerSession404e.variantOf(pair)
        val expected = TunerSession404e.expectedOf(pair)
        TunerSession404e.session(pair) { s ->
            val stock = s.bytes()
            assertPremise(pair, variant, expected, stock)
            app { window ->
                openRail("Calibration")
                val afterIop = kflmiopStep(pair, variant, expected, s)
                val afterIrl = kflmirlStep(pair, variant, window, s, afterIop)
                kfzwStep(pair, variant, expected, s, afterIrl)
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
        assertEquals(expected.iopBefore, sha256(TunerSession404e.iopBytes(variant, bin)), "$pair: KFLMIOP bytes before")
        TunerSession404e.LITERALS[pair.label]?.let {
            assertContentEquals(it.xBefore, variant.iop.x.raws(bin), "$pair: KFLMIOP load axis before")
            assertContentEquals(it.yBefore, variant.iop.y.raws(bin), "$pair: KFLMIOP rpm axis before")
            assertContentEquals(it.zBefore, variant.iop.z.raws(bin), "$pair: KFLMIOP torque before")
        }
        assertEquals(11093, variant.zw.x.raw(bin, 15), "$pair: KFZW load[15] (259.99 %)")
        assertEquals(28000, variant.zw.y.raw(bin, 19), "$pair: KFZW rpm[19] (7000)")
        assertContentEquals(variant.iop.y.raws(bin), variant.irl.y.raws(bin), "$pair: KFLMIRL rpm axis equals KFLMIOP's")
    }

    // ── KFLMIOP ───────────────────────────────────────────────────────────

    private fun ComposeUiTest.openKflmiopWithTargets(variant: Variant, bin: ByteArray, boost: String = "5200") {
        openTab("KFLMIOP")
        assertEquals(variant.iop.z.bytes.first, ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFMIOP)?.first?.zAxis?.address, "KFLMIOP selected")
        assertGrid("KFLMIOP input", variant.iop.table(bin), grid("kfmiop-input", 16, 14))
        onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
        onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement(boost)
        waitForIdle()
    }

    private fun ComposeUiTest.assertMaximumNotice(count: Int) {
        val shown = allTexts().filter { it.contains("16-bit maximum") }
        assertEquals(
            listOf(maximumNotice(count)), shown,
            "the write section must say what it writes at the maximum; status: '${textUnder("kfmiop-write-status")}'"
        )
    }

    /** The peak of the Boost tab's [prefix] table, in mbar absolute; returns to the Torque tab. */
    private fun ComposeUiTest.peakBoost(prefix: String, label: String): Double {
        onNode(hasText("Boost") and hasClickAction()).performClick()
        waitForIdle()
        onNode(hasText("mbar abs") and hasClickAction()).performClick()
        waitForIdle()
        assertTrue(allTexts().any { it == label }, "'$label' table is not shown")
        val peak = grid(prefix, 16, 14).flatten().maxOf { it.toDouble() }
        onNode(hasText("Torque") and hasClickAction()).performClick()
        waitForIdle()
        return peak
    }

    private fun ComposeUiTest.confirmKflmiopWrite(pair: BinPair) {
        clickWrite("kfmiop-write-button")
        assertTrue(
            allTexts().any { it.startsWith("Are you sure you want to write KFLMIOP to the binary?") },
            "$pair: KFLMIOP confirmation text"
        )
        assertTrue(textUnder("shared-axis-affected-list").isEmpty(), "$pair: no other map reads KFLMIOP's axes")
        confirm("Yes")
        assertWritten(pair, "kfmiop-write-status")
    }

    private fun ComposeUiTest.assertWritten(pair: BinPair, statusTag: String) {
        val status = textUnder(statusTag)
        assertTrue(status.contains("Written successfully"), "$pair: $statusTag: '$status'")
    }

    /**
     * The BIN the KFLMIOP write must leave: [pre] with the derived load axis and torque (and rpm axis when
     * it was edited). For the pairs with literals they are applied by hand; for the others the SHA-256 of
     * the three regions as derived must match, and nothing else may differ from [pre].
     */
    private fun expectedKflmiop(pair: BinPair, variant: Variant, expected: Expected, pre: ByteArray, actual: ByteArray): ByteArray {
        val literals = TunerSession404e.LITERALS[pair.label]
        if (literals != null) {
            return pre.copyOf().also {
                variant.iop.x.put(it, literals.xAfter)
                variant.iop.y.put(it, literals.yAfter)
                variant.iop.z.put(it, literals.zAfter)
            }
        }
        for (r in expected.oneOverRows) assertEquals(0xFFFF, variant.iop.z.raw(actual, r * 14 + 13), "$pair: KFLMIOP[$r][13]")
        assertEquals(36000, variant.iop.y.raw(actual, 15), "$pair: KFLMIOP rpm[15] (9000)")
        assertEquals(expected.iopAfter, sha256(TunerSession404e.iopBytes(variant, actual)), "$pair: KFLMIOP bytes after")
        return TunerSession404e.withRegions(pre, actual, variant.iop.x, variant.iop.y, variant.iop.z)
    }

    private fun ComposeUiTest.kflmiopStep(
        pair: BinPair, variant: Variant, expected: Expected, s: ReplaySession
    ): ByteArray {
        val pre = s.bytes()
        openKflmiopWithTargets(variant, pre)
        val rescaledPeak = peakBoost("kfmiop-output", "Boost (Rescaled) — mbar abs")
        assertTrue(abs(rescaledPeak - 5200) <= 1, "$pair: Boost (Rescaled) peaks at $rescaledPeak mbar")
        val oneOver = expected.oneOverRows.count()
        assertMaximumNotice(oneOver)
        assertTrue(
            onAllNodes(hasTestTag("kfmiop-write-button") and isEnabled()).fetchSemanticsNodes().isNotEmpty(),
            "$pair: Write KFLMIOP must be enabled; status: '${textUnder("kfmiop-write-status")}'"
        )

        editCell("kfmiop-output-y_cell_0_15", "9000")
        val extrapolation = "14 of 224 cells were extrapolated beyond the original axis range — edge values were held constant"
        assertTrue(allTexts().contains(extrapolation), "$pair: rpm extrapolation notice")
        assertMaximumNotice(oneOver)
        val shownZ = grid("kfmiop-output", 16, 14)
        val shownX = axisTexts("kfmiop-shared-x", 14)

        val kfmiop = s.fixture.findMap(CalibrationMapSlot.KFMIOP)!!.first
        confirmKflmiopWrite(pair)
        val after = s.bytes()
        assertImage("$pair after the KFLMIOP write", expectedKflmiop(pair, variant, expected, pre, after), after)

        // What was shown before Write is what the BIN now holds, to the storage's resolution.
        val disk = variant.iop.rows(after)
        for (r in 0 until 16) assertClose("$pair: KFLMIOP (Rescaled) row $r", disk[r], shownZ[r], SHOWN_TORQUE)
        assertClose("$pair: rescaled load axis", variant.iop.x.decode(after), shownX, SHOWN_LOAD)
        // PLSOL FR fix: FR rl(5200 mbar) = 513.37 %; the old formula gave 495.98 %.
        assertEquals("513.37", shownX[13], "$pair: top load of the rescaled axis")
        for (r in expected.oneOverRows) assertEquals("100", shownZ[r][13], "$pair: calculated KFLMIOP[$r][13]")

        s.awaitShownMatchesDisk(listOf(kfmiop))
        waitForIdle()
        assertKflmiopInput("$pair after re-parse", variant, after)
        assertEquals("5200", fieldText("kfmiop-target-boost-pressure").removeSuffix(".0"), "$pair: target boost")
        assertEquals(ANALYZED_AFTER_WRITE, analyzedPressures(), "$pair: analyzed pressures after the write")
        val currentPeak = peakBoost("kfmiop-input", "Boost (Current) — mbar abs")
        assertTrue(abs(currentPeak - 5200) <= 1, "$pair: Boost (Current) peaks at $currentPeak mbar after the write")
        return after
    }

    private fun ComposeUiTest.assertKflmiopInput(what: String, variant: Variant, image: ByteArray) {
        assertGrid("$what: KFLMIOP input", variant.iop.table(image), grid("kfmiop-input", 16, 14))
        assertEquals(variant.iop.x.decode(image).map(::table), headers("kfmiop-input-x-", 14), "$what: load axis")
        assertEquals(variant.iop.y.decode(image).map(::table), headers("kfmiop-input-y-", 16), "$what: rpm axis")
    }

    // ── KFLMIRL ───────────────────────────────────────────────────────────

    /** Opens KFLMIRL in a 1024 x 768 window with a 1.15 font scale and takes the calculated KFLMIOP over. */
    private fun ComposeUiTest.useKflmiopOnSmallKflmirl(window: Window) {
        window.small()
        waitForIdle()
        openTab("KFLMIRL")
        assertEquals(
            "A calculated KFLMIOP result is available from the KFLMIOP tab.", textUnder("kfmirl-workspace-status")
        )
        onNodeWithTag("kfmirl-use-kfmiop").performClick()
        waitForIdle()
        assertEquals("Using calculated KFLMIOP output", textUnder("kfmirl-workspace-status"))
    }

    private fun ComposeUiTest.assertKflmirlWriteButtonOnScreen() {
        val host = onNodeWithTag(TunerSession404e.HOST_TAG).fetchSemanticsNode().boundsInRoot
        val node = onNodeWithTag("kfmirl-write-button").fetchSemanticsNode()
        val shown = node.boundsInRoot
        assertTrue(
            shown.width > 0 && shown.height >= 40f && shown.height >= node.size.height &&
                shown.left >= host.left && shown.top >= host.top && shown.right <= host.right && shown.bottom <= host.bottom,
            "Write KFLMIRL must be fully visible in the 1024x768 window: visible bounds $shown, " +
                "laid out ${node.size}, window $host"
        )
        assertTrue(
            onAllNodes(hasTestTag("kfmirl-write-button") and isEnabled()).fetchSemanticsNodes().isNotEmpty(),
            "Write KFLMIRL must be enabled"
        )
    }

    private fun ComposeUiTest.kflmirlStep(
        pair: BinPair, variant: Variant, window: Window, s: ReplaySession, pre: ByteArray
    ): ByteArray {
        useKflmiopOnSmallKflmirl(window)
        assertKflmirlWriteButtonOnScreen()
        val kfmirl = s.fixture.findMap(CalibrationMapSlot.KFMIRL)!!.first
        assertEquals(variant.irl.z.bytes.first, kfmirl.zAxis.address, "$pair: KFLMIRL selected")
        clickWrite("kfmirl-write-button")
        assertTrue(textUnder("shared-axis-affected-list").isEmpty(), "$pair: no other map reads KFLMIRL's axes")
        confirm("Yes")
        assertWritten(pair, "kfmirl-write-status")
        window.large()
        waitForIdle()

        val after = s.bytes()
        // KFLMIRL filling values AND its RPM axis (synced from KFLMIOP's edited 9000 RPM) change; X axis and every other byte stay.
        assertEquals(36000, variant.irl.y.raw(after, 15), "$pair: KFLMIRL rpm[15] synced to KFLMIOP's 9000 RPM")
        assertImage("$pair after the KFLMIRL write", TunerSession404e.withRegions(pre, after, variant.irl.y, variant.irl.z), after)
        assertTrue(!pre.contentEquals(after), "$pair: the KFLMIRL write changed nothing")
        TunerSession404e.inverseViolation(variant, after)?.let { fail("$pair: $it") }
        assertUnreachableKflmirlCells(pair, variant, pre, after)

        s.awaitShownMatchesDisk(listOf(kfmirl))
        waitForIdle()
        openTab("KFLMIRL (Comparison)")
        assertKflmirlOriginal("$pair after re-parse", variant, after)
        return after
    }

    /**
     * Column 0 (0 % torque) is kept. A torque no KFLMIOP row load reaches carries no information: the
     * cell keeps its value, raised only to the largest filling already in its row.
     */
    private fun assertUnreachableKflmirlCells(pair: BinPair, variant: Variant, pre: ByteArray, after: ByteArray) {
        val loads = variant.iop.rows(after)
        val iopRpm = variant.iop.y.decode(after)
        val torques = variant.irl.x.decode(after)
        val rpms = variant.irl.y.decode(after)
        for (r in 0 until 16) {
            assertEquals(variant.irl.z.raw(pre, r * 14), variant.irl.z.raw(after, r * 14), "$pair: KFLMIRL[$r][0]")
            val i = (0 until 15).last { iopRpm[it] <= rpms[r] }
            val f = (rpms[r] - iopRpm[i]) / (iopRpm[i + 1] - iopRpm[i])
            val reachable = (0 until 14).maxOf { loads[i][it] + (loads[i + 1][it] - loads[i][it]) * f }
            for (j in 1 until 14) {
                if (torques[j] <= reachable + 0.0016) continue
                val kept = variant.irl.z.raw(pre, r * 14 + j)
                val rowSoFar = (1 until j).maxOf { variant.irl.z.raw(after, r * 14 + it) }
                assertEquals(maxOf(kept, rowSoFar), variant.irl.z.raw(after, r * 14 + j), "$pair: unreachable KFLMIRL[$r][$j]")
            }
        }
    }

    private fun ComposeUiTest.assertKflmirlOriginal(what: String, variant: Variant, image: ByteArray) {
        assertGrid("$what: KFLMIRL (Original)", variant.irl.table(image), grid("kfmirl-original", 16, 14))
        assertEquals(variant.irl.x.decode(image).map(::table), headers("kfmirl-original-x-", 14), "$what: torque axis")
        assertEquals(variant.irl.y.decode(image).map(::table), headers("kfmirl-original-y-", 16), "$what: rpm axis")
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
        openRail("Calibration")
    }

    private fun ComposeUiTest.openKfzw(variant: Variant, image: ByteArray, what: String) {
        selectKfzwTheProfileLeaves(variant)
        openTab("KFZW")
        val selected = ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFZW)?.first ?: fail("$what: no KFZW selected")
        assertEquals(variant.zwTitle, selected.tableName, "$what: KFZW map")
        assertEquals(variant.zw.z.bytes.first, selected.zAxis.address, "$what: KFZW storage")
        assertTrue(allTexts().contains(variant.zwTitle), "$what: the screen names '${variant.zwTitle}'")
        assertKfzwInput(what, variant, image)
    }

    private fun ComposeUiTest.assertKfzwInput(what: String, variant: Variant, image: ByteArray) {
        assertGrid("$what: KFZW input", variant.zw.table(image), grid("kfzw-input", 20, 16))
        assertEquals(variant.zw.x.decode(image).map(::axis), axisTexts("kfzw-input-x", 16), "$what: KFZW load axis")
        assertEquals(variant.zw.y.decode(image).map(::axis), axisTexts("kfzw-output-y", 20), "$what: KFZW rpm axis")
    }

    private fun ComposeUiTest.assertKfzwNotice(expected: String) {
        assertEquals(listOf(expected), allTexts().filter { it.contains("of 320 cells") }, "the KFZW extrapolation notice")
    }

    private fun ComposeUiTest.kfzwStep(pair: BinPair, variant: Variant, expected: Expected, s: ReplaySession, pre: ByteArray) {
        openKfzw(variant, pre, "$pair before the rescale")
        // KFLMIOP's 14-point load axis is shown as a reference; it is not applied to KFZW's 16.
        val reference = textUnder("kfzw-sync-x-reference")
        assertTrue(reference.contains("KFMIOP has 14 breakpoints") && reference.contains("own 16-point axis"), reference)
        assertClose(
            "$pair: KFLMIOP load axis reference", variant.iop.x.decode(pre),
            reference.substringAfterLast(": ").split(", "), SHOWN_LOAD + 0.005
        )

        editCell("kfzw-input-x_cell_0_15", "475")
        assertKfzwNotice(LOAD_ONLY)
        editCell("kfzw-output-y_cell_0_19", "9000")
        assertKfzwNotice(BOTH)

        val after = TunerSession404e.kfzwWritten(variant, expected, pre)
        openTab("KFZW (Comparison)")
        val calculated = grid("kfzw-calculated", 20, 16)
        val onDisk = variant.zw.rows(after)
        for (r in 0 until 20) {
            // Columns 0..14 are copied; column 15 is extrapolated and stored on the 0.75 degree grid below it.
            assertEquals(onDisk[r].take(15).map(::table), calculated[r].take(15), "$pair: calculated KFZW row $r")
            assertClose("$pair: calculated KFZW[$r][15]", doubleArrayOf(onDisk[r][15]), listOf(calculated[r][15]), 0.755)
        }

        val kfzw = s.fixture.findMap(CalibrationMapSlot.KFZW)!!.first
        clickWrite("kfzw-write-button")
        val listed = listedSharers().sorted()
        if (pair.label.startsWith("404E")) assertEquals(TunerSession404e.SHARERS_404E.sorted(), listed, "$pair: sharers")
        assertEquals(variant.sharersSha, sha256(listed.joinToString("\n").toByteArray()), "$pair: sharers listed: $listed")
        confirm("Write anyway")
        assertWritten(pair, "kfzw-write-status")
        assertImage("$pair after the KFZW write", after, s.bytes())

        s.awaitShownMatchesDisk(listOf(kfzw))
        waitForIdle()
        openTab("KFZW (Input)")
        assertKfzwInput("$pair after re-parse", variant, after)
        assertEquals("474.98", axisTexts("kfzw-input-x", 16)[15], "$pair: 475 reads back as the count below")
    }

    // ── reopen ────────────────────────────────────────────────────────────

    private fun ComposeUiTest.reopenStep(pair: BinPair, variant: Variant, written: ByteArray) {
        val what = "$pair after reopening"
        openRail("Calibration")
        openTab("KFLMIOP")
        assertKflmiopInput(what, variant, written)
        assertEquals("5200", fieldText("kfmiop-target-boost-pressure").removeSuffix(".0"), "$what: target boost")
        assertEquals(ANALYZED_AFTER_WRITE, analyzedPressures(), "$what: analyzed pressures")
        val peak = peakBoost("kfmiop-input", "Boost (Current) — mbar abs")
        assertTrue(abs(peak - 5200) <= 1, "$what: Boost (Current) peaks at $peak mbar")

        openTab("KFLMIRL")
        openTab("KFLMIRL (Comparison)")
        assertKflmirlOriginal(what, variant, written)

        openKfzw(variant, written, what)
    }

    // ── focused: the cells one count above the maximum (D1) ───────────────

    @Test
    fun `KFLMIOP for 5200 mbar sensor and boost writes the cells one count above the maximum at the maximum`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            val expected = TunerSession404e.expectedOf(pair)
            val literals = TunerSession404e.LITERALS.getValue(pair.label)
            TunerSession404e.session(pair) { s ->
                val pre = s.bytes()
                app {
                    openRail("Calibration")
                    openKflmiopWithTargets(variant, pre)
                    assertMaximumNotice(expected.oneOverRows.count())
                    confirmKflmiopWrite(pair)
                    val after = s.bytes()
                    for (r in expected.oneOverRows) {
                        val at = variant.iop.z.bytes.first + (r * 14 + 13) * 2
                        assertContentEquals(byteArrayOf(-1, -1), after.copyOfRange(at, at + 2), "$pair: KFLMIOP[$r][13]")
                    }
                    val want = pre.copyOf().also {
                        variant.iop.x.put(it, literals.xAfter)
                        variant.iop.z.put(it, literals.zAfter)
                    }
                    assertImage("$pair after the write", want, after)
                }
            }
        }

    // ── focused: the analyzed pressures ───────────────────────────────────

    /** Opens the BIN holding the bytes the 5200/5200 write leaves, put there by hand. */
    @Test
    fun `the analyzed pressures of a KFLMIOP written for 5200 mbar read 5200`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            val literals = TunerSession404e.LITERALS.getValue(pair.label)
            TunerSession404e.session(pair) { s ->
                val written = s.bytes()
                variant.iop.x.put(written, literals.xAfter)
                variant.iop.z.put(written, literals.zAfter)
                val file = File(s.binFile.parentFile, "written-for-5200.bin").apply { writeBytes(written) }
                TunerSession404e.reopened(pair, file) {
                    app {
                        openRail("Calibration")
                        openTab("KFLMIOP")
                        assertKflmiopInput("$pair", variant, written)
                        assertEquals(ANALYZED_AFTER_WRITE, analyzedPressures(), "$pair: analyzed pressures")
                    }
                }
            }
        }

    /**
     * A KFLMIOP region that reads all zero (blank flash, or a definition that does not match the BIN) has
     * no analyzed pressure: 100 % torque is reached at 0 / 0 load. The tab still opens, shows no number
     * for either pressure, does not claim that any cell is above the maximum, and refuses to write.
     */
    @Test
    fun `KFLMIOP opens on an all-zero map with blank analyzed pressures`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            TunerSession404e.session(pair) { s ->
                val blank = s.bytes()
                variant.iop.x.put(blank, IntArray(14))
                variant.iop.z.put(blank, IntArray(224))
                val file = File(s.binFile.parentFile, "blank-kflmiop.bin").apply { writeBytes(blank) }
                TunerSession404e.reopened(pair, file) {
                    app {
                        openRail("Calibration")
                        openTab("KFLMIOP")
                        assertEquals(variant.iop.z.bytes.first, ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFMIOP)?.first?.zAxis?.address, "$pair: KFLMIOP selected")
                        assertKflmiopInput("$pair", variant, blank)
                        assertEquals(listOf("", ""), analyzedPressures(), "$pair: analyzed pressures of a blank map")
                        assertEquals(
                            emptyList(), allTexts().filter { it.contains("exceeds the maximum") || it.contains("16-bit maximum") },
                            "$pair: no cell of a blank map is above the maximum"
                        )
                        // Its rescaled load axis is 0 / 0 too, which the writer refuses with that reason.
                        clickWrite("kfmiop-write-button")
                        confirm("Yes")
                        val status = textUnder("kfmiop-write-status")
                        for (part in listOf("Write failed", "Refusing to write", "finite")) {
                            assertTrue(status.contains(part), "$pair: the refusal must say '$part', got '$status'")
                        }
                    }
                    assertEquals(sha256(blank), sha256(it.bytes()), "$pair: the BIN is left alone")
                }
            }
        }

    /**
     * 5201 mbar boost on a 5200 mbar sensor: rl grows about 0.100 % load per mbar near 5200 mbar
     * (513.37 % at 5200), so the top load asks for about 100.02 % torque, some 13 counts
     * (13 * 100/65536 %) above the 99.998 % maximum. Only a cell at most one count above is written as the
     * maximum; this one is refused and nothing is written.
     */
    @Test
    fun `KFLMIOP torque a few counts above the maximum is refused and the BIN is left alone`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            TunerSession404e.session(pair) { s ->
                val pre = s.bytes()
                app {
                    openRail("Calibration")
                    openKflmiopWithTargets(variant, pre, boost = "5201")
                    assertEquals(
                        emptyList(), allTexts().filter { it.contains("16-bit maximum") },
                        "$pair: torque several counts above the maximum must not be written as the maximum"
                    )
                    assertTrue(
                        onAllNodes(hasTestTag("kfmiop-write-button") and isEnabled()).fetchSemanticsNodes().isEmpty(),
                        "$pair: Write KFLMIOP must be disabled"
                    )
                    awaitTag("kfmiop-write-status")
                    val status = textUnder("kfmiop-write-status")
                    for (part in listOf("exceeds the maximum encodable", "99.998 %", "MDNORM", "reduce the target")) {
                        assertTrue(status.contains(part), "$pair: the refusal must say '$part', got '$status'")
                    }
                }
                assertEquals(sha256(pre), sha256(s.bytes()), "$pair: a refused write leaves the BIN as it was")
            }
        }

    // ── focused: the KFZW notice (D2) ─────────────────────────────────────

    @Test
    fun `the KFZW screen counts every cell past the stock axes and says how each axis was filled`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            TunerSession404e.session(pair) { s ->
                val pre = s.bytes()
                app {
                    openRail("Calibration")
                    openKfzw(variant, pre, "$pair")
                    assertEquals(emptyList(), allTexts().filter { it.contains("of 320 cells") }, "$pair: stock axes")
                    editCell("kfzw-input-x_cell_0_15", "475")
                    assertKfzwNotice(LOAD_ONLY)
                    editCell("kfzw-output-y_cell_0_19", "9000")
                    assertKfzwNotice(BOTH)
                    editCell("kfzw-input-x_cell_0_15", "259.9921875") // 11093 counts, the stock breakpoint
                    assertKfzwNotice(RPM_ONLY)
                }
            }
        }

    // ── focused: the KFLMIRL layout ───────────────────────────────────────

    @Test
    fun `the KFLMIRL write button is usable in a 1024 by 768 window with a larger font`() {
        val pair = quickPairs.first { it.label == "404E stock" }
        val variant = TunerSession404e.variantOf(pair)
        TunerSession404e.session(pair) { s ->
            val pre = s.bytes()
            app { window ->
                openRail("Calibration")
                openKflmiopWithTargets(variant, pre)
                useKflmiopOnSmallKflmirl(window)
                assertKflmirlWriteButtonOnScreen()
                clickWrite("kfmirl-write-button")
                confirm("Yes")
                assertWritten(pair, "kfmirl-write-status")
            }
        }
    }

    // ── errors are results ────────────────────────────────────────────────

    /**
     * 5300 mbar boost on a 5200 mbar sensor: the top load asks for up to 101.949 %, far more than one
     * count above the 99.998 % the 16-bit torque holds. Refused, with the cells named, and nothing written.
     */
    @Test
    fun `KFLMIOP torque more than one count above the maximum is refused and the BIN is left alone`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            // (rpm, torque) of the cells at 523.4 % load (5300 mbar), from derive_tuner_session.py.
            val over = if (pair.label.endsWith("stock")) {
                listOf(6500 to "100.773", 7000 to "101.949")
            } else {
                listOf(750, 850, 1000, 1250, 1500, 1750, 2000, 2500, 3000, 3500, 4000, 4500, 5500, 6000, 6500, 7000)
                    .map { it to "101.949" }
            }
            TunerSession404e.session(pair) { s ->
                val pre = s.bytes()
                app {
                    openRail("Calibration")
                    openKflmiopWithTargets(variant, pre, boost = "5300")
                    awaitTag("kfmiop-write-status")
                    val status = textUnder("kfmiop-write-status")
                    val parts = listOf(
                        "exceeds the maximum encodable", "99.998 %", "in ${over.size} cell(s)", "MDNORM", "reduce the target"
                    ) + over.map { (rpm, torque) -> "($rpm rpm, 523.4 % load) = $torque %" }
                    for (part in parts) assertTrue(status.contains(part), "$pair: the refusal must say '$part', got '$status'")
                    assertEquals(emptyList(), allTexts().filter { it.contains("16-bit maximum") }, "$pair: no maximum notice")
                    assertTrue(
                        onAllNodes(hasTestTag("kfmiop-write-button") and isEnabled()).fetchSemanticsNodes().isEmpty(),
                        "$pair: Write KFLMIOP must be disabled"
                    )
                }
                assertEquals(sha256(pre), sha256(s.bytes()), "$pair: a refused write leaves the BIN as it was")
            }
        }

    /**
     * 475 and 474.99 are different numbers but the same count (20266) of the load axis, so the axis that
     * would reach the BIN does not rise. The write is refused with that reason and nothing changes.
     */
    @Test
    fun `a KFZW load axis that would not rise on disk is refused and the BIN is left alone`() =
        eachPair(quickPairs) { pair ->
            val variant = TunerSession404e.variantOf(pair)
            TunerSession404e.session(pair) { s ->
                val pre = s.bytes()
                app {
                    openRail("Calibration")
                    openKfzw(variant, pre, "$pair")
                    editCell("kfzw-input-x_cell_0_15", "475")
                    editCell("kfzw-input-x_cell_0_14", "474.99")
                    clickWrite("kfzw-write-button")
                    confirm("Write anyway")
                    val status = textUnder("kfzw-write-status")
                    for (part in listOf("Write failed", "Refusing to write", "x-axis must be strictly increasing")) {
                        assertTrue(status.contains(part), "$pair: the refusal must say '$part', got '$status'")
                    }
                }
                assertEquals(sha256(pre), sha256(s.bytes()), "$pair: a refused write leaves the BIN as it was")
            }
        }

    // ── KFLMIRL RPM axis at 1024 x 768, font scale 1.15 (#159) ────────────

    /**
     * #159. 404E stock KFLMIRL rpm axis: 16 words at 0x4FEBE (XDF 0x9CFEBE), X * 0.25 rpm. The last word is 28000
     * (the same value [assertPremise] pins for KFZW's rpm[19]), 28000 * 0.25 = 7000 rpm; 7200 rpm is word 28800.
     * 16 cells of 58 dp are wider than the 1024 dp window's content, so the last cells start out past the edge.
     */
    private fun ComposeUiTest.lastRpmCellState(): Pair<Boolean, String> {
        val host = onNodeWithTag(TunerSession404e.HOST_TAG).fetchSemanticsNode().boundsInRoot
        val node = onNodeWithTag(LAST_RPM_CELL).fetchSemanticsNode()
        val shown = node.boundsInRoot
        val whole = shown.width >= node.size.width - 0.5f && shown.height > 0 &&
            shown.left >= host.left && shown.right <= host.right
        return whole to "visible bounds $shown, laid out ${node.size}, window $host"
    }

    private fun ComposeUiTest.openSmallKflmirl(window: Window, variant: Variant, bin: ByteArray) {
        openRail("Calibration")
        openKflmiopWithTargets(variant, bin)
        useKflmiopOnSmallKflmirl(window)
        // The calculator card scrolls vertically. The cell's nearest scrollable ancestor is the axis row itself, so
        // performScrollTo on the cell would only scroll that row sideways: scroll the label (outside the row) into view,
        // then the card's own scroll action down until the row is on screen (a mouse wheel is not delivered under xvfb).
        val label = onNode(hasText("RPM Axis (Editable)", substring = true))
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
    fun `KFLMIRL rpm axis in a small window - Tab reaches the last breakpoint, it can be edited and written`() {
        val pair = quickPairs.first { it.label == "404E stock" }
        val variant = TunerSession404e.variantOf(pair)
        TunerSession404e.session(pair) { s ->
            val pre = s.bytes()
            assertEquals(28000, variant.irl.y.raw(pre, 15), "$pair: stock KFLMIRL rpm[15] word (7000 rpm)")
            app { window ->
                openSmallKflmirl(window, variant, pre)
                onNodeWithTag("kfmirl-output-y_cell_0_0").performClick()
                waitForIdle()
                repeat(15) {
                    onNodeWithTag("kfmirl-output-y_root").performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                }
                val (whole, detail) = lastRpmCellState()
                assertTrue(whole, "$pair: after Tab to rpm[15] the cell must be fully visible: $detail")
                assertEquals(
                    "7000.00", textUnder(LAST_RPM_CELL), "$pair: KFLMIRL rpm[15] (stock word 28000 * 0.25)"
                )

                editCell(LAST_RPM_CELL, "7200")
                clickWrite("kfmirl-write-button")
                confirm("Yes")
                assertWritten(pair, "kfmirl-write-status")
                val after = s.bytes()
                assertEquals(28800, variant.irl.y.raw(after, 15), "$pair: rpm[15] written as 7200 / 0.25")
                for (i in 0 until 15) assertEquals(variant.irl.y.raw(pre, i), variant.irl.y.raw(after, i), "$pair: rpm[$i]")
                assertImage(
                    "$pair after the KFLMIRL write",
                    TunerSession404e.withRegions(pre, after, variant.irl.z, variant.irl.y), after
                )

                window.large()
                waitForIdle()
                s.awaitShownMatchesDisk(listOf(s.fixture.findMap(CalibrationMapSlot.KFMIRL)!!.first))
                waitForIdle()
                openTab("KFLMIRL (Comparison)")
                assertEquals(
                    variant.irl.y.decode(after).map(::table), headers("kfmirl-original-y-", 16),
                    "$pair: re-parsed rpm axis"
                )
            }
        }
    }

    @Test
    fun `KFLMIRL rpm axis in a small window - its scrollbar brings the last breakpoint into view`() {
        val pair = quickPairs.first { it.label == "404E stock" }
        val variant = TunerSession404e.variantOf(pair)
        TunerSession404e.session(pair) { s ->
            app { window ->
                openSmallKflmirl(window, variant, s.bytes())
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
