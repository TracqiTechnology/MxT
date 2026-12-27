package domain.model.pidgains

import domain.math.map.Map3d
import domain.model.pidgains.OscillationDetector.Sample
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OscillationDetectorTest {

    private fun sinePull(
        freqHz: Double,
        sampleRateHz: Double,
        durationSec: Double,
        amplitudeHpa: Double = 80.0,
        offsetHpa: Double = 20.0
    ): List<Sample> {
        val count = (durationSec * sampleRateHz).toInt()
        return List(count) { i ->
            val t = i / sampleRateHz
            Sample(t, offsetHpa + amplitudeHpa * sin(2.0 * PI * freqHz * t))
        }
    }

    @Test
    fun `detects 2 Hz sine sampled at 20 Hz with 0_5 s period`() {
        // t in [0, 2.45]: first upward crossing after arming low is 0.5 s, then 1.0, 1.5, 2.0 s -> 3 full cycles.
        val pull = sinePull(freqHz = 2.0, sampleRateHz = 20.0, durationSec = 2.5, amplitudeHpa = 80.0)
        val result = assertIs<OscillationDetector.Result.Periodic>(OscillationDetector.detect(pull))
        assertEquals(0.5, result.periodSec, 0.01)
        assertEquals(3, result.cycles)
        assertEquals(80.0, result.amplitudeHpa, 5.0)
    }

    @Test
    fun `refuses monotonic ramp`() {
        val pull = List(60) { i -> Sample(i * 0.05, i * 10.0) }
        assertIs<OscillationDetector.Result.Refused>(OscillationDetector.detect(pull))
    }

    @Test
    fun `refuses single overshoot decaying quickly`() {
        val pull = List(80) { i ->
            val t = i * 0.05
            Sample(t, 120.0 * exp(-3.5 * t) * sin(2.0 * PI * 2.0 * t))
        }
        assertIs<OscillationDetector.Result.Refused>(OscillationDetector.detect(pull))
    }

    @Test
    fun `refuses only two complete cycles`() {
        val pull = sinePull(freqHz = 2.0, sampleRateHz = 20.0, durationSec = 1.25, amplitudeHpa = 80.0)
        assertIs<OscillationDetector.Result.Refused>(OscillationDetector.detect(pull))
    }

    @Test
    fun `refuses noise at one sensor step`() {
        val pull = sinePull(freqHz = 2.0, sampleRateHz = 20.0, durationSec = 3.0, amplitudeHpa = 10.0)
        assertIs<OscillationDetector.Result.Refused>(OscillationDetector.detect(pull, signalStepHpa = 10.0))
    }

    @Test
    fun `refuses 3 samples per period`() {
        val pull = sinePull(freqHz = 2.0, sampleRateHz = 6.0, durationSec = 3.5, amplitudeHpa = 80.0)
        assertIs<OscillationDetector.Result.Refused>(OscillationDetector.detect(pull))
    }

    @Test
    fun `refuses drifting period`() {
        val pull = List(100) { i ->
            val t = i * 0.04
            val freq = 1.0 + 0.5 * t // chirps from 1 Hz to 3 Hz
            Sample(t, 80.0 * sin(2.0 * PI * freq * t))
        }
        assertIs<OscillationDetector.Result.Refused>(OscillationDetector.detect(pull))
    }

    @Test
    fun `refuses missing or non-increasing timestamps`() {
        val badNaN = sinePull(2.0, 20.0, 2.5).mapIndexed { i, s -> if (i == 5) s.copy(timeSec = Double.NaN) else s }
        assertIs<OscillationDetector.Result.Refused>(OscillationDetector.detect(badNaN))
        val badDup = sinePull(2.0, 20.0, 2.5).mapIndexed { i, s -> if (i == 5) s.copy(timeSec = 0.2) else s }
        assertIs<OscillationDetector.Result.Refused>(OscillationDetector.detect(badDup))
    }

    @Test
    fun `steady gains match the hand check and fill every cell`() {
        val gains = assertNotNull(SteadyGains.fromOscillation(criticalGain = 10.0, periodSec = 0.5))
        assertEquals(4.0, gains.steadyP, 1e-9)
        val steadyI = assertNotNull(gains.steadyI)
        assertEquals(0.5, steadyI, 1e-9)

        assertNull(SteadyGains.fromOscillation(0.0, 0.5))
        assertNull(SteadyGains.fromOscillation(10.0, 0.0))
        assertNull(SteadyGains.fromOscillation(10.0, 0.5, sampleTimeSec = 0.0))

        val template = Map3d(arrayOf(1000.0, 2000.0, 3000.0), arrayOf(0.0), arrayOf(arrayOf(0.1, 0.2, 0.3)))
        val filled = SteadyGains.filled(template, steadyI)
        assertEquals(listOf(0.5, 0.5, 0.5), filled.zAxis[0].toList())
    }
}
