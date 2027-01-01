package data.logger

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Reads a logger CSV as text. ME7-Logger (a Windows program) writes Windows-1252/Latin-1
 * (`°C` is the single byte 0xB0), MxT's own [CsvExporter] writes UTF-8; a file that is valid
 * UTF-8 is read as UTF-8, anything else as ISO-8859-1.
 */
fun File.readLogLines(): List<String> {
    val bytes = readBytes()
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        String(bytes, Charsets.ISO_8859_1)
    }
    return text.lines()
}

private fun String.withoutLogBom(): String = trim().removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim()

internal fun cleanLogHeader(field: String): String = field.withoutLogBom().removeSurrounding("\"").trim()

/** A true Setup rename, or null when using the app's TIME names. */
fun configuredLogTimeName(name: String?): String? =
    name?.trim()?.takeIf { it.isNotEmpty() && !it.equals("TIME", ignoreCase = true) }

internal fun isLogTimeHeader(field: String, timeName: String?): Boolean {
    val name = cleanLogHeader(field)
    return name.startsWith("TIME", ignoreCase = true) || configuredLogTimeName(timeName)?.equals(name, ignoreCase = true) == true
}

private fun String.isLogText(): Boolean = isNotEmpty() && !startsWith(";") && !startsWith("#")

private fun String.firstLogField(delimiter: Char?): String =
    if (delimiter == null) substringBefore(',').substringBefore(';') else substringBefore(delimiter)

private fun String.hasLogDelimiter(delimiter: Char?): Boolean =
    if (delimiter == null) ',' in this || ';' in this else delimiter in this

/** Finds a time-led header without considering generic CSV rows. */
internal fun List<String>.indexOfTimedLogNamesRow(timeName: String?, delimiter: Char? = null): Int =
    indexOfFirst { line ->
        val clean = line.withoutLogBom()
        clean.isLogText() && clean.hasLogDelimiter(delimiter) &&
            isLogTimeHeader(clean.firstLogField(delimiter), timeName)
    }

/** Index of the time-led names row, falling back to the first nonblank, noncomment line for generic CSVs. */
fun List<String>.indexOfLogNamesRow(timeName: String? = null): Int =
    indexOfTimedLogNamesRow(timeName).takeIf { it >= 0 } ?: indexOfFirst { it.withoutLogBom().isLogText() }

/**
 * Detects whether a CSV log uses `;` (European Excel/ME7Logger export) or `,` as delimiter.
 * Ignores leading `;` comment lines such as `; MxT Logger Export`.
 */
fun detectCsvDelimiter(file: File, timeName: String? = null): Char = runCatching {
    file.bufferedReader(Charsets.ISO_8859_1).useLines { seq ->
        detectCsvDelimiter(seq.take(80).toList(), timeName)
    }
}.getOrDefault(',')

fun detectCsvDelimiter(lines: List<String>, timeName: String? = null): Char {
    if (configuredLogTimeName(timeName) != null) {
        val namesRow = lines.indexOfTimedLogNamesRow(timeName)
        if (namesRow >= 0) {
            val line = lines[namesRow]
            return if (line.count { it == ';' } > line.count { it == ',' }) ';' else ','
        }
    }
    for (rawLine in lines) {
        val cleaned = rawLine.withoutLogBom()
        if (!cleaned.isLogText()) continue
        val commas = cleaned.count { it == ',' }
        val semis = cleaned.count { it == ';' }
        val looksLikeHeader = isLogTimeHeader(cleaned.firstLogField(null), timeName) ||
            cleaned.contains("nmot", ignoreCase = true) ||
            cleaned.contains("Time(", ignoreCase = true) ||
            (cleaned.contains("AFR", ignoreCase = true) && cleaned.contains("RPM", ignoreCase = true))
        if (looksLikeHeader && (commas > 0 || semis > 0)) {
            return if (semis > commas) ';' else ','
        }
    }
    for (rawLine in lines) {
        val cleaned = rawLine.withoutLogBom()
        if (!cleaned.isLogText()) continue
        val commas = cleaned.count { it == ',' }
        val semis = cleaned.count { it == ';' }
        if (semis >= 2 && semis > commas) return ';'
        if (commas >= 2) return ','
    }
    return ','
}

fun parseLogDouble(raw: String, delimiter: Char = ','): Double? {
    val trimmed = raw.trim().removeSurrounding("\"").trim()
    if (trimmed.isEmpty()) return null
    val normalized = if (delimiter == ';' && ',' in trimmed && '.' !in trimmed) {
        trimmed.replace(',', '.')
    } else {
        trimmed
    }
    return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
}
