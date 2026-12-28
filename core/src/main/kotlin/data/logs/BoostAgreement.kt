package data.logs

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import data.parser.med17log.Med17LogParser
import domain.math.Index
import java.io.File
import java.util.Locale

/**
 * Measurement-based "Boost differs" check across revisions of a car.
 *
 * Boost for a wastegate duty is a property of the hardware, so revisions are compared by measured WOT relative boost
 * (`absPressure - baro`, normalized to physical hPa for ME7 5120 half-scale logs), never by BIN map bytes.
 *
 * A candidate revision differs from the reference revision (`onTheCar ?: defaultRevision`) when, over the
 * `16 × 10` `rpm × duty` cells where both revisions have at least [MIN_ROWS_PER_CELL] WOT rows, the candidate's median relative boost lies
 * strictly outside `[min, max]` of the reference revision's own rows in strictly more than half of the shared cells
 * (`outsideCells * 2 > sharedCells`). With fewer than [MIN_SHARED_CELLS] (3) shared cells, the check says nothing
 * (`differs = false`).
 */
object BoostAgreement {

    val RPM_AXIS: List<Double> = listOf(
        1000.0, 1250.0, 1500.0, 1750.0, 2000.0, 2250.0, 2500.0, 2750.0,
        3000.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0,
    )

    val DUTY_AXIS: List<Double> = listOf(
        0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 95.0,
    )

    const val MIN_SHARED_CELLS: Int = 3

    /** A cell is shared only when both revisions have this many rows in it: one or two rows are not a spread. */
    const val MIN_ROWS_PER_CELL: Int = 3
    const val WOT_TPS_THRESHOLD: Double = 80.0
    const val MIN_WOT_RPM: Double = 1000.0
    const val DEFAULT_BARO_HPA: Double = 1013.25

    fun cellKey(rpmIndex: Int, dutyIndex: Int): Int = rpmIndex * DUTY_AXIS.size + dutyIndex

    fun binCell(rpm: Double, duty: Double): Int {
        val rpmIdx = Index.getInsertIndex(RPM_AXIS, rpm)
        val dutyIdx = Index.getInsertIndex(DUTY_AXIS, duty.coerceIn(0.0, DUTY_AXIS.last()))
        return cellKey(rpmIdx, dutyIdx)
    }

    /** Measured WOT relative-boost samples (physical hPa) grouped by `rpm × duty` [cellKey]. */
    data class RevisionBoostGrid(val cells: Map<Int, DoubleArray>) {
        val cellCount: Int get() = cells.size
        val sampleCount: Int get() = cells.values.sumOf { it.size }

        companion object {
            val EMPTY = RevisionBoostGrid(emptyMap())

            fun fromLogCells(logCells: List<Map<Int, DoubleArray>>): RevisionBoostGrid {
                if (logCells.isEmpty()) return EMPTY
                if (logCells.size == 1) return RevisionBoostGrid(logCells.single())
                val totalSizes = HashMap<Int, Int>()
                for (map in logCells) {
                    for ((k, arr) in map) {
                        totalSizes[k] = (totalSizes[k] ?: 0) + arr.size
                    }
                }
                val merged = HashMap<Int, DoubleArray>(totalSizes.size)
                val offsets = HashMap<Int, Int>(totalSizes.size)
                for ((k, size) in totalSizes) {
                    merged[k] = DoubleArray(size)
                    offsets[k] = 0
                }
                for (map in logCells) {
                    for ((k, arr) in map) {
                        val dest = merged.getValue(k)
                        val off = offsets.getValue(k)
                        System.arraycopy(arr, 0, dest, off, arr.size)
                        offsets[k] = off + arr.size
                    }
                }
                return RevisionBoostGrid(merged)
            }
        }
    }

    /**
     * What one pass over a log says: its WOT boost cells, and whether its pressures are a 5120 sensor's halved
     * signals ([halfScale] null when the file logs no barometric pressure to tell by).
     */
    class LogBoost(
        val cells: Map<Int, DoubleArray>,
        val halfScale: Boolean?,
        val pressureScale: LogPressureScale? = null,
    ) {
        companion object {
            val EMPTY = LogBoost(emptyMap(), null)
        }
    }

    data class BoostComparison(
        val sharedCells: Int,
        val outsideCells: Int,
    ) {
        val differs: Boolean
            get() = sharedCells >= MIN_SHARED_CELLS && outsideCells * 2 > sharedCells
    }

    fun median(values: DoubleArray): Double {
        require(values.isNotEmpty()) { "median requires at least one value" }
        val sorted = values.copyOf()
        sorted.sort()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else 0.5 * (sorted[mid - 1] + sorted[mid])
    }

