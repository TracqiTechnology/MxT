package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.contract.Med17LogFileContract
import data.logs.LogDetector
import data.logs.LogKind
import data.logs.LogPolicy
import data.model.EcuPlatform
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import data.project.ProjectStore
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.InjectorStatus
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimSettings
import domain.model.plsol.Plsol
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import replay.LdrpidW4Interactions.refusedWrite
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.offeredExports
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Thorough corner-case, boundary, and invalid-input E2E replay tests for MED17.1.62.
 *
 * Exercises real private corpus logs (including incomplete/cold/problematic logs) and invalid inputs:
 *  - BUG 1: MED17 Optimizer with real DS1 log missing `rlsol_w`/`rlsol` (alone AND mixed with valid WOT log)
 *  - BUG 2: MED17 PLSOL with sparse/NaN `fupsrls_w`/`tans`, multi-file row alignment, missing `psrg_w`, and real log missing `pbrints_w`
 *  - BUG 3: MED17 KRKATE zero / negative / blank / non-numeric inputs (must NEVER enable Write or write 0x0000!)
 *  - BUG 4: MED17 KFLMIOP invalid / sub-residual-gas pressures (0, -100, 50 mbar) & 16-bit torque overflow
 *  - BUG 5: New MED17 car navigating directly to Calibration without visiting Setup
 *  - Dual Injection corner/invalid cases (zero/negative flow, 16-bit overflow scaling refusal, boost >= PFI rail,
 *    invalid manual share, DI_OVER_LIMIT / PFI_NEAR_LIMIT flags, DS1 log lacking InjSys_facPrtnPfiTar)
 *  - Wrong-platform (ME7Logger & Zeitronix) & corrupt CSV refusal on MED17
 *  - Cold-start / zero-WOT real DS1 log across Fuel Trim, LDRPID, and Optimizer
 *  - Fuel Trim MED17 FR contamination filters (cold tmot, B_lr=0, B_sa, B_te, B_vl, B_lamkh, B_ukg, lamsbg_w,
 *    rapid RPM transient, ORA rka_w vs longft1_w) + KFZWOP non-monotonic refusal + BinWriter guards
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class Med17CornerAndInvalidCasesReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW_SIZE = Size(1800f, 2200f)

        const val XDF_404E = "example/med17/404E/404E_normal.xdf"
        const val BIN_404E_STOCK = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val DS1_COLD_LOG = "example/med17/logs/2023-05-19_21.08.33_log.csv"
        const val DS1_WOT_LOG = "example/med17/logs/2023-05-19_21.31.12_log.csv"
        const val DS1_NO_RLSOL_LOG = "example/med17/logs/2026-03-22_18.13.11_log.csv"
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun prepare404eCarFiles(): File {
        val carDir = tempDir("mxt-med17-corner-car")
        val binSrc = PrivateTestData.file(BIN_404E_STOCK)
        val xdfSrc = PrivateTestData.file(XDF_404E)
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        return binSrc.copyTo(File(carDir, binSrc.name))
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    // ── 1. Bug 1 regression: Incomplete DS1 log missing rlsol_w/rlmds_w on MED17 Optimizer (+ real rlmds_w fallback log) ──

    @Test
    fun `MED17 Optimizer handles incomplete DS1 log missing requested load cleanly alone and when mixed with a valid WOT log`() {
        val stockBin = prepare404eCarFiles()
        val stockBytes = stockBin.readBytes()
        val logsDir = tempDir("mxt-med17-bug1-logs")
        // Synthetic DS1 log with all boost/throttle/RPM columns EXCEPT rlsol_w / rlmds_w:
        // Previously crashed OptimizerScreen's coroutine with uncaught IllegalArgumentException & hung the spinner forever!
        val noReqLoadLog = File(logsDir, "ds1_missing_rlsol.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Load rel(rl_w) (%),Pres pre throt(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Pres atmo(pu_w) (hPa),WGDC(tvldste_w) (%)
                0.0,3500,99.0,160.0,2100.0,2150.0,1000.0,65.0
                0.1,4000,99.0,175.0,2200.0,2250.0,1000.0,70.0
                """.trimIndent() + "\n"
            )
        }
        val validWotLog = PrivateTestData.file(DS1_WOT_LOG).copyTo(File(logsDir, File(DS1_WOT_LOG).name))
        // Real corpus log that lacks rlsol_w but provides rlmds_w (alt requested load) and lacks pbrints_w:
        val rlmdsFallbackLog = PrivateTestData.file(DS1_NO_RLSOL_LOG).copyTo(File(logsDir, File(DS1_NO_RLSOL_LOG).name))

        val storeRoot = tempDir("mxt-med17-bug1-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = WINDOW_SIZE) {
                addCustomer("Bug1 Customer")
                val car = createCar(chooser, stockBin, "RS3 Bug1", chooseProfileOption = 0)
                openSection("Setup")
                awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
                openStep(CalibrationStepId.INJECTORS)
                click("draft-create")
                waitForTag("draft-banner")
                val r1 = draftBin(store, car.id, 1)

                // A. Alone in R0: ds1_missing_rlsol.csv lacks both rlsol_w and rlmds_w!
                // Must NOT crash/hang forever: must display opt-log-problem naming rlsol_w & the file, and offer no writes!
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                val importA = importOnTool(chooser, listOf(noReqLoadLog))
                assertTrue(importA.any { it.startsWith("Imported ") }, "DS1 log must import into R0: $importA")
                waitUntil(timeoutMillis = WAIT_MS) { exists("opt-log-problem") }
                val aloneProblem = text("opt-log-problem")
                assertTrue(
                    "rlsol_w" in aloneProblem && noReqLoadLog.name in aloneProblem,
                    "Optimizer must report missing rlsol_w and filename, got: '$aloneProblem'"
                )
                assertTrue(offeredExports().isEmpty(), "Incomplete log alone must offer no exports")

                // B. Mixed with valid WOT log in R0: MUST NOT crash or discard the valid log!
                // Must analyze all 208 WOT rows (wdkba >= 80%) of 2023-05-19_21.31.12_log.csv AND report the skipped incomplete file!
                importOnTool(chooser, listOf(validWotLog))
                awaitAnalysis(208)
                waitUntil(timeoutMillis = WAIT_MS) { exists("opt-log-problem") }
                val mixedNotice = text("opt-log-problem")
                assertTrue(
                    noReqLoadLog.name in mixedNotice && "rlsol_w" in mixedNotice,
                    "Mixed logs must still note skipped file '${noReqLoadLog.name}', got: '$mixedNotice'"
                )
                assertTrue("kfldimx" in offeredExports(), "Valid WOT log must still produce KFLDIMX suggestion")

                // C. Real corpus 2026-03-22_18.13.11_log.csv (lacks rlsol_w, uses rlmds_w alt requested-load channel):
                // Must analyze cleanly with 138 WOT rows (wdkba >= 80%) and no opt-log-problem!
                importOnTool(chooser, listOf(rlmdsFallbackLog))
                keepOnly(rlmdsFallbackLog.name)
                awaitAnalysis(138)
                assertFalse(exists("opt-log-problem"), "rlmds_w fallback log must analyze without opt-log-problem")
                assertContentEquals(stockBytes, r1.readBytes())
            }
        }
    }

    // ── 2. Bug 2 regression: MED17 PLSOL NaN poisoning, multi-file alignment, missing psrg_w, missing pbrints_w ──

    @Test
    fun `MED17 PLSOL guards against sparse NaN cells, keeps multi-file columns row-aligned, handles missing psrg_w, and loads real log without pbrints_w`() {
        // 2a. Unit-level verification of Med17LogParser multi-file row alignment for fupsrls_w and tans!
        val synthDir = tempDir("mxt-med17-bug2-parser")
        // File 1: lacks fupsrls_w and tans columns (2 WOT rows)
        val file1 = File(synthDir, "1_no_fupsrls_no_tans.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Engine speed (nmot_w) (1/min),Throttle (wdkba) (%),Relative load (rl_w) (%),Manifold pressure (psrg_w) (hPa),Ambient pressure (pu_w) (hPa)
                0.0,3000,99.0,150.0,1800.0,1000.0
                0.1,3500,99.0,160.0,1900.0,1000.0
                """.trimIndent() + "\n"
            )
        }
        // File 2: HAS fupsrls_w and tans columns (1 WOT row, plus 1 sparse-blank fupsrls_w/tans WOT row)
        val file2 = File(synthDir, "2_with_fupsrls_tans.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Engine speed (nmot_w) (1/min),Throttle (wdkba) (%),Relative load (rl_w) (%),Manifold pressure (psrg_w) (hPa),Ambient pressure (pu_w) (hPa),Load factor (fupsrls_w) (%/hPa),Intake air temp (tans) (C)
                0.0,4000,99.0,180.0,2100.0,1005.0,0.1050,32.0
                0.1,4500,99.0,190.0,2200.0,1005.0,,
                """.trimIndent() + "\n"
            )
        }
        val parsed = Med17LogParser().parseLogFiles(Med17LogParser.LogType.PLSOL, listOf(file1, file2)) { _, _ -> }
        val loads = parsed[Med17LogFileContract.Header.ENGINE_LOAD_HEADER]!!
        val fupsrls = parsed[Med17LogFileContract.Header.FUPSRLS_HEADER]!!
        val tans = parsed[Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER]!!
        assertEquals(4, loads.size, "Total rows across both files")
        assertEquals(4, fupsrls.size, "FUPSRLS_HEADER must be NaN-padded to stay row-aligned with loads (Bug 2)")
        assertEquals(4, tans.size, "INTAKE_TEMPERATURE_HEADER must be NaN-padded to stay row-aligned with loads (Bug 2)")
        assertTrue(fupsrls[0].isNaN() && fupsrls[1].isNaN(), "File 1 rows must be NaN-padded for fupsrls_w")
        assertEquals(0.1050, fupsrls[2], 1e-9, "File 2 row 0 fupsrls_w must stay at index 2")
        assertTrue(fupsrls[3].isNaN(), "File 2 row 1 sparse blank fupsrls_w must be NaN")
        assertTrue(tans[0].isNaN() && tans[1].isNaN(), "File 1 rows must be NaN-padded for tans")
        assertEquals(32.0, tans[2], 1e-9, "File 2 row 0 tans must stay at index 2")
        assertTrue(tans[3].isNaN(), "File 2 row 1 sparse blank tans must be NaN")

        // 2b. Full UI verification on PlsolScreen:
        //   - sparse NaN fupsrls_w / tans must NOT write "NaN" into any field
        //   - missing psrg_w log must NOT crash/hang (must show plsol-log-problem)
        //   - real corpus 2026-03-22_18.13.11_log.csv (missing pbrints_w) must plot 137 WOT points & warn!
        val missingPsrgLog = File(synthDir, "3_no_psrg.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Engine speed (nmot_w) (1/min),Throttle (wdkba) (%),Relative load (rl_w) (%),Ambient pressure (pu_w) (hPa)
                0.0,4000,99.0,180.0,1005.0
                """.trimIndent() + "\n"
            )
        }
        val realNoPbrintsLog = PrivateTestData.file(DS1_NO_RLSOL_LOG).copyTo(File(synthDir, File(DS1_NO_RLSOL_LOG).name))

        val stockBin = prepare404eCarFiles()
        val storeRoot = tempDir("mxt-med17-bug2-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW_SIZE) {
            addCustomer("Bug2 Customer")
            createCar(chooser, stockBin, "RS3 Bug2", chooseProfileOption = 0)
            openSection("Setup")
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
            openStep(CalibrationStepId.BOOST_REQUEST)

            // Import sparse-NaN log (file2) -> fields MUST hold "0.1050" and "32.0", NEVER "NaN"!
            val file2Import = importOnTool(chooser, listOf(file2))
            assertTrue(file2Import.any { it.startsWith("Imported ") }, "file2 must import into R0: $file2Import")
            try {
                waitUntil(timeoutMillis = 15_000L) { InjectionW7.run { chartSeries() }.size == 3 }
            } catch (e: Throwable) {
                val seriesNames = runCatching { InjectionW7.run { chartSeries() }.map { "${it.name}(${it.points.size})" } }.getOrNull()
                val problemText = if (exists("plsol-log-problem")) tagText("plsol-log-problem") else null
                throw AssertionError(
                    "PLSOL did not show 3 series after importing ${file2.name}: series=$seriesNames, problem=$problemText, " +
                        "texts=${allTexts().take(30)}",
                    e
                )
            }
            waitUntil(timeoutMillis = 15_000L) {
                runCatching { InjectionW7.run { fieldHolding("0.1050") }.assertExists() }.isSuccess &&
                    runCatching { InjectionW7.run { fieldHolding("32.0") }.assertExists() }.isSuccess
            }
            assertTrue(allTexts().none { it == "NaN" || "NaN" in it }, "PLSOL must NEVER render NaN: ${allTexts().filter { "NaN" in it }}")
            val absPts = InjectionW7.run { chartSeries() }.single { it.name == "Requested Absolute" }.points
            assertTrue(absPts.all { it.second.isFinite() }, "Every PLSOL curve point must be finite")

            // Import DS1 log lacking required psrg_w and select ONLY it -> MUST show plsol-log-problem, NOT crash/hang!
            importOnTool(chooser, listOf(missingPsrgLog))
            keepOnly(missingPsrgLog.name)
            waitUntil(timeoutMillis = WAIT_MS) { exists("plsol-log-problem") }
            val problem = text("plsol-log-problem")
            assertTrue("psrg_w" in problem || "pressure" in problem.lowercase(), "plsol-log-problem must explain missing header: '$problem'")

            // Import real corpus 2026-03-22_18.13.11_log.csv (137 WOT rows, NO pbrints_w) and select ONLY it!
            importOnTool(chooser, listOf(realNoPbrintsLog))
            keepOnly(realNoPbrintsLog.name)
            waitUntil(timeoutMillis = WAIT_MS) {
                val logged = InjectionW7.run { chartSeries() }.firstOrNull { it.name == "Logged (WOT)" }
                logged != null && logged.points.size == 137
            }
            assertTrue(
                allTexts().any { "pbrints_w is missing from the log" in it },
                "Real log lacking pbrints_w must warn about missing pbrints_w"
            )
        }
    }

    // ── 3. Bugs 3, 4 & 5 on MED17: Direct Calibration auto-profile, KRKATE invalid inputs, KFLMIOP invalid pressures ──

    @Test
    fun `MED17 auto-configures Calibration without visiting Setup and refuses invalid KRKATE and KFLMIOP inputs`() {
        val stockBin = prepare404eCarFiles()
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-med17-bugs345-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW_SIZE) {
            addCustomer("Bug345 Customer")
            val car = createCar(chooser, stockBin, "RS3 Direct", chooseProfileOption = 0)

            // Bug 5 on MED17: go straight to Calibration without clicking Setup!
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE_GDI) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null
            }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

            // Bug 3 on MED17: KRKATE zero / negative / blank inputs must disable Write and NEVER write 0x0000!
            openStep(CalibrationStepId.INJECTORS, "Fueling")
            waitUntil(timeoutMillis = WAIT_MS) { exists("krkte-bin-value") && text("krkte-bin-value") == "In BIN: 0.238396 ms/%" }
            val krkWriteBtn = hasText("Write KRKATE to Rev. 1") and hasClickAction()

            InjectionW7.run { fieldHolding("145.0") }.performScrollTo().performTextReplacement("0")
            waitForIdle()
            assertFalse("∞" in text("krkte-result") || "NaN" in text("krkte-result"), "MED17 KRKATE must not show ∞/NaN")
            onNode(krkWriteBtn).assertIsNotEnabled()

            InjectionW7.run { fieldHolding("0") }.performScrollTo().performTextReplacement("-440")
            waitForIdle()
            onNode(krkWriteBtn).assertIsNotEnabled()

            InjectionW7.run { fieldHolding("-440") }.performScrollTo().performTextReplacement("440")
            waitForIdle()
            assertTrue(onAllNodes(krkWriteBtn and isEnabled()).fetchSemanticsNodes().isNotEmpty())
            InjectionW7.run { fieldHolding("2.48") }.performScrollTo().performTextReplacement("0")
            waitForIdle()
            onNode(krkWriteBtn).assertIsNotEnabled()

            // Bug 4 on MED17: KFLMIOP invalid / sub-pirg target pressures (0, -100, 50 mbar) must disable Write!
            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            waitForTag("kfmiop-output-y_cell_0_15")
            val iopWriteBtn = hasTestTag("kfmiop-write-button")

            for ((mapP, boostP) in listOf("0" to "5200", "-100" to "5200", "50" to "5200", "5200" to "0", "5200" to "-50", "5200" to "50")) {
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement(mapP)
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement(boostP)
                waitForIdle()
                onNode(iopWriteBtn).assertIsNotEnabled()
            }

            // Torque overflow: 5200 MAP / 5201 boost (> 1 count over 99.998% 16-bit max) refused!
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5201")
            waitForIdle()
            onNode(iopWriteBtn).assertIsNotEnabled()
            assertTrue("exceeds the maximum encodable" in textUnder("kfmiop-write-status"))

            assertContentEquals(stockBytes, r1.readBytes(), "Invalid KRKATE / KFLMIOP inputs must never touch R1.bin")
        }
    }

    // ── 4. MED17 Dual Injection corner & invalid cases (UI + domain FR checks) ──

    @Test
    fun `MED17 Dual Injection refuses zero or negative flow, 16-bit KRKTE overflow, boost exceeding PFI rail, invalid manual share, and logs without PFI signal`() {
        val stockBin = prepare404eCarFiles()
        val stockBytes = stockBin.readBytes()
        val synthDir = tempDir("mxt-med17-di-logs")
        val noPfiLog = File(synthDir, "ds1_no_pfi_signal.csv").apply {
            writeText(
                """
                DS1 firmware 1.0
                Time (TIME) (s),Engine speed (nmot_w) (1/min),Throttle (wdkba) (%),Relative load (rl_w) (%)
                0.0,3000,99.0,150.0
                0.1,4000,99.0,180.0
                """.trimIndent() + "\n"
            )
        }

        val storeRoot = tempDir("mxt-med17-di-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW_SIZE) {
            addCustomer("DI Edge Customer")
            val car = createCar(chooser, stockBin, "RS3 DI Edge", chooseProfileOption = 0)
            openSection("Setup")
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE_GDI) != null
            }
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

            openStep(CalibrationStepId.INJECTORS, "Dual Injection")
            waitUntil(timeoutMillis = WAIT_MS) { exists("dual-injection-pfi-current") }

            // A. Port Injector zero/negative flow -> calculation refused, Write disabled
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("0")
            onNodeWithText("Calculate Port KRKATE Scale Factor").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Write KRKATE_PFI to Rev. 1").assertIsNotEnabled()

            // B. Port Injector 16-bit overflow scaling: 145 -> 30 cc/min (4.83x * 0.238396 = 1.152 ms/% > 65535/96000 = 0.682656 ms/%)
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("30")
            onNodeWithText("Calculate Port KRKATE Scale Factor").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Write KRKATE_PFI to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val overflowStatus = tagText("dual-injection-write-status")
            assertTrue(
                "Write failed" in overflowStatus && "16-bit unsigned range" in overflowStatus,
                "16-bit KRKATE_PFI overflow must be refused by BinWriter: '$overflowStatus'"
            )
            assertContentEquals(stockBytes, r1.readBytes(), "Overflow refusal must leave R1.bin byte-identical")

            // C. Direct Injector negative flow -> calculation refused, Write disabled
            openView("Direct Injector")
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("-100")
            onNodeWithText("Calculate DI KRKATE Scale Factor").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Write KRKATE_GDI to Rev. 1").assertIsNotEnabled()

            // D. Split Calculator invalid inputs:
            openView("Split Calculator")
            // D1. DS1 log without InjSys_facPrtnPfiTar -> reports missing PFI split header / no PFI split data
            importOnTool(chooser, listOf(noPfiLog))
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("pfi-log-status") && (
                    "InjSys_facPrtnPfiTar" in tagText("pfi-log-status") ||
                        "No PFI split data found" in tagText("pfi-log-status")
                    )
            }

            // D2. Boost >= PFI rail gauge (4.5 bar manifold >= 4.0 bar rail -> differential <= 0) -> refused!
            onNodeWithTag("pfi-krkte-port").performScrollTo().performTextReplacement("0.04")
            onNodeWithTag("pfi-krkte-direct").performScrollTo().performTextReplacement("0.02")
            onNode(hasText("Manual") and hasClickAction()).performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("pfi-manual-share").performScrollTo().performTextReplacement("50")
            InjectionW7.run { field("Manifold gauge (bar)", 0) }.performScrollTo().performTextReplacement("4.5")
            onNodeWithTag("pfi-calculate").performScrollTo().performClick()
            waitForIdle()
            assertTrue(
                allTexts().any { "must exceed manifold" in it.lowercase() || "differential" in it.lowercase() || "positive" in it.lowercase() },
                "Boost >= PFI rail must report pressure error"
            )

            // D3. Manual PFI share > 100% -> refused!
            InjectionW7.run { field("Manifold gauge (bar)", 0) }.performScrollTo().performTextReplacement("1.5")
            onNodeWithTag("pfi-manual-share").performScrollTo().performTextReplacement("120")
            onNodeWithTag("pfi-calculate").performScrollTo().performClick()
            waitForIdle()
            assertTrue(allTexts().any { "between 0 and 100%" in it }, "Manual share > 100% must be refused")

            // D4. Zero KRKTE -> refused!
            onNodeWithTag("pfi-manual-share").performScrollTo().performTextReplacement("50")
            onNodeWithTag("pfi-krkte-port").performScrollTo().performTextReplacement("0")
            onNodeWithTag("pfi-calculate").performScrollTo().performClick()
            waitForIdle()
            assertTrue(allTexts().any { "KRKATE_PFI must be positive" in it }, "Zero KRKATE_PFI must be refused")

            assertContentEquals(stockBytes, r1.readBytes(), "Split Calculator corner cases never touch BIN")
        }

        // Domain FR check: DI_OVER_LIMIT & PFI_NEAR_LIMIT status flags at extreme load/RPM
        val highLoadDi = PfiShareCalculator.calculateInjectionOnTime(
            rpm = 7000.0, loadPercent = 350.0, pfiSharePercent = 0.0,
            portKrkte = 0.04, directKrkte = 0.032,
            pressureContext = InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        )
        assertEquals(InjectorStatus.DI_OVER_LIMIT, highLoadDi.status, "100% GDI at 350% load must flag DI_OVER_LIMIT")
        val highLoadPfi = PfiShareCalculator.calculateInjectionOnTime(
            rpm = 7000.0, loadPercent = 350.0, pfiSharePercent = 100.0,
            portKrkte = 0.05, directKrkte = 0.02,
            pressureContext = InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        )
        assertEquals(
            InjectorStatus.PFI_NEAR_LIMIT, highLoadPfi.status,
            "100% PFI exceeding 85% of available window at 7000 RPM must flag PFI_NEAR_LIMIT"
        )
    }

    // ── 5. Wrong-platform logs, cold/zero-WOT DS1 log, KFZWOP non-monotonic refusal, Fuel Trim FR contamination & BinWriter guards ──

    @Test
    fun `MED17 refuses wrong-platform logs, enforces cold-start and zero-WOT guards across tools, refuses non-monotonic KFZWOP, and enforces FR Fuel Trim filters`() {
        val stockBin = prepare404eCarFiles()
        val stockBytes = stockBin.readBytes()
        val logsDir = tempDir("mxt-med17-corner5-logs")
        val me7Log = File(PROJECT_ROOT, "example/me7/logs/me7/me7logger.csv").copyTo(File(logsDir, "me7logger.csv"))
        val zeitLog = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv").copyTo(File(logsDir, "zeitronix.csv"))
        val coldLog = PrivateTestData.file(DS1_COLD_LOG).copyTo(File(logsDir, File(DS1_COLD_LOG).name))

        // LogPolicy contract: MED17 rejects ME7Logger and Zeitronix logs!
        val me7Facts = LogDetector.inspect(me7Log)
        val zeitFacts = LogDetector.inspect(zeitLog)
        assertEquals(LogKind.ME7LOGGER_CSV, me7Facts.kind)
        assertEquals(LogKind.WIDEBAND_CSV, zeitFacts.kind)
        assertTrue(LogPolicy.judge(me7Log.name, me7Facts, EcuPlatform.MED17) is LogPolicy.Verdict.Refused, "MED17 must reject ME7Logger logs")
        assertTrue(LogPolicy.judge(zeitLog.name, zeitFacts, EcuPlatform.MED17) is LogPolicy.Verdict.Refused, "MED17 must reject Zeitronix logs")

        val storeRoot = tempDir("mxt-med17-corner5-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = WINDOW_SIZE) {
                addCustomer("MED17 Corner5")
                val car = createCar(chooser, stockBin, "RS3 Corner5", chooseProfileOption = 0)
                openSection("Setup")
                awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
                openStep(CalibrationStepId.INJECTORS)
                click("draft-create")
                waitForTag("draft-banner")
                val r1 = draftBin(store, car.id, 1)
                val r0 = store.revisionBin(car.id, 0)
                waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

                // A. Wrong-platform logs rejected when importing on Fuel Trim
                openStep(CalibrationStepId.FUEL_TRIM)
                val badImports = importOnTool(chooser, listOf(me7Log, zeitLog))
                assertTrue(badImports.none { it.startsWith("Imported ") }, "ME7/Zeitronix logs must not import into MED17 R0: $badImports")

                // B. Cold-start / zero-WOT real DS1 log (2023-05-19_21.08.33_log.csv)
                importOnTool(chooser, listOf(coldLog))
                waitUntil(timeoutMillis = 120_000L) {
                    exists("fuel-trim-status") && tagText("fuel-trim-status").startsWith("✓ Loaded 1 file(s)")
                }
                assertOutputCells("MED17 cold log TMRAA <= 65C filter", FuelTrimW3.COLD_CELLS)

                // On LDRPID: cold/zero-WOT log has no WOT rows -> Write buttons stay disabled
                openStep(CalibrationStepId.BOOST_CONTROL)
                waitUntil(timeoutMillis = WAIT_MS) { exists("ldrpid-write-kfldrl") }
                onNodeWithTag("ldrpid-write-kfldrl").assertIsNotEnabled()
                onNodeWithTag("ldrpid-write-kfldimx").assertIsNotEnabled()

                // On Optimizer: cold/zero-WOT log has 0 WOT rows and offers no maps
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                awaitAnalysis(0)
                assertTrue(offeredExports().isEmpty(), "Zero-WOT MED17 Optimizer must offer no maps")

                // C. KFZWOP non-monotonic load axis refusal at BOTH UI (MapAxis) and binary-quantization (BinWriter) layers
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                // C1. Obvious inversion (col 11 = 150 <= col 10 = 190.0078): MapAxis rejects in-UI before commit
                editCell("kfzwop-output-x_cell_0_11", "150")
                assertTrue(
                    allTexts().any { "strictly increasing" in it },
                    "MapAxis must immediately reject non-increasing axis value 150 <= 190.0078"
                )
                assertFalse(
                    tagText("kfzwop-output-x_cell_0_11").startsWith("150"),
                    "Rejected non-monotonic value 150 must not commit to axis"
                )
                // C2. Quantization-collision inversion (col 11 = 190.01 > 190.0078125 as Double, so MapAxis accepts it,
                //     but BOTH quantize to raw 16-bit word 8107 = 190.0078125 on disk -> BinWriter MUST refuse!)
                editCell("kfzwop-output-x_cell_0_11", "190.01")
                click("kfzwop-write-button")
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()
                val zwopStatus = tagText("kfzwop-write-status")
                assertTrue(
                    "Write failed" in zwopStatus && "strictly increasing" in zwopStatus,
                    "Quantization-colliding KFZWOP load axis must be refused by BinWriter: '$zwopStatus'"
                )

                assertContentEquals(stockBytes, r1.readBytes(), "Refused writes must leave R1.bin untouched")
                assertContentEquals(stockBytes, r0.readBytes(), "R0.bin must stay untouched")
            }
        }

        // D. MED17 FR PLSOL psrs boundary checks & Fuel Trim FR contamination filter verification
        assertEquals(0.0, Plsol.psrs(150.0, 0.0, 300.0), 1e-9, "MED17 psrs fupsrls=0 returns 0")
        assertEquals(6000.0, Plsol.psrs(800.0, 0.05, 300.0), 1e-9, "MED17 psrs clamps at 6000 hPa")
        assertEquals(1771.507, Plsol.psrs(150.0, 0.1045, 336.1), 0.01, "MED17 BGRLSOL psrs_w = rl/fupsrls + pbrints")

        // Verify MED17 FR learning conditions in FuelTrimAnalyzer reject every contaminated sample:
        //   row 0: cold engine (tmot=50 <= 65 TMRAA) -> REJECTED
        //   row 1: open loop (B_lr=0) -> REJECTED
        //   row 2: fuel cut active (B_sa=1) -> REJECTED
        //   row 3: canister purge active (B_te=1) -> REJECTED
        //   row 4: full-load enrichment (B_vl=1) -> REJECTED
        //   row 5: catalyst heating (B_lamkh=1) -> REJECTED
        //   row 6: wall-film transient (B_ukg=1) -> REJECTED
        //   row 7: off-stoich lambda setpoint (lamsbg_w=0.82 outside 0.98..1.02) -> REJECTED
        //   row 8: rapid RPM transient (+2000 rpm in 0.1 s = 20000 rpm/s > 1000) -> REJECTED
        //   row 9..13: 5 clean steady-state warm closed-loop samples at (2000 rpm, 50% load) with frm_w=1.05 -> ACCEPTED (+5.0%)!
        val times = listOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 100.0, 101.0, 102.0, 103.0, 104.0)
        val rpms  = listOf(2000.0, 2000.0, 2000.0, 2000.0, 2000.0, 2000.0, 2000.0, 2000.0, 4000.0, 2000.0, 2000.0, 2000.0, 2000.0, 2000.0)
        val loads = List(14) { 50.0 }
        val stfts = List(9) { 1.25 } + List(5) { 1.05 } // contaminated rows ask +25%, clean rows ask +5%!
        val ltfts = List(14) { 1.0 }
        val tmots = listOf(50.0) + List(13) { 90.0 }
        val blr   = listOf(1.0, 0.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0)
        val bsa   = listOf(0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val bte   = listOf(0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val bvl   = listOf(0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val blkh  = listOf(0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val bukg  = listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val lams  = listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 0.82, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0)
        val logData = mapOf(
            Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to times,
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to loads,
            Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER to stfts,
            Med17LogFileContract.Header.LTFT_COLUMN_HEADER to ltfts,
            Med17LogFileContract.Header.ENGINE_TEMPERATURE_HEADER to tmots,
            Med17LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to blr,
            Med17LogFileContract.Header.FUEL_CUT_HEADER to bsa,
            Med17LogFileContract.Header.PURGE_ACTIVE_HEADER to bte,
            Med17LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER to bvl,
            Med17LogFileContract.Header.CATALYST_HEATING_HEADER to blkh,
            Med17LogFileContract.Header.TRANSIENT_COMP_ACTIVE_HEADER to bukg,
            Med17LogFileContract.Header.REQUESTED_LAMBDA_HEADER to lams,
        )
        val ftResult = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = logData,
            rpmBins = doubleArrayOf(1000.0, 2000.0, 4000.0),
            loadBins = doubleArrayOf(25.0, 50.0, 100.0),
            settings = FuelTrimSettings(minimumSamples = 3, maximumRpmChangePerSecond = 1000.0)
        )
        // Only the 5 clean rows at (2000 rpm, 50% load) may contribute -> +5.0% (NOT polluted by the 9 +25% contaminated rows!)
        assertEquals(5, ftResult.diagnostics[1][1].sampleCount, "Exactly 5 clean samples should pass FR filters")
        assertTrue(abs(ftResult.toFuelTrimResult().avgTrims[1][1] - 5.0) < 0.05, "Clean cell must average +5.0%, got ${ftResult.toFuelTrimResult().avgTrims[1][1]}")
        assertEquals(0, ftResult.diagnostics[2][1].sampleCount, "Rapid RPM transient row at 4000 rpm must be filtered out")

        // E. BinWriter read-only guard on 404E BIN
        val guardDir = tempDir("mxt-med17-guard")
        val binCopy = PrivateTestData.file(BIN_404E_STOCK).copyTo(File(guardDir, "readonly.bin"))
        val defs = data.parser.xdf.XdfParser.parseToList(java.io.FileInputStream(PrivateTestData.file(XDF_404E))).second
        val pfiDef = defs.first { it.zAxis.address == InjectionW7.KRKTE_PFI }
        binCopy.setReadOnly()
        try {
            assertFailsWith<Exception>("BinWriter must refuse read-only MED17 BIN") {
                BinWriter.write(binCopy, pfiDef, Map3d().apply { zAxis = arrayOf(arrayOf(0.1)) })
            }
        } finally {
            binCopy.setWritable(true)
        }
    }
}
