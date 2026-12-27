package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.logs.BoostAgreement
import domain.math.Index
import domain.math.map.Map3d
import kotlin.math.abs

/** Log provenance is preserved for a sweep even where the file's KFLDRL axis has no matching breakpoint. */
object FixedDutyMeasurements {
    sealed interface LogProvenance {
        data class HeldRun(val duty: Int) : LogProvenance
        data object Ordinary : LogProvenance
        data object Unverified : LogProvenance
    }

    data class LogGroup(val provenance: LogProvenance, val values: Map<Header, List<Double>>) {
        internal val commandedDuty: Int? get() = (provenance as? LogProvenance.HeldRun)?.duty
    }

    data class Cell(val boost: Double, val ambient: Double, val count: Int)

    data class Curve(
        val rpm: Array<Double>,
        val held: Map<Int, List<Cell?>>,
        val older: Map<Int, List<Cell?>>,
        val nativeDuties: Array<Double>
    ) {
        private val grid = Array(20) { it * 5.0 }

        fun sweep(chosen: Int? = null): FixedDutySweep.State = FixedDutySweep.of(
            held.mapValues { (_, cells) -> cells.map { it?.count ?: 0 }.toIntArray() },
            IntArray(grid.size) { at -> older[at * 5]?.count { (it?.count ?: 0) >= MIN_SAMPLES } ?: 0 },
            grid,
            chosen,
            nativeDuties
        )

        fun cell(duty: Int, row: Int): Cell? = held[duty]?.getOrNull(row) ?: older[duty]?.getOrNull(row)

        fun runCell(duty: Int, row: Int): Cell? =
            if (duty == 0) baseline(row) else held[duty]?.getOrNull(row)

        /** The measured baseline run, with the older baseline used only when no run qualifies. */
        fun baseline(row: Int): Cell? {
            val haveBaselineRun = 0 in sweep().runs
            return (if (haveBaselineRun) held[0] else older[0])?.getOrNull(row)?.takeIf { it.count >= MIN_SAMPLES }
        }

        fun measuredOverAmbient(hpaPerUnit: Double, runsOnly: Boolean = false): Map3d = Map3d(
            grid, rpm, Array(rpm.size) { row ->
                Array(grid.size) { column ->
                    val cell = if (runsOnly) runCell(column * 5, row) else cell(column * 5, row)
                    (cell?.boost ?: Double.NaN) * hpaPerUnit
                }
            }
        )

        fun counts(runsOnly: Boolean = false): Array<IntArray> = Array(rpm.size) { row ->
            IntArray(grid.size) { column ->
                val cell = if (runsOnly) runCell(column * 5, row) else cell(column * 5, row)
                cell?.count ?: 0
            }
        }

        /** Fill a native breakpoint only from neighboring, actually measured run duties. */
        internal fun interpolated(duty: Double, row: Int, measuredRuns: List<Int>): Cell? {
            val low = measuredRuns.lastOrNull { it < duty && (held[it]?.get(row)?.count ?: 0) >= MIN_SAMPLES }
                ?: return null
            val high = measuredRuns.firstOrNull { it > duty && (held[it]?.get(row)?.count ?: 0) >= MIN_SAMPLES }
                ?: return null
            if (high - low > FixedDutySweep.MAX_RUN_GAP) return null
            val a = requireNotNull(held[low]?.get(row))
            val b = requireNotNull(held[high]?.get(row))
            val fraction = (duty - low) / (high - low)
            return Cell(
                a.boost + (b.boost - a.boost) * fraction,
                a.ambient + (b.ambient - a.ambient) * fraction,
                minOf(a.count, b.count)
            )
        }
    }

    internal data class Prepared(
        val curve: Curve,
        /** Null keeps the exact existing proposal input, including row order and optional channels. */
        val directSamples: Map<Header, List<Double>>?
    )

    private const val MIN_SAMPLES = BoostAgreement.MIN_ROWS_PER_CELL

