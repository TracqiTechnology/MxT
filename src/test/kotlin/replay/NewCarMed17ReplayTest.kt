package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * New car on a MED17 404E stock BIN: nothing in the BIN names a part number and two profiles fit its
 * XDF, so MxT preselects neither; the user picks the profile, Setup shows the MED17 section, and a
 * KFMIOP edit is written to the working BIN while R0 stays the stock file.
 *
 * Expected bytes are [Med17KfmiopReplayTest]'s, derived by hand from the XDF: y[12] of "Opt eng tq y
 * nmot_w(1/min)" is at file offset 0x4FCD6, stock `F0 55` (22000 x 0.25 = 5500 rpm), 5000 rpm = `20 4E`.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
@Tag("replay")
class NewCarMed17ReplayTest : ProjectReplayTest() {

    private val offset = 0x4FCD6L
    private val stockBytes = byteArrayOf(0xF0.toByte(), 0x55)
    private val editedBytes = byteArrayOf(0x20, 0x4E)
    private val cell = "kfmiop-output-y_cell_0_12"

    @Test
    fun `MED17 404E - no profile is preselected, the user picks, Setup and a KFMIOP write into the draft work`() {
        val source = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdfSource = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val torqueName = RawXdf(xdfSource).med17TorqueTable("KFMIOP").name
        val folder = tempDir("mxt-user-folder")
        val bin = source.copyTo(File(folder, source.name))
        xdfSource.copyTo(File(folder, xdfSource.name))
        val stock = source.readBytes()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        lateinit var carId: String
        lateinit var draftBin: File

        app(chooser) {
            addCustomer("Customer B")
            click("customer-home-new-car")
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")

            assertText("new-car-family-chip", "MED17")
            onNodeWithText("Alpha", ignoreCase = true, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("Beta", ignoreCase = true, useUnmergedTree = true).assertDoesNotExist()
            assertText("new-car-definitions-line", "${xdfSource.name} found next to the BIN")
            assertEquals(2, (0..5).count { exists("new-car-profile-option-$it") }, "both fitting profiles are offered")
            assertText("new-car-profile-line", "2 profiles match \u2014 choose one")
            assertEnabled("new-car-create", false)   // not named, and no profile chosen

            typeInto("new-car-name", "Test car 404E")
            assertEnabled("new-car-create", false)   // still no profile
            click("new-car-profile-option-0")
            assertEnabled("new-car-create", true)
            click("new-car-create")
            waitForTag("revisions-title")

            val car = assertNotNull(projectFixture!!.openCar)
            draftBin = File(File(store.carDir(car.id), "draft"), "R1.bin")
            assertEquals(EcuPlatform.MED17, car.family)
            assertNull(car.partNumber, "no part number was found in the BIN")
            assertTrue(car.profileName!!.contains("MED17.1.62"), "the chosen profile is recorded: ${car.profileName}")
            assertContentEquals(stock, store.revisionBin(car.id, 0).readBytes(), "R0 is the stock file")
            assertNotWritable(store.revisionBin(car.id, 0))

            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.calibration.selectedMapAssignments()[CalibrationMapSlot.KFMIOP.storageKey]?.title == torqueName
            }
            assertEquals(xdfSource.name, text(setupFileNameTag("xdf")))

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitUntil(timeoutMillis = WAIT_MS) { exists(cell) && runCatching { text(cell) == "5500.00" }.getOrDefault(false) }
            click("draft-create")   // writes go only into a draft
            waitForTag("draft-banner")
            assertEquals(draftBin.absolutePath, projectFixture!!.openCar!!.workingBin, "the draft is the car's working BIN")
            waitUntil(timeoutMillis = WAIT_MS) { exists(cell) && runCatching { text(cell) == "5500.00" }.getOrDefault(false) }   // the maps reload from the draft
            editCell(cell, "5000")
            onNodeWithTag(cell).assertTextEquals("5000.00")
            clickPageWrite()
            onNodeWithText("Are you sure you want to write KFMIOP and KFMIRL to the binary?").assertExists()
            mainClock.autoAdvance = false   // keep the status text on screen long enough to read
            onNodeWithText("Yes").performClick()
            mainClock.advanceTimeByFrame()
            assertTrue(hasTextOnScreen("Written successfully"), "the status text after the write")
            mainClock.autoAdvance = true
            waitForIdle()
            carId = car.id

            assertContentEquals(editedBytes, readBinBytes(draftBin, offset, 2), "the draft's BIN has the edit")
            assertContentEquals(stock, bin.readBytes(), "the BIN the user picked is unchanged")
            assertContentEquals(stockBytes, readBinBytes(store.revisionBin(car.id, 0), offset, 2), "R0 still has the stock bytes")
            assertContentEquals(stock, store.revisionBin(car.id, 0).readBytes())
            waitForMap(torqueName) { _, m -> m.yAxis.getOrNull(12) == 5000.0 }
            waitForIdle()
            onNodeWithTag(cell).assertTextEquals("5000.00")
        }

        // Reopen: a new store on the same root; the car is open again, shows the written value, R0 is stock
        val restarted = restart(root)
        val reopened = assertNotNull(projectFixture!!.openCar, "the last open car is open after a restart")
        assertEquals(carId, reopened.id)
        assertEquals(EcuPlatform.MED17, projectFixture!!.controller.openEcuFamily.value)
        assertEquals(draftBin.absolutePath, projectFixture!!.controller.openBinFlow.value.absolutePath)
        projectFixture!!.awaitTables()
        assertTrue(torqueName == projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.first?.tableName, "the KFMIOP assignment after the restart")
        assertContentEquals(editedBytes, readBinBytes(draftBin, offset, 2), "the draft's BIN keeps the edit")
        app(chooser) {
            waitForMap(torqueName) { _, m -> m.yAxis.getOrNull(12) == 5000.0 }
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitUntil(timeoutMillis = WAIT_MS) { exists(cell) && runCatching { text(cell) == "5000.00" }.getOrDefault(false) }
        }
        assertContentEquals(stock, restarted.revisionBin(carId, 0).readBytes(), "R0 after the restart")
    }

