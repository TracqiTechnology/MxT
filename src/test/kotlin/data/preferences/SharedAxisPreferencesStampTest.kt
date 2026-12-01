package data.preferences

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import support.GlobalTestStateSnapshot

/**
 * Bug #13: SharedAxisPreferences must let MxT's own committed writes advance
 * the freshness stamp (rebase) instead of dropping the workspace, while still
 * dropping values when the BIN changes outside MxT or the KFMIOP map changes.
 *
 * Not a reproduction test — setMapListForTesting only feeds
 * KfmiopPreferences.getSelectedMap() for identity scoping.
 */
class SharedAxisPreferencesStampTest {

    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var bin: File
    private val tmpFiles = mutableListOf<File>()

    private fun table(name: String): TableDefinition {
        val z = AxisDefinition(name, 0, 0x100, 4, 16, 2, 2, "%", "X", "X", emptyList())
        return TableDefinition(name, "test table", null, null, z)
    }

    private fun map(): Map3d = Map3d(
        arrayOf(1.0, 2.0), arrayOf(10.0, 20.0),
        arrayOf(arrayOf(1.5, 2.5), arrayOf(3.5, 4.5))
    )

    private fun stampOf(file: File): SharedAxisPreferences.WorkspaceStamp =
        SharedAxisPreferences.WorkspaceStamp(file.length(), file.lastModified())

    private fun calculated(): WorkspaceResult<Map3d> =
        runBlocking { SharedAxisPreferences.kfmiopCalculatedMap.first() }

    private fun yAxis(): Array<Double>? =
        runBlocking { SharedAxisPreferences.kfmiopEditedYAxis.first() }

    /** Changes the BIN on disk the way an external editor would. */
    private fun modifyExternally(file: File) {
        file.writeBytes(ByteArray(file.length().toInt()) { 7 })
        // Guard against same-millisecond timestamps.
        file.setLastModified(file.lastModified() + 5_000)
    }

    @BeforeTest
    fun setUp() {
        snapshot = GlobalTestStateSnapshot.capture()
        EcuPlatformPreference.platform = EcuPlatform.ME7
        bin = File.createTempFile("stamp_test_", ".bin").also { tmpFiles.add(it) }
        bin.writeBytes(ByteArray(0x200))
        val kfmiop = table("KFMIOP")
        BinParser.setMapListForTesting(listOf(kfmiop to map(), table("OTHER") to map()))
        BinFilePreferences.setFile(bin)   // clears workspace
        KfmiopPreferences.setSelectedMap(kfmiop)
    }

    @AfterTest
    fun tearDown() {
        tmpFiles.forEach { it.delete() }
        snapshot.restore()
    }

    @Test
    fun `value survives an MxT-committed write via rebase`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        SharedAxisPreferences.setKfmiopEditedYAxis(arrayOf(1000.0, 2000.0))
        val pre = stampOf(bin)
        modifyExternally(bin)                     // stands in for the committed write
        val post = stampOf(bin)
        SharedAxisPreferences.onBinWriteCommitted(bin, pre, post)

        val result = calculated()
        assertIs<WorkspaceResult.Available<Map3d>>(result, "calculated map must survive MxT's own write")
        assertEquals(1.5, result.value.zAxis[0][0])
        assertEquals(listOf(1000.0, 2000.0), yAxis()?.toList(), "edited axis must survive too")
    }

    @Test
    fun `rebase chains across two consecutive commits`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        repeat(2) {
            val pre = stampOf(bin)
            modifyExternally(bin)
            SharedAxisPreferences.onBinWriteCommitted(bin, pre, stampOf(bin))
        }
        assertIs<WorkspaceResult.Available<Map3d>>(calculated(), "value must survive chained commits")
    }

    @Test
    fun `rebase is refused when the pre-stamp does not match`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        modifyExternally(bin)                     // external edit BEFORE the write
        val stalePre = stampOf(bin)               // != stored stamp
        modifyExternally(bin)
        SharedAxisPreferences.onBinWriteCommitted(bin, stalePre, stampOf(bin))

        val result = calculated()
        assertIs<WorkspaceResult.Dropped>(result)
        assertEquals("the BIN was modified outside MxT", result.reason)
    }

    @Test
    fun `rebase ignores a write to a different file`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        val other = File.createTempFile("stamp_other_", ".bin").also { tmpFiles.add(it) }
        other.writeBytes(ByteArray(0x200))
        val pre = stampOf(other)
        modifyExternally(bin)                     // our BIN changed without a matching commit
        SharedAxisPreferences.onBinWriteCommitted(other, pre, stampOf(other))

        val result = calculated()
        assertIs<WorkspaceResult.Dropped>(result)
        assertEquals("the BIN was modified outside MxT", result.reason)
    }

    @Test
    fun `external modification drops the value with a reason`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        modifyExternally(bin)
        val result = calculated()
        assertIs<WorkspaceResult.Dropped>(result)
        assertEquals("the BIN was modified outside MxT", result.reason)
    }

    @Test
    fun `selecting a different KFMIOP map drops the value with a reason`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        KfmiopPreferences.setSelectedMap(table("OTHER"))
        val result = calculated()
        assertIs<WorkspaceResult.Dropped>(result)
        assertEquals("a different KFMIOP map is selected", result.reason)
    }

    @Test
    fun `clear results in Empty`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        SharedAxisPreferences.clear()
        assertEquals(WorkspaceResult.Empty, calculated())
    }

    @Test
    fun `axis flows return null in every non-Available state`() {
        SharedAxisPreferences.setKfmiopEditedYAxis(arrayOf(1000.0))
        modifyExternally(bin)                     // stamp mismatch
        assertNull(yAxis(), "axis flow must be null when the stored stamp is stale")

        SharedAxisPreferences.clear()
        assertNull(yAxis(), "axis flow must be null after clear")
    }

    @Test
    fun `new emission replaces a Dropped tombstone`() {
        SharedAxisPreferences.setKfmiopCalculatedMap(map())
        modifyExternally(bin)
        assertIs<WorkspaceResult.Dropped>(calculated())
        SharedAxisPreferences.setKfmiopCalculatedMap(map())   // recalculated against new bytes
        assertIs<WorkspaceResult.Available<Map3d>>(calculated())
    }

    @Test
    fun `rebase with an empty workspace is a no-op`() {
        SharedAxisPreferences.clear()
        val pre = stampOf(bin)
        modifyExternally(bin)
        SharedAxisPreferences.onBinWriteCommitted(bin, pre, stampOf(bin))
        assertEquals(WorkspaceResult.Empty, calculated())
        assertTrue(yAxis() == null)
    }
}
