package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.parser.bin.BinParser
import data.preferences.bin.BinFilePreferences
import data.project.CurrentProject
import data.project.ProjectStore
import data.project.draft.DraftCar
import data.project.draft.Drafts
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The draft workflow end to end, on the user's own files: New car (through the screen) -> Create draft
 * from R0 -> write the KFMIOP RPM breakpoint on Calibration -> status text, bytes of the DRAFT's BIN,
 * the app's re-parse, a restart and R0's bytes -> Finish R1 (named) -> Mark R1 flashed -> the next draft
 * starts from R1.
 *
 * Expected values are hand-derived from the XDFs and the BINs (never from MxT's parser or writer):
 *
 * 551M (8D0907551M-20190711.xdf, "KFMIOP" RPM axis at 0x12B04, 16 x u16 LSB first, factor 0.25),
 * `xxd -s 0x12b04 -l 32`, stock and tuned alike:
 *   e006 400b a00f 6013 c017 801b 401f 6027  e02e 0037 803e a046 204e 4056 c05d e065
 * element 12 (0x12B1C) = `20 4e` = 20000 = 5000 rpm; 5200 rpm = 20800 = `40 51`; 5300 rpm = 21200 = `d0 52`.
 * Neighbours 4520 and 5520 rpm keep the axis increasing.
 *
 * 404E (404E_normal.xdf, "Opt eng tq" RPM axis at 0x9CFCBE, file offset 0x4FCBE, same layout), stock and
 * OTS stage 1 alike, `xxd -s 0x4fcbe -l 32`:
 *   b80b 480d a00f 8813 7017 581b 401f 1027  e02e b036 803e 5046 f055 c05d 9065 606d
 * element 12 (0x4FCD6) = `f0 55` = 22000 = 5500 rpm; 5000 rpm = 20000 = `20 4e`; 5100 rpm = 20400 = `b0 4f`.
 * Neighbours 4500 and 6000 rpm keep the axis increasing.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class DraftFlowReplayTest : ProjectReplayTest() {

    private class Case(
        val label: String,
        val bin: () -> File,
        val xdf: () -> File,
        val profileOption: Int?,
        val tab: String,
        val writeLabel: String,
        val offset: Long,
        val stockBytes: ByteArray,
        val firstBytes: ByteArray,
        val firstText: String,
        val firstRpm: Double,
        val stockText: String,
        val secondBytes: ByteArray,
        val secondText: String,
        val sharedAxis: Boolean,
        val mapTitle: String,
    )

    private val cell = "kfmiop-output-y_cell_0_12"

    private fun me7(label: String, binName: String) = Case(
        label = label,
        bin = { File(PROJECT_ROOT, "example/me7/bin/$binName") },
        xdf = { File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf") },
        profileOption = null, tab = "KFMIOP", writeLabel = "KFMIOP", offset = 0x12B1C,
        stockBytes = byteArrayOf(0x20, 0x4E), firstBytes = byteArrayOf(0x40, 0x51), firstText = "5200", firstRpm = 5200.0,
        stockText = "5000.00", secondBytes = byteArrayOf(0xD0.toByte(), 0x52), secondText = "5300",
        sharedAxis = true, mapTitle = "KFMIOP",
    )

    private fun med17(label: String, binRel: String) = Case(
        label = label,
        bin = { PrivateTestData.file(binRel) },
        xdf = { PrivateTestData.file("example/med17/404E/404E_normal.xdf") },
        profileOption = 0, tab = "KFLMIOP", writeLabel = "KFLMIOP", offset = 0x4FCD6,
        stockBytes = byteArrayOf(0xF0.toByte(), 0x55), firstBytes = byteArrayOf(0x20, 0x4E), firstText = "5000", firstRpm = 5000.0,
        stockText = "5500.00", secondBytes = byteArrayOf(0xB0.toByte(), 0x4F), secondText = "5100",
        sharedAxis = false, mapTitle = "Opt eng tq",
    )

    private val me7Stock = me7("551M 0002 stock", "8D0907551M-0002.bin")
    private val me7Tuned = me7("551M 0002 tuned (5120)", "8D0907551M-002_5120-stock_map-nyet.bin")
    private val med17Stock = med17("404E stock", "example/med17/404E/MED17_1_62_STOCK.bin")
    private val med17Tuned = med17("404E OTS stage 1", "example/med17/404E/ots/ots-stage-1.bin")

    @Test fun `551M 0002 stock - create car, draft, write KFMIOP, reopen, finish, mark flashed, next draft`() = flow(me7Stock)

    @Test fun `551M 0002 tuned - create car, draft, write KFMIOP, reopen, finish, mark flashed, next draft`() = flow(me7Tuned)

    @Test @RequiresPrivateTestData
    fun `404E stock - create car, draft, write KFLMIOP, reopen, finish, mark flashed, next draft`() = flow(med17Stock)

    @Test @RequiresPrivateTestData
    fun `404E OTS stage 1 - create car, draft, write KFLMIOP, reopen, finish, mark flashed, next draft`() = flow(med17Tuned)

    @Test
    fun `551M - a write confirmed after Finish is refused and R1 keeps its bytes`() = lateWrite(me7Stock)

    @Test @RequiresPrivateTestData
    fun `404E - a write confirmed after Finish is refused and R1 keeps its bytes`() = lateWrite(med17Stock)

    // ── helpers ───────────────────────────────────────────────────────────

    private fun draftBin(store: ProjectStore, carId: String, n: Int) = File(File(store.carDir(carId), "draft"), "R$n.bin")

    /** The user's folder: the car's BIN with the XDF beside it, the way New car finds it. */
    private fun userFolder(case: Case): File {
        val dir = tempDir("mxt-user-folder")
        case.bin().copyTo(File(dir, case.bin().name))
        case.xdf().copyTo(File(dir, case.xdf().name))
        return File(dir, case.bin().name)
    }

    private fun SkikoComposeUiTest.openWriteTab(case: Case) {
        // Setup applies the car's profile: the maps are assigned before Calibration shows them
        openSection("Setup")
        waitUntil(timeoutMillis = WAIT_MS) { data.preferences.kfmiop.KfmiopPreferences.getSelectedMap() != null }
        openSection("Calibration")
        openTab(case.tab)
        waitUntil(timeoutMillis = WAIT_MS) { exists(cell) }
    }

    private fun SkikoComposeUiTest.waitForCell(textShown: String) {
        waitUntil(timeoutMillis = WAIT_MS) { exists(cell) && runCatching { text(cell) == textShown }.getOrDefault(false) }
    }

    private fun SkikoComposeUiTest.confirmWrite() {
        onNodeWithTag("write-confirm-yes").performClick()
    }

    private fun SkikoComposeUiTest.clickWrite(case: Case) {
        onNode(hasText("Write ${case.writeLabel} to R1") and hasClickAction()).performClick()
        waitForIdle()
    }

    private fun flow(case: Case) {
        val picked = userFolder(case)
        val fixture = case.bin()
        val fixtureBytes = fixture.readBytes()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        lateinit var carId: String

        app(chooser) {
            addCustomer("Customer B")
            val car = createCar(chooser, picked, "Draft car", case.profileOption)
            carId = car.id
            val r0 = store.revisionBin(car.id, 0)
            assertContentEquals(fixtureBytes, r0.readBytes(), "R0 is the picked file")

            // No draft yet: Calibration shows the target-less button and the reason
            openWriteTab(case)
            waitForCell(case.stockText)
            onNode(hasText("Write ${case.writeLabel}") and hasClickAction()).assertIsNotEnabled()
            assertEquals("Create a draft from R0 to write", text("write-target-reason"))

            // Create draft from R0 (the bar offers it on Calibration)
            click("draft-create")
            waitForTag("draft-banner")
            assertEquals("R1 DRAFT · From R0", text("draft-banner-summary"), "no log count is shown: nothing can be read")
            val draft = draftBin(store, car.id, 1)
            assertTrue(draft.isFile && draft.canWrite(), "the draft's BIN is a writable copy")
            assertContentEquals(fixtureBytes, draft.readBytes(), "the draft starts as a byte copy of R0")

            // Write the breakpoint into the draft
            waitForCell(case.stockText)
            editCell(cell, case.firstText)
            clickWrite(case)
            if (case.sharedAxis) {
                onNodeWithTag("shared-axis-warning").assertExists()
            }
            mainClock.autoAdvance = false   // keep "Written successfully" on screen long enough to read
            confirmWrite()
            mainClock.advanceTimeByFrame()
            assertTrue(hasTextOnScreen("Written successfully"), "(a) the status text after the write")
            mainClock.autoAdvance = true
            waitForIdle()

            // (b) bytes of the draft, at the hand-derived address; R0 untouched
            assertContentEquals(case.firstBytes, readBinBytes(draft, case.offset, 2), "(b) the draft's bytes after the write")
            assertContentEquals(case.stockBytes, readBinBytes(r0, case.offset, 2), "R0 keeps the stock bytes")
            assertContentEquals(fixtureBytes, r0.readBytes(), "(e) R0 is the picked file's bytes")
            // (c) the app's re-parse is from the draft's file
            waitForMap(case.mapTitle) { _, m -> m.yAxis.getOrNull(12) == case.firstRpm }
            assertEquals(draft.canonicalFile, ReplayHarness.mapSource()?.value?.canonicalFile, "(c) the re-parse read the draft")
            waitForIdle()
            onNodeWithTag(cell).assertTextEquals("%.2f".format(case.firstRpm))
        }

        // (d) reopen: a new store on the same root; the draft is open and shows the written value
        val restarted = restart(root)
        assertEquals(carId, assertNotNull(CurrentProject.car.value, "the car is open after a restart").id)
        val draft = draftBin(restarted, carId, 1)
        assertEquals(draft.canonicalFile, BinFilePreferences.getStoredFile().canonicalFile, "the draft is the open BIN again")
        app(chooser) {
            openWriteTab(case)
            waitForCell("%.2f".format(case.firstRpm))
            assertEquals("R1 DRAFT · From R0", text("draft-banner-summary"))
        }
        val r0 = restarted.revisionBin(carId, 0)
        assertContentEquals(fixtureBytes, r0.readBytes(), "(e) R0 after the restart")
        val draftBytes = draft.readBytes()

        app(chooser) {
            openWriteTab(case)
            waitForCell("%.2f".format(case.firstRpm))

            // Finish R1: named
            click("draft-finish")
            waitForTag("draft-finish-name")
            onNodeWithTag("draft-finish-confirm").assertIsNotEnabled()   // a blank name is refused
            typeInto("draft-finish-name", "Stage 1 tune")
            click("draft-finish-confirm")
            waitUntil(timeoutMillis = WAIT_MS) { !exists("draft-banner") }
            val r1 = restarted.revisionBin(carId, 1)
            assertContentEquals(draftBytes, r1.readBytes(), "R1 is the draft's bytes")
            assertFalse(File(restarted.carDir(carId), "draft").exists(), "no draft remains")
            val revision = CurrentProject.car.value!!.revisions.single { it.number == 1 }
            assertEquals("Stage 1 tune", revision.name)
            assertEquals(0, revision.parent)
            assertFalse(revision.onTheCar)

            // Finished: view-only, the button names what to do
            waitUntil(timeoutMillis = WAIT_MS) { runCatching { text("write-target-reason") }.getOrNull() == "Create a draft from R1 to write" }
            onNode(hasText("Write ${case.writeLabel}") and hasClickAction()).assertIsNotEnabled()
            assertContentEquals(fixtureBytes, r0.readBytes(), "(e) R0 after Finish")

            // Mark R1 flashed: it is on the car
            click("draft-mark-flashed")
            waitUntil(timeoutMillis = WAIT_MS) { CurrentProject.car.value!!.revisions.single { it.number == 1 }.onTheCar }
            assertNotNull(CurrentProject.car.value!!.revisions.single { it.number == 1 }.flashedOn)

            // The next draft starts from R1
            waitForTag("draft-create")
            click("draft-create")
            waitForTag("draft-banner")
            assertEquals("R2 DRAFT · From R1", text("draft-banner-summary"))
            assertContentEquals(r1.readBytes(), draftBin(restarted, carId, 2).readBytes(), "R2 starts as R1's bytes")
            assertContentEquals(draftBytes, r1.readBytes(), "R1 keeps the bytes it was finished with")
            assertContentEquals(fixtureBytes, r0.readBytes(), "(e) R0 at the end")
        }
    }

    /** The write dialog is open when R1 is finished: confirming it must refuse, and R1 must not change. */
    private fun lateWrite(case: Case) {
        val picked = userFolder(case)
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Customer B")
            val car = createCar(chooser, picked, "Late car", case.profileOption)
            openWriteTab(case)
            click("draft-create")
            waitForTag("draft-banner")
            waitForCell(case.stockText)
            editCell(cell, case.firstText)
            clickWrite(case)
            // The dialog is open; the draft is finished behind it
            val finished = Drafts.finish(DraftCar(car.id, store.carDir(car.id)), "Early")
            assertEquals(1, finished.number)
            val r1 = store.revisionBin(car.id, 1)
            val r1Before = r1.readBytes()
            confirmWrite()
            waitForIdle()
            assertContentEquals(r1Before, r1.readBytes(), "R1 keeps its bytes")
            assertContentEquals(case.stockBytes, readBinBytes(r1, case.offset, 2), "the late write did not reach R1")
            assertContentEquals(case.stockBytes, readBinBytes(store.revisionBin(car.id, 0), case.offset, 2), "nor R0")
            assertTrue(
                hasTextOnScreen("Create a draft from R1 to write"),
                "the refusal says why: a draft from R1 is needed",
            )
        }
    }
}
