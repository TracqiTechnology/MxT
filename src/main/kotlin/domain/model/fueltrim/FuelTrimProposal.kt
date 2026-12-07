package domain.model.fueltrim

/** A cell by (rpm row, load column) on the rk_w table's own axes. */
typealias FuelTrimCell = Pair<Int, Int>

/**
 * What a fuel trim pass puts into one rk_w table, cell by cell.
 *
 * A corrected cell becomes `base × (1 + correction / 100)` on the map the logs were taken against (the
 * logs' revision), never on the draft's current cell: applying the same logs again gives the same value,
 * so a correction cannot be applied twice. A cell the tuner kept goes back to the base value. Every other
 * cell is not this pass's business: it keeps what the draft holds, so edits made elsewhere survive.
 */
object FuelTrimProposal {

    /**
     * The table the draft holds after the pass.
     *
     * @param base the logs' revision's cells
     * @param current the draft's cells now (same shape as [base])
     * @param corrections `[rpmIdx][loadIdx]` in percent on the same axes, 0.0 where nothing is corrected
     * @param kept cells that go back to [base]
     */
    fun proposed(
        base: Array<Array<Double>>,
        current: Array<Array<Double>>,
        corrections: Array<DoubleArray>,
        kept: Set<FuelTrimCell> = emptySet()
    ): Array<Array<Double>> =
        Array(base.size) { r ->
            Array(base[r].size) { c ->
                val correction = corrections.getOrNull(r)?.getOrNull(c) ?: 0.0
                when {
                    (r to c) in kept -> base[r][c]
                    correction != 0.0 -> base[r][c] * (1.0 + correction / 100.0)
                    else -> current.getOrNull(r)?.getOrNull(c) ?: base[r][c]
                }
            }
        }

    /** The change in percent from [base] to [proposed], or null where the cell is unchanged. */
    fun changePercent(base: Double, proposed: Double): Double? =
        if (proposed == base || base == 0.0) null else (proposed / base - 1.0) * 100.0
}
