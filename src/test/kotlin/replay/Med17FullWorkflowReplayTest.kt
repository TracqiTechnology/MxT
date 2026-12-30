package replay

import domain.model.platform.CalibrationPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.parser.xdf.TableDefinition
import data.project.ProjectStore
import data.project.draft.WriteTarget
import domain.model.fueltrim.FuelTrimBulkApply
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.axisTexts
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import replay.LdrpidW4Interactions.awaitCleared
import replay.LdrpidW4Interactions.cells
import replay.LdrpidW4Interactions.refusedWrite
import replay.LdrpidW4Interactions.write as writeLdrpidMap
import replay.OptimizerW9Interactions
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.exportSelected
import replay.OptimizerW9Interactions.offeredExports
import replay.OptimizerW9Interactions.selectLink
import replay.OptimizerW9Interactions.uncheckExport
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.reloadTool
import replay.RevisionLogsInteractions.toolLogsLabel
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.analyzedPressures
import replay.TunerSession404e.assertImage
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.listedSharers
import replay.TunerSession404e.sha256
import replay.TunerSession404e.textUnder
import replay.TunerSession404e.withRegions
import support.PackagedReplay
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Full chained end-to-end MED17.1.62 workflow through the real app shell ([ui.navigation.MxTApp]),
 * [ProjectStore], [domain.port.DraftRepository], and [data.logs.RevisionLogStore].
 *
 * Chains ALL 10 MED17 Calibration & Optimizer steps sequentially into the SAME evolving `R1.bin`,
 * finishes `R1`, restarts the app from disk, and verifies:
 *
 *  1. Every calculated correction matches the Bosch MED17.1.62 Funktionsrahmen & independent
 *     offline derivations (`src/test/resources/e2e/derive_med17_full_e2e.py`, `InjectionW7`,
 *     `FuelTrimW3`, `TunerSession404e`, `LdrpidW4Literals`) — zero MxT code used to derive expectations.
 *  2. Every write modifies ONLY its exact target regions in `R1.bin` (zero cross-map clobbering
 *     across all 10 sequential writes, and `R0.bin` stays 100% byte-identical to stock/OTS).
 *  3. Real forward dependencies hold:
 *     - the second port injector change starts from Step 1's written `KRKATE_PFI` (`0.078781 ms/%`) and
 *       goes 440 -> 880 cc/min;
 *     - PFI Share's On-time dialog loads real DS1 `InjSys_facPrtnPfiTar` data and computes FRLFSDP `√ΔP`
 *       on-times using Step 2's written `KRKTE_PFI` and `KRKTE_GDI`;
 *     - Fuel Trim applies FR-filtered `rk_w` corrections to all 63 tables (z-only) and reverts one
 *       kept cell `(5,5)` back to `R0`;
 *     - PLSOL evaluates MED17 `BGRLSOL` (`psrs_w = rlsol/fupsrls + pbrints`) on real DS1 WOT logs;
 *     - KFLMIOP -> KFLMIRL -> KFZWOP -> KFZW chain cleanly without clobbering any earlier table;
 *     - Optimizer computes KFLDIMX corrections on top of LDRPID's newly written KFLDIMX x-axis;
 *     - Finishing `R1` freezes `R1.bin` read-only and all 10 steps survive app restart.
 *  4. Cross-variant coverage exercises `404A`, `404G`, `404H`, `404J`, and `404L` through full
 *     draft creation, calibration writes, Finish R1, and restart.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class Med17FullWorkflowReplayTest : ProjectReplayTest() {

    private companion object {
        val E2E_WINDOW = Size(1800f, 2200f)

        const val XDF_404E = "example/med17/404E/404E_normal.xdf"
        val TARGET_TOP_WORD = listOf(0x32, 0x54)
        const val BIN_404E_STOCK = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val BIN_404E_STAGE1 = "example/med17/404E/ots/ots-stage-1.bin"

        const val DS1_COLD_LOG = "example/med17/logs/2023-05-19_21.08.33_log.csv"
        const val DS1_WOT_LOG1 = "example/med17/logs/2023-05-19_21.31.12_log.csv"
        const val DS1_WARM_LOG = "example/med17/logs/2024-05-19_00.38.06_log.csv"
        const val DS1_WOT_LOG2 = "example/med17/logs/2024-10-25_17.50.39_log.csv"

        // Step 1 -> Step 2 chained KRKTE_PFI & KRKTE_GDI (derive_med17_full_e2e.py)
        // Step 1: 440 cc/min -> raw 7563 = 0x1D8B -> decoded 0.078781 ms/%
        // Step 2a: Dual Injection Port 440 -> 880 cc/min (x0.5) on top of Step 1 -> raw 3781 = 0x0EC5 -> 0.039385 ms/%
        // Step 2b: Dual Injection Direct 380 -> 570 cc/min (x2/3) on stock 3087 -> raw 2058 = 0x080A -> 0.021437 ms/%
        val PFI_440_BYTES = listOf(0x8C, 0x1D)
        val PFI_880_BYTES = listOf(0xC6, 0x0E)
        val GDI_1615_BYTES = listOf(0x0C, 0x08)

        // Step 4: PLSOL FR curve at log WOT means 1002.4 / 30.2 / 0.1045 / 336.1
        val PLSOL_MEANS_HPA = listOf(814.569, 1293.038, 1771.507)

        // Step 9: LDRPID 404E addresses & new KFLDIMX x-axis per BIN (derive_med17_full_e2e.py Step 10 /
        // LdrpidW4Literals: fixed anchors at flat-prefix start 0 hPa, logged boost 400..900 hPa, and
        // file boost-request top 1700 hPa stock / 2100 hPa stage-1, with spare columns placed greedily
        // at the file breakpoint or computed-line endpoint of largest error).
        const val KFLDRL_Z = 0x4D7B8
        const val KFLDRL_BYTES = 16 * 10 * 2
        const val KFLDIMX_Z = 0x4D3E2
        const val KFLDIMX_BYTES = 16 * 8 * 2
        const val KFLDIMX_X = 0x4EBBC
        const val KFLDIMX_X_BYTES = 8 * 2
        val LDRPID_NEW_IMX_X = mapOf(
            "404E stock" to listOf(0, 2560, 10240, 15360, 20480, 23040, 33280, 43520),
            "404E OTS stage-1" to listOf(0, 7680, 10240, 12797, 23040, 30720, 38400, 53760),
        )

        // Step 10: Optimizer KFLDIMX cells computed ON TOP OF LDRPID's new KFLDIMX x-axis
        // (derive_med17_full_e2e.py Step 10: 8% overhead, after subtracting MED17 I-limit terms —
        // logged ldimxr_w - R0 KFLDIMX on CWLDIMX=0 stock; KFLDIOPU + KFLDIWL + LDIATA + KFLDIBS
        // map fallback on CWLDIMX=1 stage-1 without plsolr_w/plgru_w).
        val CHAINED_OPT_IMX_CELLS = mapOf(
            "404E stock" to mapOf(
                (7 to 7) to 15093,
                (8 to 7) to 17107,
                (9 to 7) to 18355,
                (10 to 7) to 20000,
                (11 to 7) to 20000,
                (12 to 7) to 20000,
                (13 to 7) to 20000,
                (14 to 7) to 20000,
                (15 to 7) to 20000,
            ),
            "404E OTS stage-1" to mapOf(
                (7 to 6) to 8504,
                (8 to 6) to 11389,
                (9 to 6) to 11138,
                (10 to 6) to 11442,
                (11 to 6) to 20000,
                (11 to 7) to 18003,
                (12 to 6) to 20000,
                (12 to 7) to 20000,
                (13 to 6) to 19996,
                (13 to 7) to 18564,
                (14 to 6) to 20000,
                (14 to 7) to 18347,
                (15 to 6) to 20000,
                (15 to 7) to 18647,
            ),
        )
    }

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun assertChangedOnly(what: String, before: ByteArray, after: ByteArray, vararg allowed: IntRange) {
        val outside = ReplayOracles.changedOffsets(before, after).filter { at -> allowed.none { at in it } }
        assertTrue(
            outside.isEmpty(),
            "$what changed ${outside.size} bytes outside allowed regions, first at " +
                outside.take(6).joinToString { "0x${it.toString(16)}" }
        )
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<TableDefinition, domain.math.map.Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    private fun SkikoComposeUiTest.waitForText(tag: String, expected: String) {
        waitUntil(timeoutMillis = WAIT_MS) { exists(tag) && text(tag) == expected }
        assertEquals(expected, text(tag), "text of $tag")
    }

    // ── Test 1 & Test 2: Complete 10-step 404E Stock & OTS Stage-1 E2E ────

    @Test
    fun `complete 10-step MED17 404E stock calibration and optimizer workflow writes every correction cleanly into R1 and survives finish and restart`() {
        runFull404eChain(
            pairLabel = "404E stock",
            binRelPath = BIN_404E_STOCK,
            carName = "2018 RS3 404E Stock",
            finishName = "Full E2E MED17 Stock Tune"
        )
    }

    @Test
    fun `complete 10-step MED17 404E OTS stage-1 calibration and optimizer workflow writes every correction cleanly into R1 and survives finish and restart`() {
        runFull404eChain(
            pairLabel = "404E OTS stage-1",
            binRelPath = BIN_404E_STAGE1,
            carName = "2018 RS3 404E Stage 1",
            finishName = "Full E2E MED17 Stage 1 Tune"
        )
    }

    @Test
    fun dazaDs1FullSession() {
        runFull404eChain("404E stock", BIN_404E_STOCK, "RS3 DAZA", "DAZA R1", daza = true)
    }

    private fun runFull404eChain(
        pairLabel: String, binRelPath: String, carName: String, finishName: String, daza: Boolean = false,
    ) {
        val pair = BinSweepPairs.all.single { it.platform == "MED17" && it.label == pairLabel }
        val variant = TunerSession404e.variantOf(pair)
        val expected404 = TunerSession404e.expectedOf(pair)
        val literals404 = TunerSession404e.LITERALS.getValue(pairLabel)

        val packagedStore = if (daza) PackagedReplay.storeFor("DAZA") else null
        val carDir = packagedStore?.resolve("inputs") ?: tempDir("mxt-med17-e2e-car")
        val binSrc = PrivateTestData.file(binRelPath)
        val xdfSrc = PrivateTestData.file(XDF_404E)
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val stockBytes = stockBin.readBytes()
        assertEquals(emptyList(), InjectionW7.premise(stockBytes), "$pairLabel injection/KFZWOP premise")
        assertEquals(expected404.iopBefore, sha256(TunerSession404e.iopBytes(variant, stockBytes)), "$pairLabel KFLMIOP premise")

        val logsDir = tempDir("mxt-med17-e2e-logs")
        val coldLog = PrivateTestData.file(DS1_COLD_LOG).copyTo(File(logsDir, File(DS1_COLD_LOG).name))
        val wotLog1 = PrivateTestData.file(DS1_WOT_LOG1).copyTo(File(logsDir, File(DS1_WOT_LOG1).name))
        val warmLog = PrivateTestData.file(DS1_WARM_LOG).copyTo(File(logsDir, File(DS1_WARM_LOG).name))
        val wotLog2 = PrivateTestData.file(DS1_WOT_LOG2).copyTo(File(logsDir, File(DS1_WOT_LOG2).name))

        val storeRoot = packagedStore ?: tempDir("mxt-med17-e2e-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        lateinit var carId: String
        lateinit var finalR1Bytes: ByteArray
        lateinit var kflmirlWrittenBytes: ByteArray
        lateinit var kfldrlWrittenBytes: ByteArray
        lateinit var kfldimxAfterOptBytes: ByteArray
        lateinit var rkwSnapshotAfterStep3: Map<Int, ByteArray>

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = E2E_WINDOW) {
                addCustomer("RS3 Customer")
                val car = createCar(chooser, stockBin, carName, chooseProfileOption = if (daza) 1 else 0)
                waitUntil(timeoutMillis = WAIT_MS) {
                    projectFixture!!.calibration.state.value.platformPair.binary == CalibrationPlatform.MED17_DS1
                }
                val engine = if (daza) "2.5T DAZA" else "2.5T"
                assertEquals("Audi RS3 / TTRS $engine — MED17.1.62 (DS1)", car.profileName)
                carId = car.id
                val r0 = store.revisionBin(carId, 0)
                assertNotWritable(r0)
                assertContentEquals(stockBytes, r0.readBytes(), "$pairLabel: R0 must match source BIN")

                openSection("Setup")
                awaitMapParsed {
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null
                }

                // Rev. 0 stays read-only while the first write targets draft Rev. 1.
                openStep(CalibrationStepId.INJECTORS)
                waitForTag("draft-bar")
                val r1 = draftBin(store, carId, 1)

                // ── STEP 1: Injectors (KRKATE_PFI 440 cc/min, all ten map switches) ─
                val port = "med17-port-write-band"
                val direct = "med17-direct-write-band"
                fun awaitBefore(band: String, shown: String) =
                    waitUntil(timeoutMillis = WAIT_MS) { writeBandBefore(band).firstOrNull() == shown }
                showInjectorsView("port")
                awaitBefore(port, switch0Shown(stockBytes, Med17Injectors.PORT))
                assertEquals("0.496", text("med17-cylinder-displacement"), "2.48L / 5 cyl = 0.496 dm^3")
                typeInjectorField("med17-e0-density", "0.755")
                typeInjectorField("med17-e100-density", "0.785")
                typeInjectorField("med17-injector-flow", "440")
                val shownKrkate = writeBandAfter(port).first()
                assertTrue(
                    abs(shownKrkate.toDouble() - InjectionW7.FR_KRKATE_440) <= InjectionW7.FR_KRKATE_440 * InjectionW7.FR_TOLERANCE,
                    "KRKATE $shownKrkate must match MED17 FR Formel 158 ${InjectionW7.FR_KRKATE_440}"
                )
                val beforeStep1 = store.revisionBin(carId, 0).readBytes()
                writeInjectorBand("KRKATE_PFI × 20")
                waitForTag("draft-banner")
                assertTrue(text("draft-banner-summary").startsWith("Rev. 1 DRAFT from Rev. 0"))
                assertTrue(r1.isFile && r1.canWrite(), "R1 draft BIN must be writable")
                assertContentEquals(stockBytes, beforeStep1)
                // KRKATE = 1.2929 x 0.496 / (100 x 1.6667e-5 x AFR x cc/min x density) x 96000, nearest count stored,
                // as InjectionW7 derives the words: gasoline 440 = 7563.86 -> 7564, ethanol (9.0 / 0.785) 11882.
                val afterStep1 = r1.readBytes()
                assertEquals(PFI_440_BYTES, InjectionW7.bytes(afterStep1, Med17Injectors.PORT.gasoline(0), 2), "Step 1 KRKTE_PFI switch 0 bytes")
                Med17Injectors.assertAllSwitchesWritten(beforeStep1, afterStep1, Med17Injectors.PORT, 7564, 11882)
                awaitBefore(port, "0.078792")

                // ── STEP 2: a bigger port injector, a bigger direct injector, then PFI Share's on-time ──
                // Step 2a: 440 -> 880 cc/min: half of step 1's gasoline value, 3781.93 -> 3781; ethanol 5941.
                typeInjectorField("med17-injector-flow", "880")
                assertEquals(0.039395, writeBandAfter(port).first().toDouble(), 2e-6, "Step 2a port KRKATE")
                val beforeStep2a = r1.readBytes()
                writeInjectorBand("KRKATE_PFI × 20")
                val afterStep2a = r1.readBytes()
                assertEquals(PFI_880_BYTES, InjectionW7.bytes(afterStep2a, Med17Injectors.PORT.gasoline(0), 2), "Step 2a KRKATE_PFI 880cc switch 0 bytes")
                Med17Injectors.assertAllSwitchesWritten(beforeStep2a, afterStep2a, Med17Injectors.PORT, 3782, 5941)
                awaitBefore(port, "0.039396")

                // Step 2b: 1615.5 cc/min direct injectors at 100 bar: gasoline 2060.05 -> 2060, ethanol 3236.
                showInjectorsView("direct")
                awaitBefore(direct, switch0Shown(stockBytes, Med17Injectors.DIRECT))
                typeInjectorField("med17-injector-flow", "1615.5")
                val beforeStep2b = r1.readBytes()
                writeInjectorBand("KRKATE × 20")
                val afterStep2b = r1.readBytes()
                assertEquals(GDI_1615_BYTES, InjectionW7.bytes(afterStep2b, Med17Injectors.DIRECT.gasoline(0), 2), "Step 2b KRKATE 1.5x flow switch 0 bytes")
                Med17Injectors.assertAllSwitchesWritten(beforeStep2b, afterStep2b, Med17Injectors.DIRECT, 2060, 3236)
                awaitBefore(direct, "0.021458")

                // Step 2c: Split Calculator with real DS1 InjSys_facPrtnPfiTar log (WOT-filtered) + FRLFSDP sqrt(dP) math
                openStep(CalibrationStepId.PFI_SHARE)
                importOnTool(chooser, listOf(wotLog1))
                onNodeWithTag("pfi-on-time-open").performScrollTo().performClick()
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) {
                    exists("pfi-log-status") && tagText("pfi-log-status").startsWith("✓ Loaded 11 RPM points from ${wotLog1.name}")
                }
                val screenAfterLog = allTexts()
                for (expectedPfiPct in listOf("48.1", "50.0", "45.8", "35.6")) {
                    assertTrue(expectedPfiPct in screenAfterLog, "Step 2c logged PFI share must contain $expectedPfiPct%")
                }
                // FRLFSDP check: 5000 RPM, 150% load, manual 50% PFI, ref dP 4.0 bar, rail 4.0 bar, boost 1.5 bar -> op dP 2.5 bar
                onNodeWithTag("pfi-krkte-port").performScrollTo().performTextReplacement("0.039385")
                onNodeWithTag("pfi-krkte-direct").performScrollTo().performTextReplacement("0.021437")
                onNodeWithTag("pfi-target-rpm").performScrollTo().performTextReplacement("5000")
                onNodeWithTag("pfi-target-load").performScrollTo().performTextReplacement("150")
                onNode(hasText("Manual") and hasClickAction()).performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("pfi-manual-share").performScrollTo().performTextReplacement("50")
                waitForIdle()
                // Enter explicit 4.0 bar ref dP and 1.5 bar gauge boost so FRLFSDP differential pressure = 4.0 - 1.5 = 2.5 bar -> sqrt(4.0/2.5)
                InjectionW7.run { field("PFI reference ΔP (bar)", 0) }.performScrollTo().performTextReplacement("4.0")
                InjectionW7.run { field("Manifold gauge (bar)", 0) }.performScrollTo().performTextReplacement("1.5")
                waitForIdle()
                onNodeWithTag("pfi-calculate").performScrollTo().performClick()
                waitForIdle()
                val calcText = tagText("pfi-calculation-result")
                for (expectedLine in listOf(
                    "Available window: 24.00 ms",
                    "Effective KRKATE: PFI 0.04982, GDI 0.01384",
                    "Port (PFI) on-time:   3.7364 ms",
                    "Direct (GDI) on-time: 1.0378 ms",
                    "Total on-time:        4.7742 ms"
                )) {
                    assertTrue(expectedLine in calcText, "Step 2c FRLFSDP on-time check missing '$expectedLine' in:\n$calcText")
                }
                // Gauge + 1.01325 bar, displayed to two decimals. 5.01 - 3.01 = 2 bar differential.
                // .039385 * sqrt(3/2) = .04823657676 ms/%, times 150 * 50% = 3.617743 ms.
                onNodeWithTag("pfi-pressure-mode-abs").performScrollTo().performClick()
                waitForIdle()
                InjectionW7.run { field("PFI rail abs (bar)", 0) }.assertTextContains("5.01")
                InjectionW7.run { field("Manifold abs (bar)", 0) }.assertTextContains("2.51")
                InjectionW7.run { field("PFI reference ΔP (bar)", 0) }.performScrollTo().performTextReplacement("3.0")
                InjectionW7.run { field("Manifold abs (bar)", 0) }.performScrollTo().performTextReplacement("3.01")
                onNodeWithTag("pfi-calculate").performScrollTo().performClick()
                waitForIdle()
                val absolute = tagText("pfi-calculation-result")
                assertTrue("Effective KRKATE: PFI 0.04824, GDI 0.01384" in absolute, absolute)
                assertTrue("Port (PFI) on-time:   3.6177 ms" in absolute, absolute)
                onNodeWithTag("pfi-pressure-mode-gauge").performScrollTo().performClick()
                waitForIdle()
                InjectionW7.run { field("PFI rail gauge (bar)", 0) }.assertTextContains("4.00")
                InjectionW7.run { field("Manifold gauge (bar)", 0) }.assertTextContains("2.00")
                assertContentEquals(afterStep2b, r1.readBytes(), "Step 2c Split Calculator is read-only")
                onNodeWithTag("pfi-on-time-dialog-done").performClick()
                waitForIdle()

                // ── STEP 3: Fuel Trim (rk_w, 63 tables bulk apply + keep (5,5) at R0) ──
                openStep(CalibrationStepId.FUEL_TRIM)
                val trimRegressionLog = FuelTrimW3.fixedGridLog(wotLog2).copyTo(File(logsDir, "fuel-trim-regression.csv"))
                importOnTool(chooser, listOf(FuelTrimW3.fixedGridLog(coldLog), warmLog, trimRegressionLog))
                waitUntil(timeoutMillis = 120_000L) {
                    exists("fuel-trim-status") && tagText("fuel-trim-status").startsWith("✓ Loaded 4 file(s)")
                }
                val trimTables = FuelTrimBulkApply.enumerateRkwTables(projectFixture!!.tables)
                // Verify cold-start FR TMRAA filter on 2023-05-19_21.08.33_log.csv
                keepOnly(coldLog.name)
                waitUntil(timeoutMillis = 120_000L) {
                    exists("fuel-trim-status") && tagText("fuel-trim-status").startsWith("✓ Loaded 1 file(s)")
                }
                keepFuelTrimFileAxes(trimTables)
                assertOutputCells("Step 3 cold log TMRAA", FuelTrimW3.COLD_CELLS)

                // Switch to regression log (2024-10-25_17.50.39) & bulk apply to all 63 rk_w tables
                keepOnly(trimRegressionLog.name)
                waitUntil(timeoutMillis = 120_000L) {
                    exists("fuel-trim-status") && tagText("fuel-trim-status").startsWith("✓ Loaded 1 file(s)")
                }
                keepFuelTrimFileAxes(trimTables)
                assertOutputCells("Step 3 regression log", FuelTrimW3.REGRESSION_CELLS)
                val rkwTables = trimTables.map { it.tableDefinition }
                assertEquals(FuelTrimW3.RKW_TABLES, rkwTables.size, "Step 3 must find all 63 rk_w tables")
                val beforeStep3 = r1.readBytes()

                tickAllFuelTrimTables()
                writeFuelTrim(FuelTrimW3.RKW_TABLES)
                val afterBulk = r1.readBytes()
                for (z in FuelTrimW3.ASSERTED_Z) {
                    for (cell in FuelTrimW3.RAW_CELLS) {
                        val raw = u16(afterBulk, z + cell.offsetInTable)
                        assertTrue(raw in cell.afterApply, "Step 3 bulk rk_w 0x${(z + cell.offsetInTable).toString(16)} = $raw not in ${cell.afterApply}")
                    }
                }
                val rkwZRanges = rkwTables.map { it.zAxis.address until it.zAxis.address + 512 }.toTypedArray()
                assertChangedOnly("Step 3 bulk 63 rk_w z-only", beforeStep3, afterBulk, *rkwZRanges)
                awaitMapParsed { maps ->
                    val primary = maps.singleOrNull { it.first.tableName == FuelTrimW3.INPUT_TABLE }?.second
                    primary != null && abs(primary.zAxis[5][5] - u16(afterBulk, FuelTrimW3.INPUT_Z + 2 * (5 * 16 + 5)) * 0.000030517578125) < 1e-6
                }

                // Keep (5,5) at R0 and write map switch 0 -> ONLY cell (5,5) of its six rk_w tables reverts to R0!
                awaitTag("fuel-trim-no-cells", 120_000L) { it == "Nothing to write" }
                pickMapSwitch(0)
                selectGridCell(5, 5)
                onNodeWithTag("fuel-trim-keep").performScrollTo().performClick()
                waitForIdle()
                writeFuelTrim(6)
                onNode(
                    hasText("Written successfully") and hasAnyAncestor(hasTestTag("fuel-trim-write-status")),
                    useUnmergedTree = true
                ).assertExists()
                val afterStep3 = r1.readBytes()
                assertSwitch0Write(afterBulk, afterStep3)
                assertEquals(
                    listOf(5 * 16 + 5),
                    (0 until 16 * 16).filter { i -> u16(afterBulk, FuelTrimW3.INPUT_Z + 2 * i) != u16(afterStep3, FuelTrimW3.INPUT_Z + 2 * i) },
                    "Step 3: the write changes the kept cell and nothing else",
                )
                for (cell in FuelTrimW3.RAW_CELLS) {
                    val raw = u16(afterStep3, FuelTrimW3.INPUT_Z + cell.offsetInTable)
                    assertTrue(raw in cell.afterWrite, "Step 3 after keep (5,5): (${cell.row},${cell.col})=$raw not in ${cell.afterWrite}")
                }
                rkwSnapshotAfterStep3 = FuelTrimW3.ASSERTED_Z.associateWith { z -> afterStep3.copyOfRange(z, z + 512) }

                // ── STEP 4: PLSOL (MED17 BGRLSOL psrs_w on WOT logs, mbar absolute only, read-only) ──
                openStep(CalibrationStepId.BOOST_REQUEST)
                importOnTool(chooser, listOf(wotLog2))
                keepOnly(wotLog1.name, wotLog2.name)
                waitUntil(timeoutMillis = WAIT_MS) { InjectionW7.run { chartSeries() }.size == 2 }
                for (mean in listOf(InjectionW7.MEAN_BARO, InjectionW7.MEAN_TANS, InjectionW7.MEAN_FUPSRL, InjectionW7.MEAN_PBRINTS)) {
                    waitUntil(timeoutMillis = 15_000L) {
                        runCatching { InjectionW7.run { fieldHolding(mean) }.assertExists() }.isSuccess
                    }
                }
                val pts = InjectionW7.run { chartSeries() }.single { it.name == "Boost for the load" }.points.toMap()
                for ((load, hpa) in listOf(50.0, 100.0, 150.0).zip(PLSOL_MEANS_HPA)) {
                    val shown = pts[load] ?: fail("Step 4 PLSOL Boost for the load missing load $load")
                    assertEquals(hpa, shown, 0.15, "Step 4 PLSOL Boost for the load @ $load")
                }
                assertContentEquals(afterStep3, r1.readBytes(), "Step 4 PLSOL writes nothing")

                // Steps 7 and 8 run before 5 and 6: they edit the timing maps on their stock load axes, which the new torque
                // target of step 5 then moves with KFLMIOP's.
                // ── STEP 7: KFZWOP (SRLOPUW col 11 + shared-axis siblings) ──
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                val beforeZwop = r1.readBytes()
                editCell("kfzwop-output-x_cell_0_11", InjectionW7.EDIT1)
                pressPageWrite()
                assertTrue(InjectionW7.SHARER in tagText("shared-axis-affected-list"), "Step 7 KFZWOP lists '${InjectionW7.SHARER}'")
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()
                assertEquals("Written successfully", pageStatus())
                val afterZwop = r1.readBytes()
                assertEquals(emptyList(), InjectionW7.loadEditProblems(beforeZwop, afterZwop, col = 11), "Step 7 SRLOPUW regions")
                assertEquals(InjectionW7.AXIS_WORD_11, InjectionW7.bytes(afterZwop, InjectionW7.LOAD_AXIS + 22, 2), "Step 7 SRLOPUW[11]")
                for ((r, word) in InjectionW7.EXACT1) {
                    assertEquals(word, afterZwop[InjectionW7.KFZWOP_Z + r * InjectionW7.COLS + 11].toInt(), "Step 7 KFZWOP[$r][11]")
                    if (r in InjectionW7.SHARER_ROWS) {
                        assertEquals(word, afterZwop[InjectionW7.SHARER_Z + r * InjectionW7.COLS + 11].toInt(), "Step 7 sharer[$r][11]")
                    }
                }

                // 8747 is halfway between raw 8107 and 9387. For every row of both
                // maps the signed count must be the midpoint (at most half a count at ties).
                for (base in listOf(0x5DCC0, 0x5DD80)) {
                    for (row in 0 until 16) {
                        val end = base + row * 12 + 11
                        val sum = beforeZwop[end - 1].toInt() + beforeZwop[end].toInt()
                        assertTrue(abs(2 * afterZwop[end].toInt() - sum) <= 1, "SRLOPUW $base row $row")
                    }
                }

                // ── STEP 8: KFZW (475% load + 9000 RPM + shared-axis siblings) ──
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                val beforeZw = r1.readBytes()
                editCell("kfzw-input-x_cell_0_15", "475")
                editCell("kfzw-output-y_cell_0_19", "9000")
                clickPageWrite()
                TunerSession404e.assertKfzwSharers(variant, xdfSrc, beforeZw, listedSharers())
                confirm("Write anyway")
                assertTrue(pageStatus().contains("Written successfully"))
                val afterZw = r1.readBytes()
                assertImage("Step 8 KFZW write", TunerSession404e.kfzwWritten(variant, expected404, beforeZw, xdfSrc), afterZw)
                awaitMapParsed {
                    val zw = projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.second
                    zw != null && abs(zw.xAxis[15] - 474.98) < 0.1 && abs(zw.yAxis[19] - 9000.0) < 0.5
                }

                // ── STEP 5: KFLMIOP (5200/5200 + RPM 9000 + 16-bit max 0xFFFF) ──
                openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
                val beforeIop = r1.readBytes()
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_15", "9000")
                val oneOver = expected404.oneOverRows.count()
                val expectedNotice = "$oneOver ${if (oneOver == 1) "cell" else "cells"} at 100.000 % written as 99.998 %, the 16-bit maximum"
                assertTrue(expectedNotice in allTexts(), "Step 5 16-bit max notice '$expectedNotice'")
                clickPageWrite()
                assertTrue(
                    "Are you sure you want to write KFLMIOP, KFLMIRL, KFZWOP and KFZW to the binary?" in allTexts(),
                    "Step 5 question: ${allTexts().filter { "to the binary" in it }}"
                )
                val taken = confirmTorqueWrite(xdfSrc) { r1.readBytes() }
                val afterIop = r1.readBytes()
                val wantIop = beforeIop.copyOf().also {
                    variant.iop.x.put(it, literals404.xAfter)
                    variant.iop.y.put(it, literals404.yAfter)
                    variant.iop.z.put(it, literals404.zAfter)
                }
                assertImage("Step 5 torque target write", taken.into(withRegions(wantIop, afterIop, variant.irl.y, variant.irl.z)), afterIop)
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    iop != null && abs(iop.yAxis[15] - 9000.0) < 0.5 && abs(iop.xAxis[13] - 505.17) < 0.1
                }
                assertEquals(listOf("5200", "5200"), analyzedPressures(), "Step 5 analyzed pressures")

                // ── STEP 6: KFLMIRL (exact inverse of Step 5 KFLMIOP) went with it ─
                assertKfmirlFollows("KFLMIRL")
                val afterIrl = afterIop
                assertEquals(36000, variant.irl.y.raw(afterIrl, 15), "Step 6 KFLMIRL rpm[15] synced to 9000 RPM")
                TunerSession404e.inverseViolation(variant, afterIrl)?.let { fail("Step 6 KFLMIRL inverse violation: $it") }
                kflmirlWrittenBytes = afterIrl.copyOfRange(variant.irl.z.at, variant.irl.z.bytes.last + 1)

                // ── STEP 9: LDRPID (refusal before edit -> fix -> KFLDRL + KFLDIMX) ──
                openStep(CalibrationStepId.BOOST_CONTROL)
                // The boost literals below are the logged rows' means, so they are read as recorded, not at 20 °C.
                with(LdrpidW4Interactions) { readBoostAsLogged() }
                if (daza) {
                    // derive_ldrpid_w4.py and derive_ldrpid_pid.py, each WOT file separately.
                    // At 5000 rpm / 95% duty the first log has two positive boost samples,
                    // the second has four. The diagnostic row includes all WOT duty cells.
                    for ((file, boost) in listOf(
                        wotLog1 to "24.92",
                        wotLog2 to "14.71",
                    )) {
                        keepOnly(file.name)
                        waitUntil(timeoutMillis = WAIT_MS) {
                            exists("ldrpid-nonlinear-cell-11-9") && cells("ldrpid-nonlinear", 16, 10)[11][9] == boost
                        }
                    }
                }
                keepOnly(wotLog1.name, wotLog2.name)
                waitUntil(timeoutMillis = WAIT_MS) { exists("ldrpid-nonlinear-cell-10-4") && cells("ldrpid-nonlinear", 16, 10)[10][4] == "23.81" }
                // Before editing non-rising rows, LDRPID must refuse to write and leave BIN byte-identical.
                val beforeLdrRefusal = r1.readBytes()
                assertEquals(LdrpidW4.NOTHING_TO_WRITE, refusedWrite("KFLDRL"), "Step 9 refusal before edit")
                assertContentEquals(beforeLdrRefusal, r1.readBytes())

                editCell("ldrpid-nonlinear-cell-10-4", "7.25")
                editCell("ldrpid-nonlinear-cell-10-5", "8.7")
                openView("KFLDRL")
                val beforeDrl = r1.readBytes()
                assertEquals("Written", writeLdrpidMap("KFLDRL"), "Step 9 KFLDRL status")
                val afterDrl = r1.readBytes()
                assertChangedOnly("Step 9 KFLDRL", beforeDrl, afterDrl, KFLDRL_Z until KFLDRL_Z + KFLDRL_BYTES)
                assertTrue(ReplayOracles.changedOffsets(beforeDrl, afterDrl).isNotEmpty(), "Step 9 KFLDRL wrote data")
                kfldrlWrittenBytes = afterDrl.copyOfRange(KFLDRL_Z, KFLDRL_Z + KFLDRL_BYTES)
                // Re-parse after KFLDRL write clears the calculated tables: reload and re-apply the boost edits before KFLDIMX.
                awaitCleared()
                reloadTool()
                openView("Measured")
                waitUntil(timeoutMillis = WAIT_MS) { exists("ldrpid-nonlinear-cell-10-4") && cells("ldrpid-nonlinear", 16, 10)[10][4] == "23.81" }
                editCell("ldrpid-nonlinear-cell-10-4", "7.25")
                editCell("ldrpid-nonlinear-cell-10-5", "8.7")

                val expectedNewImxX = LDRPID_NEW_IMX_X.getValue(pairLabel)
                val expectedChainedOptCells = CHAINED_OPT_IMX_CELLS.getValue(pairLabel)
                openView("KFLDIMX")
                val beforeImx = r1.readBytes()
                assertEquals("Written", writeLdrpidMap("KFLDIMX"), "Step 9 KFLDIMX status")
                val afterImx = r1.readBytes()
                assertEquals(expectedNewImxX, List(8) { u16(afterImx, KFLDIMX_X + 2 * it) }, "Step 9 KFLDIMX new load axis")
                assertChangedOnly(
                    "Step 9 KFLDIMX", beforeImx, afterImx,
                    KFLDIMX_Z until KFLDIMX_Z + KFLDIMX_BYTES,
                    KFLDIMX_X until KFLDIMX_X + KFLDIMX_X_BYTES
                )
                val expectedImxLowHpa = expectedNewImxX.first() * 0.0390625
                val expectedImxHighHpa = expectedNewImxX.last() * 0.0390625
                awaitMapParsed {
                    val imx = projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX)?.second
                    imx != null && abs(imx.xAxis[0] - expectedImxLowHpa) < 0.5 && abs(imx.xAxis[7] - expectedImxHighHpa) < 0.5
                }

                // ── STEP 10: Optimizer chained ON TOP OF evolved R1 BIN ───
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                keepOnly(wotLog1.name, wotLog2.name)
                // Step 10 writes the KFLDIMX the logged steady duty asks for.
                OptimizerW9Interactions.run { awaitSteadyDutyAnalysis(584) }
                // MED17 has 2 checked links (TORQUE, BOOST) and 2 ECU-adapted dashed steps (no PLSOL/VE cards)
                assertTrue(!exists("sc-link-PLSOL"), "MED17 has no PLSOL link card")
                assertTrue(!exists("sc-link-VE"), "MED17 has no VE link card")
                assertTrue(exists("sc-adapted-1") && exists("sc-adapted-3"), "MED17 dashed adapted steps")
                selectLink("BOOST")
                OptimizerW9Interactions.run { assertBoostStepWritesKfldimxAlone() }

                val offered = offeredExports()
                assertTrue("kfldimx" in offered, "Step 10 Optimizer must offer KFLDIMX, got $offered")
                for (key in offered) {
                    if (key != "kfldimx") uncheckExport(key)
                }
                val beforeOpt = r1.readBytes()
                assertEquals(OptimizerW9.written(1), exportSelected(1), "Step 10 Optimizer KFLDIMX export")
                val afterOpt = r1.readBytes()
                assertChangedOnly("Step 10 Optimizer KFLDIMX", beforeOpt, afterOpt, KFLDIMX_Z until KFLDIMX_Z + KFLDIMX_BYTES)
                for ((rc, expectedWord) in expectedChainedOptCells) {
                    val (r, c) = rc
                    val actualWord = u16(afterOpt, KFLDIMX_Z + (r * 8 + c) * 2)
                    assertEquals(expectedWord, actualWord, "Step 10 chained Optimizer KFLDIMX($r,$c) on LDRPID x-axis")
                }
                kfldimxAfterOptBytes = afterOpt.copyOfRange(KFLDIMX_Z, KFLDIMX_Z + KFLDIMX_BYTES)

                // ── STEP 11: Finish R1 & Global 10-step integrity audit ───
                click("draft-finish")
                waitForTag("draft-finish-name")
                typeInto("draft-finish-name", finishName)
                click("draft-finish-confirm")
                waitForTag("draft-bar")

                val finishedR1 = store.revisionBin(carId, 1)
                assertTrue(finishedR1.isFile, "$pairLabel: Finished R1.bin must exist")
                assertEquals(
                    WriteTarget.ToNewDraft(carId, 2, 1), projectFixture!!.drafts.resolveWriteTarget(),
                    "$pairLabel: The first write from finished Rev. 1 opens draft Rev. 2"
                )
                assertNotWritable(r0)
                assertFinishedRevisionLocked(finishedR1, 1)
                finalR1Bytes = finishedR1.readBytes()
                assertContentEquals(afterOpt, finalR1Bytes, "$pairLabel: Finished R1 must match final draft")
                assertContentEquals(stockBytes, r0.readBytes(), "$pairLabel: R0 must stay 100% untouched")

                assertAll10Med17StepsIntact(
                    pairLabel, variant, literals404, finalR1Bytes,
                    rkwSnapshotAfterStep3, kflmirlWrittenBytes, kfldrlWrittenBytes, kfldimxAfterOptBytes
                )
            }
        }

        // ── STEP 12: Full app restart from disk ───────────────────────────
        val restarted = restart(storeRoot)
        assertFinishedRevisionLocked(restarted.revisionBin(carId, 1), 1)
        assertContentEquals(finalR1Bytes, restarted.revisionBin(carId, 1).readBytes(), "$pairLabel: R1 survives restart")
        assertContentEquals(stockBytes, restarted.revisionBin(carId, 0).readBytes(), "$pairLabel: R0 untouched after restart")
        assertAll10Med17StepsIntact(
            pairLabel, variant, literals404, restarted.revisionBin(carId, 1).readBytes(),
            rkwSnapshotAfterStep3, kflmirlWrittenBytes, kfldrlWrittenBytes, kfldimxAfterOptBytes
        )

        app(FakeFileChooser(), window = E2E_WINDOW) {
            awaitMapParsed { list -> list.any { it.first.zAxis.address == InjectionW7.KRKTE_PFI } }
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) { writeBandBefore("med17-direct-write-band").firstOrNull() == "0.021458" }
            val writeGdi = onNode(hasText("Write KRKATE × 20 to Rev. 2") and hasClickAction())
            typeInjectorField("med17-injector-flow", "1700")
            writeGdi.assertIsEnabled()
            typeInjectorField("med17-injector-flow", "1615.5")
            showInjectorsView("port")
            waitUntil(timeoutMillis = WAIT_MS) { writeBandBefore("med17-port-write-band").firstOrNull() == "0.039396" }
            val writePfi = onNode(hasText("Write KRKATE_PFI × 20 to Rev. 2") and hasClickAction())
            typeInjectorField("med17-injector-flow", "900")
            writePfi.assertIsEnabled()
            typeInjectorField("med17-injector-flow", "880")
            assertTrue("E0 IN REV. 1" in writeBandTexts("med17-port-write-band"), "the values shown are Rev. 1's, without a draft too")
            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            assertEquals(listOf("5200", "5200"), analyzedPressures(), "$pairLabel: KFLMIOP analyzed pressures survive restart")
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            assertEquals("505.17", axisTexts("kfzw-input-x", 16)[15], "$pairLabel: KFZW load[15] survives restart")
            assertEquals("9000.00", axisTexts("kfzw-output-y", 20)[19], "$pairLabel: KFZW rpm[19] survives restart")
        }
        if (daza) PackagedReplay.checkpoint("DAZA", storeRoot, stockBytes, finalR1Bytes)
    }

    private fun assertAll10Med17StepsIntact(
        label: String,
        variant: TunerSession404e.Variant,
        literals: TunerSession404e.Literals,
        r1: ByteArray,
        rkwSnapshot: Map<Int, ByteArray>,
        expectedIrlZ: ByteArray,
        expectedDrlZ: ByteArray,
        expectedImxZ: ByteArray,
    ) {
        assertEquals(PFI_880_BYTES, InjectionW7.bytes(r1, Med17Injectors.PORT.gasoline(0), 2), "$label global: Step 1+2a KRKATE_PFI switch 0 intact")
        assertEquals(GDI_1615_BYTES, InjectionW7.bytes(r1, Med17Injectors.DIRECT.gasoline(0), 2), "$label global: Step 2b KRKATE switch 0 intact")
        for ((z, bytes) in rkwSnapshot) {
            assertContentEquals(bytes, r1.copyOfRange(z, z + 512), "$label global: Step 3 rk_w @ 0x${z.toString(16)} intact")
        }
        assertContentEquals(literals.xAfter, variant.iop.x.raws(r1), "$label global: Step 5 KFLMIOP x intact")
        assertContentEquals(literals.yAfter, variant.iop.y.raws(r1), "$label global: Step 5 KFLMIOP y intact")
        assertContentEquals(literals.zAfter, variant.iop.z.raws(r1), "$label global: Step 5 KFLMIOP z intact")
        assertContentEquals(expectedIrlZ, r1.copyOfRange(variant.irl.z.at, variant.irl.z.bytes.last + 1), "$label global: Step 6 KFLMIRL intact")
        TunerSession404e.inverseViolation(variant, r1)?.let { fail("$label global: KFLMIOP/KFLMIRL inverse broken: $it") }
        // The torque target of step 5 comes after the timing edits of steps 7 and 8, and moves both timing load axes to
        // KFLMIOP's ceiling: rl(5200 mbar) = 505.18 %, 21554 at 0.023438 % a count.
        assertEquals(TARGET_TOP_WORD, InjectionW7.bytes(r1, InjectionW7.LOAD_AXIS + 22, 2), "$label global: KFZWOP SRLOPUW[11] at the new ceiling")
        assertEquals(21554, variant.zw.x.raw(r1, 15), "$label global: KFZW load[15] at the new ceiling")
        assertEquals(36000, variant.zw.y.raw(r1, 19), "$label global: Step 8 KFZW rpm[19] (9000) intact")
        assertContentEquals(expectedDrlZ, r1.copyOfRange(KFLDRL_Z, KFLDRL_Z + KFLDRL_BYTES), "$label global: Step 9 KFLDRL intact")
        assertEquals(LDRPID_NEW_IMX_X.getValue(label), List(8) { u16(r1, KFLDIMX_X + 2 * it) }, "$label global: Step 9 KFLDIMX x-axis intact")
        assertContentEquals(expectedImxZ, r1.copyOfRange(KFLDIMX_Z, KFLDIMX_Z + KFLDIMX_BYTES), "$label global: Step 10 Optimizer KFLDIMX intact")
    }

    // ── Test 3: Cross-variant MED17 E2E across 404A, 404G, 404H, 404J, 404L ──

    @Test
    fun `cross-variant MED17 calibration writes KFLMIOP, KFLMIRL, and KFZW through Finish and restart on 404A, 404G, 404H, 404J, and 404L`() {
        val variants = listOf("404A stock", "404G stock", "404H stock", "404J stock", "404L stock")
        val failures = mutableListOf<String>()
        for (label in variants) {
            try {
                runVariantChain(label)
            } catch (e: Throwable) {
                failures += "$label: ${e.message ?: e}"
            }
        }
        if (failures.isNotEmpty()) {
            fail("${failures.size} of ${variants.size} MED17 variants failed:\n${failures.joinToString("\n")}")
        }
    }

    private fun runVariantChain(pairLabel: String) {
        val pair = BinSweepPairs.all.single { it.platform == "MED17" && it.label == pairLabel }
        val variant = TunerSession404e.variantOf(pair)
        val expected = TunerSession404e.expectedOf(pair)

        val carDir = tempDir("mxt-med17-$pairLabel".replace(' ', '-'))
        val stockBin = PrivateTestData.file(pair.binPath).copyTo(File(carDir, File(pair.binPath).name))
        PrivateTestData.file(pair.xdfPath).copyTo(File(carDir, File(pair.xdfPath).name))
        val stockBytes = stockBin.readBytes()
        assertEquals(expected.iopBefore, sha256(TunerSession404e.iopBytes(variant, stockBytes)), "$pairLabel KFLMIOP premise")

        val storeRoot = tempDir("mxt-med17-store-${pairLabel.substringBefore(' ')}")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()
        lateinit var carId: String
        lateinit var finishedBytes: ByteArray

        app(chooser, window = E2E_WINDOW) {
            addCustomer("Variant Customer $pairLabel")
            // On 404H & 404L the dedicated DNWA profile uniquely wins auto-detection (no tie-breaker needed);
            // on 404A/G/J the generic & DAZA profiles tie, so pick option 0.
            val car = createCar(
                chooser,
                stockBin,
                "RS3 $pairLabel",
                chooseProfileOption = if (variant.profileLeavesKfzw) null else 0
            )
            carId = car.id
            openSection("Setup")
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null
            }

            // On 404H & 404L, verify the auto-detected DNWA profile already resolved GDI+-PFI MAIN KFZW,
            // then switch to variant.zwTitle (STD_VALVE_LIFT) to verify TunerSession404e's hand-derived byte oracle.
            if (variant.profileLeavesKfzw) {
                awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null }
                assertEquals(
                    "Ignition GDI+-PFI ex cam control/std valve lift (MAIN) Gasoline 0",
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.first?.tableName,
                    "$pairLabel must auto-resolve DNWA GDI+-PFI MAIN KFZW"
                )
                onNodeWithTag("config-map-select-KFZW").performScrollTo().performClick()
                waitForIdle()
                onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(variant.zwTitle)
                waitForIdle()
                onAllNodes(hasTestTag("map-picker-item-${variant.zwTitle}"))[0].performClick()
                onNodeWithTag("map-picker-set").performClick()
                waitForIdle()
            }

            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, carId, 1)

            // KFZW's own edit goes first, on its stock load axis, which the torque target below moves with KFLMIOP's.
            // 1. KFZW 475% / 9000 RPM
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            val beforeZw = r1.readBytes()
            editCell("kfzw-input-x_cell_0_15", "475")
            editCell("kfzw-output-y_cell_0_19", "9000")
            clickPageWrite()
            TunerSession404e.assertKfzwSharers(variant, PrivateTestData.file(pair.xdfPath), beforeZw, listedSharers())
            confirm("Write anyway")
            assertTrue(pageStatus().contains("Written successfully"))
            val afterZw = r1.readBytes()
            assertImage("$pairLabel KFZW write", TunerSession404e.kfzwWritten(variant, expected, beforeZw, PrivateTestData.file(pair.xdfPath)), afterZw)

            // 2. KFLMIOP 5200/5200 + RPM 9000
            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            val beforeIop = r1.readBytes()
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()
            editCell("kfmiop-output-y_cell_0_15", "9000")
            clickPageWrite()
            assertTrue(
                "Are you sure you want to write KFLMIOP, KFLMIRL, KFZWOP and KFZW to the binary?" in allTexts(),
                "$pairLabel question: ${allTexts().filter { "to the binary" in it }}"
            )
            val taken = confirmTorqueWrite(PrivateTestData.file(pair.xdfPath)) { r1.readBytes() }
            val afterIop = r1.readBytes()
            assertEquals(expected.iopAfter, sha256(TunerSession404e.iopBytes(variant, afterIop)), "$pairLabel KFLMIOP SHA-256")
            assertImage("$pairLabel torque target write", taken.into(withRegions(beforeIop, afterIop, variant.iop.x, variant.iop.y, variant.iop.z, variant.irl.y, variant.irl.z)), afterIop)

            // 3. KFLMIRL went with it
            assertKfmirlFollows("KFLMIRL")
            assertEquals(36000, variant.irl.y.raw(afterIop, 15), "$pairLabel KFLMIRL rpm[15] synced to 9000 RPM")
            TunerSession404e.inverseViolation(variant, afterIop)?.let { fail("$pairLabel KFLMIRL inverse: $it") }

            // 4. Finish R1
            click("draft-finish")
            waitForTag("draft-finish-name")
            typeInto("draft-finish-name", "$pairLabel E2E")
            click("draft-finish-confirm")
            waitForTag("draft-bar")
            finishedBytes = store.revisionBin(carId, 1).readBytes()
            assertContentEquals(afterIop, finishedBytes)
            assertContentEquals(stockBytes, store.revisionBin(carId, 0).readBytes(), "$pairLabel R0 untouched")
        }

        val restarted = restart(storeRoot)
        assertContentEquals(finishedBytes, restarted.revisionBin(carId, 1).readBytes(), "$pairLabel survives restart")
    }
}
