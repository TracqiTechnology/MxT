package data.logs

import data.project.Car
import data.project.revLabel

/** How a check of a log against its car came out: a match, a mismatch, or "not checked" because the car lacks the value. */
enum class Tone { OK, BAD, WARN }

/** A sentence the screen shows with a lime, coral or amber mark. */
data class Verdict(val tone: Tone, val text: String)

/** What the last-flashed file name of a DS1 log says about the car's revisions. */
sealed interface FlashVerdict {
    /** The name is that of one revision's file. */
    data class Named(val revision: Int) : FlashVerdict

    /** The name is not one of this car's revisions' file names. */
    data object Unknown : FlashVerdict

    /** The name is the file name of more than one revision. */
    data class Several(val revisions: List<Int>) : FlashVerdict

    companion object {
        const val UNKNOWN_BANNER = "Last-flashed file's name isn't one of this car's revisions"
    }
}

/**
 * The checks of a log against the car that holds it (Admiral rulings: show a value only when the log or the car
 * carries it). A check the log has nothing to compare returns null; a car without the value says "not checked".
 */
object LogVerdicts {
    /** What a VW part number ends with after its nine digits and letters: the S of 1K0907115S. */
    private val INDEX_LETTERS = Regex("[A-Z]{1,2}")

    /**
     * True when [onCar] is [other] without its index letters. Cars made from a MED9 BIN used to be recorded that way:
     * such a record can't tell 1K0907115S from 1K0907115J, so a check against it says so instead of "another ECU".
     */
    fun lacksIndexLetters(onCar: String, other: String): Boolean =
        part(onCar).lastOrNull()?.isDigit() == true && part(other).startsWith(part(onCar)) &&
            part(other).removePrefix(part(onCar)).matches(INDEX_LETTERS)

    fun noIndexLetters(onCar: String) = "Not checked: this car's part number has no index letter ($onCar)"

    private fun part(s: String) = s.filterNot { it.isWhitespace() }.uppercase()

    /** ME7Logger header PartNumber against [Car.partNumber]. Null when the log is not an ME7Logger log or has no part number. */
    fun ecu(car: Car, facts: LogFacts): Verdict? {
        if (facts.kind != LogKind.ME7LOGGER_CSV) return null
        val inLog = facts.partNumber?.takeIf { it.isNotBlank() } ?: return null
        val onCar = car.partNumber?.takeIf { it.isNotBlank() }
            ?: return Verdict(Tone.WARN, "Not checked: this car has no part number on record")
        return when {
            part(inLog) == part(onCar) -> Verdict(Tone.OK, "ECU in the log is this car's")
            lacksIndexLetters(onCar, inLog) -> Verdict(Tone.WARN, noIndexLetters(onCar))
            else -> Verdict(Tone.BAD, OTHER_ECU)
        }
    }

    const val OTHER_ECU = "ECU in the log is not this car's"

    /** True when the log names an ECU part number and the car's differs: the log is another ECU's, not read by default. */
    fun otherEcu(car: Car, facts: LogFacts): Boolean = ecu(car, facts)?.tone == Tone.BAD

    /** DS1 VIN against [Car.vin], case-insensitive and exact. Null when the log is not a DS1 log or carries no VIN. */
    fun vin(car: Car, facts: LogFacts): Verdict? {
        if (facts.kind != LogKind.DS1_CSV) return null
        val inLog = facts.vin?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val onCar = car.vin?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Verdict(Tone.WARN, "VIN not checked: this car has no VIN on record")
        return if (inLog.equals(onCar, ignoreCase = true)) Verdict(Tone.OK, "VIN in the log is this car's")
        else Verdict(Tone.BAD, "VIN in the log is not this car's")
    }

    /** The file name of a path as the DS1 carries it (a card path with either separator). */
    fun baseName(path: String): String = path.trim().replace('\\', '/').substringAfterLast('/').trim()

    /**
     * The base name of the DS1's last-flashed file against each revision's source file name and BIN file name.
     * Null when the log is not a DS1 log or carries no last-flash field. No export-name tracking.
     */
    fun lastFlash(car: Car, facts: LogFacts): FlashVerdict? {
        if (facts.kind != LogKind.DS1_CSV) return null
        val name = facts.lastFlash?.let(::baseName)?.takeIf { it.isNotEmpty() } ?: return null
        val matching = car.revisions.filter { r ->
            listOf(r.sourceFileName, r.binFileName).any { it.isNotBlank() && baseName(it).equals(name, ignoreCase = true) }
        }.map { it.number }.sorted()
        return when (matching.size) {
            0 -> FlashVerdict.Unknown
            1 -> FlashVerdict.Named(matching.single())
            else -> FlashVerdict.Several(matching)
        }
    }

    /** "Rev. 1 and Rev. 2", "Rev. 1, Rev. 2 and Rev. 3". */
    fun revisionList(numbers: List<Int>): String {
        val names = numbers.map { revLabel(it) }
        return if (names.size <= 1) names.joinToString("") else names.dropLast(1).joinToString(", ") + " and " + names.last()
    }
}
