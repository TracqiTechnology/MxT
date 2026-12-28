package data.project

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.ConfigurationProfile
import data.profile.ProfileCatalog
import java.io.File

/** The definition files found in the BIN's folder, and the ones MxT may pick without asking. */
data class FoundDefinitions(
    val xdf: List<File> = emptyList(),
    val kp: List<File> = emptyList(),
    val a2l: List<File> = emptyList(),
    val pickedXdf: File? = null,
    val pickedKp: File? = null,
    val pickedA2l: File? = null,
) {
    val none: Boolean get() = xdf.isEmpty() && kp.isEmpty() && a2l.isEmpty()
    val picked: CarDefinitions
        get() = CarDefinitions(xdf = pickedXdf?.absolutePath, kp = pickedKp?.absolutePath, a2l = pickedA2l?.absolutePath)
}

/** What [EcuDetector] concluded about a BIN, with a reason for each conclusion. */
data class Detection(
    /** Families the evidence points to; empty = none detected, the user must pick. */
    val families: List<EcuPlatform>,
    /** Profiles that match; more than one means the user chooses ([preselectedProfile] is then null). */
    val profiles: List<ConfigurationProfile>,
    /** The profile part number found in the BIN, when family evidence came from it. */
    val matchedPartNumber: String?,
    val definitions: FoundDefinitions,
    val reasons: List<String>,
) {
    /** The family when exactly one is detected. */
    val family: EcuPlatform? get() = families.singleOrNull()

    /** A profile is preselected only when exactly one matches. */
    val preselectedProfile: ConfigurationProfile? get() = profiles.singleOrNull()
}

/**
 * Detects the ECU family, matching profiles and definitions beside a stock BIN. Nothing is guessed:
 * with no evidence there is no family, and with several matching profiles none is preselected.
 *
 * Family evidence, in order:
 *  1. a profile's `ecuPartNumbers` entry appears as ASCII in the BIN (family and profiles);
 *  2. the definitions beside the BIN: families whose profiles' map references resolve exactly in the
 *     table names of the XDF(s) found next to the BIN, the best-resolving profiles being candidates;
 *  3. nothing: no family.
 * File size is never evidence.
 */
object EcuDetector {

    private val med17Ea855PartNumber = Regex("[0-9A-Z]{3}907404")

    internal fun hasMed17Ea855PartNumber(bin: File): Boolean =
        runCatching { med17Ea855PartNumber.containsMatchIn(bin.readText(Charsets.ISO_8859_1)) }.getOrDefault(false)

    fun detect(
        bin: File,
        profiles: List<ConfigurationProfile> = ProfileCatalog.loadBundledProfiles(),
    ): Detection {
        val reasons = mutableListOf<String>()
        val definitions = findDefinitions(bin.parentFile)
        val bytes = runCatching { bin.readBytes() }.getOrNull()
        if (bytes == null) {
            reasons += "Could not read ${bin.name}"
            return Detection(emptyList(), emptyList(), null, definitions, reasons)
        }

        // 1. Part numbers
        val hits = profiles.mapNotNull { profile ->
            val number = profile.ecuPartNumbers.firstOrNull { it.length >= MIN_PART_NUMBER && containsAscii(bytes, it) }
            number?.let { profile to it }
        }
        if (hits.isNotEmpty()) {
            val families = hits.mapNotNull { familyOf(it.first) }.distinct()
            val numbers = hits.map { it.second }.distinct()
            val chosen = if (families.size == 1) hits.filter { familyOf(it.first) == families.single() } else hits
            reasons += "Part number ${numbers.joinToString(", ")} found in ${bin.name}"
            val partNumber = chosen.map { it.second }.distinct().singleOrNull()
            return Detection(
                families = families,
                profiles = chosen.map { it.first }.distinctBy { it.name },
                matchedPartNumber = partNumber?.let { withIndexLetters(bytes, it) },
                definitions = pick(definitions, partNumber),
                reasons = reasons,
            )
        }
        reasons += "No profile part number found in ${bin.name}"

        // 2. Definitions beside the BIN
        val candidates = definitions.xdf.mapNotNull { file ->
            runCatching { file.inputStream().use { XdfParser.parseToList(it).second } }.getOrNull()
        }
        if (candidates.isNotEmpty()) {
            val tables = candidates.flatten()
            val scored = profiles.mapNotNull { profile ->
                val family = familyOf(profile) ?: return@mapNotNull null
                val resolved = profile.mapDefinitions.values.count { ref -> resolvesExactly(ref, tables) }
                if (resolved > 0) Triple(profile, family, resolved) else null
            }
            if (scored.isNotEmpty()) {
                val bestPerFamily = scored.groupBy { it.second }.mapValues { (_, v) -> v.maxOf { it.third } }
                val topScore = bestPerFamily.values.max()
                val families = bestPerFamily.filterValues { it == topScore }.keys.toList()
                val matching = scored.filter { it.second in families && it.third == bestPerFamily.getValue(it.second) }
                reasons += "${matching.first().third} of the map names in the ${matching.first().first.name} profile " +
                    "are defined in the XDF next to the BIN"
                return Detection(
                    families = families,
                    profiles = matching.map { it.first },
                    matchedPartNumber = null,
                    definitions = pick(definitions, null),
                    reasons = reasons,
                )
            }
            reasons += "No profile's map names are defined in the XDF next to the BIN"
        } else {
            reasons += "No XDF next to the BIN to read map names from"
        }

        // 3. Nothing
        reasons += "No family detected: choose one"
        return Detection(emptyList(), emptyList(), null, pick(definitions, null), reasons)
    }

