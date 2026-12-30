package ecu.med17

import domain.model.simulator.coverage.SourcedMapCatalog
import domain.model.simulator.coverage.SimulatorInput
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.boostrequest.Ds1Fuel
import domain.model.fueltrim.RkwTableMetadata
import domain.model.lambdatarget.LambdaTargetKey
import domain.model.lambdatarget.LambdaTargetMode
import domain.model.lambdatarget.LambdaTargetTable
import domain.model.med17.rows.FlapPosition
import domain.model.med17.rows.ValveLift
import domain.port.CalibrationMapSlot
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.api.MapWriteTargetPolicy.SwitchCatalog
import java.util.Locale

/**
 * Authoritative map catalog & DS1 snapshot resolver for Bosch MED17.x.
 */
object Med17MapCatalog : EcuMapCatalog, SourcedMapCatalog {

    private val indexedFuel = Regex("""\b(Gasoline|Ethanol)\s+(\d+)\b""", RegexOption.IGNORE_CASE)
    private val DS1_SWITCH_REGEX = Regex("""^(Gasoline|Ethanol)\s+(\d+)$""", RegexOption.IGNORE_CASE)

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("KRKATE (Port)", CalibrationMapSlot.KRKTE_PFI),
        MapSlot("KRKATE (Direct)", CalibrationMapSlot.KRKTE_GDI),
        MapSlot("TVUB (Port)", CalibrationMapSlot.TVUB_PFI),
        MapSlot("KFMIOP", CalibrationMapSlot.KFMIOP),
        MapSlot("KFMIRL", CalibrationMapSlot.KFMIRL),
        MapSlot("KFZWOP", CalibrationMapSlot.KFZWOP),
        MapSlot("KFZW", CalibrationMapSlot.KFZW),
        MapSlot("KFLDRL", CalibrationMapSlot.KFLDRL),
        MapSlot("KFLDIMX", CalibrationMapSlot.KFLDIMX),
        MapSlot("KFLDIOPU", CalibrationMapSlot.KFLDIOPU),
        MapSlot("KFLDRQ0", CalibrationMapSlot.KFLDRQ0),
        MapSlot("KFLDRQ1", CalibrationMapSlot.KFLDRQ1),
        MapSlot("KFLDRQ2", CalibrationMapSlot.KFLDRQ2),
        MapSlot(
            title = "rk_w (Fuel Trim)",
            slot = CalibrationMapSlot.RKW,
            recommendedPredicate = { def ->
                RkwTableMetadata.parse(def.tableName, def.tableDescription)?.isMapSwitch == true
            }
        )
    )

    override val agentKeyMapNames: List<String> = listOf(
        "KFMIOP", "KFMIRL", "KFZW", "KFZWOP", "PFI_SPLIT_WARM", "KRKTE", "KFLDRL", "KFLDIMX"
    )

    override fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps =
        resolveSnapshotExtras(ctx, useSwitchTables = true)

    override fun resolveWithSources(
        ctx: SnapshotResolutionContext
    ): Pair<PlatformSnapshotMaps, Map<SimulatorInput, Pair<TableDefinition, Map3d>>> {
        val sources = mutableMapOf<SimulatorInput, Pair<TableDefinition, Map3d>>()
        return resolveSnapshotExtras(ctx, useSwitchTables = true, sources = sources) to sources
    }

    internal fun resolveSnapshotExtras(
        ctx: SnapshotResolutionContext,
        useSwitchTables: Boolean,
        /** Filled with the definition each fuel constant came from, where it is one of the loaded ones. */
        sources: MutableMap<SimulatorInput, Pair<TableDefinition, Map3d>>? = null
    ): PlatformSnapshotMaps {
        val sw = ctx.ds1MapSwitchLabel
        val klmdmxnmot = ctx.symbol("KLMDMXNMOT")
        val kfmdrlmxnmot = ctx.symbol("KFMDRLMXNMOT", "KFMDMAXNMOTS", require2d = true)
        val kfrlxtsrn = ctx.symbol("KFRLXTSRN", require2d = true, preferNameContains = sw)
        val kfvntuxs = ctx.symbol("KFVNTUXS", require2d = true, preferNameContains = sw)
        val kfvvtvatu = ctx.symbol("KFVVTVATU", require2d = true, preferNameContains = sw)
        val pvdsrxabs = ctx.scalar(ctx.symbol("PVDSRXABS", requireScalar = true))
        val mdnorm = ctx.scalar(ctx.symbol("MDNORM", requireScalar = true))
        // The normal program's map at higher vehicle speed, in either automatic variant (FR:2027028-2027050,
        // FR:2027097-2027164). `[0]` is the body-style copy every definition lists (FR:1748511-1748536).
        val fullPedal = ctx.symbolPair("AccPed_trqEng1_MAP[0]", require2d = true)
            ?: ctx.symbolPair("AccPed_trqEng1_MAP", require2d = true)
        fullPedal?.let { sources?.put(SimulatorInput.ACCPED_FULL_PEDAL, it) }
        val ds1BoostTarget = if (useSwitchTables) ctx.symbol("DS1_BoostTarget", "BstCtl_pTgt", preferNameContains = sw) else null
        val imxAmbOffset = ctx.symbol("BstCtl_rIntglLimAmbT_M", require2d = true)

        fun switched(family: CalibrationMapFamily): Map3d? =
            if (useSwitchTables) resolveDs1SwitchedMap(family, ctx, sw) else null

        val pfiSplitWarm = switched(CalibrationMapFamily.PFI_SHARE_WARM)
            ?: ctx.byProfile("PFI_SPLIT_WARM")
            ?: ctx.name2d("InjSys_facPrtnPfiGdiHomNrmWrm_GM", "PFI share normal op HOM warm")
        val rkw = switched(CalibrationMapFamily.RKW_TRIM)
            ?: ctx.bySlot(CalibrationMapSlot.RKW)?.second
            ?: ctx.byProfile("RKW")
            ?: ctx.name2d("InjSys_RelMCorHom1_MAP", "RKW")
        val kflbts = simulatedLambdaTarget(ctx.mapList, useSwitchTables && ctx.ds1SwitchTables, sw)?.let {
            sources?.put(SimulatorInput.KFLBTS, it.definition to it.map)
            it.map
        }
        val kfzw = switched(CalibrationMapFamily.KFZW_MAIN)
            ?: ctx.bySlot(CalibrationMapSlot.KFZW)?.second
            ?: ctx.byProfile("KFZW")
            ?: ctx.name2d(
                "KFZW",
                "IgCtl_agGDIout_GM[0]",
                "IgCtl_agGDIout_GM_0_",
                "IgCtl_agGDIPFIOut_GM[0]",
                "IgCtl_agGDIPFIOut_GM_0_",
            )
        val isDefaultGas0 = sw.trim().equals("Gasoline 0", ignoreCase = true)
        fun isNativeUnswitched(def: data.parser.xdf.TableDefinition): Boolean =
            !def.tableName.contains("Gasoline", ignoreCase = true) &&
                !def.tableName.contains("Ethanol", ignoreCase = true) &&
                !def.tableDescription.contains("Gasoline", ignoreCase = true) &&
                !def.tableDescription.contains("Ethanol", ignoreCase = true)
        val slotKrktePfi = if (isDefaultGas0 && isSwitchBankUniform(CalibrationMapFamily.KRKATE_PFI, ctx)) {
            ctx.bySlot(CalibrationMapSlot.KRKTE_PFI)
                ?.takeIf { (def, _) -> isNativeUnswitched(def) }
                ?.let { (_, m) -> ctx.scalar(m) }
        } else null
        val slotKrkteGdi = if (isDefaultGas0 && isSwitchBankUniform(CalibrationMapFamily.KRKATE_GDI, ctx)) {
            ctx.bySlot(CalibrationMapSlot.KRKTE_GDI)
                ?.takeIf { (def, _) -> isNativeUnswitched(def) }
                ?.let { (_, m) -> ctx.scalar(m) }
        } else null
        fun fuelConstant(input: SimulatorInput, map: Map3d?): Double? {
            ctx.mapList.firstOrNull { it.second === map }?.let { sources?.put(input, it) }
            return ctx.scalar(map)
        }
        val krktePfi = fuelConstant(
            SimulatorInput.KRKTE_PFI,
            switched(CalibrationMapFamily.KRKATE_PFI)
                ?: ctx.bySlot(CalibrationMapSlot.KRKTE_PFI)?.second
                ?: ctx.byProfile("KRKTE_PFI")
                ?: ctx.symbol("KRKATEPFI", requireScalar = true, preferNameContains = sw)
        )
        val krkteGdi = fuelConstant(
            SimulatorInput.KRKTE_GDI,
            switched(CalibrationMapFamily.KRKATE_GDI)
                ?: ctx.bySlot(CalibrationMapSlot.KRKTE_GDI)?.second
                ?: ctx.byProfile("KRKTE_GDI")
                ?: ctx.symbol("KRKATE", requireScalar = true, preferNameContains = sw)
        )

        return PlatformSnapshotMaps(
            klmdmxnmot = klmdmxnmot,
            kfmdrlmxnmot = kfmdrlmxnmot,
            kfrlxtsrn = kfrlxtsrn,
            kfvntuxs = kfvntuxs,
            kfvvtvatu = kfvvtvatu,
            pvdsrxabs = pvdsrxabs,
            mdnorm = mdnorm,
            fullPedalMap = fullPedal?.second,
            ds1BoostTarget = ds1BoostTarget,
            imxAmbOffset = imxAmbOffset,
            pfiSplitWarm = pfiSplitWarm,
            rkw = rkw,
            kflbts = kflbts,
            kfzw = kfzw,
            krkte = krkteGdi ?: krktePfi,
            krktePfi = krktePfi,
            krkteGdi = krkteGdi,
            slotKrktePfi = slotKrktePfi,
            slotKrkteGdi = slotKrkteGdi
        )
    }

    /**
     * The table of the Lambda Target page a simulated pull runs in: the selected switch and fuel, or, without switch
     * tables, the base state (flap closed, first valve lift). Null where the page has no table for it either.
     */
    private fun simulatedLambdaTarget(
        mapList: List<Pair<TableDefinition, Map3d>>,
        switches: Boolean,
        switchLabel: String
    ): LambdaTargetTable? {
        val targets = Med17LambdaTargetResolver(allowSwitches = switches).targetTables(mapList, switches)
        val key = if (targets.mode == LambdaTargetMode.MED17_DS1) {
            val fuel = if (switchLabel.contains("ethanol", ignoreCase = true)) Ds1Fuel.ETHANOL else Ds1Fuel.GASOLINE
            val slot = DS1_SWITCH_REGEX.matchEntire(switchLabel.trim())?.groupValues?.get(2)?.toIntOrNull() ?: 0
            LambdaTargetKey.Med17Switch(fuel, slot)
        } else LambdaTargetKey.Med17Stock(FlapPosition.CLOSED, ValveLift.FIRST)
        return targets.tables[key]
    }

    /**
     * Resolves the active DS1 map-switch table/scalar for [family] matching [switchLabel]
     * (e.g. `"Gasoline 0"`, `"Ethanol 2"`) using the single authoritative [Ds1MapWriteTargetPolicy]
     * discovery catalog across both DAZA (`404A/E/G/J`) and DNWA (`404H/L`) XDFs.
     */
    private fun resolveDs1SwitchedMap(
        family: CalibrationMapFamily,
        ctx: SnapshotResolutionContext,
        switchLabel: String
    ): Map3d? {
        val catalog = Ds1MapWriteTargetPolicy.discoverTargets(family, ctx.mapList)
        if (!catalog.hasSwitchSlots) return null
        return resolveFromCatalog(family, catalog, switchLabel)
    }

    /**
     * Returns `true` when [family] has no DS1 switch slots or every discovered Gasoline/Ethanol
     * switch slot holds the exact same scalar value (as on stock BINs where DS1 flex-fuel /
     * multi-map slots have not been diverged). When any Gasoline/Ethanol slot diverges, DS1
     * switch slots are actively tuned and unused native scalars must never override them.
     */
    private fun isSwitchBankUniform(
        family: CalibrationMapFamily,
        ctx: SnapshotResolutionContext
    ): Boolean = isSwitchBankUniformMaps(family, ctx.mapList)

    private fun isSwitchBankUniformMaps(
        family: CalibrationMapFamily,
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Boolean {
        val catalog = Ds1MapWriteTargetPolicy.discoverTargets(family, mapList)
        if (!catalog.hasSwitchSlots) return true
        val values = (catalog.gasolineSlots + catalog.ethanolSlots)
            .mapNotNull { slot ->
                slot.map.zAxis.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() }
            }
        if (values.size <= 1) return true
        val first = values.first()
        return values.all { kotlin.math.abs(it - first) < 1e-6 }
    }

    override fun hasActiveMapSwitchCalibration(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Boolean {
        if (mapList.isEmpty()) return false
        if (!isSwitchBankUniformMaps(CalibrationMapFamily.KRKATE_PFI, mapList)) return true
        if (!isSwitchBankUniformMaps(CalibrationMapFamily.KRKATE_GDI, mapList)) return true
        if (hasDivergedNonDefault2dSwitchSlots(CalibrationMapFamily.KFZW_MAIN, mapList)) return true
        val lambdaSlots = btsCandidates(mapList).filter { (definition, _) -> switchOf(definition) != null }
            .groupBy { (definition, _) -> switchOf(definition)?.lowercase(Locale.ROOT) }
            .values.mapNotNull { preferredLambdaView(it)?.second }
        val first = lambdaSlots.firstOrNull() ?: return false
        return lambdaSlots.drop(1).any { it != first }
    }

    /**
     * Checks whether non-default DS1 switch slots (`Gasoline 1..9` and `Ethanol 0..9`) contain
     * distinct 2D table data (catching pump-gas multi-map DS1 tunes whose `KRKATE` is uniform
     * while single-slot native/`Gasoline 0` edits on OEM stock BINs remain uniform across `1..9`).
     */
    private fun hasDivergedNonDefault2dSwitchSlots(
        family: CalibrationMapFamily,
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Boolean {
        val catalog = Ds1MapWriteTargetPolicy.discoverTargets(family, mapList)
        val nonGas0 = catalog.gasolineSlots.filter { it.mapSwitchIndex != 0 } + catalog.ethanolSlots
        if (nonGas0.size <= 1) return false
        val firstZ = nonGas0.first().map.zAxis
        return nonGas0.drop(1).any { slot -> !sameZGrid(firstZ, slot.map.zAxis) }
    }

    private fun sameZGrid(a: Array<Array<Double>>, b: Array<Array<Double>>): Boolean {
        if (a.size != b.size) return false
        for (r in a.indices) {
            val ra = a[r]
            val rb = b[r]
            if (ra.size != rb.size) return false
            for (c in ra.indices) {
                val va = ra[c]
                val vb = rb[c]
                if (va.isFinite() != vb.isFinite()) return false
                if (va.isFinite() && kotlin.math.abs(va - vb) > 1e-4) return false
            }
        }
        return true
    }

    private fun resolveFromCatalog(
        family: CalibrationMapFamily,
        catalog: SwitchCatalog,
        switchLabel: String
    ): Map3d? = resolveFromCatalogPair(family, catalog, switchLabel)?.second

    private fun resolveFromCatalogPair(
        family: CalibrationMapFamily,
        catalog: SwitchCatalog,
        switchLabel: String
    ): Pair<TableDefinition, Map3d>? {
        val match = DS1_SWITCH_REGEX.matchEntire(switchLabel.trim())
        val isEthanol = match?.groupValues?.get(1)?.equals("Ethanol", ignoreCase = true)
            ?: switchLabel.contains("ethanol", ignoreCase = true)
        val idx = match?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val slots = if (isEthanol) catalog.ethanolSlots else catalog.gasolineSlots
        val matchingIdx = slots.filter { it.mapSwitchIndex == idx }
        if (matchingIdx.isEmpty()) return null
        if (family == CalibrationMapFamily.RKW_TRIM) {
            matchingIdx.firstOrNull { it.variantLabel.equals("HO1", ignoreCase = true) }
                ?.let { return it.definition to it.map }
        }
        return matchingIdx.first().let { it.definition to it.map }
    }

    override fun resolveCanonicalMap(
        name: String,
        mapList: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean
    ): Pair<TableDefinition, Map3d>? {
        fun is2d(m: Map3d): Boolean = m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
        fun descStartsWithToken(d: TableDefinition, sym: String): Boolean {
            val td = d.tableDescription.trim()
            return td.equals(sym, ignoreCase = true) ||
                td.startsWith("$sym ", ignoreCase = true) ||
                td.startsWith("$sym[", ignoreCase = true) ||
                td.startsWith("$sym(", ignoreCase = true)
        }
        fun resolveFamily(family: CalibrationMapFamily): Pair<TableDefinition, Map3d>? {
            val catalog = Ds1MapWriteTargetPolicy.discoverTargets(family, mapList)
            if (catalog.hasSwitchSlots) {
                resolveFromCatalogPair(family, catalog, "Gasoline 0")?.let { return it }
                val fallbackSlots = catalog.gasolineSlots.ifEmpty { catalog.ethanolSlots }
                if (family == CalibrationMapFamily.RKW_TRIM) {
                    fallbackSlots.firstOrNull { it.variantLabel.equals("HO1", ignoreCase = true) }
                        ?.let { return it.definition to it.map }
                }
                fallbackSlots.firstOrNull()?.let { return it.definition to it.map }
            }
            if (family == CalibrationMapFamily.RKW_TRIM) {
                catalog.nativeTables.firstOrNull { (d, _) ->
                    d.tableName.contains("HO1", ignoreCase = true) ||
                        d.tableDescription.contains("Hom1", ignoreCase = true)
                }?.let { return it }
            }
            return catalog.nativeTables.firstOrNull()
        }

        return when (name.trim().uppercase(Locale.ROOT)) {
            "KFZW", "KFZW_MAIN" -> resolveFamily(CalibrationMapFamily.KFZW_MAIN)
                ?: mapList.firstOrNull { (d, m) ->
                    is2d(m) && (
                        d.tableName.equals("KFZW", ignoreCase = true) ||
                            d.tableName.equals("IgCtl_agGDIout_GM[0]", ignoreCase = true) ||
                            d.tableName.equals("IgCtl_agGDIout_GM_0_", ignoreCase = true) ||
                            d.tableName.equals("IgCtl_agGDIPFIOut_GM[0]", ignoreCase = true) ||
                            d.tableName.equals("IgCtl_agGDIPFIOut_GM_0_", ignoreCase = true) ||
                            descStartsWithToken(d, "KFZW") ||
                            d.tableDescription.contains("IgCtl_agGDIout_GM[0]", ignoreCase = true) ||
                            d.tableDescription.contains("IgCtl_agGDIout_GM_0_", ignoreCase = true) ||
                            d.tableDescription.contains("IgCtl_agGDIPFIOut_GM[0]", ignoreCase = true) ||
                            d.tableDescription.contains("IgCtl_agGDIPFIOut_GM_0_", ignoreCase = true)
                        )
                }
            // Match exact Opt model ref ignition / TrqMod_agOpt_GM before falling back to GDI-only
            // TrqMod_agOptGDI_GM (on dual-injection XDFs like 404E, "Opt model ref ignition BDE op"
            // mentioning TrqMod_agOptGDI_GM appears earlier in the file than primary "Opt model ref ignition")
            // and before any description fallback (so cam-correction KFDZWOHSPA never beats KFZWOP).
            "KFZWOP" -> mapList.firstOrNull { (d, m) ->
                is2d(m) && (
                    d.tableName.equals("KFZWOP", ignoreCase = true) ||
                        d.tableName.equals("Opt model ref ignition", ignoreCase = true) ||
                        d.tableName.equals("TrqMod_agOpt_GM", ignoreCase = true) ||
                        d.tableName.endsWith(".TrqMod_agOpt_GM", ignoreCase = true) ||
                        d.tableDescription.contains("TrqMod_agOpt_GM", ignoreCase = true)
                    )
            } ?: mapList.firstOrNull { (d, m) ->
                is2d(m) && (
                    d.tableName.equals("TrqMod_agOptGDI_GM", ignoreCase = true) ||
                        d.tableName.endsWith(".TrqMod_agOptGDI_GM", ignoreCase = true) ||
                        d.tableDescription.contains("TrqMod_agOptGDI_GM", ignoreCase = true)
                    )
            } ?: mapList.firstOrNull { (d, m) -> is2d(m) && descStartsWithToken(d, "KFZWOP") }
            "KRKTE", "KRKATE", "KRKTE_GDI", "KRKATE_GDI" -> resolveFamily(CalibrationMapFamily.KRKATE_GDI)
            "KRKTE_PFI", "KRKATE_PFI", "KRKATEPFI" -> resolveFamily(CalibrationMapFamily.KRKATE_PFI)
            "RKW", "RK_W", "RKW_TRIM" -> resolveFamily(CalibrationMapFamily.RKW_TRIM)
            "PFI_SPLIT_WARM", "PFI_SHARE_WARM" -> resolveFamily(CalibrationMapFamily.PFI_SHARE_WARM)
            "KFMIOP", "KFLMIOP" -> mapList.firstOrNull { (d, m) ->
                is2d(m) && (
                    d.tableName.equals("KFMIOP", ignoreCase = true) ||
                        d.tableName.equals("KFLMIOP", ignoreCase = true) ||
                        d.tableName.equals("Opt eng tq", ignoreCase = true) ||
                        descStartsWithToken(d, "KFMIOP") ||
                        descStartsWithToken(d, "KFLMIOP")
                    )
            }
            "KFMIRL", "KFLMIRL" -> mapList.firstOrNull { (d, m) ->
                is2d(m) && (
                    d.tableName.equals("KFMIRL", ignoreCase = true) ||
                        d.tableName.equals("KFLMIRL", ignoreCase = true) ||
                        d.tableName.equals("Tgt filling", ignoreCase = true) ||
                        descStartsWithToken(d, "KFMIRL") ||
                        descStartsWithToken(d, "KFLMIRL")
                    )
            }
            "KFLBTS" -> resolveMed17KflbtsPair(mapList, "Gasoline 0")
            else -> null
        }
    }

    private fun switchOf(definition: TableDefinition): String? =
        (indexedFuel.find(definition.tableName) ?: indexedFuel.find(definition.tableDescription))?.let {
            "${it.groupValues[1]} ${it.groupValues[2].toIntOrNull() ?: return null}"
        }

    private fun btsCandidates(mapList: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> =
        mapList.filter { (d, m) ->
            val desc = d.tableDescription.trim().lowercase(Locale.ROOT)
            val isAxis = desc == "x axis" || desc == "y axis"
            val isCw = d.tableName.lowercase(Locale.ROOT).let {
                it.contains("code word") || it.contains("codeword") || it.startsWith("cw")
            }
            !isCw && !isAxis && m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                (listOf(d.tableName, d.tableDescription).any {
                    it.startsWith("KFLBTS", ignoreCase = true) || it.startsWith("LAMBTS", ignoreCase = true) ||
                        it.contains("[KFLBTS]", ignoreCase = true) || it.contains("(KFLBTS)", ignoreCase = true)
                })
        }

    private fun preferredLambdaView(candidates: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? =
        candidates.firstOrNull { (d, m) ->
            !d.tableName.contains("afr", ignoreCase = true) && !d.zAxis.unit.contains("afr", ignoreCase = true) &&
                m.zAxis.all { row -> row.all { !it.isFinite() || it <= 5.0 } }
        } ?: candidates.firstOrNull()

    private fun resolveMed17KflbtsPair(
        mapList: List<Pair<TableDefinition, Map3d>>,
        switchLabel: String
    ): Pair<TableDefinition, Map3d>? {
        val candidates = btsCandidates(mapList)
        val selected = candidates.filter { (d, _) -> switchOf(d).equals(switchLabel, ignoreCase = true) }
        val native = candidates.filter { (d, _) -> switchOf(d) == null }
        return preferredLambdaView(selected.ifEmpty { native })
    }
}
