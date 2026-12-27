package data.logs

import data.contract.LogHeaderConfig
import data.parser.xdf.TableDefinition
import data.project.Car
import domain.math.map.Map3d
import java.io.File
import java.util.concurrent.ConcurrentHashMap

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
    )

    data class BinSliceKey(
        val path: String,
        val length: Long,
        val lastModified: Long,
        val defsSignature: String,
    )

    private val logCache = ConcurrentHashMap<LogFileKey, BoostAgreement.LogBoost>()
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
    ) {
        val headersHash: Int = headerConfig.hashCode()
        val fuelDefsSignature: String = FuelChangeBoundary.definitionsSignature(fuelDefinitions)
    }

    private fun logKey(log: StoredLog, req: AnalysisRequest): LogFileKey = LogFileKey(
        path = log.file.absolutePath,
        length = log.file.length(),
        lastModified = log.file.lastModified(),
        sha256 = log.sha256,
        headersHash = req.headersHash,
        hack5120Fallback = req.revisionHack5120.getValue(log.revision),
    )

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
        for ((_, logs) in req.logsByRevision) {
            for (log in logs) {
                if (log.facts.kind == LogKind.WIDEBAND_CSV || log.facts.kind == LogKind.UNKNOWN) {
                    cells[log.id] = emptyMap()
                    continue
                }
                val cached = logCache[logKey(log, req)]
                if (cached != null) {
                    cells[log.id] = cached.cells
                    cached.halfScale?.let { halfScale[log.id] = it }
                } else {
                    allLogsCached = false
                }
            }
        }

        val boostDiffers = computeBoostDiffers(req, cells)

        var allBinsCached = true
        val fingerprints = HashMap<Int, String>()
        if (req.fuelDefinitions.isNotEmpty() && req.fuelDefsSignature.isNotEmpty()) {
            for ((revNum, binFile) in req.revisionBins) {
                if (!binFile.isFile) continue
                val cached = binCache[binKey(binFile, req.fuelDefsSignature)]
                if (cached != null) {
                    if (cached.isNotEmpty()) fingerprints[revNum] = cached
                } else {
                    allBinsCached = false
                }
            }
        }

        val fuelAgreeing = if (allBinsCached && req.referenceRevision != null && fingerprints.isNotEmpty()) {
            FuelChangeBoundary.agreeingFuelRevisions(
                revisionsSortedAsc = req.car.revisions.map { it.number }.sorted(),
                refRevision = req.referenceRevision,
                fingerprints = fingerprints,
            )
        } else {
            null
        }

        return CarLogAnalysisSnapshot(
            ready = allLogsCached && allBinsCached,
            boostCells = cells,
            boostDiffersRevisions = boostDiffers,
            fuelAgreeingRevisions = fuelAgreeing,
            halfScale = halfScale,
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
                            logCache[key] = result
                            updated = true
                        }
                    }
                } finally {
                    inFlightLogLocks.remove(key, guard)
                }
            }
        }

        if (req.fuelDefinitions.isNotEmpty() && req.fuelDefsSignature.isNotEmpty()) {
            for ((_, binFile) in req.revisionBins) {
                if (!binFile.isFile) continue
                val key = binKey(binFile, req.fuelDefsSignature)
                if (binCache.containsKey(key)) continue
                val guard = inFlightBinLocks.computeIfAbsent(key) { Any() }
                try {
                    synchronized(guard) {
                        if (!binCache.containsKey(key)) {
                            val fp = runCatching { binFingerprinter(binFile, req.fuelDefinitions) }.getOrNull().orEmpty()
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
