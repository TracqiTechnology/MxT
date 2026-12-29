package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.parser.xdf.TableDefinition
import data.project.ProjectStore
import data.project.draft.WriteTarget
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.assertGrid
import replay.AxisRescalerKfzwSession.axis
import replay.AxisRescalerKfzwSession.axisTexts
import replay.AxisRescalerKfzwSession.grid
import replay.AxisRescalerKfzwSession.tagText
import replay.ClosedOpenLoopW8.openMlhfmTab
import replay.ComposeInteractions.clickWriteAndConfirm
import replay.ComposeInteractions.editCell
import replay.LdrpidW4Interactions.awaitCleared
import replay.LdrpidW4Interactions.cells
import replay.LdrpidW4Interactions.write as writeLdrpidMap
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
import replay.TunerSession404e.assertClose
import replay.TunerSession404e.assertImage
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.headers
import replay.TunerSession404e.listedSharers
import replay.TunerSession404e.sha256
import replay.TunerSession404e.textUnder
import replay.TunerSession404e.withRegions
import java.io.File
import kotlin.math.abs
import replay.FuelingBandTestHelpers.bandBefore
import replay.FuelingBandTestHelpers.bandHasText
import replay.FuelingBandTestHelpers.clickFuelingBandWrite
import replay.FuelingBandTestHelpers.krkteResultString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import support.OpenLoopPair
import support.firstWriteCopy

