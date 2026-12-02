package domain.model.closedloopfueling

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Exact-value regressions for the closed-loop sum-vs-product bug.
 *
 * fr_w (STFT) and fra_w (LTFT) are multiplicative factors on the same fuel mass
 * (ME7 FR, me7-raw.txt: fr_w 158184-158185; fra_w 158188-158189), so the combined
 * relative error is stft·ltft − 1.
 * The manager used to compute (stft−1)+(ltft−1), which drops the cross-term.
 *
 * This class deliberately uses ONLY master-era API (no filter/rka/flag fields),
 * so the verify gate can compile and run it with src/main reverted: the two
 * regressions come out CAUGHT; the neutral-LTFT control passes both sides.
 *
 * The MAF voltages sit exactly on the MLHFM bin centers (voltageScaler = 1) and
 * the trims are constant, so mean = mode = the constant error, smoothing is the
 * identity, and the pipeline's output is exactly orig × (1 + error) — the
 * expectation is derived from FR semantics (corrected = orig × stft × ltft),
 * not from running MxT code.
 */
class ClosedLoopProductRegressionTest {

    private val voltages = arrayOf(1.6, 2.0, 2.4, 2.8)
    private val kgH = arrayOf(20.0, 60.0, 140.0, 260.0)

    private fun correctedFor(stft: Double, ltft: Double): Map3d {
        val mlhfm = Map3d(emptyArray(), voltages, Array(kgH.size) { arrayOf(kgH[it]) })
        val n = 400
        val log = mapOf(
            Me7LogFileContract.Header.START_TIME_HEADER to listOf(0.0),
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.1 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 3000.0 },
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to List(n) { voltages[it % voltages.size] },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(n) { stft },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { ltft },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 30.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 1.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 60.0 }
        )
        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 0.0, minRpm = 0.0, maxDerivative = 1e9
        )
        manager.correct(log, mlhfm)
        return manager.closedLoopMlhfmCorrection!!.correctedMlhfm
    }

    private fun assertFactor(corrected: Map3d, factor: Double, label: String) {
        for (i in kgH.indices) {
            val expected = kgH[i] * factor
            val actual = corrected.zAxis[i][0]
            assertTrue(abs(actual - expected) <= expected * 1e-6,
                "$label: corrected MLHFM[$i] expected ${kgH[i]} × $factor = $expected, got $actual")
        }
    }

    @Test
    fun `combined correction is the product of STFT and LTFT`() {
        // Measured closed-loop averages of example/me7/logs/me7/log_typical_20190105_094614.csv:
        // fr_w avg 0.9687, fra_w avg 1.1486 over 14 397 B_lr==1 samples.
        // The sum formula gives factor 1.1173 instead of 0.9687 × 1.1486 = 1.11264882.
        assertFactor(correctedFor(0.9687, 1.1486), 0.9687 * 1.1486, "product of trims")
    }

    @Test
    fun `both trims negative combine multiplicatively`() {
        // 0.95 × 0.95 = 0.9025, not the sum's 0.90 — guards sign/direction mistakes.
        assertFactor(correctedFor(0.95, 0.95), 0.9025, "both-negative boundary")
    }

    @Test
    fun `neutral LTFT leaves correction equal to STFT alone`() {
        // Control: with ltft = 1.0 the sum and the product coincide, so this passes
        // before AND after the fix; it fails for the plausible wrong fixes
        // (stft−1)(ltft−1) and stft·ltft without the −1.
        assertFactor(correctedFor(0.9687, 1.0), 0.9687, "neutral-LTFT control")
    }
}
