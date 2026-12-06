package data.writer

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Fix "Count a definition that stores the written bytes identically as written": when a write changes
 * an axis, a definition under another title that stores the same z bytes (same address, rows x columns,
 * element width and byte order) and reads the written axis storage on the same dimension is the same
 * data, so the batch need not list it. A same-z definition that stores the bytes differently is a
 * conflict, named as one. A definition on other z storage still has to be in the batch.
 *
 * Constructed definitions on a 256-byte image with hand-picked bytes: the real KFZW / "KFZW 16" pair
 * (z 0x11C72, rpm axis 0x100C2) is written through the screen in replay.KpOnlyCalibrationScreensReplayTest.
 *
 * Layout: ALPHA reads load 0x40 (3 points) and rpm 0x50 (4 points); the sharer reads load 0x60 (3 points)
 * and the same rpm. Both have z at 0x80, 4 rows x 3 columns.
 */
class BinWriterSameDataTest {

    private companion object {
        const val RPM_AT = 0x50
        const val Z_AT = 0x80
        val RPM = intArrayOf(100, 110, 120, 130)
        val NEW_RPM = intArrayOf(100, 115, 125, 130)
        val Z8 = IntArray(12) { it + 1 }
    }

    private lateinit var savedMapList: List<Pair<TableDefinition, Map3d>>
    private val tmpFiles = mutableListOf<File>()

    @BeforeTest
    fun saveState() {
        savedMapList = BinParser.mapList.value
    }

    @AfterTest
    fun restoreState() {
        BinParser.setMapListForTesting(savedMapList)
        tmpFiles.forEach { it.delete() }
    }

    private fun axis(
        id: String, address: Int, count: Int, sizeBits: Int = 8, rows: Int = 1, cols: Int = count,
        lsbFirst: Boolean = true
    ) = AxisDefinition(
        id = id, type = 0, address = address, indexCount = count, sizeBits = sizeBits,
        rowCount = rows, columnCount = cols, unit = "", equation = "X", varId = "X",
        axisValues = emptyList(), lsbFirst = lsbFirst
    )

    private fun z(rows: Int = 4, cols: Int = 3, sizeBits: Int = 8, lsbFirst: Boolean = true) =
        axis("z", Z_AT, 0, sizeBits, rows, cols, lsbFirst)

    private fun table(
        name: String, loadAt: Int, zAxis: AxisDefinition, rpmAt: Int = RPM_AT, rpmOnX: Boolean = false
    ): TableDefinition {
        val load = axis(if (rpmOnX) "y" else "x", loadAt, 3)
        val rpm = axis(if (rpmOnX) "x" else "y", rpmAt, 4)
        return if (rpmOnX) TableDefinition(name, "", rpm, load, zAxis) else TableDefinition(name, "", load, rpm, zAxis)
    }

    private fun image(zBytes: Int = 12, zWide: Boolean = false) = ByteArray(256).also { bytes ->
        intArrayOf(10, 20, 30).forEachIndexed { i, v -> bytes[0x40 + i] = v.toByte() }
        intArrayOf(1, 2, 3).forEachIndexed { i, v -> bytes[0x60 + i] = v.toByte() }
        RPM.forEachIndexed { i, v -> bytes[RPM_AT + i] = v.toByte() }
        if (zWide) for (i in 0 until zBytes) bytes[Z_AT + i] = (0x30 + i).toByte()
        else Z8.forEachIndexed { i, v -> bytes[Z_AT + i] = v.toByte() }
    }

    /** Parses [alpha] and [other] as the app's map list, then writes ALPHA with the new rpm axis alone. */
    private fun writeNewRpm(bytes: ByteArray, alpha: TableDefinition, other: TableDefinition): File {
        val file = File.createTempFile("mxt-same-data", ".bin").also {
            tmpFiles += it
            it.writeBytes(bytes)
        }
        val maps = BinParser.parseToList(ByteArrayInputStream(bytes), listOf(alpha, other))
        BinParser.setMapListForTesting(maps)
        val current = maps[0].second
        val rpm = NEW_RPM.map { it.toDouble() }.toTypedArray()
        BinWriter.write(
            file, alpha,
            if (alpha.yAxis?.address == RPM_AT) Map3d(current.xAxis, rpm, current.zAxis)
            else Map3d(rpm, current.yAxis, current.zAxis)
        )
        return file
    }

