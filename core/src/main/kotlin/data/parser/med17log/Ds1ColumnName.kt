package data.parser.med17log

import data.logger.cleanLogHeader

/** A DS1 column answers to its full header and to the signal name between parentheses. */
internal data class Ds1ColumnName(val raw: String, val signal: String) {
    fun matches(name: String, ignoreCase: Boolean = false): Boolean =
        raw.equals(name, ignoreCase) || signal.equals(name, ignoreCase)

    companion object {
        private val groups = Regex("\\(([^)]+)\\)")

        fun read(field: String): Ds1ColumnName {
            val raw = cleanLogHeader(field)
            val parts = groups.findAll(raw).toList()
            val signal = parts.getOrNull((parts.size - 2).coerceAtLeast(0))?.groupValues?.get(1)?.trim()
            return Ds1ColumnName(raw, signal?.ifEmpty { raw } ?: raw)
        }
    }
}
