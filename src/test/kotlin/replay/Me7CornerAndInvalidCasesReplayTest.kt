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
import data.logs.LogDetector
import data.logs.LogKind
import data.logs.LogPolicy
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.ProjectStore
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.kfzw.Kfzw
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
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.textUnder
import java.io.File
import replay.FuelingBandTestHelpers.bandBefore
import replay.FuelingBandTestHelpers.krkteResultString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Thorough corner-case, boundary, and invalid-input E2E replay tests for ME7.
 *
 * Covers:
 *  - Auto-applying a new car's chosen profile when navigating directly to Calibration without visiting Setup
 *  - KRKTE zero / negative / blank / non-numeric inputs (must NEVER enable Write or write 0x0000!)
 *  - KFMIOP invalid / sub-residual-gas pressures (0, -200, 50 mbar) & 16-bit torque overflow refusals
 *  - Read-only R0 & finished-R1 guards (UI disabled + BinWriter refusal)
 *  - Wrong-platform (DS1), empty, corrupt, missing-column, zero-WOT, and non-cam logs across tools
 *  - ME7 Funktionsrahmen boundary math (PLSOL kfurl=0 & 6000 mbar clamp, KFZW -13.5° floor & non-monotonic refusal)
 *  - BinWriter safety invariants (NaN/Inf, out-of-range, non-increasing axis, read-only target)
 *
 * Uses ONLY public fixtures under `example/me7/`.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class Me7CornerAndInvalidCasesReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW_SIZE = Size(1800f, 2200f)
        const val KRKTE_ADDR = 0x1C2BC
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun prepareMe7CarFiles(): File {
        val carDir = tempDir("mxt-me7-corner-car")
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        return binSrc.copyTo(File(carDir, binSrc.name))
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    private fun assignStockKfurlAndKfprg() {
        fun factor(def: TableDefinition): Double =
            Regex("^[0-9.eE+-]+").find(def.zAxis.equation.trim())?.value?.toDouble()
                ?: fail("no factor in ${def.zAxis.equation}")
        val maps = projectFixture!!.tables.map { it.first }
        maps.filter { it.tableName.startsWith("KFURL") }.maxByOrNull(::factor)?.let {
            projectFixture!!.selectMap(CalibrationMapSlot.KFURL, it)
        }
        maps.filter { it.tableName.startsWith("KFPRG") }.minByOrNull(::factor)?.let {
            projectFixture!!.selectMap(CalibrationMapSlot.KFPRG, it)
        }
    }

    // ── 1. Bug 5 regression: New car -> straight to Calibration (skipping Setup) ──

    @Test
    fun `new ME7 car with auto-detected profile configures Calibration maps immediately without visiting Setup`() {
        val stockBin = prepareMe7CarFiles()
        val storeRoot = tempDir("mxt-me7-auto-profile-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW_SIZE) {
            addCustomer("Direct User")
            createCar(chooser, stockBin, "2000 Audi S4 Direct")
            // Real user path: jump straight from Revisions -> Calibration without visiting Setup first!
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null
            }
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) { bandBefore("krkte-write-band") == "0.09768" }
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag("kfmiop-output-y_cell_0_15")
        }
    }

    // ── 2. Bug 3 regression: KRKTE invalid / zero / negative / blank inputs ──

    @Test
    fun `KRKTE refuses zero, negative, blank, and non-numeric inputs and never writes 0x0000 to the BIN`() {
        val stockBin = prepareMe7CarFiles()
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-me7-krkte-invalid-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW_SIZE) {
            addCustomer("KRKTE Edge")
            val car = createCar(chooser, stockBin, "S4 KRKTE Edge")
            openSection("Setup")
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null }
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) { bandBefore("krkte-write-band") != null }
            val writeBtn = hasText("Write KRKTE to Rev. 1") and hasClickAction()
            onNode(writeBtn).assertExists()

            // Case A: Injector size = "0" -> division by zero (Infinity!) must disable Write and NOT show "∞"
            InjectionW7.run { fieldHolding("349.0") }.performScrollTo().performTextReplacement("0")
            waitForIdle()
            assertFalse("∞" in krkteResultString() || "NaN" in krkteResultString(), "Result must not show ∞/NaN: '${krkteResultString()}'")
            onNode(writeBtn).assertIsNotEnabled()

            // Case B: Injector size = "-550" -> negative KRKTE must disable Write
            InjectionW7.run { fieldHolding("0") }.performScrollTo().performTextReplacement("-550")
            waitForIdle()
            onNode(writeBtn).assertIsNotEnabled()

            // Case C: Injector size = "abc" (non-numeric) -> must disable Write
            InjectionW7.run { fieldHolding("-550") }.performScrollTo().performTextReplacement("abc")
            waitForIdle()
            onNode(writeBtn).assertIsNotEnabled()

            // Restore valid injector size, then set displacement = "0" (previously wrote 0x0000 = 0.0 ms/%!)
            InjectionW7.run { fieldHolding("abc") }.performScrollTo().performTextReplacement("550")
            waitForIdle()
            assertTrue(onAllNodes(writeBtn and isEnabled()).fetchSemanticsNodes().isNotEmpty(), "Valid 550 cc/min re-enables Write")

            InjectionW7.run { fieldHolding("2.7") }.performScrollTo().performTextReplacement("0")
            waitForIdle()
            onNode(writeBtn).assertIsNotEnabled()

            // Negative displacement
            InjectionW7.run { fieldHolding("0") }.performScrollTo().performTextReplacement("-2.7")
            waitForIdle()
            onNode(writeBtn).assertIsNotEnabled()

            // Restore displacement, set cylinders = "0"
            InjectionW7.run { fieldHolding("-2.7") }.performScrollTo().performTextReplacement("2.7")
            waitForIdle()
            InjectionW7.run { fieldHolding("6") }.performScrollTo().performTextReplacement("0")
            waitForIdle()
            onNode(writeBtn).assertIsNotEnabled()

            // Restore cylinders, set fuel density = "0"
            InjectionW7.run { fieldHolding("0") }.performScrollTo().performTextReplacement("6")
            waitForIdle()
            InjectionW7.run { fieldHolding("0.7") }.performScrollTo().performTextReplacement("0")
            waitForIdle()
            onNode(writeBtn).assertIsNotEnabled()

            // Restore density, set stoich AFR = "0"
            InjectionW7.run { fieldHolding("0") }.performScrollTo().performTextReplacement("0.7")
            waitForIdle()
            InjectionW7.run { fieldHolding("14.7") }.performScrollTo().performTextReplacement("0")
            waitForIdle()
            onNode(writeBtn).assertIsNotEnabled()

            assertContentEquals(stockBytes, r1.readBytes(), "Invalid KRKTE inputs must never modify R1.bin")
        }
    }

    // ── 3. Bug 4 regression: KFMIOP invalid / sub-pirg target pressures & overflow ──

    @Test
    fun `KFMIOP refuses zero, negative, and sub-pirg target pressures as well as 16-bit torque overflow`() {
        val stockBin = prepareMe7CarFiles()
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-me7-kfmiop-invalid-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW_SIZE) {
            addCustomer("KFMIOP Edge")
            val car = createCar(chooser, stockBin, "S4 KFMIOP Edge")
            openSection("Setup")
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)
            waitUntil(timeoutMillis = WAIT_MS) { ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile }

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag("kfmiop-output-y_cell_0_15")
            val writeBtn = hasTestTag("kfmiop-write-button")

            // Sub-residual-gas pressures (0, -200, 50 mbar where rlsol <= 0) must disable Write!
            for ((mapP, boostP) in listOf(
                "0" to "2500",
                "-200" to "2500",
                "50" to "2500",
                "3000" to "0",
                "3000" to "-100",
                "3000" to "50",
                "abc" to "2500"
            )) {
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement(mapP)
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement(boostP)
                waitForIdle()
                onNode(writeBtn).assertIsNotEnabled()
            }

            // Torque overflow: boost (3500 mbar) > MAP sensor (3000 mbar) asks > 100% torque (> 16-bit max 99.998%)
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("3500")
            waitForIdle()
            onNode(writeBtn).assertIsNotEnabled()
            val status = textUnder("kfmiop-write-status")
            assertTrue("exceeds the maximum encodable" in status, "Overflow refusal must explain torque cap: '$status'")

            // Non-monotonic RPM axis refusal at BOTH UI (MapAxis) and binary-quantization (BinWriter) layers:
            //   1. Obvious inversion (5500 <= 6000): MapAxis immediately rejects in-UI without committing
            //   2. Quantization collision (6000.1 > 6000 as Double, both round to raw word 24000 at 0.25*X):
            //      MapAxis accepts 6000.1, then BinWriter refuses with "strictly increasing"!
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
            waitForIdle()
            editCell("kfmiop-output-y_cell_0_15", "5500")
            assertTrue(
                allTexts().any { "strictly increasing" in it },
                "MapAxis must immediately reject non-increasing RPM 5500 <= 6000"
            )
            assertFalse(
                tagText("kfmiop-output-y_cell_0_15").startsWith("5500"),
                "Rejected non-monotonic RPM 5500 must not commit to axis"
            )
            editCell("kfmiop-output-y_cell_0_15", "6000.1")
            clickWrite("kfmiop-write-button")
            confirm("Write anyway")
            val nonMonoStatus = textUnder("kfmiop-write-status")
            assertTrue(
                "strictly increasing" in nonMonoStatus,
                "Quantization-colliding RPM axis (6000.1 -> raw 24000 == 6000) must be refused by BinWriter: '$nonMonoStatus'"
            )

            assertContentEquals(stockBytes, r1.readBytes(), "Refused KFMIOP writes must leave R1.bin byte-identical")
        }
    }

    // ── 4. Wrong-platform, corrupt, zero-WOT, missing-column, and non-cam logs on ME7 ──

    @Test
    fun `ME7 refuses wrong-platform and corrupt logs, handles zero-WOT and missing-column logs, and enforces WDKUGDN cam requirement`() {
        val stockBin = prepareMe7CarFiles()
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-me7-logs-corner-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        // Create synthetic DS1 log (wrong platform for ME7!) and empty/corrupt CSVs
        val badLogsDir = tempDir("mxt-me7-bad-logs")
        val ds1Log = File(badLogsDir, "fake_ds1.csv").apply {
            writeText("DS1 firmware 1.0\nTime (s),Engine speed (nmot_w) (1/min),Throttle (wdkba) (%)\n0.0,3000,100\n")
        }
        val emptyCsv = File(badLogsDir, "empty.csv").apply { writeText("") }
        val garbageCsv = File(badLogsDir, "garbage.csv").apply { writeText("not,a,real,ecu,log\nfoo,bar,baz,qux,123\n") }

        // LogDetector & LogPolicy contract checks
        val ds1Facts = LogDetector.inspect(ds1Log)
        assertEquals(LogKind.DS1_CSV, ds1Facts.kind, "DS1 CSV must be detected as DS1_CSV")
        assertTrue(LogPolicy.judge(ds1Log.name, ds1Facts, EcuPlatform.ME7) is LogPolicy.Verdict.Refused, "ME7 must reject DS1 logs")
        val emptyFacts = LogDetector.inspect(emptyCsv)
        assertEquals(LogKind.UNKNOWN, emptyFacts.kind, "Empty CSV must be UNKNOWN")
        val garbageFacts = LogDetector.inspect(garbageCsv)
        assertEquals(LogKind.UNKNOWN, garbageFacts.kind, "Garbage CSV must be UNKNOWN")
        assertTrue(LogPolicy.judge(garbageCsv.name, garbageFacts, EcuPlatform.ME7) is LogPolicy.Verdict.Refused, "ME7 must reject UNKNOWN logs")

        val zeroWotLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200829_210803.csv")
            .copyTo(File(badLogsDir, "log_typical_20200829_210803.csv"))
        val missingPssolLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20190105_094614.csv")
            .copyTo(File(badLogsDir, "log_typical_20190105_094614.csv"))

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = WINDOW_SIZE) {
                addCustomer("Log Edge S4")
                val car = createCar(chooser, stockBin, "S4 Log Edge")
                openSection("Setup")
                awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
                assignStockKfurlAndKfprg()

                openStep(CalibrationStepId.INJECTORS)
                click("draft-create")
                waitForTag("draft-banner")
                val r1 = draftBin(store, car.id, 1)
                val r0 = store.revisionBin(car.id, 0)

                // A. Wrong-platform DS1 + empty + corrupt CSV rejected by import into R0
                openStep(CalibrationStepId.CLOSED_LOOP)
                val badResults = importOnTool(chooser, listOf(ds1Log, emptyCsv, garbageCsv))
                assertTrue(badResults.none { it.startsWith("Imported ") }, "DS1/empty/corrupt logs must NOT import into ME7 R0: $badResults")

                // B. Zero-WOT real public ME7 log (log_typical_20200829_210803.csv — has pssol_w, 0 WOT rows)
                val zResults = importOnTool(chooser, listOf(zeroWotLog))
                assertTrue(zResults.any { it.startsWith("Imported ") }, "Valid ME7 zero-WOT log imports into R0: $zResults")

                // On WDKUGDN: non-cam ME7Logger log (lacks wnwsrm_w) is excluded cleanly -> base cam row calculated & Write enabled
                openStep(CalibrationStepId.ALPHA_N)
                waitUntil(timeoutMillis = WAIT_MS) { exists("wdkugdn-excluded-logs") }
                val excludedNote = tagText("wdkugdn-excluded-logs")
                assertTrue(
                    zeroWotLog.name in excludedNote && "wnwsrm_w" in excludedNote && "Setup → Log Headers" in excludedNote,
                    "WDKUGDN excluded note must name file, wnwsrm_w, and Setup: '$excludedNote'"
                )
                assertFalse(exists("wdkugdn-refusal"), "Non-cam log must be excluded, not refuse WDKUGDN")
                assertTrue(exists("wdkugdn-calculated-cell-0-0"), "WDKUGDN must still calculate output using first cam row")
                onNode(hasText("Write WDKUGDN to Rev. 1") and hasClickAction() and isEnabled()).assertExists()

                // On LDRPID: zero-WOT log has no WOT rows -> Write buttons stay disabled, zero bytes changed
                openStep(CalibrationStepId.BOOST_CONTROL)
                waitUntil(timeoutMillis = WAIT_MS) { exists("ldrpid-write-kfldrl") }
                onNodeWithTag("ldrpid-write-kfldrl").assertIsNotEnabled()
                onNodeWithTag("ldrpid-write-kfldimx").assertIsNotEnabled()

                // On Optimizer: zero-WOT log produces 0 WOT rows, offers NO maps and NO write button
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                awaitAnalysis(0)
                assertTrue(offeredExports().isEmpty(), "Zero-WOT Optimizer must offer no exports, got ${offeredExports()}")

                // C. Missing pssol_w real public log (log_typical_20190105_094614.csv) -> Optimizer refuses clearly & names pssol_w
                importOnTool(chooser, listOf(missingPssolLog))
                keepOnly(missingPssolLog.name)
                waitUntil(timeoutMillis = WAIT_MS) { exists("opt-log-problem") }
                assertTrue(
                    "pssol_w" in tagText("opt-log-problem"),
                    "ME7 Optimizer must explain missing pssol_w column: '${tagText("opt-log-problem")}'"
                )
                assertContentEquals(stockBytes, r1.readBytes(), "No corner-case log may modify R1.bin")
                assertContentEquals(stockBytes, r0.readBytes(), "R0.bin must stay untouched")
            }
        }
    }

    // ── 5. ME7 Funktionsrahmen boundary math & BinWriter safety invariants ──

    @Test
    fun `ME7 Funktionsrahmen boundary math and BinWriter safety guards enforce every invariant`() {
        // 1. PLSOL boundary cases (kfurl <= 0 returns pu; extreme load clamped at 6000 hPa; finite outputs)
        assertEquals(1013.0, Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.0, 150.0), 1e-9, "kfurl=0 returns barometric pressure")
        assertEquals(1013.0, Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, -0.05, 150.0), 1e-9, "negative kfurl returns barometric pressure")
        assertEquals(6000.0, Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.05, 1000.0), 1e-9, "extreme load clamps at 6000 hPa")
        assertTrue(Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, 0.1037, 0.0).isFinite())

        // 2. KFZW extreme load extrapolation floor at -13.5° (prevents catastrophic negative timing runaway!)
        val xStock = arrayOf(15.0, 50.0, 100.0, 150.0)
        val yStock = arrayOf(1000.0, 3000.0, 6000.0)
        val zStock = arrayOf(
            arrayOf(25.0, 18.0, 10.0, 2.0),
            arrayOf(30.0, 22.0, 12.0, 4.0),
            arrayOf(32.0, 24.0, 14.0, 6.0),
        )
        val extremeX = arrayOf(15.0, 50.0, 100.0, 400.0) // slope = (2 - 10)/50 = -0.16 deg/% -> at 400%: 2 - 40 = -38° -> MUST floor at -13.5°!
        val rescaledZw = Kfzw.generateKfzw(xStock, zStock, extremeX)
        for (r in 0 until 3) {
            assertEquals(-13.5, rescaledZw[r][3], 1e-9, "KFZW row $r extreme load extrapolation must floor at -13.5°")
        }

        // 3. BinWriter safety invariants on a temp copy of 8D0907551M-0002.bin
        val dir = tempDir("mxt-me7-binwriter-guards")
        val bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "test.bin"))
        val xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        val defs = data.parser.xdf.XdfParser.parseToList(java.io.FileInputStream(xdf)).second
        val krkteDef = defs.first { it.tableName == "KRKTE" && it.zAxis.unit == "ms/%" }
        val kfzwDef = defs.first { it.tableName == "KFZW" }
        val original = bin.readBytes()

        // 3a. NaN refused
        assertFailsWith<Exception>("NaN must be refused by BinWriter") {
            BinWriter.write(bin, krkteDef, Map3d().apply { zAxis = arrayOf(arrayOf(Double.NaN)) })
        }
        // 3b. Infinity refused
        assertFailsWith<Exception>("Infinity must be refused by BinWriter") {
            BinWriter.write(bin, krkteDef, Map3d().apply { zAxis = arrayOf(arrayOf(Double.POSITIVE_INFINITY)) })
        }
        // 3c. Negative out-of-range unsigned scalar refused
        assertFailsWith<Exception>("Negative unsigned KRKTE must be refused by BinWriter") {
            BinWriter.write(bin, krkteDef, Map3d().apply { zAxis = arrayOf(arrayOf(-0.05)) })
        }
        // 3d. Exceeding 16-bit max refused (65535 * 0.000111 = 7.274385)
        assertFailsWith<Exception>("Overflow KRKTE must be refused by BinWriter") {
            BinWriter.write(bin, krkteDef, Map3d().apply { zAxis = arrayOf(arrayOf(9.0)) })
        }
        // 3e. Non-increasing axis refused
        val badAxisMap = Map3d(
            arrayOf(15.0, 22.5, 30.0, 45.0, 60.0, 75.0, 90.0, 105.0, 120.0, 142.5, 165.0, 160.0), // 160 < 165!
            Array(16) { (it + 1) * 400.0 },
            Array(16) { Array(12) { 10.0 } }
        )
        assertFailsWith<Exception>("Decreasing x-axis must be refused by BinWriter") {
            BinWriter.write(bin, kfzwDef, badAxisMap)
        }
        // 3f. Read-only file refused
        bin.setReadOnly()
        try {
            assertFailsWith<Exception>("Read-only BIN must be refused by BinWriter") {
                BinWriter.write(bin, krkteDef, Map3d().apply { zAxis = arrayOf(arrayOf(0.061605)) })
            }
        } finally {
            bin.setWritable(true)
        }
        assertContentEquals(original, bin.readBytes(), "All refused BinWriter calls must leave BIN byte-identical")
    }
}
