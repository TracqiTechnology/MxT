package ui.components

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.ComposeUiTest
import data.preferences.bin.BinFilePreferences
import data.project.draft.DraftCar
import data.project.draft.Drafts
import data.project.draft.ParentLogs
import data.project.draft.WriteTarget
import support.FakeDraftProjects
import support.GlobalTestStateSnapshot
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
    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var root: File
    private lateinit var projects: FakeDraftProjects
    private lateinit var car: DraftCar
    private lateinit var r0: File

    @BeforeTest
    fun setUp() {
        snapshot = GlobalTestStateSnapshot.capture()
        root = Files.createTempDirectory("draft_banner_").toFile()
        val source = File(root, "stock.bin").also { it.writeBytes(ByteArray(64) { i -> i.toByte() }) }
        projects = FakeDraftProjects(File(root, "cars"))
        Drafts.bind(projects)
        car = projects.addCar("car-a", source)
        r0 = projects.revisions("car-a").single().binFile
        BinFilePreferences.setFile(r0)
    }

    @AfterTest
    fun tearDown() {
        Drafts.parentLogs = ParentLogs.Unavailable
        root.deleteRecursively()
        snapshot.restore()
    }

    private fun ComposeUiTest.awaitTag(tag: String, present: Boolean = true) =
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists(tag) == present }

    @Test
    fun `no car shows no bar`() = runComposeUiTest {
        projects.close()
        setContent { DraftBanner() }
        waitForIdle()
        assertFalse(onAllNodesWithTagExists("draft-banner") || onAllNodesWithTagExists("draft-bar"))
    }

    @Test
    fun `without a draft the bar says why and creates one from the latest revision`() = runComposeUiTest {
        setContent { DraftBanner() }
        awaitTag("draft-bar")
        onNodeWithText("Create a draft from R0 to write").assertExists()
        onNodeWithText("Create draft from R0").performClick()
        awaitTag("draft-banner")
        onNodeWithTag("draft-banner-summary").assertExists()
        onNodeWithText("R1 DRAFT · From R0").assertExists()
        assertFalse(onAllNodesWithTagExists("draft-bar"))
        val target = Drafts.resolveWriteTarget()
        assertIs<WriteTarget.ToDraft>(target)
        assertEquals(target.draft.binFile, BinFilePreferences.file.value)
        assertEquals(0, onLogCountNodes(), "no log count while the logs feature is not bound")
    }

    private fun ComposeUiTest.onLogCountNodes(): Int =
        onAllNodes(androidx.compose.ui.test.hasText("loaded", substring = true)).fetchSemanticsNodes().size

    @Test
    fun `the parent's logs are counted when the logs feature can read them`() = runComposeUiTest {
        Drafts.parentLogs = object : ParentLogs {
            override fun logsOf(car: DraftCar, revision: Int): List<File>? =
                if (revision == 0) listOf(File("a.csv"), File("b.csv")) else null
        }
        Drafts.create(car); Drafts.open(car)
        setContent { DraftBanner() }
        awaitTag("draft-banner")
        onNodeWithText("R1 DRAFT · From R0 · R0's 2 logs loaded").assertExists()
    }

    @Test
    fun `view parent shows only when a revisions screen can take it and passes the parent`() = runComposeUiTest {
        Drafts.create(car); Drafts.open(car)
        var viewed: Int? = null
        setContent { DraftBanner(onViewRevision = { viewed = it }) }
        awaitTag("draft-banner")
        onNodeWithText("View R0").performClick()
        assertEquals(0, viewed)
    }

    @Test
    fun `finish needs a name, closes the draft into the next revision and offers mark flashed`() = runComposeUiTest {
        Drafts.create(car); Drafts.open(car)
        setContent { DraftBanner() }
        awaitTag("draft-banner")
        onNodeWithText("Finish R1").performClick()
        onNodeWithTag("draft-finish-confirm").assertIsNotEnabled()
        onNodeWithTag("draft-finish-name").performTextInput("   ")
        onNodeWithTag("draft-finish-confirm").assertIsNotEnabled()
        onNodeWithTag("draft-finish-name").performTextInput("Stage one")
        onNodeWithTag("draft-finish-confirm").assertIsEnabled()
        onNodeWithTag("draft-finish-confirm").performClick()
        awaitTag("draft-bar")
        assertFalse(onAllNodesWithTagExists("draft-banner"))
        onNodeWithText("Create a draft from R1 to write").assertExists()
        assertEquals("Stage one", projects.revisions("car-a").single { it.number == 1 }.name)
        assertEquals(projects.revisions("car-a").single { it.number == 1 }.binFile, BinFilePreferences.file.value)

        onNodeWithText("Mark R1 flashed").performClick()
        awaitTag("draft-mark-flashed", present = false)
        assertEquals(1, projects.onTheCar("car-a"))
        onNodeWithText("Create draft from R1").performClick()
        awaitTag("draft-banner")
        onNodeWithText("R2 DRAFT · From R1").assertExists()
    }

    @Test
    fun `an existing draft that is not the open file is continued from the bar`() = runComposeUiTest {
        Drafts.create(car)
        BinFilePreferences.setFile(r0)
        setContent { DraftBanner() }
        awaitTag("draft-bar")
        onNodeWithText("Open the draft R1 to write").assertExists()
        onNodeWithText("Continue R1").performClick()
        awaitTag("draft-banner")
        assertTrue(Drafts.resolveWriteTarget() is WriteTarget.ToDraft)
    }

    @Test
    fun `an unreadable draft is reported and offers no create`() = runComposeUiTest {
        Drafts.create(car)
        File(File(car.dir, "draft"), "draft.json").writeText("{ broken")
        setContent { DraftBanner() }
        awaitTag("draft-bar")
        onNodeWithTag("draft-bar-reason").assertExists()
        assertFalse(onAllNodesWithTagExists("draft-create"))
        assertFalse(onAllNodesWithTagExists("draft-continue"))
    }
}
