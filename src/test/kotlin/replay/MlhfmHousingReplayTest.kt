package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.project.draft.DraftCar
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import replay.FuelingBandTestHelpers.clickFuelingBandWrite
import replay.FuelingBandTestHelpers.isBandWriteEnabled

/**
 * A 1.8T whose 62 mm MAF housing is changed for a 70 mm one, through the app: Setup, the MLHFM views and the write
 * band, on the public 06A906018CG file.
 *
 * MLHFM is 256 little-endian 16-bit values at 0x7554, 0.125 X - 200 kg/h. Row 128 holds 92 0a: 2706, 138.25 kg/h.
 * For 70 mm that is 138.25 × (70/62)² = 176.229 kg/h, stored truncated as 3009 (c1 0b): 176.125 kg/h.
 */
@OptIn(ExperimentalTestApi::class)
class MlhfmHousingReplayTest : ProjectReplayTest() {

    private val curve = 0x7554 until 0x7554 + 512
    private val row128 = 0x7654

    private fun SkikoComposeUiTest.cell(table: String, row: Int = 128) = text("mlhfm-$table-cell-$row-0").toDouble()

    private fun SkikoComposeUiTest.awaitCell(table: String, value: Double) {
        waitUntil("MLHFM $table row 128 = $value", timeoutMillis = WAIT_MS) {
            exists("mlhfm-$table-cell-128-0") && kotlin.math.abs(cell(table) - value) < 0.006
        }
    }

    private fun SkikoComposeUiTest.pick(picker: String, option: String) {
        click(picker)
        onNodeWithTag("$picker-option-$option", useUnmergedTree = true).performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.closedLoop() = openStep(CalibrationStepId.CLOSED_LOOP)

    private fun SkikoComposeUiTest.write() {
        assertTrue(isBandWriteEnabled("cl-write-band"), "Write is off: " + text("cl-write-band"))
        clickFuelingBandWrite("cl-write-band")
        onNodeWithTag("cl-write-confirm-yes").performClick()
        waitForIdle()
    }

    /** The file's curve is the car's now: the housings agree, so no curve is offered and there is nothing to write. */
    private fun SkikoComposeUiTest.awaitWritten() {
        waitUntil("the written curve is saved as the 70 mm one", timeoutMillis = WAIT_MS) {
            exists("maf-housing-area") && text("maf-housing-area") == "×1.000"
        }
        assertFalse(exists("mlhfm-calculated-cell-128-0"))
        assertFalse(isBandWriteEnabled("cl-write-band"), "There is nothing left to write")
    }

    @Test
    fun `a new MAF housing shows as the starting curve, is written only from the band, and is not scaled twice`() {
        val store = tempDir("mxt-store")
        firstStart(store)
        val fixture = projectFixture!!
        val bin = File(tempDir(), "06A906018CG.bin").also { File("example/motronic/06A906018CG.bin").copyTo(it) }
        val stock = bin.readBytes()
        val opened = fixture.openCar(
            family = EcuPlatform.MOTRONIC,
            bin = bin,
            xdf = File("example/motronic/06A906018CG.xdf"),
            carName = "1999 TT",
            openDraft = true,
        )
        fixture.selectMap(CalibrationMapSlot.MLHFM, fixture.defs.first { it.tableName == "MLHFM" })
        assertContentEquals(byteArrayOf(0x92.toByte(), 0x0a), stock.copyOfRange(row128, row128 + 2))

        app(FakeFileChooser(), paint = true) {
            openSection("Setup")
            waitForTag("setup-maf-housing")
            pick("setup-maf-housing", "70 mm")

            // The file's housing is not known yet: nothing is scaled, and nothing is offered to write.
            closedLoop()
            waitForTag("maf-housing")
            assertFalse(exists("mlhfm-calculated-cell-128-0"))
            assertFalse(isBandWriteEnabled("cl-write-band"))

            pick("maf-housing-in-file", "Stock 62 mm")
            awaitCell("calculated", 176.229)
            awaitCell("original", 138.25)
            assertEquals("×1.275", text("maf-housing-area"))
            assertContentEquals(stock, bin.readBytes(), "Saying the housings writes nothing")

            write()
            awaitWritten()
        }

        val draftBin = fixture.workspace.state.value.openDraft!!.binFile
        val written = draftBin.readBytes()
        assertContentEquals(byteArrayOf(0xc1.toByte(), 0x0b), written.copyOfRange(row128, row128 + 2))
        assertContentEquals(stock.copyOfRange(0, curve.first), written.copyOfRange(0, curve.first))
        assertContentEquals(stock.copyOfRange(curve.last + 1, stock.size), written.copyOfRange(curve.last + 1, written.size))
        assertContentEquals(stock, opened.r0Bin!!.readBytes(), "R0 is never written")

        // Started again, the written curve is known to be the 70 mm one: it is not scaled a second time.
        restart(store)
        app(FakeFileChooser(), paint = true) {
            closedLoop()
            awaitWritten()
            openStep(CalibrationStepId.OPEN_LOOP)
            waitForTag("maf-housing")
            assertEquals("×1.000", text("maf-housing-area"))
            assertFalse(exists("mlhfm-calculated-cell-128-0"), "Open Loop offers no second scaling either")

            // Without the draft the file is the stock curve again, and the 70 mm one is offered for it again.
            val car = projectFixture!!.openCar!!
            projectFixture!!.drafts.discard(DraftCar(car.id, projectFixture!!.store.carDir(car.id)))
            closedLoop()
            awaitCell("original", 138.25)
            awaitCell("calculated", 176.229)
        }
    }
}