    private fun assertConflict(bytes: ByteArray, alpha: TableDefinition, other: TableDefinition) {
        val before = bytes.copyOf()
        val file = File.createTempFile("mxt-same-data", ".bin").also { tmpFiles += it; it.writeBytes(before) }
        val maps = BinParser.parseToList(ByteArrayInputStream(bytes), listOf(alpha, other))
        BinParser.setMapListForTesting(maps)
        val current = maps[0].second
        val rpm = NEW_RPM.map { it.toDouble() }.toTypedArray()
        val e = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.write(file, alpha, Map3d(current.xAxis, rpm, current.zAxis))
        }
        assertEquals(
            "Refusing to write '${alpha.tableName}': '${alpha.tableName}' and '${other.tableName}' " +
                "define the bytes at 0x80 differently",
            e.message
        )
        assertEquals(listOf(other.tableName), e.missing.map { it.tableName })
        assertContentEquals(before, file.readBytes(), "a refused write leaves the BIN byte-identical")
    }

    private val alpha get() = table("ALPHA", 0x40, z())

    @Test
    fun `a definition of the same z bytes under another title is counted as written`() {
        val bravo = table("BRAVO", 0x60, z())

        val file = writeNewRpm(image(), alpha, bravo)

        val expected = image().also { bytes -> NEW_RPM.forEachIndexed { i, v -> bytes[RPM_AT + i] = v.toByte() } }
        assertContentEquals(expected, file.readBytes(), "only the four rpm breakpoints change")
    }

    @Test
    fun `16-bit z in the same byte order is the same data`() {
        val wide = z(sizeBits = 16, lsbFirst = true)
        val file = writeNewRpm(image(24, zWide = true), table("ALPHA", 0x40, wide), table("BRAVO", 0x60, wide))

        val expected = image(24, zWide = true).also { bytes ->
            NEW_RPM.forEachIndexed { i, v -> bytes[RPM_AT + i] = v.toByte() }
        }
        assertContentEquals(expected, file.readBytes())
    }

    @Test
    fun `a byte-order flag on one-byte z elements does not make a difference`() {
        val file = writeNewRpm(image(), alpha, table("BRAVO", 0x60, z(lsbFirst = false)))

        assertEquals(NEW_RPM.toList(), (0 until 4).map { file.readBytes()[RPM_AT + it].toInt() and 0xFF })
    }

    @Test
    fun `the same z bytes read as other rows and columns are a conflict`() =
        assertConflict(image(), alpha, table("BRAVO", 0x60, z(rows = 3, cols = 4)))

    @Test
    fun `the same z address with another element width is a conflict`() =
        assertConflict(
            image(24, zWide = true), alpha, table("BRAVO", 0x60, z(sizeBits = 16))
        )

    @Test
    fun `16-bit z in the other byte order is a conflict`() {
        val a = table("ALPHA", 0x40, z(sizeBits = 16, lsbFirst = true))
        assertConflict(image(24, zWide = true), a, table("BRAVO", 0x60, z(sizeBits = 16, lsbFirst = false)))
    }

    @Test
    fun `a definition that reads the written storage on the other dimension is a conflict`() {
        // BRAVO's x axis is ALPHA's rpm storage and its y axis the load at 0x60: same z, other way round.
        assertConflict(image(), alpha, table("BRAVO", 0x60, z(), rpmAt = RPM_AT, rpmOnX = true))
    }

    @Test
    fun `a definition on other z storage that is not in the batch is still missing`() {
        val elsewhere = axis("z", 0xA0, 0, 8, 4, 3)
        val bravo = table("BRAVO", 0x60, elsewhere)
        val bytes = image()
        val file = File.createTempFile("mxt-same-data", ".bin").also { tmpFiles += it; it.writeBytes(bytes) }
        val maps = BinParser.parseToList(ByteArrayInputStream(bytes), listOf(alpha, bravo))
        BinParser.setMapListForTesting(maps)
        val current = maps[0].second

        val e = assertFailsWith<SharedAxisWriteRefusedException> {
            BinWriter.write(
                file, alpha,
                Map3d(current.xAxis, NEW_RPM.map { it.toDouble() }.toTypedArray(), current.zAxis)
            )
        }

        assertEquals(
            "Refusing to write 'ALPHA': its y-axis at 0x50 is shared by 1 other map(s); the batch is missing: 'BRAVO'",
            e.message
        )
        assertTrue(file.readBytes().contentEquals(bytes))
    }
}
