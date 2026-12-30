package domain.model.kfzw

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import kotlin.math.abs

/** One logged row, with its knock retard (°KW, positive) divided between KFZW and KFZWWLNM. */
data class SplitKnockSample(
    val sample: EngineLogSample,
    /** The retard KFZW and KFZW2 take. */
    val baseKnockRetardDeg: Double,
    /** The retard above the KFZW cell's level at 20 to 30 °C, in air above 30 °C. */
    val iatExcessKnockRetardDeg: Double,
)

/** A row in air above the reference, for Intake Temp's chart and for KFZWWLNM. */
data class Me7IatKnockPoint(
    val rpm: Double,
    val loadPct: Double,
    val iatC: Double,
    val loggedRetardDeg: Double,
    /** The level of the row's KFZW cell at 20 to 30 °C; null where the cell has no row there. */
    val levelDeg: Double?,
    /** [loggedRetardDeg] above [levelDeg]; 0 where there is no level. */
    val excessRetardDeg: Double,
)

/** A KFZW cell by its breakpoints. */
data class Me7IatKnockCell(val rpm: Double, val loadPct: Double)

data class Me7IatKnockSplitResult(
    /** The input rows with `maxKnockRetardDeg` cut to what KFZW takes, for [KfzwKnockOverlay.analyzeSamples]. */
    val baseSamples: List<EngineLogSample>,
    /** Every input row, in order, with both parts; they add up to the logged retard. */
    val splitSamples: List<SplitKnockSample>,
    /** The level of each KFZW cell that has a row at 20 to 30 °C: its greatest retard there. */
    val levelByCell: Map<Me7IatKnockCell, Double>,
    /** The KFZW cells with rows above 30 °C and none at 20 to 30 °C: KFZW keeps all their knock. */
    val cellsKept: Set<Me7IatKnockCell>,
    /** The eligible rows above 30 °C. */
    val warmPoints: List<Me7IatKnockPoint>,
)

/**
 * ME7 knock split between the Knock page (KFZW) and Intake Temp (KFZWWLNM, an ignition offset by rpm and intake
 * temperature, me7-raw.txt lines 151471-151558): the level at 20 to 30 °C goes into KFZW, only what rises above it
 * with intake temperature into KFZWWLNM. The level is read cell by cell on KFZW's own rpm and load breakpoints, so
 * both pages divide a row alike whichever of them calls.
 */
object Me7IatKnockSplit {

    /**
     * Whether the split is in force: Intake Temp writes KFZWWLNM and the definition holds it. Without either, the
     * warm part would be written nowhere, so KFZW takes all of it.
     */
    fun applies(intakeTempWritesKfzwwlnm: Boolean, tables: List<Pair<TableDefinition, Map3d>>): Boolean =
        intakeTempWritesKfzwwlnm && tables.any { (def, _) ->
            KFZWWLNM.containsMatchIn(def.tableName) || KFZWWLNM.containsMatchIn(def.tableDescription)
        }

    /** The rows the Knock page takes out of KFZW and KFZW2; [kfzw] is KFZW as the file has it. */
    fun knockPageSamples(
        samples: List<EngineLogSample>,
        intakeTempWritesKfzwwlnm: Boolean,
        tables: List<Pair<TableDefinition, Map3d>>,
        kfzw: Map3d?,
    ): List<EngineLogSample> =
        if (kfzw == null || !applies(intakeTempWritesKfzwwlnm, tables)) samples else split(samples, kfzw).baseSamples

    fun split(
        samples: List<EngineLogSample>,
        kfzw: Map3d,
        refMinIatC: Double = CalibrationDefaults.ME7_KNOCK_REFERENCE_IAT_MIN_C,
        refMaxIatC: Double = CalibrationDefaults.ME7_KNOCK_REFERENCE_IAT_MAX_C,
        minLoadPct: Double = KfzwKnockOverlay.DEFAULT_MIN_LOAD_PCT,
    ): Me7IatKnockSplitResult {
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfzw)
        val rpmAxis = if (rpmOnX) kfzw.xAxis else kfzw.yAxis
        val loadAxis = if (rpmOnX) kfzw.yAxis else kfzw.xAxis

        fun cellOf(s: EngineLogSample): Me7IatKnockCell? =
            if (rpmAxis.isEmpty() || loadAxis.isEmpty() || !KfzwKnockOverlay.isEligible(s, minLoadPct)) null
            else Me7IatKnockCell(nearest(rpmAxis, s.rpm), nearest(loadAxis, s.actualLoadPct))

        val levels = HashMap<Me7IatKnockCell, Double>()
        for (s in samples) {
            if (!s.iatLogged || !(s.iatC >= refMinIatC && s.iatC <= refMaxIatC)) continue
            val cell = cellOf(s) ?: continue
            levels[cell] = maxOf(levels[cell] ?: 0.0, retard(s))
        }

