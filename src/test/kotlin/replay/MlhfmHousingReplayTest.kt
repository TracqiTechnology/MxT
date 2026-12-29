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
import support.GatedDispatchers
import support.WorkGate

/**
 * A 1.8T whose 62 mm MAF housing is changed for a 70 mm one, through the app: Setup, the MLHFM views and the write
 * band, on the public 06A906018CG file.
 *
 * MLHFM is 256 little-endian 16-bit values at 0x7554, 0.125 X - 200 kg/h. Row 128 holds 92 0a: 2706, 138.25 kg/h.
 * For 70 mm that is 138.25 × (70/62)² = 176.229 kg/h, stored rounded to nearest as 3010 (c2 0b): 176.25 kg/h.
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

    private fun SkikoComposeUiTest.mafPage() = openStep(CalibrationStepId.MAF)

    /** No second curve is offered: the table to write holds the file's own. */
    private fun SkikoComposeUiTest.assertFileCurveOffered(message: String) {
        assertEquals(text("mlhfm-original-cell-128-0"), text("mlhfm-calculated-cell-128-0"), message)
    }

    private fun SkikoComposeUiTest.write() {
        assertTrue(isBandWriteEnabled("maf-write-band"), "Write is off: " + text("maf-write-band"))
        clickFuelingBandWrite("maf-write-band")
        // The first write copies the BIN for the new draft before it asks.
        waitForIdle()
    }

    /** The file's curve is the car's now: the housings agree, so no other curve is offered and there is nothing to write. */
    private fun SkikoComposeUiTest.awaitWritten() {
        waitUntil("the written curve is saved as the 70 mm one", timeoutMillis = WAIT_MS) {
            exists("maf-housing-area") && text("maf-housing-area") == "×1.000"
        }
        assertFileCurveOffered("The written curve is not scaled again")
        assertFalse(isBandWriteEnabled("maf-write-band"), "There is nothing left to write")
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
            mafPage()
            waitForTag("maf-housing")
            assertFileCurveOffered("Nothing is scaled while the file's housing is not known")
            assertFalse(isBandWriteEnabled("maf-write-band"))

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
        assertContentEquals(byteArrayOf(0xc2.toByte(), 0x0b), written.copyOfRange(row128, row128 + 2))
        assertContentEquals(stock.copyOfRange(0, curve.first), written.copyOfRange(0, curve.first))
        assertContentEquals(stock.copyOfRange(curve.last + 1, stock.size), written.copyOfRange(curve.last + 1, written.size))
        assertContentEquals(stock, opened.r0Bin!!.readBytes(), "R0 is never written")

        // Started again, the written curve is known to be the 70 mm one: it is not scaled a second time.
        restart(store)
        app(FakeFileChooser(), paint = true) {
            mafPage()
            awaitWritten()
            openStep(CalibrationStepId.MAF)
            waitForTag("maf-housing")
            assertEquals("×1.000", text("maf-housing-area"))
            assertFileCurveOffered("Opening the page again offers no second scaling either")

            // Without the draft the file is the stock curve again, and the 70 mm one is offered for it again.
            val car = projectFixture!!.openCar!!
            projectFixture!!.drafts.discard(DraftCar(car.id, projectFixture!!.store.carDir(car.id)))
            mafPage()
            awaitCell("original", 138.25)
            awaitCell("calculated", 176.229)
        }
    }

    private fun SkikoComposeUiTest.awaitRefusal(band: String, reason: String) {
        waitUntil("$band says $reason", timeoutMillis = WAIT_MS) {
            exists("write-target-reason") && text("write-target-reason") == reason
        }
        assertFalse(isBandWriteEnabled(band))
    }

    @Test
    fun `while a written MLHFM is read back the MAF page says so and writes nothing, whatever the housing is set to`() {
        val gate = WorkGate()
        fixtureDispatchers = GatedDispatchers(gate)
        val store = tempDir("mxt-store")
        firstStart(store)
        val fixture = projectFixture!!
        val bin = File(tempDir(), "06A906018CG.bin").also { File("example/motronic/06A906018CG.bin").copyTo(it) }
        fixture.openCar(
            family = EcuPlatform.MOTRONIC,
            bin = bin,
            xdf = File("example/motronic/06A906018CG.xdf"),
            carName = "1999 TT",
            openDraft = true,
        )
        fixture.selectMap(CalibrationMapSlot.MLHFM, fixture.defs.first { it.tableName == "MLHFM" })
        val draftBin = fixture.workspace.state.value.openDraft!!.binFile
        lateinit var written: ByteArray

        app(FakeFileChooser()) {
            // Released on a failure too: closing the fixture waits for the held work.
            try {
                openSection("Setup")
                waitForTag("setup-maf-housing")
                pick("setup-maf-housing", "70 mm")
                mafPage()
                waitForTag("maf-housing")
                pick("maf-housing-in-file", "Stock 62 mm")
                awaitCell("calculated", 176.229)

                assertTrue(isBandWriteEnabled("maf-write-band"))
                gate.holdOnly {
                    clickFuelingBandWrite("maf-write-band")
                    waitForIdle()
                }
                written = draftBin.readBytes()
                assertContentEquals(byteArrayOf(0xc2.toByte(), 0x0b), written.copyOfRange(row128, row128 + 2))
                awaitRefusal("maf-write-band", "Reading the BIN…")

                openSection("Setup")
                waitForTag("setup-maf-housing")
                pick("setup-maf-housing", "Unspecified")
                mafPage()
                awaitRefusal("maf-write-band", "Reading the BIN…")
                openStep(CalibrationStepId.MAF)
                awaitRefusal("maf-write-band", "Reading the BIN…")

                openSection("Setup")
                waitForTag("setup-maf-housing")
                pick("setup-maf-housing", "82 mm")
                mafPage()
                awaitRefusal("maf-write-band", "Reading the BIN…")
                assertContentEquals(written, draftBin.readBytes(), "Nothing more was written")

                gate.release()
                gate.awaitQuiescent()
                // The curve read is the 70 mm one, 176.25 at row 128; for 82 mm it is that × (82/70)².
                awaitCell("original", 176.25)
                awaitCell("calculated", 176.25 * 6724.0 / 4900.0)
                assertTrue(isBandWriteEnabled("maf-write-band"))
            } finally {
                gate.release()
            }
        }
        assertContentEquals(written, draftBin.readBytes())
    }

    private fun SkikoComposeUiTest.typeHousing(picker: String, diameter: String) {
        pick(picker, "Other")
        waitForTag("$picker-other")
        typeInto("$picker-other", diameter)
    }

    private fun SkikoComposeUiTest.awaitHousing(picker: String, shown: String) {
        waitUntil("$picker reads $shown", timeoutMillis = WAIT_MS) { exists(picker) && text(picker).startsWith(shown) }
    }

    private fun SkikoComposeUiTest.awaitField(picker: String, value: String) {
        waitUntil("$picker's field holds $value", timeoutMillis = WAIT_MS) {
            exists("$picker-other") && text("$picker-other").contains(value)
        }
    }

    @Test
    fun `a housing that is not listed is typed once, shown everywhere and scaled by its area`() {
        val store = tempDir("mxt-store")
        firstStart(store)
        val fixture = projectFixture!!
        val bin = File(tempDir(), "8D0907551M.bin").also { File("example/me7/bin/8D0907551M-0002.bin").copyTo(it) }
        val stock = bin.readBytes()
        fixture.openCar(
            family = EcuPlatform.ME7,
            bin = bin,
            xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
            carName = "2000 S4",
        )
        fixture.selectMap(CalibrationMapSlot.MLHFM, fixture.defs.first { it.tableName == "MLHFM" })
        fun onCar() = projectFixture!!.settings.hardware.value.mafHousingMm

        app(FakeFileChooser()) {
            openSection("Setup")
            waitForTag("setup-maf-housing")
            pick("setup-maf-housing", "Other")
            waitForTag("setup-maf-housing-other")
            assertEquals(null, onCar(), "Choosing Other says nothing yet")
            for (notASize in listOf("x", "0", "-89")) {
                typeInto("setup-maf-housing-other", notASize)
                assertEquals(null, onCar(), "$notASize is not a diameter")
            }
            typeInto("setup-maf-housing-other", "89,0")
            assertEquals(89.0, onCar())
            awaitHousing("setup-maf-housing", "89 mm")

            mafPage()
            awaitHousing("maf-housing-on-car", "89 mm")
            awaitField("maf-housing-on-car", "89")
            typeHousing("maf-housing-in-file", "73")
            awaitHousing("maf-housing-in-file", "Stock 73 mm")
            // (89 / 73)² = 7921 / 5329 = 1.4864
            waitUntil("the area ratio", timeoutMillis = WAIT_MS) { exists("maf-housing-area") }
            assertEquals("×1.486", text("maf-housing-area"))
            val original = text("mlhfm-original-cell-100-0").toDouble()
            assertEquals(original * 7921.0 / 5329.0, text("mlhfm-calculated-cell-100-0").toDouble(), 0.02)

            typeInto("maf-housing-on-car-other", "88,5")
            assertEquals(88.5, onCar())
            openStep(CalibrationStepId.MAF)
            awaitHousing("maf-housing-on-car", "88.5 mm")
            awaitHousing("maf-housing-in-file", "Stock 73 mm")
            typeInto("maf-housing-on-car-other", "87")
            openSection("Setup")
            awaitHousing("setup-maf-housing", "87 mm")
            awaitField("setup-maf-housing", "87")
        }

        restart(store)
        app(FakeFileChooser()) {
            openSection("Setup")
            awaitHousing("setup-maf-housing", "87 mm")
            awaitField("setup-maf-housing", "87")
            mafPage()
            awaitHousing("maf-housing-on-car", "87 mm")
            awaitHousing("maf-housing-in-file", "Stock 73 mm")
        }
        assertContentEquals(stock, bin.readBytes(), "Typing a diameter writes nothing")
    }

    @Test
    fun `the first write of a scaled curve opens the draft and scales it exactly once`() {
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
        )
        fixture.selectMap(CalibrationMapSlot.MLHFM, fixture.defs.first { it.tableName == "MLHFM" })
        assertEquals(null, fixture.workspace.state.value.openDraft, "No draft yet")

        app(FakeFileChooser()) {
            openSection("Setup")
            waitForTag("setup-maf-housing")
            pick("setup-maf-housing", "70 mm")
            mafPage()
            waitForTag("maf-housing")
            pick("maf-housing-in-file", "Stock 62 mm")
            awaitCell("calculated", 176.229)

            write()
            waitUntil("the draft is open and read", timeoutMillis = WAIT_MS) {
                val draft = fixture.workspace.state.value.openDraft
                val calibration = fixture.calibration.state.value
                draft != null && calibration.mapSource == draft.binFile && !calibration.isRereadPending
            }
            awaitWritten()
            // The file's curve is the written one, made for the car's housing.
            assertTrue(text("maf-housing-in-file").startsWith("70 mm"), text("maf-housing-in-file"))
        }

        val draftBin = fixture.workspace.state.value.openDraft!!.binFile
        assertContentEquals(byteArrayOf(0xc2.toByte(), 0x0b), draftBin.readBytes().copyOfRange(row128, row128 + 2))
        assertContentEquals(stock, bin.readBytes())
        assertContentEquals(stock, opened.r0Bin!!.readBytes())

        restart(store)
        app(FakeFileChooser()) {
            mafPage()
            awaitWritten()
        }
        assertContentEquals(byteArrayOf(0xc2.toByte(), 0x0b), draftBin.readBytes().copyOfRange(row128, row128 + 2))
    }
}
