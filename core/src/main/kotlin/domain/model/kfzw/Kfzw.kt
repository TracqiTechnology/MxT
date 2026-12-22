package domain.model.kfzw

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.AxisRescaler
import domain.math.Index
import domain.math.LinearExtrapolation
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import java.util.Locale
import kotlin.math.abs

object Kfzw {
    fun generateKfzw(xAxisOld: Array<Double>, kfzwOld: Array<Array<Double>>, xAxisNew: Array<Double>): Array<Array<Double>> {
        if (kfzwOld.isEmpty() || kfzwOld[0].isEmpty() || xAxisOld.isEmpty() || xAxisNew.isEmpty()) {
            return emptyArray()
        }
        return Array(kfzwOld.size) { i ->
            val cols = minOf(xAxisOld.size, kfzwOld[i].size)
            val rowMin = (0 until cols).map { kfzwOld[i][it] }.filter { it.isFinite() }.minOrNull()
            val rowFloor = if (rowMin != null && rowMin < -13.5) rowMin else -13.5
            Array(xAxisNew.size) { j ->
                if (cols == 0) return@Array rowFloor
                if (cols == 1) return@Array maxOf(kfzwOld[i][0], rowFloor)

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

                maxOf(LinearExtrapolation.extrapolate(arrayOf(x0, x1), arrayOf(y0, y1), xAxisNew[j]), rowFloor)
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

    private val KFZW_ADVANCE_TOKEN_REGEX = Regex(
        """(?<![A-Z0-9])KFZW2?(?:_[0-9A-Z_]+)?(?![A-Z0-9])""",
        RegexOption.IGNORE_CASE
    )
    private val IGN_ADVANCE_TITLE_REGEX = Regex(
        """(?<![A-Z0-9])(?:IGN(?:ITION)?\s+(?:TIMING|ANGLE|ADVANCE|GDI(?:\+-PFI)?)|IGCTL_AGGDI(?:PFIOUT|OUT))(?![A-Z0-9])""",
        RegexOption.IGNORE_CASE
    )
    private val NON_ADVANCE_EXCLUSION_REGEX = Regex(
        """(?:KFZWOP|ZWOP|KFZWMS|ZWMS|KFZWMN|ZWMN|KFDZW|KFDZK|KFSWKFZK|OPTIMAL|OPTIMUM|OPT\s+MODEL|OPT\s+IGN|MIN(?:IMUM)?\s+IGN|LATE(?:ST)?\s+(?:POSSIBLE\s+)?IGN|IGCTL_AGLTE|IGCTL_AGCALC(?:MS|SPLTE)|CORR(?:ECTION)?|OFFSET|KFNW|WNW|VVT|CAMSHAFT|RETARD|DWELL|KNOCK|DELTA\s+IGN|WARM-UP|TEMP\s+DEP)""",
        RegexOption.IGNORE_CASE
    )

    /**
     * True iff [def] is a 2D base ignition-advance lookup table (e.g. `KFZW`, `KFZW2`,
     * MED9 `Ignition Timing KFZW_0_A..2_A` / `KFZW2_0_A..2_A`, MED17 `Ignition GDI ... (MAIN) Gasoline/Ethanol N`),
     * explicitly excluding optimal (`KFZWOP`/`Optimum`), minimum/late (`KFZWMN`/`KFZWMS`/`IgCtl_agLte*`),
     * delta/offset/knock/dwell, cam-phasing maps, and 1D curves.
     */
    fun isIgnitionAdvanceTable(def: TableDefinition): Boolean {
        val x = def.xAxis ?: return false
        val y = def.yAxis ?: return false
        if (x.indexCount <= 1 || y.indexCount <= 1 || def.zAxis.rowCount <= 1 || def.zAxis.columnCount <= 1) return false
        val combined = "${def.tableName} ${def.tableDescription}".trim()
        if (NON_ADVANCE_EXCLUSION_REGEX.containsMatchIn(combined)) return false
        return KFZW_ADVANCE_TOKEN_REGEX.containsMatchIn(combined) ||
            IGN_ADVANCE_TITLE_REGEX.containsMatchIn(combined)
    }

    /**
     * Post-processor for [domain.model.sharedaxis.SharedAxisWritePlanner] that conservatively clamps
     * shared-axis ignition-advance siblings on headless Agent/CLI batch writes (`AgentSharedCalibrators` /
     * `AgentMapWriteService`) so widening a shared load axis never advances boost timing above stock
     * via interior chord bridging or upward extrapolation, while leaving non-advance siblings untouched.
     */
    fun siblingPostProcessor(binWriteGateway: BinWriteGateway): (TableDefinition, Map3d, Map3d) -> Map3d {
        fun axisStep(axis: AxisDefinition): Double? = runCatching {
            val s = abs(binWriteGateway.decodeRaw(axis, 1) - binWriteGateway.decodeRaw(axis, 0))
            if (s.isFinite() && s > 0.0) s else null
        }.getOrNull()

        fun snapAxisToStored(axisDef: AxisDefinition?, values: Array<Double>): Array<Double> {
            if (axisDef == null || axisDef.address == 0 || axisDef.sizeBits <= 0) return values
            return Array(values.size) { i ->
                runCatching { binWriteGateway.storedValue(axisDef, values[i]) }
                    .getOrNull()?.takeIf { it.isFinite() } ?: values[i]
            }
        }

        fun resampleYFlatHold(base: Map3d, newY: Array<Double>): Map3d {
            val oldY = base.yAxis
            val oldZ = base.zAxis
            if (oldY.isEmpty() || oldZ.isEmpty() || newY.isEmpty()) return base
            val cols = base.xAxis.size
            val resampledZ = Array(newY.size) { r ->
                val yq = newY[r]
                when {
                    oldY.size == 1 || yq <= oldY.first() -> oldZ.first().copyOf()
                    yq >= oldY.last() -> oldZ[minOf(oldY.lastIndex, oldZ.lastIndex)].copyOf()
                    else -> {
                        var k = 0
                        while (k < oldY.size - 2 && yq > oldY[k + 1]) k++
                        val y0 = oldY[k]
                        val y1 = oldY[k + 1]
                        val t = if (y1 > y0) ((yq - y0) / (y1 - y0)).coerceIn(0.0, 1.0) else 0.0
                        val r0 = oldZ[minOf(k, oldZ.lastIndex)]
                        val r1 = oldZ[minOf(k + 1, oldZ.lastIndex)]
                        Array(cols) { c -> r0[c] + t * (r1[c] - r0[c]) }
                    }
                }
            }
            return Map3d(base.xAxis.copyOf(), newY.copyOf(), resampledZ)
        }

        return { sibDef, sibBase, resampledSib ->
            if (!isIgnitionAdvanceTable(sibDef) || sibBase.zAxis.isEmpty() || resampledSib.zAxis.isEmpty()) {
                resampledSib
            } else {
                val storedSibX = snapAxisToStored(sibDef.xAxis, resampledSib.xAxis)
                val storedSibY = snapAxisToStored(sibDef.yAxis, resampledSib.yAxis)
                val xIsLoadAxis = sibBase.xAxis.isNotEmpty() && sibBase.xAxis.last() in 50.0..600.0
                val xAxisMoved = xIsLoadAxis &&
                    sibBase.xAxis.size == storedSibX.size &&
                    sibBase.xAxis.indices.any { abs(storedSibX[it] - sibBase.xAxis[it]) > 1e-6 }
                if (!xAxisMoved) {
                    resampledSib
                } else {
                    val yAxisMoved = sibBase.yAxis.size == storedSibY.size &&
                        sibBase.yAxis.indices.any { abs(storedSibY[it] - sibBase.yAxis[it]) > 1e-6 }
                    val alignedBase = if (yAxisMoved) {
                        resampleYFlatHold(sibBase, storedSibY)
                    } else {
                        sibBase
                    }
                    val sibStep = axisStep(sibDef.zAxis) ?: 0.75
                    val sibMinBase = alignedBase.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.minOrNull() ?: -13.5
                    val sibBounds = binWriteGateway.encodableRange(sibDef.zAxis)
                    val floorDeg = minOf(-13.5, sibMinBase).let { f ->
                        sibBounds?.let { f.coerceAtLeast(it.start) } ?: f
                    }
                    val clampedZ = clampNoAdvanceOverBase(
                        xAxisOld = alignedBase.xAxis,
                        kfzwOld = alignedBase.zAxis,
                        xAxisNew = storedSibX,
                        kfzwNew = resampledSib.zAxis,
                        quantizeStepDeg = sibStep,
                        minFloorDeg = floorDeg,
                    )
                    val boundedZ = if (sibBounds == null) clampedZ else {
                        Array(clampedZ.size) { r ->
                            Array(clampedZ[r].size) { c -> clampedZ[r][c].coerceIn(sibBounds.start, sibBounds.endInclusive) }
                        }
                    }
                    Map3d(resampledSib.xAxis, resampledSib.yAxis, boundedZ)
                }
            }
        }
    }
}
