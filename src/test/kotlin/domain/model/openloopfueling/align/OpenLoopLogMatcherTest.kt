package domain.model.openloopfueling.align

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract.Header
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Which wideband log goes with which ME7 log. */
class OpenLoopLogMatcherTest {

    private val filter = OpenLoopPullFilter(
        minThrottleAngle = 80.0, minRpm = 2000.0, minPointsMe7 = 20, minPointsAfr = 20, maxAfr = 16.0,
    )
    private val pull = 10.0..15.0

    /** Two drives of 30 s: at every offset within 5 s their speeds are hundreds of rpm apart. */
    private fun rpm(drive: Int, t: Double) = 4000.0 + 1500.0 * sin(2 * PI * t / if (drive == 1) 25.0 else 9.0)

    private fun me7(id: String, drive: Int, clock: Double, wot: Boolean = true, ownWideband: Boolean = false): OpenLoopMe7Log {
        val t = List(600) { it / 20.0 }
        return OpenLoopMe7Log(
            id, "$id.csv",
            buildMap {
                put(Header.START_TIME_HEADER, listOf(clock))
                put(Header.TIME_STAMP_COLUMN_HEADER, t)
                put(Header.RPM_COLUMN_HEADER, t.map { rpm(drive, it) })
                put(Header.THROTTLE_PLATE_ANGLE_HEADER, t.map { if (wot && it in pull) 95.0 else 10.0 })
                put(Header.MAF_VOLTAGE_HEADER, t.map { 3.0 })
                put(Header.MAF_GRAMS_PER_SECOND_HEADER, t.map { 150.0 })
                put(Header.REQUESTED_LAMBDA_HEADER, t.map { 0.8 })
                put(Header.STFT_COLUMN_HEADER, t.map { 1.0 })
                put(Header.LTFT_COLUMN_HEADER, t.map { 1.0 })
                put(Header.FUEL_INJECTOR_ON_TIME_HEADER, t.map { 12.0 })
                put(Header.LAMBDA_CONTROL_ACTIVE_HEADER, t.map { if (it in pull) 0.0 else 1.0 })
                if (ownWideband) put(Header.WIDE_BAND_O2_HEADER, t.map { 0.8 })
            }
        )
    }

    private fun wideband(id: String, drive: Int, clock: Double): OpenLoopWidebandLog {
        val t = List(600) { it / 20.0 }
        return OpenLoopWidebandLog(id, "$id.csv", afrLog(t.map { it + clock }, t.map { rpm(drive, it) }, 12.0))
    }

    private fun afrLog(times: List<Double>, rpm: List<Double>, afr: Double) = mapOf(
        AfrLogFileContract.TIMESTAMP to times,
        AfrLogFileContract.RPM_HEADER to rpm,
        AfrLogFileContract.TPS_HEADER to times.map { if (it - times.first() in pull) 95.0 else 10.0 },
        AfrLogFileContract.BOOST_HEADER to times.map { 10.0 },
        AfrLogFileContract.AFR_HEADER to times.map { afr },
    )

    private fun match(
        me7: List<OpenLoopMe7Log>, wideband: List<OpenLoopWidebandLog>, manual: Map<LogPairKey, Double> = emptyMap(),
        matcher: OpenLoopLogMatcher = OpenLoopLogMatcher(),
    ) = matcher.match(
        me7, wideband, filter, 14.7,
        { log, stoich -> afrLog(log.getValue(Header.TIME_STAMP_COLUMN_HEADER), log.getValue(Header.RPM_COLUMN_HEADER), 0.8 * stoich) },
        manual,
    )

