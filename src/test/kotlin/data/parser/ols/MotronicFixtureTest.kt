package data.parser.ols

import data.parser.xdf.XdfParser
import java.io.File
import kotlin.test.*

/**
 * Integration tests for Motronic M3.8.3 test fixtures.
 *
 * Verifies that the generated XDF loads with [XdfParser] and produces
 * sensible map data when combined with the M3.8.3 BIN file.
 */
class MotronicFixtureTest {

    companion object {
        private val XDF_FILE = File("example/motronic/06A906018CG.xdf")
        private val BIN_FILE = File("example/motronic/06A906018CG.bin")
    }

    @Test
    fun `XDF file exists and is valid XML`() {
        assertTrue(XDF_FILE.exists(), "XDF fixture must exist at ${XDF_FILE.path}")

        val content = XDF_FILE.readText()
        assertTrue(content.contains("<XDFFORMAT"), "Must be valid XDF format")
        assertTrue(content.contains("</XDFFORMAT>"), "Must have closing tag")
        assertTrue(content.contains("06A906018CG"), "Must reference correct ECU")
    }

    @Test
    fun `BIN file exists and is 256KB`() {
        assertTrue(BIN_FILE.exists(), "BIN fixture must exist at ${BIN_FILE.path}")
        assertEquals(262144, BIN_FILE.length().toInt(), "M3.8.3 BIN must be 256KB")
    }

    @Test
    fun `XDF contains MLHFM table`() {
        if (!XDF_FILE.exists()) return

        val content = XDF_FILE.readText()
        assertTrue(content.contains("<title>MLHFM</title>"), "XDF must contain MLHFM")
        assertTrue(content.contains("kg/h"), "MLHFM must have kg/h unit")
    }

    /**
     * MLHFM per WinOLS KP me7-internal/m_3_5/06A906018CG.kp: 256 x u16 little endian at 0x7554,
     * kg/h = 0.125 x word - 200, one row per 0.01953125 V (see replay/ClosedOpenLoopW8).
     */
    private fun mlhfmWords(): List<Int> {
        val bin = BIN_FILE.readBytes()
        return (0 until 256).map { i ->
            val offset = 0x7554 + i * 2
            (bin[offset].toInt() and 0xFF) or ((bin[offset + 1].toInt() and 0xFF) shl 8)
        }
    }

    @Test
    fun `XDF defines MLHFM as the 256 row curve with its offset`() {
        val mlhfm = XdfParser.parseToList(XDF_FILE.inputStream()).second.single { it.tableName == "MLHFM" }
        assertEquals(0x7554, mlhfm.zAxis.address)
        assertEquals(256, mlhfm.zAxis.rowCount)
        assertEquals("0.125 * X - 200", mlhfm.zAxis.equation)
        val volts = mlhfm.yAxis!!.axisValues.map { it.second.toDouble() }
        assertEquals(List(256) { it * 0.01953125 }, volts)
    }

    @Test
    fun `MLHFM data is monotonically non-decreasing`() {
        val values = mlhfmWords()
        for (i in 1 until values.size) {
            assertTrue(values[i] >= values[i - 1],
                "MLHFM must be monotonically non-decreasing at index $i: " +
                        "${values[i]} < ${values[i - 1]}")
        }
    }

    @Test
    fun `MLHFM runs from zero airflow to the curve's maximum`() {
        val kgh = mlhfmWords().map { it * 0.125 - 200.0 }
        // `40 06` = 1600 for the first twelve rows, `4b 1b` = 6987 for the last.
        assertEquals(List(12) { 0.0 }, kgh.take(12))
        assertTrue(kgh[12] > 0.0)
        assertEquals(673.375, kgh.last())
    }
}
