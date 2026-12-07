package data.logs

import data.model.EcuPlatform

/** Which kinds of log a car of each ECU family reads, as MxT reads logs today. */
object LogPolicy {
    sealed interface Verdict {
        data object Accepted : Verdict
        /** [text] is what the screen shows: the file, what it is, what this car reads. */
        data class Refused(val text: String) : Verdict
    }

    fun accepted(family: EcuPlatform): List<LogKind> = when (family) {
        // Open Loop pairs an ME7Logger log with a Zeitronix one on every family that has the screen.
        EcuPlatform.ME7 -> listOf(LogKind.ME7LOGGER_CSV, LogKind.MXT_LOGGER_CSV, LogKind.WIDEBAND_CSV)
        EcuPlatform.MED9, EcuPlatform.MOTRONIC -> listOf(LogKind.ME7LOGGER_CSV, LogKind.MXT_LOGGER_CSV)
        EcuPlatform.MED17 -> listOf(LogKind.DS1_CSV, LogKind.MXT_LOGGER_CSV)
    }

    /** "ME7Logger CSV, MxT Logger CSV, Zeitronix" */
    fun reads(family: EcuPlatform): String = accepted(family).joinToString(", ") { it.label }

    fun judge(fileName: String, facts: LogFacts, family: EcuPlatform): Verdict {
        if (!facts.recognised) {
            return Verdict.Refused(
                "$fileName isn't a log MxT reads (${facts.reason ?: "unrecognised file"}). " +
                    "Supported: ME7Logger CSV, Dyno Spectrum DS1, Zeitronix."
            )
        }
        if (facts.kind in accepted(family)) return Verdict.Accepted
        val kindText = facts.kind.impliedFamily
            ?.let { "a ${facts.kind.label} log (${it.shortName})" }
            ?: "a ${facts.kind.label} file"
        return Verdict.Refused("Refused $fileName: $kindText. This car is ${family.shortName}; it reads ${reads(family)}.")
    }
}
