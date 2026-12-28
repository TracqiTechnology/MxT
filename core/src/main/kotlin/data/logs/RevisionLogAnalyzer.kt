package data.logs

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.ecu.EcuFileParser
import domain.model.platform.CalibrationPlatform
import data.parser.xdf.TableDefinition
import data.project.Car
import domain.math.map.Map3d
import java.io.File
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

enum class CorrectionMapGroup { FUELING, IGNITION, VE, PID_GAINS }

/**
 * Point-in-time analysis snapshot for a car's logs and revision fueling maps.
 *
 * Read synchronously from memory on the UI thread ([ready] is `false` until background I/O completes
 * for all current logs and revision BINs).
 */
data class CarLogAnalysisSnapshot(
    val ready: Boolean,
    /** WOT boost cells by log id; empty for a log that could not be read. */
    val boostCells: Map<String, Map<Int, DoubleArray>> = emptyMap(),
    val boostDiffersRevisions: Set<Int> = emptySet(),
    val fuelAgreeingRevisions: Set<Int>? = null,
    /** The open car's definitions are still being read, so nothing is known about fuel changes yet. */
    val definitionsPending: Boolean = false,
    /** Whether a log's pressures are halved 5120 signals, by log id; absent for a log that does not tell. */
    val halfScale: Map<String, Boolean> = emptyMap(),
    val stillAdapting: Set<String> = emptySet(),
    val fuelChangeRevisions: Set<Int> = emptySet(),
    val pressureScales: Map<String, LogPressureScale> = emptyMap(),
    val companionEcuPlatforms: Map<String, CalibrationPlatform> = emptyMap(),
    val correctionFingerprints: Map<CorrectionMapGroup, Map<Int, String>> = emptyMap(),
) {
    companion object {
        val EMPTY = CarLogAnalysisSnapshot(ready = false)
    }
}

/**
 * Non-blocking, file-keyed analyzer for per-log boost/contribution metrics and per-revision fueling BIN slices.
 *
 * Unchanged files (same path, length, mtime, sha256, header config, and 5120 fallback) are parsed at most once.
 * [peekSnapshot] performs zero disk I/O; [computeMissing] runs on a background dispatcher and fills caches.
 */