    fun compare(reference: RevisionBoostGrid, candidate: RevisionBoostGrid): BoostComparison {
        if (reference.cells.isEmpty() || candidate.cells.isEmpty()) {
            return BoostComparison(sharedCells = 0, outsideCells = 0)
        }
        var shared = 0
        var outside = 0
        for ((cell, candSamples) in candidate.cells) {
            if (candSamples.size < MIN_ROWS_PER_CELL) continue
            val refSamples = reference.cells[cell] ?: continue
            if (refSamples.size < MIN_ROWS_PER_CELL) continue
            shared++
            var refMin = Double.POSITIVE_INFINITY
            var refMax = Double.NEGATIVE_INFINITY
            for (v in refSamples) {
                if (v < refMin) refMin = v
                if (v > refMax) refMax = v
            }
            val candMedian = median(candSamples)
            if (candMedian < refMin || candMedian > refMax) {
                outside++
            }
        }
        return BoostComparison(sharedCells = shared, outsideCells = outside)
    }

    /**
     * Streams [file] once and extracts its WOT `rpm × duty` relative-boost samples in physical hPa.
     * Supports ME7Logger, MxT Logger, and Dyno Spectrum DS1 CSVs; returns empty for wideband/unknown logs.
     */
    fun extractBoostCells(
        file: File,
        kind: LogKind,
        headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
        hack5120Fallback: Boolean = false,
    ): Map<Int, DoubleArray> = extractLogBoost(file, kind, headers, hack5120Fallback).cells

    /** [extractBoostCells] with the pressure scale the same pass detected. */
    fun extractLogBoost(
        file: File,
        kind: LogKind,
        headers: LogHeaderConfig = LogHeaderConfig.DEFAULT,
        hack5120Fallback: Boolean = false,
    ): LogBoost {
        if (!file.isFile) return LogBoost.EMPTY
        return when (kind) {
            LogKind.ME7LOGGER_CSV, LogKind.MXT_LOGGER_CSV ->
                extractMe7StyleBoost(file, headers.me7, hack5120Fallback)
            // No 5120 sensor writes a DS1 log.
            LogKind.DS1_CSV -> LogBoost(extractDs1BoostCells(file, headers.med17), halfScale = false)
            LogKind.WIDEBAND_CSV, LogKind.UNKNOWN -> LogBoost.EMPTY
        }
    }

    internal fun stripBomAndQuotes(raw: String): String =
        raw.removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim().removeSurrounding("\"").trim()

