package domain.model.pfi

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/**
 * DS1 map-switched PFI share table discovery, target resolution, and Map3d
 * resampling delegated from [PfiShareCalculator].
 */
internal object PfiDs1TargetPlanner {

    /**
     * Enumerate native `PFI share normal op HOM warm` and all DS1 map-switched
     * `PFI share normal op HOM warm` / `avg temp` Gasoline 0..9 and Ethanol 0..9 tables
     * from the loaded XDF/BIN map list (both DAZA 404A/E/G/J and DNWA 404H/L).
     *
     * Delegates to the MED17 module's [ecu.api.MapWriteTargetPolicy].
     */
    fun enumerateDs1PfiShareTables(maps: List<Pair<TableDefinition, Map3d>>): PfiShareCalculator.Ds1PfiShareCatalog {
        val policy = ecu.registry.EcuModules.forPlatform(data.model.EcuPlatform.MED17).writeTargetPolicy
        val warm = policy.discoverTargets(
            ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.PFI_SHARE_WARM, maps
        )
        val avg = policy.discoverTargets(
            ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.PFI_SHARE_AVG_TEMP, maps
        )
        return PfiShareCalculator.Ds1PfiShareCatalog(
            nativeWarm = warm.nativeTables.firstOrNull(),
            nativeAvgTemp = avg.nativeTables.firstOrNull(),
            warmGasoline = warm.gasolineSlots.map { PfiShareCalculator.Ds1PfiShareSlot(it.definition, it.map, it.fuelType, it.mapSwitchIndex, isAvgTemp = false) },
            warmEthanol = warm.ethanolSlots.map { PfiShareCalculator.Ds1PfiShareSlot(it.definition, it.map, it.fuelType, it.mapSwitchIndex, isAvgTemp = false) },
            avgTempGasoline = avg.gasolineSlots.map { PfiShareCalculator.Ds1PfiShareSlot(it.definition, it.map, it.fuelType, it.mapSwitchIndex, isAvgTemp = true) },
            avgTempEthanol = avg.ethanolSlots.map { PfiShareCalculator.Ds1PfiShareSlot(it.definition, it.map, it.fuelType, it.mapSwitchIndex, isAvgTemp = true) }
        )
    }

    /**
     * Resolve the exact list of `(TableDefinition, Map3d)` targets to write for a given
     * [PfiShareCalculator.PfiWriteScope], active log `mapSwitch`, and `ethanolPercent`.
     *
     * In [PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH]:
     * - `ethanolPercent >= 60%` selects `Ethanol <switch>`
     * - `ethanolPercent <= 20%` selects `Gasoline <switch>`
     * - flex blend (`20%..60%`) or unknown ethanol selects both `Gasoline <switch>` and `Ethanol <switch>`
     */
    fun resolvePfiWriteTargets(
        catalog: PfiShareCalculator.Ds1PfiShareCatalog,
        scope: PfiShareCalculator.PfiWriteScope,
        mapSwitch: Int? = null,
        ethanolPercent: Double? = null,
        includeNative: Boolean = false,
        fallbackNative: Pair<TableDefinition, Map3d>? = catalog.nativeWarm
    ): List<Pair<TableDefinition, Map3d>> {
        val chosen = mutableListOf<Pair<TableDefinition, Map3d>>()
        val seen = HashSet<Int>()
        fun add(pair: Pair<TableDefinition, Map3d>?) {
            if (pair != null && seen.add(pair.first.zAxis.address)) chosen.add(pair)
        }

        when (scope) {
            PfiShareCalculator.PfiWriteScope.NATIVE_ONLY -> add(fallbackNative)
            PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH -> {
                if (!catalog.hasDs1Slots) {
                    add(fallbackNative)
                } else {
                    val sw = mapSwitch ?: 0
                    val gas = catalog.warmGasoline.firstOrNull { it.mapSwitchIndex == sw }
                        ?: catalog.warmGasoline.firstOrNull()
                    val eth = catalog.warmEthanol.firstOrNull { it.mapSwitchIndex == sw }
                        ?: catalog.warmEthanol.firstOrNull()
                    when {
                        ethanolPercent != null && ethanolPercent >= 60.0 -> {
                            add(eth?.let { it.definition to it.map })
                        }
                        ethanolPercent != null && ethanolPercent <= 20.0 -> {
                            add(gas?.let { it.definition to it.map })
                        }
                        else -> {
                            add(gas?.let { it.definition to it.map })
                            add(eth?.let { it.definition to it.map })
                        }
                    }
                    if (includeNative) add(fallbackNative)
                }
            }
            PfiShareCalculator.PfiWriteScope.ALL_ETHANOL -> {
                catalog.warmEthanol.forEach { add(it.definition to it.map) }
                if (includeNative) add(fallbackNative)
            }
            PfiShareCalculator.PfiWriteScope.ALL_GASOLINE -> {
                catalog.warmGasoline.forEach { add(it.definition to it.map) }
                if (includeNative) add(fallbackNative)
            }
            PfiShareCalculator.PfiWriteScope.ALL_WARM_SWITCHES -> {
                catalog.warmGasoline.forEach { add(it.definition to it.map) }
                catalog.warmEthanol.forEach { add(it.definition to it.map) }
                if (includeNative) add(fallbackNative)
            }
            PfiShareCalculator.PfiWriteScope.ALL_WARM_AND_AVG_TEMP -> {
                catalog.warmGasoline.forEach { add(it.definition to it.map) }
                catalog.warmEthanol.forEach { add(it.definition to it.map) }
                catalog.avgTempGasoline.forEach { add(it.definition to it.map) }
                catalog.avgTempEthanol.forEach { add(it.definition to it.map) }
                if (includeNative) add(fallbackNative)
            }
        }
        return chosen
    }

