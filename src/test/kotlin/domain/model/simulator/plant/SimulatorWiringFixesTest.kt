package domain.model.simulator.plant

import agent.AgentProjectService
import agent.MxTAgentEngine
import agent.MxTMcpServer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import data.adapter.PlantSimulationGateway
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.med17log.Med17LogAdapter
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarContext
import di.FakeBinWriteGateway
import di.FakeCalibrationExportGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogPlotterRepository
import di.FakeLogSessionRepository
import di.FakeLoggerGateway
import di.FakeProjectWorkspaceRepository
import di.FakeSharedAxisWorkspace
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.Me7Simulator
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import domain.session.CarSession
import ecu.api.EcuOptimizerAdapter
import ecu.api.EcuSimulatorAdapter
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runComposeUiTest
import ui.screens.simulator.BoostAndLoadTab
import ui.screens.simulator.SimulatorKpiCards
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Red-before-green regression tests for Slice 5:
 * - Agent `mxt_simulate(mode="plant")` cache invalidation on in-place BIN edit
 * - Agent `mxt_simulate(mode="static")` MED17 native psrs_w / KLMDMXNMOT math
 * - `Med17OptimizerAdapter` real MED17 simulation fields & injector duty-cycle detection
 * - `PlantSimulationGateway` & `SimulatorViewModel` default dominant-gear sync
 */
class SimulatorWiringFixesTest {

