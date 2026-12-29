package domain.model.maf

import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopFuelingCorrection
import domain.model.closedloopfueling.ClosedLoopFuelingCorrectionManager
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrection

/** MLHFM as the closed- and open-loop corrections of the same logs leave it together. */
data class MafCorrection(
    /** The curve corrected, a column curve. */
    val inputMlhfm: Map3d,
    val correctedMlhfm: Map3d,
    /** The polynomial fit of [correctedMlhfm]; the corrected curve itself until one is asked for. */
    val fitMlhfm: Map3d,
    /** The correction at each voltage, as a fraction. */
    val corrections: Map<Double, Double>,
    val closed: ClosedLoopFuelingCorrection?,
    val open: OpenLoopMlhfmCorrection?,
    /** The offset (kg/h) the corrections left out of the scaling. */
    val mlofsKgH: Double,
) {
    /** The mean of closed loop's corrections at the voltages it has samples at, in percent; null without any. */
    val closedPercent: Double?
        get() = closed?.let { source -> percent(source.correctedAfrMap) { closedCovers(source, it) } }

    /** The same of open loop. */
    val openPercent: Double?
        get() = open?.let { source -> percent(source.correctedAfrMap) { openCovers(source, it) } }

    private fun percent(corrections: Map<Double, Double>, covers: (Double) -> Boolean): Double? =
        inputMlhfm.yAxis.filter(covers).mapNotNull { corrections[it]?.takeIf(Double::isFinite) }
            .takeIf { it.isNotEmpty() }?.average()?.times(100)

    companion object {
        private fun closedCovers(source: ClosedLoopFuelingCorrection, voltage: Double) =
            source.correctionsAfrMap[voltage].orEmpty().size > ClosedLoopFuelingCorrectionManager.MIN_SAMPLES_THRESHOLD

        private fun openCovers(source: OpenLoopMlhfmCorrection, voltage: Double) =
            source.meanAfrMap[voltage]?.isFinite() == true

        /**
         * One curve of the two corrections of [input]. Where both have samples at a voltage the curve takes their
         * average, where one has, that one. A voltage neither has samples at takes what their smoothing and gap
         * filling carry there: the average of the corrections that say anything. With one source the curve is that
         * source's own. Null without either.
         */
        fun combine(
            input: Map3d,
            closed: ClosedLoopFuelingCorrection?,
            open: OpenLoopMlhfmCorrection?,
            closedMlofsKgH: Double = 0.0,
            openMlofsKgH: Double = 0.0,
        ): MafCorrection? {
            if (closed == null && open == null) return null
            val offset = maxOf(
                if (closed != null) closedMlofsKgH else 0.0,
                if (open != null) openMlofsKgH else 0.0,
            )
            val corrections = input.yAxis.associateWith { voltage ->
                val closedValue = closed?.correctedAfrMap?.get(voltage)?.takeIf(Double::isFinite)
                val openValue = open?.correctedAfrMap?.get(voltage)?.takeIf(Double::isFinite)
                val closedCovers = closed != null && closedCovers(closed, voltage)
                val openCovers = open != null && openCovers(open, voltage)
                when {
                    closed == null -> openValue ?: 0.0
                    open == null -> closedValue ?: 0.0
                    closedCovers && openCovers -> ((closedValue ?: 0.0) + (openValue ?: 0.0)) / 2
                    closedCovers -> closedValue ?: 0.0
                    openCovers -> openValue ?: 0.0
                    else -> listOfNotNull(closedValue, openValue).filter { it != 0.0 }.average().takeIf(Double::isFinite) ?: 0.0
                }
            }
            val values = Array(input.yAxis.size) { row ->
                val old = input.zAxis[row][0]
                val factor = corrections.getValue(input.yAxis[row]) + 1.0
                arrayOf(if (old <= offset) old else maxOf(offset, (old - offset) * factor + offset))
            }
            val corrected = Map3d(input.xAxis.copyOf(), input.yAxis.copyOf(), values)
            return MafCorrection(input, corrected, corrected, corrections, closed, open, offset)
        }
    }
}