    private fun extractMe7StyleBoost(
        file: File,
        me7Headers: Map<Me7LogFileContract.Header, String>,
        hack5120Fallback: Boolean,
    ): LogBoost {
        val preview = readPreviewLines(file, 80)
        if (preview.isEmpty()) return LogBoost.EMPTY
        val delim = detectCsvDelimiter(preview)
        val namesIdx = findMe7NamesRow(preview, delim)
        if (namesIdx < 0) return LogBoost.EMPTY
        val cols = splitHeaderColumns(preview[namesIdx], delim)
        val colByLower = buildColumnIndex(cols)

        val rpmCfg = me7Headers[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: Me7LogFileContract.RPM_COLUMN_LABEL
        val rpmCol = firstMatchingCol(colByLower, rpmCfg, Me7LogFileContract.RPM_COLUMN_LABEL, "nmot_w")
        val tpsCol = firstMatchingCol(
            colByLower,
            me7Headers[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: Me7LogFileContract.THROTTLE_PLATE_ANGLE_LABEL,
        )
        val dutyCol = firstMatchingCol(
            colByLower,
            me7Headers[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER] ?: Me7LogFileContract.WASTEGATE_DUTY_CYCLE_LABEL,
            "ldtvm_w",
        )
        val boostCol = firstMatchingCol(
            colByLower,
            me7Headers[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: Me7LogFileContract.ABSOLUTE_BOOST_PRESSURE_ACTUAL_LABEL,
        )
        val baroCol = firstMatchingCol(
            colByLower,
            me7Headers[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: Me7LogFileContract.BAROMETRIC_PRESSURE_LABEL,
        )
        // A log without the duty or throttle column has no cells, but its barometric pressure still tells its scale.
        val hasCells = rpmCol >= 0 && tpsCol >= 0 && dutyCol >= 0 && boostCol >= 0
        if (!hasCells && baroCol < 0) return LogBoost.EMPTY

        val maxNeededCol = maxOf(rpmCol, tpsCol, dutyCol, boostCol, baroCol)
        val cellBuffers = HashMap<Int, DoubleGrowable>()
        val baroSamples = ArrayList<Double>()

        file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
            var lineNo = 0
            while (lineNo <= namesIdx) {
                reader.readLine() ?: return LogBoost.EMPTY
                lineNo++
            }
            var line = reader.readLine()
            while (line != null) {
                if (line.isNotBlank()) {
                    val fields = splitRowUpTo(line, delim, maxNeededCol)
                    if (fields != null) {
                        val time = parseLogDouble(fields[0], delim)
                        if (time != null) {
                            val baro = if (baroCol >= 0) parseLogDouble(fields[baroCol], delim) else null
                            if (baro != null && baro > 0.0) {
                                baroSamples.add(baro)
                            }
                            if (!hasCells) {
                                line = reader.readLine()
                                continue
                            }
                            val rpm = parseLogDouble(fields[rpmCol], delim)
                            val tps = parseLogDouble(fields[tpsCol], delim)
                            val duty = parseLogDouble(fields[dutyCol], delim)
                            val absBoost = parseLogDouble(fields[boostCol], delim)
                            if (rpm != null && tps != null && duty != null && absBoost != null &&
                                tps >= WOT_TPS_THRESHOLD && rpm >= MIN_WOT_RPM
                            ) {
                                val effectiveBaro = baro ?: if (hack5120Fallback) DEFAULT_BARO_HPA / 2.0 else DEFAULT_BARO_HPA
                                val rawRel = absBoost - effectiveBaro
                                if (rawRel.isFinite() && rawRel > 0.0) {
                                    val key = binCell(rpm, duty)
                                    cellBuffers.getOrPut(key) { DoubleGrowable() }.add(rawRel)
                                }
                            }
                        }
                    }
                }
                line = reader.readLine()
            }
        }

        val pressureScale = LogPressureScale.fromBaro(baroSamples)
        val halfScale = when (pressureScale) {
            LogPressureScale.HALF -> true
            LogPressureScale.NORMAL -> false
            else -> null
        }
        val scale = when (pressureScale) {
            LogPressureScale.HALF -> 2.0
            LogPressureScale.NORMAL, LogPressureScale.DOUBLE -> 1.0
            null -> if (hack5120Fallback) 2.0 else 1.0
        }

        return LogBoost(
            cellBuffers.mapValues { (_, buf) -> buf.toScaledArray(scale) },
            halfScale,
            pressureScale,
        )
    }

    private fun extractDs1BoostCells(
        file: File,
        med17Headers: Map<Med17LogFileContract.Header, String>,
    ): Map<Int, DoubleArray> {
        val preview = readPreviewLines(file, 20)
        if (preview.size < 2) return emptyMap()
        val delim = detectCsvDelimiter(preview)
        val firstIdx = preview.indexOfFirst { it.isNotBlank() }
        if (firstIdx < 0) return emptyMap()
        val namesIdx = (firstIdx + 1 until preview.size).firstOrNull {
            preview[it].isNotBlank() && preview[it].trimEnd(',', ';').isNotBlank()
        } ?: return emptyMap()

        val rawCols = splitHeaderColumns(preview[namesIdx], delim)
        val colByLower = buildDs1ColumnIndex(rawCols)

        val rpmCol = firstMatchingCol(
            colByLower,
            med17Headers[Med17LogFileContract.Header.RPM_COLUMN_HEADER] ?: Med17LogFileContract.RPM_COLUMN_LABEL,
            "nmot",
        )
        val tpsCol = firstMatchingCol(
            colByLower,
            med17Headers[Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: Med17LogFileContract.THROTTLE_PLATE_ANGLE_LABEL,
        )
        val dutyCol = firstMatchingCol(
            colByLower,
            med17Headers[Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER] ?: Med17LogFileContract.WASTEGATE_DUTY_CYCLE_LABEL,
            med17Headers[Med17LogFileContract.Header.LDR_DUTY_CYCLE_HEADER] ?: Med17LogFileContract.LDR_DUTY_CYCLE_LABEL,
        )
        val boostCol = firstMatchingCol(
            colByLower,
            med17Headers[Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER] ?: Med17LogFileContract.PRE_THROTTLE_PRESSURE_LABEL,
            med17Headers[Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: Med17LogFileContract.ABSOLUTE_BOOST_PRESSURE_ACTUAL_LABEL,
        )
        val baroCol = firstMatchingCol(
            colByLower,
            med17Headers[Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: Med17LogFileContract.BAROMETRIC_PRESSURE_LABEL,
        )
        if (rpmCol < 0 || tpsCol < 0 || dutyCol < 0 || boostCol < 0) return emptyMap()

        val maxNeededCol = maxOf(rpmCol, tpsCol, dutyCol, boostCol, baroCol)
        val cellBuffers = HashMap<Int, DoubleGrowable>()

        file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
            var lineNo = 0
            while (lineNo <= namesIdx) {
                reader.readLine() ?: return emptyMap()
                lineNo++
            }
            var line = reader.readLine()
            while (line != null) {
                if (line.isNotBlank()) {
                    val fields = splitRowUpTo(line, delim, maxNeededCol)
                    if (fields != null) {
                        val time = parseLogDouble(fields[0], delim)
                        if (time != null) {
                            val rpm = parseLogDouble(fields[rpmCol], delim)
                            val tps = parseLogDouble(fields[tpsCol], delim)
                            val duty = parseLogDouble(fields[dutyCol], delim)
                            val absBoost = parseLogDouble(fields[boostCol], delim)
                            val baro = if (baroCol >= 0) parseLogDouble(fields[baroCol], delim) else null
                            if (rpm != null && tps != null && duty != null && absBoost != null &&
                                tps >= WOT_TPS_THRESHOLD && rpm >= MIN_WOT_RPM
                            ) {
                                val relBoost = absBoost - (baro ?: DEFAULT_BARO_HPA)
                                if (relBoost.isFinite() && relBoost > 0.0) {
                                    val key = binCell(rpm, duty)
                                    cellBuffers.getOrPut(key) { DoubleGrowable() }.add(relBoost)
                                }
                            }
                        }
                    }
                }
                line = reader.readLine()
            }
        }

        return cellBuffers.mapValues { (_, buf) -> buf.toScaledArray(1.0) }
    }

    internal fun readPreviewLines(file: File, limit: Int): List<String> {
        val out = ArrayList<String>(limit)
        file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
            while (out.size < limit) {
                val line = reader.readLine() ?: break
                out.add(line)
            }
        }
        return out
    }

    internal fun findMe7NamesRow(preview: List<String>, delim: Char): Int {
        for (i in preview.indices) {
            val cleaned = preview[i].removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim()
            if (cleaned.isEmpty() || cleaned.startsWith(";") || cleaned.startsWith("#")) continue
            val first = cleaned.substringBefore(delim).trim().removeSurrounding("\"").trim()
            if (first.startsWith("TIME", ignoreCase = true) && delim in cleaned) {
                return i
            }
        }
        return -1
    }

    internal fun splitHeaderColumns(line: String, delim: Char): List<String> =
        line.split(delim).map(::stripBomAndQuotes)

    internal fun buildColumnIndex(cols: List<String>): Map<String, Int> {
        val map = HashMap<String, Int>(cols.size * 2)
        for (i in cols.indices) {
            val key = cols[i].lowercase(Locale.ROOT)
            if (key.isNotEmpty() && key !in map) {
                map[key] = i
            }
        }
        return map
    }

    internal fun buildDs1ColumnIndex(rawCols: List<String>): Map<String, Int> {
        val map = HashMap<String, Int>(rawCols.size * 3)
        for (i in rawCols.indices) {
            val raw = rawCols[i].lowercase(Locale.ROOT)
            val extracted = Med17LogParser.extractSignalName(rawCols[i]).trim().lowercase(Locale.ROOT)
            if (extracted.isNotEmpty() && extracted !in map) {
                map[extracted] = i
            }
            if (raw.isNotEmpty() && raw !in map) {
                map[raw] = i
            }
        }
        return map
    }

    internal fun firstMatchingCol(colByLower: Map<String, Int>, vararg candidates: String): Int {
        for (c in candidates) {
            val idx = colByLower[c.trim().lowercase(Locale.ROOT)]
            if (idx != null) return idx
        }
        return -1
    }

    /**
     * Fast non-regex CSV row splitter up to [maxIndex] (inclusive); handles simple quoted fields.
     * Returns null when the row has fewer than `maxIndex + 1` columns.
     */
    internal fun splitRowUpTo(line: String, delim: Char, maxIndex: Int): Array<String>? {
        val needed = maxIndex + 1
        val out = Array(needed) { "" }
        var col = 0
        var start = 0
        var inQuotes = false
        val len = line.length
        var i = 0
        while (i < len) {
            val ch = line[i]
            if (ch == '"') {
                inQuotes = !inQuotes
            } else if (ch == delim && !inQuotes) {
                out[col] = line.substring(start, i)
                col++
                if (col >= needed) return out
                start = i + 1
            }
            i++
        }
        out[col] = line.substring(start, len)
        col++
        return if (col >= needed) out else null
    }

    internal class DoubleGrowable(initialCapacity: Int = 16) {
        private var data = DoubleArray(initialCapacity)
        var size: Int = 0
            private set

        fun add(value: Double) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        fun toScaledArray(scale: Double): DoubleArray {
            val result = DoubleArray(size)
            if (scale == 1.0) {
                System.arraycopy(data, 0, result, 0, size)
            } else {
                for (i in 0 until size) {
                    result[i] = data[i] * scale
                }
            }
            return result
        }
    }
}
