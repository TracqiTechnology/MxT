package data.parser.kp

import data.parser.csv.WinOlsCsvParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The 2019 KP names some maps "NAME (RS4 <hex>)", as it names others "NAME (AR <hex>)". Both are offered under the
 * plain name (#309); WDKUGDN needs KFURL and KFPRG, which only carry the RS4 note.
 *
 * Expected values come from the WinOLS CSV export of the same KP (`8D0907551M-20190711.csv`: z/x/y addresses,
 * dimensions, organisation and scales of the "KFURL (RS4 1C2C2)" and "KFPRG (RS4 1C226)" rows; the CSV lists each
 * twice, the first row being the stock 551M's) and the 551M DAMOS (C22mb31g.dam: KFPRG z 0x1BD2E, KFURL z 0x1BDCA).
 */
class KpRs4MapsTest {
    private val kp = File("example/me7/kp/8D0907551M-20190711.kp")
    private val csv = File("example/me7/kp/8D0907551M-20190711.csv")

    private val defs by lazy { KpHintParser.parseFileDefinitions(kp) }

    @Test
    fun `KFURL is offered at the address the DAMOS and the CSV give`() {
        val d = assertNotNull(defs.firstOrNull { it.name == "KFURL" }, "KFURL (RS4 1C2C2) offered as KFURL")
        assertEquals(0x1BDCA, d.zAddress)
        assertEquals(10, d.columns)
        assertEquals(6, d.rows)
        assertEquals(16, d.sizeBits)
        assertEquals(0.3 / 65536, d.scale, 1e-15, "Bosch's factor, which the KP and the CSV cut to 5e-6")
        val t = assertNotNull(d.tableDefinition)
        assertEquals("KFURL", t.tableName)
        assertEquals(0x1BDB6, t.xAxis?.address, "x axis: 10 engine speeds")
        assertEquals(0x1BDAA, t.yAxis?.address, "y axis: 6 cam positions")
        assertEquals("0.25 * X + 0.0", t.xAxis?.equation)
        assertTrue(t.zAxis.lsbFirst, "16 Bit (LoHi)")
        assertFalse(d.addressNote, "the layout is the counted record's, not the unreliable (AR ..) reading")
    }

    @Test
    fun `KFPRG is offered at the address the DAMOS and the CSV give`() {
        val d = assertNotNull(defs.firstOrNull { it.name == "KFPRG" }, "KFPRG (RS4 1C226) offered as KFPRG")
        assertEquals(0x1BD2E, d.zAddress)
        assertEquals(10, d.columns)
        assertEquals(3, d.rows)
        assertEquals(16, d.sizeBits)
        assertEquals(0.039063, d.scale, 1e-6)
        val t = assertNotNull(d.tableDefinition)
        assertEquals(0x1BD1A, t.xAxis?.address)
        assertEquals(0x1BD0E, t.yAxis?.address)
    }

    @Test
    fun `every RS4 map the CSV lists is offered once, at the CSV's address`() {
        val rs4 = WinOlsCsvParser.parseFile(csv).filter { "RS4" in it.rawId }
            .filter { Regex("""^[A-Z][A-Z0-9_]+ \(RS4 """).containsMatchIn(it.rawId) }
        assertTrue(rs4.size >= 15, "the CSV lists the RS4-suffixed maps, got ${rs4.size}")
        val offered = defs.groupBy { it.name }
        // Maps the counted reading cannot define (unsupported encodings) stay unoffered; KFURL and KFPRG must not.
        assertEquals(1, offered["KFURL"]?.size)
        assertEquals(1, offered["KFPRG"]?.size)
        for (name in offered.keys) assertEquals(1, offered.getValue(name).size, "$name offered twice")
        for (row in rs4) {
            val d = offered[row.id]?.single() ?: continue
            assertEquals(row.address, d.zAddress, "${row.id}: address")
            assertEquals(row.columns, d.columns, "${row.id}: columns")
            assertEquals(row.rows, d.rows, "${row.id}: rows")
            assertEquals(row.sizeBits, d.sizeBits, "${row.id}: element size")
            if (d.columns > 1) assertEquals(row.xAddress, d.xAddress, "${row.id}: x axis address")
            if (d.rows > 1) assertEquals(row.yAddress, d.yAddress, "${row.id}: y axis address")
        }
        // The export lists KFPRG and KFURL twice (stock and 5120 scales); the one offered is the first, the stock's.
        for ((id, scale) in mapOf("KFPRG" to 0.039063, "KFURL" to 5.0e-6)) {
            val row = rs4.first { it.id == id }
            assertEquals(row.scale, scale, 1e-12, "$id: the CSV's first row is the stock scale")
            val offeredScale = if (id == "KFURL") 0.3 / 65536 else scale // KFURL's is Bosch's, not the CSV's six decimals
            assertEquals(offeredScale, offered.getValue(id).single().scale, scale * 1e-5, "$id: scale")
        }
        // The 18 IDs the CSV lists with an "(RS4 ...)" note and no other (KFFLLDE's is "(RS4 1E0F2, AR 280A6)").
        assertTrue(
            offered.keys.containsAll(listOf("KFURL", "KFPRG", "KFDLUR", "KFDLUR1", "KFDLUR2", "KFDLURZ", "KFWDKPP", "THLDUVD", "KFWEE",
                "KFWEEK", "SDLDRL", "TDLDRA", "TDLDRA2", "TLDRA", "TULV1", "TULV3", "FPVMXN2", "KFFLLDE")),
            "offered maps: ${offered.keys}"
        )
    }

    @Test
    fun `the RS4 names are not left in the picker as hints with the note`() {
        val hints = KpHintParser.parseFile(kp)
        assertTrue(hints.any { it.name == "KFURL" && it.arAddress == 0x1BDCA }, "KFURL hint carries the z address")
        assertTrue(hints.any { it.name == "KFPRG" && it.arAddress == 0x1BD2E }, "KFPRG hint carries the z address")
    }

    /**
     * #340: the 2019 KP names KFFLLDE "KFFLLDE (RS4 1E0F2, AR 280A6)", carrying both notes. Its layout comes from the
     * counted v2 record (`z = 0x1da52`, `x = 0x12b5c` @ 0.1875, `y = 0x15fd8` @ 0.25, 8x8 16-bit LoHi — matching the
     * WinOLS CSV export), so neither [KpV2Parser.entries] nor [KpHintParser.parseFileDefinitions] marks it with
     * `addressNote` / `kpAddressNote`.
     */
    @Test
    fun `KFFLLDE with both RS4 and AR notes takes its counted layout and clears addressNote`() {
        val intern = assertNotNull(KpHintParser.extractInternBlob(kp.readBytes()))
        val rawEntry = KpV2Parser.entries(intern).first { it.hint.name == "KFFLLDE (RS4 1E0F2, AR 280A6)" }
        val rawDef = assertNotNull(rawEntry.definition, "KFFLLDE counted record has a supported layout")
        assertFalse(rawDef.addressNote, "counted v2 entries never carry the legacy addressNote")

        val offered = assertNotNull(defs.singleOrNull { it.name == "KFFLLDE" }, "offered under plain name KFFLLDE")
        val csvRow = WinOlsCsvParser.parseFile(csv).single { it.rawId == "KFFLLDE (RS4 1E0F2, AR 280A6)" }
        assertEquals(0x1DA52, offered.zAddress)
        assertEquals(csvRow.address, offered.zAddress)
        assertEquals(0x12B5C, offered.xAddress)
        assertEquals(csvRow.xAddress, offered.xAddress)
        assertEquals(0x15FD8, offered.yAddress)
        assertEquals(csvRow.yAddress, offered.yAddress)
        assertEquals(8, offered.columns)
        assertEquals(8, offered.rows)
        assertEquals(16, offered.sizeBits)
        assertFalse(offered.addressNote, "counted layout clears addressNote")

        val tableDef = KpDefinitionAdapter.toTableDefinition(offered)
        assertEquals("KFFLLDE", tableDef.tableName)
        assertTrue(tableDef.zAxis.lsbFirst, "16 Bit (LoHi)")
        assertFalse(tableDef.kpAddressNote, "TableDefinition clears kpAddressNote")
    }
}
