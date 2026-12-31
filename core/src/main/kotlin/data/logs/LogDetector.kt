package data.logs

import data.contract.AfrLogFileContract
import data.logger.detectCsvDelimiter
import data.logger.indexOfLogNamesRow
import data.logger.indexOfTimedLogNamesRow
import data.logger.parseLogDouble
import data.logger.readLogLines
import data.parser.med17log.Ds1TimeColumn
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Recognises a log file from its content and reads the facts it states about itself. */
object LogDetector {
    private val ME7_STARTED = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss.SSS", java.util.Locale.ROOT)
    private val ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME
    private val MXT_STARTED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
    private val DS1_NAME_DATE = Regex("""(\d{4})-(\d{2})-(\d{2})_(\d{2})\.(\d{2})\.(\d{2})""")
    private val REQUESTED_WAS = Regex("""\s*\(requested was .*\)\s*$""")
    private val ME7_FIELD = Regex("""^\s*([A-Za-z]+)\s*=\s*(.*)$""")

    fun inspect(file: File): LogFacts = inspect(file, null)

    fun inspect(file: File, timeName: String?): LogFacts {
        if (!file.isFile) return unknown("not a file")
        if (file.length() == 0L) return unknown("the file is empty")
        if (looksBinary(file)) return unknown("a binary file, not a CSV log")
        val lines = try {
            file.readLogLines()
        } catch (e: Exception) {
            return unknown("could not be read: ${e.message}")
        }
        val first = lines.firstOrNull { it.isNotBlank() }?.let(::stripBom)?.trim() ?: return unknown("the file has no text")
        return when {
            first.startsWith("DS1 firmware", ignoreCase = true) -> ds1(file, lines, timeName)
            lines.take(5).any { stripBom(it).trim().startsWith("; MxT Logger Export") } -> mxt(lines, timeName)
            isWideband(lines) -> wideband(lines)
            else -> me7Logger(lines, timeName)
        }
    }

    private fun unknown(reason: String) = LogFacts(kind = LogKind.UNKNOWN, reason = reason)

    private fun looksBinary(file: File): Boolean {
        val head = ByteArray(4096)
        val n = file.inputStream().use { it.read(head) }
        return (0 until maxOf(n, 0)).any { head[it].toInt() == 0 }
    }

    private val WIDEBAND_HEADERS = listOf(
        AfrLogFileContract.TIMESTAMP, AfrLogFileContract.RPM_HEADER, AfrLogFileContract.TPS_HEADER,
        AfrLogFileContract.AFR_HEADER, AfrLogFileContract.BOOST_HEADER,
    )

    private fun stripBom(s: String): String =
        s.removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF")

    private fun stripBomAndQuotes(field: String): String =
        stripBom(field.trim()).removeSurrounding("\"").trim()

    /** Excel pads single-column header rows with trailing delimiters when re-saving a CSV. */
    private fun stripHeaderRowPadding(line: String): String =
        stripBom(line).trim().trimEnd(',', ';').trim()

    private fun isWidebandHeaderRow(line: String): Boolean {
        val delim = if (line.count { it == ';' } > line.count { it == ',' }) ';' else ','
        val fields = line.split(delim).map(::stripBomAndQuotes)
        return WIDEBAND_HEADERS.all { it in fields }
    }

    private fun isWideband(lines: List<String>): Boolean = lines.take(60).any(::isWidebandHeaderRow)

    // --- ME7Logger ---------------------------------------------------------------------------

    private fun me7Logger(lines: List<String>, timeName: String?): LogFacts {
        val delim = detectCsvDelimiter(lines, timeName)
        val namesRow = lines.indexOfTimedLogNamesRow(timeName, delim)
        if (namesRow < 0) {
            val banner = lines.any { it.contains("Logfile created by ME7-Logger") }
            return unknown(
                if (banner) "has the ME7-Logger banner but no signal names row"
                else "no ME7Logger, Dyno Spectrum, MxT or Zeitronix header found",
            )
        }
        val header = lines.subList(0, namesRow).map(::stripHeaderRowPadding)
        fun field(name: String): String? = header.firstNotNullOfOrNull { l ->
            ME7_FIELD.find(l)?.takeIf { it.groupValues[1] == name }?.groupValues?.get(2)
        }?.replace(REQUESTED_WAS, "")?.trim()?.ifEmpty { null }
        val started = header.firstNotNullOfOrNull { l ->
            l.takeIf { it.startsWith("Log started at:") }?.substringAfter(':')?.trim()
        }?.let { runCatching { LocalDateTime.parse(it, ME7_STARTED).format(ISO) }.getOrNull() }
        val (rows, duration) = numericRows(lines, namesRow, { plainTime(it, delim) }, delimiter = delim)
        return LogFacts(
            kind = LogKind.ME7LOGGER_CSV,
            partNumber = field("PartNumber"), swVersion = field("SWVersion"),
            hwNumber = field("HWNumber"), swNumber = field("SWNumber"),
            startedAt = started, durationSeconds = duration, rows = rows,
            signals = signalNames(lines[namesRow], delim),
            headerLines = header.filter { it.isNotBlank() && !it.startsWith("####") },
        )
    }

    // --- MxT export --------------------------------------------------------------------------

