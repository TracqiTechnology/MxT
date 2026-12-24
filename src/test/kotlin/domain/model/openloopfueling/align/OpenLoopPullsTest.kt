package domain.model.openloopfueling.align

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract.Header
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Each ME7 sample of a pull gets the AFR the wideband read at the same moment. */
class OpenLoopPullsTest {

    private val filter = OpenLoopPullFilter(
        minThrottleAngle = 80.0, minRpm = 2000.0, minPointsMe7 = 20, minPointsAfr = 20, maxAfr = 16.0,
    )

    /** 30 s at 20 Hz; the throttle is open in [pulls] and the engine speed is the same in every one. */
    private fun me7(vararg pulls: ClosedFloatingPointRange<Double>): Map<Header, List<Double>> {
        val t = List(600) { it / 20.0 }
        return mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to t,
            Header.RPM_COLUMN_HEADER to t.map { 4000.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to t.map { x -> if (pulls.any { x in it }) 95.0 else 10.0 },
            Header.MAF_VOLTAGE_HEADER to t.map { 3.0 },
            Header.MAF_GRAMS_PER_SECOND_HEADER to t.map { 150.0 },
            Header.REQUESTED_LAMBDA_HEADER to t.map { 0.8 },
            Header.STFT_COLUMN_HEADER to t.map { 1.0 },
            Header.LTFT_COLUMN_HEADER to t.map { 1.0 },
            Header.FUEL_INJECTOR_ON_TIME_HEADER to t.map { 12.0 },
            Header.LAMBDA_CONTROL_ACTIVE_HEADER to t.map { x -> if (pulls.any { x in it }) 0.0 else 1.0 },
        )
    }

    /** The same drive on a clock [offset] s ahead, at 40 Hz. */
    private fun wideband(
        offset: Double,
        vararg pulls: ClosedFloatingPointRange<Double>,
        afr: (Double) -> Double,
    ): Map<String, List<Double>> {
        val t = List(1200) { it / 40.0 }
        return mapOf(
            AfrLogFileContract.TIMESTAMP to t.map { it + offset },
            AfrLogFileContract.RPM_HEADER to t.map { 4000.0 },
            AfrLogFileContract.TPS_HEADER to t.map { x -> if (pulls.any { x in it }) 95.0 else 10.0 },
            AfrLogFileContract.BOOST_HEADER to t.map { 10.0 },
            AfrLogFileContract.AFR_HEADER to t.map(afr),
        )
    }

    private fun OpenLoopPull.byTime(): Map<Double, Double?> =
        me7.getValue(Header.TIME_STAMP_COLUMN_HEADER).zip(measuredAfr).toMap()

    @Test
    fun `AFR is matched by time and not by engine speed`() {
        // AFR = 10 + t / 10. Engine speed says nothing here: it is 4000 rpm all along.
        val logs = AlignedLogs(me7(10.0..15.0), wideband(700.0, 10.0..15.0) { 10.0 + it / 10.0 }, 700.0)
        val pull = OpenLoopPulls.measured(logs, filter).single()
        for ((t, afr) in pull.byTime()) assertEquals(10.0 + t / 10.0, assertNotNull(afr), 1e-6, "at $t s")
    }

    @Test
    fun `the transport lag reads the AFR of exhaust gas that arrives later`() {
        val logs = AlignedLogs(me7(10.0..15.0), wideband(0.0, 10.0..15.0) { 10.0 + it / 10.0 }, 0.0)
        val pull = OpenLoopPulls.measured(logs, filter.copy(transportLagMs = 500.0)).single()
        for ((t, afr) in pull.byTime()) assertEquals(10.0 + (t + 0.5) / 10.0, assertNotNull(afr), 1e-6, "at $t s")
    }

    @Test
    fun `a pull that only one log shows does not shift the others`() {
        // The wideband log saw a pull at 2..5 s that is not one for the ME7 log, and the ME7 log one at 24..28 s.
        val me7 = me7(10.0..15.0, 24.0..28.0)
        val logs = AlignedLogs(me7, wideband(0.0, 2.0..5.0, 10.0..15.0) { if (it < 6.0) 11.0 else 12.5 }, 0.0)
        assertEquals(2, OpenLoopPulls.inMe7Log(me7, filter).size)
        val pull = OpenLoopPulls.measured(logs, filter).single()
        assertEquals(10.0, pull.me7.getValue(Header.TIME_STAMP_COLUMN_HEADER).first())
        assertTrue(pull.measuredAfr.all { it == 12.5 }, "the AFR of the other pull: ${pull.measuredAfr.distinct()}")
    }

    @Test
    fun `a pull the wideband log covers less than half of is not measured`() {
        val logs = AlignedLogs(me7(10.0..15.0), wideband(0.0, 13.0..18.0) { 12.0 }, 0.0)
        assertEquals(emptyList(), OpenLoopPulls.measured(logs, filter))
    }

    @Test
    fun `gas from before the wideband log's pull is not read as the pull's`() {
        // The throttle opens at 10 s, but the sensor shows 18 until 10.3 s: its pull starts there.
        val logs = AlignedLogs(me7(10.0..15.0), wideband(0.0, 10.0..15.0) { if (it < 10.3) 18.0 else 12.0 }, 0.0)
        val afr = OpenLoopPulls.measured(logs, filter).single().byTime()
        assertNull(afr.getValue(10.0))
        assertNull(afr.getValue(10.25))
        assertEquals(setOf<Double?>(12.0), afr.filterKeys { it >= 10.3 }.values.toSet())
    }

    @Test
    fun `a dropout or a hole in the wideband log is no reading`() {
        val full = wideband(0.0, 10.0..15.0) { if (it == 11.0) 0.0 else 12.0 }
        val keep = full.getValue(AfrLogFileContract.TIMESTAMP).indices.filter { full.getValue(AfrLogFileContract.TIMESTAMP)[it] !in 12.0..13.0 }
        val logs = AlignedLogs(me7(10.0..15.0), full.mapValues { (_, v) -> keep.map(v::get) }, 0.0)
        val afr = OpenLoopPulls.measured(logs, filter).single().byTime()
        assertNull(afr.getValue(11.0), "the sensor read 0")
        assertEquals(12.0, afr.getValue(11.05))
        // The last sample before the hole is at 11.975 s and the first after it at 13.025 s.
        assertEquals(12.0, afr.getValue(12.2), "0.225 s from the last reading")
        assertNull(afr.getValue(12.5), "over half a second from any reading")
        assertEquals(12.0, afr.getValue(12.8), "0.225 s before the next reading")
    }

    @Test
    fun `each pull is measured by the wideband log that covers it`() {
        val first = AlignedWideband(wideband(100.0, 3.0..6.0) { 11.0 }, 100.0)
        val second = AlignedWideband(wideband(900.0, 20.0..25.0) { 12.0 }, 900.0)
        val pulls = OpenLoopPulls.measured(AlignedLogs(me7(3.0..6.0, 20.0..25.0), listOf(first, second)), filter)
        assertEquals(listOf(11.0, 12.0), pulls.map { it.measuredAfr.distinct().single() })
    }
}
