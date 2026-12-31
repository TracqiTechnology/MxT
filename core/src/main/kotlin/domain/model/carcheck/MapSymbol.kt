package domain.model.carcheck

import data.parser.xdf.TableDefinition

private val bracketed = Regex("""[(\[]([A-Z][A-Z0-9_]{2,})[)\]]""")
private val notSymbols = setOf("MAIN", "HEX", "BAR", "RPM")
private val boschName = Regex("""[A-Z][A-Z0-9]{3,}""")
private val asap2Name = Regex("""[A-Za-z][A-Za-z0-9]*(_[A-Za-z0-9]+)+(\[\d+])?""")
private val qualifiedName = Regex("""([A-Za-z][A-Za-z0-9_]*\.)*[A-Za-z][A-Za-z0-9_]*(\[\d+])?""")
private val arrayIndex = Regex("""_\d+_$""")

/**
 * The Bosch or ASAP2 name of [definition]'s map: the title itself when it is one word, else the name the title or
 * the description carries. A title that carries none is returned as it is.
 */
internal fun mapSymbol(definition: TableDefinition): String {
    val title = definition.tableName.trim()
    val words = title.split(' ').filter(String::isNotEmpty)
    if (words.size < 2) return symbol(title) ?: title
    bracketed.findAll(title).map { it.groupValues[1] }.firstOrNull { it !in notSymbols }?.let { return it }
    listOf(words.first(), words.last()).firstNotNullOfOrNull(::symbol)?.let { return it }
    val description = definition.tableDescription.trim()
    if (description != title) symbol(description.substringBefore(' '))?.let { return it }
    return ds1Symbol(title) ?: title
}

/** The symbol [word] names, without the module before it or the array index after it, or null when it names none. */
private fun symbol(word: String): String? {
    if (!qualifiedName.matches(word)) return null
    val name = word.substringAfterLast('.').replace(arrayIndex, "")
    return name.takeIf { boschName.matches(it) || asap2Name.matches(it) }
}

/** The DS1 titles that name no symbol, by the names MED17 gives the same maps (`Ds1MapWriteTargetPolicy`). */
private fun ds1Symbol(title: String): String? = when {
    title.startsWith("PFI share normal op HOM warm", ignoreCase = true) -> "InjSys_facPrtnPfiGdiHomNrmWrm_GM"
    title.startsWith("PFI share normal op HOM avg temp", ignoreCase = true) -> "InjSys_facPrtnPfiGdiHomNrm_GM"
    title.contains("GDI+-PFI ex cam control/std valve lift (MAIN)", ignoreCase = true) -> "IgCtl_agGDIPFIOut_GM"
    title.contains("GDI ex cam control/std valve lift (MAIN)", ignoreCase = true) -> "IgCtl_agGDIout_GM"
    else -> null
}