    private class Accumulator(var boost: Double = 0.0, var ambient: Double = 0.0, var count: Int = 0) {
        fun cell(): Cell? = if (count == 0) null else Cell(boost / count, ambient / count, count)
    }

    internal fun prepare(
        groups: List<LogGroup>,
        rpm: Array<Double>,
        nativeDuties: Array<Double>,
        correctTemperatures: Boolean,
        minThrottle: Double,
        filterTransients: Boolean
    ): Prepared {
        val held = mutableMapOf<Int, Array<Accumulator>>()
        val older = mutableMapOf<Int, Array<Accumulator>>()
        val offGrid = groups.any { group ->
            group.commandedDuty?.let { duty -> nativeDuties.none { abs(it - duty) < 0.01 } } ?: false
        }
        val direct = mutableMapOf<Header, MutableList<Double>>()
        val columns = groups.flatMap { it.values.keys }.toSet()
        val rpmList = rpm.toList()
        val olderGrid = List(20) { it * 5.0 }

        for (group in groups) {
            val commanded = group.commandedDuty
            val values = group.values
            // Keep these rows in the ordinary proposal, but they cannot qualify a guided run or baseline.
            val canGuideSweep = group.provenance != LogProvenance.Unverified
            val adjusted = if (correctTemperatures) {
                LdrpidTansCorrection.apply(values, minThrottle, pooledLogHasTans = true).values
            } else values
            val x = adjusted[Header.RPM_COLUMN_HEADER].orEmpty()
            val wg = adjusted[Header.WASTEGATE_DUTY_CYCLE_HEADER].orEmpty()
            val p = adjusted[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
            val baro = adjusted[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
            val tps = adjusted[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
            val time = adjusted[Header.TIME_STAMP_COLUMN_HEADER]
            val isOffGridRun = commanded != null && nativeDuties.none { abs(it - commanded) < 0.01 }
            for (i in 0 until listOf(x, wg, p, baro, tps).minOf { it.size }) {
                val matches = commanded != null && holds(commanded, wg[i])
                val qualifies = tps[i] >= BoostAgreement.WOT_TPS_THRESHOLD && x[i].isFinite() && wg[i].isFinite() && p[i] > baro[i] &&
                    p[i].isFinite() && baro[i].isFinite() &&
                    (!filterTransients || !LdrpidCalculator.isSpoolTransient(i, p, wg, time))
                if (canGuideSweep && qualifies && rpm.isNotEmpty() && (commanded == null || matches)) {
                    val duty = commanded ?: if (wg[i] in 0.0..<5.0) 0
                    else maxOf(5, Index.getInsertIndex(olderGrid, wg[i]) * 5)
                    val rows = (if (commanded == null) older else held).getOrPut(duty) {
                        Array(rpm.size) { Accumulator() }
                    }
                    val cell = rows[Index.getInsertIndex(rpmList, x[i])]
                    cell.boost += p[i] - baro[i]
                    cell.ambient += baro[i]
                    cell.count++
                }
                if (offGrid) {
                    for (header in columns) {
                        val value = if (header == Header.THROTTLE_PLATE_ANGLE_HEADER &&
                            (!qualifies || (isOffGridRun && matches))) Double.NaN
                        else adjusted[header]?.getOrNull(i) ?: Double.NaN
                        direct.getOrPut(header) { mutableListOf() }.add(value)
                    }
                }
            }
        }
        return Prepared(
            Curve(rpm, held.mapValues { (_, rows) -> rows.map { it.cell() } },
                older.mapValues { (_, rows) -> rows.map { it.cell() } }, nativeDuties),
            direct.takeIf { offGrid && it.isNotEmpty() }
        )
    }

    private fun holds(commanded: Int, logged: Double): Boolean =
        if (commanded == 0) logged in 0.0..<5.0 else abs(logged - commanded) <= 2.5
}
