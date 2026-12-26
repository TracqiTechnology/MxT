package data.project.draft

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import support.TestCarFixture
import support.onAllNodesWithTagExists
import ui.components.DraftBanner
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #265 part 2: a draft that lost its BIN outside the app is not read as a finished one, even when a revision
 * with its parent and a number at or above its own exists (an import after the draft was created).
 * On the app's real project store.
 */
@OptIn(ExperimentalTestApi::class)
class LostDraftTest {
    private lateinit var fixture: TestCarFixture
    private lateinit var car: DraftCar
    private val importedBytes = ByteArray(64) { (it * 3 + 1).toByte() }

    @BeforeTest
    fun openCar() {
        fixture = TestCarFixture()
        val stock = File(fixture.root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        val opened = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = stock,
            carName = "Car",
            awaitParse = false,
        )
        car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
    }

    @AfterTest
    fun close() {
        fixture.close()
    }

    private fun draftDir() = File(car.dir, "draft")

    /** R1 draft from R0, then RevisionsScreen's import (parent = latest = R0) takes R1, then the draft's BIN is deleted. */
    private fun lostDraftBehindAnImport(): Draft {
        val draft = fixture.drafts.create(car)
        val other = File(fixture.root, "other.bin").apply { writeBytes(importedBytes) }
        val imported = fixture.store.importRevision(car.id, other, "Imported", null, false)
        assertEquals(draft.number, imported.number, "the import took the draft's number")
        assertEquals(draft.parent, imported.parent, "and started from the same parent")
        assertTrue(draft.binFile.delete(), "the BIN is deleted outside the app")
        return draft
    }

    @Test
    fun `a draft that lost its BIN is told apart from a finished one when an import took its number`() {
        lostDraftBehindAnImport()
        assertNotEquals(DraftState.None, fixture.drafts.stateOf(car), "a lost draft is not 'no draft'")
        val target = assertIs<WriteTarget.Refused>(fixture.drafts.resolveWriteTarget())
        assertContains(target.reason, "lost", ignoreCase = true)
        assertContains(target.reason, "BIN is missing")
        assertTrue(File(draftDir(), "draft.json").isFile, "stateOf deletes nothing")
    }

    @Test
    fun `the bar says the draft was lost and create clears it`() = runComposeUiTest {
        lostDraftBehindAnImport()
        val r1Before = fixture.store.revisionBin(car.id, 1).readBytes()
        assertContentEquals(importedBytes, r1Before)

        setContent { fixture.ProvideKoin { DraftBanner() } }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-bar") }
        onNodeWithTag("draft-bar-reason").assertTextContains("lost", substring = true, ignoreCase = true)
        assertTrue(onAllNodesWithTagExists("draft-create"), "Create stays on offer")
        onNodeWithText("Create draft from Rev. 1").performClick()

        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-banner") }
        onNodeWithTag("draft-banner-summary").assertExists()
        onNodeWithText("Rev. 2").assertExists()
        onNodeWithText("from Rev. 1").assertExists()
        assertContains(File(draftDir(), "draft.json").readText(), "\"number\": 2")
        assertContentEquals(r1Before, fixture.store.revisionBin(car.id, 1).readBytes(), "the imported R1 is untouched")
    }

    @Test
    fun `unreadable draft offers Discard draft dialog - Cancel keeps folder, Confirm deletes it and restores R0`() = runComposeUiTest {
        val draft = fixture.drafts.create(car)
        assertTrue(draft.binFile.delete(), "missing draft BIN without explaining revision -> Unreadable")
        assertIs<DraftState.Unreadable>(fixture.drafts.stateOf(car))

        setContent { fixture.ProvideKoin { DraftBanner() } }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-bar") }
        assertFalse(onAllNodesWithTagExists("draft-create"), "#264: Create stays hidden on unreadable draft")
        assertFalse(onAllNodesWithTagExists("draft-continue"), "#264: Continue stays hidden on unreadable draft")
        assertTrue(onAllNodesWithTagExists("draft-discard-lost"), "#271: Discard draft recovery is offered")

        // Cancel leaves draft/ untouched.
        onNodeWithTag("draft-discard-lost").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-discard-lost-dialog") }
        onNodeWithTag("draft-discard-lost-cancel").performClick()
        waitUntil(timeoutMillis = 5_000) { !onAllNodesWithTagExists("draft-discard-lost-dialog") }
        assertTrue(File(draftDir(), "draft.json").isFile, "Cancel must leave draft.json untouched")
        assertIs<DraftState.Unreadable>(fixture.drafts.stateOf(car))

        // Confirm deletes draft/ and returns the bar to normal DraftState.None with Create offered.
        onNodeWithTag("draft-discard-lost").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-discard-lost-dialog") }
        onNodeWithTag("draft-discard-lost-confirm").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-create") }
        assertFalse(draftDir().exists(), "Confirm removes broken draft folder")
        assertEquals(DraftState.None, fixture.drafts.stateOf(car))
    }

    @Test
    fun `discardUnreadable removes missing-BIN draft folder, clears draftHack5120, and restores R0`() {
        val draft = fixture.drafts.create(car)
        fixture.store.setHack5120(car.id, true)
        assertEquals(true, fixture.store.cars.value.first { it.id == car.id }.draftHack5120)
        assertTrue(draft.binFile.delete(), "delete draft BIN outside app with no explaining revision")

        assertIs<DraftState.Unreadable>(fixture.drafts.stateOf(car))
        assertTrue(fixture.drafts.discardUnreadable(car.id))

        assertEquals(DraftState.None, fixture.drafts.stateOf(car))
        assertFalse(draftDir().exists(), "draft folder removed")
        val updatedCar = fixture.store.cars.value.first { it.id == car.id }
        assertNull(updatedCar.draftHack5120, "draftHack5120 cleared")
        assertEquals(fixture.store.revisionBin(car.id, 0).absolutePath, updatedCar.workingBin)
    }

    @Test
    fun `discardUnreadable removes corrupt read-only draft json and refuses to touch a live draft`() {
        val live = fixture.drafts.create(car)
        assertFalse(fixture.drafts.discardUnreadable(car.id), "live Open draft must not be discarded by discardUnreadable")
        assertIs<DraftState.Open>(fixture.drafts.stateOf(car))
        assertTrue(live.binFile.isFile)

        val jsonFile = File(draftDir(), "draft.json")
        jsonFile.writeText("{corrupt json")
        jsonFile.setReadOnly()
        live.binFile.setReadOnly()
        assertIs<DraftState.Unreadable>(fixture.drafts.stateOf(car))

        assertTrue(fixture.drafts.discardUnreadable(car.id))
        assertEquals(DraftState.None, fixture.drafts.stateOf(car))
        assertFalse(draftDir().exists(), "corrupt draft dir with read-only files removed cleanly")
    }
}
