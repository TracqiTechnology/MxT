package domain.model.pidgains

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.math.abs

/**
 * Plans and reverts Ziegler-Nichols oscillation runs using the exact maps in [SteadyGainMaps].
 *
 * Citations:
 * - ME7 `me7/me7-raw.txt` 144459-144468
 * - MED17 `med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt` 108923-108931, 109521-109523
 */
object OscillationRun {
    sealed interface RunPlan {
        data class Write(val batch: List<Pair<TableDefinition, Map3d>>) : RunPlan
        data class Refused(val reason: String) : RunPlan
    }

    /**
     * Builds the atomic batch for an oscillation run:
     * - steady I gain = `0` in every cell
     * - steady P gain = [gainForRun] in every cell
     * - every limiter map (`UMDYLDR` on ME7, `KLUMDYLDRL` + `KLUMDYLDRR` on MED17) at its encodable max
     */
    fun plan(
        gainForRun: Double,
        maps: SteadyGainMaps,
        sampleTimeSec: Double? = SteadyGains.DEFAULT_SAMPLE_TIME_SEC,
        encodableMax: (TableDefinition) -> Double?,
        storedGain: ((TableDefinition, Double) -> Double)? = null,
        steadyPToReal: Double = 1.0,
        validate: (List<Pair<TableDefinition, Map3d>>) -> String?
    ): RunPlan {
        if (sampleTimeSec == null || !sampleTimeSec.isFinite() || sampleTimeSec <= 0.0) {
            return RunPlan.Refused("LDR sample time is not known for this ECU.")
        }
        maps.missingReason?.let { return RunPlan.Refused(it) }
        if (!gainForRun.isFinite() || gainForRun <= 0.0) {
            return RunPlan.Refused("Enter a positive steady P gain for the oscillation run.")
        }
        val scale = if (steadyPToReal.isFinite() && steadyPToReal > 0.0) steadyPToReal else 1.0
        val tableGain = gainForRun / scale
        val steadyP = requireNotNull(maps.steadyP)
        val steadyI = requireNotNull(maps.steadyI)
        if (storedGain != null) {
            val encoded = storedGain(steadyP.first, tableGain)
            if (!encoded.isFinite() || abs(encoded - tableGain) > 1e-6) {
                return RunPlan.Refused(
                    "Refusing to write '${steadyP.first.tableName}': $gainForRun cannot be encoded exactly (nearest step is ${encoded * scale})."
                )
            }
        }
        val limiterWrites = mutableListOf<Pair<TableDefinition, Map3d>>()
        for (limiter in maps.limiters) {
            val max = encodableMax(limiter.table.first)
                ?: return RunPlan.Refused("Cannot determine maximum encodable value for ${limiter.symbol}.")
            if (!max.isFinite()) {
                return RunPlan.Refused("Cannot determine maximum encodable value for ${limiter.symbol}.")
            }
            limiterWrites += limiter.table.first to zOnly(SteadyGains.filled(limiter.table.second, max))
        }
        val batch = buildList {
            add(steadyI.first to zOnly(SteadyGains.filled(steadyI.second, 0.0)))
            add(steadyP.first to zOnly(SteadyGains.filled(steadyP.second, tableGain)))
            addAll(limiterWrites)
        }
        return validate(batch)?.let { RunPlan.Refused(it) } ?: RunPlan.Write(batch)
    }

    /**
     * Single restore path for leaving an oscillation run (used by both PID gains and Boost Control's other writes).
     *
     * Restores every limiter map to [base]'s values, and sets steady P and steady I to [result] when given
     * (converted from real units via [steadyPToReal]/[steadyIToReal]) or back to [base]'s values otherwise.
     * All entries are z-only so shared axes are never touched.
     */
    fun restore(
        current: SteadyGainMaps,
        base: SteadyGainMaps,
        result: SteadyGains.Result? = null,
        steadyPToReal: Double = 1.0,
        steadyIToReal: Double = 1.0
    ): List<Pair<TableDefinition, Map3d>> = buildList {
        val pScale = if (steadyPToReal.isFinite() && steadyPToReal > 0.0) steadyPToReal else 1.0
        val iScale = if (steadyIToReal.isFinite() && steadyIToReal > 0.0) steadyIToReal else 1.0
        val curP = current.steadyP
        val baseP = base.steadyP
        if (curP != null) {
            val targetP = when {
                result != null -> SteadyGains.filled(curP.second, result.steadyP / pScale)
                baseP != null -> baseP.second
                else -> null
            }
            if (targetP != null) add(curP.first to zOnly(targetP))
        }
        val curI = current.steadyI
        val baseI = base.steadyI
        if (curI != null) {
            val targetI = when {
                result?.steadyI != null -> SteadyGains.filled(curI.second, result.steadyI / iScale)
                baseI != null -> baseI.second
                else -> null
            }
            if (targetI != null) add(curI.first to zOnly(targetI))
        }
        val baseLimiters = base.limiters.associateBy { it.symbol }
        for (limiter in current.limiters) {
            val baseLimiter = baseLimiters[limiter.symbol] ?: continue
            add(limiter.table.first to zOnly(baseLimiter.table.second))
        }
    }

    private fun zOnly(map: Map3d): Map3d = Map3d(emptyArray(), emptyArray(), map.zAxis)
}