    private fun mxt(lines: List<String>, timeName: String?): LogFacts {
        val namesRow = lines.indexOfLogNamesRow(timeName)
        val delim = detectCsvDelimiter(lines, timeName)
        val header = (if (namesRow > 0) lines.subList(0, namesRow) else lines.takeWhile { stripBom(it).trim().startsWith(";") })
            .map(::stripHeaderRowPadding).filter { it.isNotBlank() }
        val started = header.firstNotNullOfOrNull { l ->
            l.takeIf { it.startsWith("; Log started at:") }?.substringAfter("at:")?.trim()
        }?.let { runCatching { LocalDateTime.parse(it, MXT_STARTED).format(ISO) }.getOrNull() }
        val (rows, duration) = if (namesRow >= 0) numericRows(lines, namesRow, { plainTime(it, delim) }, delimiter = delim) else 0 to null
        return LogFacts(
            kind = LogKind.MXT_LOGGER_CSV, startedAt = started, durationSeconds = duration, rows = rows,
            signals = if (namesRow >= 0) signalNames(lines[namesRow], delim) else emptyList(),
            headerLines = header,
        )
    }

    // --- Dyno Spectrum -----------------------------------------------------------------------

    private fun ds1(file: File, lines: List<String>, timeName: String?): LogFacts {
        val firstIdx = lines.indexOfFirst { it.isNotBlank() }
        val delim = detectCsvDelimiter(lines, timeName)
        val meta = stripBom(lines[firstIdx]).split(delim).map(::stripBomAndQuotes)
        val lastFlash = meta.getOrNull(4)?.removePrefix("Last flash:")?.trim()?.ifEmpty { null }
        val namesRow = (firstIdx + 1 until lines.size).firstOrNull { it -> lines[it].isNotBlank() && lines[it].trimEnd(',', ';').isNotBlank() }
            ?: return unknown("a DS1 log without a signal names row")
        val started = DS1_NAME_DATE.find(file.name)?.destructured?.let { (y, mo, d, h, mi, s) ->
            "$y-$mo-${d}T$h:$mi:$s"
        }
        val times = ArrayList<Double>()
        val (rows, rawDuration) = numericRows(lines, namesRow, { cell ->
            plainTime(cell, delim)?.also { if (times.size < 512) times.add(it) }
        }, delimiter = delim)
        val duration = rawDuration?.times(Ds1TimeColumn.secondsPerUnit(times))
        return LogFacts(
            kind = LogKind.DS1_CSV,
            vin = meta.getOrNull(1)?.ifEmpty { null },
            ecuIdText = meta.getOrNull(2)?.ifEmpty { null },
            lastFlash = lastFlash,
            startedAt = started, durationSeconds = duration, rows = rows,
            signals = signalNames(lines[namesRow], delim),
            headerLines = lines.subList(firstIdx, namesRow).map(::stripHeaderRowPadding).filter { it.isNotBlank() },
        )
    }

    // --- Zeitronix ---------------------------------------------------------------------------

    private fun wideband(lines: List<String>): LogFacts {
        val namesRow = lines.take(60).indexOfFirst(::isWidebandHeaderRow).takeIf { it >= 0 } ?: 0
        val headerLine = lines[namesRow]
        val delim = if (headerLine.count { it == ';' } > headerLine.count { it == ',' }) ';' else ','
        val signals = signalNames(headerLine, delim)
        val timeCol = signals.indexOf(AfrLogFileContract.TIMESTAMP).coerceAtLeast(0)
        val (rows, duration) = numericRows(lines, namesRow, { clockTime(it, delim) }, timeColumn = timeCol, wrapDay = true, delimiter = delim)
        return LogFacts(
            kind = LogKind.WIDEBAND_CSV, durationSeconds = duration, rows = rows,
            signals = signals,
            headerLines = lines.subList(0, namesRow).map(::stripHeaderRowPadding).filter { it.isNotBlank() },
        )
    }

    // --- shared ------------------------------------------------------------------------------

    private fun signalNames(row: String, delimiter: Char = ','): List<String> =
        row.split(delimiter).map(::stripBomAndQuotes).filter { it.isNotEmpty() }

    private fun plainTime(field: String, delimiter: Char = ','): Double? = parseLogDouble(field, delimiter)

    /** `HH:mm:ss.SSS` as seconds of the day. */
    private fun clockTime(field: String, delimiter: Char = ','): Double? {
        val p = field.trim().removeSurrounding("\"").split(':')
        if (p.size != 3) return null
        val h = parseLogDouble(p[0], delimiter) ?: return null
        val m = parseLogDouble(p[1], delimiter) ?: return null
        val s = parseLogDouble(p[2], delimiter) ?: return null
        return (h * 3600 + m * 60 + s).takeIf { it.isFinite() }
    }

    /** Data rows after [namesRow] (those whose [timeColumn] field is a time) and the time they span; null when under two rows. */
    private fun numericRows(
        lines: List<String>,
        namesRow: Int,
        time: (String) -> Double?,
        timeColumn: Int = 0,
        wrapDay: Boolean = false,
        delimiter: Char = ',',
    ): Pair<Int, Double?> {
        var count = 0
        var first: Double? = null
        var last: Double? = null
        var dayOffset = 0.0
        for (i in namesRow + 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val field = if (timeColumn == 0) line.substringBefore(delimiter) else line.split(delimiter).getOrNull(timeColumn) ?: continue
            val raw = time(field) ?: continue
            if (wrapDay && last != null && raw + dayOffset < last - 43200.0) {
                dayOffset += 86400.0
            }
            val t = raw + dayOffset
            count++
            if (first == null) first = t
            last = t
        }
        val span = if (count >= 2 && first != null && last != null && last >= first) last - first else null
        return count to span
    }
}
