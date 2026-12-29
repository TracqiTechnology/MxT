package data.parser.csv

import data.parser.bin.BinParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #479 part 1: a CSV map whose only temperature axis is the y-axis is withheld as well. In
 * `example/me7/kp/8D0907551M-20190711.csv` KFWKSTT (X "-", Y "Grad C") and KFLAFWL (X "%", Y "Grad C")
 * have a Y scale of 0.75 and no axis offset anywhere in the export.
 */
class CsvTemperatureYAxisWithheldTest {

    private val csvFile = File("example/me7/kp/8D0907551M-20190711.csv")

    @Test
    fun `CSV maps whose only temperature axis is the y-axis are withheld and named with the reason`() {
        assertTrue(csvFile.isFile, "Missing CSV fixture: ${csvFile.path}")
        val merged = BinParser.mergeDefinitionsWithReasons(emptyList(), WinOlsCsvParser.parseFile(csvFile))
        val names = merged.tables.mapTo(HashSet()) { it.tableName }

        assertEquals(emptyList(), listOf("KFWKSTT", "KFLAFWL").filter { it in names }, "shown without an axis offset")
        val withheld = merged.withheld.associate { it.name to it.reason }
        assertEquals("no CSV temperature axis offset", withheld["KFWKSTT"])
        assertEquals("no CSV temperature axis offset", withheld["KFLAFWL"])
    }
}
