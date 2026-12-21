package domain.model.kfzw

import domain.math.Index
import domain.math.LinearExtrapolation

object Kfzw {
    fun generateKfzw(xAxisOld: Array<Double>, kfzwOld: Array<Array<Double>>, xAxisNew: Array<Double>): Array<Array<Double>> {
        if (kfzwOld.isEmpty() || kfzwOld[0].isEmpty() || xAxisOld.isEmpty() || xAxisNew.isEmpty()) {
            return emptyArray()
        }
        return Array(kfzwOld.size) { i ->
            val cols = minOf(xAxisOld.size, kfzwOld[i].size)
            Array(xAxisNew.size) { j ->
                if (cols == 0) return@Array -13.5
                if (cols == 1) return@Array maxOf(kfzwOld[i][0], -13.5)

                var indexKey = Index.getInsertIndex(xAxisOld.take(cols), xAxisNew[j])

                if (indexKey > 0 && indexKey < cols - 1 && xAxisNew[j] < xAxisOld[indexKey]) {
                    indexKey--
                }

                var i0: Int
                var i1: Int
                if (indexKey < cols - 1) {
                    i0 = indexKey
                    i1 = indexKey + 1
                } else {
                    i0 = indexKey - 1
                    i1 = indexKey
                }

                // If duplicate axis breakpoints collapse x0 == x1, widen to a distinct neighbor if one exists
                while (xAxisOld[i0] == xAxisOld[i1] && i1 < cols - 1) i1++
                while (xAxisOld[i0] == xAxisOld[i1] && i0 > 0) i0--

                val x0 = xAxisOld[i0]
                val x1 = xAxisOld[i1]
                val y0 = kfzwOld[i][i0]
                val y1 = kfzwOld[i][i1]

                maxOf(LinearExtrapolation.extrapolate(arrayOf(x0, x1), arrayOf(y0, y1), xAxisNew[j]), -13.5)
            }
        }
    }

