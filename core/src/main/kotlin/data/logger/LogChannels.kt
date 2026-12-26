package data.logger

import data.parser.med17log.Med17LogParser

/**
 * The first of [names] a variable is called, by its own name or by the signal name inside its brackets
 * (DS1 writes "Engine speed (nmot_w)").
 */
fun List<LogVariable>.findChannel(names: List<String>): LogVariable? = names.distinct().firstNotNullOfOrNull { name ->
    firstOrNull { it.name.equals(name, ignoreCase = true) || Med17LogParser.extractSignalName(it.name).equals(name, ignoreCase = true) }
}
