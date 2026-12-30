package domain.model.kfzw

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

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
    /** The part of the retard KFZWWLNM takes, in whole steps of 0.75°; 0 where KFZW keeps it all. */
    val excessRetardDeg: Double,
    /** Whether FZWWLRLN lets any of KFZWWLNM act at this row, so the row says something about its cell. */
    val weighted: Boolean = true,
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
 *
 * The ECU weighs KFZWWLNM by FZWWLRLN over engine speed and load (lines 151482 and 151556), so only a row where the
 * file's weight is 1 or more moves anything to it. A level under the knock threshold is no knock, as KFZW takes none
 * of it either. What is moved is in whole steps of the map, so that nothing is lost between the two pages.
 *
 * KFZWWLNM has no load axis: one of its cells acts on every KFZW cell its rows come from. It takes no more than leaves
 * each of those loads, with what KFZW takes there, within one step of its own knock.
 */
object Me7IatKnockSplit {

    /**
     * Whether the split is in force: Intake Temp writes KFZWWLNM and the definition holds it. Without either, the
     * warm part would be written nowhere, so KFZW takes all of it.
     */
    fun applies(intakeTempWritesKfzwwlnm: Boolean, tables: List<Pair<TableDefinition, Map3d>>): Boolean =
        intakeTempWritesKfzwwlnm && find(tables, KFZWWLNM) != null

    /** What of [tables] a split reads: it gives the same parts for as long as this stays equal. */
    fun inputsOf(tables: List<Pair<TableDefinition, Map3d>>): List<Any?> = listOf(
        weightMap(tables)?.second?.let { map ->
            listOf(map.xAxis.toList(), map.yAxis.toList(), map.zAxis.map { it.toList() })
        },
        offsetMap(tables)?.second?.let { listOf(it.xAxis.toList(), it.yAxis.toList()) },
    )

