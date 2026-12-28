package data.parser.csv

import data.parser.bin.BinParser
import data.parser.bin.EquationEvaluator
import data.parser.kp.KpHintParser
import data.parser.kp.KpMapDefinition
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Acceptance criteria for #479 part 1 (CSV temperature axes and unknown temperature offsets).
 * Expected values are hand-derived from `example/me7/kp/8D0907551M-20190711.csv` and
 * `example/me7/kp/8D0907551M-20190711.kp`: raw 0x18 (24) on 0.75 * X - 48 is -30.0 C (not +18.0 C).
 */
class CsvTemperatureAxisTest {

    private val csvFile = File("example/me7/kp/8D0907551M-20190711.csv")
    private val kpFile = File("example/me7/kp/8D0907551M-20190711.kp")

    @Test
    fun `CSV maps with temperature axes are withheld when no other definition supplies the axis offset`() {
        assertTrue(csvFile.isFile, "Missing CSV fixture: ${csvFile.path}")
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val merged = BinParser.mergeDefinitions(emptyList(), csvDefs)
        val names = merged.mapTo(HashSet()) { it.tableName }

        // NLLM, NFSM and KFNLLNST all have Grad C x-axes whose offset is absent from the CSV.
        assertFalse("NLLM" in names, "NLLM has a Grad C axis with unknown offset and must be withheld")
        assertFalse("NFSM" in names, "NFSM has a Grad C axis with unknown offset and must be withheld")
        assertFalse("KFNLLNST" in names, "KFNLLNST has a Grad C axis with unknown offset and must be withheld")

        // Maps without a temperature axis still survive.
        assertTrue("TMOTNMX" in names, "TMOTNMX is 1x1 with derived value offset and must stay")
        assertTrue("KFZW" in names, "KFZW has % and U/min axes and must stay")
    }

    @Test
    fun `16-column temperature map without raw bounds is withheld`() {
        val csv = Files.createTempFile("temp-no-raw-", ".csv").toFile().apply {
            deleteOnExit()
            writeText(
                """
                "ID","Address","Name","Size","Organization","Description","Units","X Address","Y Address","X Units","Y Units","Scale","X Scale","Y Scale","Value min","Value max"
                "TMOT_OLD","0x0010","Temp without raw bounds","1x1","8 Bit","No raw cols","Grad C","-","-","-","-","0.75","1.0","1.0","143.25","143.25"
                """.trimIndent(),
                Charsets.ISO_8859_1,
            )
        }
        val defs = WinOlsCsvDefinitionAdapter.toTableDefinitions(WinOlsCsvParser.parseFile(csv))
        assertTrue(defs.none { it.tableName == "TMOT_OLD" }, "Temperature map with unknown value offset must be withheld")
    }

    @Test
    fun `withheld CSV temperature-axis map falls back to counted KP definition by name`() {
        assertTrue(csvFile.isFile, "Missing CSV fixture: ${csvFile.path}")
        assertTrue(kpFile.isFile, "Missing KP fixture: ${kpFile.path}")
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val kpDefs = KpHintParser.parseFileDefinitions(kpFile)

        val merged = BinParser.mergeDefinitions(emptyList(), csvDefs, kpDefs)
        val nllm = assertNotNull(merged.firstOrNull { it.tableName == "NLLM" }, "KP's NLLM must fill the gap left by withheld CSV NLLM")
        val xAxis = assertNotNull(nllm.xAxis, "NLLM must carry its temperature x-axis")
        // Raw 0x18 (24) at 0.75 * X - 48 = -30.0 C (missing offset would give +18.0 C)
        assertEquals(-30.0, EquationEvaluator.evaluate(24.0, xAxis.equation), 1e-6)
    }

    @Test
    fun `legacy KP cannot replace a CSV map withheld for a missing temperature offset`() {
        assertTrue(csvFile.isFile, "Missing CSV fixture: ${csvFile.path}")
        val csvDefs = WinOlsCsvParser.parseFile(csvFile)
        val legacyNllm = KpMapDefinition(
            name = "nllm",
            description = "Idle speed",
            arAddress = 0x19A7C,
            columns = 6,
            rows = 1,
            sizeBits = 8,
            scale = 10.0,
            units = "U/min",
            zAddress = 0x19A7C,
            xAddress = 0x1830A,
            xScale = 0.75,
            xUnits = "Grad C",
            addressNote = true,
        )
        val unrelatedLegacyMap = legacyNllm.copy(name = "OTHER_LEGACY_MAP", zAddress = 0x19900)

        val merged = BinParser.mergeDefinitionsWithReasons(emptyList(), csvDefs, listOf(legacyNllm, unrelatedLegacyMap))
        assertFalse(
            merged.tables.any { it.tableName.equals("NLLM", ignoreCase = true) },
            "Legacy KP cannot supply NLLM's temperature offset",
        )
        assertEquals("no CSV temperature axis offset", merged.withheld.single { it.name == "NLLM" }.reason)
        assertTrue(merged.tables.any { it.tableName == unrelatedLegacyMap.name })

        val kpOnly = BinParser.mergeDefinitions(emptyList(), emptyList(), listOf(legacyNllm))
        assertEquals(legacyNllm.name, kpOnly.single().tableName)
    }

    @Test
    fun `CSV temperature-axis map uses the axis offset when another definition defines the same axis storage`() {
        assertTrue(csvFile.isFile, "Missing CSV fixture: ${csvFile.path}")
        val nllmCsv = assertNotNull(WinOlsCsvParser.parseFile(csvFile).firstOrNull { it.id == "NLLM" })
        // Another map (different name) in an XDF defines the exact same axis storage (0x1830A, 8-bit, 6 pts).
        val otherXdfMap = TableDefinition(
            tableName = "SOME_OTHER_MAP",
            tableDescription = "Shares the same temperature axis storage",
            xAxis = AxisDefinition(
                id = "x", type = 0, address = nllmCsv.xAddress, indexCount = nllmCsv.columns,
                sizeBits = nllmCsv.sizeBits, rowCount = 1, columnCount = nllmCsv.columns,
                unit = "Grad C", equation = "0.750000 * X + -48.000000", varId = "X",
                axisValues = emptyList(), lsbFirst = true,
            ),
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z", type = 0, address = 0x19900, indexCount = 6,
                sizeBits = 8, rowCount = 1, columnCount = 6,
                unit = "U/min", equation = "10.0 * X", varId = "X",
                axisValues = emptyList(), lsbFirst = true,
            ),
        )

        val merged = BinParser.mergeDefinitions(listOf(otherXdfMap), listOf(nllmCsv))
        val nllm = assertNotNull(merged.firstOrNull { it.tableName == "NLLM" }, "NLLM must be kept when another definition defines its axis storage")
        val xAxis = assertNotNull(nllm.xAxis)
        assertEquals(nllmCsv.xAddress, xAxis.address)
        assertEquals(-30.0, EquationEvaluator.evaluate(24.0, xAxis.equation), 1e-6)
    }
}
