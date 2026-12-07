package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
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
import replay.ClosedOpenLoopW8.openMlhfmTab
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

    /**
     * MED9 (1K090711S.xdf, "Optimal Engine Torque (KFMIOP)", RPM axis at 0x1CD672, 16 x u16 MSB first,
     * factor 0.25), `xxd -s 0x1cd672 -l 32 example/med9/MED9_STOCK.bin`:
     *   07d0 0af0 0c80 0fa0 1360 17c0 1f40 2760  2ee0 3700 3e80 46a0 4e20 5640 5dc0 65e0
     * element 12 (0x1CD68A) = `4e 20` = 20000 = 5000 rpm; 5200 rpm = 20800 = `51 40`; 5300 rpm = 21200 = `52 d0`.
     * Neighbours 4520 (`46 a0`) and 5520 rpm (`56 40`) keep the axis increasing.
     */
    private fun med9() = Case(
        label = "MED9 stock",
        bin = { File(PROJECT_ROOT, "example/med9/MED9_STOCK.bin") },
        xdf = { File(PROJECT_ROOT, "example/med9/1K090711S.xdf") },
        profileOption = null, tab = "KFMIOP", writeLabel = "KFMIOP", offset = 0x1CD68A,
        stockBytes = byteArrayOf(0x4E, 0x20), firstBytes = byteArrayOf(0x51, 0x40), firstText = "5200", firstRpm = 5200.0,
        stockText = "5000.00", secondBytes = byteArrayOf(0x52, 0xD0.toByte()), secondText = "5300",
        sharedAxis = false, mapTitle = "Optimal Engine Torque (KFMIOP)",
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

    @Test fun `MED9 stock - create car, draft, write KFMIOP, reopen, finish, mark flashed, next draft`() = flow(med9())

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
            // the RPM axis is the map's y axis in the 551M and 404E definitions, its x axis in the MED9 one
            waitForMap(case.mapTitle) { _, m -> m.yAxis.getOrNull(12) == case.firstRpm || m.xAxis.getOrNull(12) == case.firstRpm }
            assertEquals(draft.canonicalFile, ReplayHarness.mapSource()?.value?.canonicalFile, "(c) the re-parse read the draft")
            waitForIdle()
            onNodeWithTag(cell).assertTextEquals("%.2f".format(case.firstRpm))
        }

        reopenFinishFlash(
            root, carId, chooser, fixtureBytes,
            showWritten = { openWriteTab(case); waitForCell("%.2f".format(case.firstRpm)) },
            assertViewOnly = {
                waitUntil(timeoutMillis = WAIT_MS) { runCatching { text("write-target-reason") }.getOrNull() == "Create a draft from R1 to write" }
                onNode(hasText("Write ${case.writeLabel}") and hasClickAction()).assertIsNotEnabled()
            },
        )
    }

    /**
     * Restart on the same store root: the draft is open again and [showWritten] shows what was written,
     * R0 is the picked file's bytes; then Finish R1 (named), Mark R1 flashed and the next draft from R1.
     */
    private fun reopenFinishFlash(
        root: File, carId: String, chooser: FakeFileChooser, fixtureBytes: ByteArray,
        showWritten: SkikoComposeUiTest.() -> Unit,
        assertViewOnly: SkikoComposeUiTest.() -> Unit,
    ) {
        // (d) reopen: a new store on the same root; the draft is open and shows the written value
        val restarted = restart(root)
        assertEquals(carId, assertNotNull(CurrentProject.car.value, "the car is open after a restart").id)
        val draft = draftBin(restarted, carId, 1)
        assertEquals(draft.canonicalFile, BinFilePreferences.getStoredFile().canonicalFile, "the draft is the open BIN again")
        app(chooser) {
            showWritten()
            assertEquals("R1 DRAFT · From R0", text("draft-banner-summary"))
        }
        val r0 = restarted.revisionBin(carId, 0)
        assertContentEquals(fixtureBytes, r0.readBytes(), "(e) R0 after the restart")
        val draftBytes = draft.readBytes()

        app(chooser) {
            showWritten()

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
            assertViewOnly()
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

    /**
     * Motronic M3.8.3 (06A906018CG): its definition has MLHFM and MLOFS only, so the fuel write is the Closed
     * Loop MLHFM correction. Expected words are [ClosedOpenLoopW8.CLOSED_WRITE]'s, derived there with no MxT
     * code: 256 x u16 LSB first at 0x7554, rows 31..87 rewritten, every other row keeps its stock word
     * (`xxd -s 0x7554 -l 512 example/motronic/06A906018CG.bin`); kg/h = 0.125 x word - 200.
     */
    @Test
    fun `Motronic - create car, draft, write MLHFM from closed loop, reopen, finish, mark flashed, next draft`() {
        val source = File(PROJECT_ROOT, ClosedOpenLoopW8.MOTRONIC_BIN)
        val xdf = File(PROJECT_ROOT, ClosedOpenLoopW8.MOTRONIC_XDF)
        val dir = tempDir("mxt-user-folder")
        source.copyTo(File(dir, source.name))
        xdf.copyTo(File(dir, xdf.name))
        val picked = File(dir, source.name)
        val fixtureBytes = source.readBytes()
        val logDir = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG).parentFile
        fun word(image: ByteArray, row: Int): Int {
            val at = ClosedOpenLoopW8.MLHFM + 2 * row
            return (image[at].toInt() and 0xFF) or ((image[at + 1].toInt() and 0xFF) shl 8)
        }
        val write = ClosedOpenLoopW8.CLOSED_WRITE
        val expected = List(ClosedOpenLoopW8.ROWS) { row -> write.words.getOrNull(row - write.firstRow) ?: word(fixtureBytes, row) }
        val kgh = { w: Int -> 0.125 * w - 200.0 }
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        lateinit var carId: String

        fun SkikoComposeUiTest.openClosedLoop() {
            // The profile the user applies on the Configuration screen (no profile fits this BIN at New car);
            // the car records what it sets, as it does after a restart
            val stream = data.profile.ProfileManager::class.java.getResourceAsStream(ClosedOpenLoopW8.MOTRONIC_PROFILE)
                ?: error("Profile not found: ${ClosedOpenLoopW8.MOTRONIC_PROFILE}")
            data.profile.ProfileManager.applyProfile(
                kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    .decodeFromString(data.profile.ConfigurationProfile.serializer(), stream.bufferedReader().readText())
            )
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) { data.preferences.mlhfm.MlhfmPreferences.getSelectedMap() != null }
            openSection("Calibration")
            openTab("Closed Loop")
        }

        app(chooser) {
            addCustomer("Customer B")
            // Nothing in a Motronic BIN names its family: the user says so on the detection card
            click("customer-home-new-car")
            chooser.queueOpen(picked)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            assertTrue(exists("new-car-no-family"), "the family of this BIN is not detected")
            if (!exists("new-car-family-MOTRONIC")) click("new-car-change")
            click("new-car-family-MOTRONIC")
            waitForTag("new-car-name")
            if (exists("new-car-profile-none")) click("new-car-profile-none")   // no profile fits this family's BIN
            typeInto("new-car-name", "Motronic car")
            click("new-car-create")
            waitForTag("revisions-title")
            val car = assertNotNull(CurrentProject.car.value, "no car is open after Create car")
            carId = car.id
            val r0 = store.revisionBin(car.id, 0)
            openClosedLoop()
            click("draft-create")
            waitForTag("draft-banner")
            assertEquals("R1 DRAFT · From R0", text("draft-banner-summary"))
            val draft = draftBin(store, car.id, 1)
            assertContentEquals(fixtureBytes, draft.readBytes(), "the draft starts as a byte copy of R0")

            chooser.queueOpen(logDir)
            click("cl-load-logs")
            openMlhfmTab("cl-tab-1")
            waitUntil(timeoutMillis = WAIT_MS) { runCatching { onNodeWithTag("cl-mlhfm-write").assertIsEnabled() }.isSuccess }
            click("cl-mlhfm-write")
            mainClock.autoAdvance = false
            onNodeWithTag("cl-write-confirm-yes").performClick()
            mainClock.advanceTimeByFrame()
            assertTrue(hasTextOnScreen("Written successfully"), "(a) the status text after the write")
            mainClock.autoAdvance = true
            waitForIdle()

            val written = draft.readBytes()
            assertEquals(expected, List(ClosedOpenLoopW8.ROWS) { word(written, it) }, "(b) the 256 MLHFM words of the draft")
            val outside = ReplayOracles.changedOffsets(fixtureBytes, written)
                .filter { it !in ClosedOpenLoopW8.MLHFM until ClosedOpenLoopW8.MLHFM + 2 * ClosedOpenLoopW8.ROWS }
            assertTrue(outside.isEmpty(), "the write changed ${outside.size} bytes outside MLHFM")
            assertContentEquals(fixtureBytes, r0.readBytes(), "(e) R0 is the picked file's bytes")
            // (c) the app's re-parse is from the draft's file
            waitForMap("MLHFM") { _, m -> m.zAxis[46][0] == kgh(expected[46]) }
            assertEquals(draft.canonicalFile, ReplayHarness.mapSource()?.value?.canonicalFile, "(c) the re-parse read the draft")
        }

        reopenFinishFlash(
            root, carId, chooser, fixtureBytes,
            showWritten = {
                openClosedLoop()
                waitForMap("MLHFM") { _, m -> m.zAxis[46][0] == kgh(expected[46]) }
            },
            assertViewOnly = {
                waitUntil(timeoutMillis = WAIT_MS) { hasTextOnScreen("Create a draft from R1 to write") }
                // no logs are loaded after the restart, so the write button is not offered at all; if it is, it is off
                if (exists("cl-mlhfm-write")) onNodeWithTag("cl-mlhfm-write").assertIsNotEnabled()
            },
        )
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
