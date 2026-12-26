package replay

import androidx.compose.ui.test.hasText
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * New car, then a write, a restart and an import, on the 551M 0002 BIN the user picks.
 *
 * Expected values are not MxT's own: the part number `8D0907551M` is in the BIN's bytes (`strings`) and
 * in the committed MBox profile's `ecuPartNumbers`; the XDF sits beside the BIN under that file name;
 * the KFMIOP cell is [Me7KfmiopReplayTest]'s (5000 -> 5200 rpm = 20800 = `40 51` at 0x12B1C, stock `20 4E`).
 * R0 must equal the picked file's bytes, which are read from the committed fixture, not from MxT.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class NewCarReplayTest : ProjectReplayTest() {

    private val me7Bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
    private val me7Tuned = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")

    private val editedOffset = 0x12B1CL
    private val stockBytes = byteArrayOf(0x20, 0x4E)
    private val editedBytes = byteArrayOf(0x40, 0x51)
    private val cell = "kfmiop-output-y_cell_0_12"

    /** The user's own folder: the BIN with the XDF beside it. */
    private fun userFolder(withXdf: Boolean = true, extraXdf: File? = null): File {
        val dir = tempDir("mxt-user-folder")
        assertTrue(me7Bin.isFile, "fixture missing: ${me7Bin.path}")
        me7Bin.copyTo(File(dir, me7Bin.name))
        if (withXdf) me7Xdf.copyTo(File(dir, me7Xdf.name))
        extraXdf?.copyTo(File(dir, extraXdf.name))
        return dir
    }

    @Test
    fun `new car from the 551M BIN - detection, R0, the write lands in the draft's BIN, restart keeps the car`() {
        val folder = userFolder()
        val bin = File(folder, me7Bin.name)
        val sourceBytes = me7Bin.readBytes()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        lateinit var carId: String
        lateinit var draftBin: File
        app(chooser) {
            // Choose customer: nothing yet
            assertEquals("No customers yet.", text("customer-empty"))
            addCustomer("Customer B")

            // New car: choose the BIN, MxT detects
            click("customer-home-new-car")
            assertEquals("Start from the stock BIN. MxT copies it in and never changes it.", text("new-car-lead"))
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            assertText("new-car-file-name", "8D0907551M-0002.bin")
            assertText("new-car-family-chip", "ME7")
            assertFalse(exists("new-car-tier-chip"), "ME7 is Stable: no tier chip")
            assertText(
                "new-car-profile-line",
                "Audi B5 S4 2.7T — MBox profile, with 8D0907551M-20190711.xdf found next to the BIN",
            )
            assertEquals("It will show under ME7 for Customer B.", text("new-car-note"))

            // Create stays disabled until the car has a name
            assertEnabled("new-car-create", false)
            typeInto("new-car-name", "Test car 551M")
            assertEnabled("new-car-create", true)
            click("new-car-create")
            waitForTag("revisions-title")

            val car = assertNotNull(projectFixture!!.openCar)
            carId = car.id
            draftBin = File(File(store.carDir(car.id), "draft"), "R1.bin")
            assertEquals(EcuPlatform.ME7, car.family)
            assertEquals(bin.absolutePath, car.workingBin)
            assertEquals(File(folder, me7Xdf.name).absolutePath, car.definitions.xdf)
            assertEquals("Audi B5 S4 2.7T — MBox", car.profileName)
            assertEquals("8D0907551M", car.partNumber)

            // The rail: the ME7 kicker, the car; Revisions: R0 Stock, locked
            assertText("rail-family-ME7", "ME7")
            assertText("rail-car-${car.id}", "Test car 551M")
            assertText("revisions-title", "Test car 551M")
            assertText("revision-name-0", "Stock")
            assertText("revision-detail-0", "8D0907551M-0002.bin · locked")
            assertEquals("Customer B · ME7 (Bosch ME7.x) · 8D0907551M-20190711.xdf", text("revisions-sub"))

            // R0 is a read-only copy of the picked file
            val r0 = store.revisionBin(car.id, 0)
            assertContentEquals(sourceBytes, r0.readBytes(), "R0 equals the picked BIN")
            assertNotWritable(r0)

            // Setup applies the car's profile; the maps are assigned
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
            // ... and the car record follows
            assertTrue(projectFixture!!.openCar!!.setup.maps.values.any { it.title == "KFMIOP" }, "the car records the KFMIOP assignment")

            // Calibration > KFMIOP: the write goes to the draft's BIN (the working BIN once the draft is created)
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag(cell)
            click("draft-create")
            waitForTag("draft-banner")
            assertEquals(draftBin.absolutePath, projectFixture!!.openCar!!.workingBin, "the draft is the car's working BIN")
            waitUntil(timeoutMillis = WAIT_MS) { runCatching { text(cell) == "5000.00" }.getOrDefault(false) }
            // The profile's targets, entered: a stored target alone does not put KFMIOP in the write.
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("2550")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("1900")
            editCell(cell, "5200")
            onNodeWithTag(cell).assertTextEquals("5200.00")
            clickPageWrite()
            // 100 % torque stood for 212.93 % load and now for 244.21 %, rl of 2550 mbar: x 0.872, and 600 Nm / 0.872 = 688.
            // The page's one write names every map that goes with KFMIOP: the timing maps and the monitor's copy too.
            val question = "Are you sure you want to write KFMIOP, KFMIRL, KFMDS, KFMRES, KFMRESK, KFDMDARO, KFDMDADP, MDNORM, " +
                "KFMI_UM, KFZWOP, KFZWOP2, KFZW and KFZW2 to the binary? Written with it: KFMDS, KFMRES, KFMRESK, KFDMDARO and " +
                "KFDMDADP × 0.872, MDNORM 600 → 690 Nm. KFMI_UM (50 cell(s)) updates with KFMIOP."
            val asked = with(TunerSession404e) { allTexts() }
            assertTrue(question in asked, "the question: ${asked.filter { "to the binary" in it }}")
            assertEquals(
                listOf("KFDZK", "KFMDS", "KFSWKFZK", "KFZW2", "KFZWMS", "KFZWOP", "KFZWOP2"),
                with(TunerSession404e) { listedSharers() }.map { it.substringBefore(" (z 0x") }.sorted(),
                "the maps the question lists as resampled"
            )
            val warning = with(TunerSession404e) { textUnder("shared-axis-warning") }
            assertTrue("resampled onto the new breakpoints" in warning, warning)
            mainClock.autoAdvance = false   // keep "Written successfully" on screen long enough to read
            onNodeWithText("Write anyway").performClick()
            mainClock.advanceTimeByFrame()
            assertTrue(hasTextOnScreen("Written successfully"), "the status text after the write")
            mainClock.autoAdvance = true
            waitForIdle()

            // bytes on disk: the working BIN has the edit, R0 does not
            assertContentEquals(editedBytes, readBinBytes(draftBin, editedOffset, 2), "the draft's BIN after the write")
            assertContentEquals(sourceBytes, bin.readBytes(), "the BIN the user picked is unchanged")
            assertContentEquals(sourceBytes, r0.readBytes(), "R0 is unchanged by the write")
            assertContentEquals(stockBytes, readBinBytes(r0, editedOffset, 2), "R0 still has the stock bytes")
            // the app's re-parse and what the screen shows
            waitForMap("KFMIOP") { _, m -> m.yAxis.getOrNull(12) == 5200.0 }
            waitForIdle()
            onNodeWithTag(cell).assertTextEquals("5200.00")
        }

        // Restart: a new store on the same root; the car is open again with its files and assignments
        val restarted = restart(root)
        val car = assertNotNull(projectFixture!!.openCar, "the last open car is open after a restart")
        assertEquals(carId, car.id)
        assertEquals(EcuPlatform.ME7, car.family)
        assertEquals(EcuPlatform.ME7, projectFixture!!.controller.openEcuFamily.value)
        assertEquals(1, restarted.customers.value.size, "no second customer is made on restart")
        assertEquals(draftBin.absolutePath, projectFixture!!.controller.openBinFlow.value.absolutePath)
        assertEquals(File(folder, me7Xdf.name).absolutePath, projectFixture!!.workspace.state.value.xdfFile.absolutePath)
        projectFixture!!.awaitTables()
        assertEquals("KFMIOP", projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.first?.tableName, "the KFMIOP assignment after the restart")
        app(chooser) {
            assertText("revisions-title", "Test car 551M")
            assertText("rail-car-$carId", "Test car 551M")
            waitForMap("KFMIOP") { _, m -> m.yAxis.getOrNull(12) == 5200.0 }   // the draft's BIN as written
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitUntil(timeoutMillis = WAIT_MS) { exists(cell) && runCatching { text(cell) == "5200.00" }.getOrDefault(false) }
            assertContentEquals(sourceBytes, restarted.revisionBin(carId, 0).readBytes(), "R0 after the restart")
        }
    }

    @Test
    fun `a BIN alone in its folder - no definitions found, the car's next step is Add an XDF`() {
        val folder = userFolder(withXdf = false)
        firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Customer B")
            click("customer-home-new-car")
            chooser.queueOpen(File(folder, me7Bin.name))
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            assertText("new-car-definitions-line", "No definitions found next to the BIN")
            typeInto("new-car-name", "Bare car")
            click("new-car-create")
            waitForTag("revisions-title")
            val car = projectFixture!!.openCar!!
            assertNull(car.definitions.xdf)
            click("rail-all-cars")
            assertText("car-card-next-${car.id}", "Add an XDF")
            assertText("car-card-meta-${car.id}", "Stock BIN only")
        }
    }

    @Test
    fun `two XDFs beside the BIN - neither is picked for the user`() {
        val folder = userFolder(extraXdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"))
        firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Customer B")
            click("customer-home-new-car")
            chooser.queueOpen(File(folder, me7Bin.name))
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            assertText("new-car-definitions-line", "2 XDFs next to the BIN: pick one under Change")
            assertText("new-car-profile-line", "Audi B5 S4 2.7T — MBox profile")
            typeInto("new-car-name", "Two XDF car")
            click("new-car-create")
            waitForTag("revisions-title")
            assertNull(projectFixture!!.openCar!!.definitions.xdf, "no XDF was picked silently")
        }
    }

    @Test
    fun `a change of the family is the user's - none is preselected when none is detected`() {
        val dir = tempDir("mxt-user-folder")
        val unknown = File(dir, "unknown.bin").also { it.writeBytes(ByteArray(4096) { 0x11 }) }
        firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Customer B")
            click("customer-home-new-car")
            chooser.queueOpen(unknown)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            assertText("new-car-no-family", "ECU family not detected")
            typeInto("new-car-name", "Unknown ECU")
            assertEnabled("new-car-create", false)
            click("new-car-family-ME7")
            assertEnabled("new-car-create", false)    // the profile still has to be chosen, or "No profile"
            click("new-car-profile-none")
            assertEnabled("new-car-create", true)
            click("new-car-create")
            waitForTag("revisions-title")
            val car = projectFixture!!.openCar!!
            assertEquals(EcuPlatform.ME7, car.family)
            assertEquals(data.project.Car.NO_PROFILE, car.profileName)
            assertNull(car.partNumber)
        }
    }

    @Test
    fun `import BIN - a new revision from the newest, flashed date validated, one revision on the car, persisted`() {
        val folder = userFolder()
        val tunedCopy = File(tempDir("mxt-user-folder"), me7Tuned.name).also { me7Tuned.copyTo(it) }
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        val sourceBytes = me7Bin.readBytes()
        val tunedBytes = me7Tuned.readBytes()

        lateinit var carId: String
        app(chooser) {
            addCustomer("Customer B")
            carId = createCar(chooser, File(folder, me7Bin.name), "Test car 551M").id

            // An invalid date is refused with a message, and nothing is imported
            chooser.queueOpen(tunedCopy)
            click("revisions-import")
            waitForTag("import-name")
            typeInto("import-name", "Test import")
            typeInto("import-flashed", "2026-13-40")
            click("import-confirm")
            assertTrue(exists("import-error"), "a message for the invalid date")
            assertTrue(text("import-error").contains("2026-13-40"), "the message names the date: ${text("import-error")}")
            assertEquals(1, store.cars.value.single().revisions.size, "an invalid date imports nothing")

            // A valid date, "On the car"
            typeInto("import-flashed", "2026-01-02")
            click("import-on-the-car")
            click("import-confirm")
            waitForTag("revision-row-1")

            val car = store.cars.value.single()
            val r1 = car.revisions.first { it.number == 1 }
            assertEquals(0, r1.parent)
            assertEquals("Test import", r1.name)
            assertEquals("2026-01-02", r1.flashedOn)
            assertTrue(r1.onTheCar)
            assertContentEquals(tunedBytes, store.revisionBin(carId, 1).readBytes(), "R1 equals the imported file")
            assertContentEquals(sourceBytes, store.revisionBin(carId, 0).readBytes(), "R0 is unchanged")
            assertText("revision-detail-1", "From Rev. 0 · flashed 2026-01-02")
            assertText("revision-name-1", "Test import")
            assertTrue(exists("revision-on-car-1"), "R1 shows as the revision on the car")
            assertFalse(exists("revision-on-car-0"))
            onNodeWithTag("revision-number-1").assert(onTheCarMatcher(true))
            onNodeWithTag("revision-number-0").assert(onTheCarMatcher(false))

            // Newest first
            val rows = (0..1).map { onNodeWithTag("revision-row-$it").fetchSemanticsNode().boundsInRoot.top }
            assertTrue(rows[1] < rows[0], "R1 is listed above R0")

            // Mark on the car on R0 moves the flag
            click("revision-mark-0")
            assertEquals(listOf(0), store.cars.value.single().revisions.filter { it.onTheCar }.map { it.number })
            assertTrue(exists("revision-on-car-0"))
            assertFalse(exists("revision-on-car-1"))
        }

        // Everything persists across a restart
        val restarted = restart(root)
        val reloaded = restarted.cars.value.single()
        assertEquals(listOf(0, 1), reloaded.revisions.map { it.number })
        assertEquals(listOf(0), reloaded.revisions.filter { it.onTheCar }.map { it.number })
        assertEquals("2026-01-02", reloaded.revisions[1].flashedOn)
        assertContentEquals(tunedBytes, restarted.revisionBin(carId, 1).readBytes())
        app(chooser) {
            assertText("revision-detail-1", "From Rev. 0 · flashed 2026-01-02")
            assertTrue(exists("revision-on-car-0"))
        }
    }

    private fun onTheCarMatcher(expected: Boolean) = SemanticsMatcher("on the car = $expected") {
        (it.config.getOrNull(SemanticsProperties.StateDescription) == "On the car") == expected
    }
}
