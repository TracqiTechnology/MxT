package domain.model

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.fkkvs.FkkvsSample
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimRowWeights
import domain.model.fueltrim.FuelTrimSettings
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.me7.Hack5120Mode
import domain.model.me7.MapSensorWizard
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.model.mlhfm.MlhfmCurve
import domain.model.mlhfm.MlhfmFitter
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.model.optimizer.OptimizerCalculator
import domain.model.pfi.FuelRailDiagnostics
import domain.model.pfi.PfiShareCalculator
import domain.model.presets.FuelPresets
import domain.model.presets.InjectorPresets
import domain.model.simulator.EnvironmentalCorrector
import domain.model.simulator.PidSimulator
import domain.model.simulator.SafetyModeDetector
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.SimulationConditions
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Targeted unit-test suite covering every Bosch Funktionsrahmen domain fix and new tuning
 * capability implemented across ME7.1 and MED17.1.62.
 */
class DomainAuditImprovementsTest {

    private fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double): Map3d =
        Map3d(
            x.toTypedArray(),
            y.toTypedArray(),
            Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } }
        )

    private fun dummyDef(name: String, desc: String = "", unit: String = "%"): TableDefinition =
        TableDefinition(
            tableName = name,
            tableDescription = desc,
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z",
                type = 0,
                address = 0x1000,
                indexCount = 1,
                sizeBits = 16,
                rowCount = 1,
                columnCount = 1,
                unit = unit,
                equation = "X",
                varId = "X",
                axisValues = emptyList()
            )
        )

    // ── 1. SafetyModeDetector & PidSimulator ──────────────────────────────

    @Test
    fun `SafetyModeDetector ignores normal high boost and flags true overboost above requested`() {
        val normalHighBoost = (0 until 20).map { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = 3000.0 + i * 150.0,
                requestedLoad = 220.0,
                actualLoad = 218.0,
                requestedMap = 3000.0,
                actualMap = 3020.0, // 3 bar abs, only +20 mbar over request -> NOT overboost!
                barometricPressure = 1013.0,
                wgdc = 75.0,
                throttleAngle = 100.0
            )
        }
        val clean = SafetyModeDetector.detect(normalHighBoost)
        assertEquals(0, clean.overloadCount, "Normal 3000 mbar pull tracking target must not trigger OVERLOAD")

        val trueOverboost = normalHighBoost.mapIndexed { idx, e ->
            if (idx in 8..10) e.copy(actualMap = e.requestedMap + 350.0) else e
        }
        val flagged = SafetyModeDetector.detect(trueOverboost)
        assertEquals(3, flagged.overloadCount, "Actual exceeding requested by >250 mbar must flag OVERLOAD")
    }

    @Test
    fun `PidSimulator respects real timestamps, q0 P-gain, imaxLimit windup, and MED17 KFLDRQ2 gate`() {
        val entries = (0 until 25).map { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = 2000.0 + i * 180.0,
                requestedLoad = 200.0,
                actualLoad = 150.0 + i * 2.0,
                requestedMap = 2500.0,
                actualMap = 1800.0 + i * 25.0,
                barometricPressure = 1013.0,
                wgdc = 80.0,
                throttleAngle = 100.0,
                timestampSec = i * 0.05 // 50 ms real logging cadence
            )
        }
        val rpms = doubleArrayOf(1500.0, 3000.0, 5000.0, 7000.0)
        val relP = doubleArrayOf(0.0, 500.0, 1000.0, 1500.0, 2000.0)
        val q0Low = map2d(relP, rpms) { _, _ -> 0.5 }
        val q0High = map2d(relP, rpms) { _, _ -> 2.0 }
        val q1 = map2d(relP, rpms) { _, _ -> 0.45 }
        val q2LowRpm = map2d(relP, rpms) { _, _ -> 0.5 } // non-zero below 2500 RPM
        val imxLow = map2d(relP, rpms) { _, _ -> 20.0 }

        val simLowQ0 = PidSimulator.simulate(entries, q0Low, q1, q2LowRpm, null, imxLow, platform = EcuPlatform.ME7)
        val simHighQ0 = PidSimulator.simulate(entries, q0High, q1, q2LowRpm, null, imxLow, platform = EcuPlatform.ME7)

        assertEquals(50.0, simLowQ0.states[1].timeMs - simLowQ0.states[0].timeMs, 1e-6, "Must integrate using real timestampSec")
        assertTrue(
            simHighQ0.states.first().ldptv > simLowQ0.states.first().ldptv,
            "Higher KFLDRQ0 must yield larger dynamic P-term"
        )
        assertTrue(
            simLowQ0.diagnosis.windupDetected || simLowQ0.states.any { it.lditv >= 19.9 },
            "I-term must clamp against KFLDIMX ceiling"
        )

        val simMed17 = PidSimulator.simulate(entries, q0Low, q1, q2LowRpm, null, imxLow, platform = EcuPlatform.MED17)
        assertTrue(
            simMed17.diagnosis.q2Warnings.isEmpty(),
            "ME7-specific KFLDRQ2 low-RPM warning must be suppressed on MED17"
        )
    }

    // ── 2. InjectorScalingSolver (pressure, TVUB resample, TEMIN) ─────────

    @Test
    fun `InjectorScalingSolver separates rated vs operating pressure, resamples TVUB, and diagnoses TEMIN`() {
        val sameRail = InjectorScalingSolver.computeKrkteScaling(
            InjectorSpec(flowRateCcPerMin = 349.0, fuelPressureBar = 3.0, operatingPressureBar = 4.0, deadTimeMs = 0.8),
            InjectorSpec(flowRateCcPerMin = 850.0, fuelPressureBar = 3.0, operatingPressureBar = 4.0, deadTimeMs = 0.9)
        )
        assertEquals(349.0 / 850.0, sameRail.scaleFactor, 1e-6)

        val raisedRail = InjectorScalingSolver.computeKrkteScaling(
            InjectorSpec(flowRateCcPerMin = 349.0, fuelPressureBar = 3.0, operatingPressureBar = 3.0, deadTimeMs = 0.8),
            InjectorSpec(flowRateCcPerMin = 850.0, fuelPressureBar = 3.0, operatingPressureBar = 4.0, deadTimeMs = 0.9)
        )
        assertEquals((349.0 / 850.0) * sqrt(3.0 / 4.0), raisedRail.scaleFactor, 1e-6)

        val tvub = InjectorScalingSolver.computeTvub(
            InjectorSpec(
                flowRateCcPerMin = 850.0,
                deadTimeMs = 0.85,
                deadTimeVoltageTable = mapOf(8.0 to 2.2, 10.0 to 1.4, 12.0 to 1.0, 14.0 to 0.85, 16.0 to 0.70)
            )
        )
        val nativeTvub = Map3d(
            arrayOf(7.98, 10.02, 11.98, 14.02, 15.98),
            emptyArray(),
            arrayOf(arrayOf(2.0, 1.3, 0.9, 0.7, 0.5))
        )
        val resampled = InjectorScalingSolver.resampleTvubForMap(tvub, nativeTvub)
        assertEquals(5, resampled.zAxis[0].size)
        assertEquals(nativeTvub.xAxis.toList(), resampled.xAxis.toList(), "Must preserve exact native BIN axis")
        assertTrue(resampled.zAxis[0][0] > resampled.zAxis[0][3] && resampled.zAxis[0][3] in 0.80..0.90)

        val teminRec = InjectorScalingSolver.computeTemin(
            krkteMsPerPct = 0.020,
            idleLoadPct = 15.0,
            currentTeminMs = 0.50
        )
        assertNotNull(teminRec.warning, "Must warn when current TEMIN exceeds idle pulse width")
        assertTrue(teminRec.recommendedTeminMs < 0.30, "Recommended TEMIN must sit cleanly below idle te")
    }

    // ── 3. ME7 Fueling (MLOFS, PAVA, E85 Open Loop, KFFWTBR, KFVPDKSD, Alpha-N) ──

    @Test
    fun `MLHFM detects MLOFS offset and PAVA enforces monotone non-decreasing curve`() {
        val mlhfm = Map3d(
            arrayOf(0.0),
            Array(10) { it * 0.5 },
            Array(10) { i -> arrayOf(200.0 + i * i * 25.0) }
        )
        assertEquals(200.0, MlhfmCurve.detectMlofsKgH(mlhfm), 1e-6)

        val noisy = doubleArrayOf(0.0, 10.0, 35.0, 28.0, 30.0, 60.0, 55.0, 90.0)
        val projected = MlhfmFitter.projectNonDecreasingPava(noisy)
        for (i in 1 until projected.size) {
            assertTrue(projected[i] >= projected[i - 1] - 1e-12, "PAVA output must be monotone non-decreasing")
        }
    }

    @Test
    fun `OpenLoopMlhfmCorrectionManager respects E85 stoich AFR and wideband B_lr==1`() {
        val voltages = Array(10) { i -> 0.5 + i * 0.5 }
        val mlhfm = Map3d(
            arrayOf(0.0),
            voltages,
            Array(10) { i -> arrayOf(20.0 + i * i * 40.0) }
        )
        val n = 40
        val timestamps = List(n) { it * 0.05 }
        val me7Log = mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to timestamps,
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 3000.0 + it * 80.0 },
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to List(n) { 2.0 + it * (2.0 / (n - 1)) },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to List(n) { 100.0 + it * 4.0 },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 1.0 },
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to List(n) { 0.80 },
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to List(n) { 10.0 },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(n) { 1.0 },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { 1.0 }
        )
        val afrLog = mapOf(
            data.contract.AfrLogFileContract.TIMESTAMP to timestamps,
            data.contract.AfrLogFileContract.RPM_HEADER to List(n) { 3000.0 + it * 80.0 },
            data.contract.AfrLogFileContract.TPS_HEADER to List(n) { 100.0 },
            data.contract.AfrLogFileContract.BOOST_HEADER to List(n) { 15.0 },
            data.contract.AfrLogFileContract.AFR_HEADER to List(n) { 9.8 * 0.80 * 1.10 }
        )
        val mgr = OpenLoopMlhfmCorrectionManager(
            minThrottleAngle = 80.0,
            minRpm = 2000.0,
            minPointsMe7 = 1,
            minPointsAfr = 1,
            maxAfr = 16.0,
            stoichAfr = 9.8,
            widebandMe75Mode = true,
            cleanBinning = true
        )
        mgr.correct(listOf(AlignedLogs(me7Log, afrLog, 0.0)), mlhfm)
        val corrected = mgr.openLoopCorrection?.correctedMlhfm
        assertNotNull(corrected)
        val idx3v = voltages.indexOfFirst { abs(it - 3.0) < 0.01 }
        assertTrue(
            corrected.zAxis[idx3v][0] > mlhfm.zAxis[idx3v][0] * 1.04,
            "10% lean E85 wideband pull with B_lr==1 must raise MLHFM at 3.0V"
        )
    }

    @Test
    fun `EnvironmentalCorrector looks up KFFWTBR correctly regardless of RPM-on-X or RPM-on-Y`() {
        val rpms = doubleArrayOf(1000.0, 3000.0, 6000.0)
        val loads = doubleArrayOf(20.0, 100.0, 200.0)
        val kffRpmOnX = map2d(rpms, loads) { r, _ -> if (r >= 5000.0) 0.50 else 0.05 }
        val kffRpmOnY = map2d(loads, rpms) { _, r -> if (r >= 5000.0) 0.50 else 0.05 }

        val ftbrX = EnvironmentalCorrector.computeFtbr(20.0, 96.0, 6000.0, 100.0, kffRpmOnX)
        val ftbrY = EnvironmentalCorrector.computeFtbr(20.0, 96.0, 6000.0, 100.0, kffRpmOnY)
        assertEquals(ftbrX, ftbrY, 1e-6, "KFFWTBR lookup must give identical ftbr for both axis conventions")
        assertTrue(ftbrX < EnvironmentalCorrector.computeFtbr(20.0, 96.0, 1000.0, 100.0, kffRpmOnX))
    }

    @Test
    fun `Kfvpdksd WGDC safety detector warns when log is not a wastegate-spring pull`() {
        val log = mapOf(
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(20) { 100.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(20) { 1013.0 },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to List(20) { 65.0 }
        )
        val safety = Kfvpdksd.analyzeWgdcSafety(log)
        assertTrue(safety.isActiveBoostLog, "65% WGDC at WOT must warn that log is not a base-spring pull")
        assertEquals(65.0, safety.maxWgdcAtWot, 1e-6)
        assertNotNull(safety.warningMessage)
    }

    @Test
    fun `AlphaNDiagnostic uses real IAT and fractional rl_w`() {
        val n = 30
        val logData = mapOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 3000.0 + it * 100.0 },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to List(n) { 140.0 + it * 3.0 },
            Me7LogFileContract.Header.THROTTLE_MODEL_AIRFLOW_HEADER to List(n) { 135.0 + it * 3.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 160.0 + it * 0.5 },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 1950.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1013.0 },
            Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER to List(n) { 45.0 }
        )
        val diag = AlphaNDiagnostic.analyze(logData, displacement = 2.7)
        assertNotNull(diag)
        assertTrue(diag.totalSamples > 0)
        assertTrue(diag.recommendations.isNotEmpty())
    }

    // ── 4. MED17 Presets, Fuel Blend, Fuel Trim, PFI Share & Rail Diagnostics ──

    @Test
    fun `MED17 DAZA presets and mass-fraction fuel blend match physical specs`() {
        assertEquals(1077.0, InjectorPresets.DAZA_GDI.flowRateCcPerMin, 1e-6)
        assertEquals(1333.0, InjectorPresets.DNWA_GDI.flowRateCcPerMin, 1e-6)
        assertEquals(145.0, InjectorPresets.DAZA_PFI.flowRateCcPerMin, 1e-6)

        val e85 = FuelPresets.blend(85.0)
        val mEth = 0.85 * FuelPresets.E100.densityGPerCc
        val mGas = 0.15 * FuelPresets.E0.densityGPerCc
        val expectedStoich = (mEth * FuelPresets.E100.stoichAfr + mGas * FuelPresets.E0.stoichAfr) / (mEth + mGas)
        assertEquals(expectedStoich, e85.stoichAfr, 0.05)
    }

    @Test
    fun `FuelTrimAnalyzer supports WOT wideband residuals, DS1 row selection, PFI share, and leaner bank-imbalance wording`() {
        val n = 20
        val logData = mutableMapOf<Med17LogFileContract.Header, List<Double>>(
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 4500.0 },
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 200.0 },
            Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER to List(n) { 1.0 },
            Med17LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { 1.0 },
            Med17LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 0.0 },
            Med17LogFileContract.Header.REQUESTED_LAMBDA_HEADER to List(n) { 0.80 },
            Med17LogFileContract.Header.WIDE_BAND_O2_HEADER to List(n) { 0.88 },
            Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER to List(n) { 0.35 },
            Med17LogFileContract.Header.MAP_SWITCH_HEADER to List(n) { if (it < 10) 1.0 else 2.0 }
        )

        val rows = FuelTrimRowWeights.from(logData, null)
        val switches = setOf(1)
        val res = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = logData,
            settings = FuelTrimSettings(
                minimumSamples = 5,
                trimThresholdPercent = 2.0,
                includeWotWideband = true,
            ),
            rowWeight = { if (rows[it].onSwitches(switches)) 1.0 else 0.0 },
        )
        assertEquals(listOf(1, 2), res.detectedMapSwitches)
        val cell = res.diagnostics.flatMap { it.asList() }.firstOrNull { it.sampleCount > 0 }
        assertNotNull(cell, "WOT wideband cell must be populated when includeWotWideband=true")
        assertEquals(10, cell.sampleCount, "the selection must retain only the 10 switch-1 rows")
        assertTrue(cell.meanTrimPercent in 9.0..11.0, "0.88/0.80 wideband residual should yield ~+10% trim, got ${cell.meanTrimPercent}")
        assertEquals(35.0, cell.avgPfiSharePercent ?: 0.0, 0.5, "Per-cell PFI share must be tracked")

        val bankLog = mapOf(
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to List(20) { 3000.0 },
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to List(20) { 80.0 },
            Med17LogFileContract.Header.STFT_COLUMN_HEADER to List(20) { 1.12 },
            Med17LogFileContract.Header.STFT_BANK1_HEADER to List(20) { 1.12 },
            Med17LogFileContract.Header.STFT_BANK2_HEADER to List(20) { 1.00 },
            Med17LogFileContract.Header.LTFT_COLUMN_HEADER to List(20) { 1.0 }
        )
        val bankRes = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(bankLog, settings = FuelTrimSettings(minimumSamples = 5))
        val bankWarn = bankRes.warnings.firstOrNull { it.contains("Bank", ignoreCase = true) }
        assertNotNull(bankWarn, "12% bank-to-bank trim divergence must emit bank-imbalance warning")
        assertTrue(bankWarn.contains("leaner", ignoreCase = true), "Bank 1 with higher positive trim must be reported as leaner: $bankWarn")
    }

    @Test
    fun `PfiShareCalculator models targetLambda, portDeadTimeMs, DI crank window, and resamples PFI_SPLIT_WARM`() {
        val pfiKrkte = 0.030
        val diKrkte = 0.012
        val base = PfiShareCalculator.calculateInjectionOnTime(
            rpm = 6500.0,
            loadPercent = 280.0,
            pfiSharePercent = 40.0,
            portKrkte = pfiKrkte,
            directKrkte = diKrkte,
            targetLambda = 1.0,
            portDeadTimeMs = 0.8
        )
        val rich = PfiShareCalculator.calculateInjectionOnTime(
            rpm = 6500.0,
            loadPercent = 280.0,
            pfiSharePercent = 40.0,
            portKrkte = pfiKrkte,
            directKrkte = diKrkte,
            targetLambda = 0.78,
            portDeadTimeMs = 0.8
        )
        assertTrue(rich.portOnTimeMs > base.portOnTimeMs, "Richer lambda (0.78) must increase port on-time")
        assertTrue(rich.directOnTimeMs > base.directOnTimeMs, "Richer lambda (0.78) must increase direct on-time")

        val reverse = PfiShareCalculator.reverseCalculate(
            targetDiOnTimeMs = 2.5,
            rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
            loadBins = PfiShareCalculator.EXTENDED_2D_LOAD_BINS,
            portKrkte = pfiKrkte,
            directKrkte = diKrkte,
            targetLambda = 0.80
        )
        val targetMap = map2d(
            doubleArrayOf(20.0, 100.0, 200.0, 300.0),
            doubleArrayOf(1500.0, 3500.0, 5500.0, 7000.0)
        ) { _, _ -> 0.0 }
        val resampled = PfiShareCalculator.resampleForPfiSplitMap(reverse, targetMap)
        assertEquals(targetMap.xAxis.toList(), resampled.xAxis.toList())
        assertEquals(targetMap.yAxis.toList(), resampled.yAxis.toList())
        assertTrue(resampled.zAxis.last().last() > resampled.zAxis.first().first(), "High RPM/load cell must demand higher PFI share")
    }

    @Test
    fun `FuelRailDiagnostics detects HPFP and LPFP pressure droop under boost`() {
        val n = 15
        val log = mapOf(
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 220.0 },
            Med17LogFileContract.Header.FUEL_PRESSURE_DIRECT_HEADER to List(n) { if (it < 5) 200.0 else 155.0 },
            Med17LogFileContract.Header.FUEL_PRESSURE_PORT_HEADER to List(n) { if (it < 5) 5.0 else 3.8 },
            Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 3200.0 },
            Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1013.0 }
        )
        val diag = FuelRailDiagnostics.analyze(log)
        assertTrue(diag.hasAnyData)
        assertNotNull(diag.hpfpWarning, "HPFP drop from 200 to 155 bar under load must warn")
        assertNotNull(diag.lpfpWarning, "LPFP differential drop under 2.2 bar boost must warn")
    }

    // ── 5. KFZW Knock Overlay & FKKVS Analyzer ────────────────────────────

    @Test
    fun `KfzwKnockOverlay bins knock events, quantizes to 0_75 deg Bosch steps, and applies safe retard`() {
        val kfzw = map2d(
            doubleArrayOf(40.0, 80.0, 120.0, 160.0),
            doubleArrayOf(2000.0, 4000.0, 6000.0)
        ) { _, _ -> 15.0 }

        val samples = listOf(
            EngineLogSample(
                timeSec = 0.0, rpm = 4050.0, throttlePct = 100.0,
                actualLoadPct = 158.0, maxKnockRetardDeg = 2.0, timingDeg = 12.0
            ),
            EngineLogSample(
                timeSec = 0.1, rpm = 4080.0, throttlePct = 100.0,
                actualLoadPct = 162.0, maxKnockRetardDeg = 2.5, timingDeg = 11.5
            )
        )
        val overlay = KfzwKnockOverlay.analyzeSamples(samples, kfzw, safetyMarginFactor = 1.0)
        assertEquals(1, overlay.affectedCellCount)
        assertEquals(2.5, overlay.maxKrObservedDeg, 1e-6)
        assertEquals(3.0, overlay.cells[1][3].suggestedRetardDeg, 1e-6)

        val updated = KfzwKnockOverlay.applySafeKnockRetard(kfzw, overlay)
        assertEquals(12.0, updated.zAxis[1][3], 1e-6, "Knocking cell (4000 RPM, 160% load) must retard by 3.0°")
        assertEquals(15.0, updated.zAxis[0][0], 1e-6, "Clean cells must remain untouched")
    }

    @Test
    fun `FkkvsAnalyzer computes median trim correction on ti_b1 x nmot grid and ignores cold or open-loop rows`() {
        val base = map2d(
            doubleArrayOf(1.0, 3.0, 6.0, 10.0),
            doubleArrayOf(1000.0, 2500.0, 4000.0)
        ) { _, _ -> 1.0 }

        val samples = mutableListOf<FkkvsSample>()
        repeat(8) {
            samples += FkkvsSample(rpm = 2520.0, injectionTimeMs = 3.1, stftFactor = 1.08, ltftFactor = 1.0, closedLoopActive = true, targetLambda = 1.0, coolantC = 90.0)
        }
        repeat(10) {
            samples += FkkvsSample(rpm = 4000.0, injectionTimeMs = 10.0, stftFactor = 1.20, closedLoopActive = false, targetLambda = 0.80, coolantC = 45.0)
        }

        val res = FkkvsAnalyzer.analyze(samples, base, minSamplesPerCell = 5, trimThresholdPercent = 1.5)
        assertEquals(8, res.usedSamples)
        assertEquals(1, res.modifiedCells)
        assertEquals(1.08, res.proposedFkkvs.zAxis[1][1], 1e-4)
        assertEquals(1.0, res.proposedFkkvs.zAxis[2][3], 1e-6, "Excluded open-loop/cold cell must remain 1.0")
    }

    // ── 6. ME7 MAP Sensor Wizard, KFMIZUFIL Audit & Hack5120Mode ──────────

    @Test
    fun `MapSensorWizard computes physical and 5120-halved DSLGRAD-DSLOFS and warns above 2560 hPa`() {
        val bar4Native = MapSensorWizard.calculate(v1 = 0.40, p1Hpa = 200.0, v2 = 4.65, p2Hpa = 4000.0, hack5120 = false)
        assertEquals(3800.0 / 4.25, bar4Native.realSlopeHpaPerV, 1e-6)
        assertEquals(bar4Native.realSlopeHpaPerV, bar4Native.ecuDslgradHpaPerV, 1e-6)
        assertTrue(bar4Native.warnings.any { it.contains("2560") })

        val bar4Hack = MapSensorWizard.calculate(v1 = 0.40, p1Hpa = 200.0, v2 = 4.65, p2Hpa = 4000.0, hack5120 = true)
        assertEquals(bar4Native.realSlopeHpaPerV * 0.5, bar4Hack.ecuDslgradHpaPerV, 1e-6)
        assertEquals(bar4Native.realOffsetHpa * 0.5, bar4Hack.ecuDslofsHpa, 1e-6)
        assertTrue(bar4Hack.warnings.isEmpty())

        val standardDef = dummyDef("DSLGRAD", "MAP sensor slope")
        val halfDef = dummyDef("DSLGRAD", "MAP sensor slope (1/2)")
        val ofsDef = dummyDef("DSLOFS", "MAP sensor offset")
        val scalar = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(447.0)))
        val (pickedGrad, pickedOfs) = MapSensorWizard.resolveDslDefinitions(
            listOf(halfDef to scalar, standardDef to scalar, ofsDef to scalar)
        )
        assertEquals(standardDef, pickedGrad?.first)
        assertEquals(ofsDef, pickedOfs?.first)
    }

    @Test
    fun `Me7ProtectionMaps audits KFMIZUFIL against KFMIOP and disambiguates dual-view maps`() {
        val loads = doubleArrayOf(20.0, 100.0, 200.0)
        val rpms = doubleArrayOf(2000.0, 4000.0, 6000.0)
        val kfmiop = map2d(loads, rpms) { l, _ -> (l * 0.45).coerceAtMost(95.0) }
        val kfmizufil = map2d(loads, rpms) { l, _ -> (l * 0.35).coerceAtMost(75.0) }

        val audit = Me7ProtectionMaps.checkKfmizufil(kfmiop, kfmizufil, marginPct = 2.0, encodableMaxPct = 99.6)
        assertTrue(audit.exceededCellCount > 0)
        assertNotNull(audit.warning)
        assertEquals(92.0, audit.proposedKfmizufil.zAxis[2][2], 1e-6)

        val lamfaAfr = dummyDef("LAMFA", "Target AFR", "AFR") to map2d(loads, rpms) { _, _ -> 12.2 }
        val lamfaLam = dummyDef("LAMFA", "Driver requested lambda", "lambda") to map2d(loads, rpms) { _, _ -> 0.83 }
        val ldrxnPsi = dummyDef("LDRXN", "Max boost PSI", "PSI") to map2d(doubleArrayOf(0.0), rpms) { _, _ -> 22.0 }
        val ldrxnPct = dummyDef("LDRXN", "Max specified load", "%") to map2d(doubleArrayOf(0.0), rpms) { _, _ -> 195.0 }

        assertEquals(lamfaLam.first, Me7ProtectionMaps.resolve(listOf(lamfaAfr, lamfaLam), Me7MapSpec.LAMFA)?.first)
        assertEquals(ldrxnPct.first, Me7ProtectionMaps.resolve(listOf(ldrxnPsi, ldrxnPct), Me7MapSpec.LDRXN)?.first)

        val kfurl5120 = dummyDef("KFURL") to map2d(loads, rpms) { _, _ -> 0.212 }
        assertNotNull(Hack5120Mode.detectHintFromBin(listOf(kfurl5120)))
        assertNotNull(Hack5120Mode.detectHintFromBaro(List(10) { 505.0 }))
        assertNull(Hack5120Mode.detectHintFromBaro(List(10) { 1010.0 }))
    }

    // ── 7. Upgraded ME7 & MED17 Closed-Loop Engine Simulator Physics ──────

    @Test
    fun `ClosedLoopEngineSimulator couples KFTARX hot-IAT derating, MLHFM-to-rlEcu, MED17 KRKTE_GDI, and TVUB`() {
        val rpms = doubleArrayOf(2000.0, 3500.0, 5000.0, 6500.0)
        val loads = doubleArrayOf(40.0, 100.0, 160.0, 220.0)
        val torques = doubleArrayOf(20.0, 50.0, 80.0, 100.0)
        val duties = doubleArrayOf(0.0, 30.0, 60.0, 95.0)
        val relP = doubleArrayOf(0.0, 600.0, 1200.0, 1800.0)
        val mlhfmV = DoubleArray(11) { it * 0.5 }
        val baseMlhfm = Map3d(arrayOf(0.0), mlhfmV.toTypedArray(), Array(11) { i -> arrayOf(20.0 + i * i * 45.0) })
        val scaledMlhfm = Map3d(arrayOf(0.0), mlhfmV.toTypedArray(), Array(11) { i -> arrayOf((20.0 + i * i * 45.0) * 1.15) })
        val kftarxHot = map2d(doubleArrayOf(20.0, 50.0, 80.0), rpms) { iat, _ -> if (iat >= 70.0) 0.80 else 1.0 }
        val tvubBase = Map3d(arrayOf(8.0, 12.0, 14.0, 16.0), emptyArray(), arrayOf(arrayOf(2.0, 1.0, 0.80, 0.65)))
        val tvubHigh = Map3d(arrayOf(8.0, 12.0, 14.0, 16.0), emptyArray(), arrayOf(arrayOf(2.8, 1.6, 1.35, 1.10)))

        val baseMe7 = EcuCalibrationSnapshot(
            label = "Base ME7",
            platform = EcuPlatform.ME7,
            ldrxn = Map3d(arrayOf(0.0), rpms.toTypedArray(), Array(rpms.size) { arrayOf(190.0) }),
            kfmiop = map2d(loads, rpms) { l, _ -> (l / 220.0 * 100.0).coerceIn(5.0, 99.0) },
            kfmirl = map2d(torques, rpms) { t, _ -> (t / 100.0) * 220.0 },
            kfldrl = map2d(duties, rpms) { d, _ -> d },
            kfldimx = map2d(relP, rpms) { _, _ -> 85.0 },
            mlhfm = baseMlhfm,
            krkte = 0.080,
            tvub = tvubBase,
            kftarx = kftarxHot,
            kfzw = map2d(loads, rpms) { l, _ -> 26.0 - l * 0.08 },
            kfzwop = map2d(loads, rpms) { l, _ -> 32.0 - l * 0.07 },
            displacementLiters = 2.7,
            cylinders = 6
        )

        val logs = (0 until 40).map { i ->
            EngineLogSample(
                timeSec = i * 0.05,
                rpm = 2400.0 + i * 100.0,
                throttlePct = 100.0,
                baroMbar = 1013.0,
                iatC = 25.0,
                coolantC = 92.0,
                requestedLoadPct = 175.0,
                actualLoadPct = 175.0,
                requestedMapMbar = 2250.0,
                actualMapMbar = 2250.0,
                wgdcPct = 65.0,
                targetLambda = 0.82,
                actualLambda = 0.82,
                stftFactor = 1.0,
                timingDeg = 14.0
            )
        }
        val plant = EnginePlantCalibrator.calibrate(logs, baseMe7)

        val coolRun = ClosedLoopEngineSimulator.simulatePull(plant, baseMe7, SimulationConditions(iatC = 20.0, gear = 3))
        val hotRun = ClosedLoopEngineSimulator.simulatePull(plant, baseMe7, SimulationConditions(iatC = 80.0, gear = 3))
        assertTrue(
            hotRun.metrics.peakLoadPct < coolRun.metrics.peakLoadPct - 5.0,
            "Hot 80°C IAT with KFTARX=0.80 must derate peak load (cool=${coolRun.metrics.peakLoadPct}, hot=${hotRun.metrics.peakLoadPct})"
        )

        val coolMeanLam = coolRun.steps.map { it.predictedLambda }.average()
        val mlhfmRun = ClosedLoopEngineSimulator.simulatePull(plant, baseMe7.copy(mlhfm = scaledMlhfm), SimulationConditions(iatC = 20.0, gear = 3))
        val mlhfmMeanLam = mlhfmRun.steps.map { it.predictedLambda }.average()
        assertTrue(
            mlhfmMeanLam < coolMeanLam - 0.02,
            "Raising MLHFM +15% on the same physical engine must richen simulated lambda ($coolMeanLam -> $mlhfmMeanLam)"
        )

        val tvubRun = ClosedLoopEngineSimulator.simulatePull(plant, baseMe7.copy(tvub = tvubHigh), SimulationConditions(iatC = 20.0, gear = 3))
        val tvubMeanLam = tvubRun.steps.map { it.predictedLambda }.average()
        assertTrue(
            tvubMeanLam < coolMeanLam,
            "Increasing TVUB dead time must add injector pulse width and richen lambda ($coolMeanLam -> $tvubMeanLam)"
        )

        val baseMed17 = baseMe7.copy(
            label = "Base MED17",
            platform = EcuPlatform.MED17,
            displacementLiters = 2.48,
            cylinders = 5,
            krktePfi = 0.032,
            krkteGdi = 0.015,
            pfiSplitWarm = map2d(loads, rpms) { _, _ -> 0.30 }
        )
        val med17Plant = EnginePlantCalibrator.calibrate(logs, baseMed17)
        val m17BaseRun = ClosedLoopEngineSimulator.simulatePull(med17Plant, baseMed17, SimulationConditions(gear = 4))
        val m17GdiRich = ClosedLoopEngineSimulator.simulatePull(
            med17Plant,
            baseMed17.copy(krkteGdi = 0.018),
            SimulationConditions(gear = 4)
        )
        // MED17 closed-loop wideband actively pulls STFT negative to hold target lambda when KRKTE_GDI rises +20%
        assertTrue(
            m17GdiRich.metrics.meanStftPct < m17BaseRun.metrics.meanStftPct - 5.0,
            "Raising KRKTE_GDI +20% on MED17 must pull closed-loop STFT negative via 70% GDI share (${m17BaseRun.metrics.meanStftPct}% -> ${m17GdiRich.metrics.meanStftPct}%)"
        )
        // Beyond the ±25% STFT authority clip (+80% KRKTE_GDI), predicted lambda itself must visibly richen!
        val m17GdiClipped = ClosedLoopEngineSimulator.simulatePull(
            med17Plant,
            baseMed17.copy(krkteGdi = 0.027),
            SimulationConditions(gear = 4)
        )
        val m17BaseLam = m17BaseRun.steps.map { it.predictedLambda }.average()
        val m17ClippedLam = m17GdiClipped.steps.map { it.predictedLambda }.average()
        assertTrue(
            m17ClippedLam < m17BaseLam - 0.03,
            "Raising KRKTE_GDI +80% past MED17 STFT authority must richen predicted lambda ($m17BaseLam -> $m17ClippedLam)"
        )
    }
}