    /**
     * Conservatively clamps a rescaled ignition table ([kfzwNew] on [xAxisNew]) so its continuous
     * piecewise-linear curve never advances timing above the base curve ([kfzwOld] on [xAxisOld])
     * anywhere in boost (`load >= minLoadPct`).
     *
     * Eliminates two ignition-advance hazards when widening a KFZW load axis:
     * 1. Interior chord advance when wider new breakpoints bridge across a concave-down base cell.
     * 2. Upward linear extrapolation past `xAxisOld.last()`.
     */
    fun clampNoAdvanceOverBase(
        xAxisOld: Array<Double>,
        kfzwOld: Array<Array<Double>>,
        xAxisNew: Array<Double>,
        kfzwNew: Array<Array<Double>>,
        minLoadPct: Double = 80.0,
        quantizeStepDeg: Double = 0.75,
        minFloorDeg: Double = -13.5
    ): Array<Array<Double>> {
        if (kfzwOld.isEmpty() || kfzwNew.isEmpty() || xAxisOld.isEmpty() || xAxisNew.isEmpty()) {
            return kfzwNew
        }
        val step = quantizeStepDeg.takeIf { it.isFinite() && it > 0.0 } ?: 0.75
        val oldColsMax = xAxisOld.size
        val newColsMax = xAxisNew.size

        fun floorRaw(v: Double): Double = kotlin.math.floor(v / step + 1e-9) * step

        fun evalPiecewiseFlatTop(xs: Array<Double>, zs: Array<Double>, len: Int, xq: Double): Double {
            if (len <= 0) return minFloorDeg
            if (len == 1 || xq <= xs[0]) return zs[0]
            if (xq >= xs[len - 1]) return zs[len - 1]
            for (k in 0 until len - 1) {
                if (xq <= xs[k + 1]) {
                    val span = xs[k + 1] - xs[k]
                    if (span <= 0.0) return zs[k]
                    val t = (xq - xs[k]) / span
                    return zs[k] + t * (zs[k + 1] - zs[k])
                }
            }
            return zs[len - 1]
        }

        val checkLoads = buildList {
            if (minLoadPct.isFinite()) add(minLoadPct)
            for (x in xAxisOld) if (x.isFinite() && x >= minLoadPct) add(x)
            for (x in xAxisNew) if (x.isFinite() && x >= minLoadPct) add(x)
        }.distinct().sorted()

        return Array(kfzwNew.size) { row ->
            val oldRow = kfzwOld.getOrNull(row) ?: return@Array kfzwNew[row].copyOf()
            val oldLen = minOf(oldColsMax, oldRow.size)
            val outRow = kfzwNew[row].copyOf()
            val newLen = minOf(newColsMax, outRow.size)
            if (oldLen == 0 || newLen == 0) return@Array outRow

            // Never raise cells that were already more retarded than minFloorDeg in stock kfzwOld
            val oldRowMin = (0 until oldLen).map { oldRow[it] }.filter { it.isFinite() }.minOrNull()
            val rowFloor = if (oldRowMin != null && oldRowMin < minFloorDeg) minOf(minFloorDeg, floorRaw(oldRowMin)) else minFloorDeg
            fun floorToGrid(v: Double): Double = maxOf(floorRaw(v), rowFloor)

            val oldTop = xAxisOld[oldLen - 1]
            // Pass 1: Clamp breakpoints at or above minLoadPct to flat-top base curve and floor
            // to the quantization grid so signed truncation toward zero in BinWriter never advances
            // timing upward on writeback. Also floor a negative boundary column straddling minLoadPct.
            for (c in 0 until newLen) {
                val xq = xAxisNew[c]
                if (!xq.isFinite() || !outRow[c].isFinite()) continue
                if (xq >= minLoadPct) {
                    val baseVal = evalPiecewiseFlatTop(xAxisOld, oldRow, oldLen, xq)
                    outRow[c] = floorToGrid(minOf(outRow[c], baseVal))
                } else if (c + 1 < newLen && xAxisNew[c + 1].isFinite() && xAxisNew[c + 1] >= minLoadPct && outRow[c] < 0.0) {
                    outRow[c] = floorToGrid(outRow[c])
                }
            }

            // Pass 2: Pull the higher-weight endpoint (leverage <= 2x) of any wider chord spanning
            // concave base breakpoints, floored to the quantization grid.
            for (iter in 0 until 40) {
                var changed = false
                for (xq in checkLoads) {
                    val baseVal = evalPiecewiseFlatTop(xAxisOld, oldRow, oldLen, xq)
                    val newVal = evalPiecewiseFlatTop(xAxisNew, outRow, newLen, xq)
                    val excess = newVal - baseVal
                    if (excess > 1e-4) {
                        // Locate enclosing segment [xAxisNew[j], xAxisNew[j + 1]]
                        var seg = newLen - 1
                        for (j in 0 until newLen - 1) {
                            if (xq in xAxisNew[j]..xAxisNew[j + 1]) {
                                seg = j
                                break
                            }
                        }
                        val pullCol: Int
                        val chosenWeight: Double
                        if (seg >= newLen - 1) {
                            pullCol = newLen - 1
                            chosenWeight = 1.0
                        } else {
                            val leftX = xAxisNew[seg]
                            val rightX = xAxisNew[seg + 1]
                            val rightWeight = if (rightX > leftX) ((xq - leftX) / (rightX - leftX)).coerceIn(0.0, 1.0) else 1.0
                            if (rightWeight >= 0.5) {
                                pullCol = seg + 1
                                chosenWeight = rightWeight
                            } else {
                                pullCol = seg
                                chosenWeight = 1.0 - rightWeight
                            }
                        }
                        val requiredDrop = excess / chosenWeight.coerceAtLeast(0.5)
                        var targetCol = pullCol
                        var nextVal = floorToGrid(outRow[targetCol] - requiredDrop)
                        if (nextVal >= outRow[targetCol] - 1e-9 && seg < newLen - 1) {
                            val altCol = if (pullCol == seg + 1) seg else seg + 1
                            val altWeight = if (altCol == seg + 1) {
                                val span = xAxisNew[seg + 1] - xAxisNew[seg]
                                if (span > 0.0) ((xq - xAxisNew[seg]) / span).coerceIn(0.0, 1.0) else 1.0
                            } else {
                                val span = xAxisNew[seg + 1] - xAxisNew[seg]
                                if (span > 0.0) ((xAxisNew[seg + 1] - xq) / span).coerceIn(0.0, 1.0) else 1.0
                            }
                            if (altWeight > 1e-3 && (xAxisNew[altCol] >= minLoadPct || xAxisNew[seg + 1] >= minLoadPct)) {
                                targetCol = altCol
                                nextVal = floorToGrid(outRow[targetCol] - excess / altWeight)
                            }
                        }
                        if (nextVal < outRow[targetCol] - 1e-9) {
                            outRow[targetCol] = nextVal
                            changed = true
                        }
                    }
                }
                // Keep extrapolated columns past oldTop (in boost) non-increasing
                for (c in 1 until newLen) {
                    if (xAxisNew[c] >= minLoadPct && xAxisNew[c] > oldTop + 1e-6 && outRow[c] > outRow[c - 1] + 1e-9) {
                        outRow[c] = floorToGrid(outRow[c - 1])
                        changed = true
                    }
                }
                if (!changed) break
            }
            outRow
        }
    }
}
