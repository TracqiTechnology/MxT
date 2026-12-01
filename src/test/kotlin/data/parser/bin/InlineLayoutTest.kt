package data.parser.bin

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The ECU's own count headers decide a map's layout when a definition disagrees
 * with them. These cases build small BINs with Bosch-style headers.
 */
class InlineLayoutTest {

    private fun axis(id: String, address: Int, n: Int, bits: Int, lsb: Boolean, rows: Int = 1, cols: Int = n) =
        AxisDefinition(id, 0, address, n, bits, rows, cols, "", "X", "X", emptyList(), lsbFirst = lsb)

    // MED9 map: [nx][ny][x…][y…][z…], big-endian words. Header at 0x100.
    private fun med9MapBytes(): ByteArray = ByteBuffer.allocate(0x200).order(ByteOrder.BIG_ENDIAN).apply {
        position(0x100)
        putShort(4.toShort()); putShort(3.toShort())
        listOf(100, 200, 300, 400).forEach { putShort(it.toShort()) }
        listOf(10, 20, 30).forEach { putShort(it.toShort()) }
        repeat(12) { putShort((1000 + it).toShort()) }
    }.array()

    private fun med9Map(xAddress: Int) = TableDefinition(
        "MAP", "",
        axis("x", xAddress, 4, 16, lsb = false),
        axis("y", xAddress + 8, 3, 16, lsb = false),
        axis("z", xAddress + 14, 12, 16, lsb = false, rows = 3, cols = 4)
    )

    @Test
    fun `a correct definition is left alone`() {
        val def = med9Map(0x104)
        val result = InlineLayout.resolve(med9MapBytes(), listOf(def))
        assertSame(def, result.definitions.single())
        assertTrue(result.adjustments.isEmpty())
    }

    @Test
    fun `a table defined 4 bytes early moves onto the ECU's header`() {
        // What 1K090711S.xdf does for KFMIOPS: every address points at the [nx][ny] header.
        val result = InlineLayout.resolve(med9MapBytes(), listOf(med9Map(0x100)))
        val fixed = result.definitions.single()
        assertEquals(0x104, fixed.xAxis!!.address)
        assertEquals(0x10c, fixed.yAxis!!.address)
        assertEquals(0x112, fixed.zAxis.address)
        assertEquals(InlineLayout.Kind.SHIFTED, result.adjustments.single().kind)
    }

    @Test
    fun `a curve defined 4 bytes early moves onto its count word`() {
        // WDKUGDN in 1K090711S.xdf: [n][x…][z…] with the XDF pointing 4 bytes early.
        val bytes = ByteBuffer.allocate(0x100).order(ByteOrder.BIG_ENDIAN).apply {
            position(0x40); putShort(0x7777.toShort()); putShort(5.toShort())
            listOf(4000, 5000, 6000, 7000, 8000).forEach { putShort(it.toShort()) }
            repeat(5) { put((50 + it).toByte()) }
        }.array()
        val def = TableDefinition(
            "CURVE", "", axis("x", 0x40, 5, 16, lsb = false), null,
            axis("z", 0x40 + 10, 5, 8, lsb = false, rows = 1, cols = 5)
        )
        val fixed = InlineLayout.resolve(bytes, listOf(def)).definitions.single()
        assertEquals(0x44, fixed.xAxis!!.address)
        assertEquals(0x4e, fixed.zAxis.address)
    }

    @Test
    fun `a table is not moved when the axes and values are defined apart`() {
        // ME7 group axes live away from their values; nothing places the values.
        val bytes = med9MapBytes()
        val def = TableDefinition(
            "MAP", "",
            axis("x", 0x100, 4, 16, lsb = false),
            axis("y", 0x108, 3, 16, lsb = false),
            axis("z", 0x180, 12, 16, lsb = false, rows = 3, cols = 4)
        )
        assertSame(def, InlineLayout.resolve(bytes, listOf(def)).definitions.single())
    }

