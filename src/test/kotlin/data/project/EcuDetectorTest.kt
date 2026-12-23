package data.project

import data.model.EcuPlatform
import data.profile.ProfileCatalog
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Expected family / part number come from the fixtures and the committed public profiles:
 * `strings` finds `8D0907551M` in the 551M BIN and `1K0907115` in MED9_STOCK.bin, and the bundled
 * MBox / MED9 profiles list those numbers; MxT's own detector is not the oracle.
 */
class EcuDetectorTest {

    private val root = File(System.getProperty("user.dir"))
    private val temps = mutableListOf<File>()

    @AfterTest
    fun cleanUp() { temps.forEach { it.deleteRecursively() }; temps.clear() }

    private fun folderWith(vararg files: File): File {
        val dir = Files.createTempDirectory("mxt-detect").toFile().also { temps += it }
        files.forEach { it.copyTo(File(dir, it.name)) }
        return dir
    }

    private val profiles by lazy { ProfileCatalog.loadBundledProfiles() }

    @Test
    fun me7_551M_isDetectedFromItsPartNumber() {
        val dir = folderWith(File(root, "example/me7/bin/8D0907551M-0002.bin"), File(root, "example/me7/xdf/8D0907551M-20190711.xdf"))
        val d = EcuDetector.detect(File(dir, "8D0907551M-0002.bin"), profiles)

        assertEquals(listOf(EcuPlatform.ME7), d.families)
        assertEquals("8D0907551M", d.matchedPartNumber)
        assertEquals(listOf("Audi B5 S4 2.7T — MBox"), d.profiles.map { it.name })
        assertEquals("Audi B5 S4 2.7T — MBox", d.preselectedProfile?.name)
        assertEquals("8D0907551M-20190711.xdf", d.definitions.pickedXdf?.name)
        assertTrue(d.reasons.any { "8D0907551M" in it }, "the reason names the part number: ${d.reasons}")
    }

    @Test
    fun med9_isDetectedFromItsPartNumber() {
        val dir = folderWith(File(root, "example/med9/MED9_STOCK.bin"), File(root, "example/med9/1K090711S.xdf"))
        val d = EcuDetector.detect(File(dir, "MED9_STOCK.bin"), profiles)

        assertEquals(listOf(EcuPlatform.MED9), d.families)
        // The profile names the number without its index letter; the BIN has "1K0907115S", as its logs do.
        assertEquals("1K0907115S", d.matchedPartNumber)
        assertEquals(listOf("VW Golf V GTI 2.0 TFSI — MED9.1"), d.profiles.map { it.name })
        assertEquals("1K090711S.xdf", d.definitions.pickedXdf?.name)
    }

    @Test
    fun aBinAloneFindsNoDefinitions() {
        val dir = folderWith(File(root, "example/me7/bin/8D0907551M-0002.bin"))
        val d = EcuDetector.detect(File(dir, "8D0907551M-0002.bin"), profiles)
        assertTrue(d.definitions.none)
        assertNull(d.definitions.pickedXdf)
        assertEquals(listOf(EcuPlatform.ME7), d.families, "the family still comes from the part number")
    }

    @Test
    fun twoXdfsBesideTheBinAreListedAndNeitherIsPicked() {
        val dir = folderWith(
            File(root, "example/me7/bin/8D0907551M-0002.bin"),
            File(root, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
            File(root, "example/me7/xdf/8D0907551M-20190711.xdf"),
        )
        val d = EcuDetector.detect(File(dir, "8D0907551M-0002.bin"), profiles)
        assertEquals(2, d.definitions.xdf.size)
        // Neither name contains the part number "8D0907551M"... both do, so the name rule cannot pick one.
        assertNull(d.definitions.pickedXdf, "two candidates: nothing is picked silently")
    }

    @Test
    fun aPartNumberInTheFileNamePicksAmongSeveralXdfs() {
        val dir = folderWith(
            File(root, "example/med9/MED9_STOCK.bin"),
            File(root, "example/med9/1K090711S.xdf"),
            File(root, "example/motronic/06A906018CG.xdf"),
        )
        val d = EcuDetector.detect(File(dir, "MED9_STOCK.bin"), profiles)
        assertEquals(2, d.definitions.xdf.size)
        assertNull(d.definitions.pickedXdf, "the matched number 1K0907115 is in neither file name: not guessed")
    }

    @Test
    fun motronicWithNoMatchingPartNumberGivesTheHonestResult() {
        // 06A906018CG is in no profile's part numbers; its XDF defines MLHFM only (#176).
        val dir = folderWith(File(root, "example/motronic/06A906018CG.bin"), File(root, "example/motronic/06A906018CG.xdf"))
        val d = EcuDetector.detect(File(dir, "06A906018CG.bin"), profiles)

        assertNull(d.matchedPartNumber)
        assertNull(d.preselectedProfile, "nothing is guessed")
        // MLHFM is a table of both the ME7 and the Motronic profiles: the evidence ties, so no family is claimed.
        assertEquals(setOf(EcuPlatform.ME7, EcuPlatform.MOTRONIC), d.families.toSet())
        assertNull(d.family, "the user picks the family")
        assertEquals("06A906018CG.xdf", d.definitions.pickedXdf?.name)
    }

    @Test
    fun noEvidenceMeansNoFamily() {
        val dir = Files.createTempDirectory("mxt-detect").toFile().also { temps += it }
        val unknown = File(dir, "unknown.bin").also { it.writeBytes(ByteArray(8192) { 0x11 }) }
        val d = EcuDetector.detect(unknown, profiles)
        assertEquals(emptyList(), d.families)
        assertNull(d.family)
        assertEquals(emptyList(), d.profiles)
        assertTrue(d.reasons.any { "No family detected" in it }, "says why: ${d.reasons}")
    }

    @Test
    fun fileSizeIsNotEvidence() {
        // A 1 MiB file of zeros is the size of an ME7 BIN.
        val dir = Files.createTempDirectory("mxt-detect").toFile().also { temps += it }
        val sized = File(dir, "sized.bin").also { it.writeBytes(ByteArray(1_048_576)) }
        assertEquals(emptyList(), EcuDetector.detect(sized, profiles).families)
    }
}
