package data.writer

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Bug #15 partial-overlap rule vs TunerPro axis-definition views.
 *
 * Layout mirrors 404E_normal.xdf around raw 0x9CEBB4: the 'Q2 Launch Control
 * x lde(hPa)' view declares its z as 6 x 6 8-bit (36 bytes) although the lde
 * axis it shows is 6 points x 8-bit (6 bytes); KFLDIMX's 8 x 16-bit x-axis
 * starts 8 bytes after the view. Only the view's declared N x N size reaches
 * over KFLDIMX, so a KFLDIMX axis write must be allowed — while a REAL
 * overlap with another table's axis storage is still refused.
 *
 * Constructed definitions (not a reproduction test; the 404E workflow is
 * covered by Med17LogWorkflowTest's LDRPID KFLDIMX writes).
 */
class BinWriterPartialOverlapViewTest {

    private val tmpFiles = mutableListOf<File>()

    private fun axis(id: String, address: Int, count: Int, sizeBits: Int, rows: Int = 1, cols: Int = count) =
        AxisDefinition(
            id = id, type = 0, address = address, indexCount = count, sizeBits = sizeBits,
            rowCount = rows, columnCount = cols, unit = "", equation = "X", varId = "X",
            axisValues = emptyList(), lsbFirst = true
        )

    // View of the 6-point 8-bit lde axis at 0x40, declared 6 x 6 like TunerPro does.
    private val ldeView = TableDefinition("Q2 Launch Control x lde(hPa)", "", null, null, axis("z", 0x40, 0, 8, rows = 6, cols = 6))
    private val q2 = TableDefinition("Q2 Launch Control", "", axis("x", 0x40, 6, 8), axis("y", 0xC0, 2, 8), axis("z", 0xD0, 0, 8, rows = 2, cols = 6))
    // KFLDIMX: x = 8 x 16-bit at 0x48..0x57 (inside the view's declared 0x40..0x63).
    private val kfldimx = TableDefinition("KFLDIMX", "", axis("x", 0x48, 8, 16), axis("y", 0x80, 2, 16), axis("z", 0x90, 0, 16, rows = 2, cols = 8))

    private fun bin(): File = File.createTempFile("mxt-overlap-view", ".bin").also { file ->
        tmpFiles += file
        val bytes = ByteArray(256)
        for (i in 0 until 6) bytes[0x40 + i] = (10 * (i + 1)).toByte()          // lde axis 10..60
        for (i in 0 until 8) { bytes[0x48 + 2 * i] = (i + 1).toByte() }        // KFLDIMX x 1..8 (LE)
        bytes[0x80] = 1; bytes[0x82] = 2                                          // KFLDIMX y
        bytes[0xC0] = 1; bytes[0xC1] = 2                                          // Q2 y
        for (i in 0 until 6) { bytes[0xE0 + i] = (i + 1).toByte(); bytes[0xE8 + i] = (i + 1).toByte() } // 6 x 6 map axes
        file.writeBytes(bytes)
    }

    private fun parsed(file: File, defs: List<TableDefinition>) =
        BinParser.parseToList(ByteArrayInputStream(file.readBytes()), defs)

    private fun withLastX(map: Map3d, last: Double) =
        Map3d(map.xAxis.copyOf().also { it[it.lastIndex] = last }, map.yAxis.copyOf(), map.zAxis)

    @AfterTest
    fun tearDown() {
        tmpFiles.forEach { it.delete() }
    }

    @Test
    fun `axis write next to an NxN-declared axis view is allowed`() {
        val file = bin()
        val defs = listOf(ldeView, q2, kfldimx)
        val maps = parsed(file, defs)

        BinWriter.write(file, kfldimx, withLastX(maps[2].second, 100.0), knownDefinitions = defs)

        val after = parsed(file, defs)
        assertTrue(after[2].second.xAxis.last() == 100.0, "KFLDIMX x must be written")
        assertContentEquals(maps[1].second.xAxis, after[1].second.xAxis, "the real lde axis is untouched")
    }

    @Test
    fun `axis write overlapping another table's real axis storage is still refused`() {
        val file = bin()
        // A real 4 x 16-bit axis at 0x50..0x57 (not a view) overlaps KFLDIMX x's last 4 points.
        val other = TableDefinition("Other", "", axis("x", 0x50, 4, 16), null, axis("z", 0xE0, 0, 8, rows = 1, cols = 4))
        val defs = listOf(ldeView, q2, kfldimx, other)
        val maps = parsed(file, defs)
        val before = file.readBytes()

        val e = assertFailsWith<IllegalArgumentException> {
            BinWriter.write(file, kfldimx, withLastX(maps[2].second, 100.0), knownDefinitions = defs)
        }
        assertTrue(e.message!!.contains("'Other'") && e.message!!.contains("partial overlaps"), "got: ${e.message}")
        assertContentEquals(before, file.readBytes(), "a refused write leaves the BIN byte-identical")
    }

    /**
     * Bug #15 follow-up (Admiral rule: only EXACT aliases — same address and
     * same effective size — are allowed). A view anchored at the written axis
     * address is sized by the largest axis read there (16 bytes: L's 8 x 16-bit
     * x), so for W's 4 x 16-bit x (8 bytes) at that address it is a different
     * size: a partial overlap. A batch is needed to isolate the view: alone,
     * L's real axis storage would already refuse W's write.
     */
    @Test
    fun `axis view at the written address with a larger effective size is refused`() {
        val file = File.createTempFile("mxt-overlap-view-size", ".bin").also { tmpFiles += it }
        val bytes = ByteArray(256)
        for (i in 0 until 8) bytes[0x40 + 2 * i] = (i + 1).toByte() // native axis 1..8 (LE)
        file.writeBytes(bytes)

        val w = TableDefinition("W", "", axis("x", 0x40, 4, 16), null, axis("z", 0x80, 0, 16, rows = 1, cols = 4))
        val l = TableDefinition("L", "", axis("x", 0x40, 8, 16), null, axis("z", 0xA0, 0, 16, rows = 1, cols = 8))
        val view = TableDefinition("PID rpm view", "", null, null, axis("z", 0x40, 0, 8, rows = 8, cols = 8))
        val defs = listOf(w, l, view)
        val maps = parsed(file, defs)

        val shortAxis = Map3d(arrayOf(100.0, 200.0, 300.0, 400.0), emptyArray(), maps[0].second.zAxis)
        val longAxis = Map3d(
            arrayOf(100.0, 200.0, 300.0, 400.0, 500.0, 600.0, 700.0, 800.0), emptyArray(), maps[1].second.zAxis
        )
        val before = file.readBytes()

        val e = assertFailsWith<IllegalArgumentException> {
            BinWriter.writeBatch(file, listOf(w to shortAxis, l to longAxis), knownDefinitions = defs)
        }
        assertTrue(e !is SharedAxisWriteRefusedException, "a partial overlap has no confirm path")
        assertTrue(
            e.message!!.contains("'PID rpm view'") && e.message!!.contains("partial overlaps"),
            "refusal must name the view; got: ${e.message}"
        )
        assertContentEquals(before, file.readBytes(), "a refused write leaves the BIN byte-identical")
    }

    @Test
    fun `z-data write overlapping another table's axis storage is refused`() {
        val file = bin()
        val defs = listOf(ldeView, q2, kfldimx)
        val maps = parsed(file, defs)
        val before = file.readBytes()

        // Mutate a byte of the 6x6 Launch Control view that falls inside KFLDIMX's x-axis (0x48..0x57, offset +8 = row 1 col 2).
        val editedView = Map3d(maps[0].second).also { it.zAxis[1][2] = 99.0 }
        val e = assertFailsWith<IllegalArgumentException> {
            BinWriter.write(file, ldeView, editedView, knownDefinitions = defs)
        }
        assertTrue(e.message!!.contains("'KFLDIMX'") && e.message!!.contains("partial overlaps"), "got: ${e.message}")
        assertContentEquals(before, file.readBytes(), "a refused z-data write leaves the BIN byte-identical")
    }

    @Test
    fun `z-data write partially overlapping another table's z-data at a different size is refused`() {
        val file = bin()
        // Mirrors the Motronic MLOFS-over-MLHFM hazard: a 2-byte scalar at 0x90 overlaps KFLDIMX's 32-byte z-data at 0x90.
        val scalarAlias = TableDefinition("MLOFS", "", null, null, axis("z", 0x90, 0, 16, rows = 1, cols = 1))
        val defs = listOf(kfldimx, scalarAlias)
        val before = file.readBytes()

        val e = assertFailsWith<IllegalArgumentException> {
            BinWriter.write(file, scalarAlias, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(42.0))), knownDefinitions = defs)
        }
        assertTrue(e.message!!.contains("'KFLDIMX'") && e.message!!.contains("partial overlaps"), "got: ${e.message}")
        assertContentEquals(before, file.readBytes(), "a refused z-data write leaves the BIN byte-identical")
    }

    /** Some MED9 definitions list a second map over half of KFMIRL, so a tuner writes the one that is right for the file. */
    @Test
    fun `either of two maps listed over the same bytes is written alone, and both only where they agree`() {
        val half = TableDefinition("Upper half", "", null, null, axis("z", 0xA0, 0, 16, rows = 1, cols = 8))
        val defs = listOf(kfldimx, half)
        for (written in defs.indices) {
            val file = bin()
            val before = file.readBytes()
            val edited = Map3d(parsed(file, defs)[written].second).also { it.zAxis.last()[1] = 77.0 }

            BinWriter.write(file, defs[written], edited, knownDefinitions = defs)

            // KFLDIMX's second row starts where the other map does, so both edits are the word at 0xA2.
            assertContentEquals(before.copyOf().also { it[0xA2] = 77 }, file.readBytes(), defs[written].tableName)
        }

        val file = bin()
        val before = file.readBytes()
        val maps = parsed(file, defs)
        fun batch(vararg values: Double) =
            defs.indices.map { i -> defs[i] to Map3d(maps[i].second).also { it.zAxis.last()[1] = values[i] } }
        val e = assertFailsWith<IllegalArgumentException> { BinWriter.writeBatch(file, batch(70.0, 71.0), knownDefinitions = defs) }
        assertTrue("conflicting bytes" in e.message!!, "got: ${e.message}")
        assertContentEquals(before, file.readBytes(), "a refused write leaves the BIN byte-identical")

        BinWriter.writeBatch(file, batch(70.0, 70.0), knownDefinitions = defs)
        assertContentEquals(before.copyOf().also { it[0xA2] = 70 }, file.readBytes(), "both maps ask for the same byte")
    }

    @Test
    fun `z-data write to an exact alias with same address and size stays allowed`() {
        val file = bin()
        val twin = TableDefinition("KFLDIMX copy", "", kfldimx.xAxis, kfldimx.yAxis, kfldimx.zAxis)
        val defs = listOf(kfldimx, twin)
        val maps = parsed(file, defs)

        val edited = Map3d(maps[0].second).also { it.zAxis[0][0] = 77.0 }
        BinWriter.write(file, kfldimx, edited, knownDefinitions = defs)

        val after = parsed(file, defs)
        assertTrue(after[0].second.zAxis[0][0] == 77.0)
        assertTrue(after[1].second.zAxis[0][0] == 77.0)
    }

    /** The fixture image with the lde axis' third breakpoint (0x42) edited from 30 to 35. */
    private fun assertFirstRowEditWritten(file: File, defs: List<TableDefinition>) {
        val before = file.readBytes()
        val edited = Map3d(parsed(file, defs)[0].second).also { it.zAxis[0][2] = 35.0 }

        BinWriter.write(file, ldeView, edited, knownDefinitions = defs)

        assertContentEquals(before.copyOf().also { it[0x42] = 35 }, file.readBytes())
    }

    @Test
    fun `a first-row edit of an NxN view of an axis other tables read is written`() {
        assertFirstRowEditWritten(bin(), listOf(ldeView, q2, kfldimx))
    }

    @Test
    fun `a first-row edit of one of several identical NxN axis views is written`() {
        val twins = listOf("y lde", "z lde").map { TableDefinition("Q2 Launch Control $it(hPa)", "", null, null, ldeView.zAxis) }
        val oneByN = TableDefinition("lde raw", "", null, null, axis("z", 0x40, 0, 8, cols = 6))

        assertFirstRowEditWritten(bin(), listOf(ldeView, q2, kfldimx, oneByN) + twins)
    }

    /** A 404H definition lists a 12 x 8 map that ends on the fourth breakpoint of an axis; an N x N view runs on past it. */
    @Test
    fun `an axis view is written where another map is listed over its cells, before or after the axis ends`() {
        val before = TableDefinition("Delay time", "", null, null, axis("z", 0x38, 0, 16, rows = 1, cols = 5))
        val after = TableDefinition("Delay time", "", null, null, axis("z", 0x50, 0, 16, rows = 1, cols = 8))
        for ((neighbour, row, column, address) in listOf(Edit(before, 0, 1, 0x41), Edit(after, 2, 4, 0x50))) {
            val file = bin()
            val defs = listOf(ldeView, q2, neighbour)
            val original = file.readBytes()
            val edited = Map3d(parsed(file, defs)[0].second).also { it.zAxis[row][column] = 35.0 }

            BinWriter.write(file, ldeView, edited, knownDefinitions = defs)

            assertContentEquals(original.copyOf().also { it[address] = 35 }, file.readBytes())
        }
    }

    private data class Edit(val neighbour: TableDefinition, val row: Int, val column: Int, val address: Int)

    private fun assertFirstCellRefused(written: TableDefinition, other: TableDefinition) {
        val file = bin()
        val defs = listOf(written, q2, other)
        val before = file.readBytes()
        val edited = Map3d(parsed(file, defs)[0].second).also { it.zAxis[0][2] = 35.0 }

        val e = assertFailsWith<IllegalArgumentException> {
            BinWriter.write(file, written, edited, knownDefinitions = defs)
        }
        assertTrue(e.message!!.contains("partial overlaps"), "got: ${e.message}")
        assertContentEquals(before, file.readBytes(), "a refused write leaves the BIN byte-identical")
    }

    @Test
    fun `a table at an axis address that is not a square view of it is still refused`() =
        assertFirstCellRefused(TableDefinition("2 x 6", "", null, null, axis("z", 0x40, 0, 8, rows = 2, cols = 6)), kfldimx)

    @Test
    fun `a square table with its own stored axes at another axis address is still refused`() = assertFirstCellRefused(
        TableDefinition("Map", "", axis("x", 0xE0, 6, 8), axis("y", 0xE8, 6, 8), ldeView.zAxis), kfldimx
    )

    @Test
    fun `a view of another size at the written view's address is still refused`() = assertFirstCellRefused(
        ldeView, TableDefinition("7 x 7", "", null, null, axis("z", 0x40, 0, 8, rows = 7, cols = 7))
    )
}
