package data.parser.kp

import data.parser.csv.WinOlsCsvParser
import java.io.File
import kotlin.test.*

/**
 * Tests for the full KP binary record parsing in [KpHintParser].
 *
 * Uses the real fixture files:
 *   - `example/me7/kp/8D0907551M-20190711.kp` (KP binary)
 *   - `example/me7/kp/8D0907551M-20190711.csv` (CSV ground truth)
 */
class KpHintParserFullTest {

    private val kpFile = File("example/me7/kp/8D0907551M-20190711.kp")
    private val csvFile = File("example/me7/kp/8D0907551M-20190711.csv")

    // ── Fixture availability ────────────────────────────────────────────

    @Test
    fun `fixture files exist`() {
        assertTrue(kpFile.exists(), "KP fixture file should exist at ${kpFile.absolutePath}")
        assertTrue(csvFile.exists(), "CSV fixture file should exist at ${csvFile.absolutePath}")
    }

    // ── Backward compat: hints still work ───────────────────────────────

    @Test
    fun `parseFile returns hints with names and addresses`() {
        if (!kpFile.exists()) return
        val hints = KpHintParser.parseFile(kpFile)

        assertTrue(hints.size >= 80, "Should extract at least 80 hints, got ${hints.size}")

        val kfpbrk = hints.firstOrNull { it.name == "KFPBRK" }
        assertNotNull(kfpbrk, "KFPBRK should be in hints")
        assertEquals(0x1E3B0, kfpbrk.arAddress, "KFPBRK address should be 0x1E3B0")
    }

    // ── Full definitions ────────────────────────────────────────────────

    @Test
    fun `parseFileDefinitions returns non-empty list`() {
        if (!kpFile.exists()) return
        val defs = KpHintParser.parseFileDefinitions(kpFile)

        assertTrue(defs.isNotEmpty(), "Should extract at least some full definitions")
    }

    @Test
    fun `definitions have valid dimensions`() {
        if (!kpFile.exists()) return
        val defs = KpHintParser.parseFileDefinitions(kpFile)

        for (def in defs) {
            assertTrue(def.columns in 1..1000, "${def.name}: columns=${def.columns} out of range")
            assertTrue(def.rows in 1..1000, "${def.name}: rows=${def.rows} out of range")
            assertTrue(def.sizeBits in setOf(8, 16, 32), "${def.name}: sizeBits=${def.sizeBits} invalid")
            assertTrue(def.scale != 0.0, "${def.name}: scale should not be zero")
            assertFalse(def.scale.isNaN(), "${def.name}: scale should not be NaN")
        }
    }

    @Test
    fun `definitions have valid addresses`() {
        if (!kpFile.exists()) return
        val defs = KpHintParser.parseFileDefinitions(kpFile)

        for (def in defs) {
            assertTrue(def.zAddress > 0, "${def.name}: zAddress=${def.zAddress} should be positive")
            if (def.hasXAxis) {
                assertTrue(def.xAddress > 0, "${def.name}: xAddress should be positive when hasXAxis")
            }
            if (def.hasYAxis) {
                assertTrue(def.yAddress > 0, "${def.name}: yAddress should be positive when hasYAxis")
            }
        }
    }

    // ── Cross-reference against CSV ground truth ────────────────────────

    @Test
    fun `dimensions match CSV ground truth for known maps`() {
        if (!kpFile.exists() || !csvFile.exists()) return

        val kpDefs = KpHintParser.parseFileDefinitions(kpFile)
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)

        val kpByName = kpDefs.associateBy { it.name }
        val csvByName = csvDefs.associateBy { it.id }

        // Check maps that appear in both KP and CSV
        var matched = 0
        var dimMatch = 0
        for ((name, csvDef) in csvByName) {
            val kpDef = kpByName[name] ?: continue
            matched++

            if (kpDef.columns == csvDef.columns && kpDef.rows == csvDef.rows) {
                dimMatch++
            }
        }