    private fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double): Map3d =
        Map3d(x.toTypedArray(), y.toTypedArray(), Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } })

    @Test
    fun `Med17OptimizerAdapter populates real psrs_w simulation outputs and detects maxed injector duty cycle`() {
        // Interleave 25 non-WOT rows (> nWot=20, with bogus fupsrls=0.50 / pbrints=800 / inj=1.5) ahead of
        // 20 varying WOT rows so all-row median would jump to 0.50 / 800, proving WOT-only median filtering
        // for BOTH fupsrls and pbrints as well as per-row psrs_w/plsol and NaN resilience.
        val nNonWot = 25
        val nWot = 20
        val nTotal = nNonWot + nWot
        val rpms = List(nTotal) { i -> if (i < nNonWot) 1800.0 + i * 100.0 else 3200.0 + (i - nNonWot) * 210.0 } // WOT up to 7190 RPM
        val tps = List(nTotal) { i -> if (i < nNonWot) 25.0 else 100.0 }
        val reqLoad = List(nTotal) { i -> if (i < nNonWot) 40.0 else 210.0 + (i - nNonWot) * 2.0 }
        val actLoad = List(nTotal) { i -> if (i < nNonWot) 38.0 else 205.0 + (i - nNonWot) * 2.0 }
        val reqMap = List(nTotal) { i -> if (i < nNonWot) 900.0 else 2000.0 + (i - nNonWot) * 40.0 } // relReq: 990..1750 mbar
        val actMap = List(nTotal) { i -> if (i < nNonWot) 900.0 else 1980.0 + (i - nNonWot) * 38.0 }
        val baro = List(nTotal) { 1010.0 }
        val wgdc = List(nTotal) { 68.0 }
        // Varying per-row fupsrls (0.105..0.124) & pbrints (180..275) vs bogus non-WOT values (0.50 / 800);
        // inject one sparse NaN WOT sample at row index 2 to verify WOT-only median fallback (never skewed by idle 0.50 / 800!)
        val fupsrls = List(nTotal) { i ->
            when {
                i < nNonWot -> 0.50
                i == nNonWot + 2 -> Double.NaN
                else -> 0.105 + (i - nNonWot) * 0.001
            }
        }
        val pbrints = List(nTotal) { i ->
            when {
                i < nNonWot -> 800.0
                i == nNonWot + 2 -> Double.NaN
                else -> 180.0 + (i - nNonWot) * 5.0
            }
        }
        // Include a single blank (NaN) WOT row to prove sparse DS1 cells never poison maxOrNull() into NaN!
        val injOnTimeMs = List(nTotal) { i ->
            when {
                i < nNonWot -> 1.5
                i == nNonWot + 3 -> Double.NaN
                else -> 15.5 // at 7190 RPM, cycle = 16.69 ms -> 92.9% DC > 85%
            }
        }
        val times = List(nTotal) { it * 0.04 }

        val rawMed17 = mapOf(
            Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to times,
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
            Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to tps,
            Med17LogFileContract.Header.REQUESTED_LOAD_HEADER to reqLoad,
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to actLoad,
            Med17LogFileContract.Header.REQUESTED_PRESSURE_HEADER to reqMap,
            Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to actMap,
            Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to baro,
            Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to wgdc,
            Med17LogFileContract.Header.FUPSRLS_HEADER to fupsrls,
            Med17LogFileContract.Header.PBRINTS_HEADER to pbrints,
            Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to injOnTimeMs
        )
        val me7View = Med17LogAdapter.toMe7OptimizerFormat(rawMed17)
        // 1) Directly verify Med17LogAdapter maps FUEL_INJECTOR_ON_TIME_HEADER
        assertEquals(injOnTimeMs, me7View[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER])

        // Non-constant KFLDIMX (duty = relReq / 25.0) and non-constant KFLDRL (wgdc = duty * 0.8 + 10.0)
        val kfldimx = map2d(doubleArrayOf(0.0, 1000.0, 2000.0), doubleArrayOf(2000.0, 5000.0, 7500.0)) { relP, _ -> (relP / 25.0).coerceIn(0.0, 100.0) }
        val kfldrl = map2d(doubleArrayOf(0.0, 50.0, 100.0), doubleArrayOf(2000.0, 5000.0, 7500.0)) { duty, _ -> (duty * 0.8 + 10.0).coerceIn(0.0, 100.0) }

        val optimizer = EcuModules.forPlatform(EcuPlatform.MED17).optimizer
        fun runAnalyze(
            values: Map<Me7LogFileContract.Header, List<Double>>,
            raw: Map<Med17LogFileContract.Header, List<Double>>?
        ) = optimizer.analyze(
            EcuOptimizerAdapter.AnalysisRequest(
                values = values,
                kfldrlMap = kfldrl,
                kfldimxMap = kfldimx,
                kfpbrkMap = null,
                kfmiopMap = null,
                kfmirlMap = null,
                ldrxnTarget = 260.0,
                toleranceMbar = 50.0,
                minThrottleAngle = 80.0,
                kfldimxOverheadPercent = 8.0,
                kfurl = 0.110,
                kfurlMap = null,
                logSummaries = emptyList(),
                kfldrq0Map = null,
                kfldrq1Map = null,
                kfldrq2Map = null,
                ldrq0dy = 1.0,
                kfmiopMaxEncodable = null,
                kfldrq0MaxEncodable = null,
                kfldrq1MaxEncodable = null,
                kfldrq2MaxEncodable = null,
                fupsrlsValues = fupsrls,
                invertThroughKfldrl = false,
                boostControlMode = OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
                rawMed17Values = raw
            )
        )!!

        val res = runAnalyze(me7View, rawMed17)

        // 2) Injector maxed detection succeeds even with a blank NaN WOT row
        assertTrue(res.mechanicalLimits.injectorMaxed, "Sparse NaN ti_l cell must not poison maxed injector detection")
        assertTrue(res.mechanicalLimits.injectorMaxDutyCycle.isFinite() && res.mechanicalLimits.injectorMaxDutyCycle > 0.85)

        // 3) Prove Med17LogAdapter path works independently when rawMed17Values is null AND still aligns per-row fupsrlsValues across non-WOT rows!
        val resAdapterOnly = runAnalyze(me7View, raw = null)
        assertTrue(resAdapterOnly.mechanicalLimits.injectorMaxed, "Med17LogAdapter injector path must work without rawMed17Values")
        assertEquals(210.0 / 0.105, resAdapterOnly.simulationResults.first().simulatedPssol, 2.0, "rawMed17Values=null must still row-align per-WOT fupsrlsValues (not skewed by 0.50 idle rows)")
        assertEquals((210.0 + 19 * 2.0) / (0.105 + 19 * 0.001), resAdapterOnly.simulationResults.last().simulatedPssol, 2.0)

        // 3b) When rawMed17Values=null and values[RPM] is shorter than values[TPS], rawRpm clamps wotIndices cleanly:
        //     first 5 WOT rows have finite fups [0.105, 0.106, 0.108, 0.109] (median=0.108 -> 214/0.108 = 1981.5 hPa),
        //     whereas unclamped 20-row median (0.115) would produce 1860.9 hPa!
        val shortRpmView = me7View + (Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpms.take(nNonWot + 5))
        val resShortRpm = runAnalyze(shortRpmView, raw = null)
        assertEquals(5, resShortRpm.simulationResults.size, "Short RPM list must clamp WOT row alignment cleanly")
        assertEquals(
            214.0 / 0.108,
            resShortRpm.simulationResults[2].simulatedPssol,
            10.0,
            "Short RPM must clamp wotIndices so sparse-NaN median uses only the 5 clamped WOT rows (0.108 -> ~1981 hPa, not unclamped 0.115 -> ~1861 hPa)"
        )
        // Also prove rawRpm clamping keeps wotIndices.size == wotEntries.size for rawMed17Values injector fallback
        val highInjShortRpm = List(nTotal) { i -> if (i < nNonWot) 1.5 else 26.5 } // 89% DC at 4040 RPM
        val shortRawWithInj = rawMed17 +
            (Med17LogFileContract.Header.RPM_COLUMN_HEADER to rpms.take(nNonWot + 5)) +
            (Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to highInjShortRpm)
        val shortMe7NoInj = shortRpmView - Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER
        val resShortRawInj = runAnalyze(shortMe7NoInj, raw = shortRawWithInj)
        assertTrue(
            resShortRawInj.mechanicalLimits.injectorMaxed,
            "Clamped rawRpm must keep wotIndices.size == wotEntries.size so rawMed17Values injector fallback triggers"
        )

        // 3c) Sparse NaN WOT row (idx=2) must fall back to WOT-only medianFups (~0.115) and medianPbrints (~230),
        //     NOT idle-dominated 0.50 / 800 (with nNonWot=25 > nWot=20, dropping WOT filtering shifts pbrints median to 800 -> ~2661 hPa!)
        val sparseNanRow = res.simulationResults[2]
        val expectedWotMedFups = 0.115
        val expectedWotMedPbrints = 230.0
        val expectedSparsePsrs = (210.0 + 2 * 2.0) / expectedWotMedFups + expectedWotMedPbrints // ~2090.9 hPa
        assertEquals(expectedSparsePsrs, sparseNanRow.simulatedPssol, 25.0, "Sparse NaN WOT row must use WOT-only median fupsrls/pbrints, got ${sparseNanRow.simulatedPssol}")

        // 7) Real Med17LogParser(LogType.OPTIMIZER) -> Med17OptimizerAdapter end-to-end MUST parse pbrints_w (not drop it to 0.0!)
        val dir = Files.createTempDirectory("mxt-med17-opt-pbrints").toFile()
        try {
            val csvFile = File(dir, "ds1_with_pbrints.csv")
            csvFile.writeText(
                buildString {
                    appendLine("DS1 firmware:1651-test,WUAZZZTEST0000003,VAG MED17_1_62,Modified,Last flash:test.bin")
                    appendLine("Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%DK),Load rel(rl_w) (%),Load tgt(rlsol_w) (%),Pres pre throt(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Baro(pu_w) (hPa),LDR duty cycle(ldtvm_w) (%),Conv fac pres:load(fupsrls_w) (%/hPa),Pres tgt inert(pbrints_w) (hPa),Inj time(ti_l) (ms)")
                    for (i in 0 until 15) {
                        val t = String.format(java.util.Locale.ROOT, "%.3f", i * 0.04)
                        appendLine("$t,${3500 + i * 250},100.0,220.0,220.0,2350.0,2350.0,1010.0,65.0,0.110,350.0,15.5")
                    }
                }
            )
            val parsedRaw = Med17LogParser().parseLogFile(Med17LogParser.LogType.OPTIMIZER, csvFile)
            val parsedPbrints = parsedRaw[Med17LogFileContract.Header.PBRINTS_HEADER]
            assertTrue(parsedPbrints != null && parsedPbrints.any { abs(it - 350.0) < 1.0 }, "Med17LogParser(OPTIMIZER) must parse pbrints_w")
            val parsedMe7 = Med17LogAdapter.toMe7OptimizerFormat(parsedRaw)
            val endToEndRes = optimizer.analyze(
                EcuOptimizerAdapter.AnalysisRequest(
                    values = parsedMe7, kfldrlMap = kfldrl, kfldimxMap = kfldimx,
                    kfpbrkMap = null, kfmiopMap = null, kfmirlMap = null,
                    ldrxnTarget = 260.0, toleranceMbar = 50.0, minThrottleAngle = 80.0,
                    kfldimxOverheadPercent = 8.0, kfurl = 0.110, kfurlMap = null,
                    logSummaries = emptyList(), kfldrq0Map = null, kfldrq1Map = null, kfldrq2Map = null,
                    ldrq0dy = 1.0, kfmiopMaxEncodable = null, kfldrq0MaxEncodable = null,
                    kfldrq1MaxEncodable = null, kfldrq2MaxEncodable = null,
                    fupsrlsValues = parsedRaw[Med17LogFileContract.Header.FUPSRLS_HEADER],
                    invertThroughKfldrl = false,
                    boostControlMode = OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
                    rawMed17Values = parsedRaw
                )
            )!!
            // 220 / 0.110 + 350 = 2350.0 hPa (would be 2000.0 hPa if pbrints_w were dropped!)
            assertEquals(2350.0, endToEndRes.simulationResults.first().simulatedPssol, 5.0, "Parsed pbrints_w=350 must flow into simulatedPssol")
            assertEquals(220.0, endToEndRes.simulationResults.first().simulatedRlFromPressure, 5.0, "Parsed pbrints_w=350 must flow into simulatedRlFromPressure")
        } finally {
            dir.deleteRecursively()
        }

        // 4) Prove rawMed17Values fallback path works independently when me7View lacks FUEL_INJECTOR_ON_TIME_HEADER
        val me7ViewNoInj = me7View - Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER
        val resFallbackOnly = runAnalyze(me7ViewNoInj, rawMed17)
        assertTrue(resFallbackOnly.mechanicalLimits.injectorMaxed, "rawMed17Values fallback must detect maxed injectors when me7View omits ti_l")

        // 5) All-NaN ti_l column must cleanly report 0.0 duty cycle (NOT NaN!)
        val allNanRaw = rawMed17 + (Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to List(nTotal) { Double.NaN })
        val resAllNan = runAnalyze(Med17LogAdapter.toMe7OptimizerFormat(allNanRaw), allNanRaw)
        assertFalse(resAllNan.mechanicalLimits.injectorMaxed)
        assertEquals(0.0, resAllNan.mechanicalLimits.injectorMaxDutyCycle, 1e-6, "All-NaN ti_l must yield 0.0, not NaN")

        // 6) Verify per-row aligned psrs_w, simulatedPlsol, simulatedRlFromPressure, and non-constant KFLDRL(KFLDIMX) on first AND last WOT row
        val firstSim = res.simulationResults.first()
        val lastSim = res.simulationResults.last()
        val expectedFirstPsrs = 210.0 / 0.105 + 180.0 // 2180.0 hPa
        val expectedLastPsrs = (210.0 + 19 * 2.0) / (0.105 + 19 * 0.001) + (180.0 + 19 * 5.0) // 248 / 0.124 + 275 = 2275.0 hPa
        val expectedFirstRl = (1980.0 - 180.0) * 0.105 // 189.0%
        val expectedFirstWgdc = ((2000.0 - 1010.0) / 25.0) * 0.8 + 10.0 // 41.68%
        val expectedLastWgdc = ((2760.0 - 1010.0) / 25.0) * 0.8 + 10.0 // 66.0%

        assertEquals(expectedFirstPsrs, firstSim.simulatedPssol, 2.0, "First WOT row simulatedPssol must use row-aligned fupsrls/pbrints")
        assertEquals(expectedFirstPsrs, firstSim.simulatedPlsol, 2.0, "First WOT row simulatedPlsol must equal psrs_w")
        assertEquals(expectedLastPsrs, lastSim.simulatedPssol, 2.0, "Last WOT row simulatedPssol must track per-row fupsrls/pbrints")
        assertEquals(expectedLastPsrs, lastSim.simulatedPlsol, 2.0, "Last WOT row simulatedPlsol must equal psrs_w")
        assertEquals(expectedFirstRl, firstSim.simulatedRlFromPressure, 2.0)
        assertEquals(expectedFirstWgdc, firstSim.predictedWgdc, 1.0, "predictedWgdc must follow KFLDRL(KFLDIMX(relReq, rpm), rpm)")
        assertEquals(expectedLastWgdc, lastSim.predictedWgdc, 1.0, "predictedWgdc must vary with KFLDIMX/KFLDRL across pull")
    }

    @Test
    fun `agent mxt_simulate invalidates plant cache when base BIN changes on disk`() {
        val dir = Files.createTempDirectory("mxt-agent-cache-test").toFile()
        try {
            val storeDir = File(dir, "store")
            val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "551m.xdf"))
            val baseBin = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin").copyTo(File(dir, "base.bin"))
            val candBin = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin").copyTo(File(dir, "cand.bin"))

            MxTAgentEngine(storeDir).use { engine ->
                val loadRes = engine.callTool(
                    "mxt_load_ecu",
                    buildJsonObject {
                        put("bin_path", baseBin.absolutePath)
                        put("definition_path", xdf.absolutePath)
                        put("platform", "ME7")
                    }
                )
                assertEquals("true", loadRes["ok"]?.jsonPrimitive?.content, "load_ecu failed: $loadRes")

                // 1st simulate call populates engine.cachedPlant
                val sim1 = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                    }
                )
                assertEquals("true", sim1["ok"]?.jsonPrimitive?.content, "1st sim failed: $sim1")
                val cachedBefore = engine.cachedPlant
                assertTrue(cachedBefore != null, "Expected cachedPlant to be populated")

                // 1b) Identical repeat call MUST hit the cache (proves cache invalidation checks below are not vacuously true)
                val simHit = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                    }
                )
                assertEquals("true", simHit["ok"]?.jsonPrimitive?.content)
                assertTrue(engine.cachedPlant === cachedBefore, "Unchanged repeat call must reuse cachedPlant (cache hit)")

                // Mutate baseBin on disk (bump lastModified + write a different KRKTE via another file or touch)
                // Write a real map edit into baseBin by replacing bytes at KRKTE offset or bumping timestamp & editing
                val krkteDef = engine.tableDefs.first { it.tableName.equals("KRKTE", ignoreCase = true) }
                val bytes = baseBin.readBytes()
                val addr = krkteDef.zAxis.address
                bytes[addr] = ((bytes[addr].toInt() and 0xFF) xor 0x3F).toByte()
                baseBin.writeBytes(bytes)
                // Ensure mtime strictly advances even on coarse filesystems
                baseBin.setLastModified(System.currentTimeMillis() + 2000L)

                // 2nd simulate call MUST detect the modified base BIN and rebuild cachedPlant!
                val sim2 = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                    }
                )
                assertEquals("true", sim2["ok"]?.jsonPrimitive?.content, "2nd sim failed: $sim2")
                val cachedAfter = engine.cachedPlant
                assertTrue(
                    cachedAfter !== cachedBefore,
                    "cachedPlant must be invalidated and rebuilt when base BIN is modified on disk"
                )
                assertTrue(
                    abs((cachedAfter?.baseCalibration?.krkte ?: 0.0) - (cachedBefore?.baseCalibration?.krkte ?: 0.0)) > 1e-4,
                    "Rebuilt plant baseCalibration must reflect the updated KRKTE on disk"
                )

                // 3) Changing map_switch MUST invalidate cachedPlant
                val simSwitch = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                        put("map_switch", "Ethanol 2")
                    }
                )
                assertEquals("true", simSwitch["ok"]?.jsonPrimitive?.content)
                val cachedAfterSwitch = engine.cachedPlant
                assertTrue(
                    cachedAfterSwitch !== cachedAfter,
                    "Changing map_switch must invalidate cachedPlant"
                )

                // 4) Modifying a loaded log file on disk MUST invalidate cachedPlant
                val logFile = File(dir, "me7_pull.csv").apply {
                    writeText(
                        buildString {
                            appendLine("ME7Logger v1.20")
                            appendLine("TimeStamp,nmot_w,wdkba,rl_w,rlsol_w,pvdkds_w,pssol_w,pus_w,ldtvm")
                            appendLine("sec,1/min,%DK,%,%,mbar,mbar,mbar,%")
                            for (i in 0 until 20) {
                                appendLine("${String.format(java.util.Locale.ROOT, "%.3f", i * 0.04)},${2600 + i * 180},100.0,180.0,180.0,2000.0,2000.0,1000.0,65.0")
                            }
                        }
                    )
                }
                engine.loadedLogFiles = mutableListOf(logFile)
                val simLog1 = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                    }
                )
                assertEquals("true", simLog1["ok"]?.jsonPrimitive?.content)
                val cachedLog1 = engine.cachedPlant
                logFile.appendText("0.840,6200,100.0,185.0,185.0,2050.0,2050.0,1000.0,68.0\n")
                logFile.setLastModified(System.currentTimeMillis() + 3000L)
                val simLog2 = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                    }
                )
                assertEquals("true", simLog2["ok"]?.jsonPrimitive?.content)
                assertTrue(
                    engine.cachedPlant !== cachedLog1,
                    "Modifying loaded log file on disk must invalidate cachedPlant"
                )

                // 5) Passing ethanol_pct=85.0 What-If override must shift simulated STFT strongly lean (>+15%)
                val simE85 = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                        put("ethanol_pct", 85.0)
                    }
                )
                assertEquals("true", simE85["ok"]?.jsonPrimitive?.content)
                val candStftE85 = simE85["candidate"]!!.jsonObject["mean_stft_pct"]!!.jsonPrimitive.double
                assertTrue(candStftE85 > 15.0, "mxt_simulate ethanol_pct=85.0 must shift STFT lean (>+15%), got $candStftE85")

                // 5b) Toggling hack5120 AND calling reparseActiveBin MUST invalidate cachedPlant
                val beforeHack = engine.cachedPlant
                engine.hack5120 = !engine.hack5120
                val simHack = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                    }
                )
                assertEquals("true", simHack["ok"]?.jsonPrimitive?.content)
                assertTrue(engine.cachedPlant !== beforeHack, "Toggling hack5120 must invalidate cachedPlant")
                engine.hack5120 = false

                // 5c) Changing engine.platform MUST invalidate cachedPlant, and reloading via mxt_load_ecu MUST clear cache
                val beforePlatform = engine.cachedPlant
                engine.platform = EcuPlatform.MED9
                val simPlatform = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                    }
                )
                assertEquals("true", simPlatform["ok"]?.jsonPrimitive?.content)
                assertTrue(engine.cachedPlant !== beforePlatform, "Changing platform must invalidate cachedPlant")

                val reloadRes = engine.callTool(
                    "mxt_load_ecu",
                    buildJsonObject {
                        put("bin_path", baseBin.absolutePath)
                        put("definition_path", xdf.absolutePath)
                        put("platform", "ME7")
                    }
                )
                assertEquals("true", reloadRes["ok"]?.jsonPrimitive?.content)
                assertEquals(null, engine.cachedPlant, "mxt_load_ecu reload must clear cachedPlant")
                assertEquals(null, engine.cachedPlantKey, "mxt_load_ecu reload must clear cachedPlantKey")

                // Re-populate cache, then prove reparseActiveBin also clears cachedPlant & cachedPlantKey
                engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", baseBin.absolutePath)
                        put("candidate_bin", candBin.absolutePath)
                    }
                )
                assertTrue(engine.cachedPlant != null)
                AgentProjectService.reparseActiveBin(engine)
                assertEquals(null, engine.cachedPlant, "reparseActiveBin must clear cachedPlant")
                assertEquals(null, engine.cachedPlantKey, "reparseActiveBin must clear cachedPlantKey")

                // 6) Verify MCP tools/list schema advertises map_switch, ethanol_pct, fupsrls, pbrints_mbar and auto gear description on mxt_simulate
                val mcpResp = MxTMcpServer(engine).handleMessage("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")!!
                val tools = Json.parseToJsonElement(mcpResp).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
                val simSchemaProps = tools.first { it.jsonObject["name"]!!.jsonPrimitive.content == "mxt_simulate" }
                    .jsonObject["inputSchema"]!!.jsonObject["properties"]!!.jsonObject
                for (expectedProp in listOf("map_switch", "ethanol_pct", "fupsrls", "pbrints_mbar")) {
                    assertTrue(expectedProp in simSchemaProps, "MCP mxt_simulate schema must expose '$expectedProp'")
                }
                val gearDesc = simSchemaProps["gear"]!!.jsonObject["description"]!!.jsonPrimitive.content
                assertTrue(gearDesc.contains("auto", ignoreCase = true), "MCP gear description must document auto-from-logs default, got: $gearDesc")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `MED17 static point adapter evaluates sub-ceiling, torque-capped, KFRLXTSRN, KFLMIOP cap, DS1 boost target, pressure ceilings, and ME7 fallback`() {
        val rpms = doubleArrayOf(2000.0, 5000.0, 7000.0)
        val torques = doubleArrayOf(20.0, 60.0, 95.0)
        val loads = doubleArrayOf(50.0, 150.0, 225.0)
        val relP = doubleArrayOf(0.0, 1000.0, 2000.0)
        val duties = doubleArrayOf(0.0, 50.0, 100.0)
        val med17Mod = EcuModules.forPlatform(EcuPlatform.MED17)
        val snap = EcuCalibrationSnapshot(
            label = "MED17-Synth",
            platform = EcuPlatform.MED17,
            klmdmxnmot = Map3d(arrayOf(0.0), rpms.toTypedArray(), Array(rpms.size) { arrayOf(90.0) }),
            kfrlxtsrn = map2d(doubleArrayOf(10.0, 50.0), rpms) { _, _ -> 280.0 },
            kfmirl = map2d(torques, rpms) { t, _ -> t * 2.5 }, // 90% torque -> 225% load ceiling (< 280% * 0.96!)
            pvdsrxabs = 2100.0,
            kfldimx = map2d(relP, rpms) { p, _ -> (p / 25.0).coerceIn(0.0, 100.0) },
            kfldrl = map2d(duties, rpms) { d, _ -> (d * 0.8 + 10.0).coerceIn(0.0, 100.0) }
        )

        // 1) Sub-ceiling load (120% < 225%): MUST NOT falsely report torqueLimited even though rlFromTorque < rlFromTemp * 0.96!
        val subRes = med17Mod.simulator.simulateStaticPoint(
            EcuSimulatorAdapter.StaticPointRequest(
                rpm = 5000.0, requestedLoadPct = 120.0, baroMbar = 1000.0, iatC = 25.0,
                fupsrls = 0.10, pbrintsMbar = 200.0, snapshot = snap,
                me7Calibration = Me7Simulator.CalibrationSet(), physics = med17Mod.physics
            )
        )
        assertFalse(subRes.torqueLimited, "Sub-ceiling request (120% < 225%) must NOT report torqueLimited")
        assertEquals(Me7Simulator.ErrorSource.ON_TARGET, subRes.dominantError)
        assertEquals(225.0, subRes.ldrxnTarget, 0.5)
        assertEquals(1400.0, subRes.simulatedPssol, 1.0) // 120 / 0.10 + 200
        assertEquals(1400.0, subRes.simulatedPlsol, 1.0)
        assertEquals(120.0, subRes.simulatedRlFromPressure, 1.0)
        // relSetpoint = 400 -> imxDuty = 16% -> kfldrl = 16*0.8 + 10 = 22.8%
        assertEquals(22.8, subRes.predictedWgdc, 0.5)

        // 2) Over-ceiling load (260% > 225%) AND pressure exceeding PVDSRXABS (225/0.10 + 200 = 2450 > 2100 hPa)
        val capRes = med17Mod.simulator.simulateStaticPoint(
            EcuSimulatorAdapter.StaticPointRequest(
                rpm = 5000.0, requestedLoadPct = 260.0, baroMbar = 1000.0, iatC = 25.0,
                fupsrls = 0.10, pbrintsMbar = 200.0, snapshot = snap,
                me7Calibration = Me7Simulator.CalibrationSet(), physics = med17Mod.physics
            )
        )
        assertTrue(capRes.torqueLimited, "Over-ceiling request (260% > 225%) must report torqueLimited")
        assertEquals(Me7Simulator.ErrorSource.TORQUE_CAPPED, capRes.dominantError)
        assertEquals(2450.0, capRes.simulatedPssol, 1.0)
        assertEquals(2100.0, capRes.simulatedPlsol, 1.0, "plsol must be clamped to PVDSRXABS=2100 hPa")
        assertEquals(190.0, capRes.simulatedRlFromPressure, 1.0, "predictedLoad must reflect clamped 2100 hPa pressure")

        // 3) Binding KFRLXTSRN ceiling (180% < 225% torque ceiling)
        val tempCappedSnap = snap.copy(kfrlxtsrn = map2d(doubleArrayOf(10.0, 50.0), rpms) { _, _ -> 180.0 })
        val tempCapRes = med17Mod.simulator.simulateStaticPoint(
            EcuSimulatorAdapter.StaticPointRequest(
                rpm = 5000.0, requestedLoadPct = 200.0, baroMbar = 1000.0, iatC = 25.0,
                fupsrls = 0.10, pbrintsMbar = 200.0, snapshot = tempCappedSnap,
                me7Calibration = Me7Simulator.CalibrationSet(), physics = med17Mod.physics
            )
        )
        assertEquals(180.0, tempCapRes.ldrxnTarget, 0.5, "Binding KFRLXTSRN (180%) must override higher torque ceiling (225%)")
        assertTrue(tempCapRes.torqueLimited)

        // 4) Uncoordinated KFLMIOP <-> KFLMIRL round-trip cap in static point (kfmiop outputs 60% -> kfmirl 150% < 225%)
        val iopCappedSnap = snap.copy(kfmiop = map2d(loads, rpms) { _, _ -> 60.0 })
        val iopCapRes = med17Mod.simulator.simulateStaticPoint(
            EcuSimulatorAdapter.StaticPointRequest(
                rpm = 5000.0, requestedLoadPct = 200.0, baroMbar = 1000.0, iatC = 25.0,
                fupsrls = 0.10, pbrintsMbar = 200.0, snapshot = iopCappedSnap,
                me7Calibration = Me7Simulator.CalibrationSet(), physics = med17Mod.physics
            )
        )
        assertEquals(150.0, iopCapRes.ldrxnTarget, 0.5, "KFLMIOP->KFLMIRL round-trip cap must lower static target ceiling to 150%")
        assertTrue(iopCapRes.torqueLimited)

        // 4b) Below 3200 RPM, static point must remain exempt from KFLMIOP->KFLMIRL round-trip cap
        val lowRpmRes = med17Mod.simulator.simulateStaticPoint(
            EcuSimulatorAdapter.StaticPointRequest(
                rpm = 2500.0, requestedLoadPct = 200.0, baroMbar = 1000.0, iatC = 25.0,
                fupsrls = 0.10, pbrintsMbar = 200.0, snapshot = iopCappedSnap,
                me7Calibration = Me7Simulator.CalibrationSet(), physics = med17Mod.physics
            )
        )
        assertEquals(225.0, lowRpmRes.ldrxnTarget, 0.5, "Static point below 3200 RPM must skip KFLMIOP round-trip cap")
        assertFalse(lowRpmRes.torqueLimited)

        // 5) DS1 direct boost target overrides psrs_w in static point
        val ds1BoostSnap = snap.copy(
            pvdsrxabs = 3500.0,
            ds1BoostTarget = Map3d(arrayOf(0.0), rpms.toTypedArray(), Array(rpms.size) { arrayOf(2650.0) })
        )
        val ds1BoostRes = med17Mod.simulator.simulateStaticPoint(
            EcuSimulatorAdapter.StaticPointRequest(
                rpm = 5000.0, requestedLoadPct = 120.0, baroMbar = 1000.0, iatC = 25.0,
                fupsrls = 0.10, pbrintsMbar = 200.0, snapshot = ds1BoostSnap,
                me7Calibration = Me7Simulator.CalibrationSet(), physics = med17Mod.physics
            )
        )
        assertEquals(2650.0, ds1BoostRes.simulatedPssol, 1.0, "DS1 direct boost target must override raw psrs_w")

        // 6) useNativeModel = false falls back to ME7 Plsol (ldrxnTarget = 191.0 from Me7Simulator.CalibrationSet default)
        val fallbackRes = med17Mod.simulator.simulateStaticPoint(
            EcuSimulatorAdapter.StaticPointRequest(
                rpm = 5000.0, requestedLoadPct = 120.0, baroMbar = 1000.0, iatC = 25.0,
                fupsrls = 0.10, pbrintsMbar = 200.0, useNativeModel = false, snapshot = snap,
                me7Calibration = Me7Simulator.CalibrationSet(ldrxn = 191.0), physics = med17Mod.physics
            )
        )
        assertEquals(191.0, fallbackRes.ldrxnTarget, 0.5, "useNativeModel=false must fall back to ME7 static chain")
    }

    @Test
    @RequiresPrivateTestData
    fun `agent mxt_simulate static mode on MED17 uses native psrs_w and KLMDMXNMOT instead of ME7 LDRXN 191`() {
        val dir = Files.createTempDirectory("mxt-agent-med17-static").toFile()
        try {
            val storeDir = File(dir, "store")
            val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(dir, "404E.xdf"))
            val bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-2.bin").copyTo(File(dir, "st2.bin"))

            MxTAgentEngine(storeDir).use { engine ->
                val loadRes = engine.callTool(
                    "mxt_load_ecu",
                    buildJsonObject {
                        put("bin_path", bin.absolutePath)
                        put("definition_path", xdf.absolutePath)
                        put("platform", "MED17")
                    }
                )
                assertEquals("true", loadRes["ok"]?.jsonPrimitive?.content, "load_ecu failed: $loadRes")

                // At 5000 RPM, load = 220%, fupsrls = 0.110, pbrints = 220 hPa:
                // Native MED17 psrs_w = 220 / 0.110 + 220 = 2220.0 hPa (NOT ME7 Plsol with vpsspls/kfurl/kfprg!)
                // And Stage 2 target load ceiling at 5000 RPM / 25C is ~245% (NOT ME7 hardcoded 191.0%!)
                val staticRes = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "static")
                        put("rpm", 5000.0)
                        put("load", 220.0)
                        put("baro_mbar", 1010.0)
                        put("iat_c", 25.0)
                        put("fupsrls", 0.110)
                        put("pbrints_mbar", 220.0)
                    }
                )
                assertEquals("true", staticRes["ok"]?.jsonPrimitive?.content, "static sim failed: $staticRes")
                val pssol = staticRes["pssol_mbar"]!!.jsonPrimitive.double
                val targetLoad = staticRes["ldrxn_target"]!!.jsonPrimitive.double
                val predictedLoad = staticRes["predicted_load_pct"]!!.jsonPrimitive.double
                val predictedWgdc = staticRes["predicted_wgdc_pct"]!!.jsonPrimitive.double
                val torqueLimited = staticRes["torque_limited"]!!.jsonPrimitive.boolean

                assertTrue(
                    abs(pssol - 2220.0) < 15.0,
                    "MED17 static mode must compute native psrs_w ≈ 2220 hPa (220/0.110 + 220), got $pssol"
                )
                assertTrue(
                    targetLoad > 220.0,
                    "MED17 Stage 2 static mode target ceiling must come from KLMDMXNMOT/KFRLXTSRN (~245%), not ME7 default 191.0%, got $targetLoad"
                )
                assertFalse(torqueLimited, "Sub-ceiling request (220% < $targetLoad%) must not report torque_limited=true")
                assertTrue(
                    abs(predictedLoad - 220.0) < 5.0,
                    "MED17 static mode predicted_load_pct must round-trip via (ps - pbrints) * fupsrls ≈ 220%, got $predictedLoad"
                )
                assertTrue(
                    predictedWgdc in 10.0..100.0 && abs(predictedWgdc - 50.0) > 1.0,
                    "MED17 static mode must compute KFLDRL(KFLDIMX) WGDC (not 50.0 null fallback), got $predictedWgdc"
                )

                // Verify plant mode forwards map_switch on MED17 (Ethanol 2 vs Gasoline 0 resolves distinct KRKATEPFI)
                val plantG0 = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", bin.absolutePath)
                        put("candidate_bin", bin.absolutePath)
                        put("map_switch", "Gasoline 0")
                    }
                )
                assertEquals("true", plantG0["ok"]?.jsonPrimitive?.content)
                val krkteG0 = engine.cachedPlant!!.baseCalibration.krktePfi!!
                val plantE2 = engine.callTool(
                    "mxt_simulate",
                    buildJsonObject {
                        put("mode", "plant")
                        put("base_bin", bin.absolutePath)
                        put("candidate_bin", bin.absolutePath)
                        put("map_switch", "Ethanol 2")
                    }
                )
                assertEquals("true", plantE2["ok"]?.jsonPrimitive?.content)
                val krkteE2 = engine.cachedPlant!!.baseCalibration.krktePfi!!
                assertTrue(
                    krkteE2 > krkteG0 * 1.4,
                    "Agent plant mode map_switch='Ethanol 2' must forward to MED17 snapshot: G0=$krkteG0 E2=$krkteE2"
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `SimulatorViewModel defaults to plant dominant gear from logs instead of hardcoding 3rd gear`() {
        val dir = Files.createTempDirectory("mxt-sim-gear-test").toFile()
        try {
            // Create a synthetic 2nd-gear MED17 DS1 log
            val logFile = File(dir, "med17_2nd_gear.csv")
            logFile.writeText(
                buildString {
                    appendLine("DS1 firmware:1651-test,WUAZZZTEST0000002,VAG MED17_1_62,Modified,Last flash:test.bin")
                    appendLine("Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),Load rel(rl_w)(%),Load tgt(rlsol_w)(%),Pres pre throt(pvdg1_w)(hPa),Pres tgt before throt(pvds_w)(hPa),Baro(pu_w)(hPa),LDR duty cycle(ldtvm_w)(%),Conv fac pres:load(fupsrls_w)(%/hPa),Pres tgt inert(pbrints_w)(hPa),Gear(gangi)()")
                    for (i in 0 until 50) {
                        val t = String.format(java.util.Locale.ROOT, "%.3f", i * 0.04)
                        val rpm = 2500.0 + i * 85.0
                        val pAbs = 1400.0 + i * 24.0
                        val rl = (pAbs - 180.0) * 0.11
                        appendLine("$t,$rpm,100.0,$rl,$rl,$pAbs,$pAbs,1010.0,62.0,0.11,180.0,2")
                    }
                }
            )
            val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
            val bin = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")

            val workspace = FakeProjectWorkspaceRepository()
            workspace.setState(
                workspace.state.value.copy(
                    openCarId = "car-rs3",
                    openCarFamily = EcuPlatform.MED17,
                    binFile = bin
                )
            )
            val (_, defs) = java.io.FileInputStream(xdf).use { data.parser.xdf.XdfParser.parseToList(it) }
            val tables = java.io.FileInputStream(bin).use { data.parser.bin.BinParser.parseToList(it, defs) }
            val calibration = FakeCalibrationRepository(
                CalibrationState(
                    binFile = bin,
                    tableDefinitions = defs,
                    tables = tables,
                    readCommit = 1L
                )
            )
            val dispatchers = object : DispatcherProvider {
                override val main: CoroutineDispatcher = Dispatchers.Unconfined
                override val io: CoroutineDispatcher = Dispatchers.Unconfined
                override val default: CoroutineDispatcher = Dispatchers.Unconfined
            }
            val fakeSession = CarSession(
                context = CarContext.forPlatform(EcuPlatform.MED17),
                calibration = calibration,
                binWriter = FakeBinWriteGateway(),
                settings = FakeCarSettingsRepository(),
                logs = FakeLogSessionRepository(),
                sharedAxes = FakeSharedAxisWorkspace(),
                workspace = workspace,
                simulator = PlantSimulationGateway(),
                plotter = FakeLogPlotterRepository(),
                loggerGateway = FakeLoggerGateway(),
                exporter = FakeCalibrationExportGateway(),
                dispatchers = dispatchers
            )

            val vm = SimulatorViewModel(fakeSession)
            try {
                vm.onToolLogsChanged(
                    SimulatorToolLogsInput(
                        reloads = 1,
                        customised = true,
                        selectedLogs = listOf(SimulationLogRef("log1", "sha1", 0, logFile)),
                        sameEcuLogsByRevision = emptyMap()
                    )
                )
                val deadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline) {
                    val st = vm.uiState.value
                    if (!st.isRunning && st.comparison != null) break
                    Thread.sleep(25)
                }
                val finalState = vm.uiState.value
                assertTrue(finalState.comparison != null, "Expected simulation result, error=${finalState.errorMessage}")
                assertEquals(2, finalState.comparison!!.plant.summary.dominantGear, "Plant dominantGear must be 2")
                assertEquals(
                    2,
                    finalState.comparison!!.baseResult.conditions.gear,
                    "Simulator must default to plant's dominant gear (2nd) instead of hardcoding 3rd"
                )
                assertEquals(
                    2,
                    finalState.selectedGear,
                    "SimulatorViewModel selectedGear chip must sync to plant dominant gear (2nd)"
                )

                // User explicitly selecting 3rd gear (same as initial placeholder 3) must NOT collide on SimulationRunKey and must override default
                vm.selectGear(3)
                val deadline2 = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline2) {
                    val st = vm.uiState.value
                    if (!st.isRunning && st.comparison?.baseResult?.conditions?.gear == 3) break
                    Thread.sleep(25)
                }
                assertEquals(3, vm.uiState.value.selectedGear)
                assertEquals(3, vm.uiState.value.comparison!!.baseResult.conditions.gear)

                // Switching cars MUST reset gearCustomized so the new car auto-syncs to its own dominant gear (4th)
                val logFile4th = File(dir, "med17_4th_gear.csv").apply {
                    writeText(logFile.readText().replace(",2\n", ",4\n"))
                }
                workspace.setState(workspace.state.value.copy(openCarId = "car-rs3-2"))
                vm.onToolLogsChanged(
                    SimulatorToolLogsInput(
                        reloads = 2,
                        customised = true,
                        selectedLogs = listOf(SimulationLogRef("log2", "sha2", 0, logFile4th)),
                        sameEcuLogsByRevision = emptyMap()
                    )
                )
                val deadline3 = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline3) {
                    val st = vm.uiState.value
                    if (!st.isRunning && st.comparison?.baseResult?.conditions?.gear == 4) break
                    Thread.sleep(25)
                }
                assertEquals(4, vm.uiState.value.selectedGear, "Car switch must reset manual gear override and auto-sync to new car's 4th gear")
                assertEquals(4, vm.uiState.value.comparison!!.baseResult.conditions.gear)
            } finally {
                vm.close()
                fakeSession.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `SimulatorScreen KPI card and BoostAndLoadTab render platform-authentic bottleneck labels and wrap cleanly at narrow width`() = runComposeUiTest {
        fun sampleComparison(platform: EcuPlatform): BinComparisonResult {
            val base = EcuCalibrationSnapshot(label = "Base", platform = platform)
            val plant = EnginePlantCalibrator.calibrate(emptyList(), base)
            val sim = ClosedLoopEngineSimulator.compareBins(plant, base, base)
            val cappedMetrics = sim.candidateResult.metrics.copy(dominantBottleneck = Me7Simulator.ErrorSource.TORQUE_CAPPED)
            return sim.copy(candidateResult = sim.candidateResult.copy(metrics = cappedMetrics))
        }

        // 1) MED17 at narrow desktop inner width (799 dp, corresponding to 1100x800 with 232 dp nav rail)
        //    Use a scrollable Column so BoostAndLoadTab's bottom FlowRow is never clipped off-screen.
        val med17Cmp = sampleComparison(EcuPlatform.MED17)
        setContent {
            MxTTheme {
                Box(Modifier.width(799.dp)) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SimulatorKpiCards(med17Cmp)
                        BoostAndLoadTab(med17Cmp)
                    }
                }
            }
        }
        waitForIdle()
        onNode(
            hasText("KLMDMXNMOT/KFLMIOP/KFLMIRL", substring = true) and hasAnyAncestor(hasTestTag("sim-kpi-safety")),
            useUnmergedTree = true
        ).assertExists()
        onNodeWithTag("sim-boost-telemetry").performScrollTo()
        waitForIdle()
        onNodeWithTag("sim-dominant-bottleneck").assertTextContains("KLMDMXNMOT/KFLMIOP/KFLMIRL", substring = true)
        val bottleneckBounds = onNodeWithTag("sim-dominant-bottleneck").fetchSemanticsNode().boundsInRoot
        val telemetryBounds = onNodeWithTag("sim-boost-telemetry").fetchSemanticsNode().boundsInRoot
        assertTrue(
            bottleneckBounds.height > 8f && telemetryBounds.height > 8f,
            "Bottleneck and telemetry rows must have visible non-zero height: bottleneck=$bottleneckBounds telemetry=$telemetryBounds"
        )
        assertTrue(
            telemetryBounds.top >= bottleneckBounds.bottom - 1f,
            "FlowRow must wrap telemetry string below longer MED17 bottleneck label at 799dp width: bottleneck=$bottleneckBounds telemetry=$telemetryBounds"
        )

        // 2) ME7 renders ME7-authentic bottleneck labels in both KPI card and BoostAndLoadTab
        val me7Cmp = sampleComparison(EcuPlatform.ME7)
        setContent {
            MxTTheme {
                Column {
                    SimulatorKpiCards(me7Cmp)
                    BoostAndLoadTab(me7Cmp)
                }
            }
        }
        waitForIdle()
        onNode(
            hasText("KFMIOP/KFMIRL", substring = true) and hasAnyAncestor(hasTestTag("sim-kpi-safety")),
            useUnmergedTree = true
        ).assertExists()
        onNodeWithTag("sim-dominant-bottleneck").assertTextContains("KFMIOP/KFMIRL", substring = true)
    }
}
