package domain.model.ldrpid

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Me7ProtectionMaps
import domain.model.optimizer.OptimizerMapSuggesters
import domain.model.simulator.plant.EcuCalibrationSnapshot
import java.util.Locale
import kotlin.math.abs

/**
 * Row-aligned optional channels read alongside a boost log for integrator-limit subtraction and limit detection.
 * Every list is either empty or aligned 1:1 with the parsed log rows, with [Double.NaN] wherever a column or cell
 * is missing. Sparse ECU limit channels (`ldimxr_w`, `ldimxrk_w`, `ldimx_w`) are never carried forward across rows.
 */
data class IlimitChannels(
    val coolantC: List<Double> = emptyList(),
    val batteryVoltage: List<Double> = emptyList(),
    val iLimitRef: List<Double> = emptyList(),
    val iLimitCorr: List<Double> = emptyList(),
    val iLimit: List<Double> = emptyList(),
    val baseBoostPressure: List<Double> = emptyList(),
) {
    fun isEmpty(): Boolean =
        coolantC.isEmpty() && batteryVoltage.isEmpty() &&
            iLimitRef.isEmpty() && iLimitCorr.isEmpty() && iLimit.isEmpty() &&
            baseBoostPressure.isEmpty()

    operator fun plus(other: IlimitChannels): IlimitChannels = IlimitChannels(
        coolantC = coolantC + other.coolantC,
        batteryVoltage = batteryVoltage + other.batteryVoltage,
        iLimitRef = iLimitRef + other.iLimitRef,
        iLimitCorr = iLimitCorr + other.iLimitCorr,
        iLimit = iLimit + other.iLimit,
        baseBoostPressure = baseBoostPressure + other.baseBoostPressure,
    )

    companion object {
        val EMPTY = IlimitChannels()
    }
}

/**
 * Integrator-limit correction maps resolved from the open definition.
 *
 * Per the Bosch ME7 (LDRPID, me7-raw.txt ~:143589-143659) and MED17.1.62 (p. 692 fig. 558, text ~:108479-108559)
 * integrator-limit chain, every correction term is added to `KFLDIMX` in the controller domain before `KFLDRL`:
 * - `ldimxr_w = KFLDIMX + KFLDIOPU + LDIATA + KFLDIWL + KFLDIBS`
 * - `ldimxrk_w = ldimxr_w + ldimxak_w + irbgof_w`
 * - `ldimx_w = clamp(ldimxrk_w + LDDIMXN, 0, TVLDMX)`
 *
 * All 2-D maps are normalized here so X is the physical condition (pressure / air mass / voltage) and Y is RPM
 * (or start temperature for `KFLDIWL`).
 */
