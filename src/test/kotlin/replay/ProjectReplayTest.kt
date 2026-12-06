package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.preferences.MapPreferenceManager
import data.preferences.a2l.A2lFilePreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.csv.WinOlsCsvFilePreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ProfileManager
import data.project.Car
import data.project.CurrentProject
import data.project.ProjectStore
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Base of the customer / car / revision replay tests: the app is started the way `Main.main()` starts
 * it ([CurrentProject.startup] on a store root of the test's own), the user clicks through the real
 * screens with a [FakeFileChooser] for the file dialogs, and a restart is a new [ProjectStore] on the
 * same root.
 */
@OptIn(ExperimentalTestApi::class)
abstract class ProjectReplayTest : ReplayTestBase() {

    companion object {
        val WINDOW = Size(1480f, 1080f)
        const val WAIT_MS = 60_000L
    }

    private val temps = mutableListOf<File>()

    protected fun tempDir(prefix: String = "mxt-project"): File =
        Files.createTempDirectory(prefix).toFile().also { temps += it }

    @AfterTest
    fun removeProjectTemps() {
        temps.forEach { dir -> dir.walkBottomUp().forEach { it.setWritable(true); it.delete() } }
        temps.clear()
    }

    /** What no file and no assignment looks like to the app (a first start). */
    protected fun clearAllPreferences() {
        ProfileManager.defaultProfiles   // registers the map preferences
        MapPreferenceManager.clear()
        XdfFilePreferences.clear()
        BinFilePreferences.clear()
        KpFilePreferences.clear()
        A2lFilePreferences.clear()
        WinOlsCsvFilePreferences.clear()
        EcuPlatformPreference.platform = EcuPlatform.ME7
    }

    /** A first start: nothing in the preferences, a store root of its own, nothing open. */
    protected fun firstStart(root: File = tempDir("mxt-store")): ProjectStore {
        clearAllPreferences()
        return restart(root)
    }

    /** A restart: a new store on the same root, then what `Main.main()` does before the window. */
    protected fun restart(root: File): ProjectStore {
        val store = ProjectStore(root)
        CurrentProject.startup(store)
        return store
    }

    protected fun app(chooser: FileChooser, window: Size = WINDOW, test: SkikoComposeUiTest.() -> Unit) {
        val navState = NavigationState()
        runSkikoComposeUiTest(size = window, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(LocalFileChooser provides chooser) { MxTApp(navState) }
            }
            waitForIdle()
            test()
        }
    }

    // ── what the user does ────────────────────────────────────────────────

    /** What a user does: scrolls the control into view when the screen scrolls, then clicks it. */
    protected fun SkikoComposeUiTest.click(tag: String) {
        runCatching { onNodeWithTag(tag).performScrollTo() }
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    protected fun SkikoComposeUiTest.typeInto(tag: String, text: String) {
        onNodeWithTag(tag).performTextReplacement(text)
        waitForIdle()
    }

    protected fun SkikoComposeUiTest.exists(tag: String): Boolean = onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    protected fun SkikoComposeUiTest.waitForTag(tag: String, timeoutMs: Long = WAIT_MS) {
        waitUntil(timeoutMillis = timeoutMs) { exists(tag) }
    }

    /**
     * The words the node shows, once. The shared uppercase labels (chips, kickers, buttons) carry their
     * source text on a node whose only child draws the same word in capitals; that child is not a second word.
     */
    protected fun SkikoComposeUiTest.text(tag: String): String {
        fun own(n: SemanticsNode): String =
            n.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty() +
                n.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
        fun collect(n: SemanticsNode): String {
            val mine = own(n)
            val kids = n.children
            if (mine.isNotBlank() && kids.isNotEmpty() && kids.all { it.children.isEmpty() && own(it).equals(mine, ignoreCase = true) }) return mine
            return (listOf(mine) + kids.map { collect(it) }).filter { it.isNotBlank() }.joinToString(" ")
        }
        return collect(onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode())
    }

    protected fun SkikoComposeUiTest.assertText(tag: String, expected: String) =
        assertEquals(expected, text(tag), "the text of $tag")

    protected fun SkikoComposeUiTest.assertEnabled(tag: String, enabled: Boolean) {
        if (enabled) onNodeWithTag(tag).assertIsEnabled() else onNodeWithTag(tag).assertIsNotEnabled()
    }

    protected fun SkikoComposeUiTest.openSection(label: String) {
        click("rail-sub-$label")
    }

    protected fun SkikoComposeUiTest.openTab(label: String) {
        onNode(hasText(label) and hasClickAction()).performClick()
        waitForIdle()
    }

    /** Add customer → the dialog → Add; lands on the customer's home. */
    protected fun SkikoComposeUiTest.addCustomer(name: String, email: String? = null) {
        click("add-customer")
        typeInto("add-customer-name", name)
        if (email != null) typeInto("add-customer-email", email)
        click("add-customer-confirm")
        waitForTag("customer-home-title")
    }

    /**
     * New car for the open customer: Choose BIN → wait for the detection → name → Create car. The
     * profile options the screen shows are chosen with [chooseProfileOption] (an index) when given.
     */
    protected fun SkikoComposeUiTest.createCar(
        chooser: FakeFileChooser, bin: File, name: String, chooseProfileOption: Int? = null,
    ): Car {
        click("customer-home-new-car")
        chooser.queueOpen(bin)
        click("new-car-choose-bin")
        waitForTag("new-car-detection")
        waitForTag("new-car-name")
        if (chooseProfileOption != null) click("new-car-profile-option-$chooseProfileOption")
        typeInto("new-car-name", name)
        click("new-car-create")
        waitForTag("revisions-title")
        return CurrentProject.car.value ?: error("no car is open after Create car")
    }

    protected fun SkikoComposeUiTest.waitForMap(title: String, check: (data.parser.xdf.TableDefinition, domain.math.map.Map3d) -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) {
            BinParser.mapList.value.any { (def, map) -> def.tableName == title && check(def, map) }
        }
    }

    protected fun assertNotWritable(file: File) = assertTrue(!file.canWrite(), "${file.name} must be read-only")
}
