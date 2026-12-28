package data.parser.kp

import data.parser.bin.BinParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #479 part 2: in `example/me7/kp/8D0907551M-20190711.kp`, NMAXOG is stored as a 2-word record
 * at 0x16312..0x16316 with stored counts 1x1 and both axes source=0. The second word at 0x16314
 * is NMXDKPU. The KP parser must offer only the first word (1x1, 16-bit, 0.25 * X, RPM) as NMAXOG,
 * matching `example/me7/xdf/8D0907551M-20190711.xdf:7390`, without promoting other axis-less records.
 *
 * Hand derivation from `example/me7/bin/8D0907551M-0002.bin`:
 * bytes at 0x16312 are `40 6A` -> u16 LE 0x6A40 = 27200 -> 27200 * 0.25 = 6800.0 rpm.
 */
class KpNmaxogTest {

    private val kpFile = File("example/me7/kp/8D0907551M-20190711.kp")
    private val binFile = File("example/me7/bin/8D0907551M-0002.bin")

    @Test
    fun `551M KP offers NMAXOG as 1x1 16-bit at 0x16312 without promoting other axis-less records`() {
        assertTrue(kpFile.isFile, "Missing KP fixture: ${kpFile.path}")
        assertTrue(binFile.isFile, "Missing BIN fixture: ${binFile.path}")

        val (_, defs) = KpHintParser.parseFileFull(kpFile)
        val byName = defs.associateBy { it.name }

        val nmaxog = assertNotNull(byName["NMAXOG"], "NMAXOG must be offered as a definition from the 551M KP")
        assertEquals(0x16312, nmaxog.zAddress)
        assertEquals(1, nmaxog.columns, "NMAXOG must cover only the first word (1x1)")
        assertEquals(1, nmaxog.rows)
        assertEquals(16, nmaxog.sizeBits)
        assertEquals(0.25, nmaxog.scale, 1e-9)
        assertEquals("RPM", nmaxog.units)

        val td = assertNotNull(nmaxog.tableDefinition)
        assertNull(td.xAxis)
        assertNull(td.yAxis)
        assertEquals(0x16312, td.zAxis.address)
        assertEquals(1, td.zAxis.rowCount)
        assertEquals(1, td.zAxis.columnCount)
        assertEquals(1, td.zAxis.indexCount)
        assertEquals(16, td.zAxis.sizeBits)

        // No definition named NMAXOG may cover 0x16314 (NMXDKPU).
        val nmaxogDefs = defs.filter { it.name == "NMAXOG" }
        assertEquals(1, nmaxogDefs.size)
        val zEnd = td.zAxis.address + td.zAxis.indexCount * (td.zAxis.sizeBits / 8)
        assertEquals(0x16314, zEnd, "NMAXOG byte span must end before 0x16314 (NMXDKPU)")

        // Reads 6800.0 rpm from stock 551M BIN (`40 6A` = 27200 * 0.25).
        val (_, map) = binFile.inputStream().use { BinParser.parseToList(it, listOf(td)) }.single()
        assertEquals(6800.0, map.zAxis[0][0], 1e-6)

        // Other axis-less / mismatched-count records must stay hints only (definition == null in KpV2Parser.entries).
        val intern = assertNotNull(KpHintParser.extractInternBlob(kpFile.readBytes()))
        val entries = KpV2Parser.entries(intern)
        for (stillHint in listOf("DFRBAF", "DFRBAM", "DFRVAF", "DFRVAM", "TNSC", "SLD04LDUB")) {
            assertNull(byName[stillHint], "$stillHint must remain a hint, not a definition")
            val matching = entries.filter { it.hint.name == stillHint }
            assertTrue(matching.isNotEmpty(), "$stillHint should still appear in KP entries")
            assertTrue(matching.all { it.definition == null }, "$stillHint must not be promoted to a definition")
        }
    }
}
