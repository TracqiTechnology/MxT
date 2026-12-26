package replay

import androidx.compose.ui.test.hasAnyAncestor
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.bandWriteButton
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.ProjectStore
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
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
import replay.RevisionLogsInteractions.awaitSettledControl
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.reloadTool
import replay.RevisionLogsInteractions.toolLogsLabel
import replay.TunerSession404e.analyzedPressures
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.headers
import replay.TunerSession404e.listedSharers
import replay.TunerSession404e.textUnder
import support.OpenLoopPair
import ui.components.ChartSeriesKey
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Complete Stock -> 900 HP full-build end-to-end Compose UI replay test for **ME7 (B5 S4 551M 16-bit KFZW)**.
 *
 * Exercises EVERY SINGLE calibration, optimization, tool, and simulation screen sequentially on ONE
 * evolving car across multiple revisions (`R0 Stock -> R1 Stage 2 -> R2 900 HP E85 Full Build`),
 * importing multiple real ME7Logger & Zeitronix wideband logs, modifying BOTH table Z-cells AND
 * X/Y axis breakpoints across wide 900 HP ranges, writing every single map to disk, verifying
 * independent disk round-trips after every step, checking zero cross-map corruption, finishing both
 * revisions, and surviving a full app restart from disk.
 *
 * Uses ONLY public fixtures under `example/me7/`.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@Tag("replay-windows")
