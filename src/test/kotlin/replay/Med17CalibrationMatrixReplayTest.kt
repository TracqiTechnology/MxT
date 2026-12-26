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
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import data.project.ProjectStore
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.krkte.KrkteCalculator
import domain.model.presets.FuelPresets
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
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.analyzedPressures
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Parameterized UI calibration-variation matrix for MED17.1.62 (404E).
 *
 * Sweeps realistic tuner knob variations through the real Compose UI, clicks Write, and verifies
 * independent Funktionsrahmen math, clamping/refusal guards, and exact disk BIN bytes across:
 *  1. Fueling & Dual Injection: ID980/ID1700x on E85, Injector Offset slider (+12% / -10% / reset),
 *     Dual Fuel Mode (E0 + E100 side-by-side), Bernoulli pressure changes (4->5 bar PFI, 200->250 bar DI),
 *     pressure-compensated toggle, and 0% / 70% / 100% port share extremes.
 *  2. KFLMIOP / KFLMIRL / KFZW asymmetric boost targets (4000/3200, 5000/3800), near-ceiling 5800/5500,
 *     and iterative multi-revision calibration (R0 -> R1 scale up 5200/5200 -> R2 scale down 3500/3200).
 *  3. Fuel Trim settings matrix (strict vs relaxed threshold/minSamples/maxStdDev) across all 6 real
 *     DS1 logs (including `2025-01-21_16.24.32_log(1).csv` and `2026-03-22_18.13.11_log.csv`) plus a
 *     second-pass R1 -> R2 trim on top of an already-trimmed BIN.
 *  4. Optimizer parameter sweeps (KFLDIMX overhead 5% vs 25%, WOT throttle threshold 70% vs 95%,
 *     MAP tracking tolerance 20 vs 100 mbar) verifying monotonic duty scaling capped at 100%.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class Med17CalibrationMatrixReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)

        const val XDF_404E = "example/med17/404E/404E_normal.xdf"
        const val BIN_404E_STOCK = "example/med17/404E/MED17_1_62_STOCK.bin"

        val ALL_6_DS1_LOGS = listOf(
            "example/med17/logs/2023-05-19_21.08.33_log.csv",
            "example/med17/logs/2023-05-19_21.31.12_log.csv",
            "example/med17/logs/2024-05-19_00.38.06_log.csv",
            "example/med17/logs/2024-10-25_17.50.39_log.csv",
            "example/med17/logs/2025-01-21_16.24.32_log(1).csv",
            "example/med17/logs/2026-03-22_18.13.11_log.csv",
        )

        const val KFLDIMX_Z = 0x4D3E2
        const val KRKTE_FACTOR = 1.0 / 96000.0
    }

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun prepare404eCarFiles(prefix: String): File {
        val carDir = tempDir(prefix)
        val binSrc = PrivateTestData.file(BIN_404E_STOCK)
        val xdfSrc = PrivateTestData.file(XDF_404E)
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        return binSrc.copyTo(File(carDir, binSrc.name))
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    private fun SkikoComposeUiTest.fieldByLabel(label: String, occurrence: Int = 0) =
        onAllNodes(hasSetTextAction() and hasText(label, substring = true))[occurrence]

    // ── 1. Fueling E85 / ID980 / ID1700x + Offset Slider + Dual Fuel + Dual Injection Pressure Matrix ──

    @Test
    fun `MED17 Fueling and Dual Injection sweep E85 big injectors, offset slider, dual-fuel mode, pressure changes, and port share extremes`() {
        val stockBin = prepare404eCarFiles("mxt-med17-fuel-matrix")
        val storeRoot = tempDir("mxt-med17-fuel-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("MED17 Fuel Matrix")
            val car = createCar(chooser, stockBin, "RS3 Fuel Matrix", chooseProfileOption = 0)
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE_GDI) != null
            }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            // 1a. KRKATE_PFI: ID980 + E85 (stoich 9.8, density 0.785)
            openStep(CalibrationStepId.INJECTORS, "Fueling")
            waitUntil(timeoutMillis = WAIT_MS) { exists("krkte-bin-value") && text("krkte-bin-value") == "In BIN: 0.238396 ms/%" }
            InjectionW7.run { fieldHolding("0.755") }.performScrollTo().performTextReplacement("0.785")
            InjectionW7.run { fieldHolding("14.7") }.performScrollTo().performTextReplacement("9.8")
            InjectionW7.run { fieldHolding("145.0") }.performScrollTo().performTextReplacement("980")
            waitForIdle()

            val expectedId980E85 = KrkteCalculator.calculateKrkte(1.2929, 2.48 / 5.0, 980.0, 0.785, 9.8)
            val displayed980 = text("krkte-result").toDouble()
            assertEquals(expectedId980E85, displayed980, 1e-4, "ID980 E85 KRKATE must match FR formula")

            onNodeWithText("Write KRKATE to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val raw980 = u16(r1.readBytes(), InjectionW7.KRKTE_PFI)
            assertEquals((expectedId980E85 / KRKTE_FACTOR).roundToInt().toDouble(), raw980.toDouble(), 1.0, "ID980 E85 raw word on disk")

            // 1b. Injector Offset Slider (+12%) must adjust BOTH displayed KRKATE AND written BIN word!
            val slider = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            slider.performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(12f) }
            waitForIdle()
            val expectedPlus12 = expectedId980E85 * 1.12
            assertEquals(expectedPlus12, text("krkte-result").toDouble(), 1e-4, "+12% offset must scale displayed KRKATE")

            onNodeWithText("Write KRKATE to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val rawPlus12 = u16(r1.readBytes(), InjectionW7.KRKTE_PFI)
            assertEquals((expectedPlus12 / KRKTE_FACTOR).roundToInt().toDouble(), rawPlus12.toDouble(), 1.0, "+12% offset must land on disk")
            assertTrue(rawPlus12 > raw980, "+12% offset must strictly increase stored KRKATE_PFI word")

            // Move slider to -10%, verify smaller word, then Reset back to 0%
            slider.performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(-10f) }
            waitForIdle()
            assertEquals(expectedId980E85 * 0.90, text("krkte-result").toDouble(), 1e-4, "-10% offset")
            onNodeWithText("Reset").performScrollTo().performClick()
            waitForIdle()
            assertEquals(expectedId980E85, text("krkte-result").toDouble(), 1e-4, "Reset returns to 0% offset")

            // 1c. Dual Fuel Mode (E0 + E100 side-by-side): verify both cards render with FR ratio
            onNodeWithTag("krkte-dual-fuel-toggle").performScrollTo().performClick()
            waitForIdle()
            val dualNodes = onAllNodesWithTag("krkte-result").fetchSemanticsNodes()
            assertEquals(2, dualNodes.size, "Dual Fuel Mode must render both E0 and E100 result cards")
            val dualVals = dualNodes.map { node ->
                node.config[SemanticsProperties.Text].joinToString("") { it.text }.toDouble()
            }
            val expectedE0 = KrkteCalculator.calculateKrkte(1.2929, 2.48 / 5.0, 980.0, FuelPresets.E0.densityGPerCc, FuelPresets.E0.stoichAfr)
            val expectedE100 = KrkteCalculator.calculateKrkte(1.2929, 2.48 / 5.0, 980.0, FuelPresets.E100.densityGPerCc, FuelPresets.E100.stoichAfr)
            assertEquals(expectedE0, dualVals[0], 1e-4, "E0 KRKATE card")
            assertEquals(expectedE100, dualVals[1], 1e-4, "E100 KRKATE card")
            assertTrue(dualVals[1] > dualVals[0], "E100 must require larger KRKATE than E0")
            // Turn Dual Fuel Mode back off
            onNodeWithTag("krkte-dual-fuel-toggle").performScrollTo().performClick()
            waitForIdle()

            // 1d. Giant ID1700x + E85 (small KRKATE near quantization floor) -> write & verify exact disk word
            InjectionW7.run { fieldHolding("980") }.performScrollTo().performTextReplacement("1700")
            waitForIdle()
            val expected1700 = KrkteCalculator.calculateKrkte(1.2929, 2.48 / 5.0, 1700.0, 0.785, 9.8)
            assertEquals(expected1700, text("krkte-result").toDouble(), 1e-4, "ID1700x E85 KRKATE")
            onNodeWithText("Write KRKATE to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val raw1700 = u16(r1.readBytes(), InjectionW7.KRKTE_PFI)
            assertEquals((expected1700 / KRKTE_FACTOR).roundToInt().toDouble(), raw1700.toDouble(), 1.0, "ID1700x E85 raw word")
            assertTrue(raw1700 in 1 until raw980, "ID1700x word ($raw1700) must be positive and below ID980 ($raw980)")

            // 1e. Dual Injection Port tab: upgrade 980 cc/min @ 4.0 bar ref -> 1300 cc/min @ 5.0 bar ref.
            // Both flow rates are normalized to the car's same fuel rail via Bernoulli (Q_actual ∝ Q_rated / sqrt(P_ref)):
            //   new_krkte = current * (Q_old / Q_new) * sqrt(P_new_ref / P_old_ref)
            openStep(CalibrationStepId.INJECTORS, "Dual Injection")
            val currentPfiBefore = raw1700 * KRKTE_FACTOR
            InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("980")
            InjectionW7.run { field("Fuel Pressure (bar, gauge)", 0) }.performScrollTo().performTextReplacement("4.0")
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("1300")
            InjectionW7.run { field("Fuel Pressure (bar, gauge)", 1) }.performScrollTo().performTextReplacement("5.0")
            onNodeWithText("Calculate Port KRKATE Scale Factor").performScrollTo().performClick()
            waitForIdle()
            val expectedPfiScale = (980.0 / 1300.0) * sqrt(5.0 / 4.0)
            val expectedPfiAfter = currentPfiBefore * expectedPfiScale
            onNodeWithText("Write KRKATE_PFI to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val rawPfiPress = u16(r1.readBytes(), InjectionW7.KRKTE_PFI)
            assertEquals((expectedPfiAfter / KRKTE_FACTOR).roundToInt().toDouble(), rawPfiPress.toDouble(), 1.0, "Port Bernoulli 4->5 bar ref word")

            // 1f. Dual Injection Direct tab: upgrade 380 cc/min @ 200 bar ref -> 500 cc/min @ 250 bar ref!
            openView("Direct Injector")
            val currentGdiBefore = u16(r1.readBytes(), InjectionW7.KRKTE_GDI) * KRKTE_FACTOR
            InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("380")
            InjectionW7.run { field("Fuel Pressure (bar, absolute)", 0) }.performScrollTo().performTextReplacement("200.0")
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("500")
            InjectionW7.run { field("Fuel Pressure (bar, absolute)", 1) }.performScrollTo().performTextReplacement("250.0")
            onNodeWithText("Calculate DI KRKATE Scale Factor").performScrollTo().performClick()
            waitForIdle()
            val expectedGdiAfter = currentGdiBefore * (380.0 / 500.0) * sqrt(250.0 / 200.0)
            onNodeWithText("Write KRKATE_GDI to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val rawGdiPress = u16(r1.readBytes(), InjectionW7.KRKTE_GDI)
            assertEquals((expectedGdiAfter / KRKTE_FACTOR).roundToInt().toDouble(), rawGdiPress.toDouble(), 1.0, "DI Bernoulli 200->250 bar ref word")

            // 1g. Split Calculator: sweep 0%, 70%, 100% manual port share + pressure-compensated toggle
            openView("Split Calculator")
            onNodeWithTag("pfi-krkte-port").performScrollTo().performTextReplacement("0.040")
            onNodeWithTag("pfi-krkte-direct").performScrollTo().performTextReplacement("0.025")
            onNodeWithTag("pfi-target-rpm").performScrollTo().performTextReplacement("6000")
            onNodeWithTag("pfi-target-load").performScrollTo().performTextReplacement("180")
            onNode(hasText("Manual") and hasClickAction()).performScrollTo().performClick()
            waitForIdle()

            for (share in listOf("0", "70", "100")) {
                onNodeWithTag("pfi-manual-share").performScrollTo().performTextReplacement(share)
                waitForIdle()
                onNodeWithTag("pfi-calculate").performScrollTo().performClick()
                waitForIdle()
                val summary = tagText("pfi-log-status")
                assertFalse("NaN" in summary || "∞" in summary || "Infinity" in summary, "Split $share% must be finite: $summary")
                if (share == "0") assertTrue("Port (PFI) on-time:   0.0000 ms" in summary, "0% share -> 0 ms PFI: $summary")
                if (share == "100") assertTrue("Direct (GDI) on-time: 0.0000 ms" in summary, "100% share -> 0 ms GDI: $summary")
            }

            // Toggle pressure-compensated checkbox ON vs OFF at 50% share and verify effective KRKATE changes
            onNodeWithTag("pfi-manual-share").performScrollTo().performTextReplacement("50")
            InjectionW7.run { field("Manifold gauge (bar)", 0) }.performScrollTo().performTextReplacement("1.5")
            onNodeWithTag("pfi-calculate").performScrollTo().performClick()
            waitForIdle()
            val uncompText = tagText("pfi-log-status")
            onNodeWithTag("pfi-pressure-compensated").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("pfi-calculate").performScrollTo().performClick()
            waitForIdle()
            val compText = tagText("pfi-log-status")
            assertTrue(uncompText != compText, "Pressure-compensated toggle must change effective KRKATE/on-time")
        }
    }

    // ── 2. KFLMIOP / KFLMIRL / KFZW Asymmetric Boost + Iterative R0 -> R1 -> R2 Scale Up & Down ──

    @Test
    fun `MED17 KFLMIOP and KFLMIRL sweep asymmetric boost targets and iterative R0 to R1 scale-up then R2 scale-down`() {
        val stockBin = prepare404eCarFiles("mxt-med17-boost-matrix")
        val stockBytes = stockBin.readBytes()
        val pair = BinSweepPairs.all.single { it.platform == "MED17" && it.label == "404E stock" }
        val variant = TunerSession404e.variantOf(pair)
        val storeRoot = tempDir("mxt-med17-boost-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("MED17 Boost Matrix")
            val car = createCar(chooser, stockBin, "RS3 Boost Matrix", chooseProfileOption = 0)
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null
            }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            // Sweep asymmetric boost regimes + high boost inside R1:
            //  (4000 MAP / 3200 Boost), (5000 MAP / 3800 Boost), (5200 MAP / 5200 Boost)
            // Hand-derived for the DAZA profile (FR load equation, 1030 mbar ambient).
            // (boost * 1.016 - 70 * 1030/1013) * 0.106 * 273/274.92 * 673.425/731.334 (vpsspls 1, #299).
            // 404E KFLMIOP X[13] at 0x4FCDE + 26 is a truncated LE word, 0.0234375 % per count.
            val loadByBoost = mapOf("3200" to (308.223834 to 13150), "3800" to (367.309292 to 15671),
                "5200" to (505.175361 to 21554))
            val regimes = listOf(
                Triple("4000", "3200", 8000.0),
                Triple("5000", "3800", 8500.0),
                Triple("5200", "5200", 9000.0),
            )
            for ((mapStr, boostStr, rpmTop) in regimes) {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement(mapStr)
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement(boostStr)
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_15", rpmTop.toInt().toString())
                waitForIdle()

                // Rescaled KFLMIOP load axis spans up to maxBoostPressure; maxMapPressure scales torque ceiling.
                val (expectedMaxLoad, expectedWord) = loadByBoost.getValue(boostStr)
                val shownX = axisTexts("kfmiop-shared-x", 14).last().toDouble()
                assertEquals(expectedMaxLoad, shownX, 0.25, "KFLMIOP max load for $mapStr/$boostStr")

                clickPageWrite()
                confirmTorqueWrite(PrivateTestData.file(XDF_404E)) { r1.readBytes() }
                assertTrue(pageStatus().contains("Written successfully"), "KFLMIOP write $mapStr/$boostStr")
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    iop != null && abs(iop.xAxis.last() - expectedMaxLoad) < 0.25 && abs(iop.yAxis.last() - rpmTop) < 1.0
                }
                assertEquals(expectedWord, u16(r1.readBytes(), 0x4FCF8), "R1 load for $mapStr/$boostStr")
                val analyzed = analyzedPressures()
                assertEquals(boostStr, analyzed[1], "Analyzed Boost pressure after $mapStr/$boostStr")

                // Chain to KFLMIRL and verify exact inverse on disk for this regime!
                assertKfmirlFollows("KFLMIRL")
                val r1Bytes = r1.readBytes()
                val minReachable = if (mapStr == boostStr) 150 else 100
                val invErr = TunerSession404e.inverseViolation(variant, r1Bytes, minChecked = minReachable)
                assertTrue(invErr == null, "KFLMIRL inverse violation at $mapStr/$boostStr: $invErr")
            }

            // Finish R1 at 5200/5200 + 9000 RPM, then create draft R2 and SCALE BACK DOWN to 3500/3200 + 7500 RPM!
            click("draft-finish")
            waitForTag("draft-finish-name")
            typeInto("draft-finish-name", "R1 5200")
            click("draft-finish-confirm")
            waitForTag("draft-bar")
            val r1FinalBytes = store.revisionBin(car.id, 1).readBytes()

            click("draft-create")
            waitForTag("draft-banner")
            val r2 = draftBin(store, car.id, 2)

            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3500")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("3200")
            waitForIdle()
            editCell("kfmiop-output-y_cell_0_15", "7500")
            waitForIdle()
            clickPageWrite()
            confirmTorqueWrite(PrivateTestData.file(XDF_404E)) { r2.readBytes() }
            assertTrue(pageStatus().contains("Written successfully"), "R2 downscale KFLMIOP")
            val (expectedDownLoad, downWord) = loadByBoost.getValue("3200")
            assertEquals(downWord, u16(r2.readBytes(), 0x4FCF8), "R2 load after scale-down")
            awaitMapParsed {
                val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                iop != null && abs(iop.xAxis.last() - expectedDownLoad) < 0.25 && abs(iop.yAxis.last() - 7500.0) < 1.0
            }

            assertKfmirlFollows("KFLMIRL")

            val r2Bytes = r2.readBytes()
            val downInvErr = TunerSession404e.inverseViolation(variant, r2Bytes, minChecked = 100)
            assertTrue(downInvErr == null, "R2 downscaled KFLMIRL inverse violation: $downInvErr")
            assertFalse(r2Bytes.contentEquals(r1FinalBytes), "R2 downscaled BIN must differ from R1 5200 BIN")
            assertContentEquals(stockBytes, store.revisionBin(car.id, 0).readBytes(), "R0 untouched")
            assertContentEquals(r1FinalBytes, store.revisionBin(car.id, 1).readBytes(), "R1 untouched while editing R2")
        }
    }

    // ── 3. Fuel Trim Settings Matrix across ALL 6 DS1 Logs + Iterative R1 -> R2 Second-Pass Trim ──

    @Test
    fun `MED17 Fuel Trim sweeps strict vs relaxed settings across all 6 real DS1 logs and performs second-pass R1 to R2 trim`() {
        val stockBin = prepare404eCarFiles("mxt-med17-ft-matrix")
        val logsDir = tempDir("mxt-med17-ft-all6")
        val all6 = ALL_6_DS1_LOGS.map { rel ->
            val src = PrivateTestData.file(rel)
            src.copyTo(File(logsDir, src.name))
        }
        val storeRoot = tempDir("mxt-med17-ft-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("MED17 FT Matrix")
            val car = createCar(chooser, stockBin, "RS3 FT Matrix", chooseProfileOption = 0)
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { FuelTrimBulkApply.enumerateRkwTables(it).size == FuelTrimW3.RKW_TABLES }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            openStep(CalibrationStepId.FUEL_TRIM)
            // Import ALL 6 real DS1 logs (including 2025-01-21_16.24.32_log(1).csv & 2026-03-22_18.13.11_log.csv)!
            importOnTool(chooser, all6)
            waitUntil(timeoutMillis = 120_000L) {
                exists("fuel-trim-status") && tagText("fuel-trim-status").startsWith("✓ Loaded 6 file(s)")
            }

            fun extractCorrectedBinCount(status: String): Int {
                val m = Regex("""(\d+) bins with corrections""").find(status)
                return m?.groupValues?.get(1)?.toInt() ?: 0
            }

            // Expand Analysis Settings panel
            onNodeWithText("Analysis Settings").performScrollTo().performClick()
            waitForTag("fuel-trim-threshold")

            // 3a. Strict settings: high threshold (5.0%), high minSamples (50), tight stdDev (2.0%)
            onNodeWithTag("fuel-trim-threshold").performScrollTo().performTextReplacement("5.0")
            onNodeWithTag("fuel-trim-minimum-samples").performScrollTo().performTextReplacement("50")
            onNodeWithTag("fuel-trim-max-stddev").performScrollTo().performTextReplacement("2.0")
            onNodeWithTag("fuel-trim-max-rpm-change").performScrollTo().performTextReplacement("300")
            onNodeWithTag("fuel-trim-max-lambda-deviation").performScrollTo().performTextReplacement("0.02")
            onNodeWithTag("fuel-trim-apply-settings").performScrollTo().performClick()
            waitForIdle()
            val strictStatus = tagText("fuel-trim-status")
            val strictBins = extractCorrectedBinCount(strictStatus)

            // 3b. Relaxed settings: low threshold (0.5%), low minSamples (3), wide stdDev (25.0%)
            onNodeWithTag("fuel-trim-threshold").performScrollTo().performTextReplacement("0.5")
            onNodeWithTag("fuel-trim-minimum-samples").performScrollTo().performTextReplacement("3")
            onNodeWithTag("fuel-trim-max-stddev").performScrollTo().performTextReplacement("25.0")
            onNodeWithTag("fuel-trim-max-rpm-change").performScrollTo().performTextReplacement("1500")
            onNodeWithTag("fuel-trim-max-lambda-deviation").performScrollTo().performTextReplacement("0.10")
            onNodeWithTag("fuel-trim-apply-settings").performScrollTo().performClick()
            waitForIdle()
            val relaxedStatus = tagText("fuel-trim-status")
            val relaxedBins = extractCorrectedBinCount(relaxedStatus)
            assertTrue(
                relaxedBins > strictBins && relaxedBins >= 10,
                "Relaxed settings ($relaxedBins bins: '$relaxedStatus') must accept strictly more bins than strict ($strictBins bins: '$strictStatus')"
            )

            // 3c. Apply bulk write to all 63 rk_w tables on R1 -> finish R1
            onNodeWithText("Show (", substring = true).performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("fuel-trim-bulk-apply").performScrollTo().performClick()
            waitUntil(timeoutMillis = 300_000L) {
                exists("fuel-trim-bulk-status") && tagText("fuel-trim-bulk-status").startsWith("✓")
            }
            assertEquals(FuelTrimW3.BULK_DONE, tagText("fuel-trim-bulk-status"))
            val r1Trimmed = r1.readBytes()

            click("draft-finish")
            waitForTag("draft-finish-name")
            typeInto("draft-finish-name", "R1 Trimmed Pass 1")
            click("draft-finish-confirm")
            waitForTag("draft-bar")

            // 3d. Create draft R2, import a distinct copy of 2025-01-21_16.24.32_log(1).csv onto R1,
            //     and apply a SECOND-PASS Fuel Trim on top of R1's already-trimmed rk_w tables!
            click("draft-create")
            waitForTag("draft-banner")
            val r2 = draftBin(store, car.id, 2)

            val pass2Log = File(logsDir, "pass2_2025-01-21_16.24.32_log.csv").apply {
                // Append a single trailing newline so RevisionLogStore SHA-256 dedupe treats it as a new R1 log
                writeBytes(all6[4].readBytes() + "\n".toByteArray())
            }
            importOnTool(chooser, listOf(pass2Log), revision = 1)
            waitUntil(timeoutMillis = 120_000L) {
                toolLogsLabel("tool-logs") == "1 log from Rev. 1" &&
                    exists("fuel-trim-status") && tagText("fuel-trim-status").startsWith("✓ Loaded 1 file(s)")
            }
            onNodeWithTag("fuel-trim-bulk-apply").performScrollTo().performClick()
            waitUntil(timeoutMillis = 300_000L) {
                exists("fuel-trim-bulk-status") && tagText("fuel-trim-bulk-status").startsWith("✓")
            }
            assertEquals(FuelTrimW3.BULK_DONE, tagText("fuel-trim-bulk-status"))
            val r2Trimmed = r2.readBytes()
            assertContentEquals(r1Trimmed, store.revisionBin(car.id, 1).readBytes(), "R1 untouched during R2 pass 2")
            // All 63 rk_w tables in R2 must decode to finite positive values
            awaitMapParsed { maps ->
                val tables = FuelTrimBulkApply.enumerateRkwTables(maps)
                tables.size == FuelTrimW3.RKW_TABLES && tables.all { t ->
                    t.map.zAxis.all { row -> row.all { it.isFinite() && it >= 0.0 } }
                }
            }
        }
    }

    // ── 4. Optimizer Parameter Sweep (Overhead 5% vs 25%, WOT TPS 70 vs 95, MAP Tolerance 20 vs 100) ──

    @Test
    fun `MED17 Optimizer sweeps KFLDIMX overhead, WOT throttle threshold, and MAP tolerance and writes monotonically bounded duty`() {
        val stockBin = prepare404eCarFiles("mxt-med17-opt-matrix")
        val logsDir = tempDir("mxt-med17-opt-logs")
        val wot1 = PrivateTestData.file(ALL_6_DS1_LOGS[1]).copyTo(File(logsDir, "2023-05-19_21.31.12_log.csv"))
        val wot2 = PrivateTestData.file(ALL_6_DS1_LOGS[3]).copyTo(File(logsDir, "2024-10-25_17.50.39_log.csv"))
        val storeRoot = tempDir("mxt-med17-opt-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = WINDOW) {
                addCustomer("MED17 Opt Matrix")
                val car = createCar(chooser, stockBin, "RS3 Opt Matrix", chooseProfileOption = 0)
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX) != null }

                click("draft-create")
                waitForTag("draft-banner")
                val r1 = draftBin(store, car.id, 1)

                importOnTool(chooser, listOf(wot1, wot2))
                awaitAnalysis(584)

                // Open Optimizer Parameters panel
                click("opt-settings")
                waitForIdle()

                // 4a. WOT Throttle Angle sweep: 95% must select <= WOT rows than 70%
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
                assertTrue(wot70 >= wot95 && wot95 > 0, "70% TPS ($wot70) must include >= 95% TPS ($wot95)")

                // Restore 80% TPS and sweep MAP Tolerance 20 -> 100 -> 50 mbar
                fieldByLabel("Min Throttle Angle").performTextReplacement("80")
                fieldByLabel("MAP Tolerance (mbar)").performTextReplacement("20")
                waitForIdle()
                fieldByLabel("MAP Tolerance (mbar)").performTextReplacement("100")
                waitForIdle()
                fieldByLabel("MAP Tolerance (mbar)").performTextReplacement("50")
                waitForIdle()
                awaitAnalysis(584)

                // 4b. KFLDIMX Overhead sweep: write at 5% overhead, then write at 25% overhead
                fieldByLabel("KFLDIMX Overhead (%)").performTextReplacement("5")
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) { !exists("opt-export-status") && "kfldimx" in offeredExports() }
                for (key in offeredExports()) if (key != "kfldimx") uncheckExport(key)
                assertEquals(OptimizerW9.written(1), exportSelected(1), "Export KFLDIMX at 5% overhead")
                val wordsAt5 = List(16 * 8) { u16(r1.readBytes(), KFLDIMX_Z + it * 2) }

                // Changing overhead 5% -> 25% must automatically re-run Optimizer and clear stale write status!
                fieldByLabel("KFLDIMX Overhead (%)").performTextReplacement("25")
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) { !exists("opt-export-status") && "kfldimx" in offeredExports() }
                for (key in offeredExports()) if (key != "kfldimx") uncheckExport(key)
                assertEquals(OptimizerW9.written(1), exportSelected(1), "Export KFLDIMX at 25% overhead")
                val wordsAt25 = List(16 * 8) { u16(r1.readBytes(), KFLDIMX_Z + it * 2) }

                // Every KFLDIMX word at 25% overhead must be >= word at 5% overhead AND <= 20000 (100% duty)!
                var strictlyHigher = 0
                for (i in wordsAt5.indices) {
                    assertTrue(wordsAt25[i] in 0..20000, "KFLDIMX[$i] at 25% overhead=${wordsAt25[i]} exceeds 100% duty cap")
                    assertTrue(wordsAt25[i] >= wordsAt5[i], "KFLDIMX[$i] at 25% (${wordsAt25[i]}) must be >= 5% (${wordsAt5[i]})")
                    if (wordsAt25[i] > wordsAt5[i]) strictlyHigher++
                }
                assertTrue(strictlyHigher > 0, "Raising KFLDIMX overhead 5% -> 25% must strictly increase logged duty cells")
            }
        }
    }
}
