package data.writer

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.repository.CarSharedAxisWorkspace
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import support.TestCarFixture
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Bug #13: FileBinWriteGateway.writeBatchToFile must advance the shared workspace stamps
 * synchronously after a committed write, and must NOT advance them when the
 * batch fails validation (nothing was committed).
 */
class BinWriterStampTest {

    private lateinit var fixture: TestCarFixture
    private lateinit var workspace: CarSharedAxisWorkspace
    private lateinit var bin: File
    private lateinit var kfmiopDef: TableDefinition

    private fun map(): Map3d = Map3d(
        arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0),
        arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0))
    )

    private fun loads(): List<Double>? =
        runBlocking { workspace.kfmiopEditedXAxis.first() }?.toList()

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
        val sourceBin = File(fixture.root, "source.bin").also { it.writeBytes(ByteArray(0x200)) }
        val xdfFile = File(fixture.root, "stamp_test.xdf")
        XdfGenerator(
            title = "StampTest",
            defaultSizeBits = 16,
            defaultLsbFirst = false,
        ).apply {
            addTable(
                name = "KFMIOP",
                description = "test table",
                xAxis = AxisSpec(address = 0x40, count = 2, sizeBits = 16, lsbFirst = false, unit = "%", equation = "X"),
                yAxis = AxisSpec(address = 0x60, count = 2, sizeBits = 16, lsbFirst = false, unit = "1/min", equation = "X"),
                zAxis = AxisSpec(address = 0x100, count = 4, sizeBits = 16, lsbFirst = false, unit = "%", equation = "X", rowCount = 2, colCount = 2),
            )
        }.writeTo(xdfFile)

        val opened = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = sourceBin,
            xdf = xdfFile,
            openDraft = true,
            awaitParse = true,
        )
        bin = requireNotNull(opened.draft?.binFile) { "Expected draft BIN to be open" }
        kfmiopDef = fixture.defs.single { it.tableName == "KFMIOP" }
        fixture.selectMap(CalibrationMapSlot.KFMIOP, kfmiopDef)
        workspace = CarSharedAxisWorkspace(
            calibration = fixture.calibration,
            binWriteGateway = fixture.binWriter,
            platform = EcuPlatform.ME7,
        )
    }

    @AfterTest
    fun tearDown() {
        workspace.close()
        fixture.close()
    }

    @Test
    fun `a value captured before writeBatch survives the committed write`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        // Force a visibly different post-write timestamp even on coarse filesystems.
        bin.setLastModified(bin.lastModified() - 10_000)
        val preModified = bin.lastModified()
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))

        fixture.binWriter.writeBatchToFile(bin, listOf(kfmiopDef to map()))
        assertEquals(true, bin.lastModified() != preModified, "precondition: committed write must advance BIN mtime")

        assertEquals(listOf(10.0, 20.0), loads(), "the edited axis must survive MxT's own writeBatch commit")
    }

    @Test
    fun `a failed batch does not advance stamps`() {
        workspace.setKfmiopEditedXAxis(arrayOf(10.0, 20.0))
        val badMap = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0)))
        assertFailsWith<IllegalArgumentException> {
            fixture.binWriter.writeBatchToFile(bin, listOf(kfmiopDef to badMap))
        }
        // Nothing was committed: the stored value must still be consumable as-is.
        assertEquals(listOf(10.0, 20.0), loads(), "a refused batch must leave the workspace untouched")
    }
}