data class IlimitMaps(
    /** Ambient-pressure I-limit offset (%): X = ambient pressure (hPa), Y = RPM. */
    val kfldiopu: Map3d? = null,
    /** Intake-air-temperature I-limit offset (%): 1-D over `tans` (°C). */
    val ldiata: Map3d? = null,
    /** Warm-up I-limit offset (%) on MED17: X = intake air mass (kg), Y = start temperature (°C). */
    val kfldiwl: Map3d? = null,
    /** Battery-voltage I-limit offset (%) on MED17: X = battery voltage (mV or V), Y = RPM. */
    val kfldibs: Map3d? = null,
    /** Integrator-limit codeword scalar (`CWLDIMX`), when present in the definition. */
    val cwldimx: Double? = null,
    /** Short notice for each expected term map missing from the definition (`"<name> not found"`). */
    val missingMaps: List<String> = emptyList(),
) {
    /**
     * Warm-cell value of `KFLDIWL`: the corner at highest air mass and highest start temperature.
     * On MED17 definitions where `KFLDIOPU` and `KFLDIWL` offset each other in warm running, this is paired with
     * `KFLDIOPU` and applied only when logged coolant is warm.
     */
    val kfldiwlWarmValue: Double = kfldiwl?.let { warmCell(it) } ?: 0.0

    /** Highest start-temperature breakpoint on `KFLDIWL`'s Y axis (°C). */
    val kfldiwlWarmThresholdC: Double = kfldiwl?.yAxis?.maxOrNull() ?: WARM_COOLANT_MIN_C

    /**
     * Whether `KFLDIOPU` alone (without `KFLDIWL`) may be subtracted.
     * Allowed when `KFLDIOPU` is near zero at its highest pressure breakpoint (ME7 style); disallowed when
     * `KFLDIOPU` carries a large sea-level offset that only cancels against `KFLDIWL` (MED17 style).
     */
    val kfldiopuStandaloneAllowed: Boolean = kfldiopu != null && kfldiwl == null && isSeaLevelNearZero(kfldiopu)

    /** True when `KFLDIOPU` is present without `KFLDIWL` and cannot safely be subtracted alone. */
    val kfldiopuSkippedWithoutKfldiwl: Boolean = kfldiopu != null && kfldiwl == null && !kfldiopuStandaloneAllowed

    /** True when `KFLDIOPU`'s X axis is stored in half-scale pressure units (< 650 hPa max). */
    val kfldiopuHalfScale: Boolean = (kfldiopu?.xAxis?.maxOrNull() ?: 1000.0) < 650.0

    /** True when `KFLDIBS`'s X axis is in millivolts (> 100 max) rather than volts. */
    val kfldibsInMillivolts: Boolean = (kfldibs?.xAxis?.maxOrNull() ?: 0.0) > 100.0

    /** True when `CWLDIMX > 0` (MED17 FR fig. 558, p. 692: `plsolr_w = target - plgru_w`). */
    val cwldimxAboveZero: Boolean = cwldimx != null && cwldimx.isFinite() && cwldimx > 0.0

    /** Non-null warning when `CWLDIMX > 0` and the logs do not provide base boost. */
    val cwldimxWarning: String? = cwldimx?.takeIf { it.isFinite() && it > 0.0 }?.let {
        "CWLDIMX is ${it.toInt()}: the KFLDIMX pressure columns count from base boost, which these logs do not have"
    }

    /** Short warnings for the Boost Control page (missing maps, unpaired `KFLDIOPU`, and `CWLDIMX > 0` without base boost). */
    fun warnings(hasBaseBoost: Boolean = false): List<String> = buildList {
        addAll(missingMaps)
        if (kfldiopuSkippedWithoutKfldiwl) {
            add("KFLDIWL not found (KFLDIOPU left uncorrected)")
        }
        if (!hasBaseBoost) {
            cwldimxWarning?.let(::add)
        }
    }

    /** Default warnings when log base-boost availability is unknown. */
    val warnings: List<String> = warnings(hasBaseBoost = false)

    fun isWarmCoolant(coolantC: Double): Boolean =
        coolantC.isFinite() && (coolantC >= WARM_COOLANT_MIN_C || coolantC >= kfldiwlWarmThresholdC)

    fun lookupKfldiopu(baroPhysicalHpa: Double, rpm: Double): Double {
        val map = kfldiopu ?: return 0.0
        val pressure = if (kfldiopuHalfScale) baroPhysicalHpa * 0.5 else baroPhysicalHpa
        return map.lookup(pressure, rpm)
    }

    fun lookupLdiata(tansC: Double): Double {
        val map = ldiata ?: return 0.0
        return lookup1d(map, tansC)
    }

    fun lookupKfldibs(batteryVoltage: Double, rpm: Double): Double {
        val map = kfldibs ?: return 0.0
        val scaled = when {
            kfldibsInMillivolts && batteryVoltage < 100.0 -> batteryVoltage * 1000.0
            !kfldibsInMillivolts && batteryVoltage > 100.0 -> batteryVoltage / 1000.0
            else -> batteryVoltage
        }
        return map.lookup(scaled, rpm)
    }

    companion object {
        const val WARM_COOLANT_MIN_C = 70.0
        private const val SEA_LEVEL_ZERO_TOLERANCE = 0.5

        val EMPTY = IlimitMaps()

        fun resolve(
            tables: List<Pair<TableDefinition, Map3d>>,
        ): IlimitMaps {
            fun matches(def: TableDefinition, symbol: String): Boolean {
                val name = def.tableName.trim().uppercase(Locale.ROOT)
                val description = def.tableDescription.trim()
                return name == symbol || name.startsWith("${symbol}_") || name.startsWith("$symbol ") ||
                    name.startsWith("[$symbol]") ||
                    description.takeWhile { !it.isWhitespace() }.equals(symbol, ignoreCase = true)
            }

            fun find2d(symbol: String): Pair<TableDefinition, Map3d>? = tables.firstOrNull { (def, map) ->
                matches(def, symbol) &&
                    !Me7ProtectionMaps.isAxisOrPointerTable(def) &&
                    map.xAxis.size > 1 && map.yAxis.size > 1 &&
                    map.zAxis.size == map.yAxis.size && map.zAxis.all { it.size == map.xAxis.size }
            }

            fun find1d(symbol: String): Pair<TableDefinition, Map3d>? = tables.firstOrNull { (def, map) ->
                matches(def, symbol) &&
                    !Me7ProtectionMaps.isAxisOrPointerTable(def) &&
                    ((map.xAxis.size >= 2 && map.zAxis.isNotEmpty() && map.zAxis[0].size == map.xAxis.size) ||
                        (map.yAxis.size >= 2 && map.zAxis.size == map.yAxis.size && map.zAxis.all { it.isNotEmpty() }))
            }

            fun findScalar(symbol: String): Double? = tables.firstOrNull { (def, map) ->
                matches(def, symbol) && map.zAxis.singleOrNull()?.singleOrNull() != null
            }?.second?.zAxis?.singleOrNull()?.singleOrNull()?.takeIf { it.isFinite() }

            val kfldiopu = find2d("KFLDIOPU")?.let { (def, map) -> orientRpmOnY(def, map) }
            val ldiata = find1d("LDIATA")?.second
            val kfldiwl = find2d("KFLDIWL")?.second
            val kfldibs = find2d("KFLDIBS")?.let { (def, map) -> orientRpmOnY(def, map) }
            val cwldimx = findScalar("CWLDIMX")

            val missing = buildList {
                if (kfldiopu == null) add("KFLDIOPU not found")
                if (ldiata == null) add("LDIATA not found")
                if (kfldiwl != null && kfldibs == null) add("KFLDIBS not found")
            }

            return IlimitMaps(
                kfldiopu = kfldiopu,
                ldiata = ldiata,
                kfldiwl = kfldiwl,
                kfldibs = kfldibs,
                cwldimx = cwldimx,
                missingMaps = missing,
            )
        }

        private fun orientRpmOnY(def: TableDefinition, map: Map3d): Map3d {
            val xIsRpm = isRpmAxis(def.xAxis, map.xAxis)
            val yIsRpm = isRpmAxis(def.yAxis, map.yAxis)
            return if (xIsRpm && !yIsRpm) Map3d.transpose(map) else map
        }

        private fun isRpmAxis(axisDef: AxisDefinition?, axisValues: Array<Double>): Boolean {
            val unit = axisDef?.unit?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (unit == "rpm" || unit == "1/min" || unit == "upm" || unit == "u/min") return true
            if (unit.contains("hpa") || unit.contains("mbar") || unit.contains("mv") || unit == "v") return false
            val max = axisValues.maxOrNull() ?: return false
            return max in 2500.0..10000.0 && (axisValues.minOrNull() ?: 0.0) >= 400.0
        }

        private fun warmCell(kfldiwl: Map3d): Double {
            if (kfldiwl.xAxis.isEmpty() || kfldiwl.yAxis.isEmpty() || kfldiwl.zAxis.isEmpty()) return 0.0
            val xMaxIdx = kfldiwl.xAxis.indices.maxByOrNull { kfldiwl.xAxis[it] } ?: return 0.0
            val yMaxIdx = kfldiwl.yAxis.indices.maxByOrNull { kfldiwl.yAxis[it] } ?: return 0.0
            return kfldiwl.zAxis.getOrNull(yMaxIdx)?.getOrNull(xMaxIdx)?.takeIf { it.isFinite() } ?: 0.0
        }

        private fun isSeaLevelNearZero(kfldiopu: Map3d): Boolean {
            if (kfldiopu.xAxis.isEmpty() || kfldiopu.zAxis.isEmpty()) return false
            val maxPressureIdx = kfldiopu.xAxis.indices.maxByOrNull { kfldiopu.xAxis[it] } ?: return false
            val valuesAtMaxPressure = kfldiopu.zAxis.mapNotNull { row ->
                row.getOrNull(maxPressureIdx)?.takeIf { it.isFinite() }
            }
            return valuesAtMaxPressure.isNotEmpty() && valuesAtMaxPressure.all { abs(it) <= SEA_LEVEL_ZERO_TOLERANCE }
        }

        internal fun lookup1d(map: Map3d, x: Double): Double {
            val (axis, values) = when {
                map.xAxis.size >= 2 && map.zAxis.isNotEmpty() && map.zAxis[0].size == map.xAxis.size ->
                    map.xAxis to map.zAxis[0]
                map.yAxis.size >= 2 && map.zAxis.size == map.yAxis.size && map.zAxis.all { it.isNotEmpty() } ->
                    map.yAxis to Array(map.yAxis.size) { row -> map.zAxis[row][0] }
                else -> return map.zAxis.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() } ?: 0.0
            }
            val min = minOf(axis.first(), axis.last())
            val max = maxOf(axis.first(), axis.last())
            val clamped = x.coerceIn(min, max)
            var lower = (axis.size - 2).coerceAtLeast(0)
            for (i in 0 until axis.size - 1) {
                val lo = minOf(axis[i], axis[i + 1])
                val hi = maxOf(axis[i], axis[i + 1])
                if (clamped in lo..hi) {
                    lower = i
                    break
                }
            }
            val upper = (lower + 1).coerceAtMost(axis.lastIndex)
            val span = axis[upper] - axis[lower]
            val frac = if (lower == upper || span == 0.0) 0.0 else (clamped - axis[lower]) / span
            return values[lower] + (values[upper] - values[lower]) * frac
        }
    }
}

