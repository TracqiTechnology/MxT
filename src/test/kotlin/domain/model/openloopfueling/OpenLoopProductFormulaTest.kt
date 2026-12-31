package domain.model.openloopfueling

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Additive-adaptation and transient-filter coverage for the open-loop
 * raw-lambda formula (new API). The master-API-only sum-vs-product regressions
 * live in OpenLoopProductRegressionTest so the verify gate can run them CAUGHT
 * with src/main reverted.
 *
 * ME7 GK fuel chain (ME7 FR, me7-internal/me7/me7-raw.txt 158173-158191: rka_w
 * 158180-158181, lamsbg_w 158182-158184, fr_w 158184-158185, rkukg_w 158187, fra_w
 * 158188-158189; restated at 180022): the additive adaptation rka_w is added to the
 * base pilot fuel mass, the sum is divided by the λ target lamsbg_w, then the lambda
 * controller fr_w and the multiplicative adaptation fra_w scale it; the logged rk_w
 * is that output. The lambda the base calibration alone would have produced is the
 * measured lambda times the injected-over-base fuel ratio:
 *
 *   rawAfr = afr · ((base + rka) / base) · fr · fra
 *
 * The code used to compute afr / (1 − ((fr−1) + (fra−1))) — a sum of the trim
 * deviations, wrong beyond first order (at fr=1.02, fra=1.05 it is ~0.5% high).
 *
 * The pull below holds every channel constant (first/last samples parked outside
 * every MLHFM bin window so the manager's edge-NaN rule never fires), so
 * mean = mode = the constant correction and the pipeline output is exactly
 * orig × (1 + c) with c = (rawAfr / targetLambda) − 1. Expectations are derived
 * from the FR fuel-chain semantics by hand, not from running MxT code.
 */
class OpenLoopProductFormulaTest {

    private val voltages = arrayOf(1.6, 2.0, 2.4, 2.8)
    private val kgH = arrayOf(20.0, 60.0, 140.0, 260.0)

    private fun buildMe7Log(
        n: Int,
        stft: Double,
        ltft: Double,
        rk: Double? = null,
        rka: Double? = null,
        targetLambda: Double = 0.85,
        transient: List<Double>? = null,
        purge: List<Double>? = null
    ): Map<Me7LogFileContract.Header, List<Double>> {
        // One WOT pull: throttle above threshold for the whole log, lambda control
        // off (open loop). First/last samples sit at 0.5 V — outside every bin
        // window — so no bin matches a pull-edge index.
        // (findEndOfLog ends the pull at n−1, so the extracted sublist is [0, n−1) and
        // its edge indices are 0 and n−2 — park those at 0.5 V as well.)
        val maf = List(n) { if (it == 0 || it >= n - 2) 0.5 else 2.0 }
        val map = mutableMapOf<Me7LogFileContract.Header, List<Double>>(
            Me7LogFileContract.Header.START_TIME_HEADER to listOf(0.0),
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.1 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 3000.0 },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(n) { stft },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { ltft },
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to maf,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 81.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 0.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 160.0 },
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to List(n) { targetLambda },
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to List(n) { 12.0 },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to List(n) { 180.0 },
            Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to emptyList()
        )
        if (rk != null && rka != null) {
            map[Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER] = List(n) { rk }
            map[Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER] = List(n) { rka }
        }
        transient?.let { map[Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER] = it }
        purge?.let { map[Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER] = it }
        return map
    }

    private fun buildAfrLog(n: Int, afr: Double): Map<String, List<Double>> = mapOf(
        AfrLogFileContract.TIMESTAMP to List(n) { it * 0.1 },
        AfrLogFileContract.RPM_HEADER to List(n) { 3000.0 },
        AfrLogFileContract.AFR_HEADER to List(n) { afr },
        AfrLogFileContract.TPS_HEADER to List(n) { 81.0 },
        AfrLogFileContract.BOOST_HEADER to List(n) { 10.0 }
    )

    private fun correctionFor(
        stft: Double, ltft: Double, afr: Double,
        rk: Double? = null, rka: Double? = null,
        targetLambda: Double = 0.85,
        transient: List<Double>? = null,
        purge: List<Double>? = null
    ): domain.model.openloopfueling.correction.OpenLoopMlhfmCorrection {
        val mlhfm = Map3d(emptyArray(), voltages, Array(kgH.size) { arrayOf(kgH[it]) })
        val manager = OpenLoopMlhfmCorrectionManager(
            minThrottleAngle = 80.0, minRpm = 0.0,
            minPointsMe7 = 50, minPointsAfr = 50, maxAfr = 20.0
        )
        val me7Log = buildMe7Log(100, stft, ltft, rk, rka, targetLambda, transient, purge)
        manager.correct(listOf(AlignedLogs(me7Log, buildAfrLog(100, afr), 0.0)), mlhfm)
        val correction = manager.openLoopCorrection
        assertNotNull(correction, "Correction should be produced")
        return correction
    }


    private fun assertAllBins(corrected: Map3d, factorOnOrig: Double, label: String) {
        for (i in kgH.indices) {
            val expected = kgH[i] * factorOnOrig
            val actual = corrected.zAxis[i][0]
            assertTrue(abs(actual - expected) <= abs(expected) * 1e-6,
                "$label: corrected MLHFM[$i] expected ${kgH[i]} × $factorOnOrig = $expected, got $actual")
        }
    }


    @Test
    fun `additive adaptation enters the fuel mass before the multiplicative trims`() {
        val stft = 1.02; val ltft = 1.05; val afr = 12.0; val target = 0.85
        // Forward FR chain with rkukg_w and purge at zero: WOT base fuel mass
        // rlp·fvst = 160 % (rl_w of the pull, fvst = 1), rka_w = 1.5 %. The ECU logs
        //   rk_w = (base + rka) / lamsbg · fr · fra.
        val base = 160.0; val rka = 1.5
        val rk = (base + rka) / target * stft * ltft
        // Injected over base fuel (lamsbg divides both): (base + rka) / base · fr · fra.
        // Treating the logged rk_w as the pre-additive base lands ~0.2 % low;
        // ignoring lamsbg_w when separating rka_w lands ~0.14 % low.
        val c = (afr / 14.7) * ((base + rka) / base) * stft * ltft / target - 1
        assertAllBins(correctionFor(stft, ltft, afr, rk, rka, target).correctedMlhfm, 1 + c, "rka additive factor")
    }

    @Test
    fun `logged rk_w is the chain output so rka is separated from it`() {
        // Hand derivation (validation.md, case 1): rk_w = 15, rka_w = 1.5,
        // fr_w = fra_w = 1, logged lamsbg_w = 1.0:
        //   rk_pre = 15 · 1 / 1 − 1.5 = 13.5, factor = (13.5 + 1.5) / 13.5 = 10/9
        // rawLambda = (12 / 14.7) · 10/9; correction c = rawLambda / 1.0 − 1.
        // Treating rk_w itself as the pre-additive mass gives a factor of 1.1.
        val afr = 12.0
        val correction = correctionFor(1.0, 1.0, afr, rk = 15.0, rka = 1.5, targetLambda = 1.0)
        val c = (afr / 14.7) * (10.0 / 9.0) - 1
        assertAllBins(correction.correctedMlhfm, 1 + c, "rk_w = 15, rka_w = 1.5")
        assertTrue(correction.additiveAdaptationLogged)
        assertEquals(0, correction.additiveNotCorrectedSamples)
    }

    @Test
    fun `purge active samples with rka are excluded and counted`() {
        // B_te active on pull samples 10..39: the purge share is subtracted inside the
        // logged rk_w, so rka_w cannot be separated there (ME7 FR me7-raw.txt
        // 158190-158191). Captain ruling: those samples are EXCLUDED and counted (30);
        // keeping them at fr · fra would bias the bins by the missing rka share.
        // The rest are inverted (validation.md, open-loop case 2): rk_w = 161.5/0.85 ·
        // 1.071 = 203.49, rk_pre = 160, factor = 1.071 · 161.5/160 = 1.08104063.
        val stft = 1.02; val ltft = 1.05; val afr = 12.0; val target = 0.85
        val n = 100
        val rk = (160.0 + 1.5) / target * stft * ltft
        val correction = correctionFor(
            stft, ltft, afr, rk = rk, rka = 1.5, targetLambda = target,
            purge = List(n) { if (it in 10..39) 1.0 else 0.0 }
        )
        val c = (afr / 14.7) * (stft * ltft * 161.5 / 160.0) / target - 1
        assertAllBins(correction.correctedMlhfm, 1 + c, "purge-active samples excluded")
        assertTrue(correction.additiveAdaptationLogged)
        assertEquals(30, correction.additiveNotCorrectedSamples)
    }

    @Test
    fun `open loop retains an unknown purge sample but excludes that same sample when purge is on`() {
        fun withPurgeAtSample(purge: Double) = correctionFor(
            stft = 1.0, ltft = 1.0, afr = 12.0, rk = 15.0, rka = 1.5, targetLambda = 1.0,
            purge = List(100) { if (it == 10) purge else 0.0 },
        )

        val unknown = withPurgeAtSample(Double.NaN)
        val on = withPurgeAtSample(16.0)
        assertEquals(0, unknown.additiveNotCorrectedSamples)
        assertEquals(1, on.additiveNotCorrectedSamples)
        val samples = unknown.correctionsAfrMap.getValue(2.0).filter { it.isFinite() }
        assertEquals(on.correctionsAfrMap.getValue(2.0).count { it.isFinite() } + 1, samples.size)
        // 15 % logged mass minus 1.5 % adaptation leaves 13.5 % base mass.
        // Raw lambda is (12 / 14.7) × (15 / 13.5), relative to a 1.0 target.
        val expected = 12.0 / 14.7 * (15.0 / 13.5) - 1.0
        samples.forEach { assertEquals(expected, it, 1e-9) }
    }

    @Test
    fun `transient compensation samples are dropped from open loop when rkukg is logged`() {
        // rkukg_w != 0 marks tip-in wall-film compensation (ME7 FR me7-raw.txt
        // 158187, 163437). Flag 10 interior pull samples: they are removed and
        // counted; the remaining constant samples still produce exactly the
        // product-formula correction.
        val stft = 1.02; val ltft = 1.05; val afr = 12.0; val target = 0.85
        val n = 100
        val transient = List(n) { if (it in 10..19) 0.75 else 0.0 }
        val correction = correctionFor(stft, ltft, afr, targetLambda = target, transient = transient)
        val report = correction.transientFilterReport
        assertTrue(report.applied, "rkukg_w logged → filter applied")
        kotlin.test.assertEquals(10, report.removed, "all 10 flagged interior samples removed")
        val c = (afr / 14.7) * stft * ltft / target - 1
        assertAllBins(correction.correctedMlhfm, 1 + c, "filtered pull still corrects by the product")
    }

    @Test
    fun `transient filter reports not applied when the channel is missing`() {
        val correction = correctionFor(1.02, 1.05, 12.0)
        val report = correction.transientFilterReport
        kotlin.test.assertEquals(false, report.applied)
        kotlin.test.assertEquals(0, report.removed)
    }

}
