package domain.model.openloopfueling.align

import data.contract.AfrLogFileContract
import data.parser.afrlog.AfrLogParser
import data.parser.me7log.Me7LogParser
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import support.OpenLoopPair
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [LogAligner] on the real pair, on logs of other days, and on traces whose offset is known by construction. The real
 * offset comes from `src/test/resources/openloop/open_loop_pairing.py`, which runs no MxT code.
 */
class LogAlignerTest {

    private fun me7(path: String): OpenLoopMe7Log {
        val file = File(path)
        assertTrue(file.isFile, "ME7 log fixture missing: $path")
        return OpenLoopMe7Log(path, file.name, Me7LogParser().parseLogFile(Me7LogParser.LogType.OPEN_LOOP, file))
    }

    private val zeitronix by lazy {
        OpenLoopWidebandLog("z", "zeitronix.csv", AfrLogParser.parseFile(OpenLoopPair.WIDEBAND_LOG)).rpm
    }

    private fun trace(from: Double, to: Double, step: Double = 0.05, rpm: (Double) -> Double): RpmTrace {
        val times = List(((to - from) / step).toInt() + 1) { from + it * step }
        return RpmTrace.of(times, times.map(rpm))
    }

    /** A drive that never repeats itself within five minutes: three speeds that share no short period. */
    private fun drive(t: Double) =
        3000.0 + 900.0 * sin(2 * PI * t / 47.0) + 700.0 * sin(2 * PI * t / 13.0) + 500.0 * sin(2 * PI * t / 311.0)

    private fun refusal(alignment: LogAlignment) = assertIs<LogAlignment.Refused>(alignment).reason

    @Test
    fun `the logs recorded together are aligned although the export's clock is five hours off`() {
        val log = me7(OpenLoopPair.ME7_LOG.path)
        val found = assertIs<LogAlignment.Aligned>(LogAligner.align(log.rpm, zeitronix, log.startClock))
        assertEquals(OpenLoopPair.OFFSET_SECONDS, found.offsetSeconds, 0.03)
        assertEquals(37.27, found.rpmDifference, 0.5)
        assertFalse(found.manual)
    }

