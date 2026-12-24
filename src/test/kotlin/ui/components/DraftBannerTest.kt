package ui.components

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.project.draft.DraftCar
import data.project.draft.ParentLogs
import data.project.draft.WriteTarget
import domain.model.me7.Me7Checksum
import support.TestCarFixture
import support.onAllNodesWithTagExists
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DraftBannerTest {
    private lateinit var fixture: TestCarFixture
    private lateinit var root: File
    private lateinit var car: DraftCar

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("draft_banner_").toFile()
        val source = File(root, "stock.bin").also { it.writeBytes(ByteArray(64) { i -> i.toByte() }) }
        fixture = TestCarFixture.unconfined()
        fixture.controller.draftService.parentLogs = ParentLogs.Unavailable
        val opened = fixture.openCar(
            family = EcuPlatform.MED17,
            bin = source,
            carName = "car-a",
            openDraft = false,
        )
        car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
        fixture.controller.openRevision(0)
    }

    @AfterTest
    fun tearDown() {
        if (::fixture.isInitialized) {
            fixture.controller.draftService.parentLogs = ParentLogs.Unavailable
            fixture.close()
        }
        if (::root.isInitialized) root.deleteRecursively()
    }

    private fun ComposeUiTest.awaitTag(tag: String, present: Boolean = true) =
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists(tag) == present }

    @Test
    fun `no car shows no bar`() = runComposeUiTest {
        fixture.controller.closeCar()
        setContent { fixture.ProvideKoin { DraftBanner() } }
        waitForIdle()
        assertFalse(onAllNodesWithTagExists("draft-banner") || onAllNodesWithTagExists("draft-bar"))
    }

    @Test
    fun `without a draft the bar only offers to create one from the latest revision`() = runComposeUiTest {
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-bar")
        assertFalse(onAllNodesWithTagExists("draft-bar-reason"), "the button says it")
        onNodeWithText("Create draft from Rev. 0").performClick()
        awaitTag("draft-banner")
        onNodeWithTag("draft-banner-summary").assertExists()
        onNodeWithText("Rev. 1 DRAFT · From Rev. 0").assertExists()
        assertFalse(onAllNodesWithTagExists("draft-bar"))
        val target = fixture.drafts.resolveWriteTarget()
        assertIs<WriteTarget.ToDraft>(target)
        assertEquals(target.draft.binFile.canonicalFile, fixture.controller.openBinFlow.value.canonicalFile)
        assertEquals(0, onLogCountNodes(), "no log count while the logs feature is not bound")
    }

    private fun ComposeUiTest.onLogCountNodes(): Int =
        onAllNodes(androidx.compose.ui.test.hasText("loaded", substring = true)).fetchSemanticsNodes().size

    @Test
    fun `the parent's logs are counted when the logs feature can read them`() = runComposeUiTest {
        fixture.controller.draftService.parentLogs = object : ParentLogs {
            override fun logsOf(car: DraftCar, revision: Int): List<File>? =
                if (revision == 0) listOf(File("a.csv"), File("b.csv")) else null
        }
        fixture.drafts.create(car); fixture.drafts.open(car)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        onNodeWithText("Rev. 1 DRAFT · From Rev. 0 · Rev. 0's 2 logs loaded").assertExists()
    }

    @Test
    fun `view parent shows only when a revisions screen can take it and passes the parent`() = runComposeUiTest {
        fixture.drafts.create(car); fixture.drafts.open(car)
        var viewed: Int? = null
        setContent { fixture.ProvideKoin { DraftBanner(onViewRevision = { viewed = it }) } }
        awaitTag("draft-banner")
        onNodeWithText("View Rev. 0").performClick()
        assertEquals(0, viewed)
    }

    @Test
    fun `finish needs a name, closes the draft into the next revision and offers mark flashed`() = runComposeUiTest {
        fixture.drafts.create(car); fixture.drafts.open(car)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        onNodeWithText("Finish Rev. 1").performClick()
        onNodeWithTag("draft-finish-confirm").assertIsNotEnabled()
        onNodeWithTag("draft-finish-name").performTextInput("   ")
        onNodeWithTag("draft-finish-confirm").assertIsNotEnabled()
        onNodeWithTag("draft-finish-name").performTextInput("Stage one")
        onNodeWithTag("draft-finish-confirm").assertIsEnabled()
        onNodeWithTag("draft-finish-confirm").performClick()
        awaitTag("draft-bar")
        assertFalse(onAllNodesWithTagExists("draft-banner"))
        onNodeWithText("Create draft from Rev. 1").assertExists()
        val r1 = fixture.openCar!!.revisions.single { it.number == 1 }
        assertEquals("Stage one", r1.name)
        assertEquals(
            fixture.store.revisionBin(car.id, 1).canonicalFile,
            fixture.controller.openBinFlow.value.canonicalFile
        )

        onNodeWithText("Mark Rev. 1 flashed").performClick()
        awaitTag("draft-mark-flashed", present = false)
        assertEquals(1, fixture.controller.draftProjects.onTheCar(car.id))
        onNodeWithText("Create draft from Rev. 1").performClick()
        awaitTag("draft-banner")
        onNodeWithText("Rev. 2 DRAFT · From Rev. 1").assertExists()
    }

    @Test
    fun `an existing draft that is not the open file is continued from the bar`() = runComposeUiTest {
        fixture.drafts.create(car)
        fixture.controller.openRevision(0)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-bar")
        onNodeWithText("Open the draft Rev. 1 to write").assertExists()
        onNodeWithText("Continue Rev. 1").performClick()
        awaitTag("draft-banner")
        assertTrue(fixture.drafts.resolveWriteTarget() is WriteTarget.ToDraft)
    }

    @Test
    fun `an unreadable draft is reported and offers no create`() = runComposeUiTest {
        fixture.drafts.create(car)
        File(File(car.dir, "draft"), "draft.json").writeText("{ broken")
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-bar")
        onNodeWithTag("draft-bar-reason").assertExists()
        assertFalse(onAllNodesWithTagExists("draft-create"))
        assertFalse(onAllNodesWithTagExists("draft-continue"))
    }

    @Test
    fun `non-ME7 draft hides ME7 checksum pill and finish dialog warning`() = runComposeUiTest {
        fixture.drafts.create(car); fixture.drafts.open(car)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        assertFalse(onAllNodesWithTagExists("draft-checksum-status"))
        assertFalse(onAllNodesWithTagExists("draft-checksum-fix"))
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("draft-finish-name")
        assertFalse(onAllNodesWithTagExists("finish-checksum-status"))
    }

    @Test
    fun `ME7 draft shows valid checksum status, detects corruption, and fixes via banner and finish dialog`() = runComposeUiTest {
        val stockMe7 = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(stockMe7.isFile, "Missing ME7 stock fixture")
        fixture.openCar(family = EcuPlatform.ME7, bin = stockMe7, carName = "me7-s4", openDraft = true)
        val draftBin = (fixture.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile

        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        awaitTag("draft-checksum-status")
        onNodeWithTag("draft-checksum-status").assertTextEquals("CS 68/68 OK")
        assertFalse(onAllNodesWithTagExists("draft-checksum-fix"))

        // Finish dialog confirms 68/68 valid
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-status")
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums valid (68/68", substring = true)
        assertFalse(onAllNodesWithTagExists("finish-checksum-fix"))
        onNodeWithText("Cancel").performClick()
        awaitTag("finish-checksum-status", present = false)

        // Corrupt a calibration byte externally & trigger recomposition by creating a fresh banner session
        val mutated = draftBin.readBytes().also { it[0x14500] = (it[0x14500].toInt() xor 0x33).toByte() }
        draftBin.writeBytes(mutated)
        assertFalse(Me7Checksum.verifyFile(draftBin).allValid)
        // Re-open the draft via a second draft-car session to observe fresh bad state in the banner
        fixture.openCar(family = EcuPlatform.ME7, bin = draftBin, carName = "me7-bad", openDraft = true)
        val badDraftBin = (fixture.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-checksum-fix") }
        onNodeWithTag("draft-checksum-status").assertTextEquals("CS 2 bad")

        // Fix via FinishDraftDialog button, then Cancel and verify banner updates to CS 68/68 OK!
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-fix")
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums invalid (2/68", substring = true)
        onNodeWithTag("finish-checksum-fix").performClick()
        awaitTag("finish-checksum-fix", present = false)
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums valid (68/68", substring = true)
        assertTrue(Me7Checksum.verifyFile(badDraftBin).allValid)
        onNodeWithText("Cancel").performClick()
        awaitTag("finish-checksum-status", present = false)
        onNodeWithTag("draft-checksum-status").assertTextEquals("CS 68/68 OK")
        assertFalse(onAllNodesWithTagExists("draft-checksum-fix"))

        // Also test direct 1-click Fix CS button in the banner itself
        val badBin2 = File(root, "me7-bad2.bin").also { it.writeBytes(mutated) }
        fixture.openCar(family = EcuPlatform.ME7, bin = badBin2, carName = "me7-bad2", openDraft = true)
        val badDraftBin2 = (fixture.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile
        awaitTag("draft-checksum-fix")
        onNodeWithTag("draft-checksum-fix").performClick()
        awaitTag("draft-checksum-fix", present = false)
        onNodeWithTag("draft-checksum-status").assertTextEquals("CS 68/68 OK")
        assertTrue(Me7Checksum.verifyFile(badDraftBin2).allValid)
    }

    @Test
    fun `RSA-signed ME7 draft shows manual checksum warning in banner and finish dialog without Fix button`() = runComposeUiTest {
        val stockMe7 = File("example/me7/bin/8D0907551M-0002.bin")
        val rsaBytes = stockMe7.readBytes().also { b ->
            for (i in 0x1F800 until 0x1F880) b[i] = ((i * 37) and 0x7F).toByte()
        }
        val rsaFile = File(root, "rsa-me7.bin").also { it.writeBytes(rsaBytes) }
        fixture.openCar(family = EcuPlatform.ME7, bin = rsaFile, carName = "me7-rsa", openDraft = true)

        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-checksum-status")
        onNodeWithTag("draft-checksum-status").assertTextEquals("CS manual")
        assertFalse(onAllNodesWithTagExists("draft-checksum-fix"))

        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-status")
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums NOT auto-updated", substring = true)
        onNodeWithTag("finish-checksum-status").assertTextContains("RSA", substring = true)
        assertFalse(onAllNodesWithTagExists("finish-checksum-fix"))
    }
}