/**
 * Integrator-limit term subtraction and limit reconstruction in the pre-`KFLDRL` controller domain.
 */
object IlimitTerms {

    data class RowInput(
        val rpm: Double,
        /** Relative boost request in the same pressure scale as [runFileKfldimx] (or physical hPa when scale = 1). */
        val relReqInMapUnits: Double,
        /** Physical ambient pressure in hPa. */
        val baroPhysicalHpa: Double,
        /** Intake air temperature `tans` (°C), or NaN when absent. */
        val tansC: Double = Double.NaN,
        /** Coolant temperature `tmot` (°C), or NaN when absent. */
        val coolantC: Double = Double.NaN,
        /** Battery voltage `ubsq`/`wub` (V or mV), or NaN when absent. */
        val batteryVoltage: Double = Double.NaN,
        /** Logged `ldimxr_w` on this exact row (never carried forward), or NaN. */
        val loggedIlimitRef: Double = Double.NaN,
        /** Logged `ldimxrk_w` on this exact row (never carried forward), or NaN. */
        val loggedIlimitCorr: Double = Double.NaN,
        /** Logged `ldimx_w` on this exact row (never carried forward), or NaN. */
        val loggedIlimit: Double = Double.NaN,
    )

    data class RowTerms(
        /** Sum of static terms (`KFLDIOPU + LDIATA + KFLDIWL + KFLDIBS`) in controller duty %. */
        val staticTerms: Double,
        /** Learned adaptation (`ldimxrk_w - ldimxr_w`), 0 when either channel is absent on this row. */
        val adaptation: Double,
        /** Total controller-domain offset added by the ECU on top of `KFLDIMX`. */
        val total: Double = staticTerms + adaptation,
        val usedLoggedRef: Boolean = false,
        val usedLoggedAdaptation: Boolean = false,
        /** True when `KFLDIOPU + KFLDIWL` could not be subtracted because coolant temp was absent or cold. */
        val missingWarmCoolant: Boolean = false,
        /** True when `KFLDIBS` could not be subtracted because battery voltage was absent. */
        val missingBatteryVoltage: Boolean = false,
    )

