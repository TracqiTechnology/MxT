package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import data.project.ProjectStore
import ecu.registry.EcuModules
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Open a BIN from the customer picker: an unfiled car whose R0 is a copy, whose working BIN is its own R1
 * draft, and which lands on Calibration with the one-time notice. The expected hashes are the committed
 * fixtures' (`shasum -a 256`), not MxT's.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class QuickCarBinReplayTest : QuickCarBase() {

    @Test
    fun `open a BIN - an unfiled car named after the file, R0 a copy, R1 the working BIN, Calibration with the notice`() {
        val folder = userFolder()
        val userBin = File(folder, me7Bin.name)
        val userBytes = userBin.readBytes()
        val userModified = userBin.lastModified()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser, paint = true) {
            assertEquals("No customers yet.", text("customer-empty"))
            openBin(chooser, userBin)
            waitForTag("copy-notice")
            waitForTag("draft-banner")

            val car = carsOf(store).single()
            assertEquals("8D0907551M-0002", car.name)
            assertEquals(EcuPlatform.ME7, car.family)
            assertEquals("unfiled", car.customerId)
            assertEquals(me7BinSha, ProjectStore.sha256(store.revisionBin(car.id, 0)))
            assertNotWritable(store.revisionBin(car.id, 0))
            assertContentEquals(userBytes, userBin.readBytes(), "the user's file is unchanged")
            assertEquals(userModified, userBin.lastModified(), "the user's file keeps its mtime")

            val draftBin = File(store.carDir(car.id), "draft/R1.bin")
            assertTrue(draftBin.isFile, "R1 is started")
            assertEquals(draftBin.absolutePath, car.workingBin, "the working BIN is the draft, never the user's file")
            assertNotEquals(userBin.absolutePath, car.workingBin)
            assertEquals(draftBin.absolutePath, projectFixture!!.openCar!!.workingBin)

            assertEquals("MxT copied 8D0907551M-0002.bin into this car as Rev. 0. Your file is unchanged.", text("copy-notice-text"))
            assertFalse(exists("quick-error-dialog"), "no question was asked")
            assertTrue(exists("draft-banner"), "Calibration is showing with the draft bar")

            waitForTag("tool-logs-label")
            assertTrue(text("tool-logs-label").startsWith("No logs in Rev. 0 yet"), text("tool-logs-label"))
            assertEquals("Import logs into Rev. 0…", text("tool-logs-import"))
            assertEquals("Open Logger", text("tool-logs-open-logger"))

            // One primary, amber-outlined action on the landing (Import logs); Open Logger is secondary and nothing is written to R1 yet, so Finish waits.
            assertTrue(chroma(outlineOf("tool-logs-import")) > 60, "Import logs is the amber-outlined primary action")
            assertTrue(chroma(outlineOf("tool-logs-open-logger")) < 60, "Open Logger is not a primary action")
            assertTrue(chroma(outlineOf("draft-finish")) < 60, "Finish Rev. 1 is not amber-outlined while R1 has nothing in it")
            val bannerTop = onNodeWithTag("draft-banner").fetchSemanticsNode().boundsInRoot.top
            val noticeTop = onNodeWithTag("copy-notice").fetchSemanticsNode().boundsInRoot.top
            assertTrue(bannerTop < noticeTop, "DraftBanner ($bannerTop) must sit at the very top above CopyNotice ($noticeTop)")
        }
    }

    @Test
    fun `the notice goes once - Got it, back and forth, and a restart keep it away and the draft stays the working BIN`() {
        val folder = userFolder()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, File(folder, me7Bin.name))
            waitForTag("copy-notice")
            click("copy-notice-dismiss")
            assertFalse(exists("copy-notice"))
            assertFalse(carsOf(store).single().copyNoticePending, "dismissal is recorded on the car")
            openSection("Revisions")
            openStep(CalibrationStepId.INJECTORS)
            assertFalse(exists("copy-notice"), "it does not come back after leaving Calibration")
        }

        val carId = carsOf(store).single().id
        val reopened = restart(root)
        app(chooser) {
            waitForTag("revisions-title")
            val car = reopened.cars.value.single()
            assertEquals(carId, projectFixture!!.openCar?.id, "the car is open again")
            assertFalse(car.copyNoticePending)
            val draftBin = File(reopened.carDir(carId), "draft/R1.bin")
            assertTrue(draftBin.isFile)
            assertEquals(draftBin.absolutePath, projectFixture!!.openCar!!.workingBin)
            openStep(CalibrationStepId.INJECTORS)
            assertFalse(exists("copy-notice"))
            waitForTag("draft-banner")
        }
    }

    @Test
    fun `a BIN MxT cannot place asks which ECU, and Cancel leaves no car and no Unfiled record`() {
        val dir = tempDir("mxt-user-folder")
        val blank = File(dir, "mystery.bin").apply { writeBytes(ByteArray(4096) { 0 }) }
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, blank)
            waitForTag("quick-family-dialog")
            for (module in EcuModules.all) assertTrue(exists("quick-family-${module.platform.name}"), "${module.platform} is offered")
            assertEnabled("quick-family-create", false)
            click("quick-family-cancel")
            assertFalse(exists("quick-family-dialog"))
            assertTrue(exists("customer-list"), "the picker is still showing")
        }
        assertTrue(carsOf(store).isEmpty())
        assertFalse(unfiledRecord(root).exists(), "nothing was written")
        assertEquals(0, File(root, "cars").listFiles().orEmpty().size)
        assertNull(store.lastCarId)
    }

    @Test
    fun `a BIN MxT cannot place, with the family chosen, makes the car in that family`() {
        val dir = tempDir("mxt-user-folder")
        val blank = File(dir, "mystery.bin").apply { writeBytes(ByteArray(4096) { 0 }) }
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, blank)
            waitForTag("quick-family-dialog")
            click("quick-family-ME7")
            click("quick-family-create")
            waitForTag("copy-notice")
            val car = carsOf(store).single()
            assertEquals("mystery", car.name)
            assertEquals(EcuPlatform.ME7, car.family)
            assertEquals("unfiled", car.customerId)
        }
    }

    @Test
    fun `MED9 BIN alone in its folder - made without a question, R0 a copy, Setup Required under the notice`() {
        val folder = userFolder(med9Bin, withXdf = false)
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, File(folder, med9Bin.name))
            waitForTag("copy-notice")
            val car = carsOf(store).single()
            assertEquals(EcuPlatform.MED9, car.family)
            assertEquals("MED9_STOCK", car.name)
            assertEquals(med9BinSha, ProjectStore.sha256(store.revisionBin(car.id, 0)))
            assertEquals("MxT copied MED9_STOCK.bin into this car as Rev. 0. Your file is unchanged.", text("copy-notice-text"))
            assertTrue(hasText("Setup Required"), "no definitions beside the BIN: the existing setup text")
        }
    }

    @Test
    fun `an unidentified BIN taken as MED17 asks the strategy, and Create waits for a concrete answer`() {
        val dir = tempDir("mxt-user-folder")
        val blank = File(dir, "mystery.bin").apply { writeBytes(ByteArray(4096) { 0 }) }
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, blank)
            waitForTag("quick-family-dialog")
            click("quick-family-MED17")
            click("quick-family-create")
            waitForTag("quick-strategy-dialog")
            assertEnabled("quick-strategy-create", false)
            click("strategy-AUTO")
            assertEnabled("quick-strategy-create", false)

            // Cancel leaves nothing behind.
            click("quick-strategy-cancel")
            assertFalse(exists("quick-strategy-dialog"))
            assertTrue(carsOf(store).isEmpty())
            assertFalse(unfiledRecord(root).exists())

            // The same file again: a concrete choice enables Create and is what the car keeps.
            openBin(chooser, blank)
            waitForTag("quick-family-dialog")
            click("quick-family-MED17")
            click("quick-family-create")
            waitForTag("quick-strategy-dialog")
            click("strategy-DS1")
            assertEnabled("quick-strategy-create", true)
            click("quick-strategy-create")
            waitForTag("copy-notice")
            val car = carsOf(store).single()
            assertEquals(EcuPlatform.MED17, car.family)
            assertEquals(ecu.api.CalibrationStrategy.DS1, car.setup.calibrationStrategy)
        }
    }
}
