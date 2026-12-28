package data.parser.a2l

import data.parser.bin.BinParser
import data.writer.BinWriter
import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * A processor stores its words in one order. ASAP2 pairs `BIG_ENDIAN` with `MSB_LAST`, the other way round from
 * everyday use, and A2Ls exist with either meaning, so those two words alone do not say which byte comes first.
 */
class A2lByteOrderTest {
    private fun a2l(cpu: String?, byteOrder: String?) = """
        /begin MOD_PAR "" ${cpu?.let { "CPU_TYPE \"$it\"" }.orEmpty()} /end MOD_PAR
        /begin MOD_COMMON "" ${byteOrder?.let { "BYTE_ORDER $it" }.orEmpty()} ALIGNMENT_WORD 2 /end MOD_COMMON
        /begin COMPU_METHOD CM_raw "" RAT_FUNC "%5.0" "-" COEFFS 0 1 0 0 0 1 /end COMPU_METHOD
        /begin RECORD_LAYOUT CurveU16
          NO_AXIS_PTS_X 1 UWORD
          AXIS_PTS_X 2 UWORD INDEX_INCR DIRECT
          FNC_VALUES 3 UWORD ROW_DIR
        /end RECORD_LAYOUT
        /begin CHARACTERISTIC INVENTED "a curve" CURVE 0x100 CurveU16 0 CM_raw 0 65535
          /begin AXIS_DESCR STD_AXIS n CM_raw 3 0 65535 /end AXIS_DESCR
        /end CHARACTERISTIC
    """.trimIndent()

    private fun lowByteFirst(cpu: String?, byteOrder: String?) =
        A2lParser.parse(a2l(cpu, byteOrder)).toTableDefinitions().single().zAxis.lsbFirst

    @Test
    fun `an ME7 file that says BIG_ENDIAN is read and written low byte first`(@TempDir dir: File) {
        fun words(vararg values: Int) = values.flatMap { listOf(it.toByte(), (it shr 8).toByte()) }.toByteArray()
        val before = ByteArray(0x200).also { words(3, 1000, 3000, 6000, 258, 515, 772).copyInto(it, 0x100) }
        val bin = File(dir, "me7.bin").apply { writeBytes(before) }
        val definition = A2lParser.parse(a2l("S80166", "BIG_ENDIAN")).toTableDefinitions().single()

        val map = BinParser.parseToList(bin.inputStream(), listOf(definition)).single().second
        assertEquals(listOf(1000.0, 3000.0, 6000.0), map.xAxis.toList())
        assertEquals(listOf(258.0, 515.0, 772.0), map.zAxis.flatten())

        BinWriter.write(bin, definition, Map3d(map.xAxis, map.yAxis, arrayOf(arrayOf(258.0, 4660.0, 772.0))))
        assertContentEquals(before.also { words(4660).copyInto(it, 0x10A) }, bin.readBytes())
    }

    @Test
    fun `a C16x or TriCore is low byte first when the file does not say it clearly`() {
        for (cpu in listOf("S80166", "C167CS", "ST10F275", "TriCore", "TC1796")) {
            for (order in listOf("BIG_ENDIAN", "LITTLE_ENDIAN", null)) {
                assertEquals(true, lowByteFirst(cpu, order), "$cpu $order")
            }
        }
    }

    @Test
    fun `MSB_FIRST and MSB_LAST are taken as written`() {
        for (cpu in listOf("S80166", "TriCore", "GoldenOak", null)) {
            assertEquals(true, lowByteFirst(cpu, "MSB_LAST"), "$cpu")
            assertEquals(false, lowByteFirst(cpu, "MSB_FIRST"), "$cpu")
        }
    }

    @Test
    fun `the forms that also order a long's words keep the byte order they name`() {
        for (cpu in listOf("S80166", "TriCore", "GoldenOak", null)) {
            assertEquals(true, lowByteFirst(cpu, "MSB_LAST_MSW_FIRST"), "$cpu")
            assertEquals(false, lowByteFirst(cpu, "MSB_FIRST_MSW_LAST"), "$cpu")
        }
    }

    @Test
    fun `another or unnamed processor stays high byte first when the file does not say it clearly`() {
        for (cpu in listOf("GoldenOak", "MPC562", "", null)) {
            for (order in listOf("BIG_ENDIAN", "LITTLE_ENDIAN", null)) {
                assertEquals(false, lowByteFirst(cpu, order), "$cpu $order")
            }
        }
    }
}
