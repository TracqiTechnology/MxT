package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import domain.model.simulator.coverage.SimulatedEcu
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The boost controller runs at its family's cycle, whatever step the plant takes. */
class BoostControllerCycleTest {

    private val me7 = EcuModules.forPlatform(EcuPlatform.ME7)
    private val cycleSec = (me7.simulator as SimulatedEcu).boostControllerCycleMs / 1000.0

    private fun gains(q0: Double, q1: Double, q2: Double): EcuCalibrationSnapshot {
        val rpms = arrayOf(2000.0, 6000.0)
        fun curve(value: Double) = Map3d(arrayOf(0.0), rpms, Array(rpms.size) { arrayOf(value) })
        val q2Map = Map3d(arrayOf(0.0, 500.0), rpms, Array(rpms.size) { arrayOf(q2, q2) })
        return EcuCalibrationSnapshot(
            label = "gains", platform = EcuPlatform.ME7,
            ldrq0dy = curve(q0), ldrq1dy = curve(q1), kfldrq2 = q2Map
        )
    }

    /** I-term after one second of [stepMs] plant steps with the deviation [ldeAt] the time in milliseconds. */
    private fun iTermAfterOneSecond(stepMs: Int, ldeAt: (Int) -> Double): Double {
        val calibration = gains(q0 = 0.0, q1 = 1.0, q2 = 0.0)
        val controller = BoostController(cycleSec)
        for (ms in 0..1000 step stepMs) {
            controller.step(
                dtSec = stepMs / 1000.0, lde = ldeAt(ms), dynamicThreshold = 50.0, lowerLimitPct = 0.0, upperLimitPct = 95.0
            ) { mode, time, cycle, lde, previous ->
                me7.simulator.computeClosedLoopPidStep(mode, time, cycle, 4000.0, lde, previous, 50.0, calibration, me7.physics)
            }
        }
        return controller.lditvPct
    }

    @Test
    fun `one second adds twenty increments at any plant step`() {
        // ME7 LDRPID runs every 50 ms: 20 increments of LDRQ1DY 1.0 % per 100 hPa at 100 hPa.
        for (stepMs in listOf(10, 20, 50)) assertEquals(20.0, iTermAfterOneSecond(stepMs) { 100.0 }, 1e-9, "$stepMs ms")
    }

    @Test
    fun `a deviation that changes every 100 ms integrates the same at any plant step`() {
        val trace = { ms: Int -> 60.0 + 10.0 * (ms / 100) }
        val at50 = iTermAfterOneSecond(50, trace)
        assertEquals(at50, iTermAfterOneSecond(10, trace), 1e-9)
        assertEquals(at50, iTermAfterOneSecond(20, trace), 1e-9)
    }

    @Test
    fun `a plant step that covers two cycles keeps the D part of each`() {
        val calibration = gains(q0 = 0.0, q1 = 0.0, q2 = 2.0)
        val controller = BoostController(cycleSec)
        fun step(dtSec: Double, lde: Double) = controller.step(dtSec, lde, 50.0, 0.0, 95.0) { mode, time, cycle, now, previous ->
            me7.simulator.computeClosedLoopPidStep(mode, time, cycle, 4000.0, now, previous, 50.0, calibration, me7.physics)
        }
        step(0.0, 100.0)
        step(0.1, 120.0)

        // 20 mbar over two 50 ms cycles is 10 mbar a cycle: D = 2.0 x 10 / 100.
        assertEquals(0.2, controller.ldrdtvPct, 1e-9)
    }

    @Test
    fun `KFLDRQ2 is taken off Q0 in full`() {
        // P = (2.0 - 1.6) * 100 / 100, D = 1.6 * (100 - 80) / 100.
        val step = me7.simulator.computeClosedLoopPidStep(
            PidSimulator.PidMode.DYNAMIC, cycleSec, cycleSec, 4000.0, 100.0, 80.0, 50.0, gains(2.0, 1.0, 1.6), me7.physics
        )
        assertEquals(0.4, step.ldptv, 1e-9)
        assertEquals(0.32, step.ldrdtv, 1e-9)
    }

    @Test
    fun `the stock 551M takes a KFLDRQ2 above its Q0 off in full`() {
        // 8D0907551M-0002, read with its XDF at 0.05 % per 100 hPa a bit: LDRQ0DY at 2520 rpm is raw 284 = 14.2,
        // KFLDRQ2 at 2520 rpm and 300 hPa is raw 500 = 25.0. So P = (14.2 - 25.0) * 300 / 100 and, the deviation
        // having risen from 200, D = 25.0 * 100 / 100.
        val step = me7.simulator.computeClosedLoopPidStep(
            PidSimulator.PidMode.DYNAMIC, cycleSec, cycleSec, 2520.0, 300.0, 200.0, 50.0, Stock551m.snapshot, me7.physics
        )
        assertEquals(-32.4, step.ldptv, 1e-9)
        assertEquals(25.0, step.ldrdtv, 1e-9)
    }

    @Test
    fun `duty stays between zero and TVLDMX while the P part is negative`() {
        val tvldmx = assertNotNull(Stock551m.snapshot.tvldmx)
        val pulls = PlantLogLoader.segmentWotPulls(Stock551m.samples)
        val steps = pulls.flatMap {
            ClosedLoopEngineSimulator.replayPullOverLoggedRpm(Stock551m.plant, Stock551m.snapshot, it).steps
        } + ClosedLoopEngineSimulator.simulatePull(Stock551m.plant, Stock551m.snapshot).steps

        assertTrue(steps.isNotEmpty())
        assertTrue(steps.all { it.wgdcPct in 0.0..tvldmx }, "${steps.minOf { it.wgdcPct }}..${steps.maxOf { it.wgdcPct }}")

        // Even a P part far past the whole duty range, here (0 - 90) * lde / 100 on a large deviation.
        val rpms = arrayOf(1000.0, 7000.0)
        val hard = Stock551m.snapshot.copy(kfldrq2 = Map3d(arrayOf(0.0, 2000.0), rpms, Array(rpms.size) { arrayOf(90.0, 90.0) }))
        val driven = ClosedLoopEngineSimulator.simulatePull(Stock551m.plant, hard).steps
        assertTrue(driven.all { it.wgdcPct in 0.0..tvldmx })
    }
}
