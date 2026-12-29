package data.parser.csv

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #597: a WinOLS CSV row gives one width, that of the values. An axis has its own.
 *
 * Breakpoints worked out by hand from `xxd` of `binaries/me7/8D0907551M-0002.bin`:
 * - TVUB, 5 bytes at 0x14EE9 (0x14EE8 holds the count 05): 64 8F AB C8 FE, times 0.0704 V
 * - WDKUGDN, 12 bytes at 0x100A4: 06 0D 13 19 26 32 3F 4B 58 64 7D 96, times 40 rpm
 * - KFMRES x, 4 words at 0x12A9E: 1200 1A00 2600 3300, times 100/65536 %
 * - KFMRES y, 6 words at 0x12AA8: 0B40 0D48 0FA0 1388 1770 1F40, times 0.25 rpm
 */
class CsvAxisWidthTest {

    private val csvFile = File("example/me7/kp/8D0907551M-20190711.csv")
    private val xdfFile = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val binFile = File("binaries/me7/8D0907551M-0002.bin")

    private fun rows(vararg rows: String): List<WinOlsCsvMapDefinition> =
        Files.createTempFile("axis-width-", ".csv").toFile().let { file ->
            file.deleteOnExit()
            file.writeText((listOf(HEADER) + rows).joinToString("\n"), Charsets.ISO_8859_1)
            WinOlsCsvParser.parseFile(file)
        }

    private fun row(
        id: String, address: String, size: String, bits: String,
        x: String = "-", y: String = "-", xUnit: String = "-", yUnit: String = "-",
        xScale: String = "1.0", yScale: String = "1.0",
    ) = """"$id","$address","$id","$size","$bits","-","-","$x","$y","$xUnit","$yUnit","1.0","$xScale","$yScale","0.0","255.0","0x0","0xff""""

    private fun table(definitions: List<WinOlsCsvMapDefinition>, name: String): TableDefinition? =
        BinParser.mergeDefinitions(emptyList(), definitions).firstOrNull { it.tableName == name }

    private fun reasons(definitions: List<WinOlsCsvMapDefinition>): Map<String, String> =
        BinParser.mergeDefinitionsWithReasons(emptyList(), definitions).withheld.associate { it.name to it.reason }

    // ── The bundled 551M export ─────────────────────────────────────────

    @Test
    fun `axes of the bundled CSV read as the bytes of the M-box say`() {
        val definitions = BinParser.mergeDefinitions(emptyList(), WinOlsCsvParser.parseFile(csvFile))
        val read = binFile.inputStream().use { BinParser.parseToList(it, definitions) }
            .associate { (definition, map) -> definition.tableName to map }

        fun near(expected: List<Double>, actual: Array<Double>?, what: String) {
            assertNotNull(actual, what)
            assertEquals(expected.size, actual.size, what)
            expected.zip(actual).forEach { (e, a) -> assertEquals(e, a, 1e-6, "$what: ${actual.toList()}") }
        }
        near(listOf(7.04, 10.0672, 12.0384, 14.08, 17.8816), read["TVUB"]?.xAxis, "TVUB")
        near(
            listOf(240.0, 520.0, 760.0, 1000.0, 1520.0, 2000.0, 2520.0, 3000.0, 3520.0, 4000.0, 5000.0, 6000.0),
            read["WDKUGDN"]?.xAxis, "WDKUGDN",
        )
        near(listOf(7.03125, 10.15625, 14.84375, 19.921875), read["KFMRES"]?.xAxis, "KFMRES x")
        near(listOf(720.0, 850.0, 1000.0, 1250.0, 1500.0, 2000.0), read["KFMRES"]?.yAxis, "KFMRES y")
    }

    @Test
    fun `every axis the bundled CSV shares with the XDF has the XDF's width, or its map is withheld`() {
        val xdf = xdfFile.inputStream().use { XdfParser.parseToList(it).second }
        val widths = xdf.flatMap { definition ->
            listOfNotNull(definition.xAxis, definition.yAxis).filter { it.address > 0 }
                .map { Triple(definition.tableName, it.address, it.indexCount) to it.sizeBits }
        }.toMap()
        val merged = BinParser.mergeDefinitionsWithReasons(emptyList(), WinOlsCsvParser.parseFile(csvFile))

        val shared = merged.tables.flatMap { definition ->
            listOfNotNull(definition.xAxis, definition.yAxis).filter { it.indexCount > 1 }
                .map { Triple(definition.tableName, it.address, it.indexCount) to it.sizeBits }
        }.toMap().filterKeys { it in widths }
        assertEquals(emptyMap(), shared.filter { (axis, bits) -> widths[axis] != bits })

        // Nothing else may have been given up for it.
        val byWidth = merged.withheld.filter { it.reason == NO_WIDTH }.map { it.name }
        assertEquals(listOf("KFFLDEO"), byWidth)
        assertTrue(shared.size >= 80, "only ${shared.size} axes compared")
    }

    // ── What proves a width ─────────────────────────────────────────────

