package data.parser.ecu

import java.io.File
import java.math.MathContext
import java.math.RoundingMode
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BundledLoggerMasksTest {
    private val folder = File("example/med17")
    private val baseName = "MED17_D17162A01C000"
    private val ecuFile = folder.resolve("$baseName.ecu")
    private val ecu by lazy { EcuFileParser.parse(ecuFile.readText(Charsets.ISO_8859_1)) }

    @Test
    fun `regenerated definitions preserve the header and ordered shared entries`() {
        val separator = Regex(",(?![^{}]*})")
        for ((path, expected) in fullRegenerations) {
            val file = File("example", path)
            val lines = file.readText(Charsets.ISO_8859_1).replace("\r\n", "\n").split('\n')
            val measurements = lines.indexOf("[Measurements]")
            assertTrue(measurements >= 0, path)
            val firstRow = (measurements + 1 until lines.size).first { lines[it].isNotBlank() && !lines[it].startsWith(';') }
            val header = lines.take(firstRow).joinToString("\n", postfix = "\n")
            val rows = lines.drop(firstRow).filter { it.isNotBlank() }
            val shared = rows.filterIndexed { index, _ -> index + 1 !in expected.addedPositions }
                .map { separator.split(it, limit = 11) }
            assertEquals(expected.sharedCount, shared.size, path)
            assertEquals(expected.addedCount, rows.size - shared.size, path)
            assertEquals(expected.originalHeader, digest(header), "$path header")
            val fields = shared.joinToString("\n", postfix = "\n") { (it.take(4) + it.subList(5, 10)).joinToString(",") }
            assertEquals(expected.originalFields, digest(fields), "$path ordered columns excluding masks and descriptions")
            val descriptions = shared.joinToString("\n", postfix = "\n") { row ->
                row.last().filterNot { it == ' ' || it == '\t' }
            }
            assertEquals(expected.originalDescriptions, digest(descriptions), "$path descriptions without spaces")
        }
    }

    @Test
    fun `MED9 bundles add the missing channels and preserve legacy logging fields`() {
        val separator = Regex(",(?![^{}]*})")
        for ((filename, expected) in med9Regenerations) {
            val text = File("example/med9", filename).readText(Charsets.ISO_8859_1).replace("\r\n", "\n")
            val lines = text.split('\n')
            val measurements = lines.indexOf("[Measurements]")
            assertTrue(measurements >= 0, filename)
            val firstRow = (measurements + 1 until lines.size).first {
                lines[it].isNotBlank() && !lines[it].startsWith(';')
            }
            val header = lines.take(firstRow).joinToString("\n", postfix = "\n")
            assertEquals(expected.header, digest(header), "$filename header")

            val rows = lines.drop(firstRow).filter { it.isNotBlank() }.map { line ->
                separator.split(line, limit = 11).map { it.trim() }
            }
            assertEquals(expected.legacyChannels + expected.addedPositions.size, rows.size, "$filename row count")
            assertEquals(rows.size, EcuFileParser.parse(text).entries.size, "$filename unique readable channels")

            val shared = rows.filterIndexed { index, _ -> index + 1 !in expected.addedPositions }.sortedBy { it[0] }
            assertEquals(expected.legacyChannels, shared.size, filename)
            val fields = shared.joinToString("\n", postfix = "\n") { row ->
                val conversions = row.subList(8, 10).map {
                    val value = it.toBigDecimal()
                    // The old 02469 script rounded differently. Compare at nine decimal places
                    // while keeping at least six significant digits for very small conversions.
                    val canonical = if (expected.roundedConversions) {
                        val precision = maxOf(6, value.precision() - value.scale() + 9)
                        value.round(MathContext(precision, RoundingMode.HALF_EVEN))
                    } else value
                    canonical.stripTrailingZeros().toPlainString()
                }
                val address = row[2].removePrefix("0x").toLong(16)
                val mask = row[4].removePrefix("0x").toInt(16)
                (listOf(row[0], address, row[3].toInt(), mask, row[6], row[7]) + conversions).joinToString("|")
            }
            assertEquals(expected.legacyFields, digest(fields), "$filename legacy names, addresses, sizes, masks and conversions")
        }
    }

    private data class Med9Regeneration(
        val legacyChannels: Int,
        val header: String,
        val legacyFields: String,
        val roundedConversions: Boolean,
        val addedPositions: Set<Int>,
    )

    // Digests from the pre-fix public bundles at eb090fe5. The first 404D occurrence matches
    // the converter for the three duplicates with different factors. All other repeats
    // have identical logging fields. Added positions come from a name diff against that baseline.
    private val med9Regenerations = mapOf(
        "MED9_8J0907404D.ecu" to Med9Regeneration(
            legacyChannels = 17_454,
            header = "3a1caf0910275eb83ffd743594831423ad05531ab8b3869db251f2288b47dba9",
            legacyFields = "b37056d4d976db3e1087d17a458f01b1c4d63c8e6627ea9f782cf6c273670f95",
            roundedConversions = false,
            addedPositions = setOf(
                1, 2047, 2227, 2228, 2229, 2230, 2231, 2232, 2233, 2234, 2235, 2236, 2237, 2238, 2239, 2259,
                2275, 2276, 2277, 2278, 3172, 3184, 3275, 3277, 3278, 3281, 3282, 3284, 3327, 3363, 3851, 4139,
                4151, 4163, 4175, 4559, 4787, 5219, 5231, 5243, 5255, 5579, 5668, 6629, 6630, 6631, 6632, 7975,
                7980, 7982, 7984, 7987, 7990, 8003, 8004, 8005, 8006, 8007, 8008, 8010, 8015, 8020, 8021, 8022,
                8024, 8119, 8120, 8123, 8124, 8375, 8396, 8625, 8626, 8965, 8988, 8989, 9002, 9005, 9007, 9232,
                9233, 9247, 9264, 9266, 9271, 9286, 9823, 9824, 9835, 9836, 9863, 10107, 10108, 10359, 10471, 10556,
                10726, 12712, 12713, 12715, 12716, 12920, 12946, 12983, 13000, 13075, 13076, 13077, 13078, 13219, 13517, 13610,
                13683, 13684, 13755, 14009, 14010, 14019, 14020, 14021, 14022, 14023, 14027, 14028, 14030, 14034, 14036, 14172,
                14427, 14428, 14429, 14430, 14445, 14446, 14447, 14448, 15025, 15040, 15466, 15467, 15468, 15469, 15470, 15471,
                15472, 15473, 15474, 15475, 15476, 15477, 15478, 15570, 15571, 15799, 15800, 15966, 16831, 17024, 17068, 17071,
            ),
        ),
        "MED9_0261S02469.ecu" to Med9Regeneration(
            legacyChannels = 14_893,
            header = "8cfe69897e1312b932a44724d841b726918b6b94897035979c5b025d6855fe97",
            legacyFields = "bef5022b677cb8a238e21042be09b0b51e694ce9e66f4896ee1b71c3038d6683",
            roundedConversions = true,
            addedPositions = setOf(
                2023, 2222, 2223, 2224, 2225, 2226, 2227, 2228, 2229, 2230, 2231, 2247, 2248, 2249, 2250, 2507,
                2958, 2970, 3049, 3051, 3052, 3055, 3056, 3058, 3101, 3137, 3565, 3829, 3841, 3865, 3877, 4213,
                4381, 4609, 4621, 4633, 4645, 4765, 4885, 4974, 5692, 5693, 5694, 5695, 7421, 7669, 7670, 7733,
                7890, 7891, 8021, 8022, 8035, 8052, 8054, 8059, 8072, 10245, 11033, 11148, 11231, 11248, 11426, 11745,
                11903, 12064, 12286, 12522, 12726, 12727, 12728, 12729, 13180, 13223, 13237, 13825, 13826, 14182,
            ),
        ),
    )

    private fun digest(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.ISO_8859_1)))

    @Test
    fun `the bundled MED9 and MED17 definitions omit the approved mis-sized floats`() {
        for (filename in listOf("MED9_8J0907404D.ecu", "MED9_0261S02469.ecu")) {
            val med9 = File("example/med9", filename)
            val names = EcuFileParser.parse(med9.readText(Charsets.ISO_8859_1)).entries.keys
            assertEquals(emptySet(), names intersect setOf("nmot_f", "seglcnvf_f"), filename)
        }
        val med17Floats = setOf(
            "Epm_nEngOldFl", "Epm_dnEngLowSpdFl", "Epm_nEngCorFl", "Epm_nEngDiffFl2", "Epm_nEngDiffFl",
            "Epm_nEngReal1ms", "ExhMod_mfExhCat1B1", "ExhMod_mfO2Cat1B1", "seglcnvf_f",
        )
        assertEquals(emptySet(), ecu.entries.keys intersect med17Floats)
    }

    @Test
    fun `the 012AE closed loop flag has a one bit mask`() {
        assertClosedLoopFlagHasOneBit("me7/ME7_06A906012AE.ecu")
    }

    @Test
    fun `the 032TE closed loop flag has a one bit mask`() {
        assertClosedLoopFlagHasOneBit("me7/ME7_06A906032TE.ecu")
    }

    @Test
    fun `the 404D closed loop flag has a one bit mask`() {
        assertClosedLoopFlagHasOneBit("med9/MED9_8J0907404D.ecu")
    }

    @Test
    fun `the 02469 closed loop flag has a one bit mask`() {
        assertClosedLoopFlagHasOneBit("med9/MED9_0261S02469.ecu")
    }

    private fun assertClosedLoopFlagHasOneBit(path: String) {
        val file = File("example", path)
        val flag = EcuFileParser.parse(file.readText(Charsets.ISO_8859_1)).entries.getValue("B_lr")
        assertEquals(1, Integer.bitCount(flag.bitmask), "${file.name} B_lr")
    }

    @Test
    fun `the eight flags sharing the valve lift byte have distinct one bit masks`() {
        val flags = ecu.entries.values.filter { it.address == 0xD00001A5L && it.size == 1 }
        assertEquals(8, flags.size)
        assertTrue(flags.any { it.name == "Ign_bVlvLExNxtIAs" })
        assertEquals(setOf(1, 2, 4, 8, 16, 32, 64, 128), flags.map { it.bitmask }.toSet())
    }

    @Test
    fun `bundled cfgs still pick all of their original defined channels`() {
        // Variable counts and missing names from the public .ecu and .cfg files at 8908af19.
        val baseline = listOf(
            CfgBaseline("me7/ME7_06A906012AE.ecu", "ME7_06A906012AE_basic.cfg", 18, setOf()),
            CfgBaseline("me7/ME7_06A906012AE.ecu", "ME7_06A906012AE_ldrpid.cfg", 13, setOf()),
            CfgBaseline("me7/ME7_06A906032TE.ecu", "ME7_06A906032TE_basic.cfg", 18, setOf()),
            CfgBaseline("me7/ME7_06A906032TE.ecu", "ME7_06A906032TE_ldrpid.cfg", 13, setOf()),
            CfgBaseline("med9/MED9_8J0907404D.ecu", "MED9_8J0907404D_basic.cfg", 18, setOf("pvdks_w", "wub")),
            CfgBaseline("med9/MED9_8J0907404D.ecu", "MED9_8J0907404D_ldrpid.cfg", 13, setOf("pvdks_w")),
            CfgBaseline("med9/MED9_0261S02469.ecu", "MED9_0261S02469_basic.cfg", 19, setOf()),
            CfgBaseline("med9/MED9_0261S02469.ecu", "MED9_0261S02469_full.cfg", 38, setOf()),
            CfgBaseline("med17/MED17_D17162A01C000.ecu", "MED17_D17162A01C000_basic.cfg", 18, setOf("pvdks_w", "ti_w", "vfil_w", "wub")),
            CfgBaseline("med17/MED17_D17162A01C000.ecu", "MED17_D17162A01C000_ldrpid.cfg", 13, setOf("pvdks_w", "vfil_w")),
        )
        for ((path, filename, count, originalMissing) in baseline) {
            val definition = File("example", path)
            val cfg = CfgFileParser.parse(definition.resolveSibling(filename))
            val entries = EcuFileParser.parse(definition.readText(Charsets.ISO_8859_1)).entries
            assertEquals(definition.name, cfg.ecuFilename, filename)
            assertEquals(count, cfg.variables.size, filename)
            val missing = cfg.variables.map { it.name }.filterNot { it in entries }.toSet()
            assertTrue(originalMissing.containsAll(missing), "$filename lost channels: ${missing - originalMissing}")
        }
    }

    private data class CfgBaseline(val path: String, val filename: String, val count: Int, val originalMissing: Set<String>)

    private data class FullRegeneration(
        val sharedCount: Int,
        val addedCount: Int,
        val originalHeader: String,
        val originalFields: String,
        val originalDescriptions: String,
        val addedPositions: Set<Int>,
    )

    // Independently computed from git show 8908af19:FILE. Omit the approved FLOAT32 rows, keep row order,
    // and hash the Latin-1 header and each ordered row with masks and descriptions omitted. The description
    // hashes use the same rows with spaces and tabs stripped. Added row positions were checked against the A2Ls.
    private val fullRegenerations = mapOf(
        "me7/ME7_06A906012AE.ecu" to FullRegeneration(
            sharedCount = 7_606, addedCount = 26,
            originalHeader = "5860fe233f7a5ebdcd024f5bddffbae7fcb55c1e778ca09667afcab9cd8ee2bb",
            originalFields = "ba42fe2402577189b6befe5dd36d1c8f7b8390238d412dbba204e31bda518fb2",
            originalDescriptions = "5f757dedaed47c0fdeb603471dd2f442148ccf58d9e912077ea378a50c826b97",
            addedPositions = setOf(
                252, 392, 415, 630, 631, 672, 859, 1729, 1731, 1937, 2007, 5294, 5296, 5297, 5300, 5301, 5303,
                5346, 5382, 6088, 6317, 6331, 6343, 6841, 6845, 6902,
            ),
        ),
        "me7/ME7_06A906032TE.ecu" to FullRegeneration(
            sharedCount = 8_991, addedCount = 38,
            originalHeader = "1c0f526a131f2dae51abf8db72735d3606ca7192d97058390bf22302d5007326",
            originalFields = "46602a93fe80bf1412be9add8e40b09280189c42150106464f152ca5a3d8c77c",
            originalDescriptions = "7fab062c0d55b4c79b79eb90d597e1c43aeba4778309e233d6a1b4a446057cf2",
            addedPositions = setOf(
                363, 525, 615, 804, 805, 861, 1070, 1729, 1730, 1731, 1732, 1733, 2010, 2011, 2054, 2271, 2294,
                2297, 2311, 2371, 6107, 6109, 6110, 6113, 6114, 6116, 6159, 6195, 6433, 7009, 7081, 7274, 7288,
                7300, 7409, 7410, 7525, 8094,
            ),
        ),
        "med17/MED17_D17162A01C000.ecu" to FullRegeneration(
            sharedCount = 24_346, addedCount = 113,
            originalHeader = "3bc3cdee31aa96e04192c0c39d688b56f1645d5b8629ba3a70ae7ea6823b74be",
            originalFields = "fc7e6a06a6a4eb4084e9862f6ac5bd412e347ee5dfb80c6dd728474c0931389a",
            originalDescriptions = "8f53d8e48f51b86d2c766074b033500dc4bcc20200eb65f64ad48410012bd00e",
            addedPositions = setOf(
                3013, 3015, 5657, 5817, 6091, 6570, 6856, 6933, 7609, 7653, 7973, 7974, 7981, 7982, 8184, 8551,
                8595, 8631, 8689, 9071, 9243, 9260, 9268, 9309, 9797, 10377, 10424, 10754, 11023, 11180, 11684,
                11685, 11880, 11884, 12223, 12224, 12441, 12442, 13462, 13644, 13648, 14513, 14734, 15241, 15498,
                16740, 17841, 17842, 17843, 17844, 17845, 17846, 17847, 17848, 17849, 17850, 17851, 17852, 17853,
                17854, 17855, 17856, 17857, 17858, 17866, 17867, 17868, 17869, 17870, 17871, 17872, 17891, 17892,
                17893, 17894, 17895, 17896, 17897, 17898, 17899, 17900, 17901, 17902, 17903, 17904, 17905, 17906,
                17907, 17908, 17970, 20143, 20667, 20669, 21410, 21694, 21696, 22318, 22322, 22482, 22497, 22661,
                24303, 24304, 24305, 24306, 24307, 24308, 24315, 24316, 24317, 24318, 24319, 24320,
            ),
        ),
    )
}