        assertTrue(matched >= 5, "Should match at least 5 maps between KP and CSV, got $matched")
        // Per the plan: 11/11 non-scalar maps match on dimensions
        val dimAccuracy = dimMatch.toDouble() / matched
        assertTrue(dimAccuracy >= 0.8, "Dimension accuracy should be >= 80%, got ${(dimAccuracy * 100).toInt()}% ($dimMatch/$matched)")
    }

    @Test
    fun `z-axis addresses match CSV ground truth`() {
        if (!kpFile.exists() || !csvFile.exists()) return

        val kpDefs = KpHintParser.parseFileDefinitions(kpFile)
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)

        val kpByName = kpDefs.associateBy { it.name }
        val csvByName = csvDefs.filter { it.hasAddress }.associateBy { it.id }

        var matched = 0
        var addrMatch = 0
        for ((name, csvDef) in csvByName) {
            val kpDef = kpByName[name] ?: continue
            matched++

            if (kpDef.zAddress == csvDef.address) {
                addrMatch++
            }
        }

        assertTrue(matched >= 5, "Should match at least 5 maps, got $matched")
        val accuracy = addrMatch.toDouble() / matched
        assertTrue(accuracy >= 0.8, "Address accuracy should be >= 80%, got ${(accuracy * 100).toInt()}% ($addrMatch/$matched)")
    }

    @Test
    fun `z-axis units match CSV ground truth`() {
        if (!kpFile.exists() || !csvFile.exists()) return

        val kpDefs = KpHintParser.parseFileDefinitions(kpFile)
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)

        val kpByName = kpDefs.associateBy { it.name }
        val csvByName = csvDefs.filter { it.units.isNotBlank() }.associateBy { it.id }

        var matched = 0
        var unitMatch = 0
        for ((name, csvDef) in csvByName) {
            val kpDef = kpByName[name] ?: continue
            if (kpDef.units.isBlank()) continue
            matched++

            if (kpDef.units == csvDef.units) {
                unitMatch++
            }
        }

        if (matched >= 3) {
            val accuracy = unitMatch.toDouble() / matched
            assertTrue(accuracy >= 0.7, "Unit accuracy should be >= 70%, got ${(accuracy * 100).toInt()}% ($unitMatch/$matched)")
        }
    }

    @Test
    fun `scale factors are within 2x of CSV ground truth`() {
        if (!kpFile.exists() || !csvFile.exists()) return

        val kpDefs = KpHintParser.parseFileDefinitions(kpFile)
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)

        val kpByName = kpDefs.associateBy { it.name }
        val csvByName = csvDefs.filter { it.scale != 0.0 }.associateBy { it.id }

        var matched = 0
        var within2x = 0
        for ((name, csvDef) in csvByName) {
            val kpDef = kpByName[name] ?: continue
            if (csvDef.scale == 0.0) continue
            matched++

            val ratio = kpDef.scale / csvDef.scale
            if (ratio in 0.4..2.5) {
                within2x++
            }
        }

        if (matched >= 3) {
            val accuracy = within2x.toDouble() / matched
            assertTrue(accuracy >= 0.7, "Scale within-2x accuracy should be >= 70%, got ${(accuracy * 100).toInt()}% ($within2x/$matched)")
        }
    }

    // ── Specific well-known maps ────────────────────────────────────────

    @Test
    fun `KFPBRK definition has expected properties`() {
        if (!kpFile.exists()) return
        val defs = KpHintParser.parseFileDefinitions(kpFile)
        val kfpbrk = defs.firstOrNull { it.name == "KFPBRK" }

        if (kfpbrk != null) {
            assertTrue(kfpbrk.columns > 1, "KFPBRK should have multiple columns")
            assertTrue(kfpbrk.rows > 1, "KFPBRK should have multiple rows")
            assertTrue(kfpbrk.zAddress > 0, "KFPBRK should have a valid z-address")
            assertTrue(kfpbrk.scale != 0.0, "KFPBRK should have a non-zero scale")
        }
    }

    // ── Plain-named maps (no "(AR ...)" note) ───────────────────────────

    @Test
    fun `plain-named maps get full definitions that match the CSV`() {
        val defs = KpHintParser.parseFileDefinitions(kpFile).associateBy { it.name }
        val csv = WinOlsCsvParser.parseFile(csvFile).associateBy { it.id }
        for (name in listOf("KFZW", "KFZW2", "KFZW 16", "KFZW2 16")) {
            val kp = assertNotNull(defs[name], "$name should have a full definition")
            val expected = assertNotNull(csv[name], "$name should be in the CSV")
            assertEquals(expected.address, kp.zAddress, "$name address")
            assertEquals(expected.columns, kp.columns, "$name columns")
            assertEquals(expected.rows, kp.rows, "$name rows")
            assertEquals(8, kp.sizeBits, "$name size")
            assertEquals(0.75, kp.scale, "$name scale")
            assertEquals(0x100c2, kp.yAddress, "$name rpm axis")
        }
        assertEquals(0x100ff, defs.getValue("KFZW").xAddress)
        assertEquals(0x100ff, defs.getValue("KFZW2").xAddress)
        assertEquals(0x10032, defs.getValue("KFZW 16").xAddress)
        assertEquals(0x10032, defs.getValue("KFZW2 16").xAddress)
        assertNotNull(defs.getValue("KFZW").tableDefinition, "KFZW should carry its full layout")
    }

    @Test
    fun `plain-named maps keep legacy definitions and hints for annotated names`() {
        val (hints, defs) = KpHintParser.parseFileFull(kpFile)
        assertEquals(0x11c72, hints.single { it.name == "KFZW" }.arAddress)
        assertEquals(0x1E3B0, hints.single { it.name == "KFPBRK" }.arAddress)
        assertTrue(defs.none { it.name.contains("(AR") }, "annotated names stay under the plain name")
        assertEquals(defs.size, defs.map { it.name }.distinct().size, "one definition per name")
    }

    // ── Maps named with an "(AR ...)" note (#138, #340) ─────────────────

    @Test
    fun `annotated maps take their layout from the counted reading`() {
        val (hints, defs) = KpHintParser.parseFileFull(kpFile)
        val byName = defs.associateBy { it.name }
        val kfmiop = assertNotNull(byName["KFMIOP"])
        assertEquals(0x16186, kfmiop.zAddress)
        assertEquals(0x162e8, kfmiop.xAddress)
        assertEquals(0x12b04, kfmiop.yAddress)
        assertEquals(0x167FE, kfmiop.arAddress, "the AR number from the name stays")
        assertEquals("KFMIOP", kfmiop.tableDefinition?.tableName)
        assertFalse(kfmiop.addressNote, "counted-read AR map does not carry legacy addressNote")
        assertEquals(false, kfmiop.tableDefinition?.kpAddressNote)
        val kfldrq2 = assertNotNull(byName["KFLDRQ2"]?.tableDefinition)
        assertEquals(8, kfldrq2.yAxis!!.sizeBits, "KFLDRQ2's rpm axis is 8-bit")
        assertEquals(16, kfldrq2.zAxis.sizeBits)
        // MLHFM, NMAXDVG, and KFWKSTAB have axes WinOLS computes rather than stores, so they stay hints.
        for (unstored in listOf("MLHFM", "NMAXDVG", "KFWKSTAB")) {
            assertNull(byName[unstored], "$unstored has no stored axis in the counted record")
            assertNotNull(hints.singleOrNull { it.name == unstored }, "$unstored remains a hint")
        }
        assertEquals(0x1E3B0, hints.single { it.name == "KFPBRK" }.arAddress)
    }

    @Test
    fun `every counted-read AR map matches the CSV export on axes and clears addressNote while legacy-only records keep it`() {
        val defs = KpHintParser.parseFileDefinitions(kpFile).associateBy { it.name }
        val arPrefix = Regex("""^([A-Z][A-Z0-9_]{1,24}) \(AR [0-9A-F]{4,6}""")
        val intern = assertNotNull(KpHintParser.extractInternBlob(kpFile.readBytes()))
        val countedArNames = KpV2Parser.entries(intern).mapNotNullTo(LinkedHashSet()) {
            arPrefix.find(it.hint.name)?.groupValues?.get(1)
        }
        val offeredAr = countedArNames.mapNotNull { defs[it] }
        assertEquals(90, offeredAr.size, "90 of the 93 legacy AR maps in the 2019 KP have stored counted layouts")
        for (kpDef in offeredAr) {
            assertFalse(kpDef.addressNote, "${kpDef.name} counted layout clears addressNote")
            assertEquals(false, kpDef.tableDefinition?.kpAddressNote, "${kpDef.name} TableDefinition clears kpAddressNote")
        }

        val arCsvFirstByName = LinkedHashMap<String, data.parser.csv.WinOlsCsvMapDefinition>()
        for (row in WinOlsCsvParser.parseFile(csvFile)) {
            if (arPrefix.containsMatchIn(row.rawId)) {
                arCsvFirstByName.putIfAbsent(row.id, row)
            }
        }
        var checked = 0
        for ((name, csvRow) in arCsvFirstByName) {
            val kpDef = defs[name] ?: continue
            checked++
            assertEquals(csvRow.address, kpDef.zAddress, "$name zAddress")
            assertEquals(csvRow.columns, kpDef.columns, "$name columns")
            assertEquals(csvRow.rows, kpDef.rows, "$name rows")
            if (kpDef.columns > 1) assertEquals(csvRow.xAddress, kpDef.xAddress, "$name xAddress")
            if (kpDef.rows > 1) assertEquals(csvRow.yAddress, kpDef.yAddress, "$name yAddress")
        }
        assertTrue(checked >= 80, "Expected at least 80 CSV-parsed AR maps to cross-check, got $checked")

        // Single-record legacy-only fixture: only the targeted map falls back to the heuristic scan (addressNote = true).
        val legacyKfmiopDefs = KpHintParser.parseFileDefinitions(LegacyKpFixtures.legacyKfmiopOnly(kpFile)).associateBy { it.name }
        val legacyKfmiop = assertNotNull(legacyKfmiopDefs["KFMIOP"])
        assertTrue(legacyKfmiop.addressNote, "legacy-scanned KFMIOP keeps addressNote = true")
        assertNull(legacyKfmiop.tableDefinition, "legacy-scanned KFMIOP has no counted TableDefinition")
        assertEquals(0x10000, legacyKfmiop.xAddress, "legacy heuristic scan misreads KFMIOP load axis at 0x10000")
        assertFalse(assertNotNull(legacyKfmiopDefs["KFMIRL"]).addressNote, "KFMIRL stays counted-read")
        assertFalse(assertNotNull(legacyKfmiopDefs["KFZWMS"]).addressNote, "KFZWMS stays counted-read")

        // Verify KFVPDKSE legacy sharer and KFLDIMX 16-bit RPM sharer fixtures match target shared-axis geometry.
        val kfvpdksdSharerDefs = KpDefinitionAdapter.toTableDefinitions(
            KpHintParser.parseFileDefinitions(LegacyKpFixtures.legacyKfvpdksdSharer(kpFile))
        ).associateBy { it.tableName }
        val legacyKse = assertNotNull(kfvpdksdSharerDefs["KFVPDKSE"])
        assertTrue(legacyKse.kpAddressNote, "legacy KFVPDKSE carries kpAddressNote")
        assertEquals(0x12B42, legacyKse.xAxis?.address)
        assertEquals(16, legacyKse.xAxis?.sizeBits)
        assertEquals(12, legacyKse.xAxis?.indexCount)

        val rpmSharerDefs = KpDefinitionAdapter.toTableDefinitions(
            KpHintParser.parseFileDefinitions(LegacyKpFixtures.legacy16BitRpmSharer(0x12B04, kpFile))
        ).associateBy { it.tableName }
        val legacyImx = assertNotNull(rpmSharerDefs["KFLDIMX"])
        assertTrue(legacyImx.kpAddressNote, "legacy KFLDIMX carries kpAddressNote")
        assertEquals(0x12B04, legacyImx.yAxis?.address)
        assertEquals(16, legacyImx.yAxis?.sizeBits)
        assertEquals(16, legacyImx.yAxis?.indexCount)
    }
}
