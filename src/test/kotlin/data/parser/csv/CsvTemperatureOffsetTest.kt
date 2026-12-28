package data.parser.csv

import data.adapter.FileBinWriteGateway
import data.parser.bin.BinParser
import data.parser.bin.EquationEvaluator
import domain.math.map.Map3d
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Hand-derived expectations from `example/me7/kp/8D0907551M-20190711.csv` and
 * `example/me7/bin/8D0907551M-0002.bin` (`xxd` bytes and the export's own Value min/max + raw hex columns).
 */
class CsvTemperatureOffsetTest {

    private val csvFile = File("example/me7/kp/8D0907551M-20190711.csv")
    private val binFile = File("example/me7/bin/8D0907551M-0002.bin")

    @Test
    fun `every 1x1 temperature map in the 551M CSV decodes with its derived offset`() {
        assertTrue(csvFile.isFile, "Missing CSV fixture: ${csvFile.path}")
        assertTrue(binFile.isFile, "Missing BIN fixture: ${binFile.path}")

        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val tableDefs = WinOlsCsvDefinitionAdapter.toTableDefinitions(csvDefs)
        val tables = binFile.inputStream().use { BinParser.parseToList(it, tableDefs) }
            .associate { (def, map) -> def.tableName to (def to map) }

        // Eight 8-bit Grad C maps with offset -48 (byte * 0.75 - 48):
        // TMNSMN @ 0x11676 = 0x83 (131) -> 50.25
        // TANSKOB @ 0x11F48 = 0xFB (251) -> 140.25
        // TKOMBKOA @ 0x11F72 = 0xDE (222) -> 118.5
        // TKOMBKOE @ 0x11F73 = 0xDD (221) -> 117.75
        // TMKOAO @ 0x11F85 = 0xFE (254) -> 142.5
        // TMKOAU @ 0x11F86 = 0x01 (1)   -> -47.25 (unsigned despite negative physical value)
        // TMSTMAD @ 0x11F87 = 0x60 (96) -> 24.0
        // TMOTNMX @ 0x16316 = 0xFF (255)-> 143.25
        val expected8Bit = mapOf(
            "TMNSMN" to 50.25,
            "TANSKOB" to 140.25,
            "TKOMBKOA" to 118.5,
            "TKOMBKOE" to 117.75,
            "TMKOAO" to 142.5,
            "TMKOAU" to -47.25,
            "TMSTMAD" to 24.0,
            "TMOTNMX" to 143.25,
        )
        for ((name, expected) in expected8Bit) {
            val (def, map) = assertNotNull(tables[name], "$name missing from CSV tables")
            assertFalse(def.zAxis.isSigned, "$name must be unsigned")
            assertEquals(expected, map.zAxis[0][0], 1e-6, "$name decoded temperature")
        }

        // Four 16-bit Grad C / grad C maps with offset -50 (u16 LE * 0.019531 - 50):
        // TABGBTS @ 0x1C4B2 = 00 6E (28160) -> 499.99296
        // TABGSS  @ 0x1C514 = 00 CE (52736) -> 979.986816
        // TABGSS2 @ 0x1C516 = 00 CE (52736) -> 979.986816
        // TDATSO  @ 0x1C51E = 00 6E (28160) -> 499.99296
        val expected16Bit = mapOf(
            "TABGBTS" to 499.99296,
            "TABGSS" to 979.986816,
            "TABGSS2" to 979.986816,
            "TDATSO" to 499.99296,
        )
        for ((name, expected) in expected16Bit) {
            val (def, map) = assertNotNull(tables[name], "$name missing from CSV tables")
            assertFalse(def.zAxis.isSigned, "$name must be unsigned")
            assertEquals(expected, map.zAxis[0][0], 1e-6, "$name decoded temperature")
        }
    }

    @Test
    fun `KFLDHBN_PSI derives the -14_7 offset matching the 2019 XDF`() {
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val row = assertNotNull(csvDefs.firstOrNull { it.id == "KFLDHBN_PSI" }, "KFLDHBN_PSI missing")
        val tableDef = WinOlsCsvDefinitionAdapter.toTableDefinition(row)

        assertFalse(tableDef.zAxis.isSigned)
        // 0.226621 * 0x6D (109) - 14.7 = 10.001689; 0.226621 * 0xC0 (192) - 14.7 = 28.811232
        assertEquals(10.001689, EquationEvaluator.evaluate(0x6D.toDouble(), tableDef.zAxis.equation), 1e-6)
        assertEquals(28.811232, EquationEvaluator.evaluate(0xC0.toDouble(), tableDef.zAxis.equation), 1e-6)
    }

    @Test
    fun `negative-scale unsigned map DWKRMSN stays unsigned instead of signed`() {
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val row = assertNotNull(csvDefs.firstOrNull { it.id == "DWKRMSN" }, "DWKRMSN missing")
        val tableDef = WinOlsCsvDefinitionAdapter.toTableDefinition(row)

        assertFalse(tableDef.zAxis.isSigned, "DWKRMSN has scale -0.75 with unsigned raw bytes 0x02..0x05")
        assertEquals("-0.75 * X", tableDef.zAxis.equation)
    }

    @Test
    fun `writing TMOTNMX through BinWriteGateway applies the offset and refuses out-of-range values`() {
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val tableDefs = WinOlsCsvDefinitionAdapter.toTableDefinitions(csvDefs)
        val tmotnmx = assertNotNull(tableDefs.firstOrNull { it.tableName == "TMOTNMX" })

        val draft = Files.createTempFile("csv-tmotnmx-", ".bin").toFile().apply {
            deleteOnExit()
            writeBytes(binFile.readBytes())
        }
        val gateway = FileBinWriteGateway(knownDefinitionsProvider = { tableDefs })

        // 72.0 C -> raw = (72.0 + 48.0) / 0.75 = 160 = 0xA0 at 0x16316 (without offset it would store 0x60)
        gateway.writeBatchToFile(draft, listOf(tmotnmx to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(72.0)))))
        val afterWrite = draft.readBytes()
        assertEquals(0xA0, afterWrite[0x16316].toInt() and 0xFF, "TMOTNMX byte at 0x16316 for 72.0 C")

        // 144.0 C exceeds 255 * 0.75 - 48 = 143.25 C -> must be refused without modifying the draft
        assertFails("Value above 143.25 C must be refused, never clamped") {
            gateway.writeBatchToFile(draft, listOf(tmotnmx to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(144.0)))))
        }
        assertContentEquals(afterWrite, draft.readBytes(), "Refused write must leave draft bytes unchanged")
    }

    @Test
    fun `signed KFZW keeps its sign and zero offset`() {
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val row = assertNotNull(csvDefs.firstOrNull { it.id == "KFZW" }, "KFZW missing")
        val tableDef = WinOlsCsvDefinitionAdapter.toTableDefinition(row)

        assertTrue(tableDef.zAxis.isSigned, "KFZW must be signed")
        assertEquals("0.75 * X", tableDef.zAxis.equation)
        // Raw 0x39 (57) -> 42.75, raw 0xEE (-18 signed) -> -13.5
        assertEquals(42.75, EquationEvaluator.evaluate(57.0, tableDef.zAxis.equation), 1e-9)
        assertEquals(-13.5, EquationEvaluator.evaluate(-18.0, tableDef.zAxis.equation), 1e-9)
    }

    @Test
    fun `all-negative signed map with both raws having top bit set stays signed with zero offset`() {
        val csv = Files.createTempFile("all-neg-signed-", ".csv").toFile().apply {
            deleteOnExit()
            writeText(
                """
                "ID","Address","Name","Size","Organization","Description","Units","X Address","Y Address","X Units","Y Units","Scale","X Scale","Y Scale","Value min","Value max","Value min*1","Value max*1"
                "ALLNEG","0x0002","All negative signed","1x2","8 Bit","Test","grad KW","-","-","-","-","0.75","1.0","1.0","-13.5","-3.0","0xee","0xfc"
                """.trimIndent(),
                Charsets.ISO_8859_1,
            )
        }
        val defs = WinOlsCsvDefinitionAdapter.toTableDefinitions(WinOlsCsvParser.parseFile(csv))
        val td = defs.single()
        assertTrue(td.zAxis.isSigned, "All-negative signed map must remain signed")
        assertEquals("0.75 * X", td.zAxis.equation)

        // Verify raw byte 0x39 (57) reads 42.75 through BinParser, not -149.25
        val bin = ByteArray(4).apply { this[2] = 0x39; this[3] = 0xEE.toByte() }
        val (_, map) = BinParser.parseToList(bin.inputStream(), listOf(td)).single()
        assertEquals(42.75, map.zAxis[0][0], 1e-9)
        assertEquals(-13.5, map.zAxis[1][0], 1e-9)
    }

    @Test
    fun `32-bit row JumpToALNLS ignores zero raw bounds and keeps identity equation`() {
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val row = assertNotNull(csvDefs.firstOrNull { it.id == "JumpToALNLS" }, "JumpToALNLS missing")
        val tableDef = WinOlsCsvDefinitionAdapter.toTableDefinition(row)

        assertFalse(tableDef.zAxis.isSigned)
        assertEquals("X", tableDef.zAxis.equation)
    }

    @Test
    fun `16-column non-temperature row without raw bounds keeps legacy signedness and scale`() {
        val csv = Files.createTempFile("legacy-16col-", ".csv").toFile().apply {
            deleteOnExit()
            writeText(
                """
                "ID","Address","Name","Size","Organization","Description","Units","X Address","Y Address","X Units","Y Units","Scale","X Scale","Y Scale","Value min","Value max"
                "OLDMAP","0x0010","Old map","1x1","8 Bit","No raw cols","grad KW","-","-","-","-","0.75","1.0","1.0","-7.5","7.5"
                """.trimIndent(),
                Charsets.ISO_8859_1,
            )
        }
        val defs = WinOlsCsvDefinitionAdapter.toTableDefinitions(WinOlsCsvParser.parseFile(csv))
        val td = defs.single()
        assertTrue(td.zAxis.isSigned)
        assertEquals("0.75 * X", td.zAxis.equation)
    }
}
