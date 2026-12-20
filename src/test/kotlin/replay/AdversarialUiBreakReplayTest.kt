package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.kfmirl.KfmirlInverse
import domain.model.rlsol.Rlsol
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import replay.RevisionLogsInteractions.importOnTool
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.screens.axisrescaler.AxisRescalerScreen
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * Full-wiring UI adversarial break-it tests covering real bugs uncovered during red-team testing:
 *  1. European/Swedish comma-decimal locale (`sv_SE`): editing/committing cells in `MapTable` &
 *     `MapAxis` and Copy->Paste in `AxisRescalerScreen` must NEVER break on decimal commas.
 *  2. `KfmirlScreen` RPM Y-axis inversion order: when `KFMIOP` RPM axis is edited to 9000 RPM and
 *     handed off via `Use in KFLMIRL`, row 15 must be inverted directly from `KFMIOP`'s 9000 RPM row
 *     rather than clamped to an interpolated 6520/7000 RPM row.
 *  3. `ClosedLoopScreen` invalid polynomial degrees (-1, 500) must show an inline error instead of
 *     crashing the Compose UI thread.
 *  4. `DualInjectionScreen` zero/negative pressure and Infinity flow must be refused (never
 *     enabling Write with Infinity/NaN).
 *  5. `PlsolScreen` and `OptimizerScreen` invalid/non-finite inputs (NaN, Infinity, 0, -500) must
 *     never poison saved preferences or crash charts.
 *  6. `LdrpidScreen` on MED17 with 1 valid DS1 log + 1 incomplete CSV must skip the incomplete log
 *     and still compute KFLDRL/KFLDIMX instead of aborting the whole load.
 *  7. `WdkugdnScreen` Alpha-N Diagnostic tab must recover cleanly on corrupt logs without
 *     hanging the spinner.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class AdversarialUiBreakReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2400f)
    }

    private fun prepareMe7CarFiles(prefix: String = "mxt-adv-me7"): File {
        val carDir = tempDir(prefix)
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        return binSrc.copyTo(File(carDir, binSrc.name))
    }

    private fun prepareMed17CarFiles(prefix: String = "mxt-adv-med17"): File {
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

    // ── UI Break 1: Swedish/European comma-decimal locale (sv_SE) ─────────────

    @Test
    fun `Swedish locale sv_SE does not break MapTable, MapAxis, or AxisRescaler copy-paste round-trip`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale("sv", "SE"))

            // Part A: AxisRescaler Copy -> Paste round-trip under sv_SE
            val map = Map3d(
                arrayOf(10.5, 50.25, 100.75),
                arrayOf(1000.0, 3000.0, 6000.0),
                arrayOf(
                    arrayOf(1.25, 2.5, 3.75),
                    arrayOf(4.25, 5.5, 6.75),
                    arrayOf(7.25, 8.5, 9.75)
                )
            )
            runReplayUiTest(size = Size(1400f, 1600f)) {
                val clipboard = InMemoryClipboard()
                setContent {
                    CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                        AxisRescalerScreen(preloadedMap = map)
                    }
                }
                onNodeWithTag("axis-rescale").performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("axis-copy-output").performScrollTo().performClick()
                waitForIdle()
                val copied = clipboard.getText()?.text.orEmpty()
                assertFalse(copied.contains(","), "Copied TSV must use decimal dots, not locale commas: $copied")

                onNodeWithTag("axis-paste-map").performScrollTo().performClick()
                waitForIdle()
                val errNodes = onAllNodes(hasTestTag("axis-rescaler-error")).fetchSemanticsNodes()
                assertTrue(
                    errNodes.isEmpty(),
                    "Re-pasting MxT's own copied TSV under sv_SE failed: ${errNodes.map { it.config }}"
                )
            }

            // Part B: MapAxis & MapTable double-click + Enter without changes under sv_SE (real ME7 KFZW)
            val bin = prepareMe7CarFiles("mxt-adv-sv-se-car")
            val storeRoot = tempDir("mxt-adv-sv-se-store")
            firstStart(storeRoot)
            val chooser = FakeFileChooser()
            app(chooser, window = WINDOW) {
                addCustomer("AdvCustomer")
                createCar(chooser, bin, "Locale S4")
                openSection("Calibration")
                awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null }
                openTab("KFZW")
                waitForTag("kfzw-input-x_cell_0_0")

                // Double-click fractional axis cell (e.g. 9.75) and press Enter without modifying
                val axisCell = onNodeWithTag("kfzw-input-x_cell_0_0")
                axisCell.performClick()
                axisCell.performClick()
                waitForIdle()
                axisCell.performKeyInput { pressKey(Key.Enter) }
                waitForIdle()
                val axisErrors = onAllNodes(hasTestTag("kfzw-input-x_error")).fetchSemanticsNodes()
                assertTrue(
                    axisErrors.isEmpty(),
                    "Double-clicking & pressing Enter on MapAxis under sv_SE produced validation error: $axisErrors"
                )

                // Double-click fractional MapTable cell and press Enter without modifying
                val tableCell = onNodeWithTag("kfzw-input-cell-0-0")
                tableCell.performClick()
                tableCell.performClick()
                waitForIdle()
                tableCell.performKeyInput { pressKey(Key.Enter) }
                waitForIdle()
                val tableErrors = onAllNodes(hasTestTag("kfzw-input-error")).fetchSemanticsNodes()
                assertTrue(
                    tableErrors.isEmpty(),
                    "Double-clicking & pressing Enter on MapTable under sv_SE produced validation error: $tableErrors"
                )
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    // ── UI Break 2: KfmirlScreen RPM Y-axis inversion order ───────────────────

    @Test
    fun `KfmirlScreen inverts KFMIOP directly at edited 9000 RPM row instead of clamping to 7000 RPM`() {
        val bin = prepareMe7CarFiles("mxt-adv-rpm-car")
        val storeRoot = tempDir("mxt-adv-rpm-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("AdvCustomer")
            createCar(chooser, bin, "RPM S4")
            openSection("Calibration")
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null
            }

            val kfmiopPair = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFMIOP))
            val kfmirlPair = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFMIRL))
            val rpmRowLast = kfmiopPair.second.yAxis.lastIndex
            val colLast = kfmiopPair.second.xAxis.lastIndex
            val kfmirlRowLast = kfmirlPair.second.yAxis.lastIndex

            openTab("KFMIOP")
            waitForTag("kfmiop-output-y_cell_0_$rpmRowLast")

            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
            waitForIdle()
            editCell("kfmiop-output-y_cell_0_$rpmRowLast", "9000")
            waitForIdle()

            openTab("KFMIRL")
            waitForTag("kfmirl-use-kfmiop")
            click("kfmirl-use-kfmiop")
            waitForIdle()

            // Edit KFMIRL's top RPM breakpoint to 9000 as well
            editCell("kfmirl-output-y_cell_0_$kfmirlRowLast", "9000")
            waitForIdle()

            // In KFMIOP (Input), lower top RPM row's top torque to 40% so 9000 RPM differs starkly from 6000 RPM
            onNodeWithText("KFMIOP (Input)").performClick()
            waitForIdle()
            editCell("kfmirl-input-cell-$rpmRowLast-$colLast", "40")
            waitForIdle()

            onNodeWithText("KFMIRL (Comparison)").performClick()
            waitForIdle()

            // Compute expected direct inverse of KFMIOP at 9000 RPM
            val calcKfmiop = Kfmiop.calculateKfmiop(
                kfmiopPair.second,
                Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 3000.0, 0.0, 96.0, 0.106, 3000.0),
                Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 2500.0, 0.0, 96.0, 0.106, 2500.0)
            )!!
            val kfmiopAt9000 = Map3d(
                calcKfmiop.outputKfmiop.xAxis,
                calcKfmiop.outputKfmiop.yAxis.copyOf().also { it[rpmRowLast] = 9000.0 },
                Array(calcKfmiop.outputKfmiop.zAxis.size) { r ->
                    calcKfmiop.outputKfmiop.zAxis[r].copyOf().also { row ->
                        if (r == rpmRowLast) row[colLast] = 40.0
                    }
                }
            )
            val kfmirlWith9000 = Map3d(
                kfmirlPair.second.xAxis,
                kfmirlPair.second.yAxis.copyOf().also { it[kfmirlRowLast] = 9000.0 },
                kfmirlPair.second.zAxis
            )
            val expectedDirectInverse = KfmirlInverse.calculate(kfmiopAt9000, kfmirlWith9000)

            val torqueCol = kfmirlPair.second.xAxis.indexOfFirst { it >= 35.0 }
            val expectedLoad = expectedDirectInverse.zAxis[kfmirlRowLast][torqueCol]
            val shownLoad = tagText("kfmirl-calculated-cell-$kfmirlRowLast-$torqueCol").toDouble()
            assertTrue(
                abs(shownLoad - expectedLoad) <= 0.15,
                "KFMIRL row 9000 RPM col $torqueCol showed $shownLoad, expected direct 9000 RPM inverse $expectedLoad " +
                    "(bug: inverting at old 7000 RPM before rescaling Y-axis clamps 9000 RPM to interpolated 7000 RPM)"
            )
        }
    }

    // ── UI Break 3: ClosedLoopScreen invalid polynomial degree (-1, 500) ──────

    @Test
    fun `ClosedLoopScreen refuses invalid polynomial degree without crashing Compose UI`() {
        val bin = prepareMe7CarFiles("mxt-adv-cl-car")
        val clLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200825_141742.csv")
        val storeRoot = tempDir("mxt-adv-cl-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("AdvCustomer")
            createCar(chooser, bin, "CL Degree S4")
            openSection("Calibration")
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null }
            openTab("Closed Loop")
            importOnTool(chooser, listOf(clLog))
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("cl-tab-2") && runCatching {
                    onNodeWithTag("cl-tab-2").performClick()
                    onAllNodes(hasText("AFR Correction %")).fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
            }
            onAllNodes(hasText("MLHFM") and hasClickAction())[1].performClick()
            waitForTag("cl-fit-mlhfm")

            // Enter negative degree "-1" and click Fit MLHFM — must NOT crash!
            onNode(hasSetTextAction() and hasText("6")).performTextReplacement("-1")
            waitForIdle()
            click("cl-fit-mlhfm")
            waitForIdle()
            assertTrue(exists("cl-fit-error"), "Expected inline polynomial degree error on degree=-1")

            // Same for huge degree "500"
            onNode(hasSetTextAction() and hasText("-1")).performTextReplacement("500")
            waitForIdle()
            click("cl-fit-mlhfm")
            waitForIdle()
            assertTrue(exists("cl-fit-error"), "Expected inline polynomial degree error on degree=500")
        }
    }

    // ── UI Break 4: DualInjectionScreen zero/negative pressure & Infinity flow ──

    @Test
    @RequiresPrivateTestData
    fun `DualInjectionScreen rejects zero or negative pressure without enabling Write`() {
        val bin = prepareMed17CarFiles("mxt-adv-di-car")
        val storeRoot = tempDir("mxt-adv-di-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("AdvCustomer")
            createCar(chooser, bin, "DualInj RS3", chooseProfileOption = 0)
            openSection("Calibration")
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null }
            openTab("Dual Injection")
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("Calculate Port KRKATE Scale Factor")).fetchSemanticsNodes().isNotEmpty()
            }

            // Fill stock flow = 500, stock pressure = 0 (divide by zero!), new flow = 1000, new pressure = 4.0
            val textFields = onAllNodes(hasSetTextAction())
            textFields[0].performTextReplacement("500")
            textFields[1].performTextReplacement("0")
            textFields[3].performTextReplacement("1000")
            textFields[4].performTextReplacement("4.0")
            waitForIdle()

            onNodeWithText("Calculate Port KRKATE Scale Factor").performClick()
            waitForIdle()

            val texts = allTexts().joinToString("\n")
            assertFalse(texts.contains("Infinity"), "DualInjectionScreen displayed Infinity:\n$texts")
            assertFalse(texts.contains("NaN"), "DualInjectionScreen displayed NaN:\n$texts")
            onNode(hasText("Write KRKATE_PFI", substring = true) and hasClickAction()).assertIsNotEnabled()
        }
    }

    // ── UI Break 5: PlsolScreen & OptimizerScreen poisoned non-finite inputs ──

    @Test
    fun `PlsolScreen and OptimizerScreen ignore NaN, Infinity, and negative values without poisoning preferences`() {
        val bin = prepareMe7CarFiles("mxt-adv-poison-car")
        val storeRoot = tempDir("mxt-adv-poison-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("AdvCustomer")
            createCar(chooser, bin, "Poison S4")
            openSection("Calibration")
            openTab("PLSOL")
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("Barometric Pressure", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }

            val plsolInputs = onAllNodes(hasSetTextAction())
            plsolInputs[0].performTextReplacement("NaN")
            plsolInputs[1].performTextReplacement("-273")
            plsolInputs[2].performTextReplacement("0")
            plsolInputs[3].performTextReplacement("-5")
            plsolInputs[4].performTextReplacement("0")
            waitForIdle()

            val plsol = projectFixture!!.settings.loadPlsolSettings()
            assertTrue(plsol.barometricPressure.isFinite() && plsol.barometricPressure > 0.0)
            assertTrue(plsol.intakeAirTemperature.isFinite() && plsol.intakeAirTemperature > -273.0)
            assertTrue(plsol.kfurl.isFinite() && plsol.kfurl > 0.0)
            assertTrue(plsol.displacement.isFinite() && plsol.displacement > 0.0)
            assertTrue(plsol.rpm > 0)

            openSection("Optimizer")
            waitForTag("opt-settings")
            click("opt-settings")
            waitForIdle()

            val optInputs = onAllNodes(hasSetTextAction())
            optInputs[0].performTextReplacement("NaN")
            optInputs[1].performTextReplacement("-100")
            optInputs[2].performTextReplacement("Infinity")
            optInputs[3].performTextReplacement("999")
            optInputs[4].performTextReplacement("0")
            waitForIdle()

            val opt = projectFixture!!.settings.loadOptimizerSettings()
            assertTrue(opt.mapToleranceMbar.isFinite() && opt.mapToleranceMbar > 0.0)
            assertTrue(opt.ldrxnTarget.isFinite() && opt.ldrxnTarget > 0.0)
            assertTrue(opt.kfldimxOverheadPercent.isFinite() && opt.kfldimxOverheadPercent >= 0.0)
            assertTrue(opt.minThrottleAngle.isFinite() && opt.minThrottleAngle in 0.0..100.0)
            assertTrue(opt.kfurl.isFinite() && opt.kfurl > 0.0)
        }
    }

    // ── UI Break 6: LdrpidScreen MED17 mixed valid + incomplete logs ──────────

    @Test
    @RequiresPrivateTestData
    fun `LdrpidScreen on MED17 skips incomplete log and still computes KFLDRL and KFLDIMX from valid DS1 log`() {
        val bin = prepareMed17CarFiles("mxt-adv-ldrpid-car")
        val goodLog = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")
        val badLog = File(tempDir("mxt-adv-ldrpid-logs"), "fuel_trim_only_no_boost.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17_1_62
                Time(s),Eng spd(nmot_w) (1/min),Load rel(rl_w) (%),STFT(frm_w) (-)
                0.0,2500,50.0,1.02
                """.trimIndent()
            )
        }
        val storeRoot = tempDir("mxt-adv-ldrpid-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("AdvCustomer")
            createCar(chooser, bin, "LDRPID RS3", chooseProfileOption = 0)
            openSection("Calibration")
            openTab("LDRPID")
            importOnTool(chooser, listOf(goodLog, badLog))

            // Must NOT fail the whole load — must compute non-linear table from goodLog!
            waitForTag("ldrpid-nonlinear-root", timeoutMs = WAIT_MS)
            val statusNodes = onAllNodes(hasTestTag("ldrpid-log-status")).fetchSemanticsNodes()
            assertTrue(
                statusNodes.isEmpty() || !textUnder("ldrpid-log-status").startsWith("Error:"),
                "Expected partial-skip notice rather than fatal Error"
            )
        }
    }

    // ── UI Break 7: WdkugdnScreen Alpha-N Diagnostic error & clear recovery ───

    @Test
    fun `WdkugdnScreen Alpha-N Diagnostic handles incomplete ME7 log cleanly without hanging`() {
        val bin = prepareMe7CarFiles("mxt-adv-alphan-car")
        val incompleteLog = File(tempDir("mxt-adv-alphan-logs"), "missing_msdk.csv").apply {
            writeText(
                """
                TIME,nmot,mshfm_w,wdkba
                0.0,2500,50.0,25.0
                0.1,Infinity,60.0,30.0
                0.2,3000,70.0,35.0
                """.trimIndent()
            )
        }
        val storeRoot = tempDir("mxt-adv-alphan-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        app(chooser, window = WINDOW) {
            addCustomer("AdvCustomer")
            createCar(chooser, bin, "AlphaN S4")
            openSection("Calibration")
            openTab("WDKUGDN")
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("Alpha-N Diagnostic")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Alpha-N Diagnostic").performClick()
            waitForIdle()
            importOnTool(chooser, listOf(incompleteLog))

            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(hasText("Could not analyze", substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }
}
