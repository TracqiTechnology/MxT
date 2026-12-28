package ecu.med17

import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.fueltrim.RkwTableMetadata
import domain.model.platform.CalibrationPlatform
import ecu.api.CalibrationStrategies
import ecu.api.CalibrationStrategy
import ecu.api.EcuModule
import ecu.api.MapWriteTargetPolicy
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.api.MapWriteTargetPolicy.SwitchCatalog
import ecu.api.MapWriteTargetPolicy.SwitchSlot

/**
 * Authoritative DS1 map-switching & flex-fuel write-target policy for Bosch MED17.
 *
 * Consolidates discovery, active-switch targeting, and native-overwrite warnings across all 6
 * DS1 map-switched calibration families (`KRKATE_PFI`, `KRKATE_GDI`, `PFI_SHARE_WARM`,
 * `PFI_SHARE_AVG_TEMP`, `KFZW_MAIN`, `RKW_TRIM`) on both DAZA (`404A/E/G/J`) and DNWA (`404H/L`) XDFs.
 */
object Ds1MapWriteTargetPolicy : MapWriteTargetPolicy, CalibrationStrategies {

    private const val ETHANOL_THRESHOLD_PCT = 60.0
    private const val GASOLINE_THRESHOLD_PCT = 20.0

    override val supportsMapSwitching: Boolean = true

    private val KRKATE_GDI_GAS_REGEX = Regex("""\bKRKATE\s+Gasoline\s+(\d+)\b""", RegexOption.IGNORE_CASE)
    private val KRKATE_GDI_ETH_REGEX = Regex("""\bKRKATE\s+Ethanol\s+(\d+)\b""", RegexOption.IGNORE_CASE)
    private val KRKATE_PFI_GAS_REGEX = Regex("""\bKRKATEPFI\s+Gasoline\s+(\d+)\b""", RegexOption.IGNORE_CASE)
    private val KRKATE_PFI_ETH_REGEX = Regex("""\bKRKATEPFI\s+Ethanol\s+(\d+)\b""", RegexOption.IGNORE_CASE)

    private val PFI_WARM_GAS_REGEX = Regex("""^PFI share normal op HOM warm Gasoline (\d+)$""", RegexOption.IGNORE_CASE)
    private val PFI_WARM_ETH_REGEX = Regex("""^PFI share normal op HOM warm Ethanol (\d+)$""", RegexOption.IGNORE_CASE)
    private val PFI_AVG_GAS_REGEX = Regex("""^PFI share normal op HOM avg temp Gasoline (\d+)$""", RegexOption.IGNORE_CASE)
    private val PFI_AVG_ETH_REGEX = Regex("""^PFI share normal op HOM avg temp Ethanol (\d+)$""", RegexOption.IGNORE_CASE)

    private val KFZW_MAIN_REGEX = Regex(
        """^Ignition\s+GDI(?:\+-PFI)?\s+ex\s+cam\s+control/std\s+valve\s+lift\s+\(MAIN\)\s+(Gasoline|Ethanol)\s+(\d+)$""",
        RegexOption.IGNORE_CASE
    )

    override fun moduleFor(strategy: CalibrationStrategy): EcuModule = when (strategy) {
        CalibrationStrategy.DS1 -> Med17Module
        CalibrationStrategy.OEM -> OemMed17Module
    }

    // Include switch-specific axes and other families in the OEM exclusion, even when
    // the six calibration editors only understand a subset of the available slots.
    private val indexedFuel = Regex("""\b(?:Gasoline|Ethanol)\s+[0-9]\b""", RegexOption.IGNORE_CASE)
    private val nativeSymbol = Regex(
        """^(?:KRKATE(?:PFI)?|KFZW\d*|KFZWOP\d*|KFL?MIOP|KFL?MIRL|KFLDRL|KFLDIMX|KFLDIOPU|KFLDRQ[012]|(?:[A-Za-z0-9_]+\.)*IgCtl_agGDI(?:PFI)?Out_GM(?:\[\d+\]|_\d+_)?|(?:[A-Za-z0-9_]+\.)*TrqMod_agOpt(?:GDI|PFI|GDIPFI)?_GM|(?:[A-Za-z0-9_]+\.)*InjSys_RelMCorHom\d+_MAP|(?:[A-Za-z0-9_]+\.)*InjSys_facPrtnPfiGdiHomNrm(?:Wrm|Mid|Cld)?_GM)(?:\s|$)""",
        RegexOption.IGNORE_CASE,
    )

