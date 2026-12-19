package data.logs

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import ecu.registry.EcuModules

/**
 * Which ECU families a log can belong to, so a car can be started from a log without asking. Nothing is
 * guessed: the evidence is what the log states about itself and which families read its kind.
 *
 * Evidence, first match wins:
 *  1. the kind belongs to one family only (a DS1 log is a MED17 log);
 *  2. the log's ECU part number is listed by profiles of exactly one family (same 6-character floor as
 *     [data.project.EcuDetector], so a short number cannot match by accident);
 *  3. the families whose module reads the kind.
 *
 * One candidate is an answer, several are a question for the user, none means the log is not one MxT reads.
 */
object LogFamilyDetector {
    private const val MIN_PART_NUMBER = 6

    fun candidates(facts: LogFacts, profiles: List<ConfigurationProfile>): List<EcuPlatform> {
        if (!facts.recognised) return emptyList()
        facts.kind.impliedFamily?.let { return listOf(it) }
        val partNumber = facts.partNumber?.trim()?.takeIf { it.isNotEmpty() }
        if (partNumber != null) {
            val byPartNumber = profiles
                .filter { profile ->
                    profile.ecuPartNumbers.any { it.length >= MIN_PART_NUMBER && partNumber.contains(it, ignoreCase = true) }
                }
                .mapNotNull { profile -> EcuModules.all.map { it.platform }.firstOrNull { it.name == profile.ecuPlatform } }
                .distinct()
            if (byPartNumber.size == 1) return byPartNumber
        }
        return EcuModules.all.map { it.platform }.filter { facts.kind in LogPolicy.accepted(it) }
    }
}
