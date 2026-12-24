package data.preferences

import data.adapter.FileBinWriteGateway
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.repository.CarSharedAxisWorkspace
import di.FakeCalibrationRepository
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Bug #13: [CarSharedAxisWorkspace] must let MxT's own committed writes advance
 * the freshness stamp (rebase) instead of dropping the workspace, while still
 * dropping values when the BIN changes outside MxT or the KFMIOP map changes.
 */
class SharedAxisPreferencesStampTest {

    private lateinit var bin: File
    private lateinit var calibration: FakeCalibrationRepository
    private lateinit var workspace: CarSharedAxisWorkspace
    private var currentPlatform: EcuPlatform = EcuPlatform.ME7
    private val tmpFiles = mutableListOf<File>()

    private fun table(name: String): TableDefinition {
        val z = AxisDefinition(name, 0, 0x100, 4, 16, 2, 2, "%", "X", "X", emptyList())
        return TableDefinition(name, "test table", null, null, z)
    }

    private fun map(): Map3d = Map3d(
        arrayOf(1.0, 2.0), arrayOf(10.0, 20.0),
        arrayOf(arrayOf(1.5, 2.5), arrayOf(3.5, 4.5))
    )

    private fun commitOf(
        file: File,
        preLen: Long,
        preMod: Long,
        postLen: Long = file.length(),
        postMod: Long = file.lastModified(),
    ): FileBinWriteGateway.WriteCommitStamp =
        FileBinWriteGateway.WriteCommitStamp(file, preLen, preMod, postLen, postMod)

    private fun loads(): List<Double>? =
        runBlocking { workspace.kfmiopEditedXAxis.first() }?.toList()

    private fun yAxis(): Array<Double>? =
        runBlocking { workspace.kfmiopEditedYAxis.first() }

    /** Changes the BIN on disk the way an external editor would. */
    private fun modifyExternally(file: File) {
        file.writeBytes(ByteArray(file.length().toInt()) { 7 })
        // Guard against same-millisecond timestamps.
        file.setLastModified(file.lastModified() + 5_000)
    }

    @BeforeTest
    fun setUp() {
        currentPlatform = EcuPlatform.ME7
        bin = File.createTempFile("stamp_test_", ".bin").also { tmpFiles.add(it) }
        bin.writeBytes(ByteArray(0x200))
        val kfmiop = table("KFMIOP")
        val other = table("OTHER")
        calibration = FakeCalibrationRepository(
            initialState = CalibrationState(
                tables = listOf(kfmiop to map(), other to map()),
                tableDefinitions = listOf(kfmiop, other),
                binFile = bin,
                mapSource = bin,
            ),
        ).also { it.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop to map()) }
        workspace = CarSharedAxisWorkspace(
            calibration = calibration,
            platformProvider = { currentPlatform },
        )
    }

    @AfterTest
    fun tearDown() {
        workspace.close()
        tmpFiles.forEach { it.delete() }
    }

    @Test
    fun `value survives an MxT-committed write via rebase`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        workspace.setKfmiopEditedYAxis(arrayOf(1000.0, 2000.0))
        val preLen = bin.length()
        val preMod = bin.lastModified()
        modifyExternally(bin)                     // stands in for the committed write
        workspace.onBinWriteCommitted(commitOf(bin, preLen, preMod))

        assertEquals(listOf(10.0, 20.0), loads(), "edited load axis must survive MxT's own write")
        assertEquals(listOf(1000.0, 2000.0), yAxis()?.toList(), "edited axis must survive too")
    }

    @Test
    fun `rebase chains across two consecutive commits`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        repeat(2) {
            val preLen = bin.length()
            val preMod = bin.lastModified()
            modifyExternally(bin)
            workspace.onBinWriteCommitted(commitOf(bin, preLen, preMod))
        }
        assertEquals(listOf(10.0, 20.0), loads(), "value must survive chained commits")
    }

    @Test
    fun `rebase is refused when the pre-stamp does not match`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        modifyExternally(bin)                     // external edit BEFORE the write
        val stalePreLen = bin.length()            // != stored stamp
        val stalePreMod = bin.lastModified()
        modifyExternally(bin)
        workspace.onBinWriteCommitted(commitOf(bin, stalePreLen, stalePreMod))

        assertNull(loads(), "the BIN was modified outside MxT")
    }

    @Test
    fun `rebase ignores a write to a different file`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        val other = File.createTempFile("stamp_other_", ".bin").also { tmpFiles.add(it) }
        other.writeBytes(ByteArray(0x200))
        val otherPreLen = other.length()
        val otherPreMod = other.lastModified()
        modifyExternally(bin)                     // our BIN changed without a matching commit
        workspace.onBinWriteCommitted(commitOf(other, otherPreLen, otherPreMod))

        assertNull(loads(), "the BIN was modified outside MxT")
    }

    @Test
    fun `external modification drops the value`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        modifyExternally(bin)
        assertNull(loads(), "the BIN was modified outside MxT")
    }

    @Test
    fun `selecting a different KFMIOP map drops the value`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        calibration.selectMap(CalibrationMapSlot.KFMIOP, table("OTHER"))
        assertNull(loads(), "a different KFMIOP map is selected")
    }

    @Test
    fun `loading a different BIN drops the value until a new one is set`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        val other = File.createTempFile("stamp_other_bin_", ".bin").also { tmpFiles.add(it) }
        other.writeBytes(ByteArray(0x200))
        calibration.updateState { it.copy(binFile = other, mapSource = other) }

        assertNull(loads(), "a different BIN file is loaded")
        assertNull(yAxis(), "axis flows must not serve a tombstoned value")

        // A new emission against the new BIN replaces the tombstone.
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        assertEquals(listOf(10.0, 20.0), loads())
    }

    @Test
    fun `changing the ECU platform drops the value`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        currentPlatform = EcuPlatform.MED17
        workspace.clear()

        assertNull(loads(), "a different ECU platform is selected")
    }

    @Test
    fun `a tombstone is never rebased by a committed write`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        workspace.clear()
        val preLen = bin.length()
        val preMod = bin.lastModified()
        modifyExternally(bin)
        workspace.onBinWriteCommitted(commitOf(bin, preLen, preMod))
        assertNull(loads())
    }

    @Test
    fun `reset after a clear leaves nothing`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        workspace.clear()                         // tombstone first…
        workspace.reset()                         // …explicit reset discards it
        assertNull(loads())
    }

    @Test
    fun `axis flows return null when stale and after a clear`() {
        workspace.setKfmiopEditedYAxis(arrayOf(1000.0))
        modifyExternally(bin)                     // stamp mismatch
        assertNull(yAxis(), "axis flow must be null when the stored stamp is stale")

        workspace.clear()
        assertNull(yAxis(), "axis flow must be null after clear")
    }

    @Test
    fun `a new axis replaces a dropped one`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        modifyExternally(bin)
        assertNull(loads())
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))   // recalculated against new bytes
        assertEquals(listOf(10.0, 20.0), loads())
    }

    @Test
    fun `rebase with an empty workspace is a no-op`() {
        workspace.reset()
        val preLen = bin.length()
        val preMod = bin.lastModified()
        modifyExternally(bin)
        workspace.onBinWriteCommitted(commitOf(bin, preLen, preMod))
        assertNull(loads())
        assertTrue(yAxis() == null)
    }
}
