package data.parser.me7log

import data.contract.Me7LogFileContract
import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVRecord
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

/**
 * Reads the columns the WDKUGDN calculation takes from the logs of its tool: nmot, wdkba and the intake cam angle (°KW).
 * Every column is found through Setup → Log Headers ([Me7LogFileContract.Header.header]), none by a fixed name, as
 * [KfvpdksdLogParser] and [Me7LogParser] do. The cam angle is [Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER]
 * (default wnwsrm_w, the variable the ECU addresses KFURL and KFPRG by); a user who logs wnwi_w names it there.
 *
 * A file that lacks one of the columns is not read: it is listed in [Parsed.lacking] with the headers it lacks, and
 * [Parsed.refusal] says so. The header row is found by scanning, since an ME7Logger file starts with a preamble.
 */
object WdkugdnLogParser {
    class Sample(val rpm: Double, val throttle: Double, val cam: Double)

    /** The usable rows of one file. */
    class Log(val name: String, val samples: List<Sample>)

    class Parsed(
        /** The files that carry every column, in order. */
        val logs: List<Log>,
        /** File name to the headers it lacks, for every file read that lacks one. */
        val lacking: Map<String, List<Me7LogFileContract.Header>>,
    ) {
        /** Why the logs cannot be used (naming the file, the column and where it is set), or null when every file can be. */
        val refusal: String? get() = refusalReason(lacking)
    }

    private val required = listOf(
        Me7LogFileContract.Header.RPM_COLUMN_HEADER,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER,
        Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER,
    )

    fun parse(files: List<File>): Parsed {
        val logs = ArrayList<Log>()
        val lacking = linkedMapOf<String, List<Me7LogFileContract.Header>>()
        for (file in files) {
            val outcome = runCatching { read(file) }.getOrNull()
            if (outcome == null) {
                lacking[file.name] = required
            } else if (outcome.second.isNotEmpty()) {
                lacking[file.name] = outcome.second
            } else {
                logs.add(Log(file.name, outcome.first))
            }
        }
        return Parsed(logs, lacking)
    }

    fun refusalReason(lacking: Map<String, List<Me7LogFileContract.Header>>): String? {
        if (lacking.isEmpty()) return null
        val detail = lacking.entries.take(3).joinToString(" ") { (file, missing) ->
            "$file lacks ${missing.joinToString { "${it.header} (${it.title})" }}."
        } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
        return "$detail The cam angle is read from the logs of this tool: name the columns in Setup → Log Headers, or remove the file."
    }

    /** The samples of [file] and the required headers its header row lacks. */
    private fun read(file: File): Pair<List<Sample>, List<Me7LogFileContract.Header>> {
        InputStreamReader(FileInputStream(file), Charsets.ISO_8859_1).use { reader ->
            val names = required.map { it.header }
            val iterator = CSVFormat.RFC4180.parse(reader).iterator()
            val seen = BooleanArray(required.size)
            var at: IntArray? = null
            while (iterator.hasNext() && at == null) {
                val record = iterator.next()
                val found = IntArray(required.size) { -1 }
                for (i in 0 until record.size()) {
                    val k = names.indexOf(record.get(i).trim())
                    if (k >= 0 && found[k] < 0) found[k] = i
                }
                found.forEachIndexed { k, i -> if (i >= 0) seen[k] = true }
                if (found[0] >= 0) at = found
            }
            val header = at
            if (header == null || header.any { it < 0 }) {
                val missing = if (header == null) required.filterIndexed { k, _ -> !seen[k] } else required.filterIndexed { k, _ -> header[k] < 0 }
                return emptyList<Sample>() to missing.ifEmpty { required }
            }
            val samples = ArrayList<Sample>()
            while (iterator.hasNext()) {
                val record = iterator.next()
                val rpm = number(record, header[0]) ?: continue
                val throttle = number(record, header[1]) ?: continue
                val cam = number(record, header[2]) ?: continue
                samples.add(Sample(rpm, throttle, cam))
            }
            return samples to emptyList()
        }
    }

    private fun number(record: CSVRecord, at: Int): Double? =
        if (at < record.size()) record.get(at).trim().toDoubleOrNull()?.takeIf { it.isFinite() } else null
}
