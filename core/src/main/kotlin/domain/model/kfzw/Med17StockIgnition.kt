package domain.model.kfzw

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.rows.CamPosition
import domain.model.med17.rows.FlapPosition
import domain.model.med17.rows.Med17LogRow
import domain.model.med17.rows.Med17RowWeights
import domain.model.med17.rows.StockBaseMap
import domain.model.med17.rows.ValveLift
import domain.model.sharedaxis.AxisFamilies
import domain.model.sharedaxis.AxisMapSource
import domain.model.simulator.plant.EngineLogSample
import ecu.api.MapWriteTargetPolicy
import kotlin.math.abs

/** One base ignition map of a stock file: an injection-mode or market copy of [state]'s map. */
data class StockIgnitionMap(
    val state: StockBaseMap,
    val definition: TableDefinition,
    /** The map as the open file holds it. */
    val map: Map3d,
    /** The Bosch symbol, with the market index of its copy. */
    val name: String,
    /** The listed map this one was found in the file as a copy of; null where a definition lists it. */
    val copyOf: TableDefinition? = null,
)

/** The stock base ignition maps the car's definitions and the open file hold. */
data class StockIgnitionMaps(
    val maps: List<StockIgnitionMap>,
    /** Market copies no definition lists and the file does not hold byte for byte like the listed map. */
    val missingCopies: Int = 0,
)

/** The knock of a set of logs against the stock base maps. */
data class StockKnock(
    val maps: StockIgnitionMaps,
    /** By the map's table address: the knock read on the rows that had a share in it. */
    val overlays: Map<Int, KfzwKnockOverlayResult>,
    /** States knocked in that no definition has a map for. */
    val missingStates: Int,
    /** The shares some knocking row did not have, so that both sides of them counted in full. */
    val missingShares: List<String>,
) {
    /** The maps that take knock. */
    val targets: List<StockIgnitionMap>
        get() = maps.maps.filter { (overlays[it.definition.zAxis.address]?.affectedCellCount ?: 0) > 0 }

    /** What is not there to write, in a few words. Null when nothing is missing. */
    val missingLine: String?
        get() = listOfNotNull(
            missingStates.takeIf { it > 0 }?.let { "$it knocked ignition ${if (it == 1) "state is" else "states are"} not in this definition" },
            maps.missingCopies.takeIf { it > 0 }?.let { "$it market ${if (it == 1) "copy" else "copies"} left as ${if (it == 1) "it is" else "they are"}" },
        ).joinToString(" · ").ifEmpty { null }

    /** Which shares the logs did not give, in a few words. Null when they gave all. */
    val sharesLine: String?
        get() = missingShares.takeIf { it.isNotEmpty() }
            ?.let { "No ${it.joinToString(", ")} share in the logs: counted in full." }
}

/**
 * The base ignition maps of a stock MED17 file (%ZWGRU): one for each corner of intake and exhaust cam at reference or
 * target, each again for the closed charge-motion flap, and all of it a second time for the special exhaust valve lift.
 * Maps with both cams at reference or both at target exist once per injection mode; both at target with the flap open
 * also three times, for the sales markets.
 *
 * Which table stands at which cam position follows the block diagrams `ZW_NWS_DEF` and `ZW_NWS_SP` (Funktionsrahmen
 * MED17.1.62 text export, lines 1304324-1304411 and 1304497-1304585), not the parameter table's captions
 * (lines 1304895-1305082), which name the exhaust cam alone for the maps with both cams at target.
 */
object Med17StockIgnition {