    override fun isSwitchDefinition(definition: TableDefinition): Boolean = with(definition) {
        indexedFuel.containsMatchIn(tableName) || indexedFuel.containsMatchIn(tableDescription) ||
            RkwTableMetadata.parse(tableName, tableDescription)?.isMapSwitch == true
    }

    override fun excludedDefinitions(strategy: CalibrationStrategy, definitions: List<TableDefinition>) =
        if (strategy == CalibrationStrategy.OEM) definitions.filterTo(linkedSetOf(), ::isSwitchDefinition) else emptySet()

    override fun writeRefusal(
        strategy: CalibrationStrategy,
        definitions: List<TableDefinition>,
        targets: List<TableDefinition>,
    ): String? = platformWriteRefusal(
        if (strategy == CalibrationStrategy.OEM) CalibrationPlatform.STOCK else CalibrationPlatform.MED17_DS1,
        definitions,
        targets,
    )

    override fun platformWriteRefusal(
        binary: CalibrationPlatform,
        definitions: List<TableDefinition>,
        targets: List<TableDefinition>,
    ): String? = when {
        binary != CalibrationPlatform.STOCK -> null
        targets.any(::isSwitchDefinition) -> "DS1 switch tables cannot be written to a stock binary"
        else -> {
            val (listed, outside) = targets.partition { it in definitions }
            // A stock map the definition in use does not list is written only along with an axis it shares.
            if (outside.all { target -> listed.any { shareAnAxis(it, target) } }) null
            else "Select a native map from the active definitions."
        }
    }

    private fun shareAnAxis(one: TableDefinition, other: TableDefinition): Boolean =
        listOfNotNull(one.xAxis, one.yAxis).any { it.address != 0 && SharedAxisQuery.readsStorage(other, it) }

    private fun boschSymbol(title: String): String = title.trim().substringAfterLast(' ').substringAfterLast('.')

    private fun isBoschSymbol(title: String, symbol: String): Boolean =
        boschSymbol(title).equals(symbol, ignoreCase = true)

    override fun recommend(definitions: List<TableDefinition>): CalibrationStrategy? {
        var native = false
        for (definition in definitions) {
            if (isSwitchDefinition(definition)) return CalibrationStrategy.DS1
            val title = definition.tableName.trim()
            if (nativeSymbol.containsMatchIn(title) || nativeSymbol.containsMatchIn(boschSymbol(title)) ||
                nativeSymbol.containsMatchIn(definition.tableDescription.trim()) ||
                Med17MapCatalog.agentKeyMapNames.any { isBoschSymbol(title, it) } ||
                Med17MapCatalog.setupSlots.any { slot -> isBoschSymbol(title, slot.title) } ||
                title.equals("PFI share normal op HOM warm", ignoreCase = true) ||
                title.equals("PFI share normal op HOM avg temp", ignoreCase = true)
            ) native = true
        }
        return if (native) CalibrationStrategy.OEM else null
    }

    override fun discoverTargets(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>
    ): SwitchCatalog = when (family) {
        CalibrationMapFamily.KRKATE_PFI -> discoverKrkte(family, maps, isGdi = false)
        CalibrationMapFamily.KRKATE_GDI -> discoverKrkte(family, maps, isGdi = true)
        CalibrationMapFamily.PFI_SHARE_WARM -> discoverPfiShare(family, maps, avgTemp = false)
        CalibrationMapFamily.PFI_SHARE_AVG_TEMP -> discoverPfiShare(family, maps, avgTemp = true)
        CalibrationMapFamily.KFZW_MAIN -> discoverKfzwMain(maps)
        CalibrationMapFamily.RKW_TRIM -> discoverRkw(maps)
    }

