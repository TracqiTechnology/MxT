package data.profile

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import java.io.File
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import replay.ReplayFixtures
import support.GlobalTestStateSnapshot

/**
 * Bug: the MBox profile's KFZW reference named a table ("KFZW (16-bit load)") that
 * exists only in the 2017 XDF; against the 2019 XDF the loose prefix fallback always
 * picked the 8-bit KFZW, even on a BIN whose 16-bit axis (0x10032) is populated.
 *
 * The resolver must pick the variant whose breakpoint axes actually parse as usable
 * from the loaded BIN, and never fall through to a different map name.
 */
class ProfileResolverMatrixTest {

    private val xdf2019 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val xdf2017 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
    private val binStock = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
    private val bin16 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val bin5120 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")

    // The MBox profile's KFZW reference (2019 XDF's real title + description).
    private val kfzwRef = MapDefinitionRef("KFZW", "Ignition angle map, 16 bit load", "grad KW")

    private lateinit var state: GlobalTestStateSnapshot

    @BeforeTest fun setUp() { state = GlobalTestStateSnapshot.capture() }
    @AfterTest fun tearDown() { state.restore() }

    // Resolution is exercised through applyProfile + the KFZW preference slot so this
    // test compiles unchanged on the pre-fix code for the red/green proof.
    private fun resolve(xdf: File, bin: File): data.parser.xdf.TableDefinition? {
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        XdfParser.setTableDefinitionsForTesting(merged)
        BinParser.setMapListForTesting(BinParser.parseToList(FileInputStream(bin), merged))
        ProfileManager.applyProfile(
            ConfigurationProfile(name = "resolver-matrix", mapDefinitions = mapOf("KFZW" to kfzwRef))
        )
        return data.preferences.kfzw.KfzwPreferences.getSelectedMap()?.first
    }

    @Test
    fun `2019 XDF with stock BIN resolves the 8-bit KFZW`() {
        val def = assertNotNull(resolve(xdf2019, binStock))
        assertEquals("KFZW", def.tableName)
        assertEquals("Ignition angle map", def.tableDescription)
        assertEquals(0x100FF, def.xAxis?.address)
    }

    @Test
    fun `2019 XDF with 16Bit BIN resolves the 16-bit KFZW`() {
        val def = assertNotNull(resolve(xdf2019, bin16))
        assertEquals("KFZW", def.tableName)
        assertEquals("Ignition angle map, 16 bit load", def.tableDescription)
        assertEquals(0x10032, def.xAxis?.address)
    }

    @Test
    fun `name-only KFZW reference resolves to the exactly-named KFZW, not the first prefix hit`() {
        // Intended difference (Admiral A5): a reference with only a table name — which
        // only user-made profiles have — must pick the table with exactly that name.
        // Master's loose bidirectional prefix took the first XDF table starting with
        // "KFZW" (KFZW2, the fnwue=1 map).
        ReplayFixtures.require(xdf2019)
        ReplayFixtures.require(binStock)
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf2019))
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        XdfParser.setTableDefinitionsForTesting(merged)
        BinParser.setMapListForTesting(BinParser.parseToList(FileInputStream(binStock), merged))
        ProfileManager.applyProfile(
            ConfigurationProfile(name = "name-only", mapDefinitions = mapOf("KFZW" to MapDefinitionRef("KFZW", "", "")))
        )
        val def = assertNotNull(data.preferences.kfzw.KfzwPreferences.getSelectedMap()?.first)
        assertEquals("KFZW", def.tableName)
    }

    @Test
    fun `2017 XDF with 16Bit BIN resolves KFZW (16-bit load)`() {
        val def = assertNotNull(resolve(xdf2017, bin16))
        assertEquals("KFZW (16-bit load)", def.tableName)
    }

    @Test
    fun `2017 XDF with mismatched 5120 BIN still resolves KFZW (16-bit load), never another map`() {
        // The 16-bit axis is unusable in this BIN, but there is no same-named
        // alternative: the resolver must NOT fall through to KFZWOP/KFZW_UM/KFZW2.
        // The subsequent write is rejected by BinWriter ("strictly increasing"),
        // which Me7MultiVariantTest covers.
        val def = assertNotNull(resolve(xdf2017, bin5120))
        assertEquals("KFZW (16-bit load)", def.tableName)
    }
}
