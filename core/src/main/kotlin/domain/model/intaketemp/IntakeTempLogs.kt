package domain.model.intaketemp

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logs.LogDetector
import data.logs.LogKind
import data.model.EcuPlatform
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.PlantLogLoader
import ecu.registry.EcuModules
import java.io.File
import kotlin.math.exp
import kotlin.math.sqrt

/** One log sample, the log it is from and the tune it was logged on. */
data class IntakeTempRow(val tune: String, val log: String, val sample: EngineLogSample)

/**
 * How a quantity moves with intake temperature below the reference: [perC] is the change of its logarithm per °C, give or
 * take [se]. [coldestC] is the coldest sample it rests on.
 */
data class TemperatureFit(val perC: Double, val se: Double, val rows: Int, val logs: Int, val coldestC: Double) {
    /** Enough logs, and further from no change than they scatter. */
    val significant: Boolean get() = logs >= MIN_LOGS && kotlin.math.abs(perC) >= SIGMAS * se

    /** The factor this fit gives at [iatC] against [referenceC]; colder than [edgeC], the end of its logs, it stays as it is there. */
    fun factor(iatC: Double, referenceC: Double, edgeC: Double = coldestC): Double = exp(perC * (iatC.coerceAtLeast(edgeC) - referenceC))

    companion object {
        const val MIN_LOGS = 5
        const val SIGMAS = 2.0

        /** A tune's logs must span this much intake temperature (27 °F) to say anything about it. */
        const val MIN_SPAN_C = 15.0

        /** A sample for the fit: samples are only compared with others of the same [group], a tune and an operating point. */
        data class Point(val tune: String, val log: String, val group: Any, val iatC: Double, val lnValue: Double)

        /** Warmer than this above the reference says nothing about cold air: heat soak bends the sensor's reading there. */
        const val WARMEST_ABOVE_REFERENCE_C = 10.0

        /**
         * The common slope of lnValue below [referenceC] inside the groups; the milder samples above it are the level the
         * slope starts from, as the correction made of it does. The error is worked out from whole logs, not samples: the
         * samples of one pull repeat each other. Null when no tune spans [MIN_SPAN_C].
         */
        fun of(points: List<Point>, referenceC: Double): TemperatureFit? {
            val spanning = points.filter { it.iatC <= referenceC + WARMEST_ABOVE_REFERENCE_C }.groupBy { it.tune }.filterValues { p -> p.maxOf { it.iatC } - p.minOf { it.iatC } >= MIN_SPAN_C }
            val groups = spanning.values.flatten().groupBy { it.tune to it.group }.values
                .filter { g -> g.size >= 10 && g.distinctBy { it.log }.size >= 2 }
            fun Point.below() = minOf(iatC, referenceC)
            var sxx = 0.0
            var sxy = 0.0
            for (g in groups) {
                val mx = g.sumOf { it.below() } / g.size
                val my = g.sumOf { it.lnValue } / g.size
                for (p in g) { sxx += (p.below() - mx) * (p.below() - mx); sxy += (p.below() - mx) * (p.lnValue - my) }
            }
            if (sxx <= 0.0) return null
            val slope = sxy / sxx
            val scores = HashMap<String, Double>()
            for (g in groups) {
                val mx = g.sumOf { it.below() } / g.size
                val my = g.sumOf { it.lnValue } / g.size
                for (p in g) scores.merge("${p.tune}/${p.log}", (p.below() - mx) * (p.lnValue - my - slope * (p.below() - mx)), Double::plus)
            }
            return TemperatureFit(
                perC = slope,
                se = sqrt(scores.values.sumOf { it * it }) / sxx,
                rows = groups.sumOf { it.size },
                logs = scores.size,
                coldestC = groups.minOf { g -> g.minOf { it.iatC } }
            )
        }
    }
}

object IntakeTempLogs {
    /**
     * Logs in a revision's folder share a tune. MxT Logger exports use the car's ECU family,
     * while ME7Logger and DS1 files identify their own reader.
     */
    fun load(
        files: List<File>,
        family: EcuPlatform,
        hack5120: (File) -> Boolean,
        headers: LogHeaderConfig,
    ): List<IntakeTempRow> {
        val timeName = if (LogKind.DS1_CSV in EcuModules.forPlatform(family).logs.acceptedLogKinds) {
            headers.med17[Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]
        } else {
            headers.me7[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]
        }
        return files.flatMap { file ->
            val platform = when (LogDetector.inspect(file, timeName).kind) {
                LogKind.MXT_LOGGER_CSV -> family
                LogKind.DS1_CSV -> EcuPlatform.MED17
                LogKind.ME7LOGGER_CSV, LogKind.UNKNOWN -> EcuPlatform.ME7
                LogKind.WIDEBAND_CSV -> return@flatMap emptyList()
            }
            PlantLogLoader.loadFiles(listOf(file), platform, hack5120(file), headers = headers)
                .map { IntakeTempRow(tune = file.absoluteFile.parent.orEmpty(), log = file.name, sample = it) }
        }
    }
}