    /** The warm-up offset of this definition, and the weight the ECU reads it with. */
    fun offsetMap(tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? = find(tables, KFZWWLNM)

    fun weightMap(tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? = find(tables, FZWWLRLN)

    private fun find(tables: List<Pair<TableDefinition, Map3d>>, symbol: Regex): Pair<TableDefinition, Map3d>? =
        tables.firstOrNull { (def, map) ->
            map.zAxis.sumOf { it.size } > 1 &&
                // A description names its own map first; FZWWLRLN's goes on to mention KFZWWLNM.
                (symbol.containsMatchIn(def.tableName) || symbol.matchAt(def.tableDescription.trim(), 0) != null)
        }

    /** The rows the Knock page takes out of KFZW and KFZW2; [kfzw] is KFZW as the file has it. */
    fun knockPageSamples(
        samples: List<EngineLogSample>,
        intakeTempWritesKfzwwlnm: Boolean,
        tables: List<Pair<TableDefinition, Map3d>>,
        kfzw: Map3d?,
    ): List<EngineLogSample> =
        if (kfzw == null || !applies(intakeTempWritesKfzwwlnm, tables)) samples
        else split(samples, kfzw, tables).baseSamples

    /**
     * [tables] is the open file: it gives FZWWLRLN and KFZWWLNM. Without the weight, or without an air temperature of
     * KFZWWLNM above the reference, KFZW keeps all the knock.
     */
    fun split(
        samples: List<EngineLogSample>,
        kfzw: Map3d,
        tables: List<Pair<TableDefinition, Map3d>>,
        refMinIatC: Double = CalibrationDefaults.ME7_KNOCK_REFERENCE_IAT_MIN_C,
        refMaxIatC: Double = CalibrationDefaults.ME7_KNOCK_REFERENCE_IAT_MAX_C,
        minLoadPct: Double = KfzwKnockOverlay.DEFAULT_MIN_LOAD_PCT,
    ): Me7IatKnockSplitResult {
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfzw)
        val rpmAxis = if (rpmOnX) kfzw.xAxis else kfzw.yAxis
        val loadAxis = if (rpmOnX) kfzw.yAxis else kfzw.xAxis
        val weight = weightMap(tables)?.second
        val usable = offsetMap(tables)?.second?.let { airAxisOf(it).any { air -> air > refMaxIatC } } == true

        fun cellOf(s: EngineLogSample): Me7IatKnockCell? =
            if (rpmAxis.isEmpty() || loadAxis.isEmpty() || !KfzwKnockOverlay.isEligible(s, minLoadPct)) null
            else Me7IatKnockCell(nearest(rpmAxis, s.rpm), nearest(loadAxis, s.actualLoadPct))

        fun weightAt(s: EngineLogSample): Double {
            val map = weight ?: return 0.0
            return if (EcuCalibrationSnapshot.isRpmOnXAxis(map)) map.lookup(s.rpm, s.actualLoadPct)
            else map.lookup(s.actualLoadPct, s.rpm)
        }

        val levels = HashMap<Me7IatKnockCell, Double>()
        for (s in samples) {
            if (!s.iatLogged || !(s.iatC >= refMinIatC && s.iatC <= refMaxIatC)) continue
            val cell = cellOf(s) ?: continue
            levels[cell] = maxOf(levels[cell] ?: 0.0, retard(s))
        }

        val offset = offsetMap(tables)?.second
        val rows = samples.map { s ->
            val cell = cellOf(s)
            if (cell == null || !(s.iatLogged && s.iatC.isFinite() && s.iatC > refMaxIatC)) {
                return@map Row(s, cell, warm = false)
            }
            val level = levels[cell]
            val at = if (usable) weightAt(s) else 0.0
            val above = if (level == null || at < 1.0 - 1e-9) 0.0 else {
                val counted = if (level < KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG) 0.0 else level
                floor((retard(s) - counted) / STEP_DEG + 1e-9).coerceAtLeast(0.0) * STEP_DEG
            }
            val offsetCell = if (at > 0.0) offset?.let { offsetCellOf(it, s.rpm, s.iatC, refMaxIatC) } else null
            Row(s, cell, warm = true, level, above, at, offsetCell)
        }
        val taken = offsetPulls(rows)

        val kept = LinkedHashSet<Me7IatKnockCell>()
        val warm = mutableListOf<Me7IatKnockPoint>()
        val split = rows.map { row ->
            val kr = retard(row.sample)
            val moved = row.offsetCell?.let { minOf(row.above, taken.getValue(it)) } ?: 0.0
            if (row.warm && row.cell != null) {
                if (row.level == null) kept += row.cell
                warm += Me7IatKnockPoint(
                    row.sample.rpm, row.sample.actualLoadPct, row.sample.iatC, kr, row.level, moved, row.weight > 0.0
                )
            }
            SplitKnockSample(row.sample, kr - moved, moved)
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

    /** A logged row on its way to the split: its KFZW cell, and what KFZWWLNM could take of its knock. */
    private class Row(
        val sample: EngineLogSample,
        val cell: Me7IatKnockCell?,
        val warm: Boolean,
        val level: Double? = null,
        /** The knock above the level of its cell, in whole steps, where FZWWLRLN weighs the row fully. */
        val above: Double = 0.0,
        val weight: Double = 0.0,
        /** The KFZWWLNM cell that acts on the row. */
        val offsetCell: Pair<Int, Int>? = null,
    )

    /**
     * What each KFZWWLNM cell takes: the most any of its rows knocks above its level, lowered a step at a time while
     * that and KFZW's own pull would take more than a step past the knock of one of the loads it acts on.
     */
    private fun offsetPulls(rows: List<Row>): Map<Pair<Int, Int>, Double> {
        val groups = rows.filter { it.offsetCell != null }.groupBy { it.offsetCell!! to it.cell!! }
        val pulls = HashMap<Pair<Int, Int>, Double>()
        for ((key, ofIt) in groups) {
            val most = minOf(ofIt.maxOf { it.above }, KfzwKnockOverlay.MAX_AUTO_RETARD_DEG)
            pulls[key.first] = maxOf(pulls[key.first] ?: 0.0, most)
        }
        val byCell = rows.filter { it.cell != null }.groupBy { it.cell!! }
        do {
            // As the Knock page will take it: the most left in the cell, up to the next step.
            val kfzw = byCell.mapValues { (_, ofCell) ->
                val left = ofCell.maxOf { row ->
                    retard(row.sample) - (row.offsetCell?.let { minOf(row.above, pulls.getValue(it)) } ?: 0.0)
                }
                if (left < KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG) 0.0
                else ceil(left / STEP_DEG - 1e-9) * STEP_DEG
            }
            val over = groups.filter { (key, ofIt) ->
                val pull = pulls.getValue(key.first)
                val total = kfzw.getValue(key.second) + ofIt.maxOf { it.weight } * pull
                pull > 0.0 && total > ofIt.maxOf { retard(it.sample) } + STEP_DEG + 1e-9
            }.keys.map { it.first }.toSet()
            for (cell in over) pulls[cell] = (pulls.getValue(cell) - STEP_DEG).coerceAtLeast(0.0)
        } while (over.isNotEmpty())
        return pulls
    }

    /** The air and engine speed breakpoints of [offset] that take a warm row; null where no air is above [refMaxIatC]. */
    private fun offsetCellOf(offset: Map3d, rpm: Double, iatC: Double, refMaxIatC: Double): Pair<Int, Int>? {
        val airAxis = airAxisOf(offset)
        val rpmAxis = if (EcuCalibrationSnapshot.isRpmOnXAxis(offset)) offset.xAxis else offset.yAxis
        val air = airAxis.indices.filter { airAxis[it] > refMaxIatC }.minByOrNull { abs(airAxis[it] - iatC) }
        return if (air == null || rpmAxis.isEmpty()) null else air to nearestIndex(rpmAxis, rpm)
    }

    /**
     * The retard (°KW, positive) each cell of [kfzwwlnm] takes, `[row][col]`. At each warm temperature the logs
     * reached, a cell a weighted row is nearest to takes the largest excess there, 0 if it had none, and a cell
     * above it in rpm that the logs did not reach takes what the next lower logged rpm took. Below the first logged
     * rpm, and at a temperature the logs did not reach, nothing is taken. A cell at or below [refMaxIatC] takes
     * nothing, as KFZW has its level in that air already: a row nearest to one goes to the nearest breakpoint above,
     * and nowhere where the map has none. The temperature and rpm axes are told apart by their values.
     * [applyToKfzwwlnm] writes the result at what the map can store.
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
        val rpmAxis = if (rpmOnX) kfzwwlnm.xAxis else kfzwwlnm.yAxis
        /** Air breakpoint -> rpm breakpoint -> the pull there, for the cells the logs reached. */
        val reached = HashMap<Int, HashMap<Int, Double>>()
        for (point in splitResult.warmPoints) {
            if (!point.weighted) continue
            val (air, rpm) = offsetCellOf(kfzwwlnm, point.rpm, point.iatC, refMaxIatC) ?: continue
            val pull = if (point.excessRetardDeg < knockThresholdDeg - 1e-9) 0.0
            else (point.excessRetardDeg * marginFactor).coerceAtMost(KfzwKnockOverlay.MAX_AUTO_RETARD_DEG)
            val column = reached.getOrPut(air) { HashMap() }
            column[rpm] = maxOf(column[rpm] ?: 0.0, pull)
        }
        val ascending = rpmAxis.indices.sortedBy { rpmAxis[it] }
        for ((air, column) in reached) {
            var below = 0.0
            for (rpm in ascending) {
                below = column[rpm] ?: below
                pulls[if (rpmOnX) air else rpm][if (rpmOnX) rpm else air] = below
            }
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

    private fun airAxisOf(offset: Map3d): Array<Double> =
        if (EcuCalibrationSnapshot.isRpmOnXAxis(offset)) offset.yAxis else offset.xAxis

    private fun retard(s: EngineLogSample): Double =
        if (s.maxKnockRetardDeg.isFinite()) abs(s.maxKnockRetardDeg) else 0.0

    private fun nearestIndex(axis: Array<Double>, query: Double): Int =
        axis.indices.minBy { abs(axis[it] - query) }

    private fun nearest(axis: Array<Double>, query: Double): Double = axis[nearestIndex(axis, query)]

    /** One step of KFZWWLNM, as the ECU counts ignition. */
    private const val STEP_DEG = 0.75

    private val KFZWWLNM = Regex("(?<![A-Za-z0-9_])KFZWWLNM(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
    private val FZWWLRLN = Regex("(?<![A-Za-z0-9_])FZWWLRLN(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
}
