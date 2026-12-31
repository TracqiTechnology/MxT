package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.simulator.Me7Simulator
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Physics invariants, closed-loop tuning convergence tests, and held-out real-log backtests
 * for [EnginePlantCalibrator], [ClosedLoopEngineSimulator], and [PlantBacktestValidator]
 * across both ME7 and MED17.
 */
class ClosedLoopPlantSimulatorTest {

    // ── Helpers to construct clean synthetic calibrations & logs ───────────

    private fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double): Map3d =
        Map3d(
            x.toTypedArray(),
            y.toTypedArray(),
            Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } }
        )

    private fun map1dRpm(rpms: DoubleArray, values: DoubleArray): Map3d =
        Map3d(
            arrayOf(0.0),
            rpms.toTypedArray(),
            Array(rpms.size) { r -> arrayOf(values[r]) }
        )

    private fun syntheticBaseCal(
        platform: EcuPlatform = EcuPlatform.ME7,
        ldrxnVal: Double = 185.0,
        kfmirlMax: Double = 210.0,
        kfldimxVal: Double = 85.0,
        krkte: Double = 0.080,
        rkwVal: Double = 1.0,
        kfzwOffset: Double = 0.0
    ): EcuCalibrationSnapshot {
        val rpms = doubleArrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0, 7000.0)
        val loads = doubleArrayOf(40.0, 80.0, 120.0, 160.0, 200.0, 240.0)
        val torques = doubleArrayOf(20.0, 40.0, 60.0, 80.0, 100.0)
        val duties = doubleArrayOf(0.0, 20.0, 40.0, 60.0, 80.0, 95.0)
        val relP = doubleArrayOf(0.0, 400.0, 800.0, 1200.0, 1600.0, 2000.0)
        val mlhfmV = DoubleArray(11) { it * 0.5 }
        val mlhfmFlow = Array(11) { i -> arrayOf((mlhfmV[i] * mlhfmV[i]) * 50.0) }

        return EcuCalibrationSnapshot(
            label = "Base",
            platform = platform,
            ldrxn = map1dRpm(rpms, DoubleArray(rpms.size) { ldrxnVal }),
            kfmiop = map2d(loads, rpms) { l, _ -> (l / kfmirlMax * 100.0).coerceIn(5.0, 100.0) },
            kfmirl = map2d(torques, rpms) { t, _ -> (t / 100.0) * kfmirlMax },
            kfldrl = map2d(duties, rpms) { d, _ -> d },
            kfldimx = map2d(relP, rpms) { _, _ -> kfldimxVal },
            mlhfm = Map3d(arrayOf(0.0), mlhfmV.toTypedArray(), mlhfmFlow),
            krkte = krkte,
            rkw = map2d(loads, rpms) { _, _ -> rkwVal },
            kfzw = map2d(loads, rpms) { l, r -> (28.0 - l * 0.09 + (r - 2000.0) * 0.0015) + kfzwOffset },
            kfzwop = map2d(loads, rpms) { l, r -> 34.0 - l * 0.08 + (r - 2000.0) * 0.0015 },
            displacementLiters = if (platform == EcuPlatform.MED17) 2.5 else 2.7,
            cylinders = if (platform == EcuPlatform.MED17) 5 else 6
        )
    }

    /** Generates a clean synthetic pull recorded on a known true physical turbo/VE/fuel plant. */
    private fun generateSyntheticLogs(
        baseTrimFactor: Double = 1.0,
        injectKnockAtHighLoad: Boolean = false
    ): List<EngineLogSample> {
        val samples = mutableListOf<EngineLogSample>()
        // Create 3 pulls at different WGDC levels so the turbo slope (p0 + ku * wgdc) is well-identified
        val wgdcLevels = listOf(35.0, 60.0, 82.0)
        for ((pIdx, wgdcTarget) in wgdcLevels.withIndex()) {
            var t = 0.0
            var rpm = 2200.0
            var pAbs = 1150.0
            val baro = 1013.0
            while (rpm <= 6600.0) {
                val pSs = baro + 350.0 + 16.0 * wgdcTarget // true plant: 350 + 16 * wgdc
                pAbs += (pSs - pAbs) * (0.04 / 0.20)
                val trueLoad = ((pAbs - 70.0) * 0.106).coerceAtLeast(30.0)
                val kr = if (injectKnockAtHighLoad && rpm in 4200.0..5600.0 && trueLoad > 140.0) 3.0 else 0.0
                samples += EngineLogSample(
                    timeSec = t,
                    rpm = rpm,
                    throttlePct = 100.0,
                    baroMbar = baro,
                    iatC = 25.0,
                    coolantC = 92.0,
                    requestedLoadPct = trueLoad,
                    actualLoadPct = trueLoad,
                    requestedMapMbar = pSs,
                    actualMapMbar = pAbs,
                    wgdcPct = wgdcTarget,
                    stftFactor = baseTrimFactor,
                    ltftFactor = 1.0,
                    closedLoopActive = true,
                    targetLambda = if (trueLoad > 120.0) 0.82 else 1.0,
                    // In closed loop, the ECU applies stftFactor so actualLambda tracks targetLambda
                    actualLambda = if (trueLoad > 120.0) 0.82 else 1.0,
                    timingDeg = 12.0,
                    maxKnockRetardDeg = kr,
                    gear = 3,
                    sourceFile = "synthetic_pull_$pIdx.csv"
                )
                rpm += 55.0
                t += 0.04
            }
        }
        return samples
    }

    // ── 1. Core Closed-Loop Physics Invariants ───────────────────────────

    @Test
    fun `raising LDRXN and KFMIRL increases boost, load, virtual dyno HP, and shortens pull time`() {
        val base = syntheticBaseCal(ldrxnVal = 165.0, kfmirlMax = 190.0, kfldimxVal = 90.0)
        val draft = syntheticBaseCal(ldrxnVal = 205.0, kfmirlMax = 230.0, kfldimxVal = 90.0).copy(label = "Stage 1 Draft")
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(), base)

        val comparison = ClosedLoopEngineSimulator.compareBins(plant, base, draft)

        assertTrue(
            comparison.candidateResult.metrics.peakBoostMbar > comparison.baseResult.metrics.peakBoostMbar + 150.0,
            "Draft peak boost (${comparison.candidateResult.metrics.peakBoostMbar}) must exceed Base (${comparison.baseResult.metrics.peakBoostMbar})"
        )
        assertTrue(
            comparison.candidateResult.metrics.peakPowerHp > comparison.baseResult.metrics.peakPowerHp + 25.0,
            "Draft peak HP (${comparison.candidateResult.metrics.peakPowerHp}) must exceed Base (${comparison.baseResult.metrics.peakPowerHp})"
        )
        assertTrue(
            comparison.candidateResult.metrics.pullTimeSec < comparison.baseResult.metrics.pullTimeSec,
            "Higher power draft must complete pull faster (${comparison.candidateResult.metrics.pullTimeSec}s vs ${comparison.baseResult.metrics.pullTimeSec}s)"
        )
        assertTrue(comparison.mapChanges.any { it.mapName == "LDRXN" })
        assertTrue(comparison.mapChanges.any { it.mapName == "KFMIRL" })
    }

    @Test
    fun `raising LDRXN without raising KFMIRL triggers TORQUE_CAPPED diagnosis`() {
        val base = syntheticBaseCal(ldrxnVal = 170.0, kfmirlMax = 175.0)
        // Tuner raises LDRXN to 220% but forgets to raise KFMIRL (still capped at 175%)!
        val badDraft = syntheticBaseCal(ldrxnVal = 220.0, kfmirlMax = 175.0).copy(label = "Uncoordinated Draft")
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(), base)

        val res = ClosedLoopEngineSimulator.simulatePull(plant, badDraft)
        assertTrue(res.metrics.torqueCappedSteps > 10, "Expected torque-capped steps when KFMIRL < LDRXN")
        assertEquals(Me7Simulator.ErrorSource.TORQUE_CAPPED, res.metrics.dominantBottleneck)
    }

    @Test
    fun `restrictive KFLDIMX induces boost shortfall and I-term windup while raising KFLDIMX resolves it`() {
        val base = syntheticBaseCal(ldrxnVal = 230.0, kfmirlMax = 250.0, kfldimxVal = 15.0)
        val fixed = syntheticBaseCal(ldrxnVal = 230.0, kfmirlMax = 250.0, kfldimxVal = 90.0).copy(label = "Fixed KFLDIMX")
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(), base)

        val cmp = ClosedLoopEngineSimulator.compareBins(plant, base, fixed)
        assertEquals(Me7Simulator.ErrorSource.BOOST_SHORTFALL, cmp.baseResult.metrics.dominantBottleneck)
        assertTrue(cmp.baseResult.metrics.windupPctOfPull > 30.0, "Low KFLDIMX must clamp I-term")
        assertTrue(
            cmp.candidateResult.metrics.peakBoostMbar > cmp.baseResult.metrics.peakBoostMbar + 200.0,
            "Raising KFLDIMX must unlock boost delivery (base=${cmp.baseResult.metrics.peakBoostMbar}, fixed=${cmp.candidateResult.metrics.peakBoostMbar})"
        )
        assertTrue(
            cmp.candidateResult.metrics.meanAbsBoostErrorMbar < cmp.baseResult.metrics.meanAbsBoostErrorMbar,
            "Fixed KFLDIMX must reduce boost tracking error"
        )
    }

    // ── 2. Closed-Loop Fueling Convergence & Injector Swap ───────────────

    @Test
    fun `closed-loop MED17 RKW fuel correction drives +10 pct lean trim to 0 pct and flags unscaled injector swap`() {
        val base = syntheticBaseCal(platform = EcuPlatform.MED17, krkte = 0.060, rkwVal = 1.0)
        // Car runs +10% lean (fr_w = 1.10) on base tune
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(baseTrimFactor = 1.10), base)

        // Step A: Simulate base -> confirm +10% STFT lean error
        val baseSim = ClosedLoopEngineSimulator.simulatePull(plant, base)
        assertEquals(10.0, baseSim.metrics.meanStftPct, 1.0)

        // Step B: Apply FuelTrim correction (+10% RKW -> 1.10) and re-simulate -> converges to 0%!
        val corrected = syntheticBaseCal(platform = EcuPlatform.MED17, krkte = 0.060, rkwVal = 1.10).copy(label = "RKW Corrected")
        val fixedSim = ClosedLoopEngineSimulator.simulatePull(plant, corrected, referenceBase = base)
        assertTrue(
            abs(fixedSim.metrics.meanStftPct) < 0.5,
            "Applying +10% RKW correction must drive STFT from +10% to ~0%, got ${fixedSim.metrics.meanStftPct}%"
        )

        // Step C: What-If physical injector swap (+36% larger injectors, e.g. 550->750cc) WITHOUT KRKTE scaling
        val swapRatio = 750.0 / 550.0
        val unscaledSwap = ClosedLoopEngineSimulator.simulatePull(
            plant, corrected,
            conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(hardwareInjectorFlowRatio = swapRatio),
            referenceBase = base
        )
        assertTrue(unscaledSwap.metrics.meanStftPct < -20.0, "Larger physical injectors without KRKTE scaling must run heavily rich")

        // Step D: Scale KRKTE by 550/750 -> back to 0% STFT!
        val scaledForSwap = corrected.copy(label = "KRKTE Scaled", krkte = 0.060 / swapRatio)
        val scaledSwapSim = ClosedLoopEngineSimulator.simulatePull(
            plant, scaledForSwap,
            conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(hardwareInjectorFlowRatio = swapRatio),
            referenceBase = base
        )
        assertTrue(
            abs(scaledSwapSim.metrics.meanStftPct) < 0.5,
            "Scaling KRKTE inversely with injector size must restore 0% trim, got ${scaledSwapSim.metrics.meanStftPct}%"
        )
    }

    // ── 3. Knock Risk Audit ──────────────────────────────────────────────

    @Test
    fun `advancing KFZW in a previously knock-active cell flags HIGH knock risk while retarding improves margin`() {
        val base = syntheticBaseCal(kfzwOffset = 0.0)
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(injectKnockAtHighLoad = true), base)

        val aggressive = syntheticBaseCal(kfzwOffset = +2.5).copy(label = "Aggressive Timing")
        val aggCmp = ClosedLoopEngineSimulator.compareBins(plant, base, aggressive)
        assertTrue(aggCmp.knockAudit.any { it.level == KnockRiskLevel.HIGH }, "Advancing +2.5° over 3° KR must flag HIGH risk")
        assertTrue(aggCmp.candidateResult.metrics.highKnockRiskSteps > 0)

        val safer = syntheticBaseCal(kfzwOffset = -2.0).copy(label = "Conservative Timing")
        val safeCmp = ClosedLoopEngineSimulator.compareBins(plant, base, safer)
        assertTrue(safeCmp.knockAudit.none { it.level == KnockRiskLevel.HIGH }, "Retarding timing must not trigger HIGH knock risk")
    }

    // ── 4. Real ME7 Multi-Log Held-Out Backtest (Stock vs Stage 3+ & Mismatch Warning) ──

    @Test
    fun `real ME7 held-out pull backtest achieves physically accurate boost and load predictions`() {
        val xdfFile = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val binFile = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        val logDir = File("example/me7/logs/me7")
        val logFiles = logDir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }!!.sortedBy { it.name }

        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val stockCal = EcuCalibrationSnapshot.fromBin(binFile, defs, EcuPlatform.ME7, label = "551M Stock")

        // The public 551M BIN has stock LDRXN (~135%) and KFLDHBN (~1.88 PR), while the public ME7 logs
        // are from a 34 PSI Stage 3+ S4 (~280% load). Match the Stage 3+ load/PR limits for the held-out
        // backtest, and verify that pairing the stock BIN directly emits a Base-BIN mismatch warning.
        val rpmAxis = arrayOf(2000.0, 3000.0, 4000.0, 4500.0, 5000.0, 6000.0, 7000.0)
        val stage3Cal = stockCal.copy(
            label = "551M Stage 3+",
            ldrxn = Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(110.0, 130.0, 200.0, 250.0, 252.0, 238.0, 236.0))),
            kfldhbn = Map3d(rpmAxis, arrayOf(10.0, 60.0), arrayOf(
                Array(rpmAxis.size) { 3.6 },
                Array(rpmAxis.size) { 3.4 }
            )),
            kfldimx = Map3d(arrayOf(0.0, 1000.0, 2500.0), rpmAxis, Array(rpmAxis.size) { arrayOf(95.0, 95.0, 95.0) }),
            kfmirl = Map3d(arrayOf(50.0, 100.0), rpmAxis, Array(rpmAxis.size) { arrayOf(150.0, 280.0) }),
            kfmiop = Map3d(arrayOf(100.0, 280.0), rpmAxis, Array(rpmAxis.size) { arrayOf(50.0, 100.0) })
        )

        val allSamples = PlantLogLoader.loadFiles(logFiles, EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)
        // Exclude the 0%-WGDC wastegate-spring test log (20190120, tested separately below) so
        // the N75-controlled held-out backtest trains on active-N75 pulls of the same configuration.
        // The 20181230 log is no N75 log either: ldtvm is 0 in every row of a drive that reached 2662 mbar.
        val n75Samples = allSamples.filter { s -> listOf("20190120", "20181230").none { it in s.sourceFile } }
        val allPulls = PlantLogLoader.segmentWotPulls(n75Samples)
        assertTrue(allPulls.size >= 2, "Expected >= 2 real ME7 WOT pulls across public N75 logs, found ${allPulls.size}")

        // Hold out the best WOT pull's entire source file for out-of-sample backtesting!
        val heldOutPull = allPulls.first()
        val trainSamples = n75Samples.filter { it.sourceFile != heldOutPull.sourceFile }
        assertTrue(trainSamples.isNotEmpty(), "Expected training logs from other ME7 files")

        val report = PlantBacktestValidator.backtest(trainSamples, stage3Cal, heldOutPull, stage3Cal)
        println(
            "ME7 BACKTEST [${heldOutPull.sourceFile} ${heldOutPull.startRpm.toInt()}-${heldOutPull.peakRpm.toInt()} RPM, n=${report.sampleCount}]: " +
                "boostRMSE=${String.format(java.util.Locale.ROOT, "%.1f", report.boostRmseMbar)} mbar, " +
                "loadRMSE=${String.format(java.util.Locale.ROOT, "%.1f", report.loadRmsePct)}%, " +
                "peakBoost logged=${String.format(java.util.Locale.ROOT, "%.0f", report.loggedPeakBoostMbar)} vs pred=${String.format(java.util.Locale.ROOT, "%.0f", report.predictedPeakBoostMbar)} mbar"
        )

        assertTrue(report.sampleCount >= 12)
        assertTrue(report.boostRmseMbar.isFinite() && report.boostRmseMbar < 180.0, "ME7 boost RMSE too high: ${report.boostRmseMbar}")
        assertTrue(report.loadRmsePct.isFinite() && report.loadRmsePct < 18.0, "ME7 load RMSE too high: ${report.loadRmsePct}")

        val mismatchedPlant = EnginePlantCalibrator.calibrate(trainSamples, stockCal)
        assertTrue(
            mismatchedPlant.summary.warnings.any { it.contains("exceeds Base BIN ceiling", ignoreCase = true) },
            "Expected mismatch warning when stock BIN is paired with Stage 3+ logs: ${mismatchedPlant.summary.warnings}"
        )
        val stockToStage3 = ClosedLoopEngineSimulator.compareBins(mismatchedPlant, stockCal, stage3Cal)
        assertTrue(
            stockToStage3.candidateResult.metrics.peakBoostMbar > stockToStage3.baseResult.metrics.peakBoostMbar + 500.0,
            "Stock 551M -> Stage 3+ must increase peak boost by > 500 mbar"
        )
    }

    // ── 5. External Boost Controller (0% WGDC / MBC) & LDRXN_1_A PSI Guard ─

    @Test
    fun `external boost controller with zero WGDC calibrates full 2500 mbar boost without 1400 mbar clamping`() {
        val base = syntheticBaseCal(ldrxnVal = 320.0, kfmirlMax = 340.0)
        val samples = (0..80).map { i ->
            val rpm = 2400.0 + i * 50.0
            val spool = ((rpm - 2200.0) / 1800.0).coerceIn(0.15, 1.0)
            val relBoost = 2550.0 * spool
            EngineLogSample(
                timeSec = i * 0.05,
                rpm = rpm,
                throttlePct = 100.0,
                baroMbar = 1000.0,
                iatC = 25.0,
                requestedLoadPct = 320.0 * spool,
                actualLoadPct = 310.0 * spool,
                requestedMapMbar = 1000.0 + relBoost,
                actualMapMbar = 1000.0 + relBoost,
                wgdcPct = 0.0,
                gear = 3,
                sourceFile = "ebc_pull.csv"
            )
        }
        val plant = EnginePlantCalibrator.calibrate(samples, base)
        assertTrue(plant.turbo.isExternalBoostControl, "0% WGDC under 2550 mbar boost must flag external boost control")
        assertTrue(
            plant.summary.warnings.any { it.contains("external/fixed boost control", ignoreCase = true) },
            "Expected external boost warning, got: ${plant.summary.warnings}"
        )
        val sim = ClosedLoopEngineSimulator.simulatePull(plant, base)
        assertTrue(
            sim.metrics.peakBoostMbar > 2350.0,
            "External boost plant must preserve full ~2550 mbar boost instead of clamping at 1400, got ${sim.metrics.peakBoostMbar}"
        )
        // The warning's promise: the controller is not the ECU's, so its duty maps change nothing.
        val shut = base.copy(kfldrl = Map3d(base.kfldrl!!).apply { zAxis.forEach { it.fill(0.0) } })
        val open = base.copy(kfldrl = Map3d(base.kfldrl!!).apply { zAxis.forEach { it.fill(95.0) } })
        val boost = listOf(shut, open).map { cal -> ClosedLoopEngineSimulator.simulatePull(plant, cal).steps.associate { it.rpm.toInt() / 250 to it.pvdksMbar } }
        for ((rpm, pressure) in boost[0]) boost[1][rpm]?.let { assertEquals(pressure, it, 15.0, "at ${rpm * 250} rpm") }
    }

    @Test
    fun `LDRXN_1_A percent table wins over PSI display alias and KFLDHBN caps requested pressure`() {
        val rpmAxis = arrayOf(2000.0, 4000.0, 6000.0)
        val zAxisPct = data.parser.xdf.AxisDefinition(
            id = "z", type = 0, address = 0, indexCount = 3, sizeBits = 16,
            rowCount = 1, columnCount = 3, unit = "%", equation = "X", varId = "X", axisValues = emptyList()
        )
        val psiAliasDef = data.parser.xdf.TableDefinition(
            tableName = "LDRXN_1_A",
            tableDescription = "Maximum specified load (PSI)",
            xAxis = null,
            yAxis = null,
            zAxis = zAxisPct
        )
        val pctLoadDef = data.parser.xdf.TableDefinition(
            tableName = "LDRXN_1_A",
            tableDescription = "Maximum specified load",
            xAxis = null,
            yAxis = null,
            zAxis = zAxisPct
        )
        val mapList = listOf(
            psiAliasDef to Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(25.0, 52.4, 52.4))),
            pctLoadDef to Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(180.0, 370.0, 370.0)))
        )
        val snap = EcuCalibrationSnapshot.fromMapList(mapList, EcuPlatform.ME7, label = "5120 Test", profile = null)
        assertTrue(
            snap.ldrxnAt(5000.0) != null && abs(snap.ldrxnAt(5000.0)!! - 370.0) < 0.5,
            "LDRXN_1_A must pick 370% load table instead of 52.4 PSI alias, got ${snap.ldrxnAt(5000.0)}"
        )

        val highLdrxn = syntheticBaseCal(ldrxnVal = 260.0, kfmirlMax = 280.0)
        val hbnCapped = highLdrxn.copy(
            label = "HBN Capped",
            kfldhbn = Map3d(arrayOf(2000.0, 6500.0), arrayOf(10.0, 60.0), arrayOf(
                arrayOf(2.0, 2.0),
                arrayOf(2.0, 2.0)
            ))
        )
        val plant = EnginePlantCalibrator.calibrate(generateSyntheticLogs(), highLdrxn)
        val cmp = ClosedLoopEngineSimulator.compareBins(plant, highLdrxn, hbnCapped)
        assertTrue(
            cmp.candidateResult.metrics.peakBoostMbar < cmp.baseResult.metrics.peakBoostMbar - 250.0,
            "2.0 PR KFLDHBN ceiling must cap boost well below uncapped 260% LDRXN: " +
                "base=${cmp.baseResult.metrics.peakBoostMbar}, hbn=${cmp.candidateResult.metrics.peakBoostMbar}"
        )
    }

    // ── 6. Real MED17 Held-Out Backtest & Stock -> Stage 1/2/3 Progression ──

    @Test
    @RequiresPrivateTestData
    fun `real MED17 404E held-out DS1 backtest and Stock vs OTS Stage progression`() {
        val xdfFile = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val stage1Bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-1.bin")
        val stage2Bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-2.bin")
        val stage3Bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-3-alpha.bin")
        val sameCarLog = PrivateTestData.file("example/med17/logs/stock-moderate/2023-05-19_21.31.12_log.csv")

        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val stockCal = EcuCalibrationSnapshot.fromBin(stockBin, defs, EcuPlatform.MED17, label = "404E Stock")
        val stage1Cal = EcuCalibrationSnapshot.fromBin(stage1Bin, defs, EcuPlatform.MED17, label = "OTS Stage 1")
        val stage2Cal = EcuCalibrationSnapshot.fromBin(stage2Bin, defs, EcuPlatform.MED17, label = "OTS Stage 2")
        val stage3Cal = EcuCalibrationSnapshot.fromBin(stage3Bin, defs, EcuPlatform.MED17, label = "OTS Stage 3")

        assertTrue(stockCal.klmdmxnmot != null && stockCal.kfrlxtsrn != null && stockCal.kfvntuxs != null && stockCal.pvdsrxabs != null)

        val carSamples = PlantLogLoader.loadFiles(listOf(sameCarLog), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)
        val carPulls = PlantLogLoader.segmentWotPulls(carSamples)
        assertTrue(carPulls.size >= 2, "Expected >= 2 same-car MED17 WOT pulls in ${sameCarLog.name}, got ${carPulls.size}")

        // Hold out one full WOT pull and evaluate on its matching OTS Stage 2 calibration
        val heldOutPull = carPulls.first()
        val heldOutTimes = heldOutPull.samples.map { it.timeSec }.toHashSet()
        val trainSamples = carSamples.filter { it.timeSec !in heldOutTimes }
        assertTrue(trainSamples.isNotEmpty())

        val report = PlantBacktestValidator.backtest(trainSamples, stage2Cal, heldOutPull, stage2Cal)
        println(
            "MED17 BACKTEST [${heldOutPull.sourceFile} ${heldOutPull.startRpm.toInt()}-${heldOutPull.peakRpm.toInt()} RPM, n=${report.sampleCount}]: " +
                "boostRMSE=${String.format(java.util.Locale.ROOT, "%.1f", report.boostRmseMbar)} mbar (bias=${String.format(java.util.Locale.ROOT, "%+.1f", report.boostBiasMbar)}), " +
                "loadRMSE=${String.format(java.util.Locale.ROOT, "%.1f", report.loadRmsePct)}%, " +
                "peakBoost logged=${String.format(java.util.Locale.ROOT, "%.0f", report.loggedPeakBoostMbar)} vs pred=${String.format(java.util.Locale.ROOT, "%.0f", report.predictedPeakBoostMbar)} mbar, " +
                "dur logged=${String.format(java.util.Locale.ROOT, "%.2f", report.loggedDurationSec)}s vs pred=${String.format(java.util.Locale.ROOT, "%.2f", report.predictedDurationSec)}s"
        )

        assertTrue(report.sampleCount >= 12)
        assertTrue(report.boostRmseMbar.isFinite() && report.boostRmseMbar < 130.0, "MED17 Stage 2 boost RMSE too high: ${report.boostRmseMbar}")
        assertTrue(report.loadRmsePct.isFinite() && report.loadRmsePct < 14.0, "MED17 Stage 2 load RMSE too high: ${report.loadRmsePct}")
        assertTrue(
            abs(report.predictedPeakBoostMbar - report.loggedPeakBoostMbar) < 80.0,
            "MED17 Stage 2 peak boost should match within 80 mbar: log=${report.loggedPeakBoostMbar} pred=${report.predictedPeakBoostMbar}"
        )

        // Verify monotonic Stock -> OTS Stage 1 -> OTS Stage 2 -> OTS Stage 3 progression!
        val plant = EnginePlantCalibrator.calibrate(carSamples, stockCal)
        val cmp1 = ClosedLoopEngineSimulator.compareBins(plant, stockCal, stage1Cal)
        val cmp2 = ClosedLoopEngineSimulator.compareBins(plant, stockCal, stage2Cal)
        val cmp3 = ClosedLoopEngineSimulator.compareBins(plant, stockCal, stage3Cal)

        val stockHp = cmp1.baseResult.metrics.peakPowerHp
        val stg1Hp = cmp1.candidateResult.metrics.peakPowerHp
        val stg2Hp = cmp2.candidateResult.metrics.peakPowerHp
        val stg3Hp = cmp3.candidateResult.metrics.peakPowerHp

        assertTrue(cmp2.mapChanges.any { it.mapName == "KLMDMXNMOT" }, "Stock -> Stage 2 must detect KLMDMXNMOT diff")
        assertTrue(cmp2.mapChanges.any { it.mapName == "KFRLXTSRN" }, "Stock -> Stage 2 must detect KFRLXTSRN diff")
        assertTrue(cmp2.mapChanges.any { it.mapName == "KFVNTUXS" }, "Stock -> Stage 2 must detect KFVNTUXS diff")
        assertTrue(
            cmp2.candidateResult.metrics.peakBoostMbar > cmp2.baseResult.metrics.peakBoostMbar + 120.0,
            "OTS Stage 2 must raise boost meaningfully over Stock: ${cmp2.baseResult.metrics.peakBoostMbar} -> ${cmp2.candidateResult.metrics.peakBoostMbar}"
        )
        assertTrue(
            stockHp < stg1Hp && stg1Hp < stg2Hp && stg2Hp < stg3Hp,
            "Expected monotonic Stock < Stage 1 < Stage 2 < Stage 3 HP: $stockHp < $stg1Hp < $stg2Hp < $stg3Hp"
        )
    }

    @Test
    fun `zeroed KFLDRL base tune supplemented with active WGDC logs preserves spring boost and models N75-enabled candidate`() {
        val baseBin = File("example/me7/bin/8D0907551M-0002.bin")
        val baseXdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val defs = baseXdf.inputStream().use { data.parser.xdf.XdfParser.parseToList(it).second }
        val stockSnap = EcuCalibrationSnapshot.fromBin(baseBin, defs, EcuPlatform.ME7, "N75 Active Candidate")

        // Base tune has KFLDRL zeroed out (deliberate wastegate-spring-only tune)
        val zeroKfldrl = stockSnap.kfldrl!!.let { m ->
            domain.math.map.Map3d(
                m.xAxis.copyOf(),
                m.yAxis.copyOf(),
                Array(m.zAxis.size) { r -> Array(m.zAxis[r].size) { 0.0 } }
            )
        }
        val springBaseSnap = stockSnap.copy(label = "Spring-Only Base", kfldrl = zeroKfldrl)

        // Base logs ran 0% WGDC making ~2550 mbar relative boost (wastegate spring pressure)
        val springBaseSamples = (0 until 60).map { i ->
            val rpm = 2400.0 + i * 65.0
            val spool = ((rpm - 2000.0) / 2200.0).coerceIn(0.25, 1.0)
            val relBoost = 2550.0 * spool
            EngineLogSample(
                timeSec = i * 0.05, rpm = rpm, throttlePct = 100.0, baroMbar = 1000.0, iatC = 25.0,
                requestedLoadPct = 320.0 * spool, actualLoadPct = 300.0 * spool,
                requestedMapMbar = 1000.0 + relBoost + 200.0, actualMapMbar = 1000.0 + relBoost,
                wgdcPct = 0.0, gear = 3, sourceFile = "spring_base.csv"
            )
        }

        // Earlier same-car logs ran 60-90% WGDC making ~3050 mbar relative boost
        val activeWgdcSamples = (0 until 60).map { i ->
            val rpm = 2400.0 + i * 65.0
            val spool = ((rpm - 2000.0) / 1800.0).coerceIn(0.35, 1.0)
            val wgdc = if (rpm < 4200.0) 90.0 else 65.0
            val relBoost = 3050.0 * spool
            EngineLogSample(
                timeSec = i * 0.05, rpm = rpm, throttlePct = 100.0, baroMbar = 1000.0, iatC = 25.0,
                requestedLoadPct = 350.0 * spool, actualLoadPct = 340.0 * spool,
                requestedMapMbar = 1000.0 + relBoost, actualMapMbar = 1000.0 + relBoost,
                wgdcPct = wgdc, gear = 3, sourceFile = "earlier_active_n75.csv"
            )
        }

        val plant = EnginePlantCalibrator.calibrate(
            samples = springBaseSamples,
            baseCalibration = springBaseSnap,
            history = listOf(RevisionPulls(309, PlantLogLoader.segmentWotPulls(activeWgdcSamples)))
        )
        assertTrue(!plant.turbo.isExternalBoostControl, "Supplemented zero-KFLDRL tune must not be flagged external boost")
        assertTrue(plant.summary.notes.any { it.contains("Rev. 309") })

        // Compare spring-only base vs N75-enabled high-boost candidate (5120-style uncapped LDRXN/KFLDHBN/KFMIRL)
        val highLoadCand = stockSnap.copy(
            ldrxn = stockSnap.ldrxn?.let { m ->
                domain.math.map.Map3d(m.xAxis.copyOf(), m.yAxis.copyOf(), Array(m.zAxis.size) { Array(m.zAxis[0].size) { 360.0 } })
            },
            kfldhbn = stockSnap.kfldhbn?.let { m ->
                domain.math.map.Map3d(m.xAxis.copyOf(), m.yAxis.copyOf(), Array(m.zAxis.size) { Array(m.zAxis[0].size) { 4.8 } })
            },
            kfmirl = null,
            kfmiop = null
        )
        val cmp = ClosedLoopEngineSimulator.compareBins(plant, springBaseSnap, highLoadCand)
        assertEquals(0.0, cmp.baseResult.steps.maxOf { it.wgdcPct }, 1e-6, "Zeroed KFLDRL base must command 0% WGDC")
        assertTrue(
            cmp.baseResult.metrics.peakBoostMbar > 2350.0,
            "Base spring boost must stay near ~2550 mbar, got ${cmp.baseResult.metrics.peakBoostMbar}"
        )
        assertTrue(
            cmp.candidateResult.steps.maxOf { it.wgdcPct } > 30.0,
            "N75-enabled candidate must command real WGDC (>30%), got ${cmp.candidateResult.steps.maxOf { it.wgdcPct }}"
        )
        assertTrue(
            cmp.candidateResult.metrics.peakBoostMbar > cmp.baseResult.metrics.peakBoostMbar + 150.0,
            "N75-enabled candidate must build meaningfully more boost than 0% WGDC base: " +
                "${cmp.baseResult.metrics.peakBoostMbar} -> ${cmp.candidateResult.metrics.peakBoostMbar}"
        )
    }

    @Test
    fun `EnginePlantCalibrator delegates baseLoadCeilingPct to EcuSimulatorAdapter for ME7 and MED17 mismatch warnings`() {
        val rpmAxis = arrayOf(2000.0, 5000.0, 7000.0)
        val highLoadSamples = (0 until 20).map { i ->
            EngineLogSample(
                timeSec = i * 0.05,
                rpm = 3000.0 + i * 150.0,
                throttlePct = 100.0,
                baroMbar = 1000.0,
                iatC = 30.0,
                requestedLoadPct = 260.0,
                actualLoadPct = 260.0,
                requestedMapMbar = 2500.0,
                actualMapMbar = 2500.0,
                wgdcPct = 70.0,
                gear = 3,
                sourceFile = "stage3.csv"
            )
        }

        // ME7: ceiling comes from LDRXN at the requested RPM (170% at 5000 RPM, 140% at 2000 RPM)
        val me7Snap = EcuCalibrationSnapshot(
            label = "ME7 Stock",
            platform = EcuPlatform.ME7,
            ldrxn = domain.math.map.Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(140.0, 170.0, 160.0)))
        )
        val me7Sim = ecu.registry.EcuModules.forPlatform(EcuPlatform.ME7).simulator
        assertEquals(170.0, me7Sim.baseLoadCeilingPct(me7Snap, 5000.0, 30.0, 3)!!, 1e-6)
        assertEquals(140.0, me7Sim.baseLoadCeilingPct(me7Snap, 2000.0, 30.0, 3)!!, 1e-6)
        val me7Plant = EnginePlantCalibrator.calibrate(highLoadSamples, me7Snap)
        assertTrue(
            me7Plant.summary.warnings.any { it.contains("exceeds Base BIN ceiling (~170%)") },
            "ME7 base ceiling mismatch warning expected, got: ${me7Plant.summary.warnings}"
        )

        // MED17: ceiling varies with RPM, IAT, and gear (KLMDMXNMOT, KFMDRLMXNMOT, KFMIRL, KFRLXTSRN)
        val tqAxis = arrayOf(50.0, 75.0, 85.0, 100.0)
        val iatAxis = arrayOf(20.0, 40.0, 60.0)
        val gearAxis = arrayOf(1.0, 3.0)
        val med17Snap = EcuCalibrationSnapshot(
            label = "MED17 Stock",
            platform = EcuPlatform.MED17,
            klmdmxnmot = domain.math.map.Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(95.0, 85.0, 75.0))),
            kfmdrlmxnmot = domain.math.map.Map3d(
                gearAxis,
                rpmAxis,
                arrayOf(
                    arrayOf(65.0, 95.0), // 2000 rpm: gear1=65%, gear3=95%
                    arrayOf(60.0, 85.0), // 5000 rpm: gear1=60%, gear3=85%
                    arrayOf(55.0, 75.0)  // 7000 rpm: gear1=55%, gear3=75%
                )
            ),
            kfmirl = domain.math.map.Map3d(
                tqAxis,
                rpmAxis,
                arrayOf(
                    arrayOf(100.0, 170.0, 210.0, 260.0), // 2000 rpm
                    arrayOf(110.0, 180.0, 200.0, 250.0), // 5000 rpm (at 85% tq = 200%)
                    arrayOf(90.0, 150.0, 175.0, 220.0)   // 7000 rpm (at 75% tq = 150%)
                )
            ),
            kfrlxtsrn = domain.math.map.Map3d(
                iatAxis,
                rpmAxis,
                arrayOf(
                    arrayOf(240.0, 220.0, 190.0), // 2000 rpm
                    arrayOf(210.0, 170.0, 140.0), // 5000 rpm (at 30C = 190%, at 60C = 140%)
                    arrayOf(200.0, 165.0, 130.0)  // 7000 rpm
                )
            )
        )
        val med17Sim = ecu.registry.EcuModules.forPlatform(EcuPlatform.MED17).simulator
        // At 5000 rpm, 30C IAT, gear 3: fromTq=200%, fromTemp=190% -> min=190%
        assertEquals(190.0, med17Sim.baseLoadCeilingPct(med17Snap, 5000.0, 30.0, 3)!!, 1e-6)
        // Sensitive to IAT (60C -> fromTemp=140% < fromTq=200%)
        assertEquals(140.0, med17Sim.baseLoadCeilingPct(med17Snap, 5000.0, 60.0, 3)!!, 1e-6)
        // Sensitive to RPM (7000 rpm, 20C -> fromTq=150% < fromTemp=200%)
        assertEquals(150.0, med17Sim.baseLoadCeilingPct(med17Snap, 7000.0, 20.0, 3)!!, 1e-6)
        // Sensitive to gear (gear 1 at 5000 rpm -> kfmdrlmxnmot=60% -> kfmirl(5000,60)=138% < fromTemp=190%)
        assertEquals(138.0, med17Sim.baseLoadCeilingPct(med17Snap, 5000.0, 30.0, 1)!!, 1e-6)
        // Partial-null & both-null cases (including tqLim == null while kfmirl != null):
        assertEquals(200.0, med17Sim.baseLoadCeilingPct(med17Snap.copy(kfrlxtsrn = null), 5000.0, 30.0, 3)!!, 1e-6)
        assertEquals(190.0, med17Sim.baseLoadCeilingPct(med17Snap.copy(kfmirl = null), 5000.0, 30.0, 3)!!, 1e-6)
        assertEquals(190.0, med17Sim.baseLoadCeilingPct(med17Snap.copy(klmdmxnmot = null, kfmdrlmxnmot = null), 5000.0, 30.0, 3)!!, 1e-6)
        assertEquals(null, med17Sim.baseLoadCeilingPct(med17Snap.copy(kfmirl = null, kfrlxtsrn = null), 5000.0, 30.0, 3))

        val med17Plant = EnginePlantCalibrator.calibrate(highLoadSamples, med17Snap)
        assertTrue(
            med17Plant.summary.warnings.any { it.contains("exceeds Base BIN ceiling (~190%)") },
            "MED17 base ceiling mismatch warning expected (~190%), got: ${med17Plant.summary.warnings}"
        )

        // MED17 when KFMIRL(KLMDMXNMOT) (160%) is stricter than KFRLXTSRN (240%): min = 160%
        val med17TqStricter = med17Snap.copy(
            kfmirl = domain.math.map.Map3d(tqAxis, rpmAxis, Array(3) { arrayOf(100.0, 140.0, 160.0, 220.0) }),
            kfrlxtsrn = domain.math.map.Map3d(iatAxis, rpmAxis, Array(3) { arrayOf(240.0, 240.0, 240.0) })
        )
        assertEquals(160.0, med17Sim.baseLoadCeilingPct(med17TqStricter, 5000.0, 30.0, 3)!!, 1e-6)
        val med17TqPlant = EnginePlantCalibrator.calibrate(highLoadSamples, med17TqStricter)
        assertTrue(
            med17TqPlant.summary.warnings.any { it.contains("exceeds Base BIN ceiling (~160%)") },
            "MED17 torque-limited base ceiling (~160%) expected, got: ${med17TqPlant.summary.warnings}"
        )
    }

    @Test
    fun `unlabeled horizontal and vertical MLHFM curves fall back to uniform 0-5V ADC grid with MLOFS support`() {
        // 1. Horizontal 1xN signed net curve (mirrors Volvo 2350WRHJ.xdf [MLHFM] with all-zero XDF voltage labels)
        val zeroLabels = Array(5) { 0.0 }
        val baseFlows = arrayOf(-100.0, 50.0, 400.0, 1200.0, 2400.0)
        val candFlows = Array(5) { i -> baseFlows[i] * 1.10 }
        val baseMlhfm = domain.math.map.Map3d(zeroLabels, emptyArray(), arrayOf(baseFlows))
        val candMlhfm = domain.math.map.Map3d(zeroLabels, emptyArray(), arrayOf(candFlows))

        val baseSnap = EcuCalibrationSnapshot(label = "Volvo Base", platform = EcuPlatform.ME7, mlhfm = baseMlhfm)
        val candSnap = EcuCalibrationSnapshot(label = "Volvo +10% MAF", platform = EcuPlatform.ME7, mlhfm = candMlhfm)

        // Probe endpoints (0V, 5V) as well as center (2.5V) so wrong 1..4V or off-by-one grids cannot pass
        assertEquals(0.0, kotlin.test.assertNotNull(baseSnap.mlhfmVoltageForFlow(-100.0)), 1e-6)
        assertEquals(2.5, kotlin.test.assertNotNull(baseSnap.mlhfmVoltageForFlow(400.0)), 1e-6)
        assertEquals(5.0, kotlin.test.assertNotNull(baseSnap.mlhfmVoltageForFlow(2400.0)), 1e-6)
        assertEquals(-100.0, kotlin.test.assertNotNull(baseSnap.mlhfmAt(0.0)), 1e-6)
        assertEquals(400.0, kotlin.test.assertNotNull(baseSnap.mlhfmAt(2.5)), 1e-6)
        assertEquals(2400.0, kotlin.test.assertNotNull(baseSnap.mlhfmAt(5.0)), 1e-6)

        // Labeled non-uniform voltage breakpoints must use MlhfmCurve.toColumn fast path, NOT uniform 0..5V grid
        val nonUniformVolts = arrayOf(0.0, 1.0, 2.0, 4.5, 5.0)
        val nonUniformFlows = arrayOf(0.0, 100.0, 300.0, 1000.0, 1500.0)
        val labeledSnap = EcuCalibrationSnapshot(
            label = "Non-uniform labeled",
            platform = EcuPlatform.ME7,
            mlhfm = domain.math.map.Map3d(emptyArray(), nonUniformVolts, Array(5) { i -> arrayOf(nonUniformFlows[i]) })
        )
        assertEquals(300.0, kotlin.test.assertNotNull(labeledSnap.mlhfmAt(2.0)), 1e-6)
        assertEquals(4.5, kotlin.test.assertNotNull(labeledSnap.mlhfmVoltageForFlow(1000.0)), 1e-6)

        val fueling = FuelingPlantModel(
            rpmGrid = doubleArrayOf(2000.0, 6000.0),
            loadGrid = doubleArrayOf(50.0, 200.0),
            baseTrimFactorGrid = Array(2) { doubleArrayOf(1.0, 1.0) },
            targetLambdaGrid = Array(2) { doubleArrayOf(1.0, 0.82) },
            globalMedianTrimFactor = 1.0,
            fuelSampleCount = 50,
            hasWidebandClosedLoopWot = false,
            pfiShareByRpm = null,
            refBatteryVolts = 14.0,
            refEthanolPct = 10.0
        )
        assertEquals(1.0, fueling.mlhfmAirflowRatio(baseSnap, baseSnap, 400.0), 1e-6)
        assertEquals(1.10, fueling.mlhfmAirflowRatio(baseSnap, candSnap, 400.0), 1e-3)

        // 2. Unlabeled raw 0.1*X MLHFM with Bosch HFM5 MLOFS=200 kg/h offset:
        //    detectMlofsKgH must still detect 200 kg/h so +20% physical scaling yields 1.20x across all flows
        val baseRaw = arrayOf(200.0, 300.0, 600.0, 1200.0, 2200.0)
        val candRaw = Array(5) { i -> 200.0 + 1.20 * (baseRaw[i] - 200.0) }
        val baseRawMlhfm = domain.math.map.Map3d(zeroLabels, emptyArray(), arrayOf(baseRaw))
        val candRawMlhfm = domain.math.map.Map3d(zeroLabels, emptyArray(), arrayOf(candRaw))
        assertEquals(200.0, domain.model.mlhfm.MlhfmCurve.detectMlofsKgH(baseRawMlhfm), 1e-6)
        val baseRawSnap = EcuCalibrationSnapshot(label = "Raw Base", platform = EcuPlatform.ME7, mlhfm = baseRawMlhfm)
        val candRawSnap = EcuCalibrationSnapshot(label = "Raw +20%", platform = EcuPlatform.ME7, mlhfm = candRawMlhfm)
        for (flow in listOf(100.0, 250.0, 400.0, 800.0)) {
            assertEquals(1.20, fueling.mlhfmAirflowRatio(baseRawSnap, candRawSnap, flow), 1e-3, "MLOFS=200 ratio at $flow kg/h")
        }

        // 3. Vertical Nx1 unlabeled MLHFM curve falls back to uniform 0..5V ADC grid cleanly (including endpoints & MLOFS=200)
        val vertBase = domain.math.map.Map3d(emptyArray(), zeroLabels, Array(5) { i -> arrayOf(baseFlows[i]) })
        val vertCand = domain.math.map.Map3d(emptyArray(), zeroLabels, Array(5) { i -> arrayOf(candFlows[i]) })
        val vertBaseSnap = EcuCalibrationSnapshot(label = "Vert Base", platform = EcuPlatform.ME7, mlhfm = vertBase)
        val vertCandSnap = EcuCalibrationSnapshot(label = "Vert +10%", platform = EcuPlatform.ME7, mlhfm = vertCand)
        assertEquals(0.0, kotlin.test.assertNotNull(vertBaseSnap.mlhfmVoltageForFlow(-100.0)), 1e-6)
        assertEquals(2.5, kotlin.test.assertNotNull(vertBaseSnap.mlhfmVoltageForFlow(400.0)), 1e-6)
        assertEquals(5.0, kotlin.test.assertNotNull(vertBaseSnap.mlhfmVoltageForFlow(2400.0)), 1e-6)
        assertEquals(-100.0, kotlin.test.assertNotNull(vertBaseSnap.mlhfmAt(0.0)), 1e-6)
        assertEquals(400.0, kotlin.test.assertNotNull(vertBaseSnap.mlhfmAt(2.5)), 1e-6)
        assertEquals(2400.0, kotlin.test.assertNotNull(vertBaseSnap.mlhfmAt(5.0)), 1e-6)
        assertEquals(1.10, fueling.mlhfmAirflowRatio(vertBaseSnap, vertCandSnap, 400.0), 1e-3)
        val vertRaw = domain.math.map.Map3d(emptyArray(), zeroLabels, Array(5) { i -> arrayOf(baseRaw[i]) })
        assertEquals(200.0, domain.model.mlhfm.MlhfmCurve.detectMlofsKgH(vertRaw), 1e-6)

        // 4. Invalid shapes (empty, 1x1, 2x2, ragged Nx1 with 200.0 in [0][0]) and non-finite (NaN/+Inf, horiz & vert)
        //    must return null / 0.0 cleanly (using 200.0 in [0][0] so shape guards are not masked by value range!)
        val malformedMaps = listOf(
            domain.math.map.Map3d(emptyArray(), emptyArray(), emptyArray()),
            domain.math.map.Map3d(arrayOf(0.0), emptyArray(), arrayOf(arrayOf(200.0))),
            domain.math.map.Map3d(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0), arrayOf(arrayOf(200.0, 250.0), arrayOf(300.0, 400.0))),
            domain.math.map.Map3d(emptyArray(), arrayOf(0.0, 0.0, 0.0), arrayOf(arrayOf(200.0), arrayOf(300.0, 350.0), arrayOf(500.0))),
            domain.math.map.Map3d(emptyArray(), arrayOf(0.0, 0.0, 0.0), arrayOf(arrayOf(200.0), emptyArray(), arrayOf(500.0))),
            domain.math.map.Map3d(zeroLabels, emptyArray(), arrayOf(arrayOf(200.0, 300.0, Double.NaN, 500.0, 1000.0))),
            domain.math.map.Map3d(zeroLabels, emptyArray(), arrayOf(arrayOf(200.0, 300.0, Double.POSITIVE_INFINITY, 500.0, 1000.0))),
            domain.math.map.Map3d(emptyArray(), arrayOf(0.0, 0.0, 0.0), arrayOf(arrayOf(200.0), arrayOf(Double.NaN), arrayOf(500.0))),
        )
        for (bad in malformedMaps) {
            val badSnap = EcuCalibrationSnapshot(label = "Bad", platform = EcuPlatform.ME7, mlhfm = bad)
            assertEquals(null, badSnap.mlhfmAt(2.5))
            assertEquals(null, badSnap.mlhfmVoltageForFlow(400.0))
            assertEquals(0.0, domain.model.mlhfm.MlhfmCurve.detectMlofsKgH(bad), 1e-6)
        }
    }
}
