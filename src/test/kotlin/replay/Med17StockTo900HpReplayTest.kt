package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.ProjectStore
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.grid
import replay.AxisRescalerKfzwSession.tagText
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
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.listedSharers
import replay.TunerSession404e.textUnder
import support.GatedDispatchers
import support.LostClickProbe
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.ChartSeriesKey
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Full "Stock to 900 HP RS3 E85 Build" UI end-to-end replay test for MED17.1.62 (404E).
 *
 * Drives a single real stock RS3 binary (`MED17_1_62_STOCK.bin` + `404E_normal.xdf`) through TWO
 * sequential finished revisions (`R0 Stock -> R1 Stage 2 980cc -> R2 900 HP 2000cc PFI + 650cc GDI
 * + 5200 mbar MAP + 8800 RPM`), exercising EVERY MED17 Calibration, Optimizer, Tools (`Axis Rescaler`),
 * and `Simulate` screen, sub-tab, editable axis, editable cell, and multi-log path through the real
 * [ui.navigation.MxTApp] UI:
 *
 *  - Fueling (`KRKATE` E85 980cc -> 1700cc, Injector Offset slider, Dual-Fuel E0+E100, `Injector Scaling` TVUB)
 *  - Dual Injection (Port Bernoulli 1700cc@4bar -> 2000cc@5bar, Direct Bernoulli 380cc@200bar -> 650cc@250bar,
 *    Split Calculator on aggressive 4200 mbar DS1 log with 3.2 bar boost gauge & pressure-comp toggle)
 *  - Fuel Trim (ALL 6 real DS1 logs, Balazs's 5% vs 25% Max Std Dev sweep, TWO sequential 63/63 `rk_w`
 *    bulk writes with ZERO failures, plus single-cell keep/revert write)
 *  - PLSOL (multi-log MED17 `BGRLSOL` auto-fill + mbar/PSI toggle)
 *  - KFLMIOP (Balazs's 5200/4800 mbar MAP/Boost + 8200/8800 RPM axis edits + zero offset verified)
 *  - KFLMIRL (`Use KFLMIOP` transfer + 530% load axis stretch + 8800 RPM axis edit + input cell edit)
 *  - KFZWOP (SRLOPUW top-load stretch + MBT cell edit + shared-axis sibling batch)
 *  - KFZW (490% load + 8800 RPM stretch + E85 high-load retard slope + all 6 shared-axis ignition siblings)
 *  - LDRPID (multi-log DS1 including aggressive 4200 mbar log + cell edits + `KFLDRL` & `KFLDIMX` writes)
 *  - Optimizer (MED17 signal chain + KFLDIMX overhead sweep + `R2 draft` export)
 *  - Tools -> Axis Rescaler (404E 260%->480% load & 7000->8800 RPM linear unbounded extrapolation)
 *  - Simulate (Digital Twin calibrated on DS1 logs comparing Stock `R0` vs 900 HP `R2`, all 4 chart tabs + What-If)
 *  - Finish `R2` + full app restart + independent disk re-parse verifying EVERY written map survived
 *    with zero cross-map corruption and `R0`/`R1` stayed immutable!
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class Med17StockTo900HpReplayTest : ProjectReplayTest() {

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

        // Independent Bosch MED17 FR Formel 158 KRKATE (2.48 L / 5 cyl = 0.496 dm^3, rho_air = 1.2929 g/dm^3)
        // KRKATE [ms/%] = (rho_air * V_cyl * 60_000 ms/min) / (100% * L_st * Q_cc_min * rho_fuel)
        fun frKrkate(injCc: Double, afr: Double, fuelDensity: Double): Double =
            (1.2929 * (2.48 / 5.0) * 60_000.0) / (100.0 * afr * injCc * fuelDensity)
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun parseFromDisk(binFile: File, defs: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        FileInputStream(binFile).use { BinParser.parseToList(it, defs) }

    private fun findDiskMap(
        maps: List<Pair<TableDefinition, Map3d>>,
        slot: CalibrationMapSlot,
        label: String
    ): Map3d {
        return checkNotNull(
            projectFixture!!.storeCalibration.findMapByStorageKey(slot.storageKey, maps)
        ) { "$label: map for slot ${slot.name} not found on disk" }.second
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate(projectFixture!!.tables) }
        waitForIdle()
    }

    private fun SkikoComposeUiTest.safeClickText(label: String) {
        val node = onNode(hasText(label) and hasClickAction())
        runCatching { node.performScrollTo() }
        node.performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.fieldByLabel(label: String, occurrence: Int = 0) =
        onAllNodes(hasSetTextAction() and hasText(label, substring = true))[occurrence]

    /** Brings cell ([row], [col]) of a 2D scrollable [MapTable] into view along both axes, then edits it. */
    private fun SkikoComposeUiTest.scrollAndEditTableCell(prefix: String, row: Int, col: Int, value: String) {
        runCatching { onNodeWithTag("$prefix-y-$row").performScrollTo() }
        runCatching { onNodeWithTag("$prefix-x-$col").performScrollTo() }
        waitForIdle()
        editCell("$prefix-cell-$row-$col", value)
    }

    /** Makes [row] of `ldrpid-nonlinear` strictly rising across measured cells & non-falling across tail cells. */
    private fun SkikoComposeUiTest.makeLdrpidRowRising(row: Int) {
        val nl = cells("ldrpid-nonlinear", 16, 10)
        var prev = 0.0
        for (c in 0 until 10) {
            val v = nl[row][c].toDoubleOrNull() ?: 0.0
            val next = when {
                v > 0.0 -> maxOf(v, prev + 1.5)
                prev > 0.0 -> prev
                else -> 0.0
            }
            if (abs(next - v) > 1e-4) {
                scrollAndEditTableCell("ldrpid-nonlinear", row, c, String.format(java.util.Locale.ROOT, "%.2f", next))
            }
            prev = next
        }
    }

    private fun SkikoComposeUiTest.assertChartHasData(tag: String) {
        waitUntil(timeoutMillis = WAIT_MS) {
            onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val node = onNodeWithTag(tag).fetchSemanticsNode()
        fun findSeries(n: androidx.compose.ui.semantics.SemanticsNode): List<ui.components.ChartSeries>? {
            if (ChartSeriesKey in n.config) return n.config[ChartSeriesKey]
            for (child in n.children) findSeries(child)?.let { return it }
            return null
        }
        val series = findSeries(node)
        assertTrue(series != null && series.any { it.points.size >= 5 }, "Chart '$tag' must have >= 5 points")
    }

    private fun extractCorrectedBinCount(status: String): Int =
        Regex("""(\d+) bins with corrections""").find(status)?.groupValues?.get(1)?.toInt() ?: 0

    /**
     * #365 / #359: the Optimizer's "Change logs" click never opened the dialog. The Optimizer analyses its logs in
     * the background and adds the result ("· 8,000 WOT rows · …") to the label in front of the link, so the link moves
     * when the analysis ends. This holds the app's real background work until the press lands on the link, lets it
     * finish before the release, and then runs the exact step of the long test (openSection + keepOnly).
     */
    @Test
    fun replayRaceChangeLogs() = changeLogsRace(workFinishesBeforeTheClick = false)

    /** The control of [replayRaceChangeLogs]: the same work finishes before anyone clicks, so the layout is still. */
    @Test
    fun replayRaceChangeLogsSettledControl() = changeLogsRace(workFinishesBeforeTheClick = true)

    /** The dialog opened while the analysis was still held stays open when the late result arrives. */
    @Test
    fun replayRaceChangeLogsLateResult() {
        val carDir = tempDir("mxt-med17-race-car")
        val binSrc = PrivateTestData.file(BIN_404E_STOCK)
        val xdfSrc = PrivateTestData.file(XDF_404E)
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val logsDir = tempDir("mxt-med17-race-logs")
        val all6Logs = ALL_6_DS1_LOGS.map { rel -> PrivateTestData.file(rel).let { it.copyTo(File(logsDir, it.name)) } }
        val dispatchers = GatedDispatchers()
        val gate = dispatchers.gate
        fixtureDispatchers = dispatchers
        firstStart(tempDir("mxt-med17-race-store"))
        val chooser = FakeFileChooser()
        try {
            OptimizerW9Interactions.withDefaultParameters {
                app(chooser, window = WINDOW) {
                    addCustomer("Race Build")
                    createCar(chooser, stockBin, "Race RS3", chooseProfileOption = 0)
                    openSection("Setup")
                    waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null && projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX) != null }
                    waitForIdle()
                    openStep(CalibrationStepId.INJECTORS)
                    waitForTag("draft-bar")
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    importOnTool(chooser, all6Logs)
                    waitUntil(timeoutMillis = 120_000L) {
                        toolLogsLabel()?.startsWith("6 logs from Rev. 0 · ") == true &&
                            onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
                    }
                    gate.hold()
                    openStep(CalibrationStepId.SIGNAL_CHAIN)
                    waitForTag("tool-logs-change")
                    onNodeWithTag("tool-logs-change").performClick()
                    waitForIdle()
                    waitForTag("change-logs-apply")
                    gate.release()
                    gate.awaitQuiescent()
                    waitForIdle()
                    println("LATE RESULT: held=${gate.events} dialogOpen=${exists("change-logs-apply")} label=${toolLogsLabel()}")
                    assertTrue(exists("change-logs-apply"), "the Change logs dialog survives the Optimizer's late result")
                }
            }
        } finally {
            gate.release()
        }
    }

    private fun changeLogsRace(workFinishesBeforeTheClick: Boolean) {
        val carDir = tempDir("mxt-med17-race-car")
        val binSrc = PrivateTestData.file(BIN_404E_STOCK)
        val xdfSrc = PrivateTestData.file(XDF_404E)
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val logsDir = tempDir("mxt-med17-race-logs")
        val all6Logs = ALL_6_DS1_LOGS.map { rel -> PrivateTestData.file(rel).let { it.copyTo(File(logsDir, it.name)) } }
        val picks = listOf(all6Logs[1], all6Logs[3], all6Logs[2], all6Logs[4]).map { it.name }

        val dispatchers = GatedDispatchers()
        val gate = dispatchers.gate
        val probe = LostClickProbe(gate, "tool-logs-change")
        fixtureDispatchers = dispatchers
        val store = firstStart(tempDir("mxt-med17-race-store"))
        val chooser = FakeFileChooser()
        try {
            OptimizerW9Interactions.withDefaultParameters {
                app(chooser, window = WINDOW, pointer = probe.hooks) {
                    probe.scope = this
                    addCustomer("Race Build")
                    val car = createCar(chooser, stockBin, "Race RS3", chooseProfileOption = 0)
                    openSection("Setup")
                    waitUntil(timeoutMillis = WAIT_MS) {
                        projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                            projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                            projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX) != null
                    }
                    waitForIdle()
                    // LDRPID reads the car's logs first, as in the long test.
                    openStep(CalibrationStepId.INJECTORS)
                    waitForTag("draft-bar")
                    openStep(CalibrationStepId.BOOST_CONTROL)
                    importOnTool(chooser, all6Logs)
                    waitUntil(timeoutMillis = 120_000L) {
                        toolLogsLabel()?.startsWith("6 logs from Rev. 0 · ") == true && // LDRPID's analysis has put its facts on the bar
                            onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
                    }

                    // From here the Optimizer's own analysis is held until the click lands on its link.
                    gate.hold()
                    gate.releaseAfter(15_000) // only so that a waiter that needs the result can finish: never what the red run relies on
                    openStep(CalibrationStepId.SIGNAL_CHAIN)
                    probe.note("before the click")
                    probe.arm()
                    if (workFinishesBeforeTheClick) {
                        gate.release()
                        gate.awaitQuiescent()
                        waitForIdle()
                    }
                    try {
                        keepOnly(*picks.toTypedArray())
                    } catch (e: Throwable) {
                        println("LOST CLICK TRACE (MED17 Change logs):\n${probe.dump()}")
                        throw e
                    }
                    println("CLICK TRACE (MED17 Change logs):\n${probe.dump()}")
                    if (!workFinishesBeforeTheClick) {
                        assertTrue(!gate.isHolding, "the analysis has finished by now")
                    }
                    waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel()?.startsWith("4 logs from Rev. 0") == true }
                    val chosen = projectFixture!!.logLibrary.getChoice(car.id, ui.screens.logs.LogTool.OPTIMIZER.key)
                    val chosenNames = projectFixture!!.logLibrary.list(car.id, 0).filter { it.id in chosen!!.ids }.map { it.name }
                    assertEquals(picks.sorted(), chosenNames.sorted(), "the Optimizer reads exactly the four picked logs")
                    waitUntil(timeoutMillis = 60_000L) { exists("opt-analysis-summary") && "WOT" in tagText("opt-analysis-summary") }
                }
            }
        } finally {
            gate.release()
        }
    }

    @Test
    fun `MED17 Stock to 900 HP RS3 complete multi-revision build exercises every calibration, optimizer, axis rescaler, and simulator step with full disk verification`() {
        val carDir = tempDir("mxt-med17-900hp-car")
        val binSrc = PrivateTestData.file(BIN_404E_STOCK)
        val xdfSrc = PrivateTestData.file(XDF_404E)
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        val xdfCopy = xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val stockBytes = stockBin.readBytes()
        val (_, defs) = FileInputStream(xdfCopy).use { XdfParser.parseToList(it) }

        val logsDir = tempDir("mxt-med17-900hp-logs")
        val all6Logs = ALL_6_DS1_LOGS.map { rel ->
            val src = PrivateTestData.file(rel)
            src.copyTo(File(logsDir, src.name))
        }
        val logWot1 = all6Logs[1]       // 2023-05-19_21.31.12_log.csv
        val logAgg1 = all6Logs[2]       // 2024-05-19_00.38.06_log.csv (aggressive)
        val logWot2 = all6Logs[3]       // 2024-10-25_17.50.39_log.csv
        val logAgg2 = all6Logs[4]       // 2025-01-21_16.24.32_log(1).csv (aggressive 4200+ mbar!)

        val storeRoot = tempDir("mxt-med17-900hp-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        lateinit var carId: String
        lateinit var r1FinishedBytes: ByteArray
        lateinit var r2FinishedBytes: ByteArray

        // Snapshots of every written R2 map for final cross-map & post-restart disk integrity checks
        var expectedPfi900Hp = 0.0
        var expectedGdi900Hp = 0.0
        lateinit var r2RkwSnapshots: Map<String, Map3d>
        lateinit var r2KflmiopWritten: Map3d
        lateinit var r2KflmirlWritten: Map3d
        lateinit var r2KfzwopWritten: Map3d
        lateinit var r2KfzwWritten: Map3d
        lateinit var r2KfldrlWritten: Map3d
        lateinit var r2KfldimxAfterOpt: Map3d

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = WINDOW) {
                addCustomer("900HP RS3 Build")
                val car = createCar(chooser, stockBin, "2018 RS3 900HP", chooseProfileOption = 0)
                carId = car.id
                val r0 = store.revisionBin(carId, 0)
                assertNotWritable(r0)
                assertContentEquals(stockBytes, r0.readBytes(), "R0 starts byte-identical to stock")

                openSection("Setup")
                awaitMapParsed {
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KRKTE_GDI) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFZWOP) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX) != null &&
                        FuelTrimBulkApply.enumerateRkwTables(it).size == FuelTrimW3.RKW_TABLES
                }

                // =================================================================
                // PHASE 1: R0 Stock -> Draft R1 (Stage 2 980cc E85, 6-log Fuel Trim
                //          Pass 1 across all 63 rk_w tables, 4000/3500 mbar KFLMIOP/KFLMIRL)
                // =================================================================
                openStep(CalibrationStepId.INJECTORS)
                waitForTag("draft-bar")
                openStep(CalibrationStepId.INJECTORS, "Fueling")
                onNode(hasText("Write KRKATE") and hasClickAction()).assertIsNotEnabled()
                assertEquals("Create a draft from Rev. 0 to write", text("write-target-reason"))

                click("draft-create")
                waitForTag("draft-banner")
                assertTrue(text("draft-banner-summary").startsWith("Rev. 1 DRAFT · From Rev. 0"))
                val r1 = draftBin(store, carId, 1)
                waitUntil(timeoutMillis = WAIT_MS) {
                    ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile &&
                        projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null
                }

                // ── R1 Step 1a: Fueling KRKATE (980cc E85 + Offset Slider + Dual Fuel Mode) ─
                InjectionW7.run { fieldHolding("0.755") }.performScrollTo().performTextReplacement("0.785")
                InjectionW7.run { fieldHolding("14.7") }.performScrollTo().performTextReplacement("9.8")
                InjectionW7.run { fieldHolding("145.0") }.performScrollTo().performTextReplacement("980")
                waitForIdle()
                val fr980E85 = frKrkate(injCc = 980.0, afr = 9.8, fuelDensity = 0.785)
                assertEquals(fr980E85, text("krkte-result").toDouble(), 0.0003, "R1 980cc E85 KRKATE vs FR")

                // Exercise Injector Offset Slider (+10% -> Reset back to 0%)
                val slider = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                slider.performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(10f) }
                waitForIdle()
                assertEquals(fr980E85 * 1.10, text("krkte-result").toDouble(), 0.0003, "+10% injector offset")
                safeClickText("Reset")
                assertEquals(fr980E85, text("krkte-result").toDouble(), 0.0003, "Reset returns to 0% offset")

                // Exercise Dual Fuel Mode (E0 + E100 side-by-side -> toggle back off)
                onNodeWithTag("krkte-dual-fuel-toggle").performScrollTo().performClick()
                waitForIdle()
                assertEquals(2, onAllNodesWithTag("krkte-result").fetchSemanticsNodes().size, "Dual Fuel shows E0 & E100")
                onNodeWithTag("krkte-dual-fuel-toggle").performScrollTo().performClick()
                waitForIdle()

                safeClickText("Write KRKATE to Rev. 1")
                safeClickText("Yes")
                assertEquals("Written successfully", tagText("krkte-write-status"), "R1 KRKATE write status")
                val diskPfiR1 = findDiskMap(parseFromDisk(r1, defs), CalibrationMapSlot.KRKTE_PFI, "KRKTE_PFI R1").zAxis[0][0]
                assertEquals(fr980E85, diskPfiR1, 0.0002, "R1 980cc E85 KRKTE_PFI round-trip on disk")

                // ── R1 Step 1b: Fueling -> Injector Scaling (TVUB + 4.0 bar) ─────
                openView("Injector Scaling")
                InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("220")
                InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("980")
                InjectionW7.run { field("Fuel Pressure (bar, gauge)", 1) }.performScrollTo().performTextReplacement("4.0")
                InjectionW7.run { field("Dead Time @ 14V (ms)", 1) }.performScrollTo().performTextReplacement("0.90")
                InjectionW7.run { field("TVUB Voltage Table (optional)", 0) }.performScrollTo()
                    .performTextReplacement("6.0:3.0, 8.0:2.0, 10.0:1.4, 12.0:1.05, 14.0:0.90, 16.0:0.75")
                safeClickText("Calculate")
                waitUntil(timeoutMillis = WAIT_MS) {
                    runCatching { onNodeWithText("KRKATE Scaling Result").assertExists() }.isSuccess
                }
                openView("KRKATE")

                // ── R1 Step 2: Fuel Trim Pass 1 across ALL 6 real DS1 logs (Balazs 5% vs 25% StdDev + 63/63 apply) ─
                openStep(CalibrationStepId.FUEL_TRIM)
                importOnTool(chooser, all6Logs)
                waitUntil(timeoutMillis = 120_000L) {
                    exists("fuel-trim-status") && tagText("fuel-trim-status").startsWith("✓ Loaded 6 file(s)")
                }

                // Expand Analysis Settings & test Balazs's 5% vs 25% Max Std Dev sweep!
                onNodeWithText("Analysis Settings").performScrollTo().performClick()
                waitForTag("fuel-trim-threshold")
                onNodeWithTag("fuel-trim-threshold").performScrollTo().performTextReplacement("3.0")
                onNodeWithTag("fuel-trim-minimum-samples").performScrollTo().performTextReplacement("30")
                onNodeWithTag("fuel-trim-max-stddev").performScrollTo().performTextReplacement("5.0")
                onNodeWithTag("fuel-trim-apply-settings").performScrollTo().performClick()
                waitForIdle()
                val strictBins = extractCorrectedBinCount(tagText("fuel-trim-status"))

                onNodeWithTag("fuel-trim-threshold").performScrollTo().performTextReplacement("0.5")
                onNodeWithTag("fuel-trim-minimum-samples").performScrollTo().performTextReplacement("3")
                onNodeWithTag("fuel-trim-max-stddev").performScrollTo().performTextReplacement("25.0")
                onNodeWithTag("fuel-trim-max-rpm-change").performScrollTo().performTextReplacement("1500")
                onNodeWithTag("fuel-trim-max-lambda-deviation").performScrollTo().performTextReplacement("0.10")
                onNodeWithTag("fuel-trim-apply-settings").performScrollTo().performClick()
                waitForIdle()
                val relaxedBins = extractCorrectedBinCount(tagText("fuel-trim-status"))
                assertTrue(
                    relaxedBins > strictBins && relaxedBins >= 10,
                    "25% Max StdDev ($relaxedBins bins) must accept strictly more bins than 5% ($strictBins bins)"
                )

                // Bulk-apply to ALL 63 rk_w tables with ZERO failures!
                onNodeWithText("Show (", substring = true).performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("fuel-trim-bulk-apply").performScrollTo()
                    .assertTextEquals("Apply to Selected (${FuelTrimW3.RKW_TABLES}) to Rev. 1 draft")
                onNodeWithTag("fuel-trim-bulk-apply").performClick()
                waitUntil(timeoutMillis = 300_000L) {
                    exists("fuel-trim-bulk-status") &&
                        (tagText("fuel-trim-bulk-status").startsWith("✓") || tagText("fuel-trim-bulk-status").startsWith("⚠"))
                }
                assertEquals(FuelTrimW3.BULK_DONE, tagText("fuel-trim-bulk-status"), "R1 Fuel Trim must succeed 63/63 with ZERO failures")

                // ── R1 Step 3: KFLMIOP Stage 2 asymmetric (4000 MAP / 3500 Boost + 7800 RPM) ─
                openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("4000")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("3500")
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_15", "7800")
                clickWrite("kfmiop-write-button")
                confirm("Yes")
                assertTrue(textUnder("kfmiop-write-status").contains("Written successfully"), "R1 KFLMIOP write status")
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    iop != null && abs(iop.yAxis[15] - 7800.0) < 1.0 && iop.xAxis[13] in 335.0..355.0
                }
                assertEquals("3500", analyzedPressures()[1], "R1 KFLMIOP analyzed boost pressure exact 3500 mbar")

                // ── R1 Step 4: KFLMIRL came with it ──────────────────────────────
                assertKfmirlFollows("KFLMIRL")
                awaitMapParsed {
                    val irl = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.second
                    irl != null && irl.zAxis.maxOf { row -> row.max() } > 300.0
                }

                // ── Finish R1 (Stage 2 980cc E85) ────────────────────────────────
                click("draft-finish")
                waitForTag("draft-finish-name")
                typeInto("draft-finish-name", "Stage 2 980cc E85")
                click("draft-finish-confirm")
                waitForTag("draft-bar")
                r1FinishedBytes = store.revisionBin(carId, 1).readBytes()
                assertContentEquals(stockBytes, r0.readBytes(), "R0 stock untouched after R1 finish")

                // =================================================================
                // PHASE 2: R1 -> Draft R2 (FULL 900 HP RS3 E85 BUILD)
                //   1700cc -> 2000cc@5bar PFI + 650cc@250bar GDI, aggressive 4200 mbar
                //   Split Calculator, Pass-2 63/63 Fuel Trim + single-cell revert,
                //   PLSOL multi-log, Balazs's 5200/4800 mbar KFLMIOP + 8200/8800 RPM,
                //   KFLMIRL 530% load stretch + cell edit, KFZWOP SRLOPUW stretch + cell edit,
                //   KFZW 490% load / 8800 RPM + E85 slope + 6 shared siblings,
                //   LDRPID with 4200 mbar aggressive log, Optimizer overhead sweep,
                //   Axis Rescaler 480% extrapolation, and Digital Twin Simulate!
                // =================================================================
                click("draft-create")
                waitForTag("draft-banner")
                assertTrue(text("draft-banner-summary").startsWith("Rev. 2 DRAFT · From Rev. 1"))
                val r2 = draftBin(store, carId, 2)
                waitUntil(timeoutMillis = WAIT_MS) {
                    ReplayHarness.mapSource()?.value?.canonicalFile == r2.canonicalFile &&
                        projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null
                }

                // ── R2 Step 5: Fueling KRKATE -> 1700 cc/min E85 ─────────────────
                openStep(CalibrationStepId.INJECTORS, "Fueling")
                InjectionW7.run { fieldHolding("980.0") }.performScrollTo().performTextReplacement("1700")
                waitForIdle()
                val fr1700E85 = frKrkate(injCc = 1700.0, afr = 9.8, fuelDensity = 0.785)
                assertEquals(fr1700E85, text("krkte-result").toDouble(), 0.0003, "R2 1700cc E85 KRKATE vs FR")
                safeClickText("Write KRKATE to Rev. 2")
                safeClickText("Yes")
                assertEquals("Written successfully", tagText("krkte-write-status"), "R2 1700cc KRKATE write status")
                val pfiAfterStep5 = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KRKTE_PFI, "KRKTE_PFI after Step 5").zAxis[0][0]
                assertEquals(fr1700E85, pfiAfterStep5, 0.0002, "R2 1700cc E85 KRKTE_PFI on disk")

                // ── R2 Step 6a: Dual Injection -> Port Bernoulli (1700cc@4bar -> 2000cc@5bar) ─
                openStep(CalibrationStepId.INJECTORS, "Dual Injection")
                waitUntil(timeoutMillis = WAIT_MS) { exists("dual-injection-pfi-current") }
                InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("1700")
                InjectionW7.run { field("Fuel Pressure (bar, gauge)", 0) }.performScrollTo().performTextReplacement("4.0")
                InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("2000")
                InjectionW7.run { field("Fuel Pressure (bar, gauge)", 1) }.performScrollTo().performTextReplacement("5.0")
                safeClickText("Calculate Port KRKATE Scale Factor")
                expectedPfi900Hp = pfiAfterStep5 * (1700.0 / 2000.0) * sqrt(5.0 / 4.0)
                safeClickText("Write KRKATE_PFI to Rev. 2")
                safeClickText("Yes")
                assertEquals("Written successfully", tagText("dual-injection-write-status"), "R2 Port 2000cc@5bar status")
                val diskPfi900 = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KRKTE_PFI, "KRKTE_PFI 900HP").zAxis[0][0]
                assertEquals(expectedPfi900Hp, diskPfi900, 0.00015, "R2 Bernoulli 2000cc@5bar KRKTE_PFI on disk")

                // ── R2 Step 6b: Dual Injection -> Direct Bernoulli (380cc@200bar -> 650cc@250bar) ─
                openView("Direct Injector")
                waitUntil(timeoutMillis = WAIT_MS) { exists("dual-injection-gdi-current") }
                val gdiBeforeStep6b = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KRKTE_GDI, "KRKTE_GDI stock").zAxis[0][0]
                InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("380")
                InjectionW7.run { field("Fuel Pressure (bar, absolute)", 0) }.performScrollTo().performTextReplacement("200.0")
                InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("650")
                InjectionW7.run { field("Fuel Pressure (bar, absolute)", 1) }.performScrollTo().performTextReplacement("250.0")
                safeClickText("Calculate DI KRKATE Scale Factor")
                expectedGdi900Hp = gdiBeforeStep6b * (380.0 / 650.0) * sqrt(250.0 / 200.0)
                safeClickText("Write KRKATE_GDI to Rev. 2")
                safeClickText("Yes")
                assertEquals("Written successfully", tagText("dual-injection-write-status"), "R2 Direct 650cc@250bar status")
                val diskGdi900 = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KRKTE_GDI, "KRKTE_GDI 900HP").zAxis[0][0]
                assertEquals(expectedGdi900Hp, diskGdi900, 0.00015, "R2 Bernoulli 650cc@250bar KRKTE_GDI on disk")

                // ── R2 Step 6c: Dual Injection -> Split Calculator on 4200 mbar aggressive log ─
                openView("Split Calculator")
                keepOnly(logAgg2.name)
                waitUntil(timeoutMillis = 60_000L) {
                    exists("pfi-log-status") && tagText("pfi-log-status").startsWith("✓ Loaded")
                }
                onNodeWithTag("pfi-krkte-port").performScrollTo().performTextReplacement(String.format(java.util.Locale.ROOT, "%.6f", diskPfi900))
                onNodeWithTag("pfi-krkte-direct").performScrollTo().performTextReplacement(String.format(java.util.Locale.ROOT, "%.6f", diskGdi900))
                onNodeWithTag("pfi-target-rpm").performScrollTo().performTextReplacement("7500")
                onNodeWithTag("pfi-target-load").performScrollTo().performTextReplacement("350")
                onNode(hasText("Manual") and hasClickAction()).performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("pfi-manual-share").performScrollTo().performTextReplacement("75")
                InjectionW7.run { field("Manifold gauge (bar)", 0) }.performScrollTo().performTextReplacement("3.2")
                onNodeWithTag("pfi-calculate").performScrollTo().performClick()
                waitForIdle()
                val splitUncomp = tagText("pfi-log-status")
                assertFalse("NaN" in splitUncomp || "Infinity" in splitUncomp, "900 HP 3.2-bar split must be finite: $splitUncomp")
                assertTrue("Port (PFI) on-time:" in splitUncomp && "Direct (GDI) on-time:" in splitUncomp, "Split output complete: $splitUncomp")
                onNodeWithTag("pfi-pressure-compensated").performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("pfi-calculate").performScrollTo().performClick()
                waitForIdle()
                val splitComp = tagText("pfi-log-status")
                assertTrue(splitComp != splitUncomp, "Pressure-compensated toggle must change 3.2-bar effective KRKATE")

                // ── R2 Step 7: Fuel Trim Pass 2 on R1 (4200 mbar aggressive log) + 63/63 apply + Keep cell (5,5) ─
                openStep(CalibrationStepId.FUEL_TRIM)
                val pass2AggLog = File(logsDir, "pass2_aggressive_4200mbar.csv").apply {
                    writeBytes(logAgg2.readBytes() + "\n".toByteArray())
                }
                importOnTool(chooser, listOf(pass2AggLog), revision = 1)
                waitUntil(timeoutMillis = 120_000L) {
                    toolLogsLabel("tool-logs") == "1 log from Rev. 1" &&
                        exists("fuel-trim-status") && tagText("fuel-trim-status").startsWith("✓ Loaded 1 file(s)")
                }
                if (!exists("fuel-trim-bulk-apply")) {
                    onNodeWithText("Show (", substring = true).performScrollTo().performClick()
                    waitForIdle()
                }
                onNodeWithTag("fuel-trim-bulk-apply").performScrollTo()
                    .assertTextEquals("Apply to Selected (${FuelTrimW3.RKW_TABLES}) to Rev. 2 draft")
                onNodeWithTag("fuel-trim-bulk-apply").performClick()
                waitUntil(timeoutMillis = 300_000L) {
                    exists("fuel-trim-bulk-status") &&
                        (tagText("fuel-trim-bulk-status").startsWith("✓") || tagText("fuel-trim-bulk-status").startsWith("⚠"))
                }
                assertEquals(FuelTrimW3.BULK_DONE, tagText("fuel-trim-bulk-status"), "R2 Pass-2 Fuel Trim must succeed 63/63 with ZERO failures")

                // Wait for BIN re-parse after 63-table bulk write, then pick a corrected cell, click Keep (revert to R1), and single-table write!
                waitUntil(timeoutMillis = WAIT_MS) {
                    FuelTrimBulkApply.enumerateRkwTables(projectFixture!!.tables).size == FuelTrimW3.RKW_TABLES
                }
                waitForIdle()
                var keptCell: Pair<Int, Int>? = null
                outer@ for (r in 0 until 16) {
                    for (c in 0 until 16) {
                        if (exists("fuel-trim-grid-cell-$r-$c")) {
                            selectGridCell(r, c)
                            val canKeep = onAllNodes(hasTestTag("fuel-trim-keep") and isEnabled())
                                .fetchSemanticsNodes().isNotEmpty()
                            if (canKeep) {
                                keptCell = r to c
                                break@outer
                            }
                        }
                    }
                }
                assertTrue(keptCell != null, "Pass-2 aggressive log must have at least one keepable corrected Fuel Trim cell")
                onNodeWithTag("fuel-trim-keep").performScrollTo().performClick()
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) {
                    onAllNodes(hasTestTag("fuel-trim-write") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
                waitForIdle()
                safeClickText("Yes")
                onNode(
                    hasText("Written successfully") and hasAnyAncestor(hasTestTag("fuel-trim-write-status")),
                    useUnmergedTree = true
                ).assertExists()

                val rkwAfterStep7 = FuelTrimBulkApply.enumerateRkwTables(parseFromDisk(r2, defs))
                assertEquals(FuelTrimW3.RKW_TABLES, rkwAfterStep7.size, "All 63 rk_w tables present on R2 disk")
                assertTrue(
                    rkwAfterStep7.all { t -> t.map.zAxis.all { row -> row.all { it.isFinite() && it >= 0.0 } } },
                    "All 63 Pass-2 trimmed rk_w tables on disk must be finite and non-negative"
                )
                r2RkwSnapshots = rkwAfterStep7.associate { it.tableDefinition.tableName to it.map }

                // ── R2 Step 8: PLSOL multi-log MED17 BGRLSOL on 4200 mbar aggressive log ─
                openStep(CalibrationStepId.BOOST_REQUEST)
                keepOnly(logWot1.name, logAgg2.name)
                waitUntil(timeoutMillis = 60_000L) { InjectionW7.run { chartSeries() }.size == 3 }
                val plsolMbar = InjectionW7.run { chartSeries() }
                assertTrue(plsolMbar.any { it.points.size >= 10 }, "PLSOL must plot full MED17 BGRLSOL boost curve")
                onNode(isToggleable()).performClick() // Toggle PSI <-> mbar
                waitForIdle()
                assertEquals(3, InjectionW7.run { chartSeries() }.size, "PLSOL keeps all 3 series after PSI toggle")

                // ── R2 Step 9: KFLMIOP Balazs's EXACT 5200/5200 mbar + 8200/8800 RPM axis edits ─
                openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("5200")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
                waitForIdle()
                // Verify MapAxis monotonicity guard: setting RPM[14]=8200 while RPM[15]=7800 is rejected,
                // then raising RPM[15] to 8800 first lets RPM[14]=8200 commit cleanly!
                editCell("kfmiop-output-y_cell_0_14", "8200")
                assertEquals("Axis values must be strictly increasing", tagText("kfmiop-output-y_error"), "Non-monotonic RPM edit rejected")
                editCell("kfmiop-output-y_cell_0_15", "8800")
                editCell("kfmiop-output-y_cell_0_14", "8200")
                assertFalse(exists("kfmiop-output-y_error"), "Valid monotonic 8200 -> 8800 RPM edit clears validation error")
                clickWrite("kfmiop-write-button")
                assertTrue(textUnder("shared-axis-affected-list").isEmpty(), "404E KFLMIOP has dedicated axes")
                confirm("Yes")
                assertTrue(textUnder("kfmiop-write-status").contains("Written successfully"), "R2 5200/5200 KFLMIOP status")
                r2KflmiopWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFMIOP, "KFLMIOP R2")
                assertEquals(8200.0, r2KflmiopWritten.yAxis[14], 1.0, "R2 KFLMIOP RPM[14]=8200 on disk")
                assertEquals(8800.0, r2KflmiopWritten.yAxis[15], 1.0, "R2 KFLMIOP RPM[15]=8800 on disk")
                assertTrue(r2KflmiopWritten.xAxis[13] > 505.0, "R2 5200 mbar KFLMIOP top load must exceed 505%, got ${r2KflmiopWritten.xAxis[13]}")
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    iop != null && abs(iop.yAxis[15] - 8800.0) < 1.0 && iop.xAxis[13] > 505.0
                }
                assertEquals(listOf("5200", "5200"), analyzedPressures(), "R2 KFLMIOP analyzed pressures exact 5200/5200 (no offset!)")

                // ── R2 Step 10: KFLMIRL came with the KFLMIOP write; 540 % typed in at the top, and KFLMIRL written alone ─
                assertKfmirlFollows("KFLMIRL")
                click("kfmiop-keep")
                val irlMapShape = checkNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.second)
                val irlRows = irlMapShape.yAxis.size
                val irlCols = irlMapShape.xAxis.size
                assertEquals("8800.00", textUnder("kfmirl-output-y_cell_0_${irlRows - 1}"), "KFLMIRL RPM top is KFLMIOP's")
                val irlPeakBefore = grid("kfmirl-calculated", irlRows, irlCols)[irlRows - 1][irlCols - 1].toDouble()
                editCell("kfmirl-calculated-cell-${irlRows - 1}-${irlCols - 1}", "540")
                val irlPeakAfter = grid("kfmirl-calculated", irlRows, irlCols)[irlRows - 1][irlCols - 1].toDouble()
                assertEquals(540.0, irlPeakAfter, "typed over $irlPeakBefore")
                clickWrite("kfmiop-write-button")
                confirm("Yes")
                assertTrue(textUnder("kfmiop-write-status").contains("Written successfully"), "R2 900HP KFLMIRL status")
                r2KflmirlWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFMIRL, "KFLMIRL R2")
                assertEquals(8800.0, r2KflmirlWritten.yAxis[irlRows - 1], 1.0, "R2 KFLMIRL RPM top=8800 on disk")
                assertEquals(irlPeakAfter, r2KflmirlWritten.zAxis[irlRows - 1][irlCols - 1], 0.2, "R2 KFLMIRL peak load matches UI")
                awaitMapParsed {
                    val irl = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.second
                    irl != null && abs(irl.yAxis[irlRows - 1] - 8800.0) < 1.0 && abs(irl.zAxis[irlRows - 1][irlCols - 1] - irlPeakAfter) < 0.2
                }

                // ── R2 Step 11: KFZWOP SRLOPUW stretch + MBT timing cell edit + shared-axis batch ─
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                val zwopShape = checkNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFZWOP)?.second)
                val zwopLastRow = zwopShape.yAxis.size - 1
                val zwopLastCol = zwopShape.xAxis.size - 1
                editCell("kfzwop-output-x_cell_0_$zwopLastCol", "340.0")
                val origZwopCell = grid("kfzwop-calculated", zwopShape.yAxis.size, zwopShape.xAxis.size)[zwopLastRow][zwopLastCol].toDouble()
                val editedZwopCell = (origZwopCell - 2.25).coerceAtLeast(10.0)
                editCell("kfzwop-calculated-cell-$zwopLastRow-$zwopLastCol", String.format(java.util.Locale.ROOT, "%.2f", editedZwopCell))
                click("kfzwop-write-button")
                assertTrue(InjectionW7.SHARER in tagText("shared-axis-affected-list"), "R2 KFZWOP lists shared-axis sibling")
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()
                assertEquals("Written successfully", tagText("kfzwop-write-status"), "R2 KFZWOP write status")
                r2KfzwopWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFZWOP, "KFZWOP R2")
                assertEquals(340.0, r2KfzwopWritten.xAxis[zwopLastCol], 0.5, "R2 KFZWOP SRLOPUW[$zwopLastCol]=340% on disk")

                // ── R2 Step 12: KFZW 490% Load + 8800 RPM + Safe E85 High-Load Slope + 6 Shared Siblings ─
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                val zwOrig = checkNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFZW)?.second)
                val zwRows = zwOrig.yAxis.size
                val zwCols = zwOrig.xAxis.size
                val zwInFile = TunerSession404e.VARIANTS.getValue("404E").zw
                val beforeZw = r2.readBytes()
                editCell("kfzw-input-x_cell_0_${zwCols - 1}", "490")
                editCell("kfzw-output-y_cell_0_${zwRows - 1}", "8800")
                // Type the timing of the top two breakpoints in an interior row (17) and the top RPM row (19)
                scrollAndEditTableCell("kfzw-calculated", 17, zwCols - 2, "9.75")
                scrollAndEditTableCell("kfzw-calculated", 17, zwCols - 1, "1.50")
                scrollAndEditTableCell("kfzw-calculated", zwRows - 1, zwCols - 2, "11.25")
                scrollAndEditTableCell("kfzw-calculated", zwRows - 1, zwCols - 1, "2.25")
                clickWrite("kfzw-write-button")
                assertEquals(TunerSession404e.SHARERS_404E.sorted(), listedSharers().sorted(), "R2 KFZW lists all 6 ignition siblings")
                confirm("Write anyway")
                assertTrue(textUnder("kfzw-write-status").contains("Written successfully"), "R2 900HP KFZW write status")
                r2KfzwWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFZW, "KFZW R2")
                assertEquals(490.0, r2KfzwWritten.xAxis[zwCols - 1], 0.5, "R2 KFZW load[15]=490% on disk")
                assertEquals(8800.0, r2KfzwWritten.yAxis[zwRows - 1], 1.0, "R2 KFZW RPM[19]=8800 on disk")
                for ((row, typed) in mapOf(17 to listOf(9.75, 1.5), zwRows - 1 to listOf(11.25, 2.25))) {
                    assertEquals(typed, r2KfzwWritten.zAxis[row].takeLast(2), "R2 KFZW row $row on disk is what was typed")
                }
                // Row 18 was not typed: its last two breakpoints drawn out to 490 %, never above the last one nor below -13.5, in whole counts.
                val (z14, z15) = zwInFile.rows(beforeZw)[18].takeLast(2)
                val (x14, x15) = zwInFile.x.decode(beforeZw).takeLast(2)
                val drawnOut = (z15 + (z15 - z14) / (x15 - x14) * (490 - x15)).coerceIn(-13.5, z15)
                assertEquals(floor(drawnOut / 0.75 + 1e-9) * 0.75, r2KfzwWritten.zAxis[18][15], "R2 KFZW row 18 on disk")

                // ── R2 Step 13: LDRPID Multi-Log DS1 (incl. 4200 mbar aggressive log!) + Cell Edits + KFLDRL & KFLDIMX ─
                openStep(CalibrationStepId.BOOST_CONTROL)
                keepOnly(logWot1.name, logWot2.name, logAgg2.name)
                waitUntil(timeoutMillis = 60_000L) {
                    exists("ldrpid-nonlinear-cell-10-4") && cells("ldrpid-nonlinear", 16, 10)[10][4] != "0"
                }
                // Make row 10 strictly rising so KFLDRL & KFLDIMX derive & write cleanly with 4200 mbar aggressive data!
                makeLdrpidRowRising(10)

                openView("KFLDRL")
                assertEquals("Written", writeLdrpidMap("KFLDRL"), "R2 LDRPID KFLDRL write status")
                r2KfldrlWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFLDRL, "KFLDRL R2")

                awaitCleared()
                reloadTool()
                openView("Boost tables")
                waitUntil(timeoutMillis = 60_000L) {
                    exists("ldrpid-nonlinear-cell-10-4") && cells("ldrpid-nonlinear", 16, 10)[10][4] != "0"
                }
                makeLdrpidRowRising(10)

                openView("KFLDIMX")
                assertEquals("Written", writeLdrpidMap("KFLDIMX"), "R2 LDRPID KFLDIMX write status")
                val imxAfterLdrpid = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFLDIMX, "KFLDIMX after LDRPID")
                assertTrue(imxAfterLdrpid.xAxis.all { it.isFinite() } && imxAfterLdrpid.xAxis.last() <= 2560.0, "KFLDIMX x-axis within 404E encodable limit")

                // ── R2 Step 14: Optimizer Multi-Log DS1 + KFLDIMX Overhead Sweep + R2 Export ─
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                keepOnly(logWot1.name, logWot2.name, logAgg1.name, logAgg2.name)
                waitUntil(timeoutMillis = 60_000L) {
                    exists("opt-analysis-summary") && "WOT" in tagText("opt-analysis-summary")
                }
                openView("Signal chain")
                assertTrue(exists("opt-chain-adapted-1") && exists("opt-chain-adapted-3"), "MED17 adapted chain steps")
                selectLink("TORQUE")
                selectLink("BOOST")

                // Sweep KFLDIMX overhead to 15% and export KFLDIMX to R2 draft!
                click("opt-settings")
                waitForIdle()
                fieldByLabel("KFLDIMX Overhead (%)").performTextReplacement("15")
                waitForIdle()
                waitUntil(timeoutMillis = WAIT_MS) { "kfldimx" in offeredExports() }
                for (key in offeredExports()) if (key != "kfldimx") uncheckExport(key)
                assertEquals(OptimizerW9.written(1), exportSelected(1, draftNumber = 2), "R2 Optimizer KFLDIMX export")
                r2KfldimxAfterOpt = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFLDIMX, "KFLDIMX after Opt")
                assertTrue(
                    r2KfldimxAfterOpt.zAxis.all { row -> row.all { it in 0.0..100.5 } },
                    "R2 Optimizer KFLDIMX duty cells must stay within [0, 100]%"
                )

                // ── R2 Step 15: Tools -> Axis Rescaler 404E 260%->480% Load & 7000->8800 RPM Extrapolation ─
                openSection("Tools")
                openView("Axis Rescaler")
                typeInto("axis-input-rows", "4")
                typeInto("axis-input-cols", "4")
                typeInto("axis-output-rows", "4")
                typeInto("axis-output-cols", "4")
                val inX = listOf("80", "140", "200", "260")
                val inY = listOf("2500", "4000", "5500", "7000")
                val outX = listOf("120", "240", "360", "480")
                val outY = listOf("3000", "5000", "7000", "8800")
                for (i in 0..3) {
                    editCell("axis-input-x_cell_0_$i", inX[i])
                    editCell("axis-input-y_cell_0_$i", inY[i])
                    editCell("axis-output-x_cell_0_$i", outX[i])
                    editCell("axis-output-y_cell_0_$i", outY[i])
                }
                for (r in 0..3) for (c in 0..3) {
                    val v = 20.0 + r * 5.0 + c * 8.0
                    editCell("axis-input-map-cell-$r-$c", String.format(java.util.Locale.ROOT, "%.1f", v))
                }
                click("axis-extrapolate-switch")
                click("axis-extrapolate-cap-checkbox") // Uncheck cap -> LINEAR_UNBOUNDED
                click("axis-rescale")
                waitForTag("axis-extrapolate-message")
                val rescaledGrid = grid("axis-output-map", 4, 4)
                val topRow = rescaledGrid[3].map { it.toDouble() }
                assertTrue(
                    topRow[3] > topRow[2] && topRow[2] > topRow[1] && topRow[1] > topRow[0],
                    "Balazs 900 HP Axis Rescaler must extrapolate monotonically past 260%->480% (not flat-clamp): $topRow"
                )

                // ── R2 Step 16: Simulate (Digital Twin: Stock R0 vs 900 HP R2 calibrated on DS1 logs!) ─
                openSection("Simulate")
                waitUntil(timeoutMillis = 60_000L) { exists("sim-kpi-boost") }
                // Switch Base BIN picker to Stock R0 so we compare full Stock R0 -> 900 HP R2!
                click("sim-base-picker")
                // The logs line under the bar also opens a dialog and names a revision: pick the menu item, not it.
                onNode(hasText("Rev. 0", substring = true) and hasClickAction() and !hasTestTag("tool-logs-label")).performClick()
                waitForIdle()
                waitUntil(timeoutMillis = 60_000L) {
                    exists("sim-plant-status") && textUnder("sim-plant-status").contains("Boost RMSE") &&
                        exists("sim-changed-maps") && textUnder("sim-changed-maps").contains("KFMIOP")
                }
                val plantBadge = textUnder("sim-plant-status")
                assertTrue(plantBadge.contains("Boost RMSE"), "Simulate must calibrate from R0 DS1 logs, got: $plantBadge")
                val changedMapsText = textUnder("sim-changed-maps")
                for (expectedMap in listOf("KRKTE_PFI", "KRKTE_GDI", "KFMIOP", "KFMIRL", "KFZW", "KFLDRL", "KFLDIMX")) {
                    assertTrue(
                        changedMapsText.contains(expectedMap),
                        "Simulate diff must detect $expectedMap change in 900 HP R2 build, got: $changedMapsText"
                    )
                }
                assertChartHasData("sim-chart-boost")
                assertChartHasData("sim-chart-load")
                click("sim-tab-1")
                assertChartHasData("sim-chart-stft")
                click("sim-tab-2")
                assertChartHasData("sim-chart-dyno")
                click("sim-tab-3")
                assertChartHasData("sim-chart-timing")
                typeInto("sim-iat-input", "40")
                click("sim-gear-4")
                waitUntil(timeoutMillis = 30_000L) { exists("sim-kpi-dyno") }

                // ── R2 Step 17: Finish R2 & Freeze ───────────────────────────────
                click("draft-finish")
                waitForTag("draft-finish-name")
                typeInto("draft-finish-name", "900HP RS3 E85 Full Build")
                click("draft-finish-confirm")
                waitForTag("draft-bar")

                val finishedR2 = store.revisionBin(carId, 2)
                assertTrue(finishedR2.isFile, "Finished R2.bin must exist")
                r2FinishedBytes = finishedR2.readBytes()
                assertContentEquals(stockBytes, r0.readBytes(), "R0 stock untouched after R2 finish")
                assertContentEquals(r1FinishedBytes, store.revisionBin(carId, 1).readBytes(), "Finished R1 immutable")
            }
        }

        // =================================================================
        // PHASE 3: Full App Restart & Complete Cross-Map Disk Integrity Check
        // =================================================================
        val restartedStore = restart(storeRoot)
        val persistedR2 = restartedStore.revisionBin(carId, 2)
        assertContentEquals(stockBytes, restartedStore.revisionBin(carId, 0).readBytes(), "R0 untouched after restart")
        assertContentEquals(r1FinishedBytes, restartedStore.revisionBin(carId, 1).readBytes(), "R1 untouched after restart")
        assertContentEquals(r2FinishedBytes, persistedR2.readBytes(), "R2 survives restart byte-for-byte")

        // Independently re-parse EVERY written map from persisted R2.bin and verify ZERO cross-map clobber!
        val finalDiskMaps = parseFromDisk(persistedR2, defs)
        assertEquals(expectedPfi900Hp, findDiskMap(finalDiskMaps, CalibrationMapSlot.KRKTE_PFI, "Final KRKTE_PFI").zAxis[0][0], 0.00015, "Final KRKTE_PFI intact")
        assertEquals(expectedGdi900Hp, findDiskMap(finalDiskMaps, CalibrationMapSlot.KRKTE_GDI, "Final KRKTE_GDI").zAxis[0][0], 0.00015, "Final KRKTE_GDI intact")
        val finalRkw = FuelTrimBulkApply.enumerateRkwTables(finalDiskMaps)
        assertEquals(FuelTrimW3.RKW_TABLES, finalRkw.size, "All 63 rk_w tables intact after restart")
        for (entry in finalRkw) {
            val expected = assertNotNull(r2RkwSnapshots[entry.tableDefinition.tableName], "Missing snapshot for ${entry.tableDefinition.tableName}")
            assertMapClose("Final rk_w ${entry.tableDefinition.tableName}", expected, entry.map, 0.001)
        }
        assertMapClose("Final KFLMIOP", r2KflmiopWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFMIOP, "KFLMIOP"), 0.1)
        assertMapClose("Final KFLMIRL", r2KflmirlWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFMIRL, "KFLMIRL"), 0.1)
        assertMapClose("Final KFZWOP", r2KfzwopWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFZWOP, "KFZWOP"), 0.8)
        assertMapClose("Final KFZW", r2KfzwWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFZW, "KFZW"), 0.8)
        assertMapClose("Final KFLDRL", r2KfldrlWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFLDRL, "KFLDRL"), 0.1)
        assertMapClose("Final KFLDIMX", r2KfldimxAfterOpt, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFLDIMX, "KFLDIMX"), 0.1)

        // Restart UI and confirm R2 reloads read-only with 5200/5200 mbar KFLMIOP & 2000cc PFI / 650cc GDI!
        app(FakeFileChooser(), window = WINDOW) {
            awaitMapParsed { it.any { (d, _) -> d.tableName == "KFLMIOP" || d.tableName.contains("Opt eng tq") } }
            openStep(CalibrationStepId.INJECTORS, "Fueling")
            onNode(hasText("Write KRKATE") and hasClickAction()).assertIsNotEnabled()
            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            assertEquals(listOf("5200", "5200"), analyzedPressures(), "900 HP 5200/5200 mbar KFLMIOP survives restart")
        }
    }

    private fun assertMapClose(name: String, expected: Map3d, actual: Map3d, tol: Double) {
        assertEquals(expected.xAxis.size, actual.xAxis.size, "$name xAxis length")
        assertEquals(expected.yAxis.size, actual.yAxis.size, "$name yAxis length")
        for (i in expected.xAxis.indices) {
            assertEquals(expected.xAxis[i], actual.xAxis[i], maxOf(tol, 0.5), "$name xAxis[$i]")
        }
        for (i in expected.yAxis.indices) {
            assertEquals(expected.yAxis[i], actual.yAxis[i], maxOf(tol, 1.0), "$name yAxis[$i]")
        }
        assertEquals(expected.zAxis.size, actual.zAxis.size, "$name zAxis rows")
        for (r in expected.zAxis.indices) {
            assertEquals(expected.zAxis[r].size, actual.zAxis[r].size, "$name zAxis[$r] cols")
            for (c in expected.zAxis[r].indices) {
                assertEquals(expected.zAxis[r][c], actual.zAxis[r][c], tol, "$name z[$r][$c]")
            }
        }
    }
}