/**
 * Full chained end-to-end ME7 workflow through the real app shell ([ui.navigation.MxTApp]),
 * [ProjectStore], [domain.port.DraftRepository], and [data.logs.RevisionLogStore].
 *
 * Unlike single-screen replay suites that start each screen against a fresh stock BIN, this test
 * creates a single customer + ME7 551M car, imports real ME7Logger & Zeitronix logs into `R0`,
 * branches draft `R1`, executes and writes ALL 12 Calibration & Optimizer steps sequentially into
 * the SAME evolving `R1.bin`, finishes `R1`, restarts the app from disk, and verifies:
 *
 *  1. Every calculated correction matches the Bosch ME7 Funktionsrahmen & independent offline
 *     derivations (`src/test/resources/e2e/derive_me7_full_e2e.py`, `Me7SessionW5`, `ThrottleW10`,
 *     `LdrpidW4Literals`) — zero MxT code used to derive expected values.
 *  2. Every write modifies ONLY its exact target regions in `R1.bin` (zero cross-map clobbering
 *     across all 12 sequential writes, and `R0.bin` stays byte-identical to stock).
 *  3. Chained dependencies genuinely flow forward:
 *     - Open Loop MLHFM replaces the draft's curve with its correction of the parent's;
 *     - KFMIRL inverts KFMIOP's rescaled torque table;
 *     - KFZWOP & KFZWOP2 & KFMDS are resampled by KFMIOP's axis write;
 *     - Optimizer computes KFLDIMX corrections on top of LDRPID's newly written KFLDIMX x-axis;
 *     - Finishing `R1` freezes `R1.bin` read-only and all 12 steps' bytes survive app restart.
 *
 * Uses ONLY public fixtures committed under `example/me7/`.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class Me7FullWorkflowReplayTest : ProjectReplayTest() {

    private companion object {
        val E2E_WINDOW = Size(1800f, 2200f)

        // Stock 8D0907551M-0002.bin & independent derivations from src/test/resources/e2e/derive_me7_full_e2e.py
        const val STOCK_SHA256 = "630841ee0f26224d5e7e25e786e5071ba9cd88f063b1c16d74ed50a95fb26c13"

        // Step 1: KRKTE (ME7 FR me7-raw.txt l.222693-222704: KRKTE = 50.2624 * Vhzyl / Qstat)
        // 0x1C2BC, u16 LE, 0.000111 * X. Stock raw 880 (0.097680 ms/%).
        // 550 cc/min @ 0.70 g/cc, 2.7L 6-cyl (Vhzyl=0.45 dm^3), 14.7 AFR:
        // FR = 0.061686 ms/%, app = 0.061680 -> trunc(0.061680 / 0.000111) = 555 = 0x022B (0.061605 ms/%)
        const val KRKTE_ADDR = 0x1C2BC
        const val KRKTE_STOCK_RAW = 880
        const val KRKTE_550_RAW = 555
        const val KRKTE_550_FR = 0.061686

        // Steps 2 & 3: MLHFM @ 0x14254 (512 x u16 LE, 0.1 * X kg/h)
        const val MLHFM_ADDR = 0x14254
        const val MLHFM_BYTES = 1024
        const val CL_MLHFM_SHA256 = "b3c8bcf4e012c1d5786dc722ff0ed8ef6bb0c882afa55a53e3b02e5f6327ce0b"
        val CL_SPOTS = mapOf(100 to 358, 110 to 421, 120 to 491)
        val OL_SPOTS = mapOf(100 to 358, 250 to 2009, 300 to 3147, 350 to 4604, 400 to 6485, 450 to 8793)

        // Step 4: PLSOL FR curve
        // (a) auto-filled from R0's me7logger.csv (172 WOT rows: mean pus_w=839.9 hPa, solved kfurl=0.1010, tans=20.0):
        //     load 50/100/150 -> 611.525 / 1165.925 / 1720.325 hPa
        // (b) sea-level MBox defaults (1013 / 20 / 0.1037):
        //     load 50/100/150 -> 608.863 / 1148.828 / 1688.794 hPa
        val PLSOL_LOGGED_HPA = listOf(611.525, 1165.925, 1720.325)
        val PLSOL_EXPECTED_HPA = listOf(608.863, 1148.828, 1688.794)

        // Step 11: LDRPID addresses on 551M
        const val KFLDRL_Z = 0x1D7AE
        const val KFLDRL_BYTES = 16 * 10 * 2
        const val KFLDIMX_Z = 0x1D65C
        const val KFLDIMX_BYTES = 16 * 8 * 2
        const val KFLDIMX_X = 0x12B26
        const val KFLDIMX_X_BYTES = 8 * 2
        val LDRPID_NEW_IMX_X = listOf(6400, 9142, 11885, 14628, 17371, 20114, 22857, 25600)

        // Step 12: Optimizer KFLDIMX cells computed ON TOP OF LDRPID's new KFLDIMX x-axis (8% overhead)
        // Independently derived by src/test/resources/e2e/derive_me7_full_e2e.py
        val CHAINED_OPT_IMX_CELLS = mapOf(
            (7 to 0) to 3796,
            (7 to 1) to 4556,
            (8 to 0) to 0,
            (8 to 1) to 2193,
            (9 to 5) to 20000,
            (13 to 7) to 18056,
            (14 to 7) to 17971,
            (15 to 7) to 18562,
        )
    }

    private fun u16(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun assertChangedOnly(what: String, before: ByteArray, after: ByteArray, vararg allowed: IntRange) {
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { at -> allowed.none { at in it } }
        assertTrue(
            outside.isEmpty(),
            "$what changed ${outside.size} bytes outside allowed regions, first at " +
                outside.take(6).joinToString { "0x${it.toString(16)}" }
        )
    }

    /** Assign the plain DAMOS #192 stock KFURL and KFPRG (out of the two copies in the 2019 XDF). */
    private fun assignStockKfurlAndKfprg() {
        fun factor(def: TableDefinition): Double =
            Regex("^[0-9.eE+-]+").find(def.zAxis.equation.trim())?.value?.toDouble()
                ?: fail("no factor in ${def.zAxis.equation}")
        val maps = projectFixture!!.tables.map { it.first }
        val urls = maps.filter { it.tableName.startsWith("KFURL") }
        val prgs = maps.filter { it.tableName.startsWith("KFPRG") }
        projectFixture!!.selectMap(CalibrationMapSlot.KFURL, urls.maxByOrNull(::factor) ?: fail("no KFURL in definition"))
        projectFixture!!.selectMap(CalibrationMapSlot.KFPRG, prgs.minByOrNull(::factor) ?: fail("no KFPRG in definition"))
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<TableDefinition, domain.math.map.Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    private fun SkikoComposeUiTest.waitForText(tag: String, expected: String) {
        waitUntil(timeoutMillis = WAIT_MS) { exists(tag) && text(tag) == expected }
        assertEquals(expected, text(tag), "text of $tag")
    }

    // ── Test 1: Complete 12-step ME7 Calibration + Optimizer E2E ──────────

    @Test
    fun `complete 12-step ME7 calibration and optimizer workflow writes every correction cleanly into R1 and survives finish and restart`() {
        // Prepare isolated temp copies of public ME7 fixtures (never touch committed files).
        val carDir = tempDir("mxt-me7-e2e-car")
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val stockBytes = stockBin.readBytes()
        assertEquals(STOCK_SHA256, sha256(stockBytes), "stock 551M BIN premise")
        assertEquals(KRKTE_STOCK_RAW, u16(stockBytes, KRKTE_ADDR), "stock KRKTE premise")
        Me7SessionW5.assertStockBytes("551M 0002", stockBytes, sixteenBit = false)
        assertEquals(emptyList(), ThrottleW10.premise(stockBytes), "stock throttle premise")

        val logsDir = tempDir("mxt-me7-e2e-logs")
        val clLog = File(PROJECT_ROOT, "example/me7/logs/me7/me7logger.csv").copyTo(File(logsDir, "me7logger.csv"))
        val olLog = OpenLoopPair.ME7_LOG.copyTo(File(logsDir, OpenLoopPair.ME7_LOG.name))
        val afrLog = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv").copyTo(File(logsDir, "zeitronix.csv"))
        val vpLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20190623_172212.csv")
            .copyTo(File(logsDir, "log_typical_20190623_172212.csv"))
        val wotLog1 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
            .copyTo(File(logsDir, "log_typical_20180722_131032.csv"))
        val wotLog2 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200922_105012.csv")
            .copyTo(File(logsDir, "log_typical_20200922_105012.csv"))

        val storeRoot = tempDir("mxt-me7-e2e-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        lateinit var carId: String
        lateinit var finalR1Bytes: ByteArray
        lateinit var kfmirlWrittenBytes: ByteArray
        lateinit var kfldrlWrittenBytes: ByteArray
        lateinit var openLoopMlhfm: ByteArray
        lateinit var kfldimxAfterOptBytes: ByteArray

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = E2E_WINDOW) {
                addCustomer("Kaleb S4")
                val car = createCar(chooser, stockBin, "2000 Audi S4 551M")
                carId = car.id
                val r0 = store.revisionBin(carId, 0)
                assertNotWritable(r0)
                assertContentEquals(stockBytes, r0.readBytes(), "R0 must match stock BIN")

                // Visit Setup so the car's MBox profile applies, then assign stock DAMOS #192 KFURL & KFPRG.
                openSection("Setup")
                awaitMapParsed {
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFVPDKSD) != null
                }
                assignStockKfurlAndKfprg()

                openStep(CalibrationStepId.INJECTORS)
                waitForTag("draft-bar")
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsEnabled()
                val r1 = draftBin(store, carId, 1)

                // ── STEP 1: Fueling (KRKTE) ───────────────────────────────
                waitUntil(timeoutMillis = WAIT_MS) { bandBefore("krkte-write-band") == "0.09768" }
                assertEquals("0.45", text("krkte-cylinder-displacement"), "2.7L / 6 cyl = 0.45 dm^3")
                InjectionW7.run { fieldHolding("349.0") }.performScrollTo().performTextReplacement("550")
                waitForIdle()
                val shownKrkte = krkteResultString()
                assertEquals("0.0617", shownKrkte, "KRKTE 550 cc/min on screen")
                assertTrue(
                    abs(shownKrkte.toDouble() - KRKTE_550_FR) <= KRKTE_550_FR * 0.0005,
                    "KRKTE $shownKrkte must match ME7 FR $KRKTE_550_FR"
                )
                onNodeWithText("Write KRKTE to Rev. 1").performClick()
                waitForIdle()
                onNodeWithText("Are you sure you want to write KRKTE to the binary?").assertExists()
                val beforeKrkte = firstWriteCopy(store.carDir(carId)).readBytes()
                assertContentEquals(stockBytes, beforeKrkte, "R1 starts as a copy of R0")
                onNodeWithText("Yes").performClick()
                waitForIdle()
                waitForTag("draft-banner")
                assertTrue(r1.isFile && r1.canWrite(), "R1 draft BIN must be writable")
                assertTrue(text("draft-banner-summary").startsWith("Rev. 1 DRAFT from Rev. 0"))
                assertTrue(bandHasText("krkte-write-band", "Written successfully"), "Step 1 KRKTE status")
                val afterKrkte = r1.readBytes()
                assertEquals(KRKTE_550_RAW, u16(afterKrkte, KRKTE_ADDR), "Step 1 KRKTE word 555 (0x022B)")
                assertChangedOnly("Step 1 KRKTE", beforeKrkte, afterKrkte, KRKTE_ADDR..KRKTE_ADDR + 1)
                waitUntil(timeoutMillis = WAIT_MS) { bandBefore("krkte-write-band") == "0.061605" }

                // ── STEP 2: WDKUGDN (ME7 FR DAMOS #192 calculation on stock BIN before non-cam logs enter R0) ──
                openStep(CalibrationStepId.ALPHA_N)
                waitForTag("wdkugdn-calculated-cell-0-0")
                val wdkShown = grid("wdkugdn-calculated", 1, 12)[0]
                ThrottleW10.WDK_COLUMNS.forEachIndexed { i, col ->
                    assertEquals(ThrottleW10.WDK_FR.percent[i], wdkShown[col].toDouble(), 0.0051, "Step 2 WDKUGDN[$col]")
                }
                val beforeWdk = r1.readBytes()
                clickWriteAndConfirm("Write WDKUGDN to Rev. 1", "Are you sure you want to write WDKUGDN to the binary?")
                assertEquals("Written successfully", tagText("wdkugdn-write-status"), "Step 2 WDKUGDN status")
                val afterWdk = r1.readBytes()
                val storedWdk = ThrottleW10.words(afterWdk, ThrottleW10.WDKUGDN_Z, 12)
                assertEquals(ThrottleW10.WDK_FR.words.toList(), ThrottleW10.WDK_COLUMNS.map { storedWdk[it] }, "Step 2 WDKUGDN words")
                assertChangedOnly("Step 2 WDKUGDN", beforeWdk, afterWdk, ThrottleW10.WDKUGDN_Z until ThrottleW10.WDKUGDN_Z + 24)

                // ── STEP 3: Closed Loop (MLHFM on me7logger.csv) ──────────
                openStep(CalibrationStepId.MAF)
                importOnTool(chooser, listOf(clLog))
                waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel() == "1 log from Rev. 0" }
                openMlhfmTab("closed")
                val beforeCl = r1.readBytes()
                clickFuelingBandWrite("maf-write-band")
                val afterCl = r1.readBytes()
                assertEquals(
                    CL_MLHFM_SHA256,
                    sha256(afterCl.copyOfRange(MLHFM_ADDR, MLHFM_ADDR + MLHFM_BYTES)),
                    "Step 2 Closed Loop MLHFM SHA-256 vs independent FR derivation"
                )
                for ((binIdx, expectedWord) in CL_SPOTS) {
                    assertEquals(expectedWord, u16(afterCl, MLHFM_ADDR + 2 * binIdx), "CL MLHFM[$binIdx]")
                }
                // The same write carries KFKHFM (14 x 14 bytes at 0x10CA1) for the closed-loop trims, and lifts the KFMLDMX
                // cells (8 x 8 x 16 bit at 0x1BA86) the logged airflow comes close to
                val kfkhfm = 0x10CA1 until 0x10CA1 + 14 * 14
                val kfmldmx = 0x1BA86 until 0x1BA86 + 2 * 8 * 8
                assertChangedOnly("Step 2 CL MLHFM", beforeCl, afterCl, MLHFM_ADDR until MLHFM_ADDR + MLHFM_BYTES, kfkhfm, kfmldmx)
                // Premise of Step 3: closed loop left the high-voltage rows alone, so the open-loop words there are
                // the same on the stock curve as on the closed-loop one.
                val openRows = OL_SPOTS.filterKeys { it >= 250 }
                for (row in openRows.keys) {
                    assertEquals(u16(beforeCl, MLHFM_ADDR + 2 * row), u16(afterCl, MLHFM_ADDR + 2 * row), "stock MLHFM[$row]")
                }
                awaitMapParsed {
                    val mlhfm = projectFixture!!.findMap(CalibrationMapSlot.MLHFM)?.second
                    mlhfm != null && abs(mlhfm.zAxis[120][0] - 49.1) < 1e-6
                }

                // ── STEP 3: Open Loop, on the draft parent's (stock) curve ──
                // One MAF write calculates from the parent's curve. No engine turns this fast, so closed loop takes no
                // sample and open loop alone corrects.
                openStep(CalibrationStepId.MAF)
                click("cl-configure-filter")
                waitForTag("cl-filter-rpm")
                typeInto("cl-filter-rpm", "100000")
                click("cl-filter-apply")
                waitUntil(timeoutMillis = WAIT_MS) { !exists("cl-filter-rpm") }
                // Open Loop reads both of R0's ME7 logs and pairs the Zeitronix export with the one of its drive.
                waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel() == "1 log from Rev. 0" }
                importOnTool(chooser, listOf(olLog, afrLog), prefix = "tool-logs-afr")
                waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel() == "2 logs from Rev. 0" }
                waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel("tool-logs-afr") == "1 log from Rev. 0" }
                openMlhfmTab("open")
                val beforeOl = r1.readBytes()
                clickFuelingBandWrite("maf-write-band")
                waitUntil(timeoutMillis = WAIT_MS) { !r1.readBytes().contentEquals(beforeOl) }
                val afterOl = r1.readBytes()
                for ((binIdx, expectedWord) in openRows) {
                    assertEquals(expectedWord, u16(afterOl, MLHFM_ADDR + 2 * binIdx), "OL MLHFM[$binIdx]")
                }
                assertChangedOnly("Step 3 OL MLHFM", beforeOl, afterOl, MLHFM_ADDR until MLHFM_ADDR + MLHFM_BYTES, kfkhfm, kfmldmx)
                openLoopMlhfm = afterOl.copyOfRange(MLHFM_ADDR, MLHFM_ADDR + MLHFM_BYTES)
                awaitMapParsed {
                    val mlhfm = projectFixture!!.findMap(CalibrationMapSlot.MLHFM)?.second
                    mlhfm != null && abs(mlhfm.zAxis[450][0] - 879.3) < 1e-6
                }

                // ── STEP 4: PLSOL (ME7 Funktionsrahmen curve + me7logger.csv, read-only) ──
                openStep(CalibrationStepId.BOOST_REQUEST)
                onNodeWithTag("plsol-source-by-load").performClick()
                waitForIdle()
                // me7logger.csv is already in R0 from Step 2: PLSOL loads its 172 WOT rows, fills pu=839.9 & kfurl=0.1010.
                keepOnly(clLog.name)
                waitUntil(timeoutMillis = WAIT_MS) { InjectionW7.run { chartSeries() }.size == 3 }
                for (autoVal in listOf("839.9", "0.1010")) {
                    waitUntil(timeoutMillis = 15_000L) {
                        runCatching { InjectionW7.run { fieldHolding(autoVal) }.assertExists() }.isSuccess
                    }
                }
                for (psi in listOf(true, false)) {
                    onNodeWithTag(if (psi) "plsol-unit-psi" else "plsol-unit-mbar").performClick()
                    waitForIdle()
                    val unit = if (psi) 0.0145038 else 1.0
                    for ((seriesName, offset) in listOf("Requested Absolute" to 0.0, "Requested Relative (Boost)" to 839.9)) {
                        val pts = InjectionW7.run { chartSeries() }.single { it.name == seriesName }.points.toMap()
                        for ((load, hpa) in listOf(50.0, 100.0, 150.0).zip(PLSOL_LOGGED_HPA)) {
                            val shown = pts[load] ?: fail("PLSOL logged $seriesName missing load $load")
                            assertEquals((hpa - offset) * unit, shown, 0.15 * unit, "PLSOL logged $seriesName @ $load")
                        }
                    }
                }
                // Override back to MBox sea-level profile inputs (1013 / 20 / 0.1037) and verify exact FR curve.
                InjectionW7.run { fieldHolding("839.9") }.performTextReplacement("1013.0")
                InjectionW7.run { fieldHolding("0.1010") }.performTextReplacement("0.1037")
                waitForIdle()
                for (psi in listOf(true, false)) {
                    onNodeWithTag(if (psi) "plsol-unit-psi" else "plsol-unit-mbar").performClick()
                    waitForIdle()
                    val unit = if (psi) 0.0145038 else 1.0
                    for ((seriesName, offset) in listOf("Requested Absolute" to 0.0, "Requested Relative (Boost)" to 1013.0)) {
                        val pts = InjectionW7.run { chartSeries() }.single { it.name == seriesName }.points.toMap()
                        for ((load, hpa) in listOf(50.0, 100.0, 150.0).zip(PLSOL_EXPECTED_HPA)) {
                            val shown = pts[load] ?: fail("PLSOL $seriesName missing load $load")
                            assertEquals((hpa - offset) * unit, shown, 0.1 * unit, "PLSOL $seriesName @ $load")
                        }
                    }
                }
                onNodeWithTag("plsol-unit-psi").performClick()
                waitForIdle()
                assertContentEquals(afterOl, r1.readBytes(), "Step 4 PLSOL must write nothing")

                // ── STEP 5: KFMIOP (3000/2500 mbar + RPM 7000 + sharers) ──
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                val beforeIop = r1.readBytes()
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_15", "7000")
                clickPageWrite()
                assertEquals(listOf("KFMDS", "KFZWOP", "KFZWOP2"), listedSharers().sorted(), "KFMIOP shared-axis siblings")
                confirm("Write anyway")
                assertEquals("Written successfully", pageStatus(), "Step 5 KFMIOP status")
                val afterIop = r1.readBytes()
                assertImage(
                    "Step 5 KFMIOP, KFMIRL, resampled siblings and monitor maps",
                    Me7SessionW5.withMonitors(
                        Me7SessionW5.torqueWritten("Step 5", beforeIop, afterIop, damosOnlyMaps = true),
                        File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf"), beforeIop, afterIop
                    ),
                    afterIop
                )
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    iop != null && abs(iop.yAxis[15] - 7000.0) < 0.5 && abs(iop.xAxis[10] - 239.279) < 0.1
                }
                assertEquals(listOf("3000", "2500"), analyzedPressures(), "Step 5 analyzed pressures after write")

                // ── STEP 6: KFMIRL (exact inverse of Step 5's KFMIOP) went with it ─
                val afterIrl = afterIop
                kfmirlWrittenBytes = afterIrl.copyOfRange(Me7SessionW5.IRL.z.at, Me7SessionW5.IRL.z.bytes.last + 1)
                assertKfmirlFollows()
                awaitMapParsed {
                    val irl = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.second
                    irl != null && abs(irl.zAxis[15][11] - Me7SessionW5.IRL.rows(afterIrl)[15][11]) < 0.05
                }

                // ── STEP 7: KFZWOP (verify resampled by Step 5 KFMIOP) ────
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                assertEquals(Me7SessionW5.ZWOP.z.at, projectFixture!!.findMap(CalibrationMapSlot.KFZWOP)?.first?.zAxis?.address)
                assertGrid("Step 7 KFZWOP resampled grid", Me7SessionW5.ZWOP.table(afterIrl), grid("kfzwop-calculated", 16, 11))
                assertEquals(Me7SessionW5.ZWOP.x.decode(afterIrl).map(AxisRescalerKfzwSession::table), headers("kfzwop-calculated-x-", 11))
                assertEquals(Me7SessionW5.ZWOP.y.decode(afterIrl).map(AxisRescalerKfzwSession::table), headers("kfzwop-calculated-y-", 16))

                // ── STEP 8: KFZW (8-bit load ceiling refused; RPM 7000 OK) ─
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                val beforeZw = r1.readBytes()
                onNodeWithTag("kfzw-sync-x-apply").performClick()
                waitForIdle()
                onNodeWithTag("kfzw-sync-y-apply").performClick()
                waitForIdle()
                clickPageWrite()
                assertEquals(listOf("KFDZK", "KFSWKFZK", "KFZW2", "KFZWMS"), listedSharers().sorted(), "KFZW sharers")
                confirm("Write anyway")
                val refusedStatus = pageStatus()
                assertTrue(
                    "outside 8-bit unsigned range for 'x'" in refusedStatus && "191.25" in refusedStatus,
                    "Step 8 8-bit KFZW load overflow must be refused, got: $refusedStatus"
                )
                assertContentEquals(beforeZw, r1.readBytes(), "Refused 8-bit KFZW stretch must change zero bytes")

                // Re-enter KFZW, apply RPM 7000 only, and write cleanly.
                // A refused write keeps what was applied. Ticking Keep KFMIOP takes back the axes taken from it.
                onNodeWithTag("kfmiop-keep").performClick()
                waitForIdle()
                onNodeWithTag("kfmiop-keep").performClick()
                waitForIdle()
                onNodeWithTag("kfzw-sync-y-apply").performClick()
                waitForIdle()
                clickPageWrite()
                confirm("Write anyway")
                assertEquals("Written successfully", pageStatus(), "Step 8 KFZW RPM write status")
                val afterZw = r1.readBytes()
                assertImage("Step 8 KFZW RPM-only write", Me7SessionW5.kfzwRpmWritten(beforeZw), afterZw)
                awaitMapParsed {
                    val zw = projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.second
                    zw != null && abs(zw.yAxis[15] - 7000.0) < 0.5
                }

                // ── STEP 9: KFVPDKSD/E (WOT logs + shared KFVPDKSE) ───────
                openStep(CalibrationStepId.THROTTLE_HANDOFF)
                onNodeWithTag("kfvpdksd-pill-primary").performClick()
                waitForIdle()
                importOnTool(chooser, listOf(vpLog))
                keepOnly(clLog.name, vpLog.name)
                waitUntil(timeoutMillis = WAIT_MS) { exists("kfvpdksd-calculated-cell-11-11") }
                assertEquals(ThrottleW10.KFVPDK_X_SUGGESTED, headers("kfvpdksd-calculated-x-", 12), "Step 9 suggested ratio axis")
                val beforeVp = r1.readBytes()
                runCatching { onNodeWithText("Write KFVPDKSD to Rev. 1").performScrollTo() }
                onNodeWithText("Write KFVPDKSD to Rev. 1").performClick()
                waitForIdle()
                assertEquals("• KFVPDKSE", tagText("shared-axis-affected-list"), "Step 9 KFVPDKSE listed as sharer")
                onNode(hasText("Write anyway") and hasClickAction()).performClick()
                waitForIdle()
                assertEquals("Written successfully", tagText("kfvpdksd-write-status"), "Step 9 KFVPDKSD status")
                val afterVp = r1.readBytes()
                assertEquals(ThrottleW10.KFVPDK_X_NEW.toList(), ThrottleW10.words(afterVp, ThrottleW10.KFVPDK_X, 12).toList())
                val sdGrid = ThrottleW10.grid(afterVp, ThrottleW10.KFVPDKSD_Z)
                val seGrid = ThrottleW10.grid(afterVp, ThrottleW10.KFVPDKSE_Z)
                for (r in 0 until 12) {
                    assertEquals(ThrottleW10.KFVPDKSD_NEW[r].toList(), sdGrid[r].toList(), "Step 9 KFVPDKSD row $r")
                    assertEquals(ThrottleW10.KFVPDKSE_NEW[r].toList(), seGrid[r].toList(), "Step 9 KFVPDKSE row $r")
                }
                assertChangedOnly(
                    "Step 9 KFVPDKSD/E", beforeVp, afterVp,
                    ThrottleW10.KFVPDK_X until ThrottleW10.KFVPDK_X + 24,
                    ThrottleW10.KFVPDKSD_Z until ThrottleW10.KFVPDKSD_Z + 288,
                    ThrottleW10.KFVPDKSE_Z until ThrottleW10.KFVPDKSE_Z + 288
                )

                // ── STEP 11: LDRPID (KFLDRL + KFLDIMX with new x-axis) ────
                openStep(CalibrationStepId.BOOST_CONTROL)
                importOnTool(chooser, listOf(wotLog1, wotLog2))
                keepOnly(wotLog1.name, wotLog2.name)
                waitUntil(timeoutMillis = WAIT_MS) { exists("ldrpid-nonlinear-cell-12-8") && cells("ldrpid-nonlinear", 16, 10)[12][8] != "0" }
                editCell("ldrpid-nonlinear-cell-12-8", "31.62")

                // Write KFLDRL
                openView("KFLDRL")
                val beforeDrl = r1.readBytes()
                assertEquals("Written", writeLdrpidMap("KFLDRL"), "Step 11 KFLDRL status")
                val afterDrl = r1.readBytes()
                assertChangedOnly("Step 11 KFLDRL", beforeDrl, afterDrl, KFLDRL_Z until KFLDRL_Z + KFLDRL_BYTES)
                assertTrue(ReplayOracles.changedOffsets(beforeDrl, afterDrl).isNotEmpty(), "Step 11 KFLDRL changed bytes")
                kfldrlWrittenBytes = afterDrl.copyOfRange(KFLDRL_Z, KFLDRL_Z + KFLDRL_BYTES)
                // Re-parse after KFLDRL write clears the calculated tables: reload and re-apply the outlier edit before KFLDIMX.
                awaitCleared()
                reloadTool()
                openView("Measured")
                waitUntil(timeoutMillis = WAIT_MS) { exists("ldrpid-nonlinear-cell-12-8") && cells("ldrpid-nonlinear", 16, 10)[12][8] != "0" }
                editCell("ldrpid-nonlinear-cell-12-8", "31.62")

                // Write KFLDIMX (writes new x-axis [6400..25600] + z values)
                openView("KFLDIMX")
                val beforeImx = r1.readBytes()
                assertEquals("Written", writeLdrpidMap("KFLDIMX"), "Step 11 KFLDIMX status")
                val afterImx = r1.readBytes()
                assertEquals(
                    LDRPID_NEW_IMX_X,
                    List(8) { u16(afterImx, KFLDIMX_X + 2 * it) },
                    "Step 11 KFLDIMX new load axis words"
                )
                assertChangedOnly(
                    "Step 11 KFLDIMX", beforeImx, afterImx,
                    KFLDIMX_Z until KFLDIMX_Z + KFLDIMX_BYTES,
                    KFLDIMX_X until KFLDIMX_X + KFLDIMX_X_BYTES
                )
                awaitMapParsed {
                    val imx = projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX)?.second
                    imx != null && abs(imx.xAxis[0] - 6400 * 0.039063) < 0.5
                }

                // ── STEP 12: Optimizer chained ON TOP OF evolved R1 BIN ───
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                keepOnly(wotLog1.name, wotLog2.name)
                // Step 12 writes the KFLDIMX the logged steady duty asks for.
                OptimizerW9Interactions.run { awaitSteadyDutyAnalysis(1488) }
                selectLink("BOOST")
                OptimizerW9Interactions.run { assertBoostStepWritesKfldimxAlone() }

                // Uncheck any non-KFLDIMX offered exports so we preserve Steps 5–6's rescaled KFMIOP/KFMIRL
                // while verifying Optimizer's exact KFLDIMX calculation on LDRPID's newly written x-axis!
                val offered = offeredExports()
                assertTrue("kfldimx" in offered, "Step 12 Optimizer must offer KFLDIMX, got $offered")
                for (key in offered) {
                    if (key != "kfldimx") uncheckExport(key)
                }
                val beforeOpt = r1.readBytes()
                assertEquals(OptimizerW9.written(1), exportSelected(1), "Step 12 Optimizer KFLDIMX export")
                val afterOpt = r1.readBytes()
                assertChangedOnly("Step 12 Optimizer KFLDIMX", beforeOpt, afterOpt, KFLDIMX_Z until KFLDIMX_Z + KFLDIMX_BYTES)
                for ((rc, expectedWord) in CHAINED_OPT_IMX_CELLS) {
                    val (r, c) = rc
                    val actualWord = u16(afterOpt, KFLDIMX_Z + (r * 8 + c) * 2)
                    assertEquals(expectedWord, actualWord, "Step 12 chained Optimizer KFLDIMX($r,$c) on LDRPID x-axis")
                }
                kfldimxAfterOptBytes = afterOpt.copyOfRange(KFLDIMX_Z, KFLDIMX_Z + KFLDIMX_BYTES)

                // ── STEP 13: Finish R1 & freeze ───────────────────────────
                click("draft-finish")
                waitForTag("draft-finish-name")
                typeInto("draft-finish-name", "Full E2E ME7 Tune")
                click("draft-finish-confirm")
                waitForTag("draft-bar")

                val finishedR1 = store.revisionBin(carId, 1)
                assertTrue(finishedR1.isFile, "Finished R1.bin must exist")
                assertEquals(
                    WriteTarget.ToNewDraft(carId, 2, 1), projectFixture!!.drafts.resolveWriteTarget(),
                    "The first write from finished Rev. 1 opens draft Rev. 2"
                )
                assertNotWritable(r0)
                assertFinishedRevisionLocked(finishedR1, 1)
                finalR1Bytes = finishedR1.readBytes()
                assertContentEquals(afterOpt, finalR1Bytes, "Finished R1.bin must equal the draft after Step 12")
                assertContentEquals(stockBytes, r0.readBytes(), "R0.bin must remain 100% byte-identical to stock")

                // Global cross-step integrity: ALL 12 steps' bytes coexist simultaneously in finished R1.bin!
                assertAll12Me7StepsIntact(finalR1Bytes, openLoopMlhfm, kfmirlWrittenBytes, kfldrlWrittenBytes, kfldimxAfterOptBytes)
            }
        }

        // ── STEP 14: Full app restart from disk ───────────────────────────
        val restartedStore = restart(storeRoot)
        assertFinishedRevisionLocked(restartedStore.revisionBin(carId, 1), 1)
        assertContentEquals(finalR1Bytes, restartedStore.revisionBin(carId, 1).readBytes(), "R1 survives restart")
        assertContentEquals(stockBytes, restartedStore.revisionBin(carId, 0).readBytes(), "R0 untouched after restart")
        assertAll12Me7StepsIntact(
            restartedStore.revisionBin(carId, 1).readBytes(),
            openLoopMlhfm,
            kfmirlWrittenBytes,
            kfldrlWrittenBytes,
            kfldimxAfterOptBytes
        )

        app(FakeFileChooser(), window = E2E_WINDOW) {
            awaitMapParsed { list -> list.any { it.first.tableName == "KRKTE" } }
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) { bandBefore("krkte-write-band") == "0.061605" }
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            assertEquals(listOf("3000", "2500"), analyzedPressures(), "KFMIOP analyzed pressures survive restart")
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            assertGrid("KFZWOP after restart", Me7SessionW5.ZWOP.table(finalR1Bytes), grid("kfzwop-calculated", 16, 11))
            openStep(CalibrationStepId.THROTTLE_HANDOFF)
            onNodeWithTag("kfvpdksd-pill-primary").performClick()
            waitForIdle()
            assertEquals(
                ThrottleW10.KFVPDK_X_NEW.map { AxisRescalerKfzwSession.table(it * 0.000061) },
                headers("kfvpdksd-original-x-", 12),
                "KFVPDKSD ratio axis survives restart"
            )
            // After restart the write still targets the next draft.
            openStep(CalibrationStepId.INJECTORS)
            val write = onNode(hasText("Write KRKTE to Rev. 2") and hasClickAction())
            write.assertDoesNotExist()
            InjectionW7.run { fieldHolding("550.0") }.performScrollTo().performTextReplacement("600")
            write.assertIsEnabled()
        }
    }

    private fun assertAll12Me7StepsIntact(
        r1: ByteArray,
        expectedMlhfm: ByteArray,
        expectedKfmirlZ: ByteArray,
        expectedKfldrlZ: ByteArray,
        expectedKfldimxZ: ByteArray,
    ) {
        assertEquals(KRKTE_550_RAW, u16(r1, KRKTE_ADDR), "Global check: Step 1 KRKTE intact")
        assertContentEquals(expectedMlhfm, r1.copyOfRange(MLHFM_ADDR, MLHFM_ADDR + MLHFM_BYTES), "Global check: Step 2+3 MLHFM intact")
        assertEquals(28000, u16(r1, Me7SessionW5.IOP.y.at + 30), "Global check: Step 5 KFMIOP rpm[15]=7000 intact")
        assertEquals(10209, u16(r1, Me7SessionW5.IOP.x.at + 20), "Global check: Step 5 KFMIOP load[10]=239.3% intact")
        assertContentEquals(expectedKfmirlZ, r1.copyOfRange(Me7SessionW5.IRL.z.at, Me7SessionW5.IRL.z.bytes.last + 1), "Global check: Step 6 KFMIRL intact")
        Me7SessionW5.inverseViolation(r1)?.let { fail("Global check: KFMIOP/KFMIRL inverse broken: $it") }
        assertEquals(0xAF, r1[Me7SessionW5.ZW_Y_LAST].toInt() and 0xff, "Global check: Step 8 KFZW rpm[15]=7000 intact")
        assertEquals(ThrottleW10.KFVPDK_X_NEW.toList(), ThrottleW10.words(r1, ThrottleW10.KFVPDK_X, 12).toList(), "Global check: Step 9 KFVPDKSD/E x intact")
        assertEquals(ThrottleW10.WDK_FR.words.toList(), ThrottleW10.WDK_COLUMNS.map { ThrottleW10.words(r1, ThrottleW10.WDKUGDN_Z, 12)[it] }, "Global check: Step 10 WDKUGDN intact")
        assertContentEquals(expectedKfldrlZ, r1.copyOfRange(KFLDRL_Z, KFLDRL_Z + KFLDRL_BYTES), "Global check: Step 11 KFLDRL intact")
        assertEquals(LDRPID_NEW_IMX_X, List(8) { u16(r1, KFLDIMX_X + 2 * it) }, "Global check: Step 11 KFLDIMX x-axis intact")
        assertContentEquals(expectedKfldimxZ, r1.copyOfRange(KFLDIMX_Z, KFLDIMX_Z + KFLDIMX_BYTES), "Global check: Step 12 Optimizer KFLDIMX intact")
    }

    // ── Test 2: Chained 16-bit KFZW + PSPVDKUG-from-BIN E2E ───────────────

    @Test
    fun `16-bit KFZW ME7 car chains KFMIOP, KFMIRL, 16-bit KFZW load+RPM stretch, and PSPVDKUG-aware KFVPDKSD through Finish and restart`() {
        val carDir = tempDir("mxt-me7-16bit-car")
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val stockBytes = stockBin.readBytes()
        Me7SessionW5.assertStockBytes("551M 16-bit KFZW", stockBytes, sixteenBit = true)
        assertEquals(ThrottleW10.PSPVDKUG_RAW, u16(stockBytes, ThrottleW10.PSPVDKUG), "stock PSPVDKUG word 31130")

        val logsDir = tempDir("mxt-me7-16bit-logs")
        val vpLog1 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20190623_172212.csv")
            .copyTo(File(logsDir, "log_typical_20190623_172212.csv"))
        val vpLog2 = File(PROJECT_ROOT, "example/me7/logs/me7/me7logger.csv")
            .copyTo(File(logsDir, "me7logger.csv"))

        val storeRoot = tempDir("mxt-me7-16bit-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()
        lateinit var carId: String
        lateinit var writtenBytes: ByteArray

        app(chooser, window = E2E_WINDOW) {
            addCustomer("Kaleb S4 16-bit")
            val car = createCar(chooser, stockBin, "2000 Audi S4 16-bit KFZW")
            carId = car.id
            openSection("Setup")
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.first?.tableName == "KFZW (16-bit load)"
            }

            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, carId, 1)
            waitUntil(timeoutMillis = WAIT_MS) {
                ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile
            }

            // 1. KFMIOP 3000/2500 + RPM 7000, and the 16-bit KFZW with it: its load axis follows the target, and KFMIOP's
            // rpm axis is applied to its own.
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag("kfmiop-output-y_cell_0_15")
            val beforeIop = r1.readBytes()
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
            waitForIdle()
            editCell("kfmiop-output-y_cell_0_15", "7000")
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            assertEquals("KFZW (16-bit load)", projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.first?.tableName)
            onNodeWithTag("kfzw-sync-y-apply").performClick()
            waitForIdle()
            clickPageWrite()
            assertEquals(listOf("KFDZK", "KFMDS", "KFSWKFZK", "KFZW2 (16-bit load)", "KFZWMS", "KFZWOP", "KFZWOP2"), listedSharers().sorted())
            confirm("Write anyway")
            assertEquals("Written successfully", pageStatus())
            val afterIop = r1.readBytes()
            assertImage(
                "16-bit KFMIOP, KFMIRL and KFZW in one write",
                Me7SessionW5.withMonitors(
                    Me7SessionW5.kfzw16Written(Me7SessionW5.torqueWritten("16-bit", beforeIop, afterIop, damosOnlyMaps = true)),
                    File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"), beforeIop, afterIop
                ),
                afterIop
            )

            // 2. KFMIRL went with it
            assertKfmirlFollows()

            // 3. 16-bit KFZW: BOTH load (239.29%) AND RPM (7000) stretch are in the file
            awaitMapParsed {
                val zw = projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.second
                zw != null && abs(zw.xAxis[11] - 239.279) < 0.1 && abs(zw.yAxis[15] - 7000.0) < 0.5
            }

            // 4. KFVPDKSD/E reading PSPVDKUG directly from BIN (31130 -> throttled fill = 31129, NO missing-PSPVDKUG note)
            openStep(CalibrationStepId.THROTTLE_HANDOFF)
            onNodeWithTag("kfvpdksd-pill-primary").performClick()
            waitForIdle()
            importOnTool(chooser, listOf(vpLog1, vpLog2))
            waitUntil(timeoutMillis = WAIT_MS) { exists("kfvpdksd-calculated-cell-11-11") }
            assertEquals(emptyList(), allTexts().filter { "PSPVDKUG is not in" in it }, "2017 XDF defines PSPVDKUG")
            runCatching { onNodeWithText("Write KFVPDKSD to Rev. 1").performScrollTo() }
            onNodeWithText("Write KFVPDKSD to Rev. 1").performClick()
            waitForIdle()
            onNode(hasText("Write anyway") and hasClickAction()).performClick()
            waitForIdle()
            assertEquals("Written successfully", tagText("kfvpdksd-write-status"))
            val afterVp = r1.readBytes()
            assertEquals(ThrottleW10.PSPVDKUG_RAW, u16(afterVp, ThrottleW10.PSPVDKUG), "PSPVDKUG is never modified")
            val sdGrid = ThrottleW10.grid(afterVp, ThrottleW10.KFVPDKSD_Z)
            ThrottleW10.KFVPDKSD_PATTERN.forEachIndexed { i, pattern ->
                val want = pattern.map { if (it == 'T') 31129 else ThrottleW10.OPEN }
                assertEquals(want, sdGrid[i + 3].toList(), "PSPVDKUG-derived KFVPDKSD row ${i + 3}")
            }

            // Finish R1
            click("draft-finish")
            waitForTag("draft-finish-name")
            typeInto("draft-finish-name", "16-bit KFZW Full E2E")
            click("draft-finish-confirm")
            waitForTag("draft-bar")
            writtenBytes = store.revisionBin(carId, 1).readBytes()
            assertContentEquals(afterVp, writtenBytes)
            assertContentEquals(stockBytes, store.revisionBin(carId, 0).readBytes(), "R0 untouched")
        }

        // Restart & verify 16-bit KFZW stretched axes survive
        restart(storeRoot)
        app(FakeFileChooser(), window = E2E_WINDOW) {
            awaitMapParsed { list -> list.any { it.first.tableName == "KFZW (16-bit load)" } }
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            assertEquals("239.28", axisTexts("kfzw-input-x", 12)[11], "16-bit KFZW top load survives restart")
            assertEquals("7000.00", axisTexts("kfzw-output-y", 16)[15], "16-bit KFZW top RPM survives restart")
        }
    }
}