    @Test
    fun `a table is not moved when two positions would fit`() {
        // Words 2, 2, 10, 20, 30: the definition reads [2, 2]; moving 2 or 4 bytes
        // both find a count of 2 followed by an ordered axis, so the BIN does not settle it.
        val bytes = ByteBuffer.allocate(0x100).order(ByteOrder.BIG_ENDIAN).apply {
            position(0x40); listOf(2, 2, 10, 20, 30, 40, 50).forEach { putShort(it.toShort()) }
        }.array()
        val def = TableDefinition(
            "CURVE", "", axis("x", 0x40, 2, 16, lsb = false), null,
            axis("z", 0x44, 2, 16, lsb = false, rows = 1, cols = 2)
        )
        val result = InlineLayout.resolve(bytes, listOf(def))
        assertSame(def, result.definitions.single())
        assertTrue(result.adjustments.isEmpty())
    }

    // ME7 551M: KFZW values at 0x300 (12×2 here), 8-bit load axis with its count byte,
    // and a 16-bit load axis slot that only exists in BINs with the code patch.
    private fun me7Bytes(patched: Boolean): ByteArray = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN).apply {
        position(0x0fe); put(4.toByte()); listOf(13, 24, 36, 52).forEach { put(it.toByte()) }
        position(0x0c1); put(2.toByte()); put(11.toByte()); put(18.toByte())
        position(0x030)
        if (patched) { putShort(4.toShort()); listOf(416, 768, 1152, 1664).forEach { putShort(it.toShort()) } }
        else repeat(10) { put(0xFF.toByte()) }
        position(0x300); repeat(8) { put((it * 3).toByte()) }
    }.array()

    private fun kfzw(xAxis: AxisDefinition, description: String) = TableDefinition(
        "KFZW", description, xAxis, axis("y", 0x0c2, 2, 8, lsb = true),
        axis("z", 0x300, 8, 8, lsb = true, rows = 2, cols = 4)
    )

    private val kfzw8 = kfzw(axis("x", 0x0ff, 4, 8, lsb = true).copy(equation = "0.75 * X"), "Ignition angle map")
    private val kfzw16 = kfzw(axis("x", 0x032, 4, 16, lsb = true).copy(equation = "0.023438 * X"), "Ignition angle map, 16 bit load")

    @Test
    fun `a 16-bit load axis the BIN does not have is replaced by the BIN's 8-bit axis`() {
        val result = InlineLayout.resolve(me7Bytes(patched = false), listOf(kfzw8, kfzw16))
        val (kept, fixed) = result.definitions
        assertSame(kfzw8, kept)
        assertEquals(kfzw8.xAxis, fixed.xAxis)
        assertEquals("Ignition angle map, 16 bit load", fixed.tableDescription)
        assertEquals(InlineLayout.Kind.AXIS_FROM_ALTERNATE, result.adjustments.single().kind)
    }

    @Test
    fun `a patched BIN keeps both definitions as they are`() {
        // Both axes exist; only the code says which one it reads, so the user's choice stands.
        val result = InlineLayout.resolve(me7Bytes(patched = true), listOf(kfzw8, kfzw16))
        assertSame(kfzw8, result.definitions[0])
        assertSame(kfzw16, result.definitions[1])
        assertTrue(result.adjustments.isEmpty())
    }

    @Test
    fun `with no other definition of the map nothing is replaced`() {
        val result = InlineLayout.resolve(me7Bytes(patched = false), listOf(kfzw16))
        assertSame(kfzw16, result.definitions.single())
    }

    // ── An axis table in the same ECU axis block ─────────────────────────

    // One run of 8-bit axes at 0x40: rpm [2][11,18], then a 4-point load axis
    // [4][13,24,36,52] (values at 0x44). A second 4-point load axis sits alone at
    // 0x81. The 16-bit load slot at 0x10 is blank, as in an unpatched BIN.
    private fun blockBytes(secondInBlock: Boolean = false): ByteArray = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN).apply {
        position(0x010); repeat(10) { put(0xFF.toByte()) }
        position(0x040); put(2.toByte()); put(11.toByte()); put(18.toByte())
        put(4.toByte()); listOf(13, 24, 36, 52).forEach { put(it.toByte()) }
        if (secondInBlock) { put(4.toByte()); listOf(20, 40, 60, 80).forEach { put(it.toByte()) } }
        position(0x080); put(4.toByte()); listOf(5, 10, 15, 20).forEach { put(it.toByte()) }
        position(0x300); repeat(8) { put((it * 3).toByte()) }
    }.array()

    private val kfzw16Alone = TableDefinition(
        "KFZW (16-bit load)", "Ignition angle map",
        axis("x", 0x010, 4, 16, lsb = true).copy(equation = "0.023438 * X", unit = "%"),
        axis("y", 0x041, 2, 8, lsb = true),
        axis("z", 0x300, 8, 8, lsb = true, rows = 2, cols = 4)
    )

    private fun axisTable(name: String, address: Int, unit: String = "%") = TableDefinition(
        name, "", axis("x", 0, 4, 16, lsb = true), null,
        axis("z", address, 4, 8, lsb = true, rows = 1, cols = 4).copy(equation = "0.75 * X", unit = unit)
    )

    @Test
    fun `a missing axis is taken from the axis table the ECU keeps in the same run of axes`() {
        val timing = axisTable("Axis: Load (timing)", 0x044)
        val egt = axisTable("Axis: Load (EGT enrich)", 0x081)
        val result = InlineLayout.resolve(blockBytes(), listOf(egt, kfzw16Alone, timing))
        val fixed = result.definitions[1]
        assertEquals(0x044, fixed.xAxis!!.address)
        assertEquals(8, fixed.xAxis!!.sizeBits)
        assertEquals(4, fixed.xAxis!!.indexCount)
        assertEquals("0.75 * X", fixed.xAxis!!.equation)
        assertEquals("x", fixed.xAxis!!.id)
        assertSame(kfzw16Alone.yAxis, fixed.yAxis)
        assertSame(kfzw16Alone.zAxis, fixed.zAxis)
        val adjustment = result.adjustments.single()
        assertEquals(InlineLayout.Kind.AXIS_FROM_BLOCK, adjustment.kind)
        assertTrue("Axis: Load (timing)" in adjustment.detail)
    }

    @Test
    fun `an axis table outside the map's run of axes is not taken`() {
        val egt = axisTable("Axis: Load (EGT enrich)", 0x081)
        val result = InlineLayout.resolve(blockBytes(), listOf(kfzw16Alone, egt))
        assertSame(kfzw16Alone, result.definitions[0])
        assertTrue(result.adjustments.isEmpty())
    }

    @Test
    fun `two fitting axis tables in the run leave the map as defined`() {
        val first = axisTable("Axis: Load A", 0x044)
        val second = axisTable("Axis: Load B", 0x049)
        val result = InlineLayout.resolve(blockBytes(secondInBlock = true), listOf(kfzw16Alone, first, second))
        assertSame(kfzw16Alone, result.definitions[0])
    }

    @Test
    fun `an axis table with another unit is not taken`() {
        val rpm = axisTable("Axis: Something", 0x044, unit = "U/min")
        val result = InlineLayout.resolve(blockBytes(), listOf(kfzw16Alone, rpm))
        assertSame(kfzw16Alone, result.definitions[0])
    }

    @Test
    fun `the run of axes is walked count by count`() {
        val bytes = blockBytes()
        val rpm = axis("y", 0x041, 2, 8, lsb = true)
        assertTrue(InlineLayout.sameAxisBlock(bytes, rpm, axis("x", 0x044, 4, 8, lsb = true)))
        assertTrue(!InlineLayout.sameAxisBlock(bytes, rpm, axis("x", 0x081, 4, 8, lsb = true)))
        // Landing between two axes is not a match.
        assertTrue(!InlineLayout.sameAxisBlock(bytes, rpm, axis("x", 0x045, 4, 8, lsb = true)))
    }
}