    override fun resolveActiveTargets(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
        mapSwitch: Int?,
        ethanolPercent: Double?
    ): List<Pair<TableDefinition, Map3d>> {
        val catalog = discoverTargets(family, maps)
        if (!catalog.hasSwitchSlots) {
            return catalog.nativeTables
        }
        val sw = mapSwitch ?: 0
        val chosen = mutableListOf<Pair<TableDefinition, Map3d>>()
        val seen = HashSet<Int>()

        fun addAll(slots: List<SwitchSlot>) {
            val matched = slots.filter { it.mapSwitchIndex == sw }
                .ifEmpty { slots.take(1) }
            for (slot in matched) {
                if (seen.add(slot.definition.zAxis.address)) {
                    chosen.add(slot.definition to slot.map)
                }
            }
        }

        when {
            ethanolPercent != null && ethanolPercent >= ETHANOL_THRESHOLD_PCT -> addAll(catalog.ethanolSlots)
            ethanolPercent != null && ethanolPercent <= GASOLINE_THRESHOLD_PCT -> addAll(catalog.gasolineSlots)
            else -> {
                addAll(catalog.gasolineSlots)
                addAll(catalog.ethanolSlots)
            }
        }
        return chosen
    }

    override fun resolveFuelSlotWeights(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
        targetDef: TableDefinition?,
        mapSwitch: Int?,
        ethanolPercent: Double?,
    ): MapWriteTargetPolicy.FuelSlotWeights {
        val catalog = discoverTargets(family, maps)
        val slot = targetDef?.let { def ->
            (catalog.gasolineSlots + catalog.ethanolSlots)
                .firstOrNull { it.definition.zAxis.address == def.zAxis.address }
        }
        if (slot != null) {
            return MapWriteTargetPolicy.FuelSlotWeights(primaryLabel = "${slot.fuelType} ${slot.mapSwitchIndex}")
        }
        val requestedIdx = mapSwitch ?: 0
        fun resolveIdx(bank: List<SwitchSlot>): Int =
            if (bank.isEmpty() || bank.any { it.mapSwitchIndex == requestedIdx }) {
                requestedIdx
            } else {
                bank.first().mapSwitchIndex
            }
        return when {
            ethanolPercent != null && ethanolPercent >= ETHANOL_THRESHOLD_PCT ->
                MapWriteTargetPolicy.FuelSlotWeights(primaryLabel = "Ethanol ${resolveIdx(catalog.ethanolSlots)}")
            ethanolPercent != null && ethanolPercent <= GASOLINE_THRESHOLD_PCT ->
                MapWriteTargetPolicy.FuelSlotWeights(primaryLabel = "Gasoline ${resolveIdx(catalog.gasolineSlots)}")
            ethanolPercent != null ->
                MapWriteTargetPolicy.FuelSlotWeights(
                    primaryLabel = "Gasoline ${resolveIdx(catalog.gasolineSlots)}",
                    secondaryLabel = "Ethanol ${resolveIdx(catalog.ethanolSlots)}",
                    secondaryWeight = (ethanolPercent / 100.0).coerceIn(0.0, 1.0),
                )
            else -> MapWriteTargetPolicy.FuelSlotWeights(primaryLabel = "Gasoline ${resolveIdx(catalog.gasolineSlots)}")
        }
    }

    override fun nativeWriteOverwriteWarning(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>
    ): String? {
        val catalog = discoverTargets(family, maps)
        if (!catalog.hasSwitchSlots) return null
        return "DS1 map-switching is active (${catalog.totalSwitchSlots} ${family.displayName} " +
            "Gasoline/Ethanol switch tables detected). Writing ONLY the native table will be " +
            "overwritten by the active DS1 map-switch slot at runtime."
    }