class Me7StockTo900HpReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)

        // Independent ME7 FR formula: KRKTE = rho_air * V_cyl / (100 * 1.6667e-5 * AFR * Q_inj * rho_fuel)
        // V_cyl = 2.7 / 6 = 0.45 dm^3, rho_air = 1.2929 g/dm^3
        fun frKrkte(injCc: Double, afr: Double, fuelDensity: Double): Double =
            (1.2929 * 0.45) / (100.0 * 1.6667e-5 * afr * injCc * fuelDensity)
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun parseFromDisk(binFile: File, defs: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        FileInputStream(binFile).use { BinParser.parseToList(it, defs) }

    private fun findDiskMap(
        diskMaps: List<Pair<TableDefinition, Map3d>>,
        slot: CalibrationMapSlot,
        label: String
    ): Map3d = projectFixture!!.storeCalibration.findMapByStorageKey(slot.storageKey, diskMaps)?.second
        ?: fail("Expected $label in reparsed BIN on disk")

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

    /** One click on "Configure Filter" of the open Closed Loop tab, then the dialog's fields. */
    private fun SkikoComposeUiTest.openClosedLoopFilter() {
        // The tab shows "Loading log n of 4…" and a progress bar in the row of the button while the four logs are read,
        // and the button moves when that ends (#362): the click is made on the settled tab.
        runCatching { onNodeWithTag("cl-configure-filter").performScrollTo() }
        awaitSettledControl("cl-configure-filter", noProgress = true)
        click("cl-configure-filter")
        waitForTag("cl-filter-tps")
    }

    /**
     * #362: the "Configure Filter" click on Closed Loop was lost after a four-log import. The tab shows "Loading log
     * n of 4…" and a progress bar in the same centred row as the button, so the button moves when the load ends.
     * This holds the app's real background work until the press lands on the button, lets it finish before the
     * release, and then runs the exact step of the long test ([openClosedLoopFilter]).
     */
    @Test
    fun replayRaceClosedLoopFilter() = closedLoopFilterRace(workFinishesBeforeTheClick = false)

    /** The control of [replayRaceClosedLoopFilter]: the same load finishes before anyone clicks, so the layout is still. */
    @Test
    fun replayRaceClosedLoopFilterSettledControl() = closedLoopFilterRace(workFinishesBeforeTheClick = true)

    private fun closedLoopFilterRace(workFinishesBeforeTheClick: Boolean) {
        val carDir = tempDir("mxt-me7-race-car")
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val logsDir = tempDir("mxt-me7-race-logs")
        val logMe7 = File(PROJECT_ROOT, "example/me7/logs/me7/me7logger.csv").copyTo(File(logsDir, "me7logger.csv"))
        val logWot1 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv").copyTo(File(logsDir, "log_typical_20180722_131032.csv"))
        val logWot2 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20190623_172212.csv").copyTo(File(logsDir, "log_typical_20190623_172212.csv"))
        val logWot3 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200922_105012.csv").copyTo(File(logsDir, "log_typical_20200922_105012.csv"))

        val dispatchers = support.GatedDispatchers(gateDefault = false)
        val gate = dispatchers.gate
        val probe = support.LostClickProbe(gate, "cl-configure-filter")
        fixtureDispatchers = dispatchers
        firstStart(tempDir("mxt-me7-race-store"))
        val chooser = FakeFileChooser()
        try {
            OptimizerW9Interactions.withDefaultParameters {
                app(chooser, window = WINDOW, pointer = probe.hooks) {
                    probe.scope = this
                    addCustomer("Race Build")
                    createCar(chooser, stockBin, "Race S4")
                    openSection("Setup")
                    awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null && projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null }
                    openStep(CalibrationStepId.CLOSED_LOOP)

                    // The four logs are imported for real; the parse the import starts is held until the click.
                    gate.hold()
                    gate.releaseAfter(15_000) // only so that a waiter that needs the result can finish: never what the red run relies on
                    importOnTool(chooser, listOf(logMe7, logWot1, logWot2, logWot3))
                    waitUntil(timeoutMillis = 60_000L) { toolLogsLabel() == "4 logs from Rev. 0" }
                    probe.note("before the click")
                    probe.arm()
                    if (workFinishesBeforeTheClick) {
                        gate.release()
                        gate.awaitQuiescent()
                        waitForIdle()
                    }
                    try {
                        openClosedLoopFilter()
                    } catch (e: Throwable) {
                        println("LOST CLICK TRACE (ME7 Configure Filter):\n${probe.dump()}")
                        throw e
                    }
                    probe.note("after the click")
                    println("CLICK TRACE (ME7 Configure Filter):\n${probe.dump()}")
                    if (!workFinishesBeforeTheClick) {
                        assertTrue(!gate.isHolding, "the load has finished by now")
                    }
                    typeInto("cl-filter-tps", "2.0")
                    typeInto("cl-filter-rpm", "1000")
                    typeInto("cl-filter-maxdt", "40")
                    click("cl-filter-apply")
                    waitUntil(timeoutMillis = WAIT_MS) { !exists("cl-filter-tps") }
                    waitUntil(timeoutMillis = 60_000L) {
                        onAllNodes(hasTestTag("cl-tab-2") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                    }
                }
            }
        } finally {
            gate.release()
        }
    }

    @Test
    fun `ME7 Stock to 900 HP complete multi-revision build exercises every calibration, optimizer, axis rescaler, and simulator step with full disk verification`() {
        val carDir = tempDir("mxt-me7-900hp-car")
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        val xdfCopy = xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val stockBytes = stockBin.readBytes()
        val (_, defs) = FileInputStream(xdfCopy).use { XdfParser.parseToList(it) }

        val logsDir = tempDir("mxt-me7-900hp-logs")
        val logMe7 = File(PROJECT_ROOT, "example/me7/logs/me7/me7logger.csv").copyTo(File(logsDir, "me7logger.csv"))
        val logOl = OpenLoopPair.ME7_LOG.copyTo(File(logsDir, OpenLoopPair.ME7_LOG.name))
        val logWot1 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv").copyTo(File(logsDir, "log_typical_20180722_131032.csv"))
        val logWot2 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20190623_172212.csv").copyTo(File(logsDir, "log_typical_20190623_172212.csv"))
        val logWot3 = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200922_105012.csv").copyTo(File(logsDir, "log_typical_20200922_105012.csv"))
        val logAfr = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv").copyTo(File(logsDir, "zeitronix.csv"))

        val storeRoot = tempDir("mxt-me7-900hp-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        lateinit var carId: String
        lateinit var r1FinishedBytes: ByteArray
        lateinit var r2FinishedBytes: ByteArray

        // Snapshots of every written R2 map for final cross-map & post-restart integrity checks
        lateinit var r2MlhfmWritten: Map3d
        lateinit var r2KfmiopWritten: Map3d
        lateinit var r2KfmirlWritten: Map3d
        lateinit var r2KfzwopWritten: Map3d
        lateinit var r2KfzwWritten: Map3d
        lateinit var r2KfvpdksdWritten: Map3d
        lateinit var r2WdkugdnWritten: Map3d
        lateinit var r2KfldrlWritten: Map3d
        lateinit var r2KfldimxAfterOpt: Map3d
        var r2KfurlAfterAlphaNOrOpt: Map3d? = null
        var r2KfpbrkAfterAlphaNOrOpt: Map3d? = null
        val expectedKrkte900Hp = frKrkte(injCc = 1700.0, afr = 9.8, fuelDensity = 0.785)

        OptimizerW9Interactions.withDefaultParameters {
            app(chooser, window = WINDOW) {
                addCustomer("900HP S4 Build")
                val car = createCar(chooser, stockBin, "B5 S4 900HP")
                carId = car.id
                val r0 = store.revisionBin(carId, 0)
                assertNotWritable(r0)
                assertContentEquals(stockBytes, r0.readBytes(), "R0 starts byte-identical to stock")

                // Apply MBox profile & assign stock DAMOS #192 KFURL/KFPRG + 16-bit KFZW
                openSection("Setup")
                awaitMapParsed {
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.MLHFM) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFVPDKSD) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.WDKUGDN) != null
                }
                assignStockKfurlAndKfprg()
                // Ensure 16-bit load KFZW is selected (this BIN is the 16-bit KFZW build)
                val kfzw16 = projectFixture!!.tables.firstOrNull { (d, _) ->
                    d.tableName == "KFZW" && d.tableDescription.contains("16 bit", ignoreCase = true)
                }?.first
                if (kfzw16 != null) projectFixture!!.selectMap(CalibrationMapSlot.KFZW, kfzw16)

                // =================================================================
                // PHASE 1: R0 Stock -> Draft R1 (Stage 2 ~550 HP: 850cc, 3400 mbar,
                //          multi-log Closed Loop + Open Loop Zeitronix MAF remap)
                // =================================================================
                openStep(CalibrationStepId.INJECTORS)
                waitForTag("draft-bar")
                click("draft-create")
                waitForTag("draft-banner")
                assertTrue(text("draft-banner-summary").startsWith("Rev. 1 DRAFT · From Rev. 0"))
                val r1 = draftBin(store, carId, 1)
                waitUntil(timeoutMillis = WAIT_MS) {
                    ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile &&
                        projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null
                }

                // ── R1 Step 1a: Fueling KRKTE (Stock 349cc -> 850cc pump gas) ────
                openStep(CalibrationStepId.INJECTORS)
                InjectionW7.run { fieldHolding("349.0") }.performScrollTo().performTextReplacement("850")
                waitForIdle()
                val r1KrkteFr = frKrkte(injCc = 850.0, afr = 14.7, fuelDensity = 0.70)
                assertEquals(r1KrkteFr, text("krkte-result").toDouble(), 0.0003, "R1 850cc KRKTE vs FR")
                safeClickText("Write KRKTE to Rev. 1")
                safeClickText("Yes")
                assertEquals("Written successfully", tagText("krkte-write-status"), "R1 KRKTE write status")
                val diskKrkteR1 = findDiskMap(parseFromDisk(r1, defs), CalibrationMapSlot.KRKTE, "KRKTE R1").zAxis[0][0]
                assertEquals(r1KrkteFr, diskKrkteR1, 0.0002, "R1 KRKTE round-trip on disk")

                // ── R1 Step 1b: Fueling -> Injector Scaling sub-tab (TVUB + Pressure) ─
                openView("Injector Scaling")
                InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("349")
                InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("850")
                InjectionW7.run { field("Fuel Pressure (bar, gauge)", 1) }.performScrollTo().performTextReplacement("4.0")
                InjectionW7.run { field("Dead Time @ 14V (ms)", 1) }.performScrollTo().performTextReplacement("0.85")
                InjectionW7.run { field("TVUB Voltage Table (optional)", 0) }.performScrollTo()
                    .performTextReplacement("6.0:2.8, 8.0:1.9, 10.0:1.3, 12.0:1.0, 14.0:0.85, 16.0:0.7")
                safeClickText("Calculate")
                waitUntil(timeoutMillis = WAIT_MS) {
                    runCatching { onNodeWithText("KRKTE Scaling Result").assertExists() }.isSuccess
                }
                openView("KRKTE")

                // ── R1 Step 2: Closed Loop MLHFM across 4 real ME7 logs + filter + poly fit ─
                openStep(CalibrationStepId.CLOSED_LOOP)
                importOnTool(chooser, listOf(logMe7, logWot1, logWot2, logWot3))
                waitUntil(timeoutMillis = 60_000L) { toolLogsLabel() == "4 logs from Rev. 0" }

                openClosedLoopFilter()
                typeInto("cl-filter-tps", "2.0")
                typeInto("cl-filter-rpm", "1000")
                typeInto("cl-filter-maxdt", "40")
                click("cl-filter-apply")

                // Wait for 4-log background parse to finish, then open Correction -> MLHFM sub-tab, fit degree 6, and write!
                waitUntil(timeoutMillis = 60_000L) {
                    onAllNodes(hasTestTag("cl-tab-2") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                click("cl-tab-2")
                if (!exists("cl-poly-degree")) {
                    onAllNodes(hasText("MLHFM") and hasClickAction())[1].performClick()
                    waitForIdle()
                }
                waitForTag("cl-poly-degree")
                typeInto("cl-poly-degree", "6")
                click("cl-fit-mlhfm")
                val mlhfmBeforeCl = findDiskMap(parseFromDisk(r1, defs), CalibrationMapSlot.MLHFM, "MLHFM before CL")
                click("cl-correction-write")
                click("cl-write-confirm-yes")
                waitUntil(timeoutMillis = WAIT_MS) {
                    exists("mlhfm-write-status") && tagText("mlhfm-write-status") == "Written successfully"
                }
                val mlhfmAfterCl = findDiskMap(parseFromDisk(r1, defs), CalibrationMapSlot.MLHFM, "MLHFM after CL")
                assertTrue(
                    mlhfmAfterCl.zAxis.indices.any { abs(mlhfmAfterCl.zAxis[it][0] - mlhfmBeforeCl.zAxis[it][0]) > 0.1 },
                    "4-log Closed Loop MLHFM write must update MLHFM bins on disk"
                )
                assertTrue(
                    mlhfmAfterCl.zAxis.all { it[0].isFinite() && it[0] >= 0.0 },
                    "Closed Loop MLHFM on disk must remain finite & non-negative"
                )

                // ── R1 Step 3: Open Loop MLHFM + Zeitronix wideband chained ON TOP of Closed Loop ─
                openStep(CalibrationStepId.OPEN_LOOP)
                // The pair arrives next to the four Closed Loop logs, none of which was recorded with the Zeitronix export.
                importOnTool(chooser, listOf(logOl, logAfr), prefix = "tool-logs-afr")
                waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel() == "5 logs from Rev. 0" }
                waitUntil(timeoutMillis = WAIT_MS) { toolLogsLabel("tool-logs-afr") == "1 log from Rev. 0" }

                click("ol-configure-filter")
                waitForTag("ol-filter-tps")
                typeInto("ol-filter-tps", "75")
                typeInto("ol-filter-rpm", "2000")
                click("ol-filter-apply")

                openMlhfmTab("ol-tab-1")
                click("ol-mlhfm-write")
                waitUntil(timeoutMillis = WAIT_MS) {
                    exists("ol-mlhfm-write-status") && tagText("ol-mlhfm-write-status") == "Written successfully"
                }
                val mlhfmAfterOl = findDiskMap(parseFromDisk(r1, defs), CalibrationMapSlot.MLHFM, "MLHFM after OL")
                assertTrue(
                    mlhfmAfterOl.zAxis.indices.any { abs(mlhfmAfterOl.zAxis[it][0] - mlhfmAfterCl.zAxis[it][0]) > 0.1 },
                    "Open Loop + Zeitronix MLHFM write must update high-voltage MAF curve on top of Closed Loop"
                )
                r2MlhfmWritten = mlhfmAfterOl

                // ── R1 Step 4: KFMIOP Stage 2 (3400/3000 mbar + RPM 7200) ────────
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3400")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("3000")
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_15", "7200")
                clickWrite("kfmiop-write-button")
                assertEquals(listOf("KFMDS", "KFZWOP", "KFZWOP2"), listedSharers().sorted())
                confirm("Write anyway")
                assertEquals("Written successfully", textUnder("kfmiop-write-status"))
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    iop != null && abs(iop.yAxis[15] - 7200.0) < 0.5 && iop.xAxis[10] > 270.0
                }

                // ── R1 Step 5: KFMIRL came with it ───────────────────────────────
                assertKfmirlFollows()
                awaitMapParsed {
                    val irl = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.second
                    irl != null && irl.zAxis[15][11] > 260.0
                }

                // ── Finish R1 (Stage 2 550HP) ────────────────────────────────────
                click("draft-finish")
                waitForTag("draft-finish-name")
                typeInto("draft-finish-name", "Stage 2 550HP")
                click("draft-finish-confirm")
                waitForTag("draft-bar")
                r1FinishedBytes = store.revisionBin(carId, 1).readBytes()
                assertContentEquals(stockBytes, r0.readBytes(), "R0 stock untouched after R1 finish")

                // =================================================================
                // PHASE 2: R1 -> Draft R2 (FULL 900 HP E85 BUILD)
                //   1700cc E85 injectors, 4500/4200 mbar 4.5-bar MAP, 7600 RPM,
                //   380%+ 16-bit KFZW stretch + high-boost timing retard,
                //   KFMIOP/KFMIRL/KFZWOP/KFZW axis + cell edits, KFVPDKSD/E,
                //   WDKUGDN, VE Model, LDRPID, Optimizer, Axis Rescaler,
                //   and Digital Twin Simulate!
                // =================================================================
                click("draft-create")
                waitForTag("draft-banner")
                assertTrue(text("draft-banner-summary").startsWith("Rev. 2 DRAFT · From Rev. 1"))
                val r2 = draftBin(store, carId, 2)
                waitUntil(timeoutMillis = WAIT_MS) {
                    ReplayHarness.mapSource()?.value?.canonicalFile == r2.canonicalFile &&
                        projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null
                }

                // ── R2 Step 6a: Fueling KRKTE -> 1700 cc/min E85 (AFR 9.8, 0.785 g/cc) ─
                openStep(CalibrationStepId.INJECTORS)
                InjectionW7.run { fieldHolding("14.7") }.performScrollTo().performTextReplacement("9.8")
                InjectionW7.run { fieldHolding("0.7") }.performScrollTo().performTextReplacement("0.785")
                InjectionW7.run { fieldHolding("850.0") }.performScrollTo().performTextReplacement("1700")
                waitForIdle()
                assertEquals(expectedKrkte900Hp, text("krkte-result").toDouble(), 0.0003, "R2 1700cc E85 KRKTE vs FR")
                safeClickText("Write KRKTE to Rev. 2")
                safeClickText("Yes")
                assertEquals("Written successfully", tagText("krkte-write-status"), "R2 KRKTE write status")
                val diskKrkteR2 = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KRKTE, "KRKTE R2").zAxis[0][0]
                assertEquals(expectedKrkte900Hp, diskKrkteR2, 0.0002, "R2 900HP E85 KRKTE round-trip on disk")

                // ── R2 Step 6b: Injector Scaling 900 HP check (349 -> 1700cc @ 4.5 bar) ─
                openView("Injector Scaling")
                InjectionW7.run { field("Flow Rate (cc/min)", 0) }.performScrollTo().performTextReplacement("349")
                InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("1700")
                InjectionW7.run { field("Fuel Pressure (bar, gauge)", 1) }.performScrollTo().performTextReplacement("4.5")
                InjectionW7.run { field("Dead Time @ 14V (ms)", 1) }.performScrollTo().performTextReplacement("1.15")
                safeClickText("Calculate")
                waitUntil(timeoutMillis = WAIT_MS) {
                    runCatching { onNodeWithText("KRKTE Scaling Result").assertExists() }.isSuccess
                }
                openView("KRKTE")

                // ── R2 Step 7: PLSOL multi-log auto-fill + extreme 900 HP sweep ──
                openStep(CalibrationStepId.BOOST_REQUEST)
                waitUntil(timeoutMillis = WAIT_MS) { InjectionW7.run { chartSeries() }.isNotEmpty() }
                val plsolSeries = InjectionW7.run { chartSeries() }
                assertTrue(plsolSeries.any { it.points.size >= 8 }, "PLSOL must plot boost request curve")

                // ── R2 Step 8: KFMIOP 900 HP 4.5-bar MAP (4500/4200 mbar + 7000/7600 RPM) ─
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("4500")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("4200")
                waitForIdle()
                editCell("kfmiop-output-y_cell_0_14", "7000")
                editCell("kfmiop-output-y_cell_0_15", "7600")
                clickWrite("kfmiop-write-button")
                assertEquals(listOf("KFMDS", "KFZWOP", "KFZWOP2"), listedSharers().sorted())
                confirm("Write anyway")
                assertEquals("Written successfully", textUnder("kfmiop-write-status"), "R2 900HP KFMIOP status")
                r2KfmiopWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFMIOP, "KFMIOP R2")
                assertEquals(7000.0, r2KfmiopWritten.yAxis[14], 1.0, "R2 KFMIOP RPM[14]=7000 on disk")
                assertEquals(7600.0, r2KfmiopWritten.yAxis[15], 1.0, "R2 KFMIOP RPM[15]=7600 on disk")
                assertTrue(r2KfmiopWritten.xAxis[10] > 370.0, "R2 4500/4200 mbar KFMIOP max load must exceed 370%, got ${r2KfmiopWritten.xAxis[10]}")
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    iop != null && abs(iop.yAxis[15] - 7600.0) < 1.0 && iop.xAxis[10] > 370.0
                }
                assertEquals(listOf("4500", "4200"), analyzedPressures(), "R2 KFMIOP analyzed pressures on 4.5-bar MAP")

                // ── R2 Step 9: KFMIRL came with the KFMIOP write; one load request typed in, and KFMIRL written alone ─
                assertKfmirlFollows()
                click("kfmiop-keep")
                assertEquals("7600", textUnder("kfmirl-output-y_cell_0_15").toDouble().toInt().toString(), "KFMIRL takes KFMIOP's 7600 rpm")
                val peakLoadBeforeEdit = grid("kfmirl-calculated", 16, 12)[15][11].toDouble()
                editCell("kfmirl-calculated-cell-15-11", "390")
                val peakLoadAfterEdit = grid("kfmirl-calculated", 16, 12)[15][11].toDouble()
                assertEquals(390.0, peakLoadAfterEdit, "typed over $peakLoadBeforeEdit")
                clickWrite("kfmiop-write-button")
                confirm("Yes")
                assertEquals("Written successfully", textUnder("kfmiop-write-status"), "R2 900HP KFMIRL status")
                r2KfmirlWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFMIRL, "KFMIRL R2")
                assertEquals(7600.0, r2KfmirlWritten.yAxis[15], 1.0, "R2 KFMIRL edited RPM[15]=7600 on disk")
                assertEquals(peakLoadAfterEdit, r2KfmirlWritten.zAxis[15][11], 0.15, "R2 900HP KFMIRL peak load on disk must match recalculated UI cell")
                awaitMapParsed {
                    val irl = projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)?.second
                    irl != null && abs(irl.yAxis[15] - 7600.0) < 1.0 && abs(irl.zAxis[15][11] - peakLoadAfterEdit) < 0.15
                }

                // ── R2 Step 10: KFZWOP 900 HP axis sync + high-load MBT cell edit + write ─
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                // Edit a top-load MBT timing cell and write KFZWOP cleanly!
                val origZwopCell = grid("kfzwop-calculated", 16, 11)[15][10].toDouble()
                val editedZwopVal = (origZwopCell - 3.0).coerceAtLeast(10.0)
                editCell("kfzwop-calculated-cell-15-10", String.format(java.util.Locale.ROOT, "%.2f", editedZwopVal))
                clickWrite("kfzwop-write-button")
                // Shared X/Y axes were already updated by Step 8 KFMIOP, so editing only Z-cells has no axis impact -> "Yes"
                confirm("Yes")
                assertEquals("Written successfully", textUnder("kfzwop-write-status"), "R2 900HP KFZWOP status")
                r2KfzwopWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFZWOP, "KFZWOP R2")
                assertEquals(7600.0, r2KfzwopWritten.yAxis[15], 1.0, "R2 KFZWOP RPM[15]=7600 on disk")
                assertTrue(r2KfzwopWritten.xAxis[10] > 370.0, "R2 KFZWOP load[10]>370% on disk")
                assertEquals(editedZwopVal, r2KfzwopWritten.zAxis[15][10], 0.8, "R2 KFZWOP edited timing cell[15][10] on disk")

                // ── R2 Step 11: 16-bit KFZW 900 HP Load (390%) & RPM (7600) Stretch + Safe E85 High-Load Slope ─
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                click("kfzw-sync-x-apply")
                click("kfzw-sync-y-apply")
                // Stretch the top 16-bit load breakpoint to 390% and type the timing the top two breakpoints get there.
                editCell("kfzw-input-x_cell_0_11", "390.0")
                editCell("kfzw-calculated-cell-13-10", "6.75")
                editCell("kfzw-calculated-cell-13-11", "-0.75")
                editCell("kfzw-calculated-cell-15-10", "9.00")
                editCell("kfzw-calculated-cell-15-11", "1.50")
                clickWrite("kfzw-write-button")
                confirm("Write anyway")
                assertEquals("Written successfully", textUnder("kfzw-write-status"), "R2 16-bit KFZW write status")
                r2KfzwWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFZW, "KFZW 16-bit R2")
                assertEquals(390.0, r2KfzwWritten.xAxis[11], 0.5, "R2 16-bit KFZW load[11]=390% on disk")
                assertEquals(7600.0, r2KfzwWritten.yAxis[15], 45.0, "R2 16-bit KFZW RPM[15]~7600 on disk")
                assertEquals(listOf(6.75, -0.75), r2KfzwWritten.zAxis[13].takeLast(2), "R2 KFZW row 13 on disk is what was typed")
                // Not typed. The file's last speed row ends in raw 3 and -2 (x0.75) at 168.0 and 191.2 %: 2.25 to -1.5 degrees over 23.2 %
                // comes to about -33.6 at 390 %, and MxT doesn't stretch timing below -13.5.
                assertEquals(-13.5, r2KfzwWritten.zAxis[14][11], "R2 KFZW 7000 RPM cell[14][11] on disk")
                assertEquals(listOf(9.0, 1.5), r2KfzwWritten.zAxis[15].takeLast(2), "R2 KFZW row 15 on disk is what was typed")

                // ── R2 Step 12: KFVPDKSD/E multi-log + high-boost write (shared KFVPDKSE) ─
                openStep(CalibrationStepId.THROTTLE_HANDOFF)
                onNodeWithTag("kfvpdksd-pill-primary").performClick()
                waitForIdle()
                keepOnly(logMe7.name, logWot2.name, logWot3.name)
                waitUntil(timeoutMillis = 60_000L) { exists("kfvpdksd-calculated-cell-11-11") }
                safeClickText("Write KFVPDKSD to Rev. 2")
                assertEquals("• KFVPDKSE", tagText("shared-axis-affected-list"), "R2 KFVPDKSE listed as sharer")
                confirm("Write anyway")
                assertEquals("Written successfully", tagText("kfvpdksd-write-status"), "R2 KFVPDKSD status")
                r2KfvpdksdWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFVPDKSD, "KFVPDKSD R2")
                assertTrue(r2KfvpdksdWritten.xAxis.last() > 2.5, "R2 KFVPDKSD pressure ratio axis scaled for 34+ PSI boost")

                // ── R2 Step 13a: WDKUGDN multi-log write ─────────────────────────
                openStep(CalibrationStepId.ALPHA_N)
                waitForTag("wdkugdn-calculated-cell-0-0")
                clickWriteAndConfirm("Write WDKUGDN to Rev. 2", "Are you sure you want to write WDKUGDN to the binary?")
                assertEquals("Written successfully", tagText("wdkugdn-write-status"), "R2 WDKUGDN status")
                r2WdkugdnWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.WDKUGDN, "WDKUGDN R2")

                // ── R2 Step 13b: VE Model (KFURL, KFPRG and KFPBRK in one write) ──
                openStep(CalibrationStepId.VE_MODEL)
                keepOnly(logMe7.name, logWot1.name)
                waitUntil(timeoutMillis = 60_000L) { exists("vemodel-heatmap") && !exists("vemodel-loading") }
                if (onAllNodes(bandWriteButton("vemodel-write-band") and isEnabled()).fetchSemanticsNodes().isNotEmpty()) {
                    val beforeVe = parseFromDisk(r2, defs)
                    clickBandWrite("vemodel-write-band")
                    safeClickText("Yes")
                    waitUntil(timeoutMillis = WAIT_MS) {
                        onAllNodes(hasText("Written successfully") and hasAnyAncestor(hasTestTag("vemodel-write-band")))
                            .fetchSemanticsNodes().isNotEmpty()
                    }
                    val afterVe = parseFromDisk(r2, defs)
                    fun written(slot: CalibrationMapSlot): Map3d? = findDiskMap(afterVe, slot, "$slot R2").takeIf { now ->
                        !now.zAxis.contentDeepEquals(findDiskMap(beforeVe, slot, "$slot before VE Model").zAxis)
                    }
                    r2KfurlAfterAlphaNOrOpt = written(CalibrationMapSlot.KFURL)
                    r2KfpbrkAfterAlphaNOrOpt = written(CalibrationMapSlot.KFPBRK)
                }

                // ── R2 Step 14: LDRPID multi-log (KFLDRL + KFLDIMX with rescaled x-axis + cell edit) ─
                openStep(CalibrationStepId.BOOST_CONTROL)
                keepOnly(logWot1.name, logWot3.name)
                waitUntil(timeoutMillis = 60_000L) { exists("ldrpid-nonlinear-cell-12-8") && cells("ldrpid-nonlinear", 16, 10)[12][8] != "0" }
                editCell("ldrpid-nonlinear-cell-12-8", "31.62")

                openView("KFLDRL")
                assertEquals("Written", writeLdrpidMap("KFLDRL"), "R2 LDRPID KFLDRL write status")
                r2KfldrlWritten = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFLDRL, "KFLDRL R2")

                awaitCleared()
                reloadTool()
                openView("Boost tables")
                waitUntil(timeoutMillis = 60_000L) { exists("ldrpid-nonlinear-cell-12-8") && cells("ldrpid-nonlinear", 16, 10)[12][8] != "0" }
                editCell("ldrpid-nonlinear-cell-12-8", "31.62")

                openView("KFLDIMX")
                assertEquals("Written", writeLdrpidMap("KFLDIMX"), "R2 LDRPID KFLDIMX write status")
                val imxAfterLdrpid = findDiskMap(parseFromDisk(r2, defs), CalibrationMapSlot.KFLDIMX, "KFLDIMX after LDRPID")
                assertTrue(imxAfterLdrpid.xAxis.last() > 900.0, "R2 KFLDIMX x-axis scaled for high boost")

                // ── R2 Step 15: Optimizer multi-log ALL 4 Links + Export ALL VE/Boost Maps ─
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                keepOnly(logWot1.name, logWot3.name)
                awaitAnalysis(1488)
                openView("Signal chain")
                for (link in listOf("TORQUE", "PLSOL", "BOOST", "VE")) {
                    selectLink(link)
                }
                val offered = offeredExports()
                assertTrue("kfldimx" in offered, "R2 Optimizer must offer KFLDIMX, got $offered")
                // Keep our 900 HP 4500-mbar KFMIOP/KFMIRL intact while exporting ALL VE/Boost maps offered!
                val preserve = setOf("kfmiop", "kfmirl")
                var exportCount = 0
                for (key in offered) {
                    if (key in preserve) uncheckExport(key) else exportCount++
                }
                assertTrue(exportCount >= 1, "Expected >= 1 VE/Boost Optimizer export")
                assertEquals(OptimizerW9.written(exportCount), exportSelected(exportCount, draftNumber = 2), "R2 Optimizer multi-map export")
                val diskAfterOpt = parseFromDisk(r2, defs)
                r2KfldimxAfterOpt = findDiskMap(diskAfterOpt, CalibrationMapSlot.KFLDIMX, "KFLDIMX after Optimizer")
                if ("kfurl" in offered) r2KfurlAfterAlphaNOrOpt = findDiskMap(diskAfterOpt, CalibrationMapSlot.KFURL, "KFURL after Opt")
                if ("kfpbrk" in offered) r2KfpbrkAfterAlphaNOrOpt = findDiskMap(diskAfterOpt, CalibrationMapSlot.KFPBRK, "KFPBRK after Opt")

                // ── R2 Step 16: Tools -> Axis Rescaler 900 HP Extrapolation Beyond Bounds ─
                openSection("Tools")
                openView("Axis Rescaler")
                typeInto("axis-input-rows", "4")
                typeInto("axis-input-cols", "4")
                typeInto("axis-output-rows", "4")
                typeInto("axis-output-cols", "4")
                val inX = listOf("50", "100", "150", "200")
                val inY = listOf("2000", "3500", "5000", "6500")
                val outX = listOf("100", "200", "300", "400")
                val outY = listOf("3000", "5000", "6500", "8000")
                for (i in 0..3) {
                    editCell("axis-input-x_cell_0_$i", inX[i])
                    editCell("axis-input-y_cell_0_$i", inY[i])
                    editCell("axis-output-x_cell_0_$i", outX[i])
                    editCell("axis-output-y_cell_0_$i", outY[i])
                }
                for (r in 0..3) for (c in 0..3) {
                    val v = 10.0 + r * 4.0 + c * 5.0
                    editCell("axis-input-map-cell-$r-$c", String.format(java.util.Locale.ROOT, "%.1f", v))
                }
                click("axis-extrapolate-switch")
                // Uncheck cap if checked so extrapolated cells step cleanly past input range
                click("axis-extrapolate-cap-checkbox")
                click("axis-rescale")
                val rescaledGrid = grid("axis-output-map", 4, 4)
                val topRow = rescaledGrid[3].map { it.toDouble() }
                assertTrue(
                    topRow[3] > topRow[2] && topRow[2] > topRow[1] && topRow[1] > topRow[0],
                    "900 HP Axis Rescaler must extrapolate monotonically past original axis bounds (not flat-clamp): $topRow"
                )

                // ── R2 Step 17: Simulate (R0 Stock vs R2 900 HP Build in Digital Twin!) ─
                openSection("Simulate")
                waitUntil(timeoutMillis = 60_000L) { exists("sim-kpi-boost") }
                // Switch Base BIN picker from R1 to Stock R0 so we diff the full Stock -> 900 HP build (incl. R1 MLHFM)!
                click("sim-base-picker")
                // The logs line under the bar also opens a dialog and names a revision: pick the menu item, not it.
                onNode(hasText("Rev. 0", substring = true) and hasClickAction() and !hasTestTag("tool-logs-label")).performClick()
                waitForIdle()
                waitUntil(timeoutMillis = 60_000L) {
                    exists("sim-changed-maps") && textUnder("sim-changed-maps").contains("MLHFM")
                }
                val plantBadge = textUnder("sim-plant-status")
                assertTrue(plantBadge.contains("Boost RMSE"), "Simulate must calibrate from R0 ME7 logs, got: $plantBadge")
                val changedMapsText = textUnder("sim-changed-maps")
                for (expectedMap in listOf("KRKTE", "MLHFM", "KFMIOP", "KFMIRL", "KFZW", "KFLDRL", "KFLDIMX")) {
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
                // Exercise What-If IAT input + 4th-gear pull toggle
                typeInto("sim-iat-input", "45")
                click("sim-gear-4")
                waitUntil(timeoutMillis = 30_000L) { exists("sim-kpi-dyno") }

                // ── R2 Step 18: Finish R2 & Freeze ───────────────────────────────
                click("draft-finish")
                waitForTag("draft-finish-name")
                typeInto("draft-finish-name", "900HP E85 Full Build")
                click("draft-finish-confirm")
                waitForTag("draft-bar")

                val finishedR2 = store.revisionBin(carId, 2)
                assertTrue(finishedR2.isFile, "Finished R2.bin must exist")
                r2FinishedBytes = finishedR2.readBytes()
                assertContentEquals(stockBytes, r0.readBytes(), "R0 stock must remain 100% untouched")
                assertContentEquals(r1FinishedBytes, store.revisionBin(carId, 1).readBytes(), "Finished R1 must remain 100% immutable")
            }
        }

        // =================================================================
        // PHASE 3: Full App Restart & Complete Cross-Map Disk Integrity Check
        // =================================================================
        val restartedStore = restart(storeRoot)
        val persistedR2File = restartedStore.revisionBin(carId, 2)
        assertContentEquals(stockBytes, restartedStore.revisionBin(carId, 0).readBytes(), "R0 untouched after restart")
        assertContentEquals(r1FinishedBytes, restartedStore.revisionBin(carId, 1).readBytes(), "R1 untouched after restart")
        assertContentEquals(r2FinishedBytes, persistedR2File.readBytes(), "R2 survives restart byte-for-byte")

        // Independently re-parse EVERY SINGLE written map from persisted R2.bin & verify ZERO cross-map clobber!
        val finalDiskMaps = parseFromDisk(persistedR2File, defs)
        assertEquals(expectedKrkte900Hp, findDiskMap(finalDiskMaps, CalibrationMapSlot.KRKTE, "KRKTE").zAxis[0][0], 0.0002, "Final KRKTE intact")
        assertMapClose("Final MLHFM", r2MlhfmWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.MLHFM, "MLHFM"), 0.15)
        assertMapClose("Final KFMIOP", r2KfmiopWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFMIOP, "KFMIOP"), 0.1)
        assertMapClose("Final KFMIRL", r2KfmirlWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFMIRL, "KFMIRL"), 0.1)
        assertMapClose("Final KFZWOP", r2KfzwopWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFZWOP, "KFZWOP"), 0.8)
        assertMapClose("Final KFZW 16-bit", r2KfzwWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFZW, "KFZW"), 0.8)
        assertMapClose("Final KFVPDKSD", r2KfvpdksdWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFVPDKSD, "KFVPDKSD"), 0.05)
        assertMapClose("Final WDKUGDN", r2WdkugdnWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.WDKUGDN, "WDKUGDN"), 0.1)
        assertMapClose("Final KFLDRL", r2KfldrlWritten, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFLDRL, "KFLDRL"), 0.1)
        assertMapClose("Final KFLDIMX", r2KfldimxAfterOpt, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFLDIMX, "KFLDIMX"), 0.1)
        r2KfurlAfterAlphaNOrOpt?.let { assertMapClose("Final KFURL", it, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFURL, "KFURL"), 0.002) }
        r2KfpbrkAfterAlphaNOrOpt?.let { assertMapClose("Final KFPBRK", it, findDiskMap(finalDiskMaps, CalibrationMapSlot.KFPBRK, "KFPBRK"), 0.005) }

        // Restart UI and confirm R2 reloads read-only with 900 HP 4500/4200 mbar KFMIOP & E85 KRKTE!
        app(FakeFileChooser(), window = WINDOW) {
            awaitMapParsed { it.any { (d, _) -> d.tableName == "KRKTE" } }
            openStep(CalibrationStepId.INJECTORS)
            onNode(hasText("Write KRKTE") and hasClickAction()).assertIsNotEnabled()
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            assertEquals(listOf("4500", "4200"), analyzedPressures(), "900 HP 4500/4200 mbar KFMIOP survives restart")
        }
    }

    private fun assertMapClose(name: String, expected: Map3d, actual: Map3d, tol: Double) {
        assertEquals(expected.xAxis.size, actual.xAxis.size, "$name xAxis length")
        assertEquals(expected.yAxis.size, actual.yAxis.size, "$name yAxis length")
        for (i in expected.xAxis.indices) {
            assertEquals(expected.xAxis[i], actual.xAxis[i], maxOf(tol, 0.5), "$name xAxis[$i]")
        }
        for (i in expected.yAxis.indices) {
            assertEquals(expected.yAxis[i], actual.yAxis[i], maxOf(tol, 45.0), "$name yAxis[$i]")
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