class RevisionLogAnalyzer(
    private val fileAnalyzer: (File, LogKind, LogHeaderConfig, Boolean) -> BoostAgreement.LogBoost = BoostAgreement::extractLogBoost,
    private val binFingerprinter: (File, List<TableDefinition>) -> String? = FuelChangeBoundary::fingerprintBin,
) {
    data class LogFileKey(
        val path: String,
        val length: Long,
        val lastModified: Long,
        val sha256: String,
        val headersHash: Int,
        val hack5120Fallback: Boolean,
        val companionEcu: File? = null,
        val companionLength: Long = 0L,
        val companionModified: Long = 0L,
    )

    data class BinSliceKey(
        val path: String,
        val length: Long,
        val lastModified: Long,
        val defsSignature: String,
    )

    private data class LogAnalysis(
        val boost: BoostAgreement.LogBoost,
        val trim: LearnedTrimSettle.TrimLog?,
        val ecuPlatform: CalibrationPlatform?,
    )

    private val logCache = ConcurrentHashMap<LogFileKey, LogAnalysis>()
    private val binCache = ConcurrentHashMap<BinSliceKey, String>()
    private val inFlightLogLocks = ConcurrentHashMap<LogFileKey, Any>()
    private val inFlightBinLocks = ConcurrentHashMap<BinSliceKey, Any>()

    /** Inputs captured for one analysis pass (immutable value object safe to pass across threads). */
    data class AnalysisRequest(
        val car: Car,
        val referenceRevision: Int?,
        val logsByRevision: Map<Int, List<StoredLog>>,
        val headerConfig: LogHeaderConfig,
        val fuelDefinitions: List<TableDefinition>,
        val revisionBins: Map<Int, File>,
        val revisionHack5120: Map<Int, Boolean> =
            car.revisions.associate { it.number to car.hack5120For(it.number) } + (RevisionLogStore.UNASSIGNED_REVISION to car.hack5120),
        val correctionDefinitions: Map<CorrectionMapGroup, List<TableDefinition>> = emptyMap(),
    ) {
        val headersHash: Int = headerConfig.hashCode()
        val fuelDefsSignature: String = FuelChangeBoundary.definitionsSignature(fuelDefinitions)
        val correctionSignatures = correctionDefinitions.mapValues { FuelChangeBoundary.definitionsSignature(it.value) }
        val binDefinitions = (listOf(fuelDefinitions) + correctionDefinitions.values)
            .associateBy(FuelChangeBoundary::definitionsSignature).filterKeys { it.isNotEmpty() }
    }

    private fun logKey(log: StoredLog, req: AnalysisRequest): LogFileKey {
        val companion = if (req.car.family == EcuPlatform.ME7) {
            RevisionLogStore.extractSafeEcuFileName(log.facts.headerLines)?.let { File(log.file.parentFile, it) }
        } else null
        return LogFileKey(
            path = log.file.absolutePath,
            length = log.file.length(),
            lastModified = log.file.lastModified(),
            sha256 = log.sha256,
            headersHash = req.headersHash,
            hack5120Fallback = req.revisionHack5120[log.revision] ?: req.car.hack5120For(log.revision),
            companionEcu = companion,
            companionLength = companion?.length() ?: 0L,
            companionModified = companion?.lastModified() ?: 0L,
        )
    }

    private fun binKey(file: File, defsSignature: String): BinSliceKey = BinSliceKey(
        path = file.absolutePath,
        length = file.length(),
        lastModified = file.lastModified(),
        defsSignature = defsSignature,
    )

    /**
     * Builds the best available snapshot strictly from in-memory caches (zero CSV/BIN file reads).
     */
    fun peekSnapshot(req: AnalysisRequest): CarLogAnalysisSnapshot {
        var allLogsCached = true
        val cells = LinkedHashMap<String, Map<Int, DoubleArray>>()
        val halfScale = HashMap<String, Boolean>()
        val trims = HashMap<String, LearnedTrimSettle.TrimLog>()
        val pressureScales = HashMap<String, LogPressureScale>()
        val ecuPlatforms = HashMap<String, CalibrationPlatform>()
        for ((_, logs) in req.logsByRevision) {
            for (log in logs) {
                if (log.facts.kind == LogKind.WIDEBAND_CSV || log.facts.kind == LogKind.UNKNOWN) {
                    cells[log.id] = emptyMap()
                    continue
                }
                val cached = logCache[logKey(log, req)]
                if (cached != null) {
                    cells[log.id] = cached.boost.cells
                    cached.boost.halfScale?.let { halfScale[log.id] = it }
                    cached.trim?.let { trims[log.id] = it }
                    cached.boost.pressureScale?.let { pressureScales[log.id] = it }
                    cached.ecuPlatform?.let { ecuPlatforms[log.id] = it }
                } else {
                    allLogsCached = false
                }
            }
        }

        val boostDiffers = computeBoostDiffers(req, cells)

        var allBinsCached = true
        val bySignature = req.binDefinitions.mapValues { (signature, _) ->
            buildMap {
                for ((revNum, binFile) in req.revisionBins) {
                    if (!binFile.isFile) continue
                    val cached = binCache[binKey(binFile, signature)]
                    if (cached == null) allBinsCached = false
                    else if (cached.isNotEmpty()) put(revNum, cached)
                }
            }
        }
        val fingerprints = bySignature[req.fuelDefsSignature].orEmpty()

        val fuelAgreeing = if (allBinsCached && req.referenceRevision != null && fingerprints.isNotEmpty()) {
            FuelChangeBoundary.agreeingFuelRevisions(
                revisionsSortedAsc = req.car.revisions.map { it.number }.sorted(),
                refRevision = req.referenceRevision,
                fingerprints = fingerprints,
            )
        } else {
            null
        }

        val fuelChanges = req.car.revisions.map { it.number }.sorted().zipWithNext().mapNotNull { (before, after) ->
            val previous = fingerprints[before]
            val current = fingerprints[after]
            after.takeIf { previous != null && current != null && previous != current }
        }.toSet()
        val stillAdapting = if (allBinsCached && allLogsCached && fuelChanges.isNotEmpty()) {
            LearnedTrimSettle.firstDayExclusions(fuelChanges, req.logsByRevision, trims, ZoneId.systemDefault())
        } else {
            emptySet()
        }

        return CarLogAnalysisSnapshot(
            ready = allLogsCached && allBinsCached,
            boostCells = cells,
            boostDiffersRevisions = boostDiffers,
            fuelAgreeingRevisions = fuelAgreeing,
            halfScale = halfScale,
            stillAdapting = stillAdapting,
            fuelChangeRevisions = fuelChanges,
            pressureScales = pressureScales,
            companionEcuPlatforms = ecuPlatforms,
            correctionFingerprints = req.correctionSignatures.mapValues { bySignature[it.value].orEmpty() },
        )
    }

    /**
     * Computes any uncached log analyses and BIN fingerprints for [req]. Safe to call on a background
     * dispatcher; deduplicates concurrent work per file key. Returns `true` if any new cache entry was added.
     */
    fun computeMissing(req: AnalysisRequest): Boolean {
        var updated = false
        for ((_, logs) in req.logsByRevision) {
            for (log in logs) {
                if (log.facts.kind == LogKind.WIDEBAND_CSV || log.facts.kind == LogKind.UNKNOWN) continue
                val key = logKey(log, req)
                if (logCache.containsKey(key)) continue
                val guard = inFlightLogLocks.computeIfAbsent(key) { Any() }
                try {
                    synchronized(guard) {
                        if (!logCache.containsKey(key)) {
                            val result = runCatching {
                                fileAnalyzer(log.file, log.facts.kind, req.headerConfig, key.hack5120Fallback)
                            }.getOrDefault(BoostAgreement.LogBoost.EMPTY)
                            val trim = runCatching { LearnedTrimSettle.read(log, req.car.family, req.headerConfig) }.getOrNull()
                            val ecu = key.companionEcu?.takeIf { it.isFile }?.let {
                                runCatching { EcuFileParser.parse(it) }.getOrNull()
                            }
                            logCache[key] = LogAnalysis(result, trim, LogPlatformWarning.ecuPlatform(req.car.family, ecu))
                            updated = true
                        }
                    }
                } finally {
                    inFlightLogLocks.remove(key, guard)
                }
            }
        }

        for ((signature, definitions) in req.binDefinitions) {
            for (binFile in req.revisionBins.values) {
                if (!binFile.isFile) continue
                val key = binKey(binFile, signature)
                if (binCache.containsKey(key)) continue
                val guard = inFlightBinLocks.computeIfAbsent(key) { Any() }
                try {
                    synchronized(guard) {
                        if (!binCache.containsKey(key)) {
                            val fp = runCatching { binFingerprinter(binFile, definitions) }.getOrNull().orEmpty()
                            binCache[key] = fp
                            updated = true
                        }
                    }
                } finally {
                    inFlightBinLocks.remove(key, guard)
                }
            }
        }

        return updated
    }

    private fun computeBoostDiffers(
        req: AnalysisRequest,
        cells: Map<String, Map<Int, DoubleArray>>,
    ): Set<Int> {
        val refRev = req.referenceRevision ?: return emptySet()
        val refLogs = req.logsByRevision[refRev].orEmpty()
            .filterNot { LogVerdicts.otherEcu(req.car, it.facts) }
        val refGrid = BoostAgreement.RevisionBoostGrid.fromLogCells(
            refLogs.mapNotNull { cells[it.id]?.takeIf { m -> m.isNotEmpty() } }
        )
        if (refGrid.cells.isEmpty()) return emptySet()

        val differing = LinkedHashSet<Int>()
        for ((rev, logs) in req.logsByRevision) {
            if (rev == refRev) continue
            val candLogs = logs.filterNot { LogVerdicts.otherEcu(req.car, it.facts) }
            val candGrid = BoostAgreement.RevisionBoostGrid.fromLogCells(
                candLogs.mapNotNull { cells[it.id]?.takeIf { m -> m.isNotEmpty() } }
            )
            if (candGrid.cells.isEmpty()) continue
            if (BoostAgreement.compare(refGrid, candGrid).differs) {
                differing.add(rev)
            }
        }
        return differing
    }
}
