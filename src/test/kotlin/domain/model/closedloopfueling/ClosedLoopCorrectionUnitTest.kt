package domain.model.closedloopfueling

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import kotlin.math.abs
import kotlin.test.*

/**
 * Unit tests for the closed-loop correction algorithm.
 *
 * Closed-loop correction uses STFT (Short-Term Fuel Trim) and LTFT (Long-Term Fuel Trim)
 * from the ECU's lambda control to correct the MAF linearization.
 *
 * Algorithm steps:
 *   1. Filter: lambda control active, throttle > min, RPM > min, voltage derivative < max
 *   2. For each filtered point: correction = (STFT × LTFT - 1) × voltageScaler
 *      (STFT/LTFT are multiplicative fuel-mass factors; the code used to sum the two
 *      deviations, which understates the combined error — the "sum vs product" bug)
 *   3. Group corrections by nearest MLHFM voltage bin
 *   4. Process: mean + mode averaging per bin
 *   5. Post-process: interpolate NaN gaps
 *   6. Smooth: 5-point moving average
 *   7. Apply: corrected = original × (1 + correction)
 */
class ClosedLoopCorrectionUnitTest {

    private fun buildSyntheticMlhfm(voltages: Array<Double>, baseKgH: Double = 50.0, stepKgH: Double = 50.0): Map3d {
        val kgH = Array(voltages.size) { i -> arrayOf(baseKgH + i * stepKgH) }
        return Map3d(emptyArray(), voltages, kgH)
    }

    private fun buildClosedLoopLog(
        n: Int,
        timestamps: List<Double> = List(n) { it * 0.1 },
        rpms: List<Double> = List(n) { 3000.0 },
        mafVoltages: List<Double> = List(n) { 2.5 },
        stfts: List<Double> = List(n) { 1.0 },
        ltfts: List<Double> = List(n) { 1.0 },
        throttleAngles: List<Double> = List(n) { 30.0 },
        lambdaControlActive: List<Double> = List(n) { 1.0 },
        engineLoads: List<Double> = List(n) { 60.0 },
        relFuelMass: List<Double>? = null,
        additiveAdaptation: List<Double>? = null,
        canisterPurge: List<Double>? = null,
        fullLoad: List<Double>? = null,
        catHeating: List<Double>? = null,
        transientComp: List<Double>? = null,
        fuelCut: List<Double>? = null,
        lambdaTargets: List<Double>? = null
    ): Map<Me7LogFileContract.Header, List<Double>> {
        val map = mutableMapOf(
            Me7LogFileContract.Header.START_TIME_HEADER to listOf(0.0),
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to timestamps,
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to mafVoltages,
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to stfts,
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to ltfts,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to throttleAngles,
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to lambdaControlActive,
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to engineLoads
        )
        relFuelMass?.let { map[Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER] = it }
        additiveAdaptation?.let { map[Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER] = it }
        canisterPurge?.let { map[Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER] = it }
        fullLoad?.let { map[Me7LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER] = it }
        catHeating?.let { map[Me7LogFileContract.Header.CATALYST_HEATING_HEADER] = it }
        transientComp?.let { map[Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER] = it }
        fuelCut?.let { map[Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER] = it }
        lambdaTargets?.let { map[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER] = it }
        return map
    }

    @Test
    fun `neutral fuel trims produce near-zero corrections`() {
        val voltages = arrayOf(1.0, 2.0, 3.0, 4.0)
        val mlhfm = buildSyntheticMlhfm(voltages)

        // STFT=1.0 and LTFT=1.0 means 0% correction (neutral trims)
        val log = buildClosedLoopLog(
            n = 300,
            mafVoltages = List(300) { 1.0 + (it % 4) * 1.0 }, // Spread across voltages
            stfts = List(300) { 1.0 },
            ltfts = List(300) { 1.0 },
            lambdaControlActive = List(300) { 1.0 } // 1.0 = lambda control active for closed loop
        )

        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 0.0,
            minRpm = 0.0,
            maxDerivative = 1000.0 // Very permissive
        )
        manager.correct(log, mlhfm)

        val correction = manager.closedLoopMlhfmCorrection
        assertNotNull(correction, "Correction should be produced")

