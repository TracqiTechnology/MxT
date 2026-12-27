package data.parser.med17log

import kotlin.math.abs
import kotlin.math.round

/**
 * The unit of one log file's time column. Some DS1 exports count milliseconds under `Time(s)` (issue #463), and only
 * the values tell: whole numbers some milliseconds apart. The same rule as `PlantLogSamples` applies to the same files.
 */
internal object Ds1TimeColumn {
    private const val MAX_ROWS = 512
    private const val MAX_STEPS = 32

    /** Seconds per unit of [rawTimes], one file's time cells in file order: 0.001 for milliseconds, else 1. */
    fun secondsPerUnit(rawTimes: List<Double>): Double {
        val times = mutableListOf<Double>()
        val steps = mutableListOf<Double>()
        for (time in rawTimes.asSequence().take(MAX_ROWS)) {
            if (!time.isFinite()) continue
            val previous = times.lastOrNull()
            times += time
            if (previous != null && time > previous) steps += time - previous
            if (steps.size >= MAX_STEPS) break
        }
        if (times.size < 6 || steps.size < 5) return 1.0
        val medianStep = steps.sorted()[steps.size / 2]
        val wholeTimes = times.count { abs(it - round(it)) < 1e-4 }
        return if (medianStep in 5.0..500.0 && wholeTimes * 5 >= times.size * 4) 0.001 else 1.0
    }
}
