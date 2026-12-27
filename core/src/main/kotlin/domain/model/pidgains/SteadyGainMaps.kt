package domain.model.pidgains

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import java.util.Locale
import kotlin.math.abs

/**
 * Steady-state oscillation run specification supplied by an ECU family's workflow descriptor.
 *
 * Citations:
 * - ME7 `me7/me7-raw.txt` 144468 (`T0 = 0.05 s`, `LDRQ0S`, `LDRQ1ST`, `UMDYLDR`)
 * - MED17 `med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt` 108931, 109521-109523 (`T0 = 0.05 s`, `LDRQ0ST`, `LDRQ1ST`, `KLUMDYLDRL`, `KLUMDYLDRR`)
 */
data class OscillationSpec(
    val steadyP: String,
    val steadyI: String,
    val limiters: List<String>,
    val sampleTimeSec: Double,
    val gainFactors: GainFactorSpec? = null
)

/**
 * Steady-state boost-controller maps needed to run and revert a Ziegler-Nichols oscillation test.
 *
 * Symbols resolved from [OscillationSpec] (handling exact names, `<SYM>_`/`<SYM> `/`[<SYM>]`,
 * MED17 `LDRPID <SYM>` prefixes, and ME7 dual-view 5120 definitions).
 */
data class SteadyGainMaps(
    val steadyP: Pair<TableDefinition, Map3d>?,
    val steadyI: Pair<TableDefinition, Map3d>?,
    val limiters: List<NamedMap>,
    val missingLimiterSymbols: List<String> = emptyList(),
    val expectedSteadyPSymbol: String? = null,
    val expectedSteadyISymbol: String? = null
) {
    data class NamedMap(val symbol: String, val table: Pair<TableDefinition, Map3d>)

    /** True when every map needed to write, recognise, and restore an oscillation run is present. */
    val isComplete: Boolean get() = missingReason == null

    /** First missing map symbol, or null when complete. */
    val missingSymbol: String?
        get() = when {
            steadyP == null -> expectedSteadyPSymbol ?: "LDRQ0S"
            steadyI == null -> expectedSteadyISymbol ?: "LDRQ1ST"
            missingLimiterSymbols.isNotEmpty() -> missingLimiterSymbols.first()
            limiters.isEmpty() -> "UMDYLDR"
            else -> null
        }

    /** Human-readable refusal when a required map is absent, or null when complete. */
    val missingReason: String? get() = missingSymbol?.let { "$it is not in this definition" }

    /** All resolved [TableDefinition]s needed to snapshot or re-read a parent revision. */
    val definitions: List<TableDefinition>
        get() = listOfNotNull(steadyP?.first, steadyI?.first) + limiters.map { it.table.first }

    /** True when `steadyI` has at least one finite non-zero cell. */
    fun hasNonZeroSteadyI(): Boolean {
        val map = steadyI?.second ?: return false
        return map.zAxis.any { row -> row.any { it.isFinite() && it != 0.0 } }
    }

    /** True when every cell in `steadyI` is finite zero. */
    fun isSteadyIZero(): Boolean {
        val map = steadyI?.second ?: return false
        return map.zAxis.isNotEmpty() && map.zAxis.all { row -> row.isNotEmpty() && row.all { it.isFinite() && it == 0.0 } }
    }

    /** True when every limiter map is present (no missing pair member) and every cell equals its encodable max. */
    fun areAllLimitersAtMax(encodableMax: (TableDefinition) -> Double?): Boolean {
        if (missingLimiterSymbols.isNotEmpty() || limiters.isEmpty()) return false
        return limiters.all { (_, table) ->
            val max = encodableMax(table.first) ?: return@all false
            if (!max.isFinite()) return@all false
            val z = table.second.zAxis
            z.isNotEmpty() && z.all { row ->
                row.isNotEmpty() && row.all { v -> v.isFinite() && abs(v - max) <= MAX_TOLERANCE }
            }
        }
    }

    /** True when this snapshot is in the oscillation-run configuration (steady I = 0 and all limiters at max). */
    fun looksLikeOscillationRun(encodableMax: (TableDefinition) -> Double?): Boolean =
        isComplete && isSteadyIZero() && areAllLimitersAtMax(encodableMax)

    /** Reads the uniform steady P gain (`Kkrit`) in real units (`pToReal` = 0.5 on 5120 with stock 0.05*X). */
    fun criticalGain(pToReal: Double = 1.0): Double? {
        val z = steadyP?.second?.zAxis ?: return null
        val first = z.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        val allEqual = z.all { row -> row.isNotEmpty() && row.all { it.isFinite() && abs(it - first) <= GAIN_TOLERANCE } }
        return if (allEqual) first * pToReal else null
    }

    companion object {
        private const val MAX_TOLERANCE = 1e-6
        private const val GAIN_TOLERANCE = 1e-6
        private val BOUNDARY_CHARS = charArrayOf('_', ' ', '-', ':', '\t')

        /**
         * Multiplier converting a displayed gain table value into real `%/100 hPa` units:
         * `0.5` on a 5120 car when the definition uses the stock equation (`slope > 0.035`), matching
         * `Me7MapCatalog.normalizePid2dMap`; `1.0` otherwise.
         */
        fun toRealScale(def: TableDefinition?, hack5120: Boolean): Double {
            if (!hack5120 || def == null) return 1.0
            val slope = Hack5120Mode.linearSlope(def.zAxis) ?: return 1.0
            return if (slope > 0.035) 0.5 else 1.0
        }

        /** Matches [symbol] as a standalone token or after an `LDRPID ` prefix, excluding launch-control variants. */
        fun matchesSymbol(def: TableDefinition, symbol: String): Boolean {
            if (Me7ProtectionMaps.isAxisOrPointerTable(def)) return false
            val upper = def.tableName.trim().uppercase(Locale.ROOT)
            val normalized = upper.removePrefix("LDRPID").trimStart()
            val candidates = listOfNotNull(
                upper,
                normalized.takeIf { it != upper },
                def.tableDescription.trim().takeWhile { !it.isWhitespace() }.uppercase(Locale.ROOT).takeIf { it.isNotEmpty() }
            )
            return candidates.any { token ->
                when {
                    token == symbol -> true
                    token == "[$symbol]" -> true
                    token.startsWith("[$symbol]") -> true
                    token.startsWith(symbol) && token.length > symbol.length ->
                        token[symbol.length] in BOUNDARY_CHARS
                    else -> false
                }
            }
        }

        fun resolve(
            tables: List<Pair<TableDefinition, Map3d>>,
            hack5120: Boolean = false,
            spec: OscillationSpec? = null
        ): SteadyGainMaps {
            fun find(symbol: String, scalarOnly: Boolean = false): Pair<TableDefinition, Map3d>? {
                val candidates = tables.filter { (def, map) ->
                    matchesSymbol(def, symbol) && map.zAxis.any { it.isNotEmpty() } &&
                        (!scalarOnly || map.zAxis.singleOrNull()?.singleOrNull() != null)
                }
                if (candidates.isEmpty()) return null
                if (candidates.size == 1) return candidates.single()
                return if (hack5120) {
                    candidates.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
                } else {
                    candidates.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 }
                }
            }

            fun findLimiter(symbol: String): Pair<TableDefinition, Map3d>? {
                val candidates = tables.filter { (def, map) ->
                    matchesSymbol(def, symbol) && map.zAxis.any { it.isNotEmpty() }
                }
                if (candidates.isEmpty()) return null
                if (candidates.size == 1) return candidates.single()
                val byDesc = if (hack5120) {
                    candidates.filter { (d, _) ->
                        d.tableDescription.contains("Divide by 2", ignoreCase = true) ||
                            d.tableDescription.contains("1/2") || d.tableName.contains("5120")
                    }
                } else {
                    candidates.filterNot { (d, _) ->
                        d.tableDescription.contains("Divide by 2", ignoreCase = true) ||
                            d.tableDescription.contains("1/2") || d.tableName.contains("5120")
                    }
                }
                val pool = if (byDesc.isNotEmpty() && byDesc.size < candidates.size) byDesc else candidates
                return if (pool.size == 1) pool.single()
                else if (hack5120) {
                    pool.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 }
                } else {
                    pool.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
                }
            }

            val steadyP = when {
                spec != null -> {
                    val fromMe7 = if (spec.steadyP == "LDRQ0S") Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRQ0S, hack5120) else null
                    fromMe7 ?: find(spec.steadyP)
                }
                else -> Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRQ0S, hack5120)
                    ?: find("LDRQ0S", scalarOnly = true)
                    ?: find("LDRQ0ST")
            }
            // ME7 Funktionsrahmen writes LDRSTQ1 in the formula (144467) and LDRQ1ST in the parameter list (143483).
            val steadyI = when {
                spec != null -> {
                    val fromMe7 = if (spec.steadyI == "LDRQ1ST") Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRQ1ST, hack5120) else null
                    fromMe7 ?: find(spec.steadyI) ?: if (spec.steadyI == "LDRQ1ST") find("LDRSTQ1") else null
                }
                else -> Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRQ1ST, hack5120)
                    ?: find("LDRQ1ST")
                    ?: find("LDRSTQ1")
            }

            val (limiters, missingLimiters) = if (spec != null) {
                val found = mutableListOf<NamedMap>()
                val missing = mutableListOf<String>()
                for (symbol in spec.limiters) {
                    val table = findLimiter(symbol)
                    if (table != null) found += NamedMap(symbol, table)
                    else missing += symbol
                }
                found to missing
            } else {
                val left = findLimiter("KLUMDYLDRL")
                val right = findLimiter("KLUMDYLDRR")
                when {
                    left != null && right != null -> listOf(
                        NamedMap("KLUMDYLDRL", left),
                        NamedMap("KLUMDYLDRR", right)
                    ) to emptyList()
                    left != null -> listOf(NamedMap("KLUMDYLDRL", left)) to listOf("KLUMDYLDRR")
                    right != null -> listOf(NamedMap("KLUMDYLDRR", right)) to listOf("KLUMDYLDRL")
                    else -> {
                        val single = findLimiter("UMDYLDR")
                        if (single != null) listOf(NamedMap("UMDYLDR", single)) to emptyList()
                        else emptyList<NamedMap>() to listOf("UMDYLDR")
                    }
                }
            }
            return SteadyGainMaps(
                steadyP = steadyP,
                steadyI = steadyI,
                limiters = limiters,
                missingLimiterSymbols = missingLimiters,
                expectedSteadyPSymbol = spec?.steadyP,
                expectedSteadyISymbol = spec?.steadyI
            )
        }
    }
}
