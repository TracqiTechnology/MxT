package data.parser.xdf

import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvDefinitionAdapter
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #479 part 3: on a recognized ME7 551M BIN (`example/me7/bin/8D0907551M-0002.bin`), KFNLLNST
 * lives at z = 0x19A21 (6x6, 8-bit, 10 * X rpm) over the temperature axis at 0x18303 (6 x 8-bit,
 * 0.75 * X - 48 C), as in the 2019 XDF. The 20170411 XDF, the 2019 KP and the CSV point at 0x19A1B
 * and 0x1830A instead.
 *
 * Hand-derived from `xxd` of `example/me7/bin/8D0907551M-0002.bin`:
 * - 0x18303 (after count byte 0x06 at 0x18302): 18 40 5b 6d 90 b8 -> -30.0, 0.0, 20.25, 33.75, 60.0, 90.0 C
 * - 0x19A21 row 0: 78 78 78 78 50 3c -> 1200, 1200, 1200, 1200, 800, 600 rpm
 *   (old buggy read at 0x19A1B: 92 80 80 80 80 80 -> 1460, 1280, 1280, 1280, 1280, 1280 rpm)
 */
class Kfnllnst551mAddressTest {

    private val binFile = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf2019 = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val xdf2017 = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
    private val kp2019 = File("example/me7/kp/8D0907551M-20190711.kp")
    private val csv2019 = File("example/me7/kp/8D0907551M-20190711.csv")

    private val expectedTemps = listOf(-30.0, 0.0, 20.25, 33.75, 60.0, 90.0)
    private val expectedRow0 = listOf(1200.0, 1200.0, 1200.0, 1200.0, 800.0, 600.0)

    @Test
    fun `KFNLLNST from 2017 XDF, 2019 KP and CSV reads values at 0x19A21 over 0x18303 matching 2019 XDF`() {
        val bin = binFile.readBytes()

        val refDefs = xdf2019.inputStream().use { XdfParser.parseToList(it).second }
        val (refDef, refMap) = bin.inputStream().use { BinParser.parseToList(it, refDefs) }
            .single { it.first.tableName == "KFNLLNST" }
        assertEquals(0x19A21, refDef.zAxis.address)
        assertEquals(0x18303, refDef.xAxis!!.address)
        assertEquals(expectedTemps, refMap.xAxis.toList())
        assertEquals(expectedRow0, refMap.zAxis[0].toList())

        // 20170411 XDF
        val defs2017 = xdf2017.inputStream().use { XdfParser.parseToList(it).second }
        val (def2017, map2017) = bin.inputStream().use { BinParser.parseToList(it, defs2017) }
            .single { it.first.tableName == "KFNLLNST" }
        assertEquals(0x19A21, def2017.zAxis.address, "2017 XDF KFNLLNST z address")
        assertEquals(0x18303, def2017.xAxis!!.address, "2017 XDF KFNLLNST x address")
        assertEquals(refMap.xAxis.toList(), map2017.xAxis.toList(), "2017 XDF KFNLLNST x axis")
        assertEquals(refMap.yAxis.toList(), map2017.yAxis.toList(), "2017 XDF KFNLLNST y axis")
        assertEquals(refMap.zAxis.map { it.toList() }, map2017.zAxis.map { it.toList() }, "2017 XDF KFNLLNST z cells")

        // 2019 KP
        val kpDefs = KpDefinitionAdapter.toTableDefinitions(KpHintParser.parseFileDefinitions(kp2019))
        val (defKp, mapKp) = bin.inputStream().use { BinParser.parseToList(it, kpDefs) }
            .single { it.first.tableName == "KFNLLNST" }
        assertEquals(0x19A21, defKp.zAxis.address, "2019 KP KFNLLNST z address")
        assertEquals(0x18303, defKp.xAxis!!.address, "2019 KP KFNLLNST x address")
        assertEquals(expectedTemps, mapKp.xAxis.toList(), "2019 KP KFNLLNST x axis")
        assertEquals(refMap.zAxis.map { it.toList() }, mapKp.zAxis.map { it.toList() }, "2019 KP KFNLLNST z cells")

        // 2019 CSV (with the 2017 XDF's temperature axis equation at 0x1830A so KFNLLNST is kept by CSV conversion)
        val csvRow = assertNotNull(WinOlsCsvParser.parseFile(csv2019).firstOrNull { it.id == "KFNLLNST" })
        val csvTable = WinOlsCsvDefinitionAdapter.toTableDefinition(csvRow)
        val (defCsv, mapCsv) = bin.inputStream().use { BinParser.parseToList(it, listOf(csvTable)) }.single()
        assertEquals(0x19A21, defCsv.zAxis.address, "CSV KFNLLNST z address")
        assertEquals(0x18303, defCsv.xAxis!!.address, "CSV KFNLLNST x address")
        assertEquals(refMap.zAxis.map { it.toList() }, mapCsv.zAxis.map { it.toList() }, "CSV KFNLLNST z cells")
    }

    @Test
    fun `a 1x6 curve at 0x19A1B on another axis is left untouched on a 551M BIN`() {
        val bin = binFile.readBytes()
        val otherCurve = TableDefinition(
            tableName = "OTHER_CURVE_AT_19A1B",
            tableDescription = "Curve that genuinely lives at 0x19A1B",
            xAxis = AxisDefinition(
                id = "x", type = 0, address = 0x18341, indexCount = 6,
                sizeBits = 8, rowCount = 1, columnCount = 6,
                unit = "s", equation = "X", varId = "X", axisValues = emptyList(), lsbFirst = true,
            ),
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z", type = 0, address = 0x19A1B, indexCount = 6,
                sizeBits = 8, rowCount = 1, columnCount = 6,
                unit = "U/min", equation = "10.0 * X", varId = "X", axisValues = emptyList(), lsbFirst = true,
            ),
        )
        val (parsedDef, parsedMap) = bin.inputStream().use { BinParser.parseToList(it, listOf(otherCurve)) }.single()
        assertEquals(0x19A1B, parsedDef.zAxis.address, "Non-KFNLLNST curve at 0x19A1B must not be moved")
        assertEquals(0x18341, parsedDef.xAxis!!.address)
        // Raw bytes at 0x19A1B are 92 80 80 80 80 80 -> 1460, 1280, 1280, 1280, 1280, 1280
        assertEquals(listOf(1460.0, 1280.0, 1280.0, 1280.0, 1280.0, 1280.0), parsedMap.zAxis[0].toList())
    }
}
