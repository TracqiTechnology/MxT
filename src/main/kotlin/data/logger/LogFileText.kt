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
internal fun File.readLogLines(): List<String> {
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

/**
 * Index of the names row of a logger CSV: the first line starting with `TIME`/`TimeStamp`
 * (ME7-Logger puts an uncommented info block above it), else the first line that is not blank
 * or a `;` / `#` comment.
 */
internal fun List<String>.indexOfLogNamesRow(): Int {
    fun isData(l: String) = l.isNotBlank() && !l.startsWith(";") && !l.startsWith("#")
    return indexOfFirst { isData(it) && it.trim().startsWith("TIME", ignoreCase = true) && it.contains(',') }
        .takeIf { it >= 0 } ?: indexOfFirst { isData(it) }
}
