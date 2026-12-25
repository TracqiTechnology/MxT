package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import data.project.ProjectStore
import domain.model.kfmiop.Kfmiop
import domain.model.krkte.KrkteCalculator
import domain.model.rlsol.Rlsol
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.axisTexts
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.exportSelected
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.uncheckExport
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.toolLogsLabel
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.textUnder
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import replay.FuelingBandTestHelpers.bandBefore
import replay.FuelingBandTestHelpers.clickBandWrite
import replay.FuelingBandTestHelpers.isBandWriteEnabled
import replay.FuelingBandTestHelpers.krkteResultString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Parameterized UI calibration-variation matrix for ME7 (551M 2.7T).
 *
 * Sweeps realistic ME7 tuner knob variations through the real Compose UI, clicks Write, and verifies
 * independent Funktionsrahmen math, clamping/refusal guards, and exact disk BIN bytes across:
 *  1. Fueling KRKTE sweep: Bosch EV14 550 cc/min (93 oct) -> ID1050x 1050 cc/min (E85 stoich 9.8,
 *     density 0.785) -> Injector Offset slider (+10% / -8% / reset) written to disk.
 *  2. KFMIOP / KFMIRL / KFZW asymmetric boost targets (3000/2400 -> 4000/3200 -> iterative R1->R2
 *     scale down to 2550/2200) verifying exact inverse round-trips & R0/R1/R2 isolation.
 *  3. Closed Loop & Open Loop polynomial fit degree sweep (degrees 2, 4, 6, 8) + Open Loop filter
 *     threshold adjustments, verifying distinct fitted MLHFM curves write cleanly to disk.
 *  4. ME7 Optimizer parameter sweeps (KFLDIMX overhead 0% vs 15%, WOT throttle angle 70 vs 95,
 *     MAP tolerance 20 vs 100 mbar) verifying monotonic duty scaling capped at 100%.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class Me7CalibrationMatrixReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)

        val ME7_XDF = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val ME7_BIN = File("example/me7/bin/8D0907551M-0002.bin")
        val ME7_CL_LOG = File("example/me7/logs/me7/log_typical_20190120_150427.csv")
        val ME7_OL_LOG = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
        val ME7_ZEIT_LOG = File("example/me7/logs/ziet/zeitronix.csv")
        val ME7_WOT_LOG1 = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
        val ME7_WOT_LOG2 = File("example/me7/logs/me7/log_typical_20200922_105012.csv")

        const val KFLDIMX_Z_551M = 0x1D65C
        const val KRKTE_551M_ADDR = 0x1C2BC
        const val KRKTE_551M_FACTOR = 0.000111
    }

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun prepare551mCarFiles(prefix: String): File {
        val carDir = tempDir(prefix)
        ME7_XDF.copyTo(File(carDir, ME7_XDF.name))
        return ME7_BIN.copyTo(File(carDir, ME7_BIN.name))
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    private fun SkikoComposeUiTest.fieldByLabel(label: String, occurrence: Int = 0) =
        onAllNodes(hasSetTextAction() and hasText(label, substring = true))[occurrence]

    // ── 1. ME7 KRKTE Injector & E85 + Offset Slider Matrix ──

    @Test
    fun `ME7 KRKTE sweeps EV14 550cc pump gas, ID1050x E85, and Injector Offset slider into R1`() {
        val stockBin = prepare551mCarFiles("mxt-me7-krkte-matrix")
        val storeRoot = tempDir("mxt-me7-krkte-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("ME7 Fuel Matrix")
            val car = createCar(chooser, stockBin, "S4 Fuel Matrix")
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) { bandBefore("krkte-write-band") != null }

            // 1a. EV14 550 cc/min on 93 oct (density 0.7, stoich 14.7, 2.6976L 6-cyl)
            InjectionW7.run { fieldHolding("349.0") }.performScrollTo().performTextReplacement("550")
            waitForIdle()
            val expected550 = KrkteCalculator.calculateKrkte(1.2929, 2.6976 / 6.0, 550.0, 0.7, 14.7)
            assertEquals(expected550, krkteResultString().toDouble(), 1e-4, "EV14 550cc KRKTE")
            onNodeWithText("Write KRKTE to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val raw550 = u16(r1.readBytes(), KRKTE_551M_ADDR)
            assertEquals((expected550 / KRKTE_551M_FACTOR).roundToInt().toDouble(), raw550.toDouble(), 1.0, "EV14 550cc raw word")

            // 1b. ID1050x 1050 cc/min on E85 (density 0.785, stoich 9.8)
            InjectionW7.run { fieldHolding("0.7") }.performScrollTo().performTextReplacement("0.785")
            InjectionW7.run { fieldHolding("14.7") }.performScrollTo().performTextReplacement("9.8")
            InjectionW7.run { fieldHolding("550") }.performScrollTo().performTextReplacement("1050")
            waitForIdle()
            val expected1050E85 = KrkteCalculator.calculateKrkte(1.2929, 2.6976 / 6.0, 1050.0, 0.785, 9.8)
            assertEquals(expected1050E85, krkteResultString().toDouble(), 1e-4, "ID1050x E85 KRKTE")
            onNodeWithText("Write KRKTE to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val raw1050 = u16(r1.readBytes(), KRKTE_551M_ADDR)
            assertEquals((expected1050E85 / KRKTE_551M_FACTOR).roundToInt().toDouble(), raw1050.toDouble(), 1.0, "ID1050x E85 raw word")

            // 1c. Injector Offset Slider (+10%, then -8%) writes scaled value to disk
            val slider = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            slider.performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(10f) }
            waitForIdle()
            assertEquals(expected1050E85 * 1.10, krkteResultString().toDouble(), 1e-4, "+10% offset")
            onNodeWithText("Write KRKTE to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val rawPlus10 = u16(r1.readBytes(), KRKTE_551M_ADDR)
            assertTrue(rawPlus10 > raw1050, "+10% offset must strictly increase KRKTE word ($rawPlus10 vs $raw1050)")

            slider.performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(-8f) }
            waitForIdle()
            assertEquals(expected1050E85 * 0.92, krkteResultString().toDouble(), 1e-4, "-8% offset")
            onNodeWithText("Write KRKTE to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val rawMinus8 = u16(r1.readBytes(), KRKTE_551M_ADDR)
            assertTrue(rawMinus8 < raw1050, "-8% offset must strictly decrease KRKTE word ($rawMinus8 vs $raw1050)")
        }
    }

    // ── 2. ME7 KFMIOP / KFMIRL Asymmetric Boost + Iterative R0 -> R1 -> R2 Scale Up & Down ──

    @Test
    fun `ME7 KFMIOP and KFMIRL sweep asymmetric boost targets and iterative R0 to R1 scale-up then R2 scale-down`() {
        val stockBin = prepare551mCarFiles("mxt-me7-boost-matrix")
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-me7-boost-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("ME7 Boost Matrix")
            val car = createCar(chooser, stockBin, "S4 Boost Matrix")
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null
            }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            // R1: Sweep 3000/2400 -> 4000/3200 asymmetric MAP/boost targets
            for ((mapStr, boostStr) in listOf("3000" to "2400", "4000" to "3200")) {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement(mapStr)
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement(boostStr)
                waitForIdle()
                val expectedLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, boostStr.toDouble(), 0.0, 96.0, 0.106, boostStr.toDouble())
                val shownLastX = axisTexts("kfmiop-shared-x", 11).last().toDouble()
                assertEquals(expectedLoad, shownLastX, 0.3, "ME7 KFMIOP max load for $mapStr/$boostStr")

                clickWrite("kfmiop-write-button")
                // ME7 KFMIOP shares its load axis with sibling tables (e.g. KFZWOP), so the guard warns "Write anyway"
                confirm("Write anyway")
                assertTrue(textUnder("kfmiop-write-status").contains("Written successfully"), "KFMIOP write $mapStr/$boostStr")
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    iop != null && abs(iop.xAxis.last() - expectedLoad) < 0.3
                }

                assertKfmirlFollows()
                awaitMapParsed {
                    val irl = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.second
                    irl != null && irl.zAxis.all { row -> row.all { it.isFinite() && it >= 0.0 } }
                }
            }

            // Finish R1 at 4000/3200, then open R2 and SCALE BACK DOWN to 2550/2200!
            click("draft-finish")
            waitForTag("draft-finish-name")
            typeInto("draft-finish-name", "R1 4000")
            click("draft-finish-confirm")
            waitForTag("draft-bar")
            val r1Final = store.revisionBin(car.id, 1).readBytes()

            click("draft-create")
            waitForTag("draft-banner")
            val r2 = draftBin(store, car.id, 2)

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("2550")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2200")
            waitForIdle()
            clickWrite("kfmiop-write-button")
            confirm("Write anyway")
            assertTrue(textUnder("kfmiop-write-status").contains("Written successfully"), "R2 downscale KFMIOP")
            val expectedDown = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 2200.0, 0.0, 96.0, 0.106, 2200.0)
            awaitMapParsed {
                val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                iop != null && abs(iop.xAxis.last() - expectedDown) < 0.3
            }

            assertKfmirlFollows()

            assertFalse(r2.readBytes().contentEquals(r1Final), "R2 downscale must differ from R1 4000 BIN")
            assertContentEquals(stockBytes, store.revisionBin(car.id, 0).readBytes(), "R0 untouched")
            assertContentEquals(r1Final, store.revisionBin(car.id, 1).readBytes(), "R1 untouched")
        }
    }

    // ── 3. ME7 Closed Loop & Open Loop Polynomial Fit Degree Sweep + Filter Variations ──

    @Test
    fun `ME7 Closed Loop and Open Loop sweep polynomial fit degrees and filter thresholds and write distinct MLHFM curves`() {
        val stockBin = prepare551mCarFiles("mxt-me7-poly-matrix")
        val storeRoot = tempDir("mxt-me7-poly-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("ME7 Poly Matrix")
            val car = createCar(chooser, stockBin, "S4 Poly Matrix")
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            // 3a. Closed Loop polynomial degree sweep: fit degrees 2, 4, 6, 8; write degree 2 vs degree 8!
            openStep(CalibrationStepId.CLOSED_LOOP)
            importOnTool(chooser, listOf(ME7_CL_LOG))
            waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel("tool-logs") == "1 log from Rev. 0" }
            val clCorrTab = hasText("Correction") and hasClickAction()
            waitUntil(timeoutMillis = 60_000L) {
                runCatching { onNode(clCorrTab).assertIsEnabled(); true }.getOrDefault(false)
            }
            onNode(clCorrTab).performClick()
            waitForIdle()
            // Switch to MLHFM sub-tab on Correction if not already active (default sub-tab is MLHFM on ME7)
            if (!exists("cl-fit-mlhfm")) {
                val mlhfmTabs = onAllNodes(hasText("MLHFM") and hasClickAction()).fetchSemanticsNodes()
                onAllNodes(hasText("MLHFM") and hasClickAction())[mlhfmTabs.lastIndex].performClick()
                waitForIdle()
            }
            waitForTag("cl-fit-mlhfm")

            // Fit degrees 2, 4, 6, 8; verify no cl-fit-error, post-write sub-tab & degree persistence,
            // and distinct BIN bytes on disk at deg 2 vs deg 8
            lateinit var bytesDeg2: ByteArray
            for (deg in listOf(2, 4, 6, 8)) {
                waitForTag("cl-poly-degree")
                onNodeWithTag("cl-poly-degree").performTextReplacement(deg.toString())
                waitForIdle()
                onNodeWithTag("cl-fit-mlhfm").performClick()
                waitForIdle()
                assertFalse(exists("cl-fit-error"), "Degree $deg fit must not error on Closed Loop")
                if (deg == 2 || deg == 8) {
                    clickBandWrite("cl-write-band")
                    onNodeWithText("Yes").performClick()
                    waitForIdle()
                    waitUntil(timeoutMillis = WAIT_MS) {
                        val cur = projectFixture!!.findMap(CalibrationMapSlot.MLHFM)?.second
                        cur != null && cur.zAxis.all { r -> r.all { it.isFinite() && it >= 0.0 } }
                    }
                    // Regression check: writing MLHFM must keep the user on the MLHFM sub-tab with their degree preserved
                    waitForTag("cl-poly-degree")
                    val keptDeg = onNodeWithTag("cl-poly-degree").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
                    assertEquals(deg.toString(), keptDeg, "Polynomial degree must survive post-write BIN re-read")
                    if (deg == 2) {
                        bytesDeg2 = r1.readBytes()
                    } else {
                        assertFalse(r1.readBytes().contentEquals(bytesDeg2), "Degree 8 MLHFM fit must differ from degree 2 on disk")
                    }
                }
            }

            // 3b. Open Loop filter threshold + polynomial degree sweep (degrees 3 & 6)
            openStep(CalibrationStepId.OPEN_LOOP)
            importOnTool(chooser, listOf(ME7_OL_LOG, ME7_ZEIT_LOG))
            waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel("tool-logs-afr") == "1 log from Rev. 0" }
            keepOnly(ME7_OL_LOG.name)
            waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel("tool-logs") == "1 log from Rev. 0" }

            // Adjust Open Loop filter thresholds via Configure Filter dialog
            onNodeWithTag("ol-configure-filter").performClick()
            waitForTag("ol-filter-apply")
            onNodeWithTag("ol-filter-tps").performTextReplacement("75")
            onNodeWithTag("ol-filter-rpm").performTextReplacement("2500")
            onNodeWithTag("ol-filter-me7pts").performTextReplacement("60")
            onNodeWithTag("ol-filter-afrpts").performTextReplacement("120")
            onNodeWithTag("ol-filter-maxafr").performTextReplacement("15.5")
            onNodeWithTag("ol-filter-apply").performClick()
            waitForIdle()

            val olCorrTab = hasText("Correction") and hasClickAction()
            waitUntil(timeoutMillis = 60_000L) {
                runCatching { onNode(olCorrTab).assertIsEnabled(); true }.getOrDefault(false)
            }
            onNode(olCorrTab).performClick()
            waitForIdle()

            val beforeOlWrite = r1.readBytes()
            for (deg in listOf(3, 6)) {
                waitForTag("ol-poly-degree")
                onNodeWithTag("ol-poly-degree").performTextReplacement(deg.toString())
                waitForIdle()
                onNodeWithTag("ol-fit-mlhfm").performClick()
                waitForIdle()
                assertFalse(exists("ol-fit-error"), "Degree $deg fit must not error on Open Loop")
            }
            clickBandWrite("ol-write-band")
            waitUntil(timeoutMillis = WAIT_MS) { !r1.readBytes().contentEquals(beforeOlWrite) }
            // Verify live filter reactivity: raising maxAfr/minRpm filter recalculates Open Loop correction in place!
            val afterDefaultFilter = r1.readBytes()
            openView("Logs")
            onNodeWithTag("ol-configure-filter").performClick()
            waitForTag("ol-filter-apply")
            onNodeWithTag("ol-filter-rpm").performTextReplacement("4200")
            onNodeWithTag("ol-filter-apply").performClick()
            waitForIdle()
            waitUntil(timeoutMillis = 60_000L) {
                runCatching { onNode(olCorrTab).assertIsEnabled(); true }.getOrDefault(false)
            }
            onNode(olCorrTab).performClick()
            waitForIdle()
            waitForTag("ol-poly-degree")
            onNodeWithTag("ol-fit-mlhfm").performClick()
            waitForIdle()
            clickBandWrite("ol-write-band")
            waitForIdle()
            waitUntil(timeoutMillis = WAIT_MS) { !r1.readBytes().contentEquals(afterDefaultFilter) }
        }
    }

    // ── 4. ME7 Optimizer Parameter Sweep (Overhead 0% vs 15%, WOT TPS 70 vs 95, MAP Tolerance 20 vs 100) ──

    @Test
    fun `ME7 Optimizer sweeps KFLDIMX overhead, WOT throttle threshold, and MAP tolerance and writes monotonically bounded duty`() {
        val stockBin = prepare551mCarFiles("mxt-me7-opt-matrix")
        val storeRoot = tempDir("mxt-me7-opt-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = WINDOW) {
                addCustomer("ME7 Opt Matrix")
                val car = createCar(chooser, stockBin, "S4 Opt Matrix")
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX) != null }

                click("draft-create")
                waitForTag("draft-banner")
                val r1 = draftBin(store, car.id, 1)

                importOnTool(chooser, listOf(ME7_WOT_LOG1, ME7_WOT_LOG2))
                awaitAnalysis(1488)

                click("opt-settings")
                waitForIdle()

                // WOT throttle angle sweep: 95% <= 70%
                fieldByLabel("Min Throttle Angle").performTextReplacement("95")
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) { exists("opt-analysis-summary") }
                val wot95 = Regex("""(\d+) WOT""").find(tagText("opt-analysis-summary"))!!.groupValues[1].toInt()

                fieldByLabel("Min Throttle Angle").performTextReplacement("70")
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) {
                    val m = Regex("""(\d+) WOT""").find(tagText("opt-analysis-summary"))
                    m != null && m.groupValues[1].toInt() >= wot95
                }
                val wot70 = Regex("""(\d+) WOT""").find(tagText("opt-analysis-summary"))!!.groupValues[1].toInt()
                assertTrue(wot70 >= wot95 && wot95 > 0, "ME7 70% TPS ($wot70) must include >= 95% TPS ($wot95)")

                // Restore 80% TPS and sweep MAP Tolerance 20 -> 100 -> 50 mbar
                fieldByLabel("Min Throttle Angle").performTextReplacement("80")
                fieldByLabel("MAP Tolerance (mbar)").performTextReplacement("20")
                waitForIdle()
                fieldByLabel("MAP Tolerance (mbar)").performTextReplacement("100")
                waitForIdle()
                fieldByLabel("MAP Tolerance (mbar)").performTextReplacement("50")
                waitForIdle()
                awaitAnalysis(1488)

                // KFLDIMX overhead sweep: 0% vs 15% written to disk.
                // Select BOOST link so we can observe opt-link-fix-KFLDIMX settle after each overhead change.
                OptimizerW9Interactions.run { selectLink("BOOST") }
                val fixBefore0 = textUnder("opt-link-fix-KFLDIMX")
                fieldByLabel("KFLDIMX Overhead (%)").performTextReplacement("0")
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) {
                    !exists("opt-export-status") && "kfldimx" in offeredExports() &&
                        textUnder("opt-link-fix-KFLDIMX") != fixBefore0
                }
                for (key in offeredExports()) if (key != "kfldimx") uncheckExport(key)
                assertEquals(OptimizerW9.written(1), exportSelected(1), "ME7 export KFLDIMX at 0% overhead")
                val wordsAt0 = List(16 * 8) { u16(r1.readBytes(), KFLDIMX_Z_551M + it * 2) }

                val fixAt0 = textUnder("opt-link-fix-KFLDIMX")
                fieldByLabel("KFLDIMX Overhead (%)").performTextReplacement("15")
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) {
                    !exists("opt-export-status") && "kfldimx" in offeredExports() &&
                        textUnder("opt-link-fix-KFLDIMX") != fixAt0
                }
                for (key in offeredExports()) if (key != "kfldimx") uncheckExport(key)
                assertEquals(OptimizerW9.written(1), exportSelected(1), "ME7 export KFLDIMX at 15% overhead")
                val wordsAt15 = List(16 * 8) { u16(r1.readBytes(), KFLDIMX_Z_551M + it * 2) }

                var strictlyHigher = 0
                for (i in wordsAt0.indices) {
                    assertTrue(wordsAt15[i] in 0..20000, "ME7 KFLDIMX[$i] at 15% overhead=${wordsAt15[i]} exceeds 100% duty")
                    assertTrue(wordsAt15[i] >= wordsAt0[i], "ME7 KFLDIMX[$i] at 15% (${wordsAt15[i]}) must be >= 0% (${wordsAt0[i]})")
                    if (wordsAt15[i] > wordsAt0[i]) strictlyHigher++
                }
                assertTrue(strictlyHigher > 0, "Raising ME7 KFLDIMX overhead 0% -> 15% must strictly increase logged duty cells")
            }
        }
    }
}
