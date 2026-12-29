package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeldOutAccuracyTest {

    private fun tune(label: String) = EcuCalibrationSnapshot(label = label, platform = EcuPlatform.ME7, displacementLiters = 2.7, cylinders = 6)

    private fun raised(pull: LoggedWotPull, by: Double) = pull.copy(samples = pull.samples.map { it.copy(actualMapMbar = it.actualMapMbar + by, actualLoadPct = it.actualLoadPct + by / 10) })

    private val car = TestTurbo()
    private val older = listOf(RevisionPulls(3, listOf(car.pull(30.0), car.pull(60.0))), RevisionPulls(2, listOf(car.pull(45.0))), RevisionPulls(1, listOf(car.pull(75.0))))

    /** Revision 4 drives like revision 3's one pull with 100 mbar and 10 % load more. */
    @Test
    fun `expecting no change is off by what changed`() {
        val pull = car.pull(50.0)
        val runs = listOf(RevisionPulls(4, listOf(raised(pull, 100.0))), RevisionPulls(3, listOf(pull)))
        val held = PlantBacktestValidator.heldOut(runs, 6) { tune("R$it") }.single()
        assertEquals(4, held.revision)
        assertEquals(100.0, held.unchangedBoostError, 5.0)
        assertEquals(10.0, held.unchangedLoadError, 0.5)
    }

    @Test
    fun `a revision is predicted without its own boost`() {
        val honest = car.pull(50.0)
        fun predicted(logged: LoggedWotPull) = PlantBacktestValidator.heldOut(listOf(RevisionPulls(4, listOf(logged))) + older, 1) { tune("R$it") }.single()
        val a = predicted(honest)
        val first = honest.samples.first()
        val b = predicted(raised(honest, 700.0).let { p -> p.copy(samples = listOf(first) + p.samples.drop(1)) })
        assertEquals(a.replay.steps.map { it.pvdksMbar }, b.replay.steps.map { it.pvdksMbar })
        assertNotEquals(a.boostError, b.boostError)
    }

    @Test
    fun `each of the newest revisions is checked, and one without a BIN is passed over`() {
        val runs = listOf(RevisionPulls(4, listOf(car.pull(50.0)))) + older
        assertEquals(listOf(4, 3, 3, 2), PlantBacktestValidator.heldOut(runs, 9) { tune("R$it") }.map { it.revision })
        assertEquals(listOf(4, 3, 3), PlantBacktestValidator.heldOut(runs, 2) { tune("R$it") }.map { it.revision })
        assertEquals(listOf(4), PlantBacktestValidator.heldOut(runs, 9) { n -> tune("R$n").takeIf { n != 2 } }.map { it.revision })
        assertTrue(PlantBacktestValidator.heldOut(listOf(runs[0]), 9) { tune("R$it") }.isEmpty())
    }

    @Test
    fun `the figure shown is the median pull that both can be judged on`() {
        val pull = car.pull(50.0)
        val replay = PlantBacktestValidator.heldOut(listOf(RevisionPulls(2, listOf(pull)), RevisionPulls(1, listOf(pull))), 1) { tune("R$it") }.single().replay
        fun held(rev: Int, boost: Double, unchanged: Double, load: Double) = PlantBacktestValidator.HeldOutPull(rev, pull, replay, boost, unchanged, load, 2 * load)
        val accuracy = assertNotNull(PlantBacktestValidator.accuracyOf(listOf(held(5, 40.0, 90.0, 4.0), held(4, 20.0, 50.0, 8.0), held(5, 90.0, 70.0, Double.NaN), held(4, 60.0, 30.0, 6.0), held(3, 1.0, Double.NaN, 1.0))))
        assertEquals(HeldOutAccuracy(listOf(4, 5), 4, 50.0, 60.0, 6.0, 12.0), accuracy)
        assertNull(PlantBacktestValidator.accuracyOf(listOf(held(3, 1.0, Double.NaN, 1.0))))
        assertNull(PlantBacktestValidator.accuracyOf(emptyList()))
    }

    @Test
    fun `accuracy uses each signal's measured pulls and leaves missing channels absent`() {
        val pull = car.pull(50.0)
        val held = PlantBacktestValidator.heldOut(
            listOf(RevisionPulls(2, listOf(pull)), RevisionPulls(1, listOf(pull))), 1
        ) { tune("R$it") }.single()
        assertNotNull(held.wgdcError.takeIf { it.isFinite() })
        assertNotNull(held.pullTimeError.takeIf { it.isFinite() })
        val accuracy = assertNotNull(PlantBacktestValidator.accuracyOf(listOf(
            held.copy(wgdcError = 14.0, stftError = 2.0, lambdaError = Double.NaN, ignitionError = 3.0, pullTimeError = 1.0),
            held.copy(wgdcError = Double.NaN, stftError = 6.0, lambdaError = Double.NaN, ignitionError = 5.0, pullTimeError = 3.0),
            held.copy(wgdcError = 10.0, stftError = 1.0, lambdaError = Double.NaN, ignitionError = Double.NaN, pullTimeError = 2.0)
        )))
        assertEquals(12.0, accuracy.wgdcErrorPct)
        assertEquals(2.0, accuracy.stftErrorPct)
        assertEquals(4.0, accuracy.ignitionErrorDeg)
        assertEquals(2.0, accuracy.pullTimeErrorSec)
        assertNull(accuracy.lambdaError)
    }

    @Test
    fun `boost requested beyond the 551M log envelope marks the candidate after it leaves the logged range`() {
        val plant = Stock551m.plant
        val stock = Stock551m.snapshot
        val conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
        val irl = assertNotNull(stock.kfmirl)
        val iop = assertNotNull(stock.kfmiop)
        val ramp = Map3d(
            arrayOf(0.0), arrayOf(2400.0, 3200.0, 4400.0, 6200.0),
            arrayOf(arrayOf(110.0), arrayOf(150.0), arrayOf(405.0), arrayOf(405.0))
        )
        val candidate = stock.copy(
            ldrxn = ramp, ldrxnzk = ramp,
            kfmirl = Map3d(irl.xAxis, irl.yAxis, irl.zAxis.map { row -> row.map { it * 2.2 }.toTypedArray() }.toTypedArray()),
            kfmiop = Map3d(iop.xAxis.map { it * 2.2 }.toTypedArray(), iop.yAxis, iop.zAxis),
            kfldhbn = Map3d(arrayOf(0.0), arrayOf(2500.0, 6500.0), arrayOf(arrayOf(4.4), arrayOf(4.4)))
        )
        val pull = ClosedLoopEngineSimulator.simulatePull(plant, candidate, conditions)
        val firstBeyondPressure = pull.steps.indexOfFirst { it.plsolMbar - conditions.baroMbar > plant.summary.maxLoggedBoostMbar }
        assertTrue(firstBeyondPressure > 0, "requested peak ${pull.steps.maxOf { it.plsolMbar } - conditions.baroMbar}, logged peak ${plant.summary.maxLoggedBoostMbar}")
        assertTrue(pull.steps[firstBeyondPressure].outsideLogs.contains(OutsideLogs.TURBO))
        assertTrue(pull.steps.drop(firstBeyondPressure).filter { it.plsolMbar - conditions.baroMbar > plant.summary.maxLoggedBoostMbar }
            .all { OutsideLogs.TURBO in it.outsideLogs })
        val logged = PlantLogLoader.segmentWotPulls(Stock551m.samples).first().samples.first {
            it.rpm in 3600.0..5000.0 && it.wgdcPct.isFinite() && it.actualMapMbar.isFinite()
        }
        assertTrue(plant.turbo.dynamics.wasLoggedAt(logged.rpm, logged.wgdcPct, 0.0))
        assertTrue(!plant.turbo.dynamics.wasLoggedAt(logged.rpm, logged.wgdcPct, plant.summary.maxLoggedBoostMbar + 100.0))
    }
}