    private fun discoverKrkte(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
        isGdi: Boolean
    ): SwitchCatalog {
        val gasRegex = if (isGdi) KRKATE_GDI_GAS_REGEX else KRKATE_PFI_GAS_REGEX
        val ethRegex = if (isGdi) KRKATE_GDI_ETH_REGEX else KRKATE_PFI_ETH_REGEX
        val native = mutableListOf<Pair<TableDefinition, Map3d>>()
        val gas = mutableListOf<SwitchSlot>()
        val eth = mutableListOf<SwitchSlot>()
        val seenAddrs = HashSet<Int>()

        for ((def, map) in maps) {
            if (def.zAxis.rowCount > 1 || def.zAxis.columnCount > 1) continue
            val text = "${def.tableDescription} ${def.tableName}"
            if (isGdi && text.contains("KRKATEPFI", ignoreCase = true)) continue
            val gm = gasRegex.find(text)
            if (gm != null && seenAddrs.add(def.zAxis.address)) {
                gas.add(SwitchSlot(def, map, "Gasoline", gm.groupValues[1].toIntOrNull() ?: 0))
                continue
            }
            val em = ethRegex.find(text)
            if (em != null && seenAddrs.add(def.zAxis.address)) {
                eth.add(SwitchSlot(def, map, "Ethanol", em.groupValues[1].toIntOrNull() ?: 0))
                continue
            }
            val title = def.tableName.trim()
            val isNativeMatch = if (isGdi) {
                (isBoschSymbol(title, "KRKATE") || def.tableDescription.contains("KRKATE", ignoreCase = true)) &&
                    !text.contains("Gasoline", ignoreCase = true) &&
                    !text.contains("Ethanol", ignoreCase = true)
            } else {
                (isBoschSymbol(title, "KRKATEPFI") || def.tableDescription.contains("KRKATEPFI", ignoreCase = true)) &&
                    !text.contains("Gasoline", ignoreCase = true) &&
                    !text.contains("Ethanol", ignoreCase = true)
            }
            if (isNativeMatch && seenAddrs.add(def.zAxis.address)) {
                native.add(def to map)
            }
        }
        return SwitchCatalog(
            family = family,
            nativeTables = native,
            gasolineSlots = gas.sortedBy { it.mapSwitchIndex },
            ethanolSlots = eth.sortedBy { it.mapSwitchIndex }
        )
    }