    @Test
    fun `every ME7 log gets the wideband log recorded with it and refuses the other`() {
        val found = match(
            listOf(me7("a", 1, 100.0), me7("b", 2, 400.0)),
            listOf(wideband("zb", 2, 401.0), wideband("za", 1, 3702.0)),
        )
        assertEquals(listOf("za", "zb"), found.logs.map { it.aligned.single().id })
        for (log in found.logs) {
            assertEquals(1, log.openLoopPulls)
            assertEquals(1, log.measuredPulls)
            assertEquals(2, log.widebands.size)
            assertIs<LogAlignment.Refused>(log.widebands.last().alignment)
        }
        assertEquals(2, found.aligned.size)
        assertEquals(2, found.measuredPulls)
    }

    @Test
    fun `an ME7 log with no wideband log of its drive is left out`() {
        val found = match(listOf(me7("a", 1, 100.0), me7("b", 2, 100.0)), listOf(wideband("za", 1, 100.0)))
        assertEquals(listOf(1, 0), found.logs.map { it.measuredPulls })
        assertEquals(1, found.aligned.size)
    }

    @Test
    fun `an ME7 log with its own wideband needs no other log`() {
        val found = match(listOf(me7("a", 1, 100.0, ownWideband = true)), listOf(wideband("za", 1, 100.0)))
        val log = found.logs.single()
        assertTrue(log.hasOwnWideband)
        assertEquals(emptyList(), log.widebands)
        assertEquals(1, log.measuredPulls)
        assertEquals(0.8 * 14.7, OpenLoopPulls.measured(found.aligned.single(), filter).single().measuredAfr.first()!!, 1e-9)
    }

    @Test
    fun `an ME7 log without an open-loop pull is not compared`() {
        val log = match(listOf(me7("a", 1, 100.0, wot = false)), listOf(wideband("za", 1, 100.0))).logs.single()
        assertEquals(0, log.openLoopPulls)
        assertEquals(emptyList(), log.widebands)
    }

    @Test
    fun `an offset set by hand replaces the automatic one and goes when it is cleared`() {
        val matcher = OpenLoopLogMatcher()
        val me7 = listOf(me7("a", 1, 100.0))
        val wideband = listOf(wideband("za", 1, 300.0)) // clocks 200 s apart
        val key = LogPairKey("a", "za")
        assertEquals(0, match(me7, wideband, matcher = matcher).measuredPulls)

        val byHand = match(me7, wideband, mapOf(key to 300.0), matcher)
        assertEquals(300.0, assertIs<LogAlignment.Aligned>(byHand.logs.single().widebands.single().alignment).offsetSeconds)
        assertEquals(1, byHand.measuredPulls)

        assertEquals(0, match(me7, wideband, matcher = matcher).measuredPulls)
    }

    @Test
    fun `an offset set by hand on another drive is refused`() {
        val found = match(listOf(me7("a", 1, 100.0)), listOf(wideband("zb", 2, 100.0)), mapOf(LogPairKey("a", "zb") to 100.0))
        val refused = assertIs<LogAlignment.Refused>(found.logs.single().widebands.single().alignment)
        assertEquals(LogAlignment.Reason.RPM_DIFFERS, refused.reason)
        assertEquals(emptyList(), found.aligned)
    }

    @Test
    fun `of two wideband logs that fit, the closer one measures and the one aligned by hand comes first`() {
        val me7 = listOf(me7("a", 1, 100.0))
        val exact = wideband("exact", 1, 100.0)
        val rough = OpenLoopWidebandLog(
            "rough", "rough.csv", exact.data + (AfrLogFileContract.RPM_HEADER to exact.data.getValue(AfrLogFileContract.RPM_HEADER).map { it + 50.0 })
        )
        val found = match(me7, listOf(rough, exact)).logs.single()
        assertEquals(listOf("exact", "rough"), found.aligned.map { it.id })
        assertEquals(listOf("exact.csv"), found.measuredBy, "one log measures a pull, the other adds nothing")

        val byHand = match(me7, listOf(rough, exact), mapOf(LogPairKey("a", "rough") to 100.0)).logs.single()
        assertEquals(listOf("rough", "exact"), byHand.aligned.map { it.id })
        assertEquals(listOf("rough.csv"), byHand.measuredBy)
    }
}
