package data.writer

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.preferences.platform.EcuPlatformPreference
import domain.math.map.Map3d
import support.GlobalTestStateSnapshot
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The number a "Write N cells" button shows: z cells whose encoded value differs from the bytes now. */
class BinWriterChangedCellCountTest {
    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var bin: File

    // 2x3 z at 0x100, 16-bit, equation X (raw = value), so a cell's raw value is the number typed.
    private val table = TableDefinition(
        "RKW", "test",
        null, null,
        AxisDefinition("RKW", 0, 0x100, 6, 16, 2, 3, "%", "X", "X", emptyList())
    )

    private fun z(vararg rows: Array<Double>) = Map3d(emptyArray(), emptyArray(), arrayOf(*rows))

    @BeforeTest
    fun setUp() {
        snapshot = GlobalTestStateSnapshot.capture()
        EcuPlatformPreference.platform = EcuPlatform.ME7
        bin = File.createTempFile("changed_cells_", ".bin").also { it.writeBytes(ByteArray(0x200)) }
        BinWriter.write(bin, table, z(arrayOf(10.0, 20.0, 30.0), arrayOf(40.0, 50.0, 60.0)))
    }

    @AfterTest
    fun tearDown() {
        bin.delete()
        snapshot.restore()
    }

    @Test
    fun `the same map changes no cell`() {
        val before = bin.readBytes()
        assertEquals(0, BinWriter.changedCellCount(bin, table, z(arrayOf(10.0, 20.0, 30.0), arrayOf(40.0, 50.0, 60.0))))
        assertEquals(before.toList(), bin.readBytes().toList(), "counting writes nothing")
    }

    @Test
    fun `only the cells whose stored value differs are counted`() {
        val map = z(arrayOf(10.0, 21.0, 30.0), arrayOf(40.0, 50.0, 7.0))
        assertEquals(2, BinWriter.changedCellCount(bin, table, map))
        BinWriter.write(bin, table, map)
        assertEquals(0, BinWriter.changedCellCount(bin, table, map), "after the write nothing differs")
    }

    @Test
    fun `a change inside a 16-bit cell counts that cell once`() {
        // 10 -> 266 changes only the high byte of the first cell.
        assertEquals(1, BinWriter.changedCellCount(bin, table, z(arrayOf(266.0, 20.0, 30.0), arrayOf(40.0, 50.0, 60.0))))
    }

    @Test
    fun `a map the writer would refuse is refused the same way`() {
        assertFailsWith<IllegalArgumentException> { BinWriter.changedCellCount(bin, table, z(arrayOf(1.0, 2.0))) }
    }
}
