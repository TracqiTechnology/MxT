package data.writer

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.preferences.SharedAxisPreferences
import data.preferences.WorkspaceResult
import data.preferences.bin.BinFilePreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.platform.EcuPlatformPreference
import domain.math.map.Map3d
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import support.GlobalTestStateSnapshot

/**
 * Bug #13: BinWriter.writeBatch must advance the shared workspace stamps
 * synchronously after a committed write, and must NOT advance them when the
 * batch fails validation (nothing was committed).
 */
class BinWriterStampTest {

    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var bin: File
    private val tmpFiles = mutableListOf<File>()

    private val zAddr = 0x100

    private fun table(name: String = "KFMIOP"): TableDefinition {
        val x = AxisDefinition("${name}_x", 0, 0x40, 2, 16, 1, 2, "%", "X", "X", emptyList())
        val y = AxisDefinition("${name}_y", 0, 0x60, 2, 16, 1, 2, "1/min", "X", "X", emptyList())
        val z = AxisDefinition(name, 0, zAddr, 4, 16, 2, 2, "%", "X", "X", emptyList())
        return TableDefinition(name, "test table", x, y, z)
    }

    private fun map(): Map3d = Map3d(
        arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0),
        arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0))
    )

    private fun calculated(): WorkspaceResult<Map3d> =
        runBlocking { SharedAxisPreferences.kfmiopCalculatedMap.first() }

    @BeforeTest
    fun setUp() {
        snapshot = GlobalTestStateSnapshot.capture()
        EcuPlatformPreference.platform = EcuPlatform.ME7
        bin = File.createTempFile("binwriter_stamp_", ".bin").also { tmpFiles.add(it) }
        bin.writeBytes(ByteArray(0x200))
        BinParser.setMapListForTesting(listOf(table() to map()))
        BinFilePreferences.setFile(bin)
        KfmiopPreferences.setSelectedMap(table())
    }

    @AfterTest
    fun tearDown() {
        tmpFiles.forEach { it.delete() }
        snapshot.restore()
    }

    @Test
    fun `a value captured before writeBatch survives the committed write`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        // Force a visibly different post-write timestamp even on coarse filesystems.
        bin.setLastModified(bin.lastModified() - 10_000)
        SharedAxisPreferences.setKfmiopCalculatedMap(map())

        BinWriter.writeBatch(bin, listOf(table() to map()))

        val result = calculated()
        assertIs<WorkspaceResult.Available<Map3d>>(
            result, "calculated KFMIOP must survive MxT's own writeBatch commit"
        )
        assertEquals(1.0, result.value.zAxis[0][0])
    }

    @Test
    fun `a failed batch does not advance stamps`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        val badMap = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0)))
        assertFailsWith<IllegalArgumentException> {
            BinWriter.writeBatch(bin, listOf(table() to badMap))
        }
        // Nothing was committed: the stored value must still be consumable as-is.
        assertIs<WorkspaceResult.Available<Map3d>>(
            calculated(), "a refused batch must leave the workspace untouched"
        )
    }
}
