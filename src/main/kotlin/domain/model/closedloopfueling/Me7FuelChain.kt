package domain.model.closedloopfueling

/**
 * Total fuel-mass correction of the ME7 mixture chain (GK/GKRA) relative to the
 * pre-additive pilot fuel mass, recovered from logged signals.
 *
 * Chain order per the ME7 FR (private me7-internal/me7/me7-raw.txt, lines
 * 158173-158191; rka_w 158180-158181, lamsbg_w division 158182-158184, fr_w
 * 158184-158185, rkukg_w 158187, fra_w 158188-158189, purge share 158190-158191):
 *
 *   pilot (rlp·fvst, ×KFBS) + rka_w → ÷ lamsbg_w → × fr_w → + rkukg_w → × fra_w
 *     → − purge share → logged rk_w
 *
 * The logged rk_w is the chain's output. On samples with rkukg_w = 0 and the
 * purge share 0 — callers must drop or flag the other samples BEFORE calling
 * [withAdditive] — it inverts as
 *
 *   rk_pre = rk_w · lamsbg_w / (fr_w · fra_w) − rka_w
 *   factor = fr_w · fra_w · (rk_pre + rka_w) / rk_pre
 *
 * Without rk_w and rka_w only the multiplicative trims are known: factor = fr_w · fra_w.
 */
object Me7FuelChain {

    /** fr_w · fra_w — the factor when the log carries no rk_w / rka_w. */
    fun trims(fr: Double, fra: Double): Double = fr * fra

    /**
     * Factor with the additive adaptation separated from the logged rk_w (see the
     * class KDoc). With rka_w = 0 there is nothing to separate and the result is
     * fr_w · fra_w. Returns null when rka_w ≠ 0 cannot be separated: lamsbg_w
     * unknown (null) or not positive, or rk_pre not positive. Callers exclude such
     * samples from the correction and count them instead of guessing.
     */
    fun withAdditive(fr: Double, fra: Double, rk: Double, rka: Double, lamsbg: Double?): Double? {
        val trims = trims(fr, fra)
        if (rka == 0.0) return trims
        if (lamsbg == null || !(lamsbg > 0.0) || !(trims > 0.0)) return null
        val rkPre = rk * lamsbg / trims - rka
        if (!(rkPre > 0.0)) return null
        return trims * (rkPre + rka) / rkPre
    }
}
