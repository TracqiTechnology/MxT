package data.parser.me7log

import data.contract.Me7LogFileContract
import java.io.File
import java.util.Locale

/** The column an ME7 LDRPID log's boost setpoint was read from ([column] null: the log has none) and the logger definition it names. */
data class SetpointSource(val file: String, val column: String?, val ecuDefinition: String?) {
    companion object {
        /**
         * The logger definition's factor for [symbol] (hPa per count), read from the `.ecu` the log names when that
         * file sits beside the log; null when it cannot be read. Never a built-in number: a plsol of one definition
         * counts in 10 hPa, another in 20.
         *
         * A definition line reads `name, {alias}, address, size, mask, {unit}, flags, flags, factor, offset, {text}`.
         */
        fun definitionFactor(logFolder: File?, ecuDefinition: String?, symbol: String): Double? {
            if (logFolder == null || ecuDefinition.isNullOrBlank()) return null
            val definition = File(logFolder, ecuDefinition).takeIf { it.isFile } ?: return null
            return runCatching {
                definition.useLines(Charsets.ISO_8859_1) { lines ->
                    lines.firstNotNullOfOrNull { line ->
                        val fields = line.split(',')
                        if (fields.firstOrNull()?.trim() != symbol) null
                        else fields.getOrNull(8)?.trim()?.toDoubleOrNull()?.takeIf { it > 0.0 }
                    }
                }
            }.getOrNull()
        }

        /**
         * The line over the PID analysis: which column each log's setpoint came from, e.g.
         * "Setpoint from plsol_w on 1 of 2 logs, plsol on 1 of 2 logs (byte resolution)". [folderOf] is where a log's
         * definition would sit; plsol's step is named only when every log that used it reads the same factor.
         */
        fun describe(sources: List<SetpointSource>, folderOf: (SetpointSource) -> File?): String? {
            if (sources.isEmpty()) return null
            val total = sources.size
            val noun = if (total == 1) "log" else "logs"
            val parts = listOf(Me7LogFileContract.SETPOINT_WORD_LABEL, Me7LogFileContract.SETPOINT_BYTE_LABEL).mapNotNull { column ->
                val used = sources.filter { it.column == column }
                if (used.isEmpty()) return@mapNotNull null
                val base = "$column on ${used.size} of $total $noun"
                if (column != Me7LogFileContract.SETPOINT_BYTE_LABEL) return@mapNotNull base
                val steps = used.map { definitionFactor(folderOf(it), it.ecuDefinition, column) }.distinct()
                val step = steps.singleOrNull()
                if (step == null) "$base (byte resolution)"
                else "$base (${if (step == Math.rint(step)) step.toLong().toString() else String.format(Locale.ROOT, "%s", step)} hPa steps)"
            }
            return if (parts.isEmpty()) "No setpoint column in these logs" else "Setpoint from " + parts.joinToString(", ")
        }
    }
}