    @Test
    fun `an unnamed row at the axis gives its width`() {
        val definitions = rows(
            row("-", "0x2000", "8x1", "16 Bit (LoHi)"),
            row("CURVE", "0x3000", "8x1", "8 Bit", x = "0x2000", xUnit = "V"),
        )
        assertEquals(listOf("CURVE"), definitions.map { it.id }, "unnamed rows stay out of the list")
        assertEquals(16, table(definitions, "CURVE")?.xAxis?.sizeBits)
    }

    @Test
    fun `an axis at an odd address holds bytes`() {
        val definitions = rows(row("CURVE", "0x3000", "8x1", "16 Bit (LoHi)", x = "0x2001", xUnit = "V"))
        assertEquals(8, table(definitions, "CURVE")?.xAxis?.sizeBits)
    }

    @Test
    fun `an axis without room for words holds bytes`() {
        val definitions = rows(row("CURVE", "0x200a", "8x1", "16 Bit (LoHi)", x = "0x2000", xUnit = "V"))
        assertEquals(8, table(definitions, "CURVE")?.xAxis?.sizeBits)
    }

    @Test
    fun `an axis that fills the space to the next one with words holds words`() {
        // The y-axis starts right after 4 words of x; the values start after 6 words of y and the next count word.
        val definitions = rows(
            row("MAP", "0x2016", "4x6", "8 Bit", x = "0x2000", y = "0x2008", xUnit = "V", yUnit = "V"),
        )
        val map = assertNotNull(table(definitions, "MAP"))
        assertEquals(16, map.xAxis?.sizeBits)
        assertEquals(16, map.yAxis?.sizeBits)
    }

    @Test
    fun `a scale too fine to reach the unit's range in a byte means words`() {
        val definitions = rows(
            row("FINE", "0x3000", "8x1", "8 Bit", x = "0x2000", xUnit = "U/min", xScale = "0.25"),
            row("COARSE", "0x5000", "8x1", "8 Bit", x = "0x4000", xUnit = "U/min", xScale = "40.0"),
        )
        assertEquals(16, table(definitions, "FINE")?.xAxis?.sizeBits)
        assertEquals(8, table(definitions, "COARSE")?.xAxis?.sizeBits)
    }

    @Test
    fun `an axis no source proves the width of withholds its map with the reason`() {
        val definitions = rows(
            row("OPEN", "0x3000", "8x1", "16 Bit (LoHi)", x = "0x2000", xUnit = "V"),
            row("OPEN_Y", "0x5000", "1x8", "8 Bit", y = "0x4000", yUnit = "V"),
        )
        assertNull(table(definitions, "OPEN"))
        assertEquals(mapOf("OPEN" to NO_WIDTH, "OPEN_Y" to NO_WIDTH), reasons(definitions))
    }

    @Test
    fun `an axis of one point keeps the width of the values`() {
        val definitions = rows(row("POINT", "0x3000", "1x1", "16 Bit (LoHi)", x = "0x2000"))
        assertEquals(16, table(definitions, "POINT")?.xAxis?.sizeBits)
    }

    @Test
    fun `another definition of the car gives the width of an axis the CSV leaves open`() {
        val definitions = rows(row("OPEN", "0x3000", "8x1", "16 Bit (LoHi)", x = "0x2000", xUnit = "V"))
        fun axis(id: String, address: Int, bits: Int, count: Int) = AxisDefinition(
            id = id, type = 0, address = address, indexCount = count, sizeBits = bits, rowCount = 1,
            columnCount = count, unit = "V", equation = "X", varId = "X", axisValues = emptyList(),
        )
        val other = TableDefinition("OTHER", "", axis("x", 0x2000, 8, 8), null, axis("z", 0x6000, 8, 8))

        val merged = BinParser.mergeDefinitionsWithReasons(listOf(other), definitions)
        assertEquals(8, merged.tables.single { it.tableName == "OPEN" }.xAxis?.sizeBits)
        assertEquals(emptyList(), merged.withheld)
    }

    @Test
    fun `words under a map of bytes are read in the byte order of the file`() {
        val definitions = rows(
            row("WORDS", "0x0040", "1x1", "16 Bit (HiLo)"),
            row("CURVE", "0x0020", "2x1", "8 Bit", x = "0x0010", xUnit = "U/min", xScale = "0.25"),
        )
        val bin = ByteArray(0x50).also {
            it[0x10] = 0x0F; it[0x11] = 0xA0.toByte() // 4000 * 0.25
            it[0x12] = 0x1F; it[0x13] = 0x40 // 8000 * 0.25
        }
        val curve = BinParser.parseToList(bin.inputStream(), BinParser.mergeDefinitions(emptyList(), definitions))
            .single { it.first.tableName == "CURVE" }.second
        assertContentEquals(arrayOf(1000.0, 2000.0), curve.xAxis)
    }

    private companion object {
        const val NO_WIDTH = "no CSV axis width"
        const val HEADER = "\"ID\",\"Address\",\"Name\",\"Size\",\"Organization\",\"Description\",\"Units\",\"X Address\"," +
            "\"Y Address\",\"X Units\",\"Y Units\",\"Scale\",\"X Scale\",\"Y Scale\",\"Value min\",\"Value max\"," +
            "\"Value min*1\",\"Value max*1\""
    }
}
