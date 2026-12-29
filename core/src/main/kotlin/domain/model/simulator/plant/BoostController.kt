package domain.model.simulator.plant

import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel

/**
 * The boost controller as the ECU runs it: once every [cycleSec], holding the P, I and D parts of its output in between.
 * The plant can step faster or slower than that without changing what the controller does.
 */
class BoostController(private val cycleSec: Double, initialLditvPct: Double = 0.0) {

    var lditvPct = initialLditvPct
        private set
    var ldptvPct = 0.0
        private set
    var ldrdtvPct = 0.0
        private set
    var mode = PidSimulator.PidMode.DYNAMIC
        private set

    private var previousLde = 0.0
    private var sinceRunSec = 0.0
    private var started = false

    /**
     * Moves [dtSec] on from the previous call (ignored on the first) with control deviation [lde], running [law] once
     * for every cycle that has ended. [law] gets the mode, the time since the first run (0 on it), the cycle and the
     * deviation at the previous run.
     */
    fun step(
        dtSec: Double,
        lde: Double,
        dynamicThreshold: Double,
        lowerLimitPct: Double,
        upperLimitPct: Double,
        law: (mode: PidSimulator.PidMode, timeSec: Double, dtSec: Double, lde: Double, previousLde: Double) -> EcuPhysicsModel.PidStepResult
    ) {
        fun run(first: Boolean) {
            mode = when (mode) {
                PidSimulator.PidMode.DYNAMIC ->
                    if (!first && previousLde > 0.0 && lde <= 0.0) PidSimulator.PidMode.QUASI_STATIONARY else mode
                PidSimulator.PidMode.QUASI_STATIONARY ->
                    if (lde > dynamicThreshold) PidSimulator.PidMode.DYNAMIC else mode
            }
            val result = law(mode, if (first) 0.0 else cycleSec, cycleSec, lde, previousLde)
            lditvPct = (lditvPct + result.deltaLditv).coerceIn(lowerLimitPct, upperLimitPct)
            ldptvPct = result.ldptv
            ldrdtvPct = result.ldrdtv
            previousLde = lde
        }

        if (!started) {
            started = true
            run(first = true)
            return
        }
        sinceRunSec += dtSec
        while (sinceRunSec >= cycleSec - ROUNDING_SEC) {
            sinceRunSec -= cycleSec
            run(first = false)
        }
    }

    private companion object {
        /** Plant steps summed in floating point may fall this short of a whole cycle. */
        const val ROUNDING_SEC = 1e-9
    }
}
