package domain.model.simulator.replay

import domain.model.simulator.plant.EngineLogSample
import kotlin.math.sqrt

/** The RMS error of a replayed pull, one row per log row. */
object ReplayErrors {
    /** Below this speed a pull is still spooling. */
    const val AFTER_SPOOL_RPM = 3500.0
    const val MIN_PAIRS = 5

    /**
     * Over the rows from [AFTER_SPOOL_RPM] where both the log and the model have a value; null with fewer than [MIN_PAIRS].
     * [predicted] and [logged] take the row's index, so each stays lined up with [samples].
     */
    fun rmse(samples: List<EngineLogSample>, predicted: (Int) -> Double, logged: (Int) -> Double): Double? {
        val squares = samples.indices.filter { samples[it].rpm >= AFTER_SPOOL_RPM }
            .map { val miss = predicted(it) - logged(it); miss * miss }.filter { it.isFinite() }
        return if (squares.size >= MIN_PAIRS) sqrt(squares.average()) else null
    }
}