    /**
     * The stock maps of [tables], with the copies of [families]; null where this is not a stock base-map definition: DS1
     * has its own table for each map switch, and other families have no maps of these names.
     */
    fun discover(
        policy: MapWriteTargetPolicy,
        tables: List<Pair<TableDefinition, Map3d>>,
        families: AxisFamilies,
    ): StockIgnitionMaps? {
        if (policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, tables).hasSwitchSlots) return null
        val named = tables.mapNotNull { (def, map) -> named(def)?.let { Named(it, def, map) } }
        if (named.none { it.symbol.generic }) return null
        val listed = withFallbacks(named).toMutableList()
        val found = LinkedHashMap<Int, StockIgnitionMap>()
        for (original in listed.toList()) {
            val axes = listOfNotNull(original.definition.xAxis, original.definition.yAxis).filter { it.address != 0 }
            for (entry in axes.flatMap { families.on(it).maps }) {
                val address = entry.definition.zAxis.address
                if (listed.any { it.definition.zAxis.address == address } || address in found) continue
                when (val source = entry.source) {
                    is AxisMapSource.FoundCopy -> if (source.of.zAxis.address == original.definition.zAxis.address &&
                        same(entry.map, original.map)
                    ) {
                        // The file's two copies follow the listed map in order: the second and third market.
                        val market = found.values.count { it.copyOf == original.definition } + 1
                        found[address] = StockIgnitionMap(
                            original.symbol.state, entry.definition, entry.map,
                            original.symbol.copyName(market), copyOf = original.definition,
                        )
                    }
                    is AxisMapSource.Definition -> named(entry.definition)?.takeIf { it.state == original.symbol.state }
                        ?.let { listed += Named(it, entry.definition, entry.map) }
                    AxisMapSource.InUse -> Unit
                }
            }
        }
        val maps = listed.map { StockIgnitionMap(it.symbol.state, it.definition, it.map, it.symbol.text) } + found.values
        return StockIgnitionMaps(maps.distinctBy { it.definition.zAxis.address }, missingCopies(listed, found.values))
    }

    /** The knock of [samples] against [maps]: a row counts in full for every state it had a share in. */
    /**
     * The listed map that has to go unchanged into a write of [candidates] which holds only maps the definition in use
     * does not list: a stock file takes those in one batch with a listed map of their axis family. [listed] holds the
     * table addresses the definition lists. It is not one of the maps the knock changes, so no band counts it.
     */
    fun anchors(
        maps: StockIgnitionMaps,
        listed: Set<Int>,
        candidates: List<Pair<TableDefinition, Map3d>>,
    ): List<Pair<TableDefinition, Map3d>> {
        if (candidates.isEmpty() || candidates.any { it.first.zAxis.address in listed }) return emptyList()
        val addresses = candidates.mapTo(HashSet()) { it.first.zAxis.address }
        val states = maps.maps.filter { it.definition.zAxis.address in addresses }.mapTo(HashSet()) { it.state }
        return listOfNotNull(
            maps.maps.firstOrNull { it.state in states && it.definition.zAxis.address in listed }?.let { it.definition to it.map }
        )
    }

    fun knock(
        maps: StockIgnitionMaps,
        samples: List<EngineLogSample>,
        safetyMarginFactor: Double = 1.0,
        knockThresholdDeg: Double = KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG,
    ): StockKnock {
        val byState = HashMap<StockBaseMap, MutableList<EngineLogSample>>()
        val missingShares = LinkedHashSet<String>()
        val knocked = HashSet<StockBaseMap>()
        for (sample in samples) {
            if (!KfzwKnockOverlay.isEligible(sample)) continue
            val row = row(sample)
            val knocks = abs(sample.maxKnockRetardDeg) >= knockThresholdDeg
            if (knocks) {
                if (row.intakeCamFactor !in SHARE) missingShares += "intake cam"
                if (row.exhaustCamFactor !in SHARE) missingShares += "exhaust cam"
                if (row.flapFactor !in SHARE) missingShares += "flap"
                if (!(row.valveLiftState >= 0.0)) missingShares += "valve lift"
            }
            for ((state, share) in Med17RowWeights.stockShares(row)) {
                if (share <= 0.0) continue
                byState.getOrPut(state) { mutableListOf() } += sample
                if (knocks) knocked += state
            }
        }
        val overlays = maps.maps.mapNotNull { map ->
            val rows = byState[map.state] ?: return@mapNotNull null
            map.definition.zAxis.address to KfzwKnockOverlay.analyzeSamples(
                rows, map.map, knockThresholdDeg = knockThresholdDeg, safetyMarginFactor = safetyMarginFactor
            )
        }.toMap()
        val held = maps.maps.mapTo(HashSet()) { it.state }
        return StockKnock(maps, overlays, (knocked - held).size, missingShares.toList())
    }

    /**
     * The row [sample] ran on, with a cam or flap factor at the top of its channel read as 1. The discrete calculation
     * of fwnwe and fwnwa puts out 0.99609375 for what the text calls 1.0 (Funktionsrahmen MED17.1.62 text export,
     * lines 1857454-1857459 and 1857640-1857647), so that is the channel's range; flb_w is 16 bits wide.
     */
    fun row(sample: EngineLogSample): Med17LogRow {
        val row = Med17LogRow.of(sample)
        return row.copy(
            intakeCamFactor = atTop(row.intakeCamFactor, CAM_FACTOR_TOP),
            exhaustCamFactor = atTop(row.exhaustCamFactor, CAM_FACTOR_TOP),
            flapFactor = atTop(row.flapFactor, FLAP_FACTOR_TOP),
        )
    }

    private fun atTop(factor: Double, top: Double): Double =
        if (factor >= top - LOGGED_PRECISION && factor <= 1.0) 1.0 else factor

    private class Symbol(val state: StockBaseMap, val text: String, val market: Int?, val generic: Boolean) {
        /** Whether this map exists once per sales market. */
        val hasMarkets: Boolean get() = generic && state.intakeCam == CamPosition.TARGET &&
            state.exhaustCam == CamPosition.TARGET && state.flap == FlapPosition.OPEN

        val base: String get() = text.replace(MARKET, "")

        fun copyName(index: Int): String = "$base[$index]"
    }

    private class Named(val symbol: Symbol, val definition: TableDefinition, val map: Map3d)

    private fun missingCopies(listed: List<Named>, found: Collection<StockIgnitionMap>): Int =
        listed.filter { it.symbol.hasMarkets && it.symbol.market == 0 }.sumOf { first ->
            val others = listed.count { it.symbol.base.equals(first.symbol.base, ignoreCase = true) && it.symbol.market != 0 }
            val copies = found.count { it.copyOf == first.definition }
            (MARKETS - 1 - others - copies).coerceAtLeast(0)
        }

    /** The maps by their generic names stand in for the Bosch names with a `KFZW` prefix, and not beside them. */
    private fun withFallbacks(named: List<Named>): List<Named> {
        val generic = named.filter { it.symbol.generic }.mapTo(HashSet()) { it.symbol.state }
        return named.filterNot { it.symbol.text.uppercase() in FALLBACKS && it.symbol.state in generic }
            .distinctBy { it.definition.zAxis.address }
    }

    private fun named(definition: TableDefinition): Symbol? {
        if (definition.zAxis.rowCount <= 1 || definition.zAxis.columnCount <= 1) return null
        if (INDEXED_FUEL.containsMatchIn(definition.tableName) || INDEXED_FUEL.containsMatchIn(definition.tableDescription)) return null
        val tokens = definition.tableName.trim().split(SPACE) +
            definition.tableDescription.trim().split(SPACE).take(1)
        return tokens.firstNotNullOfOrNull { symbol(it.substringAfterLast('.')) }
    }

    private fun symbol(token: String): Symbol? {
        SINGLE[token.uppercase()]?.let { return Symbol(it, token, null, generic = false) }
        val match = GENERIC.matchEntire(token) ?: return null
        val kind = match.groupValues[2].uppercase()
        val mode = match.groupValues[1].uppercase()
        // "Basc" before "Out" names a mode; "Bas2" and "Basc" are the maps with both cams at reference.
        if (mode == "BASC" && !kind.startsWith("OUT")) return null
        val cam = if (kind.startsWith("OUT")) CamPosition.TARGET else CamPosition.REFERENCE
        val flap = if ("LBK" in kind) FlapPosition.CLOSED else FlapPosition.OPEN
        val lift = if (kind.endsWith("2")) ValveLift.SECOND else ValveLift.FIRST
        val market = match.groupValues[3].ifEmpty { match.groupValues[4] }.toIntOrNull()
        return Symbol(StockBaseMap(cam, cam, flap, lift), token, market, generic = true)
    }

    private fun same(a: Map3d, b: Map3d): Boolean =
        a.zAxis.size == b.zAxis.size && a.zAxis.indices.all { a.zAxis[it].contentEquals(b.zAxis[it]) }

    private fun single(intake: CamPosition, exhaust: CamPosition, flap: FlapPosition, lift: ValveLift) =
        StockBaseMap(intake, exhaust, flap, lift)

    private const val MARKETS = 3
    /** The greatest value fwnwe and fwnwa carry, one byte wide. */
    const val CAM_FACTOR_TOP = 255.0 / 256.0
    /** The greatest value flb_w carries, two bytes wide. */
    const val FLAP_FACTOR_TOP = 65535.0 / 65536.0
    /** A logger prints a factor to fewer places than it holds. */
    private const val LOGGED_PRECISION = 0.0001
    private val SHARE = 0.0..1.0
    private val SPACE = Regex("\\s+")
    private val MARKET = Regex("""(?:\[\d\]|_\d_)$""")
    private val INDEXED_FUEL = Regex("""\b(?:Gasoline|Ethanol)\s+[0-9]\b""", RegexOption.IGNORE_CASE)
    private val GENERIC = Regex(
        """IgCtl_ag(PFI|GDIPFI|GDI|Stgy|Basc)??(Basc|BascLBK|Bas2|BasLBK2|Out|OutLBK|Out2|OutLBK2)_GM(?:\[(\d)\]|_(\d)_)?""",
        RegexOption.IGNORE_CASE
    )

    private val FALLBACKS = setOf("KFZW", "KFZWLB1", "KFZW2OUT", "KFZWLB2OUT")

    private val SINGLE: Map<String, StockBaseMap> = run {
        val ref = CamPosition.REFERENCE
        val target = CamPosition.TARGET
        val open = FlapPosition.OPEN
        val closed = FlapPosition.CLOSED
        val first = ValveLift.FIRST
        val second = ValveLift.SECOND
        mapOf(
            "KFZW" to single(ref, ref, open, first),
            "KFZWLB1" to single(ref, ref, closed, first),
            "KFZW2" to single(target, ref, open, first),
            "KFZWLB2" to single(target, ref, closed, first),
            "KFZWOUT" to single(ref, target, open, first),
            "KFZWLB1OUT" to single(ref, target, closed, first),
            "KFZW2OUT" to single(target, target, open, first),
            "KFZWLB2OUT" to single(target, target, closed, first),
            "KFZW210" to single(target, ref, open, second),
            "KFZWLB2VS" to single(target, ref, closed, second),
            "KFZWOUT10" to single(ref, target, open, second),
            "KFZWLB1VSO" to single(ref, target, closed, second),
        )
    }
}
