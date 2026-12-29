package replay

import java.io.File
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import replay.TunerSession404e.Grid
import replay.TunerSession404e.Window
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.analyzedPressures
import replay.TunerSession404e.assertClose
import replay.TunerSession404e.assertImage
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.fieldText
import replay.TunerSession404e.headers
import replay.TunerSession404e.listedSharers
import replay.TunerSession404e.showApp
import replay.TunerSession404e.textUnder
import replay.TunerSession404e.withRegions
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.navigation.NavigationState
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import support.runReplayUiTest

/**
 * A tuner's ME7 551M session for a 3 bar MAP sensor in the real app
 * (documentation/me7-calibration-guide.md: KFMIOP rescale, KFMIRL inversion, KFZWOP/KFZW axis
 * extension): rescale KFMIOP for 3000 mbar sensor and 2500 mbar boost with its last rpm breakpoint at
 * 7000, write it (KFZWOP and KFZWOP2 share its axes and are resampled in the same write), hand the result
 * to KFMIRL and write that, take KFMIOP's top load and rpm over into KFZW, write, then reopen the BIN.
 *
 * On a BIN with the 16-bit KFZW load axis the stretched axis is written. On a stock BIN the axis is 8 bit
 * and ends at 191.25 %: the stretch is refused with the writer's reason and nothing changes, and the rpm
 * breakpoint alone moves one byte. The newest 2019 XDF also shows the 16-bit axis and its count word as a
 * raw "(HEX)" table: the write goes through there too, and that table shows the new words (see
 * [Me7SessionW5.hasHexView]; before the fix "Allow writing an axis whose raw hex view covers the same
 * bytes" the writer refused it, and this test asserted the refusal).
 *
 * Expected values come from [Me7SessionW5] (derived without MxT code). After every write the status line,
 * the whole BIN image and the re-parsed screen are checked, and all of it again after reopening.
 *
 * Quick scope runs the stock 551M BIN, the 16-bit KFZW BIN and the 16-bit BIN with the newest 2019 XDF;
 * `-PsweepScope=full` runs every ME7 XDF pair that defines the maps.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class Me7SessionW5ReplayTest {

    private companion object {
        val QUICK = setOf("551M 0002", "551M 16-bit KFZW")
        const val HEX_VIEW_PAIR = "551M 16-bit KFZW and KFLDHBN, newest 2019 XDF"
        val SURFACE = Size(1800f, 2600f)

        /**
         * Every ME7 XDF pair with the session's maps. The nyet 5120 XDF defines KFMIRL only.
         *
         * The S4 16-bit KFZW KP and the nyet KP carry no KFMIOP or KFZWOP. Since #138 the 2019 KP's "(AR …)" maps
         * read their stored axes from the counted v2 stream; KP-only select, edit, write and reopen across KFZW,
         * KFMIOP, KFMIRL, KFVPDKSD and KFZWOP are covered in [KpOnlyCalibrationScreensReplayTest] and
         * [KpOnlyWriteGuardsReplayTest].
         */
        val me7: List<BinPair>
            get() = BinSweepPairs.all.filter { it.platform == "ME7" && !it.isKp && it.label != "551M nyet 5120, nyet XDF" }
        val sessionPairs: List<BinPair>
            get() = if (BinSweepPairs.full) me7.also { assertEquals(13, it.size, "ME7 XDF pairs: $it") }
            else me7.filter { it.label in QUICK }.also { assertEquals(2, it.size, "quick ME7 pairs: $it") }

        /** KFMIOP's rpm axis ends at 6520; only row 15 (11 cells) lies past it. */
        const val KFMIOP_PAST = "11 of 176 cells were extrapolated beyond the original axis range — edge values were held constant"

        /** KFZW 16 rpm x 12 load. Two stretched breakpoints (209.88, 239.28) lie past the old 191.2 %: 32 cells. */
        const val KFZW_PAST_LOAD =
            "32 of 192 cells are past the original axis range. Past the load axis: extrapolated linearly, floored at −13.5°."
        /** Those two columns plus rpm row 15 (7000 past 6520): 192 - 15 * 10 = 42. */
        const val KFZW_PAST_BOTH =
            "42 of 192 cells are past the original axis range. Past the load axis: extrapolated linearly, floored at −13.5°. " +
                "Past the RPM axis: edge values held constant."
        /** Row 15 alone: 12 cells. */
        const val KFZW_PAST_RPM = "12 of 192 cells are past the original axis range. Past the RPM axis: edge values held constant."

        /**
         * Analyzed MAP sensor max and boost max of the written KFMIOP: top load raw 10209 = 239.3 %,
         * torque maximum 82.93352 %, so 100 % torque is reached at 288.51849 % load. rlsol gives those two
         * loads at 2999.896 and 2499.876 mbar (derive_me7_session.py), shown to the nearest mbar.
         */
        val ANALYZED_AFTER_WRITE = listOf("3000", "2500")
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
                e.printStackTrace()
                failures += "$pair: ${e.message ?: e.toString()}"
            }
            println("$pair: ${(System.currentTimeMillis() - started) / 1000} s")
        }
        if (failures.isNotEmpty()) fail("${failures.size} of ${pairs.size} BIN pairs failed:\n" + failures.joinToString("\n"))
    }

    private fun app(test: ComposeUiTest.() -> Unit) {
        val navState = NavigationState() // after the platform preference, which it reads once
        runReplayUiTest(size = SURFACE) {
            showApp(Window(), navState)
            test()
        }
    }

    // ── the session ───────────────────────────────────────────────────────

    @Test
    fun `KFMIOP, KFMIRL and KFZW are rescaled for a 3 bar sensor, written and read back after reopening`() =
        eachPair(sessionPairs) { session(it) }

    /** The pair whose definition views the 16-bit load axis as a raw table, in every sweep scope. */
    @Test
    fun `newest 2019 XDF - KFZW's 16-bit load axis is written through its HEX view, read back and reopened`() {
        val pair = BinSweepPairs.all.single { it.label == HEX_VIEW_PAIR }
        assertTrue(Me7SessionW5.has16BitLoad(pair) && Me7SessionW5.hasHexView(pair), "premise: $pair")
        session(pair)
    }

    /**
     * The PLSOL curve on the 551M with the profile's inputs (1013 / 20 / 0.1037), against the ME7 Funktionsrahmen
     * (me7-internal me7/me7-raw.txt l.54322, l.130334-130337, l.130343; no external EGR on this ECU, so psagr = 0):
     *
     *     pssol = (rlsol / fupsrl + pirg) / fpbrkds
     *
     * plsol = pssol / vpsspls, and vpsspls (KFVPDKSD/E) is 1 with the throttle open under boost (#299).
     * ftbr at 20 degC intake, 96 degC coolant: evtmod = 20 + (96 - 20) * 0.02 = 21.52,
     * ftbr = 273 / (21.52 + 273) * (20 + 673.425) / 731.334 = 0.926993 * 0.948150 = 0.878884, so
     * fupsrl = 0.1037 * 0.878884 = 0.091140. pirg = 70 (1013 / 1013). fpbrkds = 1.016:
     *  - load 50:  (50 / 0.091140 + 70) / 1.016 = (548.60 + 70) / 1.016 = 608.863 hPa
     *  - load 100: (1097.21 + 70) / 1.016 = 1148.828 hPa
     *  - load 150: (1645.81 + 70) / 1.016 = 1688.794 hPa
     * Before the PLSOL FR fix the screen read 754.7 / 1295.8 / 1831.1 hPa. The relative curve is that minus the
     * barometric pressure and PSI is x 0.0145038. The inputs and the curve are what the screen shows again after
     * leaving it. PLSOL writes nothing.
     */
    @Test
    fun `PLSOL curve follows the ME7 Funktionsrahmen at the profile's inputs and after navigating away`() {
        val pair = BinSweepPairs.all.single { it.label == "551M 0002" }
        val expectedHpa = listOf(608.863, 1148.828, 1688.794)
        Me7SessionW5.session(pair) { s ->
            val stock = s.bytes()
            app {
                openStep(CalibrationStepId.BOOST_REQUEST)
                assertPlsolCurve("$pair: the profile's inputs", expectedHpa)
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                openStep(CalibrationStepId.BOOST_REQUEST)
                assertPlsolCurve("$pair: back from KFMIOP", expectedHpa)
            }
            assertContentEquals(stock, s.bytes(), "$pair: PLSOL writes nothing")
        }
    }

    private fun ComposeUiTest.assertPlsolCurve(what: String, hpa: List<Double>) {
        if (onAllNodes(hasTestTag("plsol-source-by-load")).fetchSemanticsNodes().isNotEmpty()) {
            onNodeWithTag("plsol-source-by-load").performClick()
            waitForIdle()
        }
        for (value in listOf("1013.0", "20.0", "0.1037")) {
            assertTrue(runCatching { InjectionW7.run { fieldHolding(value).assertExists() } }.isSuccess, "$what: no field holds $value")
        }
        for (psi in listOf(true, false)) {
            onNodeWithTag(if (psi) "plsol-unit-psi" else "plsol-unit-mbar").performClick()
            waitForIdle()
            val unit = if (psi) 0.0145038 else 1.0
            for ((name, offset) in listOf("Requested Absolute" to 0.0, "Requested Relative (Boost)" to 1013.0)) {
                val points = InjectionW7.run { chartSeries() }.single { it.name == name }.points.toMap()
                for ((load, expected) in listOf(50.0, 100.0, 150.0).zip(hpa)) {
                    val shown = points[load] ?: fail("$what: $name has no point at load $load")
                    assertEquals((expected - offset) * unit, shown, 0.1 * unit, "$what: $name at load $load, ${if (psi) "PSI" else "mbar"}")
                }
            }
        }
        onNodeWithTag("plsol-unit-psi").performClick()
        waitForIdle()
    }

    private fun session(pair: BinPair) {
        val sixteenBit = Me7SessionW5.has16BitLoad(pair)
        Me7SessionW5.session(pair) { s ->
            val stock = s.bytes()
            Me7SessionW5.assertStockBytes("$pair", stock, sixteenBit)
            app {
                openStep(CalibrationStepId.INJECTORS)
                val afterIop = kfmiopStep(pair, s, sixteenBit)
                kfzwopStep(pair, afterIop)
                kfmirlStep(pair, afterIop)
                if (sixteenBit) kfzw16Step(pair, s, afterIop) else kfzw8Step(pair, s, afterIop)
            }
            val written = s.bytes()
            // #184: KFMDS is defined in the bundled XDFs and resampled by the KFMIOP write (assertImage holds its bytes);
            // KFDZK and KFSWKFZK read KFZW's 8-bit axes and rpm[15] moves past the old end, so they keep every byte.
            // In the private S4 definitions none of the three is defined, so none changes.
            val damosOnly = Me7SessionW5.titlesOf(pair).damosOnlyMaps
            for ((name, bytes) in Me7SessionW5.DAMOS_ONLY_MAPS) {
                if (damosOnly && name == "KFMDS") continue
                assertContentEquals(
                    stock.copyOfRange(bytes.first, bytes.last + 1), written.copyOfRange(bytes.first, bytes.last + 1),
                    "$pair: $name's bytes must not change" + if (damosOnly) " (held past the old rpm end)" else " (it is in no definition)"
                )
            }
            // The same car after a restart: the draft is open again and shows what was written
            DraftSessions.reopenSameCar(s)
            assertContentEquals(written, s.bytes(), "$pair: reopening the car must not change its draft")
            app { reopenStep(pair, sixteenBit, written) }
            Me7SessionW5.reopened(pair, s.binFile) { fresh ->
                app { reopenStep(pair, sixteenBit, written) }
                if (sixteenBit && Me7SessionW5.hasHexView(pair)) assertHexView("$pair after reopening", fresh)
            }
        }
    }

    private fun ComposeUiTest.assertWritten(pair: BinPair) {
        assertEquals("Written successfully", pageStatus(), "$pair")
    }

    /** What a [Grid] of [image] looks like in the MapTable tagged [prefix]: cells and both headers. */
    private fun ComposeUiTest.assertMapTable(what: String, prefix: String, map: Grid, image: ByteArray) {
        assertGrid(what, map.table(image), grid(prefix, map.rows, map.cols))
        assertEquals(map.x.decode(image).map(::table), headers("$prefix-x-", map.cols), "$what: x axis")
        assertEquals(map.y.decode(image).map(::table), headers("$prefix-y-", map.rows), "$what: y axis")
    }

    // ── KFMIOP ────────────────────────────────────────────────────────────

    /** The peak of the Boost tab's [prefix] table in mbar absolute; returns to the KFMIOP view. */
    private fun ComposeUiTest.peakBoost(prefix: String, label: String): Double {
        openView("Charts")
        onNode(hasText("mbar abs") and hasClickAction()).performClick()
        waitForIdle()
        assertTrue(allTexts().any { it == label }, "'$label' table is not shown")
        val peak = grid(prefix, 16, 11).flatten().maxOf { it.toDouble() }
        onNodeWithTag("torque-timing-mode-tables").performClick()
        waitForIdle()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        return peak
    }

    private fun ComposeUiTest.assertCurrentKfmiop(what: String, image: ByteArray) {
        assertMapTable("$what: KFMIOP input", "kfmiop-input", Me7SessionW5.IOP, image)
        assertEquals(ANALYZED_AFTER_WRITE, analyzedPressures(), "$what: analyzed pressures")
        val peak = peakBoost("kfmiop-input", "Boost (Current) — mbar abs")
        assertTrue(abs(peak - 2500) <= 1, "$what: Boost (Current) peaks at $peak mbar")
    }

    /**
     * The question of the one write after a new target: every map it changes, in the page's order, the torque scale,
     * and each monitor copy with the number of its cells, counted here from the two files.
     */
    private fun kfmiopQuestion(pair: BinPair, sixteenBit: Boolean, reference: String, pre: ByteArray, after: ByteArray): String {
        val xdf = RawXdf(File(pair.xdfPath))
        fun changed(name: String): Int {
            val z = xdf.tables.first { it.name == name }.z
            return z.values(pre).flatten().zip(z.values(after).flatten()).count { (was, now) -> was != now }
        }
        val titles = Me7SessionW5.titlesOf(pair)
        val iopFollower = changed("KFMI_UM")
        val zwFollower = changed("KFZW_UM")
        val names = listOf("KFMIOP", "KFMIRL") + listOfNotNull("KFMDS".takeIf { titles.damosOnlyMaps }) +
            listOf("KFMRES", "KFMRESK", "KFDMDARO", "KFDMDADP", "MDNORM", "KFMI_UM", "KFZWOP", "KFZWOP2") +
            listOfNotNull("KFZW_UM".takeIf { zwFollower > 0 }) + if (sixteenBit) listOf("KFZW", "KFZW2") else emptyList()
        return "Are you sure you want to write ${names.dropLast(1).joinToString(", ")} and ${names.last()} to the binary? " +
            "$reference KFMI_UM ($iopFollower cell(s)) updates with KFMIOP." +
            if (zwFollower > 0) " KFZW_UM ($zwFollower cell(s)) updates with KFZWOP." else ""
    }

    private fun ComposeUiTest.kfmiopStep(pair: BinPair, s: ReplaySession, sixteenBit: Boolean): ByteArray {
        val iop = Me7SessionW5.IOP
        val pre = s.bytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        val selected = s.fixture.findMap(CalibrationMapSlot.KFMIOP)?.first ?: fail("$pair: no KFMIOP selected")
        assertEquals(iop.z.at, selected.zAxis.address, "$pair: KFMIOP selected")
        assertMapTable("$pair: stock KFMIOP input", "kfmiop-input", iop, pre)

        onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
        onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
        waitForIdle()
        editCell("kfmiop-output-y_cell_0_15", "7000")
        assertTrue(allTexts().contains(KFMIOP_PAST), "$pair: rpm extrapolation notice: ${allTexts().filter { "cells" in it }}")
        val rescaledPeak = peakBoost("kfmiop-output", "Boost (Rescaled) — mbar abs")
        assertTrue(abs(rescaledPeak - 2500) <= 1, "$pair: Boost (Rescaled) peaks at $rescaledPeak mbar")
        val shownZ = grid("kfmiop-output", 16, 11)
        val shownX = axisTexts("kfmiop-shared-x", 11)

        // A 16-bit KFZW goes into the same write: its load axis has followed the target, and KFMIOP's rpm axis is applied
        // to its own. An 8-bit one ends below the target and is left as it is.
        if (sixteenBit) {
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            assertKfzwNotice(KFZW_PAST_LOAD)
            applyKfzwLoadBanner(pair, Me7SessionW5.ZW_X16_STRETCHED)
            applyKfzwRpmBanner(pair)
            assertKfzwNotice(KFZW_PAST_BOTH)
            assertCalculatedKfzw(pair, true, Me7SessionW5.kfzw16Written(pre))
        }

        clickPageWrite()
        // 100 % torque at 212.97 % load before and 288.53 % (rl of 3000 mbar) after: x 0.738, and 600 Nm / 0.738 = 813.
        val reference = if (Me7SessionW5.titlesOf(pair).damosOnlyMaps) "Written with it: KFMDS, KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0.738, MDNORM 600 → 810 Nm."
            else "Written with it: KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0.738, MDNORM 600 → 810 Nm. Not in this definition: KFMDS × 0.738."
        val question = allTexts().single { it.startsWith("Are you sure you want to write ") }
        // A 16-bit KFZW adds the other maps that share its axes; KFMIOP's own followers are already named in the question (#446).
        val sharers = Me7SessionW5.titlesOf(pair).kfmiopSharers +
            if (sixteenBit) Me7SessionW5.titlesOf(pair).kfzwSharers else emptyList()
        if (sharers.isEmpty()) {
            onNodeWithTag("shared-axis-affected-list").assertDoesNotExist()
            confirm("Yes")
        } else {
            assertEquals(sharers.distinct().sorted(), listedSharers().sorted(), "$pair: maps that share the moved axes")
            val warning = textUnder("shared-axis-warning")
            assertTrue("resampled onto the new breakpoints" in warning, "$pair: the dialog says what it does: $warning")
            confirm("Write anyway")
        }
        assertWritten(pair)

        val after = s.bytes()
        val torque = Me7SessionW5.torqueWritten("$pair", pre, after, Me7SessionW5.titlesOf(pair).damosOnlyMaps)
        val want = if (sixteenBit) Me7SessionW5.kfzw16Written(torque) else torque
        assertImage("$pair after the write", Me7SessionW5.withMonitors(want, File(pair.xdfPath), pre, after), after)
        assertEquals(kfmiopQuestion(pair, sixteenBit, reference, pre, after), question, "$pair: the whole question")
        // What was shown before Write is what the BIN now holds, to one torque / load count and 2 decimals.
        val disk = iop.rows(after)
        for (r in 0 until 16) assertClose("$pair: KFMIOP (Rescaled) row $r", disk[r], shownZ[r], 0.001526 + 0.005)
        assertClose("$pair: rescaled load axis", iop.x.decode(after), shownX, 0.023438 + 0.005)

        val resampled = listOf("KFMIOP", "KFMIRL", "KFZWOP", "KFZWOP2") + if (Me7SessionW5.titlesOf(pair).damosOnlyMaps) listOf("KFMDS") else emptyList()
        s.awaitShownMatchesDisk(resampled.map { name -> s.shownAt(name, after).first })
        waitForIdle()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        assertEquals("2500", fieldText("kfmiop-target-boost-pressure").removeSuffix(".0"), "$pair: target boost")
        assertCurrentKfmiop("$pair after re-parse", after)
        return after
    }

    /** The shown map with this exact title (551M definitions name KFMIOP and the KFZWOP maps once each). */
    private fun ReplaySession.shownAt(title: String, image: ByteArray) =
        shown.singleOrNull { it.first.tableName == title } ?: fail("'$title' is not shown exactly once (${image.size} bytes)")

    // ── KFZWOP ────────────────────────────────────────────────────────────

    private fun ComposeUiTest.kfzwopStep(pair: BinPair, image: ByteArray) {
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        val selected = ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFZWOP)?.first ?: fail("$pair: no KFZWOP selected")
        assertEquals(Me7SessionW5.ZWOP.z.at, selected.zAxis.address, "$pair: KFZWOP selected")
        assertMapTable("$pair: KFZWOP after the KFMIOP write", "kfzwop-calculated", Me7SessionW5.ZWOP, image)
    }

    // ── KFMIRL ────────────────────────────────────────────────────────────

    private fun ComposeUiTest.assertKfmirlOriginal(what: String, image: ByteArray) =
        assertMapTable("$what: KFMIRL (Original)", "kfmirl-original", Me7SessionW5.IRL, image)

    /** KFMIRL went into the file with KFMIOP ([Me7SessionW5.torqueWritten] checks its bytes): the page shows it, and nothing is left to do. */
    private fun ComposeUiTest.kfmirlStep(pair: BinPair, image: ByteArray) {
        val irl = Me7SessionW5.IRL
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
        val selected = ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFMIRL)?.first ?: fail("$pair: no KFMIRL selected")
        assertEquals(irl.z.at, selected.zAxis.address, "$pair: KFMIRL selected")
        assertKfmirlOriginal("$pair after re-parse", image)
        val calculated = grid("kfmirl-calculated", irl.rows, irl.cols)
        for (r in 0 until irl.rows) assertClose("$pair: KFMIRL (Calculated) row $r", irl.rows(image)[r], calculated[r], 0.0234375 + 0.005)
    }

    // ── KFZW ──────────────────────────────────────────────────────────────

    /** Opens the KFZW tab and checks the selected map's storage (not its label) and what the input shows. */
    private fun ComposeUiTest.openKfzw(pair: BinPair, sixteenBit: Boolean, image: ByteArray, what: String) {
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        val selected = ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFZW)?.first ?: fail("$what: no KFZW selected")
        val load = Me7SessionW5.kfzwLoad(sixteenBit)
        val x = selected.xAxis ?: fail("$what: KFZW without a load axis")
        val y = selected.yAxis ?: fail("$what: KFZW without an rpm axis")
        assertEquals(Me7SessionW5.ZW_Z.at, selected.zAxis.address, "$what: KFZW storage")
        assertEquals(Triple(load.at, load.width * 8, 12), Triple(x.address, x.sizeBits, x.indexCount), "$what: KFZW load storage")
        assertEquals(Triple(Me7SessionW5.ZW_Y.at, 8, 16), Triple(y.address, y.sizeBits, y.indexCount), "$what: KFZW rpm storage")
        assertEquals(Me7SessionW5.titlesOf(pair).kfzw, selected.tableName, "$what: KFZW title")
        assertKfzwInput(what, sixteenBit, image)
    }

    private fun ComposeUiTest.assertKfzwInput(what: String, sixteenBit: Boolean, image: ByteArray) {
        val map = Me7SessionW5.kfzw(sixteenBit)
        assertGrid("$what: KFZW input", map.table(image), grid("kfzw-calculated", 16, 12))
        assertEquals(map.x.decode(image).map(::axis), axisTexts("kfzw-input-x", 12), "$what: KFZW load axis")
        assertEquals(map.y.decode(image).map(::axis), axisTexts("kfzw-output-y", 16), "$what: KFZW rpm axis")
    }

    private fun ComposeUiTest.assertKfzwNotice(expected: String?) {
        assertEquals(listOfNotNull(expected), allTexts().filter { "of 192 cells" in it }, "the KFZW past-axis notice")
    }

    private fun ComposeUiTest.applyKfzwLoadBanner(pair: BinPair, stretched: DoubleArray) {
        assertTrue(allTexts().contains("KFMIOP load axis was recalculated."), "$pair: the load banner is offered")
        onNodeWithTag("kfzw-sync-x-apply").performClick()
        waitForIdle()
        // KFZW's own axis stretched to KFMIOP's top in the file, 10209 counts = 239.28 % (before storage).
        assertClose("$pair: stretched KFZW load axis", stretched, axisTexts("kfzw-input-x", 12), 0.005 + 1e-6)
    }

    private fun ComposeUiTest.applyKfzwRpmBanner(pair: BinPair) {
        assertTrue(allTexts().contains("KFMIOP RPM axis was edited."), "$pair: the rpm banner is offered")
        onNodeWithTag("kfzw-sync-y-apply").performClick()
        waitForIdle()
        assertEquals("7000.00", axisTexts("kfzw-output-y", 16)[15], "$pair: KFMIOP's rpm axis taken over")
    }

    /** Clicks Write KFZW, checks the dialog's shared-axis list and confirms it. */
    private fun ComposeUiTest.writeKfzw(pair: BinPair) {
        clickPageWrite()
        assertEquals(Me7SessionW5.titlesOf(pair).kfzwSharers, listedSharers().sorted(), "$pair: maps that share KFZW's axes")
        confirm("Write anyway")
    }

    /** After a KFZW write: status, the whole image, and the re-parsed input. */
    private fun ComposeUiTest.assertKfzwWritten(pair: BinPair, sixteenBit: Boolean, s: ReplaySession, want: ByteArray) {
        assertWritten(pair)
        assertImage("$pair after the KFZW write", want, s.bytes())
        val kfzw = s.fixture.findMap(CalibrationMapSlot.KFZW)!!.first
        s.awaitShownMatchesDisk(listOf(kfzw))
        waitForIdle()
        assertKfzwInput("$pair after re-parse", sixteenBit, want)
    }

    private fun ComposeUiTest.assertCalculatedKfzw(pair: BinPair, sixteenBit: Boolean, want: ByteArray) {
        val calculated = grid("kfzw-calculated", 16, 12)
        val disk = Me7SessionW5.kfzw(sixteenBit).rows(want)
        // Stored on the 0.75 degree grid, truncated; the screen shows the value before storage.
        for (r in 0 until 16) assertClose("$pair: calculated KFZW row $r", disk[r], calculated[r], 0.755)
    }

    /** The 16-bit KFZW went into the file with KFMIOP: the page shows it, and nothing is left to do. */
    private fun ComposeUiTest.kfzw16Step(pair: BinPair, s: ReplaySession, written: ByteArray) {
        openKfzw(pair, true, written, "$pair after the write")
        pageWriteButton().assertDoesNotExist()
        if (Me7SessionW5.hasHexView(pair)) {
            s.awaitShownMatchesDisk(listOf(s.shown(Me7SessionW5.HEX_VIEW).first))
            assertHexView("$pair after the write", s)
        }
    }

    /** The raw table over the 16-bit axis: its bytes on disk, and the words the app shows for it. */
    private fun assertHexView(what: String, s: ReplaySession) {
        Me7SessionW5.assertHexViewBytes(what, s.bytes())
        assertEquals(
            Me7SessionW5.HEX_VIEW_WRITTEN.map { it.toDouble() },
            s.shown(Me7SessionW5.HEX_VIEW).second.zAxis.flatMap { it.toList() },
            "$what: '${Me7SessionW5.HEX_VIEW}' as the app shows it"
        )
    }

    /**
     * On the 8-bit load axis the stretch cannot be written: the writer's reason is on screen and no byte
     * changes. The rpm breakpoint alone then moves one byte.
     */
    private fun ComposeUiTest.kfzw8Step(pair: BinPair, s: ReplaySession, pre: ByteArray) {
        openKfzw(pair, false, pre, "$pair before the KFZW rescale")
        assertKfzwNotice(null)
        applyKfzwLoadBanner(pair, Me7SessionW5.ZW_X8_STRETCHED)
        assertKfzwNotice(KFZW_PAST_LOAD)
        applyKfzwRpmBanner(pair)
        assertKfzwNotice(KFZW_PAST_BOTH)

        writeKfzw(pair)
        // The 8-bit axis ends at 255 * 0.75 = 191.25 %; the first breakpoint past it is [10] = 209.8761254 %.
        val status = pageStatus()
        val title = Me7SessionW5.titlesOf(pair).kfzw
        assertTrue(status.startsWith("Write failed: Refusing to write '$title': Value 209.8761254"), "$pair: '$status'")
        assertTrue(
            "outside 8-bit unsigned range for 'x'; the maximum encodable value is 191.25 (minimum 0.0)" in status,
            "$pair: '$status'"
        )
        assertImage("$pair after the refused KFZW write", pre, s.bytes())

        // The page keeps what was applied while the car is open. Ticking Keep KFMIOP takes back the axes taken from it:
        // the native axes are back and the rpm banner is offered again.
        onNodeWithTag("kfmiop-keep").performClick()
        waitForIdle()
        onNodeWithTag("kfmiop-keep").performClick()
        waitForIdle()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
        openKfzw(pair, false, pre, "$pair back on KFZW")
        assertKfzwNotice(null)
        applyKfzwRpmBanner(pair)
        assertKfzwNotice(KFZW_PAST_RPM)

        writeKfzw(pair)
        assertKfzwWritten(pair, false, s, Me7SessionW5.kfzwRpmWritten(pre))
    }

    // ── reopen ────────────────────────────────────────────────────────────

    private fun ComposeUiTest.reopenStep(pair: BinPair, sixteenBit: Boolean, written: ByteArray) {
        val what = "$pair after reopening"
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        assertCurrentKfmiop(what, written)

        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
        assertKfmirlOriginal(what, written)

        kfzwopStep(pair, written)
        openKfzw(pair, sixteenBit, written, what)
    }

    // ── the layout premise ────────────────────────────────────────────────

    private class Record(val id: Int, val name: String, val address: Int, val fields: Map<String, List<String>>) {
        fun field(key: String): List<String> = fields[key] ?: fail("DAMOS $name has no /$key")
        val groupAxes: Boolean get() = field("FKX")[0] == "0" && field("FKY")[0] == "0"
    }

    /** `id, /SPZ, name, {text}, type, $address, …` followed by its `/XXX, a, b, …` lines up to a blank one. */
    private fun damosRecords(lines: List<String>): List<Record> {
        val head = Regex("""^(\d+), /SPZ, (\w+), \{.*?\}, \d+, \$([0-9A-F]+),.*""")
        return lines.indices.mapNotNull { i ->
            val m = head.matchEntire(lines[i]) ?: return@mapNotNull null
            val fields = lines.subList(i + 1, minOf(i + 12, lines.size)).takeWhile { it.startsWith("/") }.associate { line ->
                val parts = line.removePrefix("/").removeSuffix(";").split(",").map { it.trim() }
                parts[0] to parts.drop(1)
            }
            Record(m.groupValues[1].toInt(), m.groupValues[2], m.groupValues[3].toInt(16), fields)
        }
    }

    /** The conversion of REG record [id]: `/REP, a, 0, 0, d` is d / a per count. */
    private fun damosScale(lines: List<String>, id: String): Double {
        val at = lines.indexOfFirst { it.startsWith("$id, /REG, ") }
        assertTrue(at >= 0, "DAMOS has no REG $id")
        val rep = lines[at + 1].removeSuffix(";").split(",").map { it.trim() }
        assertEquals("/REP", rep[0], "REG $id")
        return rep[4].toDouble() / rep[1].toDouble()
    }

    @Test
    fun `the 551M DAMOS puts the session's maps and their sharers where the test reads them`() {
        val lines = PrivateTestData.file("example/me7/damos/C22mb31g.dam").readLines(Charsets.ISO_8859_1)
        val records = damosRecords(lines)
        fun record(name: String) = records.singleOrNull { it.name == name } ?: fail("DAMOS has no single $name")
        val base = 0x800000
        fun offset(name: String) = record(name).address - base

        // The four group axes: a count in front of the breakpoints.
        val iop = Me7SessionW5.IOP
        val stock = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin").readBytes()
        class Axis(val name: String, val dataAt: Int, val countBytes: Int, val count: Int, val scale: Double)
        val axes = listOf(
            Axis("SNM16OPUW", iop.y.at, 2, 16, 0.25),
            Axis("SRL11OPUW", iop.x.at, 2, 11, 0.0234375),
            Axis("SNM16ZUUB", Me7SessionW5.ZW_Y.at, 1, 16, 40.0),
            Axis("SRL12ZUUB", Me7SessionW5.kfzwLoad(false).at, 1, 12, 0.75)
        )
        for (a in axes) {
            val r = record(a.name)
            assertEquals(a.dataAt - a.countBytes, offset(a.name), "${a.name} address")
            assertEquals(a.countBytes.toString(), r.field("SPX")[1], "${a.name} width")
            assertEquals(a.count.toString(), r.field("FKX")[0], "${a.name} count")
            assertEquals(a.scale, damosScale(lines, r.field("SPX")[0]), "${a.name} conversion")
            assertEquals(a.count, stock[a.dataAt - a.countBytes].toInt(), "${a.name} count in the BIN")
        }

        fun assertMap(name: String, map: Grid, x: String, y: String, zBytes: String, zScale: Double) {
            val r = record(name)
            assertEquals(map.z.at, offset(name), "$name address")
            assertEquals(zBytes, r.field("SPW")[1], "$name value width (negative: signed)")
            assertEquals(zScale, damosScale(lines, r.field("SPW")[0]), "$name conversion")
            assertEquals(record(x).id.toString(), r.field("SPX").last(), "$name rpm axis")
            assertEquals(record(y).id.toString(), r.field("SPY").last(), "$name load axis")
            assertTrue(r.groupAxes, "$name reads group axes")
        }
        assertMap("KFMIOP", iop, "SNM16OPUW", "SRL11OPUW", "2", 100.0 / 65536)
        assertMap("KFZWOP", Me7SessionW5.ZWOP, "SNM16OPUW", "SRL11OPUW", "-1", 0.75)
        assertMap("KFZWOP2", Me7SessionW5.ZWOP2, "SNM16OPUW", "SRL11OPUW", "-1", 0.75)
        assertMap("KFZW", Me7SessionW5.kfzw(false), "SNM16ZUUB", "SRL12ZUUB", "-1", 0.75)
        assertEquals(Me7SessionW5.ZW2_Z.at, offset("KFZW2"), "KFZW2 address")
        assertEquals(Me7SessionW5.ZWMS_Z.at, offset("KFZWMS"), "KFZWMS address")

        // KFMIRL carries its own axes: counts 16 and 12, then rpm, torque and the values.
        val irl = Me7SessionW5.IRL
        assertEquals(irl.y.at - 4, offset("KFMIRL"), "KFMIRL address")
        assertEquals(listOf("16", "12"), listOf(record("KFMIRL").field("FKX")[0], record("KFMIRL").field("FKY")[0]))
        assertEquals(irl.y.bytes.last + 1, irl.x.at, "KFMIRL torque axis follows its rpm axis")
        assertEquals(irl.x.bytes.last + 1, irl.z.at, "KFMIRL values follow its torque axis")
        Me7SessionW5.assertBytes("KFMIRL counts", stock, irl.y.at - 4, "10000c00")

        // Every map on the four axes.
        fun sharers(axis: String): Set<String> {
            val id = record(axis).id.toString()
            return records.filter { r ->
                "FKX" in r.fields && "FKY" in r.fields && r.groupAxes &&
                    (r.fields["SPX"]?.last() == id || r.fields["SPY"]?.last() == id)
            }.map { it.name }.toSet()
        }
        val onKfmiop = setOf("KFMIOP", "KFZWOP", "KFZWOP2", "KFMDS")
        val onKfzw = setOf("KFZW", "KFZW2", "KFZWMS", "KFDZK", "KFSWKFZK")
        assertEquals(onKfmiop, sharers("SNM16OPUW"))
        assertEquals(onKfmiop, sharers("SRL11OPUW"))
        assertEquals(onKfzw, sharers("SNM16ZUUB"))
        assertEquals(onKfzw, sharers("SRL12ZUUB"))
        for ((name, bytes) in Me7SessionW5.DAMOS_ONLY_MAPS) assertEquals(bytes.first, offset(name), "$name address")

        for (xdf in me7.map { it.xdfPath }.distinct()) assertDefinition(xdf)
    }

    /** The XDF's own text: every session map at its DAMOS address, and the DAMOS-only sharers where it defines them (#184). */
    private fun assertDefinition(path: String) {
        val text = ReplayFixtures.file(path).readText(Charsets.ISO_8859_1)
        class Table(val title: String, val addresses: Map<String, Int>)
        val tables = Regex("<XDFTABLE.*?</XDFTABLE>", RegexOption.DOT_MATCHES_ALL).findAll(text).map { match ->
            val t = match.value
            val title = Regex("<title>(.*?)</title>").find(t)!!.groupValues[1]
            val addresses = listOf("x", "y", "z").mapNotNull { id ->
                val block = Regex("<XDFAXIS id=\"$id\".*?</XDFAXIS>", RegexOption.DOT_MATCHES_ALL).find(t)?.value
                block?.let { Regex("mmedaddress=\"0x([0-9A-Fa-f]+)\"").find(it) }?.let { id to it.groupValues[1].toInt(16) }
            }.toMap()
            Table(title, addresses)
        }.toList()

        fun check(name: String, z: Int, x: Set<Int>, y: Int) {
            val named = tables.filter { it.title.substringBefore(' ') == name }
            assertTrue(named.isNotEmpty(), "$path defines no $name")
            for (t in named) {
                assertEquals(z, t.addresses["z"], "$path '${t.title}' values")
                assertTrue(t.addresses["x"] in x, "$path '${t.title}' x axis at ${t.addresses["x"]}")
                assertEquals(y, t.addresses["y"], "$path '${t.title}' y axis")
            }
        }
        // XDF x is load or torque, y is rpm.
        val iop = Me7SessionW5.IOP
        val irl = Me7SessionW5.IRL
        check("KFMIOP", iop.z.at, setOf(iop.x.at), iop.y.at)
        check("KFMIRL", irl.z.at, setOf(irl.x.at), irl.y.at)
        check("KFZWOP", Me7SessionW5.ZWOP.z.at, setOf(iop.x.at), iop.y.at)
        check("KFZWOP2", Me7SessionW5.ZWOP2.z.at, setOf(iop.x.at), iop.y.at)
        val kfzwLoads = setOf(Me7SessionW5.kfzwLoad(false).at, Me7SessionW5.kfzwLoad(true).at)
        check("KFZW", Me7SessionW5.ZW_Z.at, kfzwLoads, Me7SessionW5.ZW_Y.at)
        check("KFZW2", Me7SessionW5.ZW2_Z.at, kfzwLoads, Me7SessionW5.ZW_Y.at)
        // #184: the bundled XDFs define KFMDS (on KFMIOP's axes) and KFDZK and KFSWKFZK (on KFZW's 8-bit axes) at their
        // DAMOS addresses; the private S4 ones define none of the three.
        val bundled = Me7SessionW5.definesDamosOnlyMaps(path)
        for ((name, bytes) in Me7SessionW5.DAMOS_ONLY_MAPS) {
            val there = tables.filter { it.title.substringBefore(' ') == name || it.addresses["z"] == bytes.first }
            if (!bundled) {
                assertEquals(emptyList(), there.map { it.title }, "$path: $name")
                continue
            }
            val (x, y) = if (name == "KFMDS") iop.x.at to iop.y.at else Me7SessionW5.kfzwLoad(false).at to Me7SessionW5.ZW_Y.at
            assertEquals(listOf(name), there.map { it.title }, "$path: $name")
            assertEquals(bytes.first, there.single().addresses["z"], "$path: $name values")
            assertEquals(x, there.single().addresses["x"], "$path: $name x axis")
            assertEquals(y, there.single().addresses["y"], "$path: $name y axis")
        }
    }
}
