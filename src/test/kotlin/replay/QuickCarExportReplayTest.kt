package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.project.ProjectStore
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "Export R<n>…" on the draft bar and on a revision row. The KFMIOP cell is [NewCarReplayTest]'s (5000 -> 5200
 * rpm = 20800 = `40 51` at 0x12B1C, stock `20 4E`).
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class QuickCarExportReplayTest : QuickCarBase() {

    private val editedOffset = 0x12B1CL
    private val editedBytes = byteArrayOf(0x40, 0x51)
    private val cell = "kfmiop-output-y_cell_0_12"

    @Test
    fun `export R1 from the draft bar - the bytes equal the draft with the edit, the folder is remembered`() {
        val folder = userFolder()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        val exportDir = tempDir("mxt-export")
        val target = File(exportDir, "my copy.bin")

        app(chooser) {
            openBin(chooser, File(folder, me7Bin.name))
            waitForTag("copy-notice")
            val car = carsOf(store).single()

            // one cell edited through the screen, written to the draft
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag(cell)
            waitUntil(timeoutMillis = WAIT_MS) { runCatching { text(cell) == "5000.00" }.getOrDefault(false) }
            editCell(cell, "5200")
            onNodeWithTag(cell).assertTextEquals("5200.00")
            onNodeWithText("Write KFMIOP + KFMIRL to Rev. 1").performClick()
            waitForIdle()
            onNodeWithText("Write anyway").performClick()
            val draftBin = File(store.carDir(car.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { readBinBytes(draftBin, editedOffset, 2).contentEquals(editedBytes) }
            val draftBytes = draftBin.readBytes()

            chooser.queueSave(target)
            click("draft-export")
            waitUntil(timeoutMillis = WAIT_MS) { exists("export-status") }

            assertEquals("8D0907551M-0002 R1.bin", chooser.saveSuggestions.last())
            assertContentEquals(draftBytes, target.readBytes(), "the export is the draft's bytes")
            assertContentEquals(editedBytes, readBinBytes(target, editedOffset, 2), "and carries the edit")
            assertContentEquals(draftBytes, draftBin.readBytes(), "the draft is unchanged")
            assertEquals(exportDir.absolutePath, projectFixture!!.uiPrefs.lastDirectory("export_bin"))
            assertTrue(text("export-status").contains("Exported Rev. 1"), text("export-status"))
        }
    }

    @Test
    fun `exporting the edited draft over the user's own BIN is refused and the user's file is unchanged`() {
        val folder = userFolder()
        val userBin = File(folder, me7Bin.name)
        val userBytes = userBin.readBytes()
        val userModified = userBin.lastModified()
        val store = firstStart()
        val chooser = FakeFileChooser()

        app(chooser, paint = true) {
            openBin(chooser, userBin)
            waitForTag("copy-notice")
            val car = carsOf(store).single()
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag(cell)
            waitUntil(timeoutMillis = WAIT_MS) { runCatching { text(cell) == "5000.00" }.getOrDefault(false) }
            editCell(cell, "5200")
            onNodeWithText("Write KFMIOP + KFMIRL to Rev. 1").performClick()
            waitForIdle()
            onNodeWithText("Write anyway").performClick()
            val draftBin = File(store.carDir(car.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { readBinBytes(draftBin, editedOffset, 2).contentEquals(editedBytes) }
            assertTrue(chroma(outlineOf("draft-finish")) > 60, "with R1 written to, Finish Rev. 1 is the amber-outlined primary action")

            chooser.queueSave(userBin)
            click("draft-export")
            waitUntil(timeoutMillis = WAIT_MS) { exists("export-status") }

            assertTrue(text("export-status").contains("never writes to your own files"), text("export-status"))
            assertContentEquals(userBytes, userBin.readBytes(), "the user's BIN still has its own bytes")
            assertEquals(userModified, userBin.lastModified())
            assertEquals("", projectFixture!!.uiPrefs.lastDirectory("export_bin"), "no folder is remembered for a refused export")
        }
    }

    @Test
    fun `export R0 from its row - the fixture's hash, R0 still read-only`() {
        val folder = userFolder()
        val store = firstStart()
        val chooser = FakeFileChooser()
        val target = File(tempDir("mxt-export"), "stock.bin")

        app(chooser) {
            openBin(chooser, File(folder, me7Bin.name))
            waitForTag("copy-notice")
            val car = carsOf(store).single()
            openSection("Revisions")
            waitForTag("revision-export-0")
            chooser.queueSave(target)
            click("revision-export-0")
            waitUntil(timeoutMillis = WAIT_MS) { exists("export-status") }

            assertEquals(me7BinSha, ProjectStore.sha256(target))
            assertEquals(me7BinSha, ProjectStore.sha256(store.revisionBin(car.id, 0)))
            assertNotWritable(store.revisionBin(car.id, 0))
            assertEquals("8D0907551M-0002 R0.bin", chooser.saveSuggestions.last())
        }
    }

    @Test
    fun `a target inside the project store is refused - R0 is unchanged and no folder is remembered`() {
        val folder = userFolder()
        val store = firstStart()
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, File(folder, me7Bin.name))
            waitForTag("copy-notice")
            val car = carsOf(store).single()
            val r0 = store.revisionBin(car.id, 0)
            openSection("Revisions")
            waitForTag("revision-export-0")
            chooser.queueSave(r0)
            click("revision-export-0")
            waitUntil(timeoutMillis = WAIT_MS) { exists("export-status") }

            assertTrue(text("export-status").contains("outside MxT's project folder"), text("export-status"))
            assertEquals(me7BinSha, ProjectStore.sha256(r0))
            assertNotWritable(r0)
            assertEquals("", projectFixture!!.uiPrefs.lastDirectory("export_bin"))
        }
    }
}