    /**
     * Base boost pressure (`plgru_w`, absolute, in the same pressure scale as [requestedPressure] and
     * [relativeRequestedPressure]) for a logged row when `CWLDIMX > 0` (MED17 FR fig. 558, p. 692):
     * returns logged `plgru_w` if finite, else `request - plsolr_w` when both are finite, else `Double.NaN`.
     */
    fun rowBaseBoost(
        loggedBaseBoost: Double,
        requestedPressure: Double,
        relativeRequestedPressure: Double,
    ): Double = when {
        loggedBaseBoost.isFinite() -> loggedBaseBoost
        requestedPressure.isFinite() && relativeRequestedPressure.isFinite() ->
            requestedPressure - relativeRequestedPressure
        else -> Double.NaN
    }

    /**
     * Pressure coordinate fed into `KFLDIMX` (`plsolr_w`) on a logged row (MED17 FR fig. 558, p. 692):
     * - Logged `plsolr_w` when finite.
     * - Otherwise when `cwldimxAboveZero`: `request - plgru_w` if `plgru_w` is finite, else `Double.NaN` (unknown;
     *   callers must not fall back to `request - ambient` for `ldimxr_w - KFLDIMX`).
     * - Otherwise (`CWLDIMX == 0` or missing): `request - ambient` when both are finite, else `Double.NaN`.
     */
    fun kfldimxInputRequest(
        cwldimxAboveZero: Boolean,
        loggedRelativeRequest: Double,
        requestedPressure: Double,
        ambientPressure: Double,
        loggedBaseBoost: Double = Double.NaN,
    ): Double = when {
        loggedRelativeRequest.isFinite() -> loggedRelativeRequest
        cwldimxAboveZero -> if (requestedPressure.isFinite() && loggedBaseBoost.isFinite()) {
            requestedPressure - loggedBaseBoost
        } else {
            Double.NaN
        }
        else -> if (requestedPressure.isFinite() && ambientPressure.isFinite()) {
            requestedPressure - ambientPressure
        } else {
            Double.NaN
        }
    }

