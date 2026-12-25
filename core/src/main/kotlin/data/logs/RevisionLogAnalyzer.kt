package data.logs

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import data.parser.xdf.TableDefinition
import data.project.Car
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Single-pass metrics extracted from one stored log file for:
 * - measurement-based `"Boost differs"` (`boostCells`), and
 * - concrete `"Used by"` contribution summaries on `LogDetailScreen`.
 */
data class PerLogAnalysis(
    val boostCells: Map<Int, DoubleArray> = emptyMap(),
    val wotRows: Int = 0,
    val dutyBinsHit: Int = 0,
    val zeroDutyWotRows: Int = 0,
    val closedLoopRows: Int = 0,
    val trimMapSwitches: Set<Int> = emptySet(),
    val knockRows: Int = 0,
    val knockEventRows: Int = 0,
    val camRows: Int = 0,
    val intakeTempWotRows: Int = 0,
    val minIntakeTempC: Double? = null,
    val maxIntakeTempC: Double? = null,
)

/**
 * Point-in-time analysis snapshot for a car's logs and revision fueling maps.
 *
 * Read synchronously from memory on the UI thread ([ready] is `false` until background I/O completes
 * for all current logs and revision BINs).
 */
data class CarLogAnalysisSnapshot(
    val ready: Boolean,
    val perLog: Map<String, PerLogAnalysis> = emptyMap(),
    val boostDiffersRevisions: Set<Int> = emptySet(),
    val fuelAgreeingRevisions: Set<Int>? = null,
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
    private val fileAnalyzer: (File, LogKind, LogHeaderConfig, Boolean) -> PerLogAnalysis = ::analyzeFile,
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

    private val logCache = ConcurrentHashMap<LogFileKey, PerLogAnalysis>()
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
        hack5120Fallback = req.car.hack5120For(log.revision),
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
        val perLog = LinkedHashMap<String, PerLogAnalysis>()
        for ((_, logs) in req.logsByRevision) {
            for (log in logs) {
                if (log.facts.kind == LogKind.WIDEBAND_CSV || log.facts.kind == LogKind.UNKNOWN) {
                    perLog[log.id] = PerLogAnalysis()
                    continue
                }
                val cached = logCache[logKey(log, req)]
                if (cached != null) {
                    perLog[log.id] = cached
                } else {
                    allLogsCached = false
                }
            }
        }

        val boostDiffers = computeBoostDiffers(req, perLog)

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
            perLog = perLog,
            boostDiffersRevisions = boostDiffers,
            fuelAgreeingRevisions = fuelAgreeing,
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
                            }.getOrDefault(PerLogAnalysis())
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
        perLog: Map<String, PerLogAnalysis>,
    ): Set<Int> {
        val refRev = req.referenceRevision ?: return emptySet()
        val refLogs = req.logsByRevision[refRev].orEmpty()
            .filterNot { LogVerdicts.otherEcu(req.car, it.facts) }
        val refGrid = BoostAgreement.RevisionBoostGrid.fromLogCells(
            refLogs.mapNotNull { perLog[it.id]?.boostCells?.takeIf { m -> m.isNotEmpty() } }
        )
        if (refGrid.cells.isEmpty()) return emptySet()

        val differing = LinkedHashSet<Int>()
        for ((rev, logs) in req.logsByRevision) {
            if (rev == refRev) continue
            val candLogs = logs.filterNot { LogVerdicts.otherEcu(req.car, it.facts) }
            val candGrid = BoostAgreement.RevisionBoostGrid.fromLogCells(
                candLogs.mapNotNull { perLog[it.id]?.boostCells?.takeIf { m -> m.isNotEmpty() } }
            )
            if (candGrid.cells.isEmpty()) continue
            if (BoostAgreement.compare(refGrid, candGrid).differs) {
                differing.add(rev)
            }
        }
        return differing
    }

    companion object {
        /**
         * Single-pass streaming analysis of [file] producing both boost cells and per-tool contribution metrics.
         */
        fun analyzeFile(
            file: File,
            kind: LogKind,
            headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
            hack5120Fallback: Boolean = false,
        ): PerLogAnalysis {
            if (!file.isFile) return PerLogAnalysis()
            return when (kind) {
                LogKind.ME7LOGGER_CSV, LogKind.MXT_LOGGER_CSV ->
                    analyzeMe7Style(file, headers.me7, hack5120Fallback)
                LogKind.DS1_CSV ->
                    analyzeDs1(file, headers.med17)
                LogKind.WIDEBAND_CSV, LogKind.UNKNOWN -> PerLogAnalysis()
            }
        }

        private fun analyzeMe7Style(
            file: File,
            h: Map<Me7LogFileContract.Header, String>,
            hack5120Fallback: Boolean,
        ): PerLogAnalysis {
            val preview = BoostAgreement.readPreviewLines(file, 80)
            if (preview.isEmpty()) return PerLogAnalysis()
            val delim = detectCsvDelimiter(preview)
            val namesIdx = BoostAgreement.findMe7NamesRow(preview, delim)
            if (namesIdx < 0) return PerLogAnalysis()
            val cols = BoostAgreement.splitHeaderColumns(preview[namesIdx], delim)
            val colByLower = BoostAgreement.buildColumnIndex(cols)

            fun col(header: Me7LogFileContract.Header) = h[header] ?: header.defaultHeader
            val rpmCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.RPM_COLUMN_HEADER), "nmot", "nmot_w")
            val tpsCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER))
            val dutyCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER), "ldtvm_w")
            val boostCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER))
            val baroCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER))
            val tansCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER))
            val stftCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.STFT_COLUMN_HEADER), "fr_w", "frm_w")
            val bLrCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER))
            val loadCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.ENGINE_LOAD_HEADER), col(Me7LogFileContract.Header.ACTUAL_LOAD_HEADER))
            val camCol = BoostAgreement.firstMatchingCol(colByLower, col(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER))
            val knockCols = cols.indices.filter { idx ->
                val lower = cols[idx].lowercase(Locale.ROOT)
                lower.startsWith("dwkrz_") || lower.startsWith("wkr_")
            }

            val allIndices = listOf(rpmCol, tpsCol, dutyCol, boostCol, baroCol, tansCol, stftCol, bLrCol, loadCol, camCol) + knockCols
            val maxNeededCol = allIndices.filter { it >= 0 }.maxOrNull() ?: 0

            val cellBuffers = HashMap<Int, BoostAgreement.DoubleGrowable>()
            val baroSamples = ArrayList<Double>()
            val dutyBins = HashSet<Int>()
            var wotRows = 0
            var zeroDutyWotRows = 0
            var closedLoopRows = 0
            var knockRows = 0
            var knockEventRows = 0
            var camRows = 0
            var intakeTempWotRows = 0
            var minIat = Double.POSITIVE_INFINITY
            var maxIat = Double.NEGATIVE_INFINITY

            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                var lineNo = 0
                while (lineNo <= namesIdx) {
                    reader.readLine() ?: return PerLogAnalysis()
                    lineNo++
                }
                var line = reader.readLine()
                while (line != null) {
                    if (line.isNotBlank()) {
                        val fields = splitRowFlexible(line, delim, maxNeededCol)
                        val time = if (fields.isNotEmpty()) parseLogDouble(fields[0], delim) else null
                        if (time != null) {
                            fun num(idx: Int): Double? = if (idx >= 0 && idx < fields.size) parseLogDouble(fields[idx], delim) else null

                            val rpm = num(rpmCol)
                            val tps = num(tpsCol)
                            val duty = num(dutyCol)
                            val absBoost = num(boostCol)
                            val baro = num(baroCol)
                            if (baro != null && baro > 0.0) baroSamples.add(baro)

                            val isWot = rpm != null && tps != null && tps >= BoostAgreement.WOT_TPS_THRESHOLD && rpm >= BoostAgreement.MIN_WOT_RPM
                            if (isWot && duty != null && absBoost != null) {
                                val effectiveBaro = baro ?: if (hack5120Fallback) BoostAgreement.DEFAULT_BARO_HPA / 2.0 else BoostAgreement.DEFAULT_BARO_HPA
                                val rawRel = absBoost - effectiveBaro
                                if (rawRel.isFinite() && rawRel > 0.0) {
                                    val key = BoostAgreement.binCell(rpm!!, duty)
                                    cellBuffers.getOrPut(key) { BoostAgreement.DoubleGrowable() }.add(rawRel)
                                    dutyBins.add(key % BoostAgreement.DUTY_AXIS.size)
                                    wotRows++
                                    if (duty <= 1.0) zeroDutyWotRows++
                                }
                            }

                            if (isWot && tansCol >= 0) {
                                val tans = num(tansCol)
                                if (tans != null) {
                                    intakeTempWotRows++
                                    if (tans < minIat) minIat = tans
                                    if (tans > maxIat) maxIat = tans
                                }
                            }

                            if (rpm != null && stftCol >= 0) {
                                val stft = num(stftCol)
                                if (stft != null) {
                                    val blr = num(bLrCol)
                                    if (bLrCol < 0 || (blr != null && blr >= 0.5)) {
                                        closedLoopRows++
                                    }
                                }
                            }

                            if (rpm != null && loadCol >= 0 && knockCols.isNotEmpty()) {
                                val load = num(loadCol)
                                if (load != null) {
                                    var sawAny = false
                                    var sawEvent = false
                                    for (kIdx in knockCols) {
                                        val v = num(kIdx) ?: continue
                                        sawAny = true
                                        if (abs(v) > 0.0) sawEvent = true
                                    }
                                    if (sawAny) {
                                        knockRows++
                                        if (sawEvent) knockEventRows++
                                    }
                                }
                            }

                            if (camCol >= 0 && num(camCol) != null) {
                                camRows++
                            }
                        }
                    }
                    line = reader.readLine()
                }
            }

            val scale = if (baroSamples.isNotEmpty()) {
                if (Hack5120Mode.detectHintFromBaro(baroSamples) != null) 2.0 else 1.0
            } else if (hack5120Fallback) {
                2.0
            } else {
                1.0
            }

            return PerLogAnalysis(
                boostCells = cellBuffers.mapValues { (_, buf) -> buf.toScaledArray(scale) },
                wotRows = wotRows,
                dutyBinsHit = dutyBins.size,
                zeroDutyWotRows = zeroDutyWotRows,
                closedLoopRows = closedLoopRows,
                knockRows = knockRows,
                knockEventRows = knockEventRows,
                camRows = camRows,
                intakeTempWotRows = intakeTempWotRows,
                minIntakeTempC = if (intakeTempWotRows > 0) minIat else null,
                maxIntakeTempC = if (intakeTempWotRows > 0) maxIat else null,
            )
        }

        private fun analyzeDs1(
            file: File,
            h: Map<Med17LogFileContract.Header, String>,
        ): PerLogAnalysis {
            val preview = BoostAgreement.readPreviewLines(file, 20)
            if (preview.size < 2) return PerLogAnalysis()
            val delim = detectCsvDelimiter(preview)
            val firstIdx = preview.indexOfFirst { it.isNotBlank() }
            if (firstIdx < 0) return PerLogAnalysis()
            val namesIdx = (firstIdx + 1 until preview.size).firstOrNull {
                preview[it].isNotBlank() && preview[it].trimEnd(',', ';').isNotBlank()
            } ?: return PerLogAnalysis()

            val rawCols = BoostAgreement.splitHeaderColumns(preview[namesIdx], delim)
            val colByLower = BoostAgreement.buildDs1ColumnIndex(rawCols)

            fun col(header: Med17LogFileContract.Header) = h[header] ?: header.defaultHeader
            val rpmCol = BoostAgreement.firstMatchingCol(colByLower, col(Med17LogFileContract.Header.RPM_COLUMN_HEADER), "nmot")
            val tpsCol = BoostAgreement.firstMatchingCol(colByLower, col(Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER))
            val dutyCol = BoostAgreement.firstMatchingCol(
                colByLower,
                col(Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER),
                col(Med17LogFileContract.Header.LDR_DUTY_CYCLE_HEADER),
            )
            val boostCol = BoostAgreement.firstMatchingCol(
                colByLower,
                col(Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER),
                col(Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER),
            )
            val baroCol = BoostAgreement.firstMatchingCol(colByLower, col(Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER))
            val tansCol = BoostAgreement.firstMatchingCol(colByLower, col(Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER))
            val stftCol = BoostAgreement.firstMatchingCol(
                colByLower,
                col(Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER),
                col(Med17LogFileContract.Header.STFT_COLUMN_HEADER),
                col(Med17LogFileContract.Header.STFT_BANK1_HEADER),
            )
            val bLrCol = BoostAgreement.firstMatchingCol(
                colByLower,
                col(Med17LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER),
                col(Med17LogFileContract.Header.LAMBDA_CONTROL_CONTINUOUS_HEADER),
            )
            val loadCol = BoostAgreement.firstMatchingCol(colByLower, col(Med17LogFileContract.Header.ENGINE_LOAD_HEADER), col(Med17LogFileContract.Header.ACTUAL_LOAD_HEADER))
            val mapSwitchCol = BoostAgreement.firstMatchingCol(colByLower, col(Med17LogFileContract.Header.MAP_SWITCH_HEADER))
            val knockCols = rawCols.indices.filter { idx ->
                val extracted = data.parser.med17log.Med17LogParser.extractSignalName(rawCols[idx]).trim().lowercase(Locale.ROOT)
                extracted.startsWith("dwkrz_") || extracted.startsWith("wkr_")
            }

            val allIndices = listOf(rpmCol, tpsCol, dutyCol, boostCol, baroCol, tansCol, stftCol, bLrCol, loadCol, mapSwitchCol) + knockCols
            val maxNeededCol = allIndices.filter { it >= 0 }.maxOrNull() ?: 0

            val cellBuffers = HashMap<Int, BoostAgreement.DoubleGrowable>()
            val dutyBins = HashSet<Int>()
            val mapSwitches = LinkedHashSet<Int>()
            var wotRows = 0
            var zeroDutyWotRows = 0
            var closedLoopRows = 0
            var knockRows = 0
            var knockEventRows = 0
            var intakeTempWotRows = 0
            var minIat = Double.POSITIVE_INFINITY
            var maxIat = Double.NEGATIVE_INFINITY

            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                var lineNo = 0
                while (lineNo <= namesIdx) {
                    reader.readLine() ?: return PerLogAnalysis()
                    lineNo++
                }
                var line = reader.readLine()
                while (line != null) {
                    if (line.isNotBlank()) {
                        val fields = splitRowFlexible(line, delim, maxNeededCol)
                        val time = if (fields.isNotEmpty()) parseLogDouble(fields[0], delim) else null
                        if (time != null) {
                            fun num(idx: Int): Double? = if (idx >= 0 && idx < fields.size) parseLogDouble(fields[idx], delim) else null

                            val rpm = num(rpmCol)
                            val tps = num(tpsCol)
                            val duty = num(dutyCol)
                            val absBoost = num(boostCol)
                            val baro = num(baroCol)

                            val isWot = rpm != null && tps != null && tps >= BoostAgreement.WOT_TPS_THRESHOLD && rpm >= BoostAgreement.MIN_WOT_RPM
                            if (isWot && duty != null && absBoost != null) {
                                val relBoost = absBoost - (baro ?: BoostAgreement.DEFAULT_BARO_HPA)
                                if (relBoost.isFinite() && relBoost > 0.0) {
                                    val key = BoostAgreement.binCell(rpm!!, duty)
                                    cellBuffers.getOrPut(key) { BoostAgreement.DoubleGrowable() }.add(relBoost)
                                    dutyBins.add(key % BoostAgreement.DUTY_AXIS.size)
                                    wotRows++
                                    if (duty <= 1.0) zeroDutyWotRows++
                                }
                            }

                            if (isWot && tansCol >= 0) {
                                val tans = num(tansCol)
                                if (tans != null) {
                                    intakeTempWotRows++
                                    if (tans < minIat) minIat = tans
                                    if (tans > maxIat) maxIat = tans
                                }
                            }

                            if (rpm != null && stftCol >= 0) {
                                val stft = num(stftCol)
                                if (stft != null) {
                                    val blr = num(bLrCol)
                                    if (bLrCol < 0 || (blr != null && blr >= 0.5)) {
                                        closedLoopRows++
                                        num(mapSwitchCol)?.let { ms ->
                                            val idx = ms.roundToInt()
                                            if (idx in 0..9) mapSwitches.add(idx)
                                        }
                                    }
                                }
                            }

                            if (rpm != null && loadCol >= 0 && knockCols.isNotEmpty()) {
                                val load = num(loadCol)
                                if (load != null) {
                                    var sawAny = false
                                    var sawEvent = false
                                    for (kIdx in knockCols) {
                                        val v = num(kIdx) ?: continue
                                        sawAny = true
                                        if (abs(v) > 0.0) sawEvent = true
                                    }
                                    if (sawAny) {
                                        knockRows++
                                        if (sawEvent) knockEventRows++
                                    }
                                }
                            }
                        }
                    }
                    line = reader.readLine()
                }
            }

            return PerLogAnalysis(
                boostCells = cellBuffers.mapValues { (_, buf) -> buf.toScaledArray(1.0) },
                wotRows = wotRows,
                dutyBinsHit = dutyBins.size,
                zeroDutyWotRows = zeroDutyWotRows,
                closedLoopRows = closedLoopRows,
                trimMapSwitches = mapSwitches,
                knockRows = knockRows,
                knockEventRows = knockEventRows,
                intakeTempWotRows = intakeTempWotRows,
                minIntakeTempC = if (intakeTempWotRows > 0) minIat else null,
                maxIntakeTempC = if (intakeTempWotRows > 0) maxIat else null,
            )
        }

        /** Splits up to `maxIndex + 1` columns without dropping short rows that still hold earlier columns. */
        private fun splitRowFlexible(line: String, delim: Char, maxIndex: Int): List<String> {
            val needed = maxIndex + 1
            val out = ArrayList<String>(minOf(needed, 64))
            var start = 0
            var inQuotes = false
            val len = line.length
            var i = 0
            while (i < len) {
                val ch = line[i]
                if (ch == '"') {
                    inQuotes = !inQuotes
                } else if (ch == delim && !inQuotes) {
                    out.add(line.substring(start, i))
                    if (out.size >= needed) return out
                    start = i + 1
                }
                i++
            }
            out.add(line.substring(start, len))
            return out
        }
    }
}