    private fun discoverPfiShare(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
        avgTemp: Boolean
    ): SwitchCatalog {
        val gasRegex = if (avgTemp) PFI_AVG_GAS_REGEX else PFI_WARM_GAS_REGEX
        val ethRegex = if (avgTemp) PFI_AVG_ETH_REGEX else PFI_WARM_ETH_REGEX
        val native = mutableListOf<Pair<TableDefinition, Map3d>>()
        val gas = mutableListOf<SwitchSlot>()
        val eth = mutableListOf<SwitchSlot>()
        val seenAddrs = HashSet<Int>()

        for ((def, map) in maps) {
            if (def.zAxis.rowCount <= 1 || def.zAxis.columnCount <= 1) continue
            if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) continue
            val title = def.tableName.trim()
            val addr = def.zAxis.address

            if (
                !avgTemp &&
                (title.equals("PFI share normal op HOM warm", ignoreCase = true) ||
                    isBoschSymbol(title, "InjSys_facPrtnPfiGdiHomNrmWrm_GM")) &&
                native.isEmpty()
            ) {
                native.add(def to map)
                continue
            }
            if (
                avgTemp &&
                (title.equals("PFI share normal op HOM avg temp", ignoreCase = true) ||
                    isBoschSymbol(title, "InjSys_facPrtnPfiGdiHomNrm_GM") ||
                    isBoschSymbol(title, "InjSys_facPrtnPfiGdiHomNrmMid_GM")) &&
                native.isEmpty()
            ) {
                native.add(def to map)
                continue
            }

            gasRegex.matchEntire(title)?.let { m ->
                if (seenAddrs.add(addr)) {
                    gas.add(SwitchSlot(def, map, "Gasoline", m.groupValues[1].toInt(), if (avgTemp) "avg temp" else "warm"))
                }
                continue
            }
            ethRegex.matchEntire(title)?.let { m ->
                if (seenAddrs.add(addr)) {
                    eth.add(SwitchSlot(def, map, "Ethanol", m.groupValues[1].toInt(), if (avgTemp) "avg temp" else "warm"))
                }
                continue
            }
        }
        return SwitchCatalog(
            family = family,
            nativeTables = native,
            gasolineSlots = gas.sortedBy { it.mapSwitchIndex },
            ethanolSlots = eth.sortedBy { it.mapSwitchIndex }
        )
    }

    private fun discoverKfzwMain(maps: List<Pair<TableDefinition, Map3d>>): SwitchCatalog {
        val native = mutableListOf<Pair<TableDefinition, Map3d>>()
        val gas = mutableListOf<SwitchSlot>()
        val eth = mutableListOf<SwitchSlot>()
        val seenAddrs = HashSet<Int>()

        for ((def, map) in maps) {
            if (map.xAxis.isEmpty() || map.yAxis.isEmpty() || map.zAxis.isEmpty()) continue
            val m = KFZW_MAIN_REGEX.find(def.tableName)
            if (m != null) {
                if (!seenAddrs.add(def.zAxis.address)) continue
                val fuel = m.groupValues[1]
                val slot = m.groupValues[2].toIntOrNull() ?: 0
                if (fuel.equals("Ethanol", ignoreCase = true)) {
                    eth.add(SwitchSlot(def, map, "Ethanol", slot, "MAIN"))
                } else {
                    gas.add(SwitchSlot(def, map, "Gasoline", slot, "MAIN"))
                }
            } else {
                val title = def.tableName.trim()
                val isNativeMain = (
                    title.contains("ex cam control/std valve lift (MAIN)", ignoreCase = true) ||
                        isBoschSymbol(title, "KFZW") ||
                        isBoschSymbol(title, "IgCtl_agGDIout_GM[0]") ||
                        isBoschSymbol(title, "IgCtl_agGDIout_GM_0_") ||
                        isBoschSymbol(title, "IgCtl_agGDIPFIOut_GM[0]") ||
                        isBoschSymbol(title, "IgCtl_agGDIPFIOut_GM_0_")
                    ) &&
                    !title.contains("Gasoline", ignoreCase = true) &&
                    !title.contains("Ethanol", ignoreCase = true)
                if (isNativeMain && seenAddrs.add(def.zAxis.address)) {
                    native.add(def to map)
                }
            }
        }
        return SwitchCatalog(
            family = CalibrationMapFamily.KFZW_MAIN,
            nativeTables = native,
            gasolineSlots = gas.sortedBy { it.mapSwitchIndex },
            ethanolSlots = eth.sortedBy { it.mapSwitchIndex }
        )
    }

    private fun discoverRkw(maps: List<Pair<TableDefinition, Map3d>>): SwitchCatalog {
        val native = mutableListOf<Pair<TableDefinition, Map3d>>()
        val gas = mutableListOf<SwitchSlot>()
        val eth = mutableListOf<SwitchSlot>()
        for ((def, map) in maps) {
            val meta = RkwTableMetadata.parse(def.tableName, def.tableDescription) ?: continue
            if (!meta.isMapSwitch) {
                native.add(def to map)
            } else {
                val hoLabel = if (meta.hoVariant > 0) "HO${meta.hoVariant}" else ""
                when (meta.fuelType) {
                    RkwTableMetadata.FuelType.ETHANOL ->
                        eth.add(SwitchSlot(def, map, "Ethanol", meta.mapSwitchIndex.coerceAtLeast(0), hoLabel))
                    RkwTableMetadata.FuelType.GASOLINE ->
                        gas.add(SwitchSlot(def, map, "Gasoline", meta.mapSwitchIndex.coerceAtLeast(0), hoLabel))
                    RkwTableMetadata.FuelType.UNKNOWN ->
                        native.add(def to map)
                }
            }
        }
        return SwitchCatalog(
            family = CalibrationMapFamily.RKW_TRIM,
            nativeTables = native,
            gasolineSlots = gas.sortedWith(compareBy<SwitchSlot> { it.mapSwitchIndex }.thenBy { it.variantLabel }),
            ethanolSlots = eth.sortedWith(compareBy<SwitchSlot> { it.mapSwitchIndex }.thenBy { it.variantLabel })
        )
    }
}
