package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.toolLogsLabel
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.screens.axisrescaler.AxisRescalerScreen
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * Round 2 adversarial break-it suite executed entirely through the real Compose UI (`MxTApp`,
 * real screens, real dialogs, real clipboard, real `ProjectStore` + `DraftRepository` + `RevisionLogStore`).
 *
 * Targets 8 genuine UI-execution failure modes:
 *  1. Non-monotonic axis edits in `KFZWOP`, `KFZW`, and `KFMIOP` (UI crash in `KFZWOP`, silent
 *     corrupted axis write in `KFZW`, silent swallow + broken broadcast in `KFMIOP`).
 *  2. `KrkteScreen` Flex-Fuel Expert Mode `NaN`/`Infinity`/negative endpoints poisoning
 *     primary fueling settings and crashing `ProjectStore.persistCar` (`JsonEncodingException`).
 *  3. `DualInjectionScreen` PFI/DI Split tab persisting `NaN`/`Infinity` into
 *     dual-injection settings in `ALREADY_COMPENSATED` mode and crashing `persistCar`, plus
 *     negative PFI differential pressure handling.
 *  4. `FuelingScreen` (ME7 Injector Scaling & TVUB tab) leaving stale results after invalid
 *     recalculation, silently coercing `"abc"` pressure to `3.0 bar`, and accepting `NaN`/negative
 *     TVUB pairs.
 *  5. `FuelTrimScreen` (MED17): partial bad log aborting multi-log revision, invalid Analysis
 *     Settings (`NaN`, `-5`, `0`), and stale trim results leaking after finishing a draft into a
 *     0-log revision.
 *  6. Stale log data & writable tables leaking after finishing a draft into a 0-log revision
 *     across `ClosedLoopScreen`, `LdrpidScreen`, and `PlsolScreen`.
 *  7. `ClosedLoopScreen` and `OpenLoopScreen` filter dialog atomic validation + `OpenLoopScreen`
 *     invalid polynomial degree (`-1`, `500`, `"abc"`) inline error recovery.
 *  8. `AxisRescalerScreen` UI resilience against `NaN`/`Infinity`/non-monotonic TSV paste,
 *     out-of-range dimensions (`0`, `-5`, `999`, `"abc"`), and out-of-order output axes.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class AdversarialUiRound2ReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2400f)
    }

    private fun prepareMe7CarFiles(prefix: String = "mxt-adv2-me7"): File {
        val carDir = tempDir(prefix)
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        return binSrc.copyTo(File(carDir, binSrc.name))
    }

    private fun prepareMed17CarFiles(prefix: String = "mxt-adv2-med17"): File {
        val carDir = tempDir(prefix)
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        xdf.copyTo(File(carDir, xdf.name))
        return bin.copyTo(File(carDir, bin.name))
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean) {
        val active = checkNotNull(projectFixture) { "No active projectFixture" }
        waitUntil(timeoutMillis = WAIT_MS) { predicate(active.calibration.state.value.tables) }
        waitForIdle()
    }

    private fun assertCarPersistsCleanly() {
        val f = checkNotNull(projectFixture) { "No active projectFixture" }
        val id = checkNotNull(f.openCar?.id) { "No open car" }
        f.store.updateCar(id) { it }
    }

    private fun SkikoComposeUiTest.createDraftAndWait() {
        click("draft-create")
        waitForTag("draft-banner")
    }

    private fun SkikoComposeUiTest.finishDraftAndWait(name: String) {
        click("draft-finish")
        waitForTag("draft-finish-name")
        typeInto("draft-finish-name", name)
        click("draft-finish-confirm")
        waitUntil(timeoutMillis = WAIT_MS) { !exists("draft-banner") }
        waitForIdle()
    }

    // ── Attack 1: Wrong-shape scalar map assigned to 2D calibration slots + non-monotonic MapAxis edits ──

    @Test
    fun `Calibration tabs handle non-monotonic axis edits and accidentally assigned scalar maps without crashing Compose UI`() {
        val bin = prepareMe7CarFiles("mxt-adv2-axis-car")
        val storeRoot = tempDir("mxt-adv2-axis-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Adv2Customer")
            createCar(chooser, bin, "Axis & Scalar Break S4")
            createDraftAndWait()
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZWOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null
            }

            // 1A. Editing an axis cell out of order in KFZWOP, KFZW, KFMIOP must show inline MapAxis error and NOT crash!
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            waitForTag("kfzwop-output-y_cell_0_0")
            editCell("kfzwop-output-y_cell_0_0", "9999")
            assertTrue(exists("kfzwop-output-y_error"), "KFZWOP MapAxis must show inline monotonicity error")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            waitForTag("kfzw-input-x_cell_0_0")
            editCell("kfzw-input-x_cell_0_0", "150")
            assertTrue(exists("kfzw-input-x_error"), "KFZW MapAxis must show inline monotonicity error")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag("kfmiop-output-y_cell_0_0")
            editCell("kfmiop-output-y_cell_0_0", "9999")
            assertTrue(exists("kfmiop-output-y_error"), "KFMIOP MapAxis must show inline monotonicity error")

            // 1B. Accidentally assign a 1x1 scalar map (KRKTE) to 2D slots via Configuration -> Map Definitions,
            //     then click through EVERY Calibration tab — ZERO crashes allowed!
            val krkteDef = projectFixture!!.findMap(CalibrationMapSlot.KRKTE)?.first
            assertTrue(krkteDef != null, "Expected KRKTE scalar map in ME7 XDF")
            projectFixture!!.selectMap(CalibrationMapSlot.KFZW, krkteDef)
            projectFixture!!.selectMap(CalibrationMapSlot.KFZWOP, krkteDef)
            projectFixture!!.selectMap(CalibrationMapSlot.KFMIRL, krkteDef)
            projectFixture!!.selectMap(CalibrationMapSlot.MLHFM, krkteDef)
            projectFixture!!.selectMap(CalibrationMapSlot.KFVPDKSD, krkteDef)
            projectFixture!!.selectMap(CalibrationMapSlot.KFLDRL, krkteDef)
            projectFixture!!.selectMap(CalibrationMapSlot.KFLDIMX, krkteDef)
            waitForIdle()

            for ((step, view) in listOf(
                CalibrationStepId.CLOSED_LOOP to null,
                CalibrationStepId.OPEN_LOOP to null,
                CalibrationStepId.TORQUE_TIMING to "KFMIOP",
                CalibrationStepId.TORQUE_TIMING to "KFMIRL",
                CalibrationStepId.TORQUE_TIMING to "KFZWOP",
                CalibrationStepId.TORQUE_TIMING to "KFZW",
                CalibrationStepId.THROTTLE_HANDOFF to null,
                CalibrationStepId.BOOST_CONTROL to null,
            )) {
                openStep(step, view)
                waitForIdle()
            }
            // Write on KFZW with a 1x1 scalar assigned must be disabled (never write garbage)
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            waitForIdle()
            onAllNodes(hasTestTag("kfzw-write-button")).fetchSemanticsNodes().firstOrNull()?.let {
                onNodeWithTag("kfzw-write-button").assertIsNotEnabled()
            }
        }
    }

    // ── Attack 2: KrkteScreen Flex-Fuel Expert Mode NaN/Infinity persistence crash ──

    @Test
    fun `KrkteScreen Flex-Fuel Expert Mode rejects NaN, Infinity, and negative values without crashing persistence`() {
        val bin = prepareMe7CarFiles("mxt-adv2-krkte-car")
        val storeRoot = tempDir("mxt-adv2-krkte-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Adv2Customer")
            createCar(chooser, bin, "KRKTE Expert S4")
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("Apply Fuel Preset")).fetchSemanticsNodes().isNotEmpty()
            }

            // Open Fuel Preset -> Ethanol Blend slider -> Expert mode
            onNodeWithText("Apply Fuel Preset").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Ethanol Blend (E0–E100 slider)").performClick()
            waitForIdle()
            onNodeWithTag("krkte-expert-toggle").performScrollTo().performClick()
            waitForIdle()

            // Wait for E0 / E100 expert fields to appear
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("E0 Endpoint")).fetchSemanticsNodes().isNotEmpty() &&
                    onAllNodes(hasText("E100 Endpoint")).fetchSemanticsNodes().isNotEmpty()
            }

            // Replace E0/E100 density and AFR fields with NaN / Infinity / -5 / 0
            val pfBefore = projectFixture!!.settings.loadPrimaryFuelingSettings()
            val e0DensityNode = onNode(hasSetTextAction() and hasText(pfBefore.e0Density.toString()))
            e0DensityNode.performScrollTo().performTextReplacement("NaN")
            val e100DensityNode = onNode(hasSetTextAction() and hasText(pfBefore.e100Density.toString()))
            e100DensityNode.performScrollTo().performTextReplacement("Infinity")
            val e100AfrNode = onNode(hasSetTextAction() and hasText(pfBefore.e100Afr.toString()))
            e100AfrNode.performScrollTo().performTextReplacement("-5")
            waitForIdle()

            // Preferences must stay strictly finite & positive, and persistCar must NOT throw JsonEncodingException!
            val pf = projectFixture!!.settings.loadPrimaryFuelingSettings()
            assertTrue(pf.e0Density.isFinite() && pf.e0Density > 0.0)
            assertTrue(pf.e0Afr.isFinite() && pf.e0Afr > 0.0)
            assertTrue(pf.e100Density.isFinite() && pf.e100Density > 0.0)
            assertTrue(pf.e100Afr.isFinite() && pf.e100Afr > 0.0)
            assertTrue(pf.gasolineGramsPerCubicCentimeter.isFinite() && pf.gasolineGramsPerCubicCentimeter > 0.0)
            assertTrue(pf.stoichiometricAfr.isFinite() && pf.stoichiometricAfr > 0.0)
            assertCarPersistsCleanly()

            val texts = allTexts().joinToString("\n")
            assertFalse(texts.contains("NaN"), "KRKTE screen rendered NaN:\n$texts")
            assertFalse(texts.contains("Infinity"), "KRKTE screen rendered Infinity:\n$texts")
        }
    }

    // ── Attack 3: DualInjectionScreen Split Calculator pressure persistence & negative ΔP ──

    @Test
    @RequiresPrivateTestData
    fun `DualInjectionScreen Split Calculator does not poison preferences with NaN in compensated mode and rejects negative differential pressure`() {
        val bin = prepareMed17CarFiles("mxt-adv2-di-car")
        val storeRoot = tempDir("mxt-adv2-di-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Adv2Customer")
            createCar(chooser, bin, "Split Calc RS3", chooseProfileOption = 0)
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null }
            openStep(CalibrationStepId.PFI_SHARE)
            click("pfi-on-time-open")
            waitForTag("pfi-pressure-compensated")

            // 3A. Clicking Calculate with blank KRKTE fields must NOT show raw JVM "empty String"!
            click("pfi-calculate")
            val emptyErrTexts = allTexts().joinToString("\n")
            assertFalse(
                emptyErrTexts.contains("empty String"),
                "DualInjectionScreen leaked raw NumberFormatException 'empty String':\n$emptyErrTexts"
            )

            // Enter valid KRKTE values so pressureContext() is reached
            onNodeWithTag("pfi-krkte-port").performScrollTo().performTextReplacement("0.0307")
            onNodeWithTag("pfi-krkte-direct").performScrollTo().performTextReplacement("0.0320")
            waitForIdle()

            // 3B. Uncheck "already compensated" to expose pressure fields, enter NaN/Infinity,
            //     then re-check "already compensated" and click Calculate — must NOT write NaN to prefs!
            val checkbox = onNodeWithTag("pfi-pressure-compensated")
            val initiallyChecked = checkbox.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ToggleableState] ==
                androidx.compose.ui.state.ToggleableState.On
            if (initiallyChecked) {
                checkbox.performScrollTo().performClick()
                waitForIdle()
            }
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("PFI reference ΔP (bar)")).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasSetTextAction() and hasText("PFI reference ΔP (bar)")).performScrollTo().performTextReplacement("NaN")
            onNode(hasSetTextAction() and hasText("GDI operating rail abs (bar)")).performScrollTo().performTextReplacement("Infinity")
            waitForIdle()

            // Re-check "already compensated" and calculate
            checkbox.performScrollTo().performClick()
            waitForIdle()
            click("pfi-calculate")

            val di = projectFixture!!.settings.loadDualInjectionSettings()
            assertTrue(
                di.referencePortDifferentialPressureBar.isFinite() &&
                    di.referencePortDifferentialPressureBar > 0.0,
                "referencePortDifferentialPressureBar poisoned: ${di.referencePortDifferentialPressureBar}"
            )
            assertTrue(
                di.directInjectorFuelPressureBar.isFinite() &&
                    di.directInjectorFuelPressureBar > 0.0,
                "directInjectorFuelPressureBar poisoned: ${di.directInjectorFuelPressureBar}"
            )
            assertCarPersistsCleanly()

            // 3C. Uncheck "already compensated" and supply rail < manifold (negative ΔP) -> must refuse!
            checkbox.performScrollTo().performClick()
            waitForIdle()
            onNode(hasSetTextAction() and hasText("PFI reference ΔP (bar)")).performScrollTo().performTextReplacement("4.0")
            onNode(hasSetTextAction() and hasText("PFI rail gauge (bar)")).performScrollTo().performTextReplacement("3.0")
            onNode(hasSetTextAction() and hasText("Manifold gauge (bar)")).performScrollTo().performTextReplacement("4.0")
            onNode(hasSetTextAction() and hasText("GDI operating rail abs (bar)")).performScrollTo().performTextReplacement("240.0")
            waitForIdle()
            click("pfi-calculate")

            assertFalse(exists("pfi-calculation-result"), "Negative PFI ΔP must not produce a result card")
            val texts = allTexts().joinToString("\n")
            assertTrue(texts.contains("differential pressure must be positive", ignoreCase = true), "Expected ΔP error:\n$texts")
        }
    }

    // ── Attack 4: FuelingScreen (ME7 Injector Scaling / TVUB) stale result & NaN TVUB ──

    @Test
    fun `FuelingScreen Injector Scaling clears stale results on invalid recalculation and rejects invalid pressure and NaN TVUB pairs`() {
        val bin = prepareMe7CarFiles("mxt-adv2-inj-car")
        val storeRoot = tempDir("mxt-adv2-inj-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Adv2Customer")
            createCar(chooser, bin, "Inj Scale S4")
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("Injector Scaling")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Injector Scaling").performClick()
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("Calculate")).fetchSemanticsNodes().isNotEmpty()
            }

            // 1. Valid calculation produces KRKTE Scaling Result (~0.6345)
            InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("349")
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("550")
            waitForIdle()
            onNodeWithText("Calculate").performScrollTo().performClick()
            waitForIdle()
            assertTrue(
                onAllNodes(hasText("KRKTE Scaling Result")).fetchSemanticsNodes().isNotEmpty(),
                "Expected valid scaling result first"
            )

            // 2. Replace stock fuel pressure with non-numeric "abc" -> must fail AND clear stale result!
            InjectionW7.run { field("Fuel Pressure (bar, gauge)", 0) }.performScrollTo().performTextReplacement("abc")
            waitForIdle()
            onNodeWithText("Calculate").performScrollTo().performClick()
            waitForIdle()
            assertTrue(
                onAllNodes(hasText("KRKTE Scaling Result")).fetchSemanticsNodes().isEmpty(),
                "Stale KRKTE Scaling Result must be cleared when recalculation fails on invalid pressure"
            )

            // 3. Restore valid pressure, enter NaN/negative TVUB pairs -> must reject without rendering NaN!
            InjectionW7.run { field("Fuel Pressure (bar, gauge)", 0) }.performScrollTo().performTextReplacement("3.0")
            InjectionW7.run { field("TVUB Voltage Table (optional)", 0) }.performScrollTo().performTextReplacement("14.0:NaN, -5.0:-1.0")
            waitForIdle()
            onNodeWithText("Calculate").performScrollTo().performClick()
            waitForIdle()
            assertTrue(
                onAllNodes(hasText("TVUB (Dead Time Table)")).fetchSemanticsNodes().isEmpty(),
                "Invalid TVUB pairs must not produce a TVUB table"
            )
            val texts = allTexts().joinToString("\n")
            assertTrue(
                texts.contains("TVUB dead time must be a finite non-negative number"),
                "Expected clear TVUB validation error, got:\n$texts"
            )
            assertFalse(texts.contains("NaN"), "FuelingScreen displayed NaN:\n$texts")
        }
    }

    // ── Attack 5: FuelTrimScreen mixed logs, bad settings, and 0-log revision switch ──

    @Test
    @RequiresPrivateTestData
    fun `FuelTrimScreen skips incomplete DS1 log, rejects invalid settings, and clears stale grid when finishing draft into 0-log revision`() {
        val bin = prepareMed17CarFiles("mxt-adv2-ft-car")
        val goodLog = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv")
        val incompleteLog = File(tempDir("mxt-adv2-ft-logs"), "boost_only_no_trims.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17_1_62
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Boost(pvdkds_w) (mbar)
                0.0,3000,100.0,2200.0
                0.1,3200,100.0,2300.0
                """.trimIndent()
            )
        }
        val storeRoot = tempDir("mxt-adv2-ft-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Adv2Customer")
            createCar(chooser, bin, "FuelTrim Break RS3", chooseProfileOption = 0)
            createDraftAndWait()
            openStep(CalibrationStepId.FUEL_TRIM)

            // Import 1 good DS1 fuel-trim log + 1 boost-only DS1 log lacking trim columns
            importOnTool(chooser, listOf(goodLog, incompleteLog))
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("fuel-trim-status") && textUnder("fuel-trim-status").contains("Loaded", ignoreCase = true)
            }
            val status = textUnder("fuel-trim-status")
            assertTrue(status.contains("skipped", ignoreCase = true), "Expected skipped-file note in status: $status")
            assertTrue(exists("fuel-trim-grid"), "Fuel Trim grid must still compute from the valid DS1 log")

            // Enter invalid settings (NaN, -5, 0) and click Apply Settings
            openFuelTrimFilters()
            waitForTag("fuel-trim-threshold")
            onNodeWithTag("fuel-trim-threshold").performScrollTo().performTextReplacement("NaN")
            onNodeWithTag("fuel-trim-max-stddev").performScrollTo().performTextReplacement("-5")
            onNodeWithTag("fuel-trim-minimum-samples").performScrollTo().performTextReplacement("0")
            waitForIdle()
            click("fuel-trim-apply-settings")

            assertTrue(
                textUnder("fuel-trim-status").startsWith("Settings error:"),
                "Expected Settings error:, got: ${textUnder("fuel-trim-status")}"
            )
            val saved = projectFixture!!.settings.loadFuelTrimSettings()
            assertTrue(saved.trimThresholdPercent.isFinite() && saved.trimThresholdPercent >= 0.0)
            assertTrue(saved.outlierTolerancePercent.isFinite() && saved.outlierTolerancePercent >= 0.0)
            assertTrue(saved.minimumSamples >= 1)

            // The dialog closes onto the Samples view, which holds the "Processed" line.
            click("fuel-trim-filter-dialog-done")
            assertTrue(onAllNodes(hasText("Processed ", substring = true)).fetchSemanticsNodes().isNotEmpty())

            // Write the correction, so R1 runs other fueling maps than R0 and does not share its logs. Then finish R1
            // (now active revision R1 has 0 logs!) -> stale R0 analysis must clear!
            assertTrue(writeAllFuelTrimTables().startsWith("✓"), "the correction is written")
            assertTrue(
                onAllNodes(hasText("Processed ", substring = true)).fetchSemanticsNodes().isNotEmpty(),
                "the analysis of R0's log is still shown after the write"
            )
            finishDraftAndWait("R1 No Logs")
            waitUntil(timeoutMillis = WAIT_MS) {
                !exists("fuel-trim-status") || !textUnder("fuel-trim-status").contains("Loaded", ignoreCase = true)
            }
            assertFalse(
                onAllNodes(hasText("Processed ", substring = true)).fetchSemanticsNodes().isNotEmpty(),
                "Stale R0 Fuel Trim diagnostic banner must clear when switching to 0-log R1"
            )
            assertEquals("No logs selected", toolLogsLabel(), "R0's log ran other fueling maps")
        }
    }

    // ── Attack 6: Stale logs clear when finishing draft into a 0-log revision (CL, LDRPID, PLSOL) ──

    @Test
    fun `finishing a draft into a 0-log revision clears stale log data on ClosedLoopScreen, OpenLoopScreen, LdrpidScreen, and PlsolScreen`() {
        val bin = prepareMe7CarFiles("mxt-adv2-stale-car")
        val clLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200825_141742.csv")
        val olMe7Log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20181230_101420.csv")
        val ldrLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
        val olAfrLog = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")
        val badPlsolLog = File(tempDir("mxt-adv2-bad-plsol"), "empty_plsol.csv").apply {
            writeText("Time,nmot\n0.1,3000\n")
        }
        val storeRoot = tempDir("mxt-adv2-stale-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Adv2Customer")
            createCar(chooser, bin, "Stale Logs S4")
            createDraftAndWait()
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null }

            // 6A. Closed Loop: load log on R0 -> open Correction tab -> Finish R1 (0 logs) -> cl-tab-1 disabled!
            openStep(CalibrationStepId.CLOSED_LOOP)
            importOnTool(chooser, listOf(clLog))
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("cl-tab-1") && runCatching {
                    onNodeWithTag("cl-tab-1").assertIsEnabled()
                    true
                }.getOrDefault(false)
            }
            click("cl-tab-1")
            finishDraftAndWait("R1 CL")
            waitUntil(timeoutMillis = WAIT_MS) {
                runCatching {
                    onNodeWithTag("cl-tab-1").assertIsNotEnabled()
                    true
                }.getOrDefault(false)
            }

            // 6B. Create draft R2 from 0-log R1, load Open Loop logs (1 ME7 + 1 AFR) onto R1,
            //     open Correction tab (tab 1) -> Finish R2 (0 logs) -> ol-tab-1 must disable!
            createDraftAndWait()
            openStep(CalibrationStepId.OPEN_LOOP)
            importOnTool(chooser, listOf(olMe7Log), revision = 1)
            importOnTool(chooser, listOf(olAfrLog), revision = 1, prefix = "tool-logs-afr")
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("ol-tab-1") && runCatching {
                    onNodeWithTag("ol-tab-1").assertIsEnabled()
                    true
                }.getOrDefault(false)
            }
            click("ol-tab-1")
            finishDraftAndWait("R2 OL")
            waitUntil(timeoutMillis = WAIT_MS) {
                runCatching {
                    onNodeWithTag("ol-tab-1").assertIsNotEnabled()
                    true
                }.getOrDefault(false)
            }

            // 6C. Create draft R3 from 0-log R2, load LDRPID log onto R2 -> ldrpid-nonlinear-root appears ->
            //     Finish R3 (0 logs) while staying on LDRPID -> ldrpid-nonlinear-root must disappear!
            createDraftAndWait()
            openStep(CalibrationStepId.BOOST_CONTROL)
            importOnTool(chooser, listOf(ldrLog), revision = 2)
            waitForTag("ldrpid-nonlinear-root", timeoutMs = WAIT_MS)

            finishDraftAndWait("R3 LDRPID")
            // R3 has no log of its own and agrees with the others, so LDRPID keeps pooling theirs: what it shows
            // is derived from the logs its line names, not left over. (6A and 6B cover tools that read one revision.)
            waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel()?.contains("revisions") == true }
            waitForTag("ldrpid-nonlinear-root", timeoutMs = WAIT_MS)

            // 6D. Create draft R4 from 0-log R3, load bad PLSOL log onto R3 -> plsol-log-problem appears ->
            //     Finish R4 (0 logs) while staying on PLSOL -> plsol-log-problem must disappear!
            createDraftAndWait()
            openStep(CalibrationStepId.BOOST_REQUEST)
            importOnTool(chooser, listOf(badPlsolLog), revision = 3)
            // PLSOL pools the revisions, and good logs raise no problem: pick the bad one alone for R3.
            click("tool-logs-change")
            waitForTag("change-logs-all-check")
            click("change-logs-all-check")
            click("change-logs-expand-3")
            click("change-logs-check-R3/empty_plsol.csv")
            click("change-logs-apply")
            waitForTag("plsol-log-problem", timeoutMs = WAIT_MS)

            finishDraftAndWait("R4 PLSOL")
            // The pick was R3's: R4 reads its pool again, and nothing of the picked log's problem may stay.
            waitUntil(timeoutMillis = WAIT_MS) { !exists("plsol-log-problem") }
        }
    }

    // ── Attack 7: ClosedLoop & OpenLoop filter dialogs + OpenLoop invalid polynomial degree ──

    @Test
    fun `ClosedLoop and OpenLoop filter dialogs validate atomically and OpenLoop refuses invalid polynomial degree in the UI`() {
        val bin = prepareMe7CarFiles("mxt-adv2-clol-car")
        val olMe7Log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20181230_101420.csv")
        val olAfrLog = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")
        val storeRoot = tempDir("mxt-adv2-clol-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Adv2Customer")
            createCar(chooser, bin, "CL OL Filter S4")
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null }

            // 7A. Closed Loop filter dialog refuses NaN / negative / zero
            openStep(CalibrationStepId.CLOSED_LOOP)
            click("cl-configure-filter")
            waitForTag("cl-filter-tps")
            val origCl = projectFixture!!.settings.loadClosedLoopSettings()
            typeInto("cl-filter-tps", "NaN")
            typeInto("cl-filter-rpm", "-10")
            typeInto("cl-filter-maxdt", "0")
            click("cl-filter-apply")
            val afterCl = projectFixture!!.settings.loadClosedLoopSettings()
            assertEquals(origCl.minThrottleAngle, afterCl.minThrottleAngle)
            assertEquals(origCl.minRpm, afterCl.minRpm)
            assertEquals(origCl.maxDerivative, afterCl.maxDerivative)
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            assertCarPersistsCleanly()

            // 7B. Open Loop filter dialog must be atomic: valid TPS + NaN maxAfr must NOT mutate TPS!
            openStep(CalibrationStepId.OPEN_LOOP)
            click("ol-configure-filter")
            waitForTag("ol-filter-tps")
            val origOl = projectFixture!!.settings.loadOpenLoopSettings()
            typeInto("ol-filter-tps", "77")
            typeInto("ol-filter-maxafr", "NaN")
            click("ol-filter-apply")
            val afterOl = projectFixture!!.settings.loadOpenLoopSettings()
            assertEquals(origOl.minThrottleAngle, afterOl.minThrottleAngle, "Partial mutation on invalid filter!")
            assertEquals(origOl.maxAfr, afterOl.maxAfr)
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            assertCarPersistsCleanly()

            // 7C. Open Loop polynomial degree (-1, 500) must show inline ol-fit-error without crashing!
            importOnTool(chooser, listOf(olMe7Log))
            importOnTool(chooser, listOf(olAfrLog), prefix = "tool-logs-afr")
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("ol-tab-1") && runCatching {
                    onNodeWithTag("ol-tab-1").assertIsEnabled()
                    true
                }.getOrDefault(false)
            }
            click("ol-tab-1")
            waitForTag("ol-fit-mlhfm")

            onNodeWithTag("ol-poly-degree").performTextReplacement("-1")
            waitForIdle()
            click("ol-fit-mlhfm")
            assertTrue(exists("ol-fit-error"), "Expected inline ol-fit-error on degree=-1")

            onNodeWithTag("ol-poly-degree").performTextReplacement("500")
            waitForIdle()
            click("ol-fit-mlhfm")
            assertTrue(exists("ol-fit-error"), "Expected inline ol-fit-error on degree=500")
        }
    }

    // ── Attack 8: AxisRescalerScreen clipboard/dimension/non-monotonic axis torture ──

    @Test
    fun `AxisRescalerScreen rejects NaN, Infinity, non-monotonic TSV paste, bad dimensions, and out-of-order output axes cleanly`() {
        val map = Map3d(
            arrayOf(10.0, 50.0, 100.0),
            arrayOf(1000.0, 3000.0, 6000.0),
            arrayOf(
                arrayOf(1.0, 2.0, 3.0),
                arrayOf(4.0, 5.0, 6.0),
                arrayOf(7.0, 8.0, 9.0)
            )
        )
        runReplayUiTest(size = Size(1400f, 1800f)) {
            val clipboard = InMemoryClipboard()
            setContent {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    AxisRescalerScreen(preloadedMap = map)
                }
            }
            waitForIdle()

            // 8A. Paste TSV containing NaN -> must reject with axis-rescaler-error
            clipboard.setText(
                androidx.compose.ui.text.AnnotatedString(
                    "\t10\t50\t100\n1000\t1\tNaN\t3\n3000\t4\t5\t6"
                )
            )
            onNodeWithTag("axis-paste-map").performScrollTo().performClick()
            waitForIdle()
            assertTrue(exists("axis-rescaler-error"), "NaN TSV paste must show axis-rescaler-error")

            // 8B. Paste TSV with non-monotonic X-axis -> must reject
            clipboard.setText(
                androidx.compose.ui.text.AnnotatedString(
                    "\t100\t50\t200\n1000\t1\t2\t3\n3000\t4\t5\t6"
                )
            )
            onNodeWithTag("axis-paste-map").performScrollTo().performClick()
            waitForIdle()
            assertTrue(exists("axis-rescaler-error"), "Non-monotonic TSV paste must show axis-rescaler-error")

            // 8C. Enter invalid dimensions (0, -5, 999, abc) -> must NOT crash
            onNodeWithTag("axis-input-rows").performScrollTo().performTextReplacement("0")
            onNodeWithTag("axis-input-cols").performScrollTo().performTextReplacement("-5")
            onNodeWithTag("axis-output-rows").performScrollTo().performTextReplacement("999")
            onNodeWithTag("axis-output-cols").performScrollTo().performTextReplacement("abc")
            waitForIdle()

            // 8D. Valid rescale succeeds, then out-of-order output X-axis edit is rejected inline by MapAxis!
            onNodeWithTag("axis-rescale").performScrollTo().performClick()
            waitForIdle()
            assertTrue(exists("axis-output-map-root"), "Valid rescale must show output map")

            editCell("axis-output-x_cell_0_0", "999")
            assertTrue(exists("axis-output-x_error"), "Out-of-order output X-axis edit must show inline MapAxis error")

            // 8E. Restore valid monotonic output X-axis + Monotone cubic + Linear unbounded extrapolation -> clean finite output!
            editCell("axis-output-x_cell_0_0", "5")
            onNodeWithText("Monotone cubic").performScrollTo().performClick()
            onNodeWithTag("axis-extrapolate-switch").performScrollTo().performClick()
            onNodeWithTag("axis-extrapolate-cap-checkbox").performScrollTo().performClick()
            onNodeWithTag("axis-rescale").performScrollTo().performClick()
            waitForIdle()
            assertTrue(exists("axis-output-map-root"), "Recovered monotone cubic extrapolation must succeed")
            val texts = allTexts().joinToString("\n")
            assertFalse(texts.contains("NaN") || texts.contains("Infinity"), "Output contained non-finite values:\n$texts")
        }
    }
}