    @Test
    fun `MED17 404E tuned BIN - the same detection, R0 is whatever the user picked`() {
        val tunedSource = PrivateTestData.file("example/med17/404E/ots/ots-stage-1.bin")
        val xdfSource = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val folder = tempDir("mxt-user-folder")
        val bin = tunedSource.copyTo(File(folder, tunedSource.name))
        xdfSource.copyTo(File(folder, xdfSource.name))
        val tuned = tunedSource.readBytes()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            addCustomer("Customer B")
            click("customer-home-new-car")
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")

            // the same outcome as for the stock BIN
            assertText("new-car-family-chip", "MED17")
            onNodeWithText("Alpha", ignoreCase = true, useUnmergedTree = true).assertDoesNotExist()
            onNodeWithText("Beta", ignoreCase = true, useUnmergedTree = true).assertDoesNotExist()
            assertText("new-car-definitions-line", "${xdfSource.name} found next to the BIN")
            assertEquals(2, (0..5).count { exists("new-car-profile-option-$it") }, "both fitting profiles are offered")
            assertText("new-car-profile-line", "2 profiles match \u2014 choose one")
            typeInto("new-car-name", "Test car 404E tuned")
            assertEnabled("new-car-create", false)   // no profile is preselected
            click("new-car-profile-option-0")
            click("new-car-create")
            waitForTag("revisions-title")

            val car = assertNotNull(projectFixture!!.openCar)
            assertEquals(EcuPlatform.MED17, car.family)
            assertContentEquals(tuned, store.revisionBin(car.id, 0).readBytes(), "R0 is the tuned file the user picked")
            assertNotWritable(store.revisionBin(car.id, 0))
            assertText("revision-detail-0", "${tunedSource.name} \u00b7 locked")
        }
    }
}
