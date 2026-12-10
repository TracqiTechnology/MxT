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

    /**
     * #176: the KP (me7-internal m_3_5/06A906018CG.kp, member `intern`) holds no record named MLOFS
     * (`grep -c MLOFS` = 0); the HFM5 reverse-flow offset is the -200 inside MLHFM's own conversion
     * ("Luftmassen-Durchsatzes, 16 Bit, mit Offset"). The ME7 Funktionsrahmen (me7-internal me7/me7-raw.txt
     * l.50174-50179, l.50214) describes MLOFS as a separate 200 kg/h constant that is subtracted in the
     * MLHFM calculation, which this ECU does not have. The XDF's MLOFS read MLHFM's first word at 0x7554.
     */
    @Test
    fun `XDF defines only MLHFM, the one record the KP names`() {
        val titles = XdfParser.parseToList(XDF_FILE.inputStream()).second.map { it.tableName }
        assertEquals(listOf("MLHFM"), titles)
    }

    @Test
    fun `no two XDF definitions read the same bytes`() {
        val defs = XdfParser.parseToList(XDF_FILE.inputStream()).second
        fun ranges(d: data.parser.xdf.TableDefinition): List<IntRange> {
            fun range(address: Int, count: Int, bits: Int) = address until address + maxOf(count, 1) * maxOf(bits / 8, 1)
            val z = d.zAxis
            return listOfNotNull(
                range(z.address, maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1), z.sizeBits),
                d.xAxis?.takeIf { it.address > 0 }?.let { range(it.address, it.indexCount, it.sizeBits) },
                d.yAxis?.takeIf { it.address > 0 }?.let { range(it.address, it.indexCount, it.sizeBits) }
            )
        }
        val overlaps = mutableListOf<String>()
        for (i in defs.indices) for (j in i + 1 until defs.size) {
            for (a in ranges(defs[i])) for (b in ranges(defs[j])) {
                if (a.first <= b.last && b.first <= a.last) {
                    overlaps += "${defs[i].tableName} 0x${a.first.toString(16)}..0x${a.last.toString(16)} overlaps " +
                        "${defs[j].tableName} 0x${b.first.toString(16)}..0x${b.last.toString(16)}"
                }
            }
        }
        assertTrue(overlaps.isEmpty(), overlaps.joinToString("; "))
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
