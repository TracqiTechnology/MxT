package ecu.med9

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext
import java.util.Locale

/**
 * Authoritative map catalog & snapshot resolver for Bosch MED9.x.
 */
object Med9MapCatalog : EcuMapCatalog {

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("KRKTE", CalibrationMapSlot.KRKTE),
        MapSlot("KFMIOP", CalibrationMapSlot.KFMIOP),
        MapSlot("KFMIRL", CalibrationMapSlot.KFMIRL),
        MapSlot("KFZWOP", CalibrationMapSlot.KFZWOP),
        MapSlot("KFZW", CalibrationMapSlot.KFZW),
        MapSlot("KFVPDKSD", CalibrationMapSlot.KFVPDKSD),
        MapSlot("WDKUGDN", CalibrationMapSlot.WDKUGDN),
        MapSlot("KFWDKMSN", CalibrationMapSlot.KFWDKMSN),
        MapSlot("KFLDRL", CalibrationMapSlot.KFLDRL),
        MapSlot("KFLDIMX", CalibrationMapSlot.KFLDIMX),
        MapSlot("KFLDHBN", CalibrationMapSlot.KFLDHBN),
        MapSlot("KFLDIOPU", CalibrationMapSlot.KFLDIOPU),
        MapSlot("KFWTBR", CalibrationMapSlot.KFFWTBR),
        MapSlot("KFLDRQ0", CalibrationMapSlot.KFLDRQ0),
        MapSlot("KFLDRQ1", CalibrationMapSlot.KFLDRQ1),
        MapSlot("KFLDRQ2", CalibrationMapSlot.KFLDRQ2)
    )

    override val agentKeyMapNames: List<String> = listOf(
        "MLHFM", "KRKTE", "KFMIOP", "KFMIRL", "KFZW", "KFZWOP",
        "KFVPDKSD", "WDKUGDN", "KFLDRL", "KFLDIMX", "KFPBRK", "KFURL", "KFPRG", "LDRXN"
    )

    override fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps {
        val btsCandidates = ctx.mapList.filter { (d, m) ->
            !ctx.isCodewordOrSwitch(d) && !ctx.isAxisView(d) && m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                (d.tableName.startsWith("KFLBTS", ignoreCase = true) || d.tableDescription.startsWith("KFLBTS", ignoreCase = true))
        }
        val nonAfr = btsCandidates.filterNot { (d, m) ->
            d.tableName.contains("afr", ignoreCase = true) ||
                d.zAxis.unit.contains("afr", ignoreCase = true) ||
                (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 5.0
        }.ifEmpty { btsCandidates }
        val kflbts = nonAfr.firstOrNull()?.second ?: ctx.symbol("KFLBTS", require2d = true)
        val lamfa = resolveLamfa(ctx.mapList)?.second
        val kfzw = ctx.bySlot(CalibrationMapSlot.KFZW)?.second
            ?: ctx.byProfile("KFZW")
            ?: ctx.name2d("KFZW", "IgCtl_agGDIout_GM_0_")
        return PlatformSnapshotMaps(lamfa = lamfa, kflbts = kflbts, kfzw = kfzw, lamfaAuthoritative = true)
    }

    override fun normalizeOptimizerMaps(
        mapList: List<Pair<TableDefinition, Map3d>>,
        kfldimxPair: Pair<TableDefinition, Map3d>?,
        kfurlPair: Pair<TableDefinition, Map3d>?,
        kfldrq0Pair: Pair<TableDefinition, Map3d>?,
        kfldrq1Pair: Pair<TableDefinition, Map3d>?,
        kfldrq2Pair: Pair<TableDefinition, Map3d>?,
        hack5120: Boolean,
        selectedMaps: Map<String, data.project.MapAssignment>,
        autoDetect5120FromBin: Boolean,
        preferExplicitPairs: Boolean,
        kfldrlPair: Pair<TableDefinition, Map3d>?,
    ): EcuMapCatalog.OptimizerMapNormalization {
        fun isRpmOnX(map: Map3d): Boolean =
            map.xAxis.isNotEmpty() && map.yAxis.isNotEmpty() &&
                (map.xAxis.maxOrNull() ?: 0.0) > 2500.0 &&
                (map.xAxis.maxOrNull() ?: 0.0) > (map.yAxis.maxOrNull() ?: 0.0) * 1.5

        val resolvedDrlPair = if (preferExplicitPairs) {
            kfldrlPair
        } else {
            domain.model.calibration.MapSlotResolver.resolve(selectedMaps[domain.port.CalibrationMapSlot.KFLDRL.storageKey], mapList)
                ?: kfldrlPair
                ?: resolveCanonicalMap("KFLDRL", mapList, hack5120)
        }
        val drlTransposed = resolvedDrlPair != null && isRpmOnX(resolvedDrlPair.second)
        val imxTransposed = kfldimxPair != null && isRpmOnX(kfldimxPair.second)
        fun normPid(pair: Pair<TableDefinition, Map3d>?): EcuMapCatalog.NormalizedPidMap {
            if (pair == null) return EcuMapCatalog.NormalizedPidMap(null, null)
            val tr = isRpmOnX(pair.second)
            return EcuMapCatalog.NormalizedPidMap(
                pair = pair,
                forAnalysis = if (tr) Map3d.transpose(pair.second) else pair.second,
                writeDenormalize = { suggested -> if (tr) Map3d.transpose(suggested) else suggested },
                transposed = tr,
            )
        }
        return EcuMapCatalog.OptimizerMapNormalization(
            kfldrlPair = resolvedDrlPair,
            kfldrlForAnalysis = resolvedDrlPair?.second?.let { if (drlTransposed) Map3d.transpose(it) else it },
            kfldrlWriteDenormalize = { suggested -> if (drlTransposed) Map3d.transpose(suggested) else suggested },
            kfldrlTransposed = drlTransposed,
            kfldimxPair = kfldimxPair,
            kfldimxForAnalysis = kfldimxPair?.second?.let { if (imxTransposed) Map3d.transpose(it) else it },
            kfldimxWriteDenormalize = { suggested -> if (imxTransposed) Map3d.transpose(suggested) else suggested },
            kfldimxTransposed = imxTransposed,
            kfurlForAnalysis = kfurlPair?.second,
            kfldrq0 = normPid(kfldrq0Pair),
            kfldrq1 = normPid(kfldrq1Pair),
            kfldrq2 = normPid(kfldrq2Pair),
        )
    }

    override fun resolveCanonicalMap(
        name: String,
        mapList: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean
    ): Pair<TableDefinition, Map3d>? = when (name.trim().uppercase(Locale.ROOT)) {
        "LAMFA" -> resolveLamfa(mapList)
        "KRKTE", "KRKATE" -> resolveBySymbols(mapList, listOf("KRKTE", "KRKATE"), scalarOnly = true)
        "KFMIOP" -> resolveBySymbols(mapList, listOf("KFMIOP"), min2d = true, excludeTokens = listOf("KFMIOPS"))
        "KFMIRL" -> resolveBySymbols(mapList, listOf("KFMIRL"), min2d = true, excludeTokens = listOf("KFMIRLS"))
        "KFZW" -> resolveBySymbols(
            mapList,
            listOf("KFZW"),
            min2d = true,
            excludeTokens = listOf("KFZW2", "KFZWOP", "KFZWMN", "ZWMN", "KFZWMS", "KFDZW")
        )
        "KFZW2" -> resolveBySymbols(mapList, listOf("KFZW2"), min2d = true, excludeTokens = listOf("KFZWOP"))
        "KFZWOP" -> resolveBySymbols(mapList, listOf("KFZWOP"), min2d = true, excludeTokens = listOf("KFZWOP2"))
        "KFZWOP2" -> resolveBySymbols(mapList, listOf("KFZWOP2"), min2d = true)
        "LDRXN", "LDXRN" -> resolveBySymbols(mapList, listOf("LDRXN", "LDXRN"), excludeTokens = listOf("LDRXNZK"))
        "KFLDRL" -> resolveBySymbols(mapList, listOf("KFLDRL"), min2d = true)
        "KFLDIMX" -> resolveBySymbols(mapList, listOf("KFLDIMX"), min2d = true)
        "KFLDHBN" -> resolveBySymbols(mapList, listOf("KFLDHBN"), min2d = true)
        "KFLBTS" -> resolveBySymbols(mapList, listOf("KFLBTS"), min2d = true)
        "KFKHFM" -> resolveBySymbols(mapList, listOf("KFKHFM"), min2d = true)
        "KFVPDKSD", "KFVPDKLD" -> resolveBySymbols(mapList, listOf("KFVPDKSD", "KFVPDKLD"), min2d = true)
        "WDKUGDN" -> resolveBySymbols(mapList, listOf("WDKUGDN"))
        "MLHFM", "MSHFMTPH" -> resolveBySymbols(mapList, listOf("MLHFM", "MSHFMTPH"))
        else -> null
    }

    private fun resolveBySymbols(
        mapList: List<Pair<TableDefinition, Map3d>>,
        symbols: List<String>,
        scalarOnly: Boolean = false,
        min2d: Boolean = false,
        excludeTokens: List<String> = emptyList(),
    ): Pair<TableDefinition, Map3d>? {
        fun isAxisOrCw(d: TableDefinition): Boolean {
            val n = d.tableName.trim().lowercase(Locale.ROOT)
            val desc = d.tableDescription.trim().lowercase(Locale.ROOT)
            val isAxis = desc == "x axis" || desc == "y axis" || n.startsWith("axis:") || n.endsWith(" axis")
            val isCw = n.contains("code word") || n.contains("codeword") || n.startsWith("cw")
            return isAxis || isCw
        }
        fun isDisplayAlias(d: TableDefinition): Boolean {
            val text = "${d.tableName} ${d.zAxis.unit}".lowercase(Locale.ROOT)
            return text.contains(" in bar") || text.contains("(psi)") || text.contains(" afr")
        }
        for (sym in symbols) {
            val exactRe = Regex("""^${Regex.escape(sym)}$""", RegexOption.IGNORE_CASE)
            val primaryVarRe = Regex("""(?<![A-Za-z0-9_])${Regex.escape(sym)}(?:_0(?:_[A-Za-z0-9]+)?|_1_A)(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
            val parenRe = Regex("""\(\s*${Regex.escape(sym)}\s*\)""", RegexOption.IGNORE_CASE)
            val tokenRe = Regex("""(?<![A-Za-z0-9_])${Regex.escape(sym)}(?:_[0-9A-Za-z_]+)?(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)

            val cands = mapList.filter { (d, m) ->
                if (isAxisOrCw(d) || m.zAxis.isEmpty()) return@filter false
                val rows = m.zAxis.size
                val cols = m.zAxis.firstOrNull()?.size ?: 0
                if (scalarOnly && (rows > 1 || cols > 1)) return@filter false
                if (min2d && (rows < 2 || cols < 2)) return@filter false
                val combined = "${d.tableName} ${d.tableDescription}"
                if (excludeTokens.any { ex -> combined.contains(ex, ignoreCase = true) }) return@filter false
                tokenRe.containsMatchIn(d.tableName) || parenRe.containsMatchIn(d.tableName) ||
                    exactRe.matches(d.tableDescription.trim())
            }
            if (cands.isEmpty()) continue
            val pool = cands.filterNot { isDisplayAlias(it.first) }.ifEmpty { cands }
            return pool.firstOrNull { exactRe.matches(it.first.tableName.trim()) }
                ?: pool.firstOrNull { parenRe.containsMatchIn(it.first.tableName) }
                ?: pool.firstOrNull { primaryVarRe.containsMatchIn(it.first.tableName) }
                ?: pool.first()
        }
        return null
    }

    private val LAMFA_TOKEN_REGEX = Regex("""(?<![A-Za-z0-9_])LAMFA(?:_|\b)""", RegexOption.IGNORE_CASE)
    private val LAMFA_PRIMARY_TOKEN_REGEX = Regex("""(?<![A-Za-z0-9_])LAMFA(?:_0(?:_|\b)|\b)""", RegexOption.IGNORE_CASE)
    private val LAMFA_DESC_PREFIX_REGEX = Regex("""^\[?LAMFA(?:_|\b)""", RegexOption.IGNORE_CASE)
    private val NON_PRIMARY_LAMFA_NAME_REGEX = Regex(
        """(?<![A-Za-z0-9_])(?:[A-Za-z0-9_]+LAMFA[A-Za-z0-9_]*|LAMFA[A-Za-z0-9]+)""",
        RegexOption.IGNORE_CASE
    )

    private fun hasNonPrimaryLamfaName(tableName: String): Boolean {
        val nonPri = NON_PRIMARY_LAMFA_NAME_REGEX.find(tableName) ?: return false
        val pri = LAMFA_TOKEN_REGEX.find(tableName) ?: return true
        return nonPri.range.first <= pri.range.first
    }

    private fun resolveLamfa(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? {
        val cands = mapList.filter { (d, m) ->
            val n = d.tableName.trim().lowercase(Locale.ROOT)
            val desc = d.tableDescription.trim().lowercase(Locale.ROOT)
            val isAxis = desc == "x axis" || desc == "y axis" || n.startsWith("axis:") || n.endsWith(" axis")
            val isCw = n.contains("code word") || n.contains("codeword") || n.startsWith("cw")
            !isAxis && !isCw && !hasNonPrimaryLamfaName(d.tableName) &&
                m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 && (
                LAMFA_TOKEN_REGEX.containsMatchIn(d.tableName) ||
                    LAMFA_DESC_PREFIX_REGEX.containsMatchIn(d.tableDescription.trim())
                )
        }
        if (cands.isEmpty()) return null
        fun isErasedMed9Lamfa(m: Map3d): Boolean {
            val vals = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }
            if (vals.isEmpty()) return true
            val minZ = vals.min()
            val maxZ = vals.max()
            // Reject blank/zeroed (<0.50), out-of-range (>20.0), or constant Bosch 0xFF NOR flash (UBYTE*2/256 = 1.9921875)
            return maxZ < 0.50 || maxZ > 20.0 || (maxZ - minZ <= 1e-3 && minZ in 1.9..5.0)
        }
        val validCands = cands.filterNot { (_, m) -> isErasedMed9Lamfa(m) }
        if (validCands.isEmpty()) return null
        val nonAfr = validCands.filterNot { (d, m) ->
            val maxZ = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
            d.tableName.contains("afr", ignoreCase = true) ||
                d.zAxis.unit.contains("afr", ignoreCase = true) ||
                maxZ > 5.0
        }.ifEmpty { validCands }
        return nonAfr.firstOrNull { (d, _) -> d.tableName.trim().equals("LAMFA", ignoreCase = true) }
            ?: nonAfr.firstOrNull { (d, _) -> LAMFA_PRIMARY_TOKEN_REGEX.containsMatchIn(d.tableName) }
            ?: nonAfr.firstOrNull { (d, _) -> LAMFA_TOKEN_REGEX.containsMatchIn(d.tableName) }
            ?: nonAfr.firstOrNull { (d, _) -> d.tableDescription.trim().equals("LAMFA", ignoreCase = true) }
            ?: nonAfr.firstOrNull { (d, _) -> LAMFA_PRIMARY_TOKEN_REGEX.containsMatchIn(d.tableDescription) }
            ?: nonAfr.first()
    }
}
