package data.parser.me7log

import data.contract.Me7LogFileContract
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import data.logger.readLogLines
import domain.model.drivetrain.GearRow
import org.apache.commons.csv.CSVFormat
import java.io.File
import java.io.StringReader

/**
 * Reads aligned positive finite engine-speed and road-speed rows from an ME7/MxT CSV log for gear detection.
 *
 * Column priority:
 * - RPM: configured [Me7LogFileContract.Header.RPM_COLUMN_HEADER], else `nmot`, else `nmot_w`.
 * - Speed (km/h): `vfzg_w`, then `vfil_w`, then `vfzg`.
 * - `gangi` is deliberately ignored because ME7 derives it from the very `NVQUOT*` bands being calibrated
 *   (ME7 Funktionsrahmen me7/me7-raw.txt:104252-104302).
 */
object GearLogParser {

    private val SPEED_CANDIDATES = listOf("vfzg_w", "vfil_w", "vfzg")

    fun parse(
        file: File,
        headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
    ): List<GearRow> {
        val lines = file.readLogLines()
        if (lines.isEmpty()) return emptyList()
        val delimiter = detectCsvDelimiter(lines)
        val configuredRpm = headers[Me7LogFileContract.Header.RPM_COLUMN_HEADER]?.trim()?.takeIf { it.isNotEmpty() }
        val rpmCandidates = listOfNotNull(configuredRpm, "nmot", "nmot_w").distinctBy { it.lowercase() }

        val format = CSVFormat.RFC4180.withDelimiter(delimiter)
        StringReader(lines.joinToString("\n")).use { reader ->
            val iterator = format.parse(reader).iterator()
            var rpmIndex = -1
            var speedIndex = -1

            while (iterator.hasNext()) {
                val record = iterator.next()
                if (record.size() < 2) continue
                val cells = Array(record.size()) { i ->
                    record.get(i).removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim()
                }
                if (cells[0].startsWith("#") || cells[0].startsWith(";")) continue
                val foundRpm = firstMatchingColumn(cells, rpmCandidates)
                val foundSpeed = firstMatchingColumn(cells, SPEED_CANDIDATES)
                if (foundRpm >= 0 && foundSpeed >= 0) {
                    rpmIndex = foundRpm
                    speedIndex = foundSpeed
                    break
                }
            }

            if (rpmIndex < 0 || speedIndex < 0) return emptyList()

            val rows = ArrayList<GearRow>()
            var rowNumber = 0
            while (iterator.hasNext()) {
                val record = iterator.next()
                rowNumber++
                if (rpmIndex >= record.size() || speedIndex >= record.size()) continue
                val rpm = parseLogDouble(record.get(rpmIndex), delimiter) ?: continue
                val speed = parseLogDouble(record.get(speedIndex), delimiter) ?: continue
                if (rpm > 0.0 && speed > 0.0) {
                    rows.add(GearRow(rpm = rpm, speedKmh = speed, rowNumber = rowNumber))
                }
            }
            return rows
        }
    }

    private fun firstMatchingColumn(cells: Array<String>, candidates: List<String>): Int {
        for (candidate in candidates) {
            val idx = cells.indexOfFirst { it.equals(candidate, ignoreCase = true) }
            if (idx >= 0) return idx
        }
        return -1
    }
}
