package domain.model.kfmiop

import data.contract.Med17LogFileContract
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.plsol.Plsol
import kotlin.math.ceil

data class Kfmiop(
    val outputKfmiop: Map3d,
    val inputBoost: Map3d,
    val outputBoost: Map3d,
    val maxMapSensorPressure: Double,
    val maxBoostPressure: Double,
    /** New torque % per old one at the same load, before any MDNORM scaling. */
    val torqueScale: Double
) {
    /** Summary of actual WOT operating envelope extracted from MED17 DS1 logs for KFLMIOP sizing. */
    data class LoggedEnvelopeSummary(
        val wotSampleCount: Int,
        val peakLoadPercent: Double,
        val p95LoadPercent: Double,
        val peakBoostMbarAbs: Double,
        val peakRpm: Double,
        val meanFupsrls: Double?,
        val meanPbrintsMbar: Double?,
        val currentLoadCeiling: Double?,
        val currentRpmCeiling: Double?,
        val exceedsCurrentLoadCeiling: Boolean,
        val exceedsCurrentRpmCeiling: Boolean
    )

    companion object {
        /** Ambient pressure used by KfmiopScreen's forward Rlsol.rlsol calls; the
         * reverse conversion below must run under the same conditions. */
        const val AMBIENT_PRESSURE_MBAR = 1030.0

        /**
         * One count of a 16-bit torque cell, in percent (`100 / 65536`).
         * Cells hitting exactly `100.0%` exceed the 16-bit unsigned maximum (`65535 * 100/65536 = 99.99847%`)
         * by one count; a small `1e-6%` margin accommodates truncated XDF slopes such as `0.001525878906*X`.
         */
        const val TORQUE_COUNT_PERCENT: Double = 100.0 / 65536.0
        const val TORQUE_SINGLE_COUNT_TOLERANCE: Double = TORQUE_COUNT_PERCENT + 1e-6

        /** Result of checking a calculated KFMIOP map against the Z-axis encodable maximum. */
        data class EncodableCapResult(
            val writableMap: Map3d,
            val aboveMaxCount: Int,
            val maxExceededValue: Double?,
            val withinSingleCount: Boolean,
        )

        /**
         * Checks whether every cell in [map] above [zMax] stays within one 16-bit count
         * ([TORQUE_SINGLE_COUNT_TOLERANCE]) of [zMax]. If so, returns a copy capped to [zMax]
         * for the BIN write payload (leaving the displayed/proposed map untouched); if any cell
         * exceeds that single-count boundary, returns [map] unclamped so `BinWriter` / UI refuses it.
         */
        fun capSingleCountAtMaximum(map: Map3d, zMax: Double): EncodableCapResult {
            var aboveCount = 0
            var maxAbove: Double? = null
            var withinSingle = true
            for (row in map.zAxis) {
                for (v in row) {
                    if (!v.isFinite()) {
                        withinSingle = false
                    } else if (v > zMax + 1e-9) {
                        aboveCount++
                        if (maxAbove == null || v > maxAbove) maxAbove = v
                        if (v > zMax + TORQUE_SINGLE_COUNT_TOLERANCE) withinSingle = false
                    }
                }
            }
            val writable = if (aboveCount > 0 && withinSingle) {
                Map3d(
                    map.xAxis,
                    map.yAxis,
                    Array(map.zAxis.size) { r ->
                        Array(map.zAxis[r].size) { c -> minOf(map.zAxis[r][c], zMax) }
                    }
                )
            } else map
            return EncodableCapResult(writable, aboveCount, maxAbove, withinSingle)
        }
        private const val TANS = 0.0
        private const val TMOT = 96.0
        private const val KFURL = 0.106

        /**
         * Invert the KFMIOP screen's pressure→load conversion
         * `Rlsol.rlsol(AMBIENT_PRESSURE_MBAR, p, TANS, TMOT, KFURL, p)`, so a
         * pressure entered on the screen round-trips to the same pressure. Both
         * are the Funktionsrahmen relation (without external EGR, so independent
         * of the previous pressure): this is its algebraic inverse, no iteration.
         */
        fun loadToPressure(load: Double): Double =
            Plsol.plsol(AMBIENT_PRESSURE_MBAR, AMBIENT_PRESSURE_MBAR, TANS, TMOT, KFURL, load)

        /**
         * Locate all synchronized 1×1 torque-normalization scalars (`MDNORM`, Level-2 `MoF_trqNorm_C`,
         * and cross-monitoring `MoX_trqNorm_C` — all titled `"Max indexed eng tq for tq normalization"` in
         * MED17 XDFs), ordered with authoritative `MDNORM` first and deduplicated by binary address.
         *
         * Updating all three together keeps Level-1 and Level-2 Bosch torque monitoring consistent (matching
         * real DS1 OTS calibrations) and prevents EPC torque-monitoring faults.
         */
        fun findAllMdnormMaps(mapList: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> =
            mapList.filter { (def, map) ->
                val isScalar = def.zAxis.rowCount <= 1 && def.zAxis.columnCount <= 1 &&
                    map.zAxis.firstOrNull()?.firstOrNull()?.let { it.isFinite() && it > 0.0 } == true
                isScalar && (
                    def.tableDescription.contains("MDNORM", ignoreCase = true) ||
                        def.tableName.equals("MDNORM", ignoreCase = true) ||
                        def.tableName.contains("Max indexed eng tq for tq normalization", ignoreCase = true)
                    )
            }
                .distinctBy { it.first.zAxis.address }
                .sortedBy { (def, _) ->
                    when {
                        def.tableName.equals("MDNORM", ignoreCase = true) -> 0
                        def.tableDescription.contains("MDNORM", ignoreCase = true) -> 1
                        else -> 2
                    }
                }

        /** Locate the primary 1×1 `MDNORM` torque normalization scalar in a parsed MED17 map list. */
        fun findMdnormMap(mapList: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? =
            findAllMdnormMaps(mapList).firstOrNull()

        /**
         * Extract WOT peak load, peak boost (mbar abs), peak RPM, and mean `fupsrls_w` / `pbrints_w`
         * from parsed MED17 DS1 log channels, comparing against [currentKfmiop]'s load & RPM ceilings.
         */
        fun summarizeMed17LogEnvelope(
            logData: Map<Med17LogFileContract.Header, List<Double>>,
            currentKfmiop: Map3d?,
            minThrottlePercent: Double = 80.0
        ): LoggedEnvelopeSummary? {
            val rpmCol = logData[Med17LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
            val loadCol = logData[Med17LogFileContract.Header.ENGINE_LOAD_HEADER].orEmpty()
            val wdkCol = logData[Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
            val boostCol = logData[Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]
                ?: logData[Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER]
            val fupsCol = logData[Med17LogFileContract.Header.FUPSRLS_HEADER]
            val pbrCol = logData[Med17LogFileContract.Header.PBRINTS_HEADER]

            val n = loadCol.size
            if (n == 0) return null

            val loads = mutableListOf<Double>()
            val boosts = mutableListOf<Double>()
            val rpms = mutableListOf<Double>()
            val fupsVals = mutableListOf<Double>()
            val pbrVals = mutableListOf<Double>()

            val hasWot = wdkCol != null && (0 until minOf(n, wdkCol.size)).any { i ->
                wdkCol[i].isFinite() && wdkCol[i] >= minThrottlePercent
            }

            for (i in 0 until n) {
                val load = loadCol[i]
                if (!load.isFinite() || load <= 0.0) continue
                val rpm = rpmCol.getOrNull(i)?.takeIf { it.isFinite() }
                if (rpm != null && rpm < 1500.0) continue
                if (hasWot) {
                    val wdk = wdkCol?.getOrNull(i) ?: continue
                    if (!wdk.isFinite() || wdk < minThrottlePercent) continue
                }
                loads.add(load)
                if (rpm != null) rpms.add(rpm)
                boostCol?.getOrNull(i)?.takeIf { it.isFinite() && it > 200.0 }?.let { boosts.add(it) }
                fupsCol?.getOrNull(i)?.takeIf { it.isFinite() && it in 0.05..0.25 }?.let { fupsVals.add(it) }
                pbrCol?.getOrNull(i)?.takeIf { it.isFinite() && it in 0.0..500.0 }?.let { pbrVals.add(it) }
            }
            if (loads.isEmpty()) return null
            loads.sort()
            val p95Idx = ((loads.size - 1) * 0.95).toInt().coerceIn(0, loads.lastIndex)
            val peakLoad = loads.last()
            val p95Load = loads[p95Idx]
            val peakBoost = boosts.maxOrNull() ?: loadToPressure(peakLoad)
            val peakRpm = rpms.maxOrNull() ?: 0.0
            val curLoadMax = currentKfmiop?.xAxis?.maxOrNull()?.takeIf { it.isFinite() && it > 0.0 }
            val curRpmMax = currentKfmiop?.yAxis?.maxOrNull()?.takeIf { it.isFinite() && it > 0.0 }

            return LoggedEnvelopeSummary(
                wotSampleCount = loads.size,
                peakLoadPercent = peakLoad,
                p95LoadPercent = p95Load,
                peakBoostMbarAbs = peakBoost,
                peakRpm = peakRpm,
                meanFupsrls = fupsVals.takeIf { it.isNotEmpty() }?.average(),
                meanPbrintsMbar = pbrVals.takeIf { it.isNotEmpty() }?.average(),
                currentLoadCeiling = curLoadMax,
                currentRpmCeiling = curRpmMax,
                exceedsCurrentLoadCeiling = curLoadMax != null && peakLoad > curLoadMax + 2.0,
                exceedsCurrentRpmCeiling = curRpmMax != null && peakRpm > curRpmMax + 50.0
            )
        }

        /** Compute a recommended `MDNORM` (Nm, rounded up to [stepNm]) so [rawPeakTorquePct] fits within [targetPeakPct]. */
        fun recommendMdnorm(
            currentMdnormNm: Double,
            rawPeakTorquePct: Double,
            targetPeakPct: Double = 95.0,
            stepNm: Double = 10.0,
            maxEncodableNm: Double = 2550.0
        ): Double {
            if (!currentMdnormNm.isFinite() || currentMdnormNm <= 0.0 || !rawPeakTorquePct.isFinite()) return currentMdnormNm
            val needed = currentMdnormNm * (rawPeakTorquePct / targetPeakPct)
            val rounded = ceil(needed / stepNm) * stepNm
            return rounded.coerceIn(currentMdnormNm, maxEncodableNm)
        }

        /** The load at which [kfmiop], on (load, rpm), reaches 100 % torque; NaN where it holds no torque. */
        fun fullTorqueLoad(kfmiop: Map3d): Double {
            val maxTorque = kfmiop.zAxis.maxOfOrNull { row -> row.filter { it.isFinite() }.maxOrNull() ?: 0.0 } ?: 0.0
            return if (maxTorque > 0.0 && kfmiop.xAxis.isNotEmpty()) (kfmiop.xAxis.last() / maxTorque) * 100 else Double.NaN
        }

        /** The engineering values the BIN's encoding will hold for this candidate. */
        fun asStored(
            map: Map3d,
            definition: TableDefinition,
            storedValue: (AxisDefinition, Double) -> Double,
            storeAxes: Boolean = true,
        ): Map3d {
            fun Array<Double>.stored(axis: AxisDefinition?) = if (axis == null) copyOf() else Array(size) { storedValue(axis, this[it]) }
            return Map3d(
                if (storeAxes) map.xAxis.stored(definition.xAxis) else map.xAxis,
                if (storeAxes) map.yAxis.stored(definition.yAxis) else map.yAxis,
                Array(map.zAxis.size) { map.zAxis[it].stored(definition.zAxis) },
            )
        }

        fun calculateKfmiop(
            baseKfmiop: Map3d,
            maxMapSensorLoad: Double,
            maxBoostPressureLoad: Double,
            mdnormScale: Double = 1.0,
            loadToPressureFn: (Double) -> Double = ::loadToPressure
        ): Kfmiop? {
            val xAxis = baseKfmiop.xAxis
            val yAxis = baseKfmiop.yAxis
            val zAxis = baseKfmiop.zAxis

            if (xAxis.isEmpty() || yAxis.isEmpty() || zAxis.isEmpty() || zAxis[0].isEmpty()) {
                return null
            }
            if (!maxMapSensorLoad.isFinite() || maxMapSensorLoad <= 0.0) {
                return null
            }
            if (!mdnormScale.isFinite() || mdnormScale <= 0.0) {
                return null
            }

            val rows = minOf(yAxis.size, zAxis.size)
            val cols = minOf(xAxis.size, zAxis.minOf { it.size })
            if (rows == 0 || cols == 0) return null

            val topLoad = xAxis[xAxis.size - 1]
            val currentMaxLoad = fullTorqueLoad(baseKfmiop)
            // The sensor limit is the load of 100 % torque; the pressure limit is where the load axis
            // ends, as a rescale writes them. An axis that ends at no load (blank flash) has none.
            val maxBoost = if (topLoad > 0.0) loadToPressureFn(topLoad) else Double.NaN

            val rescaledXAxis = if (xAxis.size >= 2 && xAxis.all { it.isFinite() } &&
                xAxis.last() > xAxis.first() && maxBoostPressureLoad.isFinite() && maxBoostPressureLoad > xAxis.first()
            ) {
                if (maxBoostPressureLoad == topLoad) xAxis.copyOf() else RescaleAxis.rescaleAxis(xAxis, maxBoostPressureLoad)
            } else {
                Array(xAxis.size) { Double.NaN }
            }

            val kfmiop = Array(rows) { Array(cols) { 0.0 } }
            val inputBoost = Array(rows) { Array(cols) { 0.0 } }
            val outputBoost = Array(rows) { Array(cols) { 0.0 } }
            val atFileTargets = maxMapSensorLoad == currentMaxLoad && mdnormScale == 1.0 && rescaledXAxis.contentEquals(xAxis)

            for (i in 0 until rows) {
                for (j in 0 until cols) {
                    val axisRatio = if (xAxis[j] == 0.0) 1.0 else rescaledXAxis[j] / xAxis[j]
                    val rawTorque = if (atFileTargets) zAxis[i][j] else (currentMaxLoad / maxMapSensorLoad * zAxis[i][j]) * axisRatio
                    kfmiop[i][j] = rawTorque * mdnormScale
                    inputBoost[i][j] = (loadToPressureFn(zAxis[i][j] / 100 * currentMaxLoad) - 1013) * 0.0145038
                    outputBoost[i][j] = (loadToPressureFn(rawTorque / 100 * maxMapSensorLoad) - 1013) * 0.0145038
                }
            }

            val outputKfmiopMap = Map3d(rescaledXAxis, yAxis, kfmiop)
            val inputBoostMap = Map3d(xAxis, yAxis, inputBoost)
            val outputBoostMap = Map3d(rescaledXAxis, yAxis, outputBoost)
            val maxMap = if (currentMaxLoad.isFinite() && currentMaxLoad > 0.0) loadToPressureFn(currentMaxLoad) else Double.NaN

            return Kfmiop(outputKfmiopMap, inputBoostMap, outputBoostMap, maxMap, maxBoost, currentMaxLoad / maxMapSensorLoad)
        }
    }
}