        val kept = LinkedHashSet<Me7IatKnockCell>()
        val warm = mutableListOf<Me7IatKnockPoint>()
        val split = samples.map { s ->
            val kr = retard(s)
            val cell = if (s.iatLogged && s.iatC.isFinite() && s.iatC > refMaxIatC) cellOf(s) else null
            if (cell == null) return@map SplitKnockSample(s, kr, 0.0)
            val level = levels[cell]
            if (level == null) kept += cell
            val base = if (level == null) kr else minOf(kr, level)
            warm += Me7IatKnockPoint(s.rpm, s.actualLoadPct, s.iatC, kr, level, kr - base)
            SplitKnockSample(s, base, kr - base)
        }
        return Me7IatKnockSplitResult(
            baseSamples = split.map {
                if (it.iatExcessKnockRetardDeg == 0.0) it.sample
                else it.sample.copy(maxKnockRetardDeg = it.baseKnockRetardDeg)
            },
            splitSamples = split,
            levelByCell = levels,
            cellsKept = kept,
            warmPoints = warm,
        )
    }

    /**
     * The retard (°KW, positive) each cell of [kfzwwlnm] takes, `[row][col]`: the largest excess logged nearest to it,
     * times [marginFactor], and 0 where the logs did not reach. The temperature and rpm axes are told apart by their
     * values. A cell at or below [refMaxIatC] takes nothing, as KFZW has its level in that air already: a row
     * nearest to one goes to the nearest breakpoint above, and nowhere where the map has none. [applyToKfzwwlnm]
     * writes the result at what the map can store.
     */
    fun projectExcessOntoKfzwwlnm(
        splitResult: Me7IatKnockSplitResult,
        kfzwwlnm: Map3d,
        marginFactor: Double = 1.0,
        knockThresholdDeg: Double = KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG,
        refMaxIatC: Double = CalibrationDefaults.ME7_KNOCK_REFERENCE_IAT_MAX_C,
    ): Array<DoubleArray> {
        require(marginFactor.isFinite() && marginFactor > 0.0) { "marginFactor must be finite and positive" }
        val rows = kfzwwlnm.zAxis.size
        val cols = kfzwwlnm.zAxis.firstOrNull()?.size ?: 0
        val pulls = Array(rows) { DoubleArray(cols) }
        if (rows == 0 || cols == 0 || kfzwwlnm.xAxis.isEmpty() || kfzwwlnm.yAxis.isEmpty()) return pulls
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfzwwlnm)
        val airAxis = if (rpmOnX) kfzwwlnm.yAxis else kfzwwlnm.xAxis
        val rpmAxis = if (rpmOnX) kfzwwlnm.xAxis else kfzwwlnm.yAxis
        val warmAir = airAxis.indices.filter { airAxis[it] > refMaxIatC }
        if (warmAir.isEmpty()) return pulls
        for (point in splitResult.warmPoints) {
            if (point.excessRetardDeg < knockThresholdDeg - 1e-9) continue
            val air = warmAir.minBy { abs(airAxis[it] - point.iatC) }
            val rpm = nearestIndex(rpmAxis, point.rpm)
            val col = if (rpmOnX) rpm else air
            val row = if (rpmOnX) air else rpm
            val pull = (point.excessRetardDeg * marginFactor).coerceAtMost(KfzwKnockOverlay.MAX_AUTO_RETARD_DEG)
            if (pull > pulls[row][col]) pulls[row][col] = pull
        }
        return pulls
    }

    /** [kfzwwlnm] with [pulls] taken off, each cell at [atOrAbove] so that it never loses more than its pull. */
    fun applyToKfzwwlnm(kfzwwlnm: Map3d, pulls: Array<DoubleArray>, atOrAbove: (Double) -> Double): Map3d = Map3d(
        kfzwwlnm.xAxis.copyOf(),
        kfzwwlnm.yAxis.copyOf(),
        Array(kfzwwlnm.zAxis.size) { r ->
            Array(kfzwwlnm.zAxis[r].size) { c ->
                val current = kfzwwlnm.zAxis[r][c]
                val pull = pulls.getOrNull(r)?.getOrNull(c) ?: 0.0
                if (pull > 0.0 && current.isFinite()) atOrAbove(current - pull) else current
            }
        }
    )

    private fun retard(s: EngineLogSample): Double =
        if (s.maxKnockRetardDeg.isFinite()) abs(s.maxKnockRetardDeg) else 0.0

    private fun nearestIndex(axis: Array<Double>, query: Double): Int =
        axis.indices.minBy { abs(axis[it] - query) }

    private fun nearest(axis: Array<Double>, query: Double): Double = axis[nearestIndex(axis, query)]

    private val KFZWWLNM = Regex("(?<![A-Za-z0-9_])KFZWWLNM(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
}