    @Test
    fun `the logs recorded together are found by RPM when no clock is known`() {
        val log = me7(OpenLoopPair.ME7_LOG.path)
        val found = assertIs<LogAlignment.Aligned>(LogAligner.align(log.rpm, zeitronix, null))
        assertEquals(OpenLoopPair.OFFSET_SECONDS, found.offsetSeconds, 0.03)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "example/me7/logs/me7/me7logger.csv",
            "example/me7/logs/me7/log_typical_20190105_094614.csv",
            "example/me7/logs/me7/log_typical_20190120_150427.csv",
            "example/me7/logs/me7/log_typical_20200825_141742.csv",
        ]
    )
    fun `an ME7 log of another day is refused`(path: String) {
        val log = me7(path)
        assertIs<LogAlignment.Refused>(LogAligner.align(log.rpm, zeitronix, log.startClock))
        assertIs<LogAlignment.Refused>(LogAligner.align(log.rpm, zeitronix, null))
    }

    @Test
    fun `twenty seconds around one pull need the clock`() {
        // 401 rows of the real ME7 log around its second pull; TimeStamp and start time are as recorded.
        val log = me7("src/test/resources/openloop/log_derived_openloop_rkukg.csv")
        val found = assertIs<LogAlignment.Aligned>(LogAligner.align(log.rpm, zeitronix, log.startClock))
        assertEquals(18863.081, found.offsetSeconds, 0.03)

        assertEquals(LogAlignment.Reason.TOO_SHORT, refusal(LogAligner.align(log.rpm, zeitronix, null)))
        // The clock points at a part of the drive that looks nothing like it.
        assertEquals(LogAlignment.Reason.RPM_DIFFERS, refusal(LogAligner.align(log.rpm, zeitronix, log.startClock!! + 60.0)))
    }

    @Test
    fun `clocks a few seconds and whole time zones apart still agree`() {
        val me7 = trace(0.0, 30.0, rpm = ::drive)
        // The ME7 log starts at 14:23 past the hour. The export runs from 10 s before it, 3.4 s fast and 5 h 45 min ahead.
        val offset = 14 * 60 + 23.0 + 3.4 + (5 * 60 + 45) * 60
        val wideband = trace(offset - 10.0, offset + 40.0) { drive(it - offset) }
        val found = assertIs<LogAlignment.Aligned>(LogAligner.align(me7, wideband, 14 * 60 + 23.0))
        assertEquals(offset, found.offsetSeconds, 0.011)
        assertEquals(LogAlignment.Reason.TOO_SHORT, refusal(LogAligner.align(me7, wideband, null)))
    }

    @Test
    fun `an idling end of a long export does not win over the drive`() {
        // The ME7 log idles, drives a minute and idles again; the clocks are exact. The export runs on for 15 minutes and
        // ends idling, so in the next time zone 20 s of idle fit better than the drive does with its 30 rpm of noise.
        fun rpm(t: Double) = if (t in 20.0..80.0) drive(t) else 850.0
        val me7 = trace(0.0, 100.0, rpm = ::rpm)
        val wideband = trace(0.0, 920.0) { rpm(it) + if (it in 20.0..80.0) 30.0 else 0.0 }
        val found = assertIs<LogAlignment.Aligned>(LogAligner.align(me7, wideband, 0.0))
        assertEquals(0.0, found.offsetSeconds, 0.1)
        assertEquals(100.0, found.overlapSeconds, 0.5)
    }

    @Test
    fun `a drive that repeats itself is refused without a clock`() {
        fun lap(t: Double) = 3500.0 + 1500.0 * sin(2 * PI * t / 40.0)
        val me7 = trace(0.0, 100.0, rpm = ::lap)
        val wideband = trace(0.0, 300.0) { lap(it - 85.0) }
        assertEquals(LogAlignment.Reason.SEVERAL_FITS, refusal(LogAligner.align(me7, wideband, null)))
        assertEquals(85.0, assertIs<LogAlignment.Aligned>(LogAligner.align(me7, wideband, 85.0)).offsetSeconds, 0.011)
    }

    @Test
    fun `a second fit less than twice as far off is refused without a clock`() {
        // The export holds the drive twice, 80 rpm and 130 rpm off: 130 is over the limit of 120 but too near the 80.
        val me7 = trace(0.0, 100.0, rpm = ::drive)
        fun twice(second: Double) = trace(0.0, 200.0) { if (it < 100.0) drive(it) + 80.0 else drive(it - 100.0) + second }
        assertEquals(LogAlignment.Reason.SEVERAL_FITS, refusal(LogAligner.align(me7, twice(130.0), null)))
        assertEquals(0.0, assertIs<LogAlignment.Aligned>(LogAligner.align(me7, twice(400.0), null)).offsetSeconds, 0.1)
    }

    @Test
    fun `nothing is read across a hole of over a second`() {
        val times = List(101) { it / 10.0 }.filterNot { it > 4.0 && it < 6.0 || it > 8.0 && it < 8.9 }
        val trace = RpmTrace.of(times, times.map { 1000.0 + 100.0 * it })
        assertTrue(trace.at(5.0).isNaN(), "between 4.0 and 6.0 s there is no engine speed, not ${trace.at(5.0)}")
        assertEquals(1845.0, trace.at(8.45), 1e-6)
    }

    @Test
    fun `an offset set by hand needs three seconds in common`() {
        val me7 = trace(0.0, 30.0) { 3000.0 }
        val wideband = trace(500.0, 530.0) { 3000.0 }
        assertEquals(LogAlignment.Reason.NO_OVERLAP, refusal(LogAligner.alignManually(me7, wideband, 528.0)))
        assertIs<LogAlignment.Aligned>(LogAligner.alignManually(me7, wideband, 526.0))
    }

    @Test
    fun `a log without engine speed is refused`() {
        val some = trace(0.0, 30.0, rpm = ::drive)
        val stopped = trace(0.0, 30.0) { 0.0 }
        assertEquals(LogAlignment.Reason.NO_ME7_RPM, refusal(LogAligner.align(stopped, some, 0.0)))
        assertEquals(LogAlignment.Reason.NO_WIDEBAND_RPM, refusal(LogAligner.align(some, stopped, 0.0)))
        assertEquals(LogAlignment.Reason.NO_WIDEBAND_RPM, refusal(LogAligner.alignManually(some, stopped, 0.0)))
    }

    @Test
    fun `an offset set by hand is kept while the engine speeds are near each other`() {
        // 100 rpm/s, so a shift of n seconds puts the logs n x 100 rpm apart.
        val me7 = trace(0.0, 30.0) { 2000.0 + 100.0 * it }
        val wideband = trace(500.0, 530.0) { 2000.0 + 100.0 * (it - 500.0) }
        val near = assertIs<LogAlignment.Aligned>(LogAligner.alignManually(me7, wideband, 502.0))
        assertTrue(near.manual)
        assertEquals(502.0, near.offsetSeconds)
        assertEquals(200.0, near.rpmDifference, 1e-6)
        assertEquals(28.0, near.overlapSeconds, 0.051)

        val far = assertIs<LogAlignment.Refused>(LogAligner.alignManually(me7, wideband, 504.0))
        assertEquals(LogAlignment.Reason.RPM_DIFFERS, far.reason)
        assertEquals("RPM differs by 400 rpm", far.text)
        assertEquals(LogAlignment.Reason.NO_OVERLAP, refusal(LogAligner.alignManually(me7, wideband, 600.0)))
    }

    @Test
    fun `the clock offset is a shift of zero in the time zone where the logs overlap`() {
        val me7 = trace(0.0, 60.0, rpm = ::drive)
        val wideband = trace(7205.0, 7265.0, rpm = ::drive) // two hours ahead, started 5 s into the hour
        assertEquals(7200.0 + 10.0, LogAligner.clockOffset(me7, wideband, 10.0), 1e-6)
        assertEquals(7205.0, LogAligner.clockOffset(me7, wideband, null), 1e-6, "no clock: both start together")
        assertEquals(900.0 + 10.0, LogAligner.clockOffset(me7, wideband, 10.0, near = 905.0), 1e-6)

        // Two time zones overlap: the first by 10 s, the second by the whole ME7 log.
        val long = trace(50.0, 1000.0, rpm = ::drive)
        assertEquals(900.0, LogAligner.clockOffset(me7, long, 0.0), 1e-6)
    }

    @Test
    fun `the time of a Zeitronix export is the time of day`() {
        // First data row of zeitronix.csv: `grep -m1 '^[0-9]' example/me7/logs/ziet/zeitronix.csv`.
        val first = AfrLogParser.parseFile(OpenLoopPair.WIDEBAND_LOG).getValue(AfrLogFileContract.TIMESTAMP).first()
        val time = OpenLoopPair.WIDEBAND_LOG.readLines().first { it.firstOrNull()?.isDigit() == true && ":" in it }.substringBefore(',')
        val (h, m, s) = time.trim().split(':')
        assertEquals(h.toInt() * 3600 + m.toInt() * 60 + s.toDouble(), first, 1e-6)
    }
}