    /**
     * Take logged actuator duty (`ldtvm` / `ldtvm_w` / `tvldste_w`) back through [kfldrl] at [rpm] into the
     * pre-`KFLDRL` controller domain where `KFLDIMX` and every I-limit term are summed.
     */
    fun controllerDuty(loggedDuty: Double, rpm: Double, kfldrl: Map3d): Double {
        if (!loggedDuty.isFinite() || !rpm.isFinite()) return loggedDuty
        val oriented = if (EcuCalibrationSnapshot.isRpmOnXAxis(kfldrl)) Map3d.transpose(kfldrl) else kfldrl
        return OptimizerMapSuggesters.invertKfldrlDuty(oriented, rpm, loggedDuty)
    }

    /**
     * Compute the ECU's controller-domain I-limit correction terms on [row].
     *
     * When [row.loggedIlimitRef] is finite and [runFileKfldimx] (the `KFLDIMX` of the revision that ran this log,
     * RPM on Y) is provided, `staticTerms = ldimxr_w - runFileKfldimx(relReq, rpm)`. Otherwise, terms are looked up
     * in [maps] at the row's logged conditions. `adaptation = ldimxrk_w - ldimxr_w` whenever both are finite on this
     * exact row (never carried forward).
     */
    fun rowTerms(
        row: RowInput,
        maps: IlimitMaps,
        runFileKfldimx: Map3d? = null,
    ): RowTerms {
        val hasLoggedAdaptation = row.loggedIlimitRef.isFinite() && row.loggedIlimitCorr.isFinite()
        val adaptation = if (hasLoggedAdaptation) row.loggedIlimitCorr - row.loggedIlimitRef else 0.0

        val canUseLoggedRef = row.loggedIlimitRef.isFinite() &&
            runFileKfldimx != null &&
            row.rpm.isFinite() &&
            row.relReqInMapUnits.isFinite() &&
            runFileKfldimx.xAxis.isNotEmpty() && runFileKfldimx.yAxis.isNotEmpty()

        if (canUseLoggedRef) {
            val orientedImx = if (EcuCalibrationSnapshot.isRpmOnXAxis(runFileKfldimx!!)) {
                Map3d.transpose(runFileKfldimx)
            } else {
                runFileKfldimx
            }
            val mapValue = orientedImx.lookup(row.relReqInMapUnits, row.rpm)
            val staticTerms = row.loggedIlimitRef - mapValue
            return RowTerms(
                staticTerms = staticTerms,
                adaptation = adaptation,
                usedLoggedRef = true,
                usedLoggedAdaptation = hasLoggedAdaptation,
            )
        }

        val ldiat = if (maps.ldiata != null && row.tansC.isFinite()) {
            maps.lookupLdiata(row.tansC)
        } else 0.0

        var missingWarmCoolant = false
        val iopuPlusIwl = when {
            maps.kfldiopu != null && maps.kfldiwl != null -> {
                if (maps.isWarmCoolant(row.coolantC) && row.baroPhysicalHpa.isFinite() && row.rpm.isFinite()) {
                    maps.lookupKfldiopu(row.baroPhysicalHpa, row.rpm) + maps.kfldiwlWarmValue
                } else {
                    missingWarmCoolant = true
                    0.0
                }
            }
            maps.kfldiopuStandaloneAllowed && row.baroPhysicalHpa.isFinite() && row.rpm.isFinite() ->
                maps.lookupKfldiopu(row.baroPhysicalHpa, row.rpm)
            else -> 0.0
        }

        var missingBatteryVoltage = false
        val ibs = if (maps.kfldibs != null) {
            if (row.batteryVoltage.isFinite() && row.batteryVoltage > 0.0 && row.rpm.isFinite()) {
                maps.lookupKfldibs(row.batteryVoltage, row.rpm)
            } else {
                missingBatteryVoltage = true
                0.0
            }
        } else 0.0

        return RowTerms(
            staticTerms = ldiat + iopuPlusIwl + ibs,
            adaptation = adaptation,
            usedLoggedRef = false,
            usedLoggedAdaptation = hasLoggedAdaptation,
            missingWarmCoolant = missingWarmCoolant,
            missingBatteryVoltage = missingBatteryVoltage,
        )
    }

