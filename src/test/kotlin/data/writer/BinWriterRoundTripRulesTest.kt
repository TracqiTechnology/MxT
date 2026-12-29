package data.writer

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The two write-back problems the real-file sweep found:
 *
 * 1. A value read from the BIN must be written back as the same raw number. Scales
 *    such as ME7's "0.019531 * X+ -50.000000" used to drop one raw count, because the
 *    inverse landed just below the integer and was truncated.
 * 2. A map must be writable back unchanged whatever its axis looks like. Edits are
 *    allowed under a usable native axis (strictly ordered either way, or ordered with
 *    a repeated factory breakpoint) and refused when the BIN's own axis is out of
 *    order, because then the definition does not match the file.
 */
class BinWriterRoundTripRulesTest {

    private val files = mutableListOf<File>()

    @AfterTest
    fun cleanup() = files.forEach { it.delete() }

    private fun read(file: File, def: TableDefinition): Map3d =
        file.inputStream().use { BinParser.parseToList(it, listOf(def)).single().second }

    private fun tempBin(bytes: ByteArray): File =
        File.createTempFile("mxt-roundtrip", ".bin").also { it.writeBytes(bytes); files += it }

    // ── 1. Unchanged values keep their raw counts ───────────────────────

    @Test
    fun `unchanged values keep every raw count under awkward scales`() {
        // Scales copied from the ME7/MED17 XDFs where the sweep saw one-count drift,
        // plus composite forms that go through the numeric inverse.
        val equations = listOf(
            "0.019531 * X+ -50.000000",
            "0.234380 * X+ -60.000000",
            "0.000031 * X",
            "0.007813 * X",
            "X*0.0234375-0.0",
            "X/16384*100",
            "(X-40)*0.75",
            "X*0.1-273.14"
        )
        val raws = (0..65535 step 7).toList()
        for (equation in equations) {
            val def = TableDefinition(
                "scale $equation", "", null, null,
                AxisDefinition("z", 0, 0x10, 0, 16, 1, raws.size, "", equation, "X", emptyList(), lsbFirst = true)
            )
            val bytes = ByteBuffer.allocate(0x10 + raws.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                position(0x10); raws.forEach { putShort(it.toShort()) }
            }.array()
            val file = tempBin(bytes)

            BinWriter.write(file, def, read(file, def))

            val after = file.readBytes()
            val changed = raws.indices.filter { i ->
                after[0x10 + 2 * i] != bytes[0x10 + 2 * i] || after[0x11 + 2 * i] != bytes[0x11 + 2 * i]
            }
            assertTrue(changed.isEmpty(), "'$equation' changed ${changed.size} raw values, first at raw ${changed.firstOrNull()?.let { raws[it] }}")
        }
    }

    @Test
    fun `unchanged axis breakpoints keep their raw counts`() {
        // FBSTABGM-style curve: 16-bit breakpoints with the doubled-sign scale.
        val def = curve(sizeBits = 16, xEquation = "0.019531 * X+ -50.000000")
        val file = tempBin(curveBytes(x = listOf(2560, 3072, 4096, 5632), sizeBits = 16))
        val before = file.readBytes()

        BinWriter.write(file, def, read(file, def))

        assertContentEquals(before, file.readBytes())
    }

