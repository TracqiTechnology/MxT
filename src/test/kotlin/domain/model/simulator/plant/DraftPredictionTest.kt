package domain.model.simulator.plant

import domain.model.simulator.Me7Simulator.ErrorSource
import domain.model.simulator.PidSimulator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The draft's prediction, worked by hand from two pulls of two steps each. */
class DraftPredictionTest {

    private fun step(rlEcu: Double, pvdks: Double, error: ErrorSource) = SimulatedStep(
        timeSec = 0.0, rpm = 4000.0, targetLoadUncappedPct = 200.0, rlsolPct = 200.0, torqueCapped = false,
        pssolMbar = 2500.0, plsolMbar = 2500.0, pvdksMbar = pvdks, relativeBoostMbar = 0.0, ldeMbar = 0.0,
        wgdcPct = 0.0, lditvPct = 0.0, kfldimxLimitPct = 0.0, pidMode = PidSimulator.PidMode.entries.first(),
        rlTruePct = rlEcu, rlEcuPct = rlEcu, airflowKgH = 0.0, targetLambda = 1.0, predictedLambda = 1.0,
        predictedStftPct = 0.0, timingDeg = 0.0, timingDeltaDeg = 0.0, optimalTimingDeg = 0.0,
        knockRisk = KnockRiskLevel.entries.first(), torqueNm = 0.0, powerHp = 0.0, dominantError = error
    )

    /** Load short by 20 and 10, pressure by 100 and 40. */
    private val before = listOf(
        step(180.0, 2400.0, ErrorSource.TORQUE_CAPPED), step(190.0, 2460.0, ErrorSource.BOOST_SHORTFALL)
    )

    /** Load short by 5 and 5, pressure by 20 and 10. */
    private val after = listOf(
        step(195.0, 2480.0, ErrorSource.ON_TARGET), step(195.0, 2490.0, ErrorSource.VE_MISMATCH)
    )

    @Test
    fun `a static VE car is judged on load, pressure and every simulated link`() {
        val prediction = DraftPrediction.of(before, after, adaptiveVe = false)!!

        assertEquals(Predicted(15.0, 5.0), prediction.loadDeficit)
        assertEquals(Predicted(70.0, 15.0), prediction.pressureError)
        assertEquals(Predicted(50.0, 100.0), prediction.torqueOk)
        assertEquals(Predicted(50.0, 100.0), prediction.boostOk)
        assertEquals(Predicted(100.0, 50.0), prediction.airflowOk)
        // (15 + 70 / 10) = 22 before, (5 + 15 / 10) = 6.5 after.
        assertEquals(100.0 * (1.0 - 6.5 / 22.0), prediction.improvementPercent, 1e-9)
    }

    @Test
    fun `an adaptive VE car is judged on pressure and boost alone`() {
        val prediction = DraftPrediction.of(before, after, adaptiveVe = true)!!

        assertNull(prediction.loadDeficit)
        assertNull(prediction.airflowOk)
        assertEquals(100.0 * (1.0 - 1.5 / 7.0), prediction.improvementPercent, 1e-9)
    }

    @Test
    fun `an empty pull predicts nothing`() {
        assertNull(DraftPrediction.of(before, emptyList(), adaptiveVe = false))
    }
}