    /**
     * Controller-domain duty attributed to `KFLDIMX` alone after removing the ECU's additive I-limit terms.
     */
    fun mapDuty(controllerDomainDuty: Double, terms: RowTerms): Double =
        (controllerDomainDuty - terms.total).coerceIn(0.0, 100.0)

    /**
     * Effective controller-domain integrator limit on [row] (used by PID gains to detect rows sitting on the I-limit).
     * Prefers logged `ldimx_w` when finite on this row; otherwise `fileKfldimx(relReq, rpm) + rowTerms.total`.
     */
    fun effectiveLimit(
        row: RowInput,
        fileKfldimx: Map3d,
        maps: IlimitMaps,
        runFileKfldimx: Map3d? = null,
        fallbackRelReq: Double = Double.NaN,
    ): Double {
        if (row.loggedIlimit.isFinite()) return row.loggedIlimit
        val lookupRelReq = row.relReqInMapUnits.takeIf { it.isFinite() } ?: fallbackRelReq
        if (!lookupRelReq.isFinite()) return Double.NaN
        val orientedImx = if (EcuCalibrationSnapshot.isRpmOnXAxis(fileKfldimx)) {
            Map3d.transpose(fileKfldimx)
        } else {
            fileKfldimx
        }
        val base = orientedImx.lookup(lookupRelReq, row.rpm)
        val terms = rowTerms(row, maps, runFileKfldimx)
        return (base + terms.total).coerceIn(0.0, 100.0)
    }
}