    @Test
    fun `values between two steps round to the nearest count`() {
        // Positive ignition angle: 10.4° at 0.75°/count = 13.867 counts -> 14 (10.5°), not 13 (9.75°).
        // Negative ignition angle: -3.4° at 0.75°/count = -4.533 counts -> -5 (-3.75°), not -4 (-3.0°).
        val timingDef = TableDefinition(
            "KFZW", "", null, null,
            AxisDefinition("z", 1, 0x10, 0, 8, 1, 2, "deg", "0.75 * X", "X", emptyList(), lsbFirst = false)
        )
        val timingFile = tempBin(ByteArray(0x20))
        BinWriter.write(timingFile, timingDef, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(10.4, -3.4))))
        val timingBytes = timingFile.readBytes()
        assertEquals(14, timingBytes[0x10].toInt(), "10.4° must round to raw 14 (10.5°)")
        assertEquals(-5, timingBytes[0x11].toInt(), "-3.4° must round to raw -5 (-3.75°), not advance to -4")
        val timingRead = read(timingFile, timingDef)
        assertEquals(10.5, timingRead.zAxis[0][0], 1e-9)
        assertEquals(-3.75, timingRead.zAxis[0][1], 1e-9)

        // Lambda target: 0.856 at 1/128 per count = 109.568 counts -> 110; 0.855 = 109.44 -> 109.
        val lambdaDef = TableDefinition(
            "LAMFA", "", null, null,
            AxisDefinition("z", 0, 0x10, 0, 8, 1, 2, "lambda", "X / 128", "X", emptyList(), lsbFirst = false)
        )
        val lambdaFile = tempBin(ByteArray(0x20))
        BinWriter.write(lambdaFile, lambdaDef, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.856, 0.855))))
        val lambdaBytes = lambdaFile.readBytes()
        assertEquals(110, lambdaBytes[0x10].toInt() and 0xFF, "0.856 lambda must round to raw 110")
        assertEquals(109, lambdaBytes[0x11].toInt() and 0xFF, "0.855 lambda must round to raw 109")

        // Offset equation: (100 - 40) * 0.75 + 0.5 = 45.5 -> inverse 100.667 -> rounds to 101.
        val offsetDef = TableDefinition(
            "fractional", "", null, null,
            AxisDefinition("z", 0, 0x10, 0, 16, 1, 1, "", "(X-40)*0.75", "X", emptyList(), lsbFirst = true)
        )
        val offsetFile = tempBin(ByteArray(0x20))
        BinWriter.write(offsetFile, offsetDef, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf((100 - 40) * 0.75 + 0.5))))
        val raw = ByteBuffer.wrap(offsetFile.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getShort(0x10).toInt()
        assertEquals(101, raw)
    }

    @Test
    fun `out of range values near storage bounds are still refused while in-range values round to the bound`() {
        val def = TableDefinition(
            "u8", "", null, null,
            AxisDefinition("z", 0, 0x10, 0, 8, 1, 1, "", "X", "X", emptyList(), lsbFirst = false)
        )
        val file = tempBin(ByteArray(0x20))

        // 254.6 is inside [0, 255] and rounds to 255.
        BinWriter.write(file, def, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(254.6))))
        assertEquals(255, file.readBytes()[0x10].toInt() and 0xFF)

        // 255.4 and -0.4 are outside [0, 255] and must be refused, not rounded to 255 or 0.
        assertFailsWith<IllegalArgumentException> {
            BinWriter.write(file, def, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(255.4))))
        }
        assertFailsWith<IllegalArgumentException> {
            BinWriter.write(file, def, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(-0.4))))
        }
    }

    // ── 2. Native axes that don't strictly increase ─────────────────────

    @Test
    fun `descending axis from a negative scale accepts z edits and ordered axis edits`() {
        // KFLAMKRL: raw 3, 5, 6, 7 with a negative scale reads as -2.25, -3.75, -4.5, -5.25.
        val def = curve(sizeBits = 8, xEquation = "-0.75 * X")
        val file = tempBin(curveBytes(x = listOf(3, 5, 6, 7), sizeBits = 8))

        BinWriter.write(file, def, Map3d(read(file, def)).apply { zAxis[0][1] = 42.0 })
        assertEquals(42.0, read(file, def).zAxis[0][1])

        BinWriter.write(file, def, Map3d(read(file, def)).apply { xAxis[3] = -6.0 })
        assertEquals(-6.0, read(file, def).xAxis[3])

        val before = file.readBytes()
        assertFailsWith<IllegalArgumentException> {
            BinWriter.write(file, def, Map3d(read(file, def)).apply { xAxis[0] = -9.0 })
        }
        assertContentEquals(before, file.readBytes())
    }

    @Test
    fun `out of order native axis is written back unchanged but not edited`() {
        // Definition pointing at the wrong bytes (MED9 KFMIOPS with a shifted address,
        // MED17 axes linked to unrelated data, 404H "Delay time ..." with [7680, 0, 0, 0]).
        for (native in listOf(listOf(9, 3, 7, 1), listOf(7680, 0, 0, 0))) {
            val def = curve(sizeBits = 16, xEquation = "X")
            val file = tempBin(curveBytes(x = native, sizeBits = 16))
            val before = file.readBytes()

            BinWriter.write(file, def, read(file, def))
            assertContentEquals(before, file.readBytes(), "unchanged write of $native")

            val error = assertFailsWith<IllegalArgumentException> {
                BinWriter.write(file, def, Map3d(read(file, def)).apply { zAxis[0][0] = 5.0 })
            }
            assertTrue(error.message.orEmpty().contains("does not match"), error.message)
            assertContentEquals(before, file.readBytes(), "refused edit of $native")
        }
    }

    @Test
    fun `constant placeholder axis is written back unchanged but not edited`() {
        // MED17 "Custom map (signed XYZ)" slots: every axis and cell is raw zero.
        val def = curve(sizeBits = 16, xEquation = "X-32768")
        val file = tempBin(curveBytes(x = listOf(0, 0, 0, 0), sizeBits = 16))
        val before = file.readBytes()

        BinWriter.write(file, def, read(file, def))
        assertContentEquals(before, file.readBytes())

        assertFailsWith<IllegalArgumentException> {
            BinWriter.write(file, def, Map3d(read(file, def)).apply { zAxis[0][0] = 7.0 })
        }
        assertContentEquals(before, file.readBytes())
    }

    // x: 4 breakpoints at 0x10; z: 1×4 at 0x20, 16-bit, identity scale.
    private fun curve(sizeBits: Int, xEquation: String) = TableDefinition(
        "CURVE", "",
        AxisDefinition("x", 0, 0x10, 4, sizeBits, 1, 4, "", xEquation, "X", emptyList(), lsbFirst = false),
        null,
        AxisDefinition("z", 0, 0x20, 0, 16, 1, 4, "", "X", "X", emptyList(), lsbFirst = false)
    )

    private fun curveBytes(x: List<Int>, sizeBits: Int): ByteArray =
        ByteBuffer.allocate(0x40).order(ByteOrder.BIG_ENDIAN).apply {
            position(0x10)
            x.forEach { if (sizeBits == 8) put(it.toByte()) else putShort(it.toShort()) }
            position(0x20)
            listOf(10, 20, 30, 40).forEach { putShort(it.toShort()) }
        }.array()
}
