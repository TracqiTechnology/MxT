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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Where "the same data" ends for a raw view that starts at an axis's count word (fix "Allow writing an
 * axis whose raw hex view covers the same bytes"): a definition covering exactly the count word plus the
 * breakpoints, with the axis's element size and byte order, is not a partial overlap. Anything else
 * still is (bug #15).
 *
 * Constructed definitions: no real XDF has a near-miss of such a view. The real view and its write
 * through the KFZW screen are in replay.Me7SessionW5ReplayTest; a real partial overlap (551M KFLDIMX
 * against KFWPLGTA) is in ui.screens.replay.ReplayMe7PartialOverlapTest. The bytes are the 551M's
 * 16-bit KFZW load axis and its count word.
 */
class BinWriterCountWordViewTest {

    private companion object {
        const val COUNT_AT = 0x40
        const val AXIS_AT = 0x42

        /** 12 x u16, LSB first: the tuner's stock 16-bit KFZW load breakpoints. */
        val STOCK = intArrayOf(416, 768, 1152, 1664, 2144, 2656, 3167, 4159, 5151, 6175, 7168, 8159)

        /** The same axis stretched, as the KFZW screen writes it. */
        val NEW = intArrayOf(416, 835, 1293, 1904, 2476, 3087, 3697, 4880, 6063, 7284, 8469, 9650)

        const val VIEW = "Axis: Load (KFZW, 16bit) (HEX)"
    }

    private val tmpFiles = mutableListOf<File>()

    private fun axis(
        id: String, address: Int, count: Int, sizeBits: Int = 16, rows: Int = 1, cols: Int = count,
        lsbFirst: Boolean = true
    ) = AxisDefinition(
        id = id, type = 0, address = address, indexCount = count, sizeBits = sizeBits,
        rowCount = rows, columnCount = cols, unit = "", equation = "X", varId = "X",
        axisValues = emptyList(), lsbFirst = lsbFirst
    )

    private val kfzw = TableDefinition("KFZW", "", axis("x", AXIS_AT, 12), null, axis("z", 0xE0, 0, 8, cols = 1))

    private fun view(words: Int, sizeBits: Int = 16, lsbFirst: Boolean = true) =
        TableDefinition(VIEW, "", null, null, axis("z", COUNT_AT, 0, sizeBits, cols = words, lsbFirst = lsbFirst))

    private fun image(countWord: Int, breakpoints: IntArray) = ByteArray(512).also { bytes ->
        (intArrayOf(countWord) + breakpoints).forEachIndexed { i, word ->
            bytes[COUNT_AT + 2 * i] = (word and 0xFF).toByte()
            bytes[COUNT_AT + 2 * i + 1] = (word shr 8).toByte()
        }
    }

    private fun bin(countWord: Int = 12) = File.createTempFile("mxt-count-word-view", ".bin").also { file ->
        tmpFiles += file
        file.writeBytes(image(countWord, STOCK))
    }

    private fun parsed(file: File, defs: List<TableDefinition>) =
        BinParser.parseToList(ByteArrayInputStream(file.readBytes()), defs)

    /** Parses [defs] as the known table definitions, then writes KFZW with the stretched load axis. */
    private fun writeNewAxis(file: File, vararg others: TableDefinition) {
        val defs = listOf(kfzw) + others
        val maps = parsed(file, defs)
        val current = maps[0].second
        BinWriter.write(
            file = file,
            tableDefinition = kfzw,
            map = Map3d(NEW.map { it.toDouble() }.toTypedArray(), current.yAxis, current.zAxis),
            knownDefinitions = defs,
        )
    }

    private fun assertRefused(other: TableDefinition, countWord: Int = 12) {
        val file = bin(countWord)
        val before = file.readBytes()
        val e = assertFailsWith<IllegalArgumentException> { writeNewAxis(file, other) }
        val message = e.message!!
        assertTrue("'${other.tableName}'" in message && "partial overlaps" in message, "got: $message")
        assertContentEquals(before, file.readBytes(), "a refused write leaves the BIN byte-identical")
    }

    @AfterTest
    fun tearDown() {
        tmpFiles.forEach { it.delete() }
    }

    @Test
    fun `an axis write is allowed when a view covers exactly its count word and breakpoints`() {
        val file = bin()
        val hex = view(words = 13)

        writeNewAxis(file, hex)

        assertContentEquals(image(12, NEW), file.readBytes(), "only the breakpoints move, the count word stays")
        val after = parsed(file, listOf(kfzw, hex))
        assertEquals(NEW.map { it.toDouble() }, after[0].second.xAxis.toList(), "the re-parsed axis")
        assertEquals(
            (listOf(12) + NEW.toList()).map { it.toDouble() },
            after[1].second.zAxis.flatMap { it.toList() },
            "the re-parsed view: count word, then the new breakpoints"
        )
    }

    /** Writes the raw view itself: its count word unchanged, the breakpoints after it stretched. */
    private fun writeThroughView(file: File, hex: TableDefinition, vararg others: TableDefinition) {
        val defs = listOf(kfzw, hex) + others
        val current = parsed(file, defs)[1].second
        val cells = Array(current.zAxis.size) { current.zAxis[it].copyOf() }
        NEW.forEachIndexed { i, word -> cells[0][i + 1] = word.toDouble() }
        BinWriter.write(file, hex, Map3d(current.xAxis, current.yAxis, cells), knownDefinitions = defs)
    }

    @Test
    fun `a write of the view covering the count word and breakpoints is allowed`() {
        val file = bin()

        writeThroughView(file, view(words = 13))

        assertContentEquals(image(12, NEW), file.readBytes(), "only the breakpoints move, the count word stays")
    }

    @Test
    fun `a write of a view one element past the axis is still refused`() {
        val file = bin()
        val before = file.readBytes()

        val e = assertFailsWith<IllegalArgumentException> { writeThroughView(file, view(words = 14)) }

        assertTrue("'KFZW'" in e.message!! && "partial overlaps" in e.message!!, "got: ${e.message}")
        assertContentEquals(before, file.readBytes(), "a refused write leaves the BIN byte-identical")
    }

    /** A view of the breakpoints alone, [rows] x [cols] from the axis address. */
    private fun breakpointView(rows: Int, cols: Int) =
        TableDefinition("Load breakpoints", "", null, null, axis("z", AXIS_AT, 0, rows = rows, cols = cols))

    /** Stretches the first 12 cells of [written] (the breakpoints) with the count-word view declared too. */
    private fun writeThroughBreakpointView(file: File, written: TableDefinition) {
        val defs = listOf(kfzw, written, view(words = 13))
        val current = parsed(file, defs)[1].second
        val cells = Array(current.zAxis.size) { current.zAxis[it].copyOf() }
        NEW.forEachIndexed { i, word -> if (cells.size == 12 && cells[0].size == 1) cells[i][0] = word.toDouble() else cells[0][i] = word.toDouble() }
        BinWriter.write(file, written, Map3d(current.xAxis, current.yAxis, cells), knownDefinitions = defs)
    }

    private fun assertBreakpointViewWritten(rows: Int, cols: Int) {
        val file = bin()

        writeThroughBreakpointView(file, breakpointView(rows, cols))

        assertContentEquals(image(12, NEW), file.readBytes(), "only the breakpoints move, the count word stays")
    }

    @Test
    fun `a 1 x N view of the breakpoints is written beside the count-word view`() = assertBreakpointViewWritten(1, 12)

    @Test
    fun `an N x 1 view of the breakpoints is written beside the count-word view`() = assertBreakpointViewWritten(12, 1)

    @Test
    fun `an N x N view of the breakpoints is written beside the count-word view`() = assertBreakpointViewWritten(12, 12)

    @Test
    fun `a breakpoint view write is still refused when the count word does not match`() {
        val file = bin(countWord = 11)
        val before = file.readBytes()

        val e = assertFailsWith<IllegalArgumentException> { writeThroughBreakpointView(file, breakpointView(1, 12)) }

        assertTrue("'$VIEW'" in e.message!! && "partial overlaps" in e.message!!, "got: ${e.message}")
        assertContentEquals(before, file.readBytes(), "a refused write leaves the BIN byte-identical")
    }

    @Test
    fun `a view one element past the axis is still refused`() = assertRefused(view(words = 14))

    @Test
    fun `a view ending one element short of the axis is still refused`() = assertRefused(view(words = 12))

    @Test
    fun `a view of the same bytes with another element size is still refused`() =
        assertRefused(view(words = 26, sizeBits = 8))

    @Test
    fun `a view of the same bytes in the other byte order is still refused`() =
        assertRefused(view(words = 13, lsbFirst = false))

    @Test
    fun `a view whose first word is not the breakpoint count is still refused`() =
        assertRefused(view(words = 13), countWord = 11)

    @Test
    fun `another table's 13-point axis starting at the count word is still refused`() = assertRefused(
        TableDefinition("Longer axis", "", axis("x", COUNT_AT, 13), null, axis("z", 0xF0, 0, 8, cols = 1))
    )
}
