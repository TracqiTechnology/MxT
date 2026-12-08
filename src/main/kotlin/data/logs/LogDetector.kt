package data.logs

import data.contract.AfrLogFileContract
import data.logger.indexOfLogNamesRow
import data.logger.readLogLines
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Recognises a log file from its content and reads the facts it states about itself. */
object LogDetector {
    private val ME7_STARTED = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss.SSS")
    private val ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME
    private val MXT_STARTED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val DS1_NAME_DATE = Regex("""(\d{4})-(\d{2})-(\d{2})_(\d{2})\.(\d{2})\.(\d{2})""")
    private val REQUESTED_WAS = Regex("""\s*\(requested was .*\)\s*$""")
    private val ME7_FIELD = Regex("""^\s*([A-Za-z]+)\s*=\s*(.*)$""")

    fun inspect(file: File): LogFacts {
        if (!file.isFile) return unknown("not a file")
        if (file.length() == 0L) return unknown("the file is empty")
        if (looksBinary(file)) return unknown("a binary file, not a CSV log")
        val lines = try {
            file.readLogLines()
        } catch (e: Exception) {
            return unknown("could not be read: ${e.message}")
        }
        val first = lines.firstOrNull { it.isNotBlank() }?.trim() ?: return unknown("the file has no text")
        return when {
            first.startsWith("DS1 firmware", ignoreCase = true) -> ds1(file, lines)
            lines.take(5).any { it.trim().startsWith("; MxT Logger Export") } -> mxt(lines)
            isWideband(lines) -> wideband(lines)
            else -> me7Logger(lines)
        }
    }

    private fun unknown(reason: String) = LogFacts(kind = LogKind.UNKNOWN, reason = reason)

    private fun looksBinary(file: File): Boolean {
        val head = ByteArray(4096)
        val n = file.inputStream().use { it.read(head) }
        return (0 until maxOf(n, 0)).any { head[it].toInt() == 0 }
    }

    private fun isWideband(lines: List<String>): Boolean = lines.take(60).any { line ->
        listOf(
            AfrLogFileContract.TIMESTAMP, AfrLogFileContract.RPM_HEADER, AfrLogFileContract.TPS_HEADER,
            AfrLogFileContract.AFR_HEADER, AfrLogFileContract.BOOST_HEADER,
        ).all { line.contains("\"$it\"") || line.split(',').any { f -> f.trim() == it } }
    }

    // --- ME7Logger ---------------------------------------------------------------------------

    private fun me7Logger(lines: List<String>): LogFacts {
        val namesRow = lines.indexOfLogNamesRow()
        val hasNames = namesRow >= 0 && lines[namesRow].trim().startsWith("TIME", ignoreCase = true) &&
            lines[namesRow].contains(',')
        if (!hasNames) {
            val banner = lines.any { it.contains("Logfile created by ME7-Logger") }
            return unknown(
                if (banner) "has the ME7-Logger banner but no signal names row"
                else "no ME7Logger, Dyno Spectrum, MxT or Zeitronix header found",
            )
        }
        val header = lines.subList(0, namesRow)
        fun field(name: String): String? = header.firstNotNullOfOrNull { l ->
            ME7_FIELD.find(l)?.takeIf { it.groupValues[1] == name }?.groupValues?.get(2)
        }?.replace(REQUESTED_WAS, "")?.trim()?.ifEmpty { null }
        val started = header.firstNotNullOfOrNull { l ->
            l.takeIf { it.trim().startsWith("Log started at:") }?.substringAfter(':')?.trim()
        }?.let { runCatching { LocalDateTime.parse(it, ME7_STARTED).format(ISO) }.getOrNull() }
        val (rows, duration) = numericRows(lines, namesRow, ::plainTime)
        return LogFacts(
            kind = LogKind.ME7LOGGER_CSV,
            partNumber = field("PartNumber"), swVersion = field("SWVersion"),
            hwNumber = field("HWNumber"), swNumber = field("SWNumber"),
            startedAt = started, durationSeconds = duration, rows = rows,
            signals = signalNames(lines[namesRow]),
            headerLines = header.filter { it.isNotBlank() && !it.startsWith("####") },
        )
    }

