package data.project.draft

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.CurrentProject
import data.project.ProjectStore
import support.GlobalTestStateSnapshot
import support.onAllNodesWithTagExists
import ui.components.DraftBanner
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * #265 part 2: a draft that lost its BIN outside the app is not read as a finished one, even when a revision
 * with its parent and a number at or above its own exists (an import after the draft was created).
 * On the app's real project store.
 */
@OptIn(ExperimentalTestApi::class)
class LostDraftTest {
    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var root: File
    private lateinit var store: ProjectStore
    private lateinit var car: DraftCar
    private val importedBytes = ByteArray(64) { (it * 3 + 1).toByte() }

    @BeforeTest
    fun openCar() {
        snapshot = GlobalTestStateSnapshot.capture()
        root = Files.createTempDirectory("lost_draft_").toFile()
        store = ProjectStore(root)
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        val created = store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(), profileName = null, partNumber = null,
        )
        CurrentProject.openCar(created.id)
        car = DraftCar(created.id, store.carDir(created.id))
    }

    @AfterTest
    fun close() {
        CurrentProject.resetForTesting()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        snapshot.restore()
    }

    private fun draftDir() = File(car.dir, "draft")

    /** R1 draft from R0, then RevisionsScreen's import (parent = latest = R0) takes R1, then the draft's BIN is deleted. */
    private fun lostDraftBehindAnImport(): Draft {
        val draft = Drafts.create(car)
        val other = File(root, "other.bin").apply { writeBytes(importedBytes) }
        val imported = store.importRevision(car.id, other, "Imported", null, false)
        assertEquals(draft.number, imported.number, "the import took the draft's number")
        assertEquals(draft.parent, imported.parent, "and started from the same parent")
        assertTrue(draft.binFile.delete(), "the BIN is deleted outside the app")
        return draft
    }

    @Test
    fun `a draft that lost its BIN is told apart from a finished one when an import took its number`() {
        lostDraftBehindAnImport()
        assertNotEquals(DraftState.None, Drafts.stateOf(car), "a lost draft is not 'no draft'")
        val target = assertIs<WriteTarget.Refused>(Drafts.resolveWriteTarget())
        assertContains(target.reason, "lost", ignoreCase = true)
        assertContains(target.reason, "BIN is missing")
        assertTrue(File(draftDir(), "draft.json").isFile, "stateOf deletes nothing")
    }

    @Test
    fun `the bar says the draft was lost and create clears it`() = runComposeUiTest {
        lostDraftBehindAnImport()
        val r1Before = store.revisionBin(car.id, 1).readBytes()
        assertContentEquals(importedBytes, r1Before)

        setContent { DraftBanner() }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-bar") }
        onNodeWithTag("draft-bar-reason").assertTextContains("lost", substring = true, ignoreCase = true)
        assertTrue(onAllNodesWithTagExists("draft-create"), "Create stays on offer")
        onNodeWithText("Create draft from R1").performClick()

        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-banner") }
        onNodeWithText("R2 DRAFT · From R1").assertExists()
        assertContains(File(draftDir(), "draft.json").readText(), "\"number\": 2")
        assertContentEquals(r1Before, store.revisionBin(car.id, 1).readBytes(), "the imported R1 is untouched")
    }
}