    /** The `.xdf` / `.kp` / `.a2l` files directly in [directory]. */
    fun findDefinitions(directory: File?): FoundDefinitions {
        val files = directory?.listFiles { f -> f.isFile }.orEmpty().sortedBy { it.name.lowercase() }
        fun of(ext: String) = files.filter { it.name.endsWith(".$ext", ignoreCase = true) }
        return FoundDefinitions(xdf = of("xdf"), kp = of("kp"), a2l = of("a2l"))
    }

    /** Picks a kind only when there is exactly one file of it, or exactly one whose name holds [partNumber]. */
    private fun pick(found: FoundDefinitions, partNumber: String?): FoundDefinitions {
        fun choose(files: List<File>): File? {
            if (files.size == 1) return files.single()
            if (partNumber == null) return null
            return files.filter { it.name.contains(partNumber, ignoreCase = true) }.singleOrNull()
        }
        return found.copy(pickedXdf = choose(found.xdf), pickedKp = choose(found.kp), pickedA2l = choose(found.a2l))
    }

    private fun familyOf(profile: ConfigurationProfile): EcuPlatform? =
        EcuPlatform.entries.firstOrNull { it.name == profile.ecuPlatform }

    private fun resolvesExactly(ref: data.profile.MapDefinitionRef, tables: List<TableDefinition>): Boolean =
        tables.any { it.tableName == ref.tableName }   // resolveMapRef's tiers 1 and 2 both need the exact name

    private const val MIN_PART_NUMBER = 6

    /**
     * [number] as the BIN spells it. A profile may name a part number without its index letters ("1K0907115"), and the
     * ECU, and every log of it, carries them ("1K0907115S"). Left as it is when the BIN has none or several.
     */
    private fun withIndexLetters(bytes: ByteArray, number: String): String {
        if (!number.last().isDigit()) return number
        val spelled = Regex(Regex.escape(number) + "([A-Z]{1,2})(?![0-9A-Za-z])").findAll(String(bytes, Charsets.ISO_8859_1))
        return spelled.map { it.value }.distinct().singleOrNull() ?: number
    }

    private fun containsAscii(haystack: ByteArray, needle: String): Boolean {
        val n = needle.toByteArray(Charsets.US_ASCII)
        if (n.isEmpty() || haystack.size < n.size) return false
        val first = n[0]
        var i = 0
        val last = haystack.size - n.size
        while (i <= last) {
            if (haystack[i] == first) {
                var j = 1
                while (j < n.size && haystack[i + j] == n[j]) j++
                if (j == n.size) return true
            }
            i++
        }
        return false
    }
}
