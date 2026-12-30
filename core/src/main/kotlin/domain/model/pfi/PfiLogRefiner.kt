package domain.model.pfi

import data.contract.Med17LogFileContract.Header
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.krkte.KrkteCalculator
import domain.model.med17.rows.BlendCurve
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.FuelWeights
import domain.model.med17.rows.Med17LogRow
import domain.model.med17.rows.Med17RowWeights
import domain.model.med17.switches.Med17FuelBank
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Log-driven PFI share refinement, ethanol/map-switch extraction, 2D RPM × Load
 * binning, and reverse auto-tune helpers delegated from [PfiShareCalculator].
 */
internal object PfiLogRefiner {

    private const val RPM_BUCKET_SIZE = 500

    /**
     * Extract actual PFI share from MED17 log data and return a smoothed RPM→PFI curve.
     *
     * Reads [Header.RPM_COLUMN_HEADER] and [Header.PFI_SPLIT_FACTOR_HEADER] from the
     * log map. Overrun fuel-cut frames (`B_sa > 0.5` or both `ti_l`/`te_l <= 0.05 ms`)
     * are excluded. When [Header.THROTTLE_PLATE_ANGLE_HEADER] (`wdkba`) is present and
     * the log contains WOT rows (`wdkba >= minThrottlePercent`), only WOT rows are averaged
     * so cruise/lift-off rows do not pull high-RPM PFI share down into artificial dips;
     * cruise-only logs with zero WOT rows gracefully fall back to all non-fuel-cut rows.
     */
    fun refineFromLog(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0
    ): PfiShareResult {
        val rpmColumn = logData[Header.RPM_COLUMN_HEADER]
        val pfiColumn = logData[Header.PFI_SPLIT_FACTOR_HEADER]

        if (rpmColumn.isNullOrEmpty() || pfiColumn.isNullOrEmpty()) {
            return PfiShareCalculator.calculateRpmDependentShare()
        }

        val rowCount = minOf(rpmColumn.size, pfiColumn.size)
        val throttleColumn = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]
        val hasWotRows = throttleColumn != null && (0 until minOf(rowCount, throttleColumn.size)).any { i ->
            val rpm = rpmColumn[i]
            val pfi = pfiColumn[i]
            val wdk = throttleColumn[i]
            rpm.isFinite() && rpm > 0.0 && pfi.isFinite() && pfi in 0.0..1.0 &&
                wdk.isFinite() && wdk >= minThrottlePercent && !isFuelCutRow(logData, i)
        }

        // Bucket into 500 RPM bins
        data class Bucket(var sum: Double = 0.0, var count: Int = 0)

        val buckets = mutableMapOf<Int, Bucket>()
        for (i in 0 until rowCount) {
            val rpm = rpmColumn[i]
            val pfi = pfiColumn[i]
            if (!rpm.isFinite() || rpm <= 0.0 || !pfi.isFinite() || pfi !in 0.0..1.0) continue
            if (isFuelCutRow(logData, i)) continue
            if (hasWotRows) {
                val wdk = throttleColumn?.getOrNull(i)
                if (wdk == null || !wdk.isFinite() || wdk < minThrottlePercent) continue
            }
            val key = (rpm / RPM_BUCKET_SIZE).toInt() * RPM_BUCKET_SIZE
            val b = buckets.getOrPut(key) { Bucket() }
            b.sum += pfi
            b.count++
        }

        if (buckets.isEmpty()) {
            return PfiShareCalculator.calculateRpmDependentShare()
        }

        val sortedKeys = buckets.keys.sorted()
        val logRpm = DoubleArray(sortedKeys.size) { sortedKeys[it].toDouble() }
        val logPfi = DoubleArray(sortedKeys.size) { i ->
            val b = buckets[sortedKeys[i]]!!
            (b.sum / b.count * 100.0).coerceIn(0.0, 100.0)   // factor → %
        }

        val defaultResult = PfiShareCalculator.calculateRpmDependentShare()