    // --- MxT export --------------------------------------------------------------------------

    private fun mxt(lines: List<String>): LogFacts {
        val namesRow = lines.indexOfLogNamesRow()
        val header = if (namesRow > 0) lines.subList(0, namesRow) else lines.takeWhile { it.startsWith(";") }
        val started = header.firstNotNullOfOrNull { l ->
            l.takeIf { it.startsWith("; Log started at:") }?.substringAfter("at:")?.trim()
        }?.let { runCatching { LocalDateTime.parse(it, MXT_STARTED).format(ISO) }.getOrNull() }
        val (rows, duration) = if (namesRow >= 0) numericRows(lines, namesRow, ::plainTime) else 0 to null
        return LogFacts(
            kind = LogKind.MXT_LOGGER_CSV, startedAt = started, durationSeconds = duration, rows = rows,
            signals = if (namesRow >= 0) signalNames(lines[namesRow]) else emptyList(),
            headerLines = header,
        )
    }

    // --- Dyno Spectrum -----------------------------------------------------------------------

    private fun ds1(file: File, lines: List<String>): LogFacts {
        val firstIdx = lines.indexOfFirst { it.isNotBlank() }
        val meta = lines[firstIdx].split(',').map { it.trim() }
        val lastFlash = meta.getOrNull(4)?.removePrefix("Last flash:")?.trim()?.ifEmpty { null }
        val namesRow = (firstIdx + 1 until lines.size).firstOrNull { lines[it].isNotBlank() }
            ?: return unknown("a DS1 log without a signal names row")
        val started = DS1_NAME_DATE.find(file.name)?.destructured?.let { (y, mo, d, h, mi, s) ->
            "$y-$mo-${d}T$h:$mi:$s"
        }
        val (rows, duration) = numericRows(lines, namesRow, ::plainTime)
        return LogFacts(
            kind = LogKind.DS1_CSV,
            vin = meta.getOrNull(1)?.ifEmpty { null },
            ecuIdText = meta.getOrNull(2)?.ifEmpty { null },
            lastFlash = lastFlash,
            startedAt = started, durationSeconds = duration, rows = rows,
            signals = signalNames(lines[namesRow]),
            headerLines = lines.subList(firstIdx, namesRow),
        )
    }

    // --- Zeitronix ---------------------------------------------------------------------------

    private fun wideband(lines: List<String>): LogFacts {
        val namesRow = lines.indexOfFirst { it.contains("\"${AfrLogFileContract.TIMESTAMP}\"") }
            .takeIf { it >= 0 } ?: 0
        val (rows, duration) = numericRows(lines, namesRow, ::clockTime)
        return LogFacts(
            kind = LogKind.WIDEBAND_CSV, durationSeconds = duration, rows = rows,
            signals = signalNames(lines[namesRow]),
            headerLines = lines.subList(0, namesRow).filter { it.isNotBlank() },
        )
    }

    // --- shared ------------------------------------------------------------------------------

    private fun signalNames(row: String): List<String> =
        row.split(',').map { it.trim().trim('"') }.filter { it.isNotEmpty() }

    private fun plainTime(field: String): Double? = field.trim().toDoubleOrNull()

    /** `HH:mm:ss.SSS` as seconds of the day. */
    private fun clockTime(field: String): Double? {
        val p = field.trim().split(':')
        if (p.size != 3) return null
        val h = p[0].toDoubleOrNull() ?: return null
        val m = p[1].toDoubleOrNull() ?: return null
        val s = p[2].toDoubleOrNull() ?: return null
        return h * 3600 + m * 60 + s
    }

    /** Data rows after [namesRow] (those whose first field is a time) and the time they span; null when under two rows. */
    private fun numericRows(lines: List<String>, namesRow: Int, time: (String) -> Double?): Pair<Int, Double?> {
        var count = 0
        var first: Double? = null
        var last: Double? = null
        for (i in namesRow + 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val t = time(line.substringBefore(',')) ?: continue
            count++
            if (first == null) first = t
            last = t
        }
        val span = if (count >= 2 && first != null && last != null && last >= first) last - first else null
        return count to span
    }
}