        for (i in correction.correctedMlhfm.zAxis.indices) {
            val orig = mlhfm.zAxis[i][0]
            val corr = correction.correctedMlhfm.zAxis[i][0]
            if (orig > 1.0) {
                val ratio = corr / orig
                assertTrue(ratio in 0.90..1.10,
                    "Neutral trims should produce near-unity correction at [$i]: " +
                    "ratio=$ratio (orig=$orig, corr=$corr)")
            }
        }
    }

    @Test
    fun `positive fuel trims produce upward correction`() {
        val voltages = arrayOf(1.0, 2.0, 3.0, 4.0)
        val mlhfm = buildSyntheticMlhfm(voltages)

        // STFT=1.10 means ECU is adding 10% fuel → MAF is under-reading → need MORE kg/h
        val log = buildClosedLoopLog(
            n = 300,
            mafVoltages = List(300) { 1.0 + (it % 4) * 1.0 },
            stfts = List(300) { 1.10 },
            ltfts = List(300) { 1.05 },
            lambdaControlActive = List(300) { 1.0 }
        )

        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 0.0,
            minRpm = 0.0,
            maxDerivative = 1000.0
        )
        manager.correct(log, mlhfm)

        val correction = manager.closedLoopMlhfmCorrection!!

        // With positive trims, corrected values should be >= original (more airflow)
        var upwardCount = 0
        for (i in correction.correctedMlhfm.zAxis.indices) {
            val orig = mlhfm.zAxis[i][0]
            val corr = correction.correctedMlhfm.zAxis[i][0]
            if (orig > 5.0 && corr > orig) upwardCount++
        }
        // At least some bins should show upward correction
        assertTrue(upwardCount > 0,
            "Positive fuel trims should produce upward corrections in at least some bins")
    }

    @Test
    fun `correction output is same size as input MLHFM`() {
        val voltages = arrayOf(0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 4.0, 4.5)
        val mlhfm = buildSyntheticMlhfm(voltages)

        val log = buildClosedLoopLog(n = 200, lambdaControlActive = List(200) { 1.0 })

        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 0.0,
            minRpm = 0.0,
            maxDerivative = 1000.0
        )
        manager.correct(log, mlhfm)

        val correction = manager.closedLoopMlhfmCorrection!!
        assertEquals(voltages.size, correction.correctedMlhfm.zAxis.size,
            "Corrected MLHFM must have same number of entries as input")
        assertContentEquals(voltages, correction.correctedMlhfm.yAxis,
            "Voltage axis must be preserved")
    }

    @Test
    fun `output contains no NaN or Infinity`() {
        val voltages = arrayOf(0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 4.0, 4.5)
        val mlhfm = buildSyntheticMlhfm(voltages)

        val log = buildClosedLoopLog(
            n = 200,
            stfts = List(200) { 1.05 },
            ltfts = List(200) { 1.03 },
            lambdaControlActive = List(200) { 1.0 }
        )

        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 0.0,
            minRpm = 0.0,
            maxDerivative = 1000.0
        )
        manager.correct(log, mlhfm)

        val correction = manager.closedLoopMlhfmCorrection!!
        for (i in correction.correctedMlhfm.zAxis.indices) {
            assertFalse(correction.correctedMlhfm.zAxis[i][0].isNaN(),
                "Corrected MLHFM[$i] should not be NaN")
            assertFalse(correction.correctedMlhfm.zAxis[i][0].isInfinite(),
                "Corrected MLHFM[$i] should not be Infinite")
        }
    }

    @Test
    fun `all corrected values are non-negative`() {
        val voltages = arrayOf(0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 4.0, 4.5)
        val mlhfm = buildSyntheticMlhfm(voltages, baseKgH = 10.0)

        // Even with negative trims, output should never go negative
        val log = buildClosedLoopLog(
            n = 200,
            stfts = List(200) { 0.85 },  // -15% STFT
            ltfts = List(200) { 0.90 },  // -10% LTFT
            lambdaControlActive = List(200) { 1.0 }
        )

        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 0.0,
            minRpm = 0.0,
            maxDerivative = 1000.0
        )
        manager.correct(log, mlhfm)

        val correction = manager.closedLoopMlhfmCorrection!!
        for (i in correction.correctedMlhfm.zAxis.indices) {
            assertTrue(correction.correctedMlhfm.zAxis[i][0] >= 0.0,
                "MLHFM[$i] = ${correction.correctedMlhfm.zAxis[i][0]} must be non-negative")
        }
    }

    // ── Additive adaptation (rka_w) and sample-quality filters (scope addition) ──
    // The exact-value sum-vs-product regressions live in
    // ClosedLoopProductRegressionTest, which uses only master-era API so the
    // verify gate can run it (CAUGHT) with src/main reverted. The tests below
    // cover the new additive-adaptation and sample-quality-filter API.
    //
    // The additive adaptation rka_w is added to the base pilot fuel mass before the
    // λ-target division and the multiplicative trims (ME7 FR, me7-raw.txt
    // 158173-158191: rka_w 158180-158181, lamsbg_w 158182-158184, fr_w 158184-158185,
    // fra_w 158188-158189; rka_w is built from rkat_w/rkaz_w vs nmot at
    // 180168/180205). The logged rk_w is the chain's output. Channel names are the
    // exact ME7Logger names from example/me7/ME7_06A906032TE.ecu.
    private fun managerFor(log: Map<Me7LogFileContract.Header, List<Double>>, mlhfm: Map3d): ClosedLoopFuelingCorrection {
        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 0.0, minRpm = 0.0, maxDerivative = 1e9
        )
        manager.correct(log, mlhfm)
        return manager.closedLoopMlhfmCorrection!!
    }

    private fun fourBinMlhfm(): Pair<Array<Double>, Map3d> {
        val voltages = arrayOf(1.6, 2.0, 2.4, 2.8)
        val kgH = arrayOf(20.0, 60.0, 140.0, 260.0)
        return kgH to Map3d(emptyArray(), voltages, Array(kgH.size) { arrayOf(kgH[it]) })
    }

    @Test
    fun `additive adaptation multiplies the fuel mass before the trims`() {
        val (kgH, mlhfm) = fourBinMlhfm()
        val n = 400
        val stft = 0.9687; val ltft = 1.1486
        // Forward FR chain with rkukg_w and purge at zero: an idle base fuel mass
        // rlp·fvst = 22 % (rl_w ≈ 22 % at idle, fvst = 1), rka_w = 1.5 %, and the
        // λ target 0.9746 — the lowest lamsbg_w with B_lr = 1 in the repo's ME7 logs
        // (example/me7/logs/me7/log_typical_20200922_105012.csv). The ECU logs
        //   rk_w = (base + rka) / lamsbg · fr · fra.
        val base = 22.0; val rka = 1.5; val lamsbg = 0.9746
        val rk = (base + rka) / lamsbg * stft * ltft
        val log = buildClosedLoopLog(
            n = n,
            mafVoltages = List(n) { mlhfm.yAxis[it % 4] },
            stfts = List(n) { stft }, ltfts = List(n) { ltft },
            relFuelMass = List(n) { rk }, additiveAdaptation = List(n) { rka },
            lambdaTargets = List(n) { lamsbg }
        )
        val correction = managerFor(log, mlhfm)
        assertTrue(correction.additiveAdaptationCorrected, "rk_w + rka_w logged → additive adaptation corrected")
        assertTrue(correction.additiveAdaptationUncorrectedBins.isEmpty(), "no bins flagged when rka_w is logged")
        // Injected fuel over what the base calibration alone asks for (the λ target
        // divides both): (base + rka) / base · fr · fra = 23.5 / 22 × 0.9687 × 1.1486.
        // Treating the logged rk_w as the pre-additive base, ((rk + rka) / rk) · fr · fra,
        // lands ~1.1 % low; ignoring lamsbg_w lands ~0.17 % low.
        val factor = (base + rka) / base * stft * ltft
        for (i in kgH.indices) {
            val expected = kgH[i] * factor
            val actual = correction.correctedMlhfm.zAxis[i][0]
            assertTrue(abs(actual - expected) <= expected * 1e-6,
                "Corrected MLHFM[$i]: expected ${kgH[i]} × $factor = $expected, got $actual")
        }
    }

    @Test
    fun `logged rk_w is the chain output so rka is separated from it`() {
        // Hand derivation (validation.md, case 1): rk_w = 15, rka_w = 1.5,
        // fr_w = fra_w = 1, lamsbg_w not logged (λ 1 assumed for B_lr-active samples):
        //   rk_pre = 15 · 1 / (1 · 1) − 1.5 = 13.5
        //   factor = 1 · 1 · (13.5 + 1.5) / 13.5 = 10/9 = 1.1111…
        // Treating rk_w itself as the pre-additive mass gives (15 + 1.5) / 15 = 1.1.
        val (kgH, mlhfm) = fourBinMlhfm()
        val n = 400
        val log = buildClosedLoopLog(
            n = n,
            mafVoltages = List(n) { mlhfm.yAxis[it % 4] },
            relFuelMass = List(n) { 15.0 }, additiveAdaptation = List(n) { 1.5 }
        )
        val correction = managerFor(log, mlhfm)
        assertEquals(0, correction.additiveNotSeparatedSamples)
        for (i in kgH.indices) {
            val expected = kgH[i] * 10.0 / 9.0
            val actual = correction.correctedMlhfm.zAxis[i][0]
            assertTrue(abs(actual - expected) <= expected * 1e-9,
                "Corrected MLHFM[$i]: expected ${kgH[i]} × 10/9 = $expected, got $actual")
        }
    }

    @Test
    fun `rka that cannot be separated from rk_w is excluded and counted`() {
        // Captain ruling: a sample whose rka_w cannot be separated is EXCLUDED from the
        // correction and counted (keeping fr·fra would bias the bin by the missing rka
        // share). fr_w = 1.05, fra_w = 1, rka_w = 1.5, lamsbg_w not logged (λ 1):
        //  - 1.6 V and 2.0 V samples log rk_w = 15: rk_pre = 15/1.05 − 1.5 = 12.785714,
        //    factor = 1.05 · (12.785714 + 1.5)/12.785714 = 15/12.785714 = 1.1731844
        //  - 2.4 V and 2.8 V samples log rk_w = 1.0: rk_pre = 1/1.05 − 1.5 < 0, so they
        //    are excluded; those bins keep no samples and stay at the stock value.
        // Counted: accepted samples 1..399 on the 2.4/2.8 V bins (i % 4 = 2 or 3) = 200.
        val (kgH, mlhfm) = fourBinMlhfm()
        val n = 400
        val log = buildClosedLoopLog(
            n = n,
            mafVoltages = List(n) { mlhfm.yAxis[it % 4] },
            stfts = List(n) { 1.05 },
            relFuelMass = List(n) { if (it % 4 < 2) 15.0 else 1.0 },
            additiveAdaptation = List(n) { 1.5 }
        )
        val correction = managerFor(log, mlhfm)
        assertEquals(200, correction.additiveNotSeparatedSamples)
        val factor = 15.0 / (15.0 / 1.05 - 1.5)
        val expected = listOf(kgH[0] * factor, kgH[1] * factor, kgH[2], kgH[3])
        for (i in kgH.indices) {
            assertEquals(expected[i], correction.correctedMlhfm.zAxis[i][0], expected[i] * 1e-9,
                "MLHFM[$i]: excluded samples must not enter the correction (kept at fr·fra they give ${kgH[i] * 1.05})")
        }
    }

    @Test
    fun `low load bins are flagged uncorrected when rka is not logged`() {
        val (_, mlhfm) = fourBinMlhfm()
        val n = 400
        // Samples landing in the 1.6 V bin idle at rl ≈ 22 % — inside the FR's
        // additive learn range (rl ≤ RLO3 = 48 % on the stock 551M calibration,
        // ME7 FR me7-raw.txt 180098-180099); the rest cruise at 60 %, above it.
        val log = buildClosedLoopLog(
            n = n,
            mafVoltages = List(n) { mlhfm.yAxis[it % 4] },
            stfts = List(n) { 0.98 }, ltfts = List(n) { 1.03 },
            engineLoads = List(n) { if (it % 4 == 0) 22.0 else 60.0 }
        )
        val correction = managerFor(log, mlhfm)
        assertFalse(correction.additiveAdaptationCorrected)
        assertEquals(setOf(1.6), correction.additiveAdaptationUncorrectedBins,
            "idle-load bin must be flagged as uncorrected for additive adaptation")
    }

    @Test
    fun `each sample quality filter removes only flagged samples and reports counts`() {
        val (kgH, mlhfm) = fourBinMlhfm()
        val n = 400
        val stft = 0.9687; val ltft = 1.1486
        // Purge open exactly while the MAF sits on the 2.0 V bin: that bin keeps no
        // samples (stays at its original value); the others still correct fully.
        val log = buildClosedLoopLog(
            n = n,
            mafVoltages = List(n) { mlhfm.yAxis[it % 4] },
            stfts = List(n) { stft }, ltfts = List(n) { ltft },
            canisterPurge = List(n) { if (it % 4 == 1) 1.0 else 0.0 }
        )
        val correction = managerFor(log, mlhfm)
        val purge = correction.sampleFilterReports.single { it.channel == "B_te" }
        assertTrue(purge.applied, "purge filter applied when B_te is logged")
        assertEquals(100, purge.removed, "every sample with B_te=1 removed (indices 1,5,…,397)")
        for (channel in listOf("B_vl", "B_kh", "rkukg_w", "B_sa")) {
            val report = correction.sampleFilterReports.single { it.channel == channel }
            assertFalse(report.applied, "$channel missing → filter not applied")
            assertEquals(0, report.removed)
        }
        val factor = stft * ltft
        val expected = listOf(kgH[0] * factor, kgH[1], kgH[2] * factor, kgH[3] * factor)
        for (i in kgH.indices) {
            val actual = correction.correctedMlhfm.zAxis[i][0]
            assertTrue(abs(actual - expected[i]) <= expected[i] * 1e-6,
                "MLHFM[$i]: expected ${expected[i]} (purge-flagged bin keeps its original value), got $actual")
        }
    }

    @Test
    fun `fuel cut and the settle window after it are excluded`() {
        val (_, mlhfm) = fourBinMlhfm()
        val n = 400 // timestamps step 0.1 s
        val stft = 0.9687; val ltft = 1.1486
        // B_sa = 1 for samples 100..109 (1.0 s); cut ends at t[110] = 11.0 s, so the
        // 2.0 s settle window excludes samples 110..129 as well: 10 + 20 = 30 removed.
        val log = buildClosedLoopLog(
            n = n,
            mafVoltages = List(n) { mlhfm.yAxis[it % 4] },
            stfts = List(n) { stft }, ltfts = List(n) { ltft },
            fuelCut = List(n) { if (it in 100..109) 1.0 else 0.0 }
        )
        val correction = managerFor(log, mlhfm)
        val report = correction.sampleFilterReports.single { it.channel == "B_sa" }
        assertTrue(report.applied)
        assertEquals(30, report.removed,
            "10 samples during the cut + 20 samples inside the ${ClosedLoopFuelingCorrectionManager.FUEL_CUT_SETTLE_SECONDS} s settle window")
    }

    @Test
    fun `derivative filter rejects rapidly changing voltage`() {
        val voltages = arrayOf(1.0, 2.0, 3.0, 4.0)
        val mlhfm = buildSyntheticMlhfm(voltages)

        // Build log with rapidly alternating voltage (high derivative)
        val n = 200
        val log = buildClosedLoopLog(
            n = n,
            timestamps = List(n) { it * 0.01 }, // Fast sampling
            mafVoltages = List(n) { if (it % 2 == 0) 1.0 else 4.0 }, // Alternating
            stfts = List(n) { 1.20 }, // Large trim that would show up if not filtered
            ltfts = List(n) { 1.15 },
            lambdaControlActive = List(n) { 1.0 }
        )

        // Tight derivative filter should reject most of this data
        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 0.0,
            minRpm = 0.0,
            maxDerivative = 1.0
        )
        manager.correct(log, mlhfm)

        val correction = manager.closedLoopMlhfmCorrection!!
        // Should produce valid non-NaN output even when most data is filtered
        for (i in correction.correctedMlhfm.zAxis.indices) {
            assertFalse(correction.correctedMlhfm.zAxis[i][0].isNaN(),
                "Derivative-filtered data should not produce NaN at index $i")
        }
    }
}