        return PfiShareResult(
            rpmAxis = defaultResult.rpmAxis,
            pfiSharePercent = defaultResult.pfiSharePercent,
            loggedRpmAxis = logRpm,
            loggedPfiPercent = logPfi
        )
    }

    /** True when the log frame is in overrun fuel cut (`B_sa == 1`) or zero fuel delivery (`ti_l` and `te_l` both <= 0.05 ms). */
    fun isFuelCutRow(logData: Map<Header, List<Double>>, index: Int): Boolean {
        val bSa = logData[Header.FUEL_CUT_HEADER]?.getOrNull(index)
        if (bSa != null && bSa.isFinite() && bSa > 0.5) return true
        val diTime = logData[Header.FUEL_INJECTOR_ON_TIME_HEADER]?.getOrNull(index)
        val pfiTime = logData[Header.PFI_INJECTION_TIME_HEADER]?.getOrNull(index)
        if (diTime != null && pfiTime != null && diTime.isFinite() && pfiTime.isFinite() &&
            diTime <= 0.05 && pfiTime <= 0.05
        ) {
            return true
        }
        return false
    }

    /** Choose standard (20–200%) or extended high-boost (20–360%) load bins based on logged peak load. */
    fun selectLoadBinsForLog(
        logData: Map<Header, List<Double>>,
        rowSwitches: Set<Int>? = null,
    ): DoubleArray {
        val loadCol = logData[Header.ENGINE_LOAD_HEADER] ?: return PfiShareCalculator.DEFAULT_2D_LOAD_BINS
        val logRows = if (rowSwitches != null) Med17LogRow.rows(logData) else null
        var maxLoad = 0.0
        for (i in loadCol.indices) {
            if (rowSwitches != null) {
                val sw = logRows?.getOrNull(i)?.let(Med17RowWeights::mapSwitch)
                if (sw != null && sw !in rowSwitches) continue
            }
            val v = loadCol[i]
            if (v.isFinite() && v > maxLoad) maxLoad = v
        }
        return if (maxLoad > 210.0) PfiShareCalculator.EXTENDED_2D_LOAD_BINS else PfiShareCalculator.DEFAULT_2D_LOAD_BINS
    }

    /**
     * Resolve E0 Gasoline & E100 Ethanol `KRKATE` (DI) and `KRKATEPFI` (PFI) from the loaded
     * MED17 BIN and blend them according to the DS1 log's active `mapswitch` and `ethanolpercent`.
     *
     * [namedPortKrkate] and [namedDirectKrkate] are the values of the maps the Injectors page writes. They stand
     * for a constant the file holds once, for every switch; a title is searched for only without them.
     */
    fun resolveBinKrkateContext(
        maps: List<Pair<TableDefinition, Map3d>>,
        logData: Map<Header, List<Double>>? = null,
        minThrottlePercent: Double = 80.0,
        selectedSwitch: Int? = null,
        rowSwitches: Set<Int>? = null,
        namedPortKrkate: Double? = null,
        namedDirectKrkate: Double? = null,
    ): BinKrkateContext? {
        if (maps.isEmpty()) return null

        val mapSw = logData?.let { extractLoggedMapSwitch(it, minThrottlePercent) }
        val ethPct = logData?.let {
            if (rowSwitches != null) {
                extractLoggedEthanolPercent(it, minThrottlePercent, rowSwitches = rowSwitches)
            } else {
                extractLoggedEthanolPercent(it, minThrottlePercent, targetMapSwitch = mapSw)
            }
        }
        val ethFrac = ((ethPct ?: 0.0) / 100.0).coerceIn(0.0, 1.0)

        val mapByAddr = maps.associateBy { it.first.zAxis.address }
        fun readScalar(def: TableDefinition?): Double? {
            if (def == null) return null
            val m = mapByAddr[def.zAxis.address]?.second ?: return null
            val v = m.zAxis.firstOrNull()?.firstOrNull() ?: return null
            return v.takeIf { it.isFinite() && it > 0.0 }
        }

        val pfiSlots = KrkteCalculator.enumerateDs1Slots(maps, isGdi = false)
        val gdiSlots = KrkteCalculator.enumerateDs1Slots(maps, isGdi = true)

        fun pickSlot(slots: List<TableDefinition>, idx: Int?): TableDefinition? {
            if (slots.isEmpty()) return null
            val target = idx ?: 0
            return slots.getOrNull(target) ?: slots.first()
        }

        fun findNativeScalar(isGdi: Boolean): Double? {
            val named = if (isGdi) namedDirectKrkate else namedPortKrkate
            if (named != null && named.isFinite() && named > 0.0) return named
            val found = maps.firstOrNull { (def, m) ->
                if (def.zAxis.rowCount > 1 || def.zAxis.columnCount > 1) return@firstOrNull false
                val text = "${def.tableDescription} ${def.tableName}"
                val isSlot = text.contains("Gasoline", ignoreCase = true) || text.contains("Ethanol", ignoreCase = true)
                if (isSlot) return@firstOrNull false
                val matches = if (isGdi) {
                    text.contains("KRKATE", ignoreCase = true) && !text.contains("KRKATEPFI", ignoreCase = true)
                } else {
                    text.contains("KRKATEPFI", ignoreCase = true)
                }
                matches && (m.zAxis.firstOrNull()?.firstOrNull()?.let { it.isFinite() && it > 0.0 } == true)
            }
            return found?.second?.zAxis?.firstOrNull()?.firstOrNull()
        }

        val slot = selectedSwitch ?: mapSw
        val pfiGas = readScalar(pickSlot(pfiSlots.gasolineSlots, slot)) ?: findNativeScalar(isGdi = false)
        val pfiEth = readScalar(pickSlot(pfiSlots.ethanolSlots, slot))
        val gdiGas = readScalar(pickSlot(gdiSlots.gasolineSlots, slot)) ?: findNativeScalar(isGdi = true)
        val gdiEth = readScalar(pickSlot(gdiSlots.ethanolSlots, slot))

        if (pfiGas == null && pfiEth == null && gdiGas == null && gdiEth == null) return null

        fun blend(gas: Double?, eth: Double?): Double? = when {
            gas != null && eth != null -> gas * (1.0 - ethFrac) + eth * ethFrac
            gas != null -> gas
            else -> eth
        }

        val blendedPfi = blend(pfiGas, pfiEth)
        val blendedGdi = blend(gdiGas, gdiEth)
        val hasDs1Slots = pfiSlots.hasSlots || gdiSlots.hasSlots
        val desc = buildString {
            if (hasDs1Slots) {
                append("DS1 Map Switch ${slot ?: 0}")
                if (ethPct != null && (pfiEth != null || gdiEth != null)) {
                    append(String.format(java.util.Locale.ROOT, " (E%.1f%% blend)", ethPct))
                } else if (pfiEth != null || gdiEth != null) {
                    append(" (E0 gasoline slot)")
                }
            } else {
                append("Native BIN KRKATE / KRKATEPFI")
                if (ethPct != null) {
                    append(String.format(java.util.Locale.ROOT, " · Log E%.1f%%", ethPct))
                }
            }
        }

        return BinKrkateContext(
            mapSwitchIndex = slot,
            ethanolPercent = ethPct,
            pfiGasKrkate = pfiGas,
            pfiEthKrkate = pfiEth,
            blendedPfiKrkate = blendedPfi,
            gdiGasKrkate = gdiGas,
            gdiEthKrkate = gdiEth,
            blendedGdiKrkate = blendedGdi,
            sourceDescription = desc
        )
    }

    private fun rowMatchesMapSwitch(msCol: List<Double>?, row: Int, targetMapSwitch: Int?): Boolean {
        if (targetMapSwitch == null || msCol == null) return true
        val sw = msCol.getOrNull(row)?.takeIf { it.isFinite() }?.roundToInt() ?: return true
        return sw == targetMapSwitch
    }

    /** Extract median WOT (or overall) ethanol percentage from DS1 log `ethanolpercent`. */
    fun extractLoggedEthanolPercent(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0,
        targetMapSwitch: Int? = null,
        rowSwitches: Set<Int>? = null,
    ): Double? {
        val ethCol = logData[Header.ETHANOL_CONTENT_HEADER] ?: return null
        val wdkCol = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]
        val msCol = logData[Header.MAP_SWITCH_HEADER]
        val logRows = if (rowSwitches != null) Med17LogRow.rows(logData) else null
        val wotVals = mutableListOf<Double>()
        val allVals = mutableListOf<Double>()
        for (i in ethCol.indices) {
            if (rowSwitches != null) {
                val sw = logRows?.getOrNull(i)?.let(Med17RowWeights::mapSwitch)
                if (sw != null && sw !in rowSwitches) continue
            } else if (!rowMatchesMapSwitch(msCol, i, targetMapSwitch)) {
                continue
            }
            val v = ethCol[i]
            if (!v.isFinite() || v !in 0.0..100.0) continue
            allVals.add(v)
            val wdk = wdkCol?.getOrNull(i)
            if (wdk != null && wdk.isFinite() && wdk >= minThrottlePercent) {
                wotVals.add(v)
            }
        }
        val pool = if (wotVals.isNotEmpty()) wotVals else allVals
        if (pool.isEmpty()) return null
        pool.sort()
        return pool[pool.size / 2]
    }

    /** Extract modal WOT (or overall) DS1 map-switch index from `mapswitch`. */
    fun extractLoggedMapSwitch(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0
    ): Int? {
        val msCol = logData[Header.MAP_SWITCH_HEADER] ?: return null
        val wdkCol = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]
        val wotCounts = mutableMapOf<Int, Int>()
        val allCounts = mutableMapOf<Int, Int>()
        for (i in msCol.indices) {
            val v = msCol[i]
            if (!v.isFinite() || v < 0.0 || v > 20.0) continue
            val idx = v.roundToInt()
            allCounts[idx] = (allCounts[idx] ?: 0) + 1
            val wdk = wdkCol?.getOrNull(i)
            if (wdk != null && wdk.isFinite() && wdk >= minThrottlePercent) {
                wotCounts[idx] = (wotCounts[idx] ?: 0) + 1
            }
        }
        val counts = if (wotCounts.isNotEmpty()) wotCounts else allCounts
        return counts.maxByOrNull { it.value }?.key
    }

    /**
     * Auto-tune a suggested 2D PFI share table directly from real DS1 log measurements
     * (`ti_l` DI on-time, `InjSys_facPrtnPfiTar` PFI share, `rl_w` load, `nmot_w` RPM)
     * plus BIN ethanol-blended `KRKATEPFI` & `KRKATE`.
     *
     * At every measured `(RPM, Load)` cell:
     *   `totalDiEquivalentMs = loggedDiMs / (1 - loggedPfiFraction)`
     *   If `loggedDiMs > targetDiOnTimeMs` (or when `preserveSafeLoggedShare == false`),
     *   solves `suggestedPfiFraction = 1 - targetDiOnTimeMs / totalDiEquivalentMs`
     *   so DI on-time lands on `targetDiOnTimeMs` (e.g., 6.0 ms DAZA / 5.0 ms DNWA),
     *   and cross-checks predicted PFI duty% using `effectivePortKrkte / effectiveDirectKrkte`.
     * Unmeasured cells fall back to the analytical [reverseCalculate] grid.
     */
    fun autoTunePfiFromLog(
        logData: Map<Header, List<Double>>,
        targetDiOnTimeMs: Double,
        rpmBins: DoubleArray,
        loadBins: DoubleArray,
        portKrkte: Double,
        directKrkte: Double,
        diMaxOnTimeMs: Double = targetDiOnTimeMs,
        pressureContext: InjectionPressureContext? = null,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null,
        minThrottlePercent: Double = 80.0,
        preserveSafeLoggedShare: Boolean = false,
        targetMapSwitch: Int? = null,
        targetFuelBank: Med17FuelBank? = null,
        fuelBlendCurve: BlendCurve? = null,
        gdiGasKrkate: Double? = null,
        gdiEthKrkate: Double? = null,
        rowSwitches: Set<Int>? = null,
        gdiGasKrkateBySwitch: Map<Int, Double> = emptyMap(),
        gdiEthKrkateBySwitch: Map<Int, Double> = emptyMap(),
    ): LogDrivenPfiTuneResult {
        val baseline = PfiShareCalculator.reverseCalculate(
            targetDiOnTimeMs = targetDiOnTimeMs,
            rpmBins = rpmBins,
            loadBins = loadBins,
            portKrkte = portKrkte,
            directKrkte = directKrkte,
            diMaxOnTimeMs = diMaxOnTimeMs,
            pressureContext = pressureContext,
            targetLambda = targetLambda,
            portDeadTimeMs = portDeadTimeMs,
            diWindowCrankDeg = diWindowCrankDeg
        )

        val context = pressureContext ?: InjectionPressureContext()
        val effectivePortKrkte = context.effectivePortKrkte(portKrkte)
        val effectiveDirectKrkte = context.effectiveDirectKrkte(directKrkte)
        val krkteRatio = effectivePortKrkte / effectiveDirectKrkte

        val rpmCol = logData[Header.RPM_COLUMN_HEADER].orEmpty()
        val loadCol = logData[Header.ENGINE_LOAD_HEADER].orEmpty()
        val pfiCol = logData[Header.PFI_SPLIT_FACTOR_HEADER].orEmpty()
        val diCol = logData[Header.FUEL_INJECTOR_ON_TIME_HEADER].orEmpty()
        val wdkCol = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]
        val logRows = Med17LogRow.rows(logData)

        val rowCount = minOf(rpmCol.size, loadCol.size, pfiCol.size, diCol.size)
        fun rowMatchesSwitch(i: Int): Boolean {
            val rowSw = logRows.getOrNull(i)?.let(Med17RowWeights::mapSwitch) ?: return true
            return when {
                rowSwitches != null -> rowSw in rowSwitches
                targetMapSwitch != null -> rowSw == targetMapSwitch
                else -> true
            }
        }
        val hasWot = wdkCol != null && (0 until minOf(rowCount, wdkCol.size)).any { i ->
            rowMatchesSwitch(i) &&
                wdkCol[i].isFinite() && wdkCol[i] >= minThrottlePercent && !isFuelCutRow(logData, i)
        }

        val diSums = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val pfiSums = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val weights = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val counts = Array(rpmBins.size) { IntArray(loadBins.size) }
        var maxLoggedDi = 0.0

        val gdiGasA = gdiGasKrkate?.takeIf { it.isFinite() && it > 0.0 }
        val gdiEthA = gdiEthKrkate?.takeIf { it.isFinite() && it > 0.0 }
        val gdiTarget = when (targetFuelBank) {
            Med17FuelBank.GASOLINE -> gdiGasA
            Med17FuelBank.ETHANOL -> gdiEthA
            null -> null
        }

        for (i in 0 until rowCount) {
            if (!rowMatchesSwitch(i)) continue
            if (isFuelCutRow(logData, i)) continue
            if (hasWot) {
                val wdk = wdkCol?.getOrNull(i)
                if (wdk == null || !wdk.isFinite() || wdk < minThrottlePercent) continue
            }
            val rpm = rpmCol[i]
            val load = loadCol[i]
            val pfi = pfiCol[i]
            val rawDiMs = diCol[i]
            if (!rpm.isFinite() || !load.isFinite() || !pfi.isFinite() || !rawDiMs.isFinite()) continue
            if (rpm <= 0.0 || load <= 0.0 || pfi !in 0.0..0.99 || rawDiMs <= 0.05) continue

            val row = logRows.getOrNull(i)
            val fw = if (targetFuelBank != null && row != null) {
                Med17RowWeights.fuelWeights(BlendKind.FUEL, row, fuelBlendCurve)
            } else {
                null
            }
            val fuelW = when (targetFuelBank) {
                Med17FuelBank.GASOLINE -> fw?.gasoline ?: 1.0
                Med17FuelBank.ETHANOL -> fw?.ethanol ?: 1.0
                null -> 1.0
            }
            if (fuelW <= 0.0) continue

            val rowSw = row?.let(Med17RowWeights::mapSwitch)
            val gdiGasB = if (rowSw != null) {
                gdiGasKrkateBySwitch[rowSw]?.takeIf { it.isFinite() && it > 0.0 } ?: gdiGasA
            } else {
                gdiGasA
            }
            val gdiEthB = if (rowSw != null) {
                gdiEthKrkateBySwitch[rowSw]?.takeIf { it.isFinite() && it > 0.0 } ?: gdiEthA
            } else {
                gdiEthA
            }
            val fuelScale = if (targetFuelBank != null && fw != null && gdiTarget != null) {
                if (fw.source != FuelWeights.Source.UNKNOWN) {
                    if (gdiGasB != null && gdiEthB != null) {
                        val blendedGdiB = fw.gasoline * gdiGasB + fw.ethanol * gdiEthB
                        if (blendedGdiB > 0.0) gdiTarget / blendedGdiB else 1.0
                    } else {
                        1.0
                    }
                } else {
                    val gdiBankB = if (targetFuelBank == Med17FuelBank.GASOLINE) gdiGasB else gdiEthB
                    if (gdiBankB != null && gdiBankB > 0.0) gdiTarget / gdiBankB else 1.0
                }
            } else {
                1.0
            }
            val diMs = rawDiMs * fuelScale

            if (rawDiMs > maxLoggedDi) maxLoggedDi = rawDiMs

            val rWeights = interpolatedBinWeights(rpm, rpmBins)
            val lWeights = interpolatedBinWeights(load, loadBins)
            for ((rIdx, rW) in rWeights) {
                for ((lIdx, lW) in lWeights) {
                    val w = rW * lW * fuelW
                    diSums[rIdx][lIdx] += diMs * w
                    pfiSums[rIdx][lIdx] += pfi * w
                    weights[rIdx][lIdx] += w
                    counts[rIdx][lIdx]++
                }
            }
        }

        val shares = Array(rpmBins.size) { r -> baseline.suggestedPfiShare[r].copyOf() }
        val flags = Array(rpmBins.size) { r -> baseline.constraintFlags[r].copyOf() }
        val loggedDi2d = Array(rpmBins.size) { DoubleArray(loadBins.size) { Double.NaN } }
        val predictedDi2d = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val predictedPfiDuty2d = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        var measuredCells = 0
        var overTargetCells = 0

        for (r in rpmBins.indices) {
            val rpm = rpmBins[r]
            val availableWindow = 120_000.0 / rpm
            val rpmDiLimit = if (diWindowCrankDeg != null) {
                minOf(diMaxOnTimeMs, (diWindowCrankDeg / (6.0 * rpm)) * 1000.0)
            } else diMaxOnTimeMs
            val effectiveTargetDi = minOf(targetDiOnTimeMs, rpmDiLimit)

            for (l in loadBins.indices) {
                if (weights[r][l] > 0.0) {
                    measuredCells++
                    val loggedDi = diSums[r][l] / weights[r][l]
                    val loggedPfiFrac = (pfiSums[r][l] / weights[r][l]).coerceIn(0.0, 0.99)
                    loggedDi2d[r][l] = loggedDi

                    val totalDiEquiv = loggedDi / (1.0 - loggedPfiFrac)
                    val requiredDiFrac = min(1.0, effectiveTargetDi / totalDiEquiv)
                    val solvedPfiFrac = (1.0 - requiredDiFrac).coerceIn(0.0, 1.0)
                    val suggestedPfiFrac = if (loggedDi > effectiveTargetDi) {
                        overTargetCells++
                        maxOf(loggedPfiFrac, solvedPfiFrac)
                    } else if (preserveSafeLoggedShare) {
                        loggedPfiFrac
                    } else {
                        solvedPfiFrac
                    }

                    shares[r][l] = suggestedPfiFrac * 100.0
                    val predDi = totalDiEquiv * (1.0 - suggestedPfiFrac)
                    val predPfiMs = if (suggestedPfiFrac > 0.0) {
                        totalDiEquiv * suggestedPfiFrac * krkteRatio + portDeadTimeMs
                    } else 0.0
                    predictedDi2d[r][l] = predDi
                    predictedPfiDuty2d[r][l] = (predPfiMs / availableWindow) * 100.0

                    flags[r][l] = when {
                        predDi > rpmDiLimit + 1e-6 -> InjectorStatus.DI_OVER_LIMIT
                        predDi > rpmDiLimit * PfiShareCalculator.DI_NEAR_LIMIT_FRACTION -> InjectorStatus.DI_NEAR_LIMIT
                        predPfiMs > availableWindow * PfiShareCalculator.PFI_NEAR_LIMIT_FRACTION -> InjectorStatus.PFI_NEAR_LIMIT
                        else -> InjectorStatus.OK
                    }
                } else {
                    val shareFrac = (shares[r][l] / 100.0).coerceIn(0.0, 1.0)
                    val load = loadBins[l]
                    val enrichment = 1.0 / targetLambda
                    val predDi = load * enrichment * (1.0 - shareFrac) * effectiveDirectKrkte
                    val predPfiMs = if (shareFrac > 0.0) {
                        load * enrichment * shareFrac * effectivePortKrkte + portDeadTimeMs
                    } else 0.0
                    predictedDi2d[r][l] = predDi
                    predictedPfiDuty2d[r][l] = (predPfiMs / availableWindow) * 100.0
                }
            }
        }

        val effectiveMapSwitch = targetMapSwitch ?: extractLoggedMapSwitch(logData, minThrottlePercent)
        return LogDrivenPfiTuneResult(
            reverseResult = ReversePfiResult(
                rpmAxis = rpmBins.copyOf(),
                loadAxis = loadBins.copyOf(),
                suggestedPfiShare = shares,
                constraintFlags = flags
            ),
            loggedDiOnTime2d = loggedDi2d,
            predictedDiOnTime2d = predictedDi2d,
            predictedPfiDuty2d = predictedPfiDuty2d,
            sampleCounts = counts,
            measuredCells = measuredCells,
            overTargetCells = overTargetCells,
            maxLoggedDiMs = maxLoggedDi,
            ethanolPercent = extractLoggedEthanolPercent(
                logData,
                minThrottlePercent,
                targetMapSwitch = if (rowSwitches == null) effectiveMapSwitch else null,
                rowSwitches = rowSwitches,
            ),
            mapSwitch = effectiveMapSwitch
        )
    }

    /**
     * Extract actual PFI share from MED17 log data, binned into a 2D RPM × Load grid.
     *
     * If the log lacks an [Header.ENGINE_LOAD_HEADER] column, falls back to a
     * [PfiShare2dResult] whose 2D grid is synthesised from the 1D RPM-only curve
     * (all load columns identical).
     *
     * @param logData Parsed MED17 log (header → column of doubles)
     * @param rpmBins RPM axis for the output grid (default [PfiShareCalculator.DEFAULT_2D_RPM_BINS])
     * @param loadBins Load axis for the output grid (default [PfiShareCalculator.DEFAULT_2D_LOAD_BINS])
     * @return [PfiShare2dResult] with the 2D grid plus a backward-compatible 1D curve
     */
    fun refineFromLog2d(
        logData: Map<Header, List<Double>>,
        rpmBins: DoubleArray = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
        loadBins: DoubleArray = PfiShareCalculator.DEFAULT_2D_LOAD_BINS
    ): PfiShare2dResult {
        require(rpmBins.isNotEmpty() && PfiShareCalculator.isStrictlyIncreasingFinite(rpmBins) &&
            rpmBins.all { it > 0.0 }) {
            "RPM bins must contain positive, finite, strictly increasing values"
        }
        require(loadBins.isNotEmpty() && PfiShareCalculator.isStrictlyIncreasingFinite(loadBins) &&
            loadBins.all { it >= 0.0 }) {
            "Load bins must contain non-negative, finite, strictly increasing values"
        }
        val rpmColumn = logData[Header.RPM_COLUMN_HEADER]
        val pfiColumn = logData[Header.PFI_SPLIT_FACTOR_HEADER]
        val loadColumn = logData[Header.ENGINE_LOAD_HEADER]

        // If no RPM or PFI data, return default 2D result
        if (rpmColumn.isNullOrEmpty() || pfiColumn.isNullOrEmpty()) {
            return default2dResult(rpmBins, loadBins)
        }

        // If no load column, fall back to 1D and replicate across loads
        if (loadColumn.isNullOrEmpty()) {
            return fallbackTo1d(logData, rpmBins, loadBins)
        }

        val rowCount = minOf(rpmColumn.size, pfiColumn.size, loadColumn.size)

        val sums = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val weights = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val counts = Array(rpmBins.size) { IntArray(loadBins.size) }
        var validSamples = 0

        for (i in 0 until rowCount) {
            val rpm = rpmColumn[i]
            val load = loadColumn[i]
            val pfi = pfiColumn[i]
            if (!rpm.isFinite() || !load.isFinite() || !pfi.isFinite() ||
                rpm <= 0.0 || load <= 0.0 || pfi !in 0.0..1.0 || isFuelCutRow(logData, i)
            ) {
                continue
            }
            validSamples++

            val rpmWeights = interpolatedBinWeights(rpm, rpmBins)
            val loadWeights = interpolatedBinWeights(load, loadBins)

            for ((rpmIdx, rpmW) in rpmWeights) {
                for ((loadIdx, loadW) in loadWeights) {
                    val w = rpmW * loadW
                    sums[rpmIdx][loadIdx] += pfi * w
                    weights[rpmIdx][loadIdx] += w
                    counts[rpmIdx][loadIdx]++
                }
            }
        }

        if (validSamples == 0) {
            return fallbackTo1d(logData, rpmBins, loadBins)
        }

        val pfiPercent2d = Array(rpmBins.size) { r ->
            DoubleArray(loadBins.size) { l ->
                if (weights[r][l] > 0.0) {
                    (sums[r][l] / weights[r][l] * 100.0).coerceIn(0.0, 100.0)
                } else {
                    Double.NaN
                }
            }
        }

        val defaultCurve = PfiShareCalculator.calculateRpmDependentShare()
        val fallbackByRpm = DoubleArray(rpmBins.size) { row ->
            PfiShareCalculator.interpolateClamped(
                rpmBins[row],
                defaultCurve.rpmAxis,
                defaultCurve.pfiSharePercent
            )
        }
        interpolateEmptyCells(pfiPercent2d, counts, fallbackByRpm)
        val provenance = Array(rpmBins.size) { r ->
            Array(loadBins.size) { l ->
                when {
                    counts[r][l] > 0 -> GridValueProvenance.MEASURED
                    hasMeasuredNeighbour(counts, r, l) -> GridValueProvenance.INTERPOLATED
                    else -> GridValueProvenance.DEFAULT_CURVE
                }
            }
        }

        val rpmOnlyCurve = refineFromLog(logData)

        return PfiShare2dResult(
            rpmAxis = rpmBins.copyOf(),
            loadAxis = loadBins.copyOf(),
            pfiSharePercent2d = pfiPercent2d,
            sampleCounts = counts,
            totalSamples = validSamples,
            rpmOnlyCurve = rpmOnlyCurve,
            effectiveSampleWeights = weights,
            provenance = provenance
        )
    }

    /**
     * Find the index of the nearest bin to [value].
     */
    fun nearestBinIndex(value: Double, bins: DoubleArray): Int {
        var best = 0
        var bestDist = abs(value - bins[0])
        for (i in 1 until bins.size) {
            val dist = abs(value - bins[i])
            if (dist < bestDist) {
                bestDist = dist
                best = i
            }
        }
        return best
    }

    /**
     * Compute interpolated bin weights for a value.
     *
     * Instead of snapping to the single nearest bin, distributes the sample
     * between the two adjacent bins using linear basis weighting.
     *
     * Returns a list of (index, weight) pairs. Weights sum to 1.0.
     */
    fun interpolatedBinWeights(value: Double, bins: DoubleArray): List<Pair<Int, Double>> {
        if (bins.size <= 1) return listOf(0 to 1.0)

        if (value <= bins.first()) return listOf(0 to 1.0)
        if (value >= bins.last()) return listOf(bins.size - 1 to 1.0)

        var lo = 0
        for (i in 1 until bins.size) {
            if (bins[i] >= value) { lo = i - 1; break }
        }
        val hi = lo + 1

        val span = bins[hi] - bins[lo]
        if (span <= 0.0) return listOf(lo to 1.0)

        val t = (value - bins[lo]) / span
        return if (t < 1e-9) {
            listOf(lo to 1.0)
        } else if (t > 1.0 - 1e-9) {
            listOf(hi to 1.0)
        } else {
            listOf(lo to (1.0 - t), hi to t)
        }
    }

    /**
     * Fill NaN cells by averaging immediately measured cardinal neighbours.
     * Cells outside measured support use the RPM-dependent default curve.
     */
    fun interpolateEmptyCells(
        grid: Array<DoubleArray>,
        counts: Array<IntArray>,
        fallbackByRpm: DoubleArray = DoubleArray(grid.size) { 50.0 }
    ) {
        require(fallbackByRpm.size == grid.size)
        for (r in grid.indices) {
            for (l in grid[r].indices) {
                if (counts[r][l] == 0) {
                    val neighbours = mutableListOf<Double>()
                    if (r > 0 && counts[r - 1][l] > 0) neighbours.add(grid[r - 1][l])
                    if (r < grid.size - 1 && counts[r + 1][l] > 0) neighbours.add(grid[r + 1][l])
                    if (l > 0 && counts[r][l - 1] > 0) neighbours.add(grid[r][l - 1])
                    if (l < grid[r].size - 1 && counts[r][l + 1] > 0) neighbours.add(grid[r][l + 1])

                    grid[r][l] = if (neighbours.isNotEmpty()) {
                        neighbours.average()
                    } else {
                        fallbackByRpm[r]
                    }
                }
            }
        }
    }

    private fun hasMeasuredNeighbour(counts: Array<IntArray>, r: Int, l: Int): Boolean =
        (r > 0 && counts[r - 1][l] > 0) ||
            (r < counts.size - 1 && counts[r + 1][l] > 0) ||
            (l > 0 && counts[r][l - 1] > 0) ||
            (l < counts[r].size - 1 && counts[r][l + 1] > 0)

    private fun default2dResult(
        rpmBins: DoubleArray = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
        loadBins: DoubleArray = PfiShareCalculator.DEFAULT_2D_LOAD_BINS
    ): PfiShare2dResult {
        val defaultCurve = PfiShareCalculator.calculateRpmDependentShare()
        val grid = Array(rpmBins.size) { r ->
            val pfi = PfiShareCalculator.interpolateClamped(rpmBins[r], defaultCurve.rpmAxis, defaultCurve.pfiSharePercent)
            DoubleArray(loadBins.size) { pfi }
        }
        return PfiShare2dResult(
            rpmAxis = rpmBins.copyOf(),
            loadAxis = loadBins.copyOf(),
            pfiSharePercent2d = grid,
            sampleCounts = Array(rpmBins.size) { IntArray(loadBins.size) },
            totalSamples = 0,
            rpmOnlyCurve = defaultCurve,
            effectiveSampleWeights = Array(rpmBins.size) { DoubleArray(loadBins.size) },
            provenance = Array(rpmBins.size) {
                Array(loadBins.size) { GridValueProvenance.DEFAULT_CURVE }
            }
        )
    }

    private fun fallbackTo1d(
        logData: Map<Header, List<Double>>,
        rpmBins: DoubleArray = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
        loadBins: DoubleArray = PfiShareCalculator.DEFAULT_2D_LOAD_BINS
    ): PfiShare2dResult {
        val rpmOnlyCurve = refineFromLog(logData)
        val loggedRpm = rpmOnlyCurve.loggedRpmAxis
        val loggedPfi = rpmOnlyCurve.loggedPfiPercent
        val sourceRpm = loggedRpm ?: rpmOnlyCurve.rpmAxis
        val sourcePfi = loggedPfi ?: rpmOnlyCurve.pfiSharePercent
        val grid = Array(rpmBins.size) { r ->
            val pfi = PfiShareCalculator.interpolateClamped(rpmBins[r], sourceRpm, sourcePfi)
            DoubleArray(loadBins.size) { pfi }
        }
        return PfiShare2dResult(
            rpmAxis = rpmBins.copyOf(),
            loadAxis = loadBins.copyOf(),
            pfiSharePercent2d = grid,
            sampleCounts = Array(rpmBins.size) { IntArray(loadBins.size) },
            totalSamples = logData[Header.RPM_COLUMN_HEADER]?.size ?: 0,
            rpmOnlyCurve = rpmOnlyCurve,
            effectiveSampleWeights = Array(rpmBins.size) { DoubleArray(loadBins.size) },
            provenance = Array(rpmBins.size) {
                Array(loadBins.size) { GridValueProvenance.INTERPOLATED }
            }
        )
    }
}
