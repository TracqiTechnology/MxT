package domain.model.simulator.plant

import kotlin.math.abs
import kotlin.math.floor

/**
 * How far the intake temperature has risen by each moment of a full-throttle pull, as the car's logged pulls show it:
 * the median of their rises from their own first row.
 */
class IntakeTemperatureRise private constructor(
    /** The rise (°C) every [STEP_SEC] from the start of a pull; the last holds for longer pulls. */
    private val rise: DoubleArray,
    /** The worst mean miss (°C) of one logged pull told from the others and its own first temperature. */
    val errorC: Double
) {
    /** The rise (°C) [sec] seconds into a pull. */
    fun at(sec: Double): Double {
        val x = (sec / STEP_SEC).coerceIn(0.0, (rise.size - 1).toDouble())
        val i = floor(x).toInt()
        return if (i + 1 < rise.size) rise[i] + (rise[i + 1] - rise[i]) * (x - i) else rise[i]
    }

    /** One pull's logged temperature over the time since its first row. */
    private class Trace(val sec: DoubleArray, val iat: DoubleArray) {
        fun riseAt(t: Double): Double {
            val after = sec.indexOfFirst { it >= t }
            if (after <= 0) return 0.0
            val f = (t - sec[after - 1]) / (sec[after] - sec[after - 1])
            return iat[after - 1] + (iat[after] - iat[after - 1]) * f - iat[0]
        }
    }

    companion object {
        /** With fewer pulls than this that log a temperature, a what-if pull keeps the one it starts at. */
        const val MIN_PULLS = 4
        private const val STEP_SEC = 0.5
        /** A moment only one pull reaches says nothing about the car. */
        private const val MIN_PULLS_AT_A_MOMENT = 2

        fun fit(pulls: List<LoggedWotPull>): IntakeTemperatureRise? {
            val traces = pulls.mapNotNull { pull ->
                val rows = pull.samples.filter { it.iatLogged && it.iatC.isFinite() && it.timeSec.isFinite() }
                    .distinctBy { it.timeSec }.sortedBy { it.timeSec }
                if (rows.size < 2) null
                else Trace(DoubleArray(rows.size) { rows[it].timeSec - rows[0].timeSec }, DoubleArray(rows.size) { rows[it].iatC })
            }
            if (traces.size < MIN_PULLS) return null
            val worst = traces.indices.maxOf { left ->
                val others = curve(traces.filterIndexed { i, _ -> i != left })
                val told = IntakeTemperatureRise(others, 0.0)
                val pull = traces[left]
                pull.sec.indices.map { abs(pull.iat[0] + told.at(pull.sec[it]) - pull.iat[it]) }.average()
            }
            return IntakeTemperatureRise(curve(traces), worst)
        }

        private fun curve(traces: List<Trace>): DoubleArray {
            val rise = mutableListOf(0.0)
            var t = STEP_SEC
            while (true) {
                val reaching = traces.filter { it.sec.last() >= t }
                if (reaching.size < MIN_PULLS_AT_A_MOMENT) break
                val sorted = reaching.map { it.riseAt(t) }.sorted()
                rise += (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2.0
                t += STEP_SEC
            }
            return rise.toDoubleArray()
        }
    }
}
