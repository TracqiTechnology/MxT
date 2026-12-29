package replay

import replay.ComposeInteractions.setMe7MapRange
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.TunerSession404e.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.ChartSeriesKey
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end Compose UI replay and closed-loop write→re-simulate convergence tests
 * for the log-calibrated Engine & ECU Simulator ([ui.screens.simulator.SimulatorScreen]).
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class SimulatorScreenReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)
        val ME7_XDF = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val ME7_BIN = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        val ME7_LOG = File("example/me7/logs/me7/log_typical_20200922_105012.csv")
        val ME7_DRIVE_R0 = File("example/me7/logs/me7/log_typical_20190120_150427.csv")
        val ME7_DRIVE_R1 = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
        val ME7_WIDEBAND = File("example/me7/logs/ziet/zeitronix.csv")
        const val MED17_XDF_REL = "example/med17/404E/404E_normal.xdf"
        const val MED17_STOCK_REL = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val MED17_OTS2_REL = "example/med17/404E/ots/ots-stage-2.bin"
        const val MED17_LOG_REL = "example/med17/logs/stock-moderate/2023-05-19_21.31.12_log.csv"
        const val MED17_DS1_REL = "example/med17/404E/ots/ots-stage-2-980cc.bin"
        const val MED17_DS1_LOG_REL = "example/med17/logs/2025-01-21_16.24.32_log(1).csv"
    }

    private fun prepareMe7CarFiles(prefix: String): File {
        val dir = tempDir(prefix)
        ME7_XDF.copyTo(File(dir, ME7_XDF.name))
        return ME7_BIN.copyTo(File(dir, ME7_BIN.name))
    }

    /**
     * The BIN, asking for the load that the two drives' logs show in rlsol_w; the stock one asks for 137 % where they ran 230 %.
     * Raw words from the XDF: LDRXN's values at 0x1DCF4, KFMIOP's load axis at 0x162E8 and KFMIRL's values at 0x14BEE, all
     * little-endian with 0.0234375 % a step. Axis and values stretched alike keep the two torque maps each other's inverse.
     * KFLDHBN, 64 bytes at 0x19816 with 1/64 a step, goes to a pressure ratio of 3.5: the logs ask for up to 3.2 bar.
     * KFLDRL, 160 words at 0x1D7AE, goes to 0: ldtvm stays between 0 and 10 % in both logs.
     */
    private fun askForWhatTheDrivesRan(bin: File) {
        val bytes = ByteBuffer.wrap(bin.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        // at 1000, 1250, 1500, 1850, 2000, 2250, 2500, 3000, 3500, 4000, 4500, 5000, 5500, 5800, 6000 and 6700 rpm
        listOf(110, 120, 133, 146, 144, 141, 140, 160, 185, 220, 255, 260, 265, 263, 262, 261).forEachIndexed { i, load ->
            bytes.putShort(0x1DCF4 + 2 * i, (load / 0.0234375).toInt().toShort())
        }
        for ((address, words) in listOf(0x162E8 to 11, 0x14BEE to 16 * 12)) for (i in 0 until words) {
            val at = address + 2 * i
            bytes.putShort(at, ((bytes.getShort(at).toInt() and 0xFFFF) * 3 / 2).toShort())
        }
        for (i in 0 until 64) bytes.put(0x19816 + i, (3.5 * 64).toInt().toByte())
        for (i in 0 until 160) bytes.putShort(0x1D7AE + 2 * i, 0)
        bin.writeBytes(bytes.array())
    }

    private fun prepareMed17CarFiles(prefix: String): Pair<File, File> {
        val dir = tempDir(prefix)
        val xdf = PrivateTestData.file(MED17_XDF_REL)
        val stock = PrivateTestData.file(MED17_STOCK_REL)
        val ots2 = PrivateTestData.file(MED17_OTS2_REL)
        xdf.copyTo(File(dir, xdf.name))
        val stockCopy = stock.copyTo(File(dir, stock.name))
        val ots2Copy = ots2.copyTo(File(dir, ots2.name))
        return stockCopy to ots2Copy
    }

    private fun SkikoComposeUiTest.awaitTag(tag: String, timeoutMs: Long = WAIT_MS) {
        waitUntil(timeoutMillis = timeoutMs) {
            onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
    }

    private fun SkikoComposeUiTest.assertChartHasData(tag: String) {
        awaitTag(tag)
        val node = onNodeWithTag(tag).fetchSemanticsNode()
        fun findSeries(n: androidx.compose.ui.semantics.SemanticsNode): List<ui.components.ChartSeries>? {
            if (ChartSeriesKey in n.config) return n.config[ChartSeriesKey]
            for (child in n.children) {
                findSeries(child)?.let { return it }
            }
            return null
        }
        val series = findSeries(node)
        assertTrue(series != null && series.any { it.points.size >= 5 }, "Chart '$tag' should contain >= 5 plotted points")
    }

    // ── 1. ME7 Draft Edit -> Simulate UI Replay ──────────────────────────

    @Test
    fun `ME7 draft KFMIOP and KFMIRL edit shows changed maps, calibrated plant, all 4 tabs, and What-If reactivity`() {
        val store = firstStart()
        val bin = prepareMe7CarFiles("sim-me7")
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("SimME7")
            val car = createCar(chooser, bin, "ME7 S4")
            // Import real ME7 WOT log into R0 so plant calibrates from actual pulls
            projectFixture!!.logLibrary.import(car, 0, listOf(ME7_LOG))

            // Open Calibration, create Draft R1, edit KFMIOP, write to Draft
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
            click("draft-create")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            setMe7MapRange("2900")
            typeInto("kfmiop-target-boost-pressure", "2700")
            pressPageWrite()
            click("write-confirm-yes")
            waitUntil(timeoutMillis = WAIT_MS) {
                pageStatus().isNotEmpty()
            }

            // Now navigate to Simulate in the left rail!
            click("rail-sub-Simulate")
            awaitTag("sim-title")
            awaitTag("sim-kpi-boost", timeoutMs = 60_000)

            // 1) Plant badge reflects calibrated real ME7 pull
            val plantText = textUnder("sim-plant-status")
            assertTrue(plantText.contains("Boost RMSE"), "Expected calibrated ME7 plant RMSE badge, got: $plantText")

            // 2) Changed maps bar detects KFMIOP edit between R0 and Draft R1
            val diffText = textUnder("sim-changed-maps")
            assertTrue(diffText.contains("KFMIOP"), "Expected KFMIOP in changed maps diff, got: $diffText")

            // The pull leads, and the draft against the revision it came from is its prediction
            assertChartHasData("sim-chart-pull")
            awaitTag("sim-prediction")
            val predicted = textUnder("sim-prediction")
            assertTrue("Rev. 0" in predicted && "Draft" in predicted, "prediction columns: $predicted")
            assertTrue("Mean pressure error" in textUnder("sim-prediction-1"), predicted)

            // Under conditions the logs were not recorded in, the comparison stands but is no prediction
            typeInto("sim-iat-input", "60")
            waitUntil(timeoutMillis = WAIT_MS) { onAllNodesWithTag("sim-prediction").fetchSemanticsNodes().isEmpty() }
            assertChartHasData("sim-chart-pull")
            typeInto("sim-iat-input", "")
            awaitTag("sim-prediction", timeoutMs = 60_000)

            // 3) Tab 0 (Boost & Load) charts have plotted data
            assertChartHasData("sim-chart-boost")
            assertChartHasData("sim-chart-wgdc")
            assertChartHasData("sim-chart-load")

            // 4) Tab 1 (Fueling & Trims) + What-If injector swap reactivity
            click("sim-tab-1")
            assertChartHasData("sim-chart-stft")
            assertChartHasData("sim-chart-lambda")

            val fuelBefore = textUnder("sim-kpi-fuel")
            runCatching { onNodeWithTag("sim-inj-ratio-input").performScrollTo() }
            typeInto("sim-inj-ratio-input", "1.40")
            waitUntil(timeoutMillis = WAIT_MS) {
                textUnder("sim-kpi-fuel") != fuelBefore
            }
            val fuelAfter = textUnder("sim-kpi-fuel")
            assertTrue(
                fuelAfter.contains("-"),
                "Increasing physical injector flow ratio to 1.40 without KRKTE scaling must drive negative (rich) STFT, got: $fuelAfter"
            )

            // 5) Tab 2 (Virtual Dyno) + Gear selector switch
            click("sim-tab-2")
            assertChartHasData("sim-chart-dyno")
            typeInto("sim-inj-ratio-input", "1.00")
            awaitTag("sim-prediction", timeoutMs = 60_000)
            // The log was driven in 3rd: a pull in 4th is compared, but is no prediction.
            click("sim-gear-4")
            waitUntil(timeoutMillis = WAIT_MS) { onAllNodesWithTag("sim-prediction").fetchSemanticsNodes().isEmpty() }
            assertChartHasData("sim-chart-dyno")
            click("sim-gear-3")
            awaitTag("sim-prediction", timeoutMs = 60_000)

            // 6) Tab 3 (Timing & Knock Risk)
            click("sim-tab-3")
            assertChartHasData("sim-chart-timing")
            awaitTag("sim-knock-table")
        }
    }

    // ── 1b. The check on past revisions ──────────────────────────────────

    /**
     * R0 and R1 hold the example drives of January 2019 and December 2018, and R2, on the car, only the Zeitronix log of R1's
     * drive: R1's log stands in for the base's and still gets its lambda. Both were driven at 1.8 bar and 270 % load on a tune that asked for 2880 hPa, so the turbo is predicted, but the stock BIN asks for
     * 1550 hPa and 150 % at 5000 rpm: the simulator closes the throttle at that, 120 % under the logs.
     */
    @Test
    fun `ME7 car with pulls on two revisions shows how far off the simulator was on the later one`() {
        val store = firstStart()
        val bin = prepareMe7CarFiles("sim-me7-history").also(::askForWhatTheDrivesRan)
        val drives = listOf(ME7_DRIVE_R0, ME7_DRIVE_R1, ME7_WIDEBAND).onEach { assertTrue(it.isFile, "missing $it") }
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("SimHistory")
            val car = createCar(chooser, bin, "ME7 S4")
            store.importRevision(car.id, bin, "December", flashedOn = null, onTheCar = false)
            store.importRevision(car.id, bin, "Wideband only", flashedOn = null, onTheCar = true)
            drives.forEachIndexed { revision, drive ->
                projectFixture!!.logLibrary.import(projectFixture!!.controller.openCar.value!!, revision, listOf(drive))
                assertEquals(listOf(drive.name), projectFixture!!.logLibrary.list(car.id, revision).map { it.name })
            }
            projectFixture!!.controller.openRevision(2)
            waitUntil(timeoutMillis = 60_000) { projectFixture!!.tables.isNotEmpty() }
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            click("rail-sub-Simulate")
            awaitTag("sim-kpi-boost", timeoutMs = 60_000)
            waitUntil(timeoutMillis = 60_000) { "checking" !in textUnder("sim-plant-status") }

            val shown = textUnder("sim-plant-status")
            val (boost, load) = assertNotNull(Regex("Past revisions: boost ±(\\d+) mbar · load ±([\\d.]+)%").find(shown), shown).destructured
            assertTrue(load.toDouble() < 35.0, shown)
            assertTrue(boost.toInt() < 250, shown)
            assertChartHasData("sim-chart-boost")
            assertTrue(textUnder("sim-chart-boost").contains("±"), "Boost needs its measured error band")
            assertTrue(textUnder("sim-chart-wgdc").contains("±"), "Duty needs its own measured error band")
            assertTrue(textUnder("sim-chart-load").contains("±"), "Load needs its own measured error band")
            click("sim-tab-1")
            assertTrue(textUnder("sim-chart-lambda").contains("±"), "This replay paired measured lambda")
            click("sim-tab-2")
            assertTrue("±" !in textUnder("sim-chart-dyno"), "Dyno has no measured band")
            click("sim-tab-3")
            assertTrue(textUnder("sim-chart-timing").contains("±"), "Ignition needs its measured error band")
            val logBar = textUnder("tool-logs-label")
            assertTrue("1 log from Rev. 2" in logBar && "Calibrated from Rev. 1" in logBar, logBar)
            assertTrue("795 WOT pts" in logBar && "λ measured on 795 WOT pts" in logBar, "every full-throttle row of the drive: $logBar")
        }
    }

    // ── 2. MED17 RS3 Stock vs OTS Stage 2 UI Replay ──────────────────────

    @Test
    @RequiresPrivateTestData
    fun `MED17 404E Stock vs OTS Stage 2 calibrates on real DS1 log and renders all simulator tabs`() {
        val store = firstStart()
        val (stockBin, ots2Bin) = prepareMed17CarFiles("sim-med17")
        val ds1Log = PrivateTestData.file(MED17_LOG_REL)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("SimMED17")
            val car = createCar(chooser, stockBin, "RS3 404E", chooseProfileOption = 0)

            // Import real DS1 log into R0 and import OTS Stage 2 BIN as R1
            projectFixture!!.logLibrary.import(car, 0, listOf(ds1Log))
            store.importRevision(car.id, ots2Bin, "OTS Stage 2", flashedOn = null, onTheCar = false)
            projectFixture!!.controller.openRevision(1)

            // Wait for BIN + XDF parse, then open Simulate
            waitUntil(timeoutMillis = 60_000) { projectFixture!!.tables.isNotEmpty() }
            click("rail-sub-Simulate")
            awaitTag("sim-title")
            awaitTag("sim-kpi-boost", timeoutMs = 60_000)

            // Plant calibrated automatically from Base R0's real RS3 DS1 pulls even while R1 is active
            val plantText = textUnder("sim-plant-status")
            assertTrue(plantText.contains("Boost RMSE"), "Expected DS1 boost RMSE in plant status, got: $plantText")
            val logBarText = textUnder("tool-logs-label")
            assertTrue(logBarText.contains("Calibrated from Rev. 0"), "Expected transparent R0 calibration fallback note, got: $logBarText")

            // Simulate uses the loaded definition titles for these calibration maps.
            val diffText = textUnder("sim-changed-maps")
            val expectedTitles = listOf(CalibrationMapSlot.KFLDRL, CalibrationMapSlot.KFMIRL, CalibrationMapSlot.KFZW)
                .mapNotNull { projectFixture!!.calibration.findMap(it)?.first?.tableName }
            assertTrue(expectedTitles.isNotEmpty(), "The MED17 definition must resolve at least one of the tuned maps")
            assertTrue(expectedTitles.any { "$it (" in diffText }, "Expected a Stock -> OTS Stage 2 change under its XDF title")

            // Exercise all 4 tabs on MED17
            assertChartHasData("sim-chart-boost")
            click("sim-tab-1")
            assertChartHasData("sim-chart-stft")
            click("sim-tab-2")
            assertChartHasData("sim-chart-dyno")
            click("sim-tab-3")
            assertChartHasData("sim-chart-timing")
            awaitTag("sim-knock-table")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 draft predicts nothing for a DS1 map slot the log did not run`() {
        val store = firstStart()
        val dir = tempDir("sim-med17-slot")
        val xdf = PrivateTestData.file(MED17_XDF_REL)
        xdf.copyTo(File(dir, xdf.name))
        val bin = PrivateTestData.file(MED17_DS1_REL).let { it.copyTo(File(dir, it.name)) }
        val log = PrivateTestData.file(MED17_DS1_LOG_REL)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("SimSlot")
            val car = createCar(chooser, bin, "RS3 DS1", chooseProfileOption = 0)
            projectFixture!!.logLibrary.import(car, 0, listOf(log))
            waitUntil(timeoutMillis = 60_000) { projectFixture!!.tables.isNotEmpty() }
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) != null }
            val (definition, map) = projectFixture!!.findMap(CalibrationMapSlot.KFLDRL)!!
            val lower = Map3d(map.xAxis, map.yAxis, map.zAxis.map { row -> row.map { it * 0.9 }.toTypedArray() }.toTypedArray())
            val written = projectFixture!!.binWriter.writeBatchToDraft(listOf(definition to lower))
            assertTrue(written is BinWriteOutcome.Success, "$written")

            click("rail-sub-Simulate")
            awaitTag("sim-kpi-boost", timeoutMs = 60_000)
            awaitTag("sim-prediction", timeoutMs = 60_000)
            // The log ran map switch 2 on ethanol.
            onNodeWithTag("sim-ds1-slot-2").assertIsSelected()

            click("sim-ds1-slot-3")
            waitUntil(timeoutMillis = WAIT_MS) { onAllNodesWithTag("sim-prediction").fetchSemanticsNodes().isEmpty() }
            assertChartHasData("sim-chart-pull")
            click("sim-ds1-slot-2")
            awaitTag("sim-prediction", timeoutMs = 60_000)
        }
    }

    // ── 3. Closed-Loop Write -> Re-Simulate Convergence E2E (Real BIN) ───

    @Test
    fun `closed-loop real ME7 BIN write of KRKTE converges lean plant from +10 pct STFT to ~0 pct`() {
        val dir = tempDir("sim-closed-loop-write")
        val baseBin = ME7_BIN.copyTo(File(dir, "base.bin"))
        val draftBin = ME7_BIN.copyTo(File(dir, "draft.bin"))

        val (_, defs) = FileInputStream(ME7_XDF).use { XdfParser.parseToList(it) }
        val baseSnap = EcuCalibrationSnapshot.fromBin(baseBin, defs, EcuPlatform.ME7, label = "Rev. 0")
        val baseKrkte = baseSnap.krkte!!
        assertTrue(baseKrkte > 0.01, "Expected valid KRKTE scalar in 551M BIN")

        // Build a synthetic +10% lean plant anchored on the real 551M BIN
        val leanSamples = (0..60).map { i ->
            val rpm = 2400.0 + i * 65.0
            EngineLogSample(
                timeSec = i * 0.05,
                rpm = rpm,
                throttlePct = 100.0,
                baroMbar = 1013.0,
                iatC = 25.0,
                requestedLoadPct = 180.0,
                actualLoadPct = 175.0,
                requestedMapMbar = 2200.0,
                actualMapMbar = 2150.0,
                wgdcPct = 70.0,
                stftFactor = 1.10, // +10% lean!
                ltftFactor = 1.0,
                closedLoopActive = true,
                targetLambda = 0.82,
                actualLambda = 0.82,
                gear = 3,
                sourceFile = "lean_pull.csv"
            )
        }
        val plant = EnginePlantCalibrator.calibrate(leanSamples, baseSnap)

        // 1) Simulate R0 -> confirms +10% lean STFT
        val before = ClosedLoopEngineSimulator.simulatePull(plant, baseSnap)
        assertTrue(abs(before.metrics.meanStftPct - 10.0) < 1.0, "Expected ~+10% STFT before write, got ${before.metrics.meanStftPct}%")

        // 2) Compute corrected KRKTE from simulated pull's exported ME7 log & write to draftBin via BinWriter!
        val simLog = before.toMe7LogMap()
        val avgTrim = simLog[data.contract.Me7LogFileContract.Header.STFT_COLUMN_HEADER]!!.average()
        val correctedKrkte = baseKrkte * avgTrim

        val baseMaps = FileInputStream(baseBin).use { BinParser.parseToList(it, defs) }
        val mboxRef = EcuCalibrationSnapshot.defaultProfileFor(EcuPlatform.ME7)!!.mapDefinitions["KRKTE"]!!
        val krkteDef = baseMaps.first { (d, _) ->
            d.tableName == mboxRef.tableName &&
                d.tableDescription == mboxRef.tableDescription &&
                d.zAxis.unit == mboxRef.unit
        }.first
        BinWriter.write(draftBin, krkteDef, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(correctedKrkte))))

        // 3) Re-parse draftBin from disk and re-simulate on the exact same physical plant -> ~0% STFT!
        val draftSnap = EcuCalibrationSnapshot.fromBin(draftBin, defs, EcuPlatform.ME7, label = "R1 Draft")
        val draftKrkte = draftSnap.krkte
        assertTrue(
            draftKrkte != null && abs(draftKrkte - correctedKrkte) < 0.001,
            "Written KRKTE should round-trip from disk (~$correctedKrkte), got $draftKrkte"
        )
        val cmp = ClosedLoopEngineSimulator.compareBins(plant, baseSnap, draftSnap)
        assertTrue(cmp.mapChanges.any { it.mapName == "KRKTE" }, "KRKTE change must be detected on disk")
        assertTrue(
            abs(cmp.candidateResult.metrics.meanStftPct) < 1.0,
            "After writing corrected KRKTE to disk, simulated STFT must converge to ~0%, got ${cmp.candidateResult.metrics.meanStftPct}%"
        )
    }
}