    /**
     * Resample a [ReversePfiResult] (RPM × Load → suggested PFI share %) onto a MED17 BIN's
     * native or DS1 map-switched `PFI_SPLIT_WARM` (`InjSys_facPrtnPfiGdiHomNrmWrm_GM`) table axes.
     *
     * Fractional 8-bit `X * 1/256` maps are clamped to `255.0 / 256.0` (0.99609375) so a 100% PFI
     * cell never triggers an 8-bit max-encodable refusal in [data.writer.BinWriter].
     * When [zOnly] is `true`, returns empty X/Y axes so [data.writer.BinWriter.writeBatch] writes
     * strictly Z bytes without touching shared `InjSys_ratPrdcAirPrtnPfiAxis` / `InjSys_nHysPrtnPfiAxis`.
     */
    fun resampleForPfiSplitMap(
        reverseResult: ReversePfiResult,
        targetMap: Map3d,
        zOnly: Boolean = false
    ): Map3d {
        require(targetMap.zAxis.isNotEmpty() && targetMap.zAxis[0].isNotEmpty()) {
            "Target PFI split map has empty Z data"
        }
        val surface = Map3d(
            reverseResult.loadAxis.toTypedArray(),
            reverseResult.rpmAxis.toTypedArray(),
            reverseResult.suggestedPfiShare.map { row -> row.toTypedArray() }.toTypedArray()
        )
        val xMax = targetMap.xAxis.maxOrNull() ?: 0.0
        val yMax = targetMap.yAxis.maxOrNull() ?: 0.0
        val rpmOnX = xMax > yMax
        val targetMaxZ = targetMap.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
        val targetIsPercent = targetMaxZ > 1.5
        val rows = targetMap.zAxis.size
        val cols = targetMap.zAxis[0].size
        val maxFraction8Bit = 255.0 / 256.0
        val outZ = Array(rows) { r ->
            Array(cols) { c ->
                val rpm = if (rpmOnX) targetMap.xAxis[c] else targetMap.yAxis[r]
                val load = if (rpmOnX) targetMap.yAxis[r] else targetMap.xAxis[c]
                val pct = surface.lookup(load, rpm).coerceIn(0.0, 100.0)
                if (targetIsPercent) pct else (pct / 100.0).coerceAtMost(maxFraction8Bit)
            }
        }
        return if (zOnly) {
            Map3d(emptyArray(), emptyArray(), outZ)
        } else {
            Map3d(targetMap.xAxis.copyOf(), targetMap.yAxis.copyOf(), outZ)
        }
    }

    /**
     * Resamples [reverseResult] onto an average-temperature PFI share table [targetMap],
     * raising cells only (`maxOf(currentCell, proposedCell)`) and preserving higher existing cells.
     */
    fun resampleForAvgTempPfiSplitMap(
        reverseResult: ReversePfiResult,
        targetMap: Map3d,
        zOnly: Boolean = false
    ): Map3d {
        val proposed = resampleForPfiSplitMap(reverseResult, targetMap, zOnly = zOnly)
        return raiseOnlyAgainst(proposed, targetMap, zOnly = zOnly)
    }

    /**
     * Returns a table where every cell is `maxOf(currentBinCell, proposedCell)`, preserving
     * higher existing cells byte-for-byte.
     */
    fun raiseOnlyAgainst(
        proposed: Map3d,
        currentBinMap: Map3d,
        zOnly: Boolean = true
    ): Map3d {
        val rows = proposed.zAxis.size
        val cols = if (rows > 0) proposed.zAxis[0].size else 0
        val outZ = Array(rows) { r ->
            Array(cols) { c ->
                val cur = currentBinMap.zAxis.getOrNull(r)?.getOrNull(c) ?: Double.NEGATIVE_INFINITY
                val prop = proposed.zAxis[r][c]
                if (cur.isFinite() && cur > prop) cur else prop
            }
        }
        return if (zOnly) {
            Map3d(emptyArray(), emptyArray(), outZ)
        } else {
            Map3d(currentBinMap.xAxis.copyOf(), currentBinMap.yAxis.copyOf(), outZ)
        }
    }
}
