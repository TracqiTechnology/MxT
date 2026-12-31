package data.logs

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.ecu.EcuFile
import data.project.Car
import domain.model.CalibrationDefaults
import domain.model.platform.CalibrationPlatform

enum class LogPressureScale {
    NORMAL, HALF, DOUBLE;

    companion object {
        fun fromBaro(samples: List<Double>): LogPressureScale? {
            val sorted = samples.filter { it.isFinite() && it > 0.0 }.sorted()
            val median = sorted.getOrNull(sorted.size / 2) ?: return null
            return when (median) {
                in CalibrationDefaults.ME7_NORMAL_LOG_BARO_RANGE -> NORMAL
                in CalibrationDefaults.ME7_HALF_SCALE_LOG_BARO_RANGE -> HALF
                in CalibrationDefaults.ME7_DOUBLE_SCALE_LOG_BARO_RANGE -> DOUBLE
                else -> null
            }
        }
    }
}

enum class LogPlatformWarning(platform: CalibrationPlatform, source: String, pressure: String) {
    DOUBLE(CalibrationPlatform.ME7_5120, ".ecu", "double"),
    STOCK_ECU(CalibrationPlatform.STOCK, ".ecu", "half"),
    HALF_LOG(CalibrationPlatform.ME7_5120, "log", "half");

    val label = "${platform.badgeLabel} $source · Pressures $pressure"

    companion object {
        fun ecuPlatform(family: EcuPlatform, ecu: EcuFile?): CalibrationPlatform? {
            if (family != EcuPlatform.ME7 || ecu == null) return null
            val pressure = listOf("pus_w", "plsol_w").firstNotNullOfOrNull { name ->
                ecu.entries.values.firstOrNull { it.name.equals(name, ignoreCase = true) }
            } ?: return null
            return when (pressure.factor) {
                CalibrationDefaults.ME7_ECU_PRESSURE_FACTOR -> CalibrationPlatform.STOCK
                CalibrationDefaults.ME7_ECU_PRESSURE_FACTOR * 2.0 -> CalibrationPlatform.ME7_5120
                else -> null
            }
        }

        fun forEcu(revision5120: Boolean?, ecuPlatform: CalibrationPlatform?): LogPlatformWarning? = when {
            revision5120 == false && ecuPlatform == CalibrationPlatform.ME7_5120 -> DOUBLE
            revision5120 == true && ecuPlatform == CalibrationPlatform.STOCK -> STOCK_ECU
            else -> null
        }

        fun forLog(
            revision5120: Boolean?,
            scale: LogPressureScale?,
            ecuPlatform: CalibrationPlatform? = null,
        ): LogPlatformWarning? {
            if (revision5120 == null) return null
            if (ecuPlatform != null) return forEcu(revision5120, ecuPlatform)
            return when (scale) {
                LogPressureScale.DOUBLE -> DOUBLE
                LogPressureScale.HALF -> if (revision5120) STOCK_ECU else HALF_LOG
                else -> null
            }
        }
    }
}

fun CarLogAnalysisSnapshot.platformWarnings(
    family: EcuPlatform,
    logs: Map<Int, List<StoredLog>>,
    revision5120: Map<Int, Boolean>,
): Map<String, LogPlatformWarning> {
    if (family != EcuPlatform.ME7) return emptyMap()
    return buildMap {
        for ((revision, files) in logs) {
            val target = revision5120[revision] ?: continue
            for (log in files) {
                LogPlatformWarning.forLog(target, pressureScales[log.id], companionEcuPlatforms[log.id])
                    ?.let { put(log.id, it) }
            }
        }
    }
}

/** Platform warnings always exclude automatic ticks, along with any exclusions specific to the tool's scope. */
fun automaticLogExclusions(
    platformWarnings: Map<String, LogPlatformWarning>,
    otherExclusions: Set<String> = emptySet(),
): Set<String> = otherExclusions + platformWarnings.keys

/** Resolve the same platform warnings as the picker for a caller that can wait for log analysis. */
fun RevisionLogAnalyzer.readPlatformWarnings(
    car: Car,
    logsByRevision: Map<Int, List<StoredLog>>,
    revision5120: Map<Int, Boolean>,
    headerConfig: LogHeaderConfig,
): Map<String, LogPlatformWarning> {
    val request = RevisionLogAnalyzer.AnalysisRequest(
        car = car,
        referenceRevision = null,
        logsByRevision = logsByRevision,
        headerConfig = headerConfig,
        fuelDefinitions = emptyList(),
        revisionBins = emptyMap(),
        revisionHack5120 = revision5120,
    )
    computeMissing(request, retryFiles = failedFiles(request))
    return peekSnapshot(request).platformWarnings(car.family, logsByRevision, revision5120)
}
