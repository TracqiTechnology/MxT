package replay

import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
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
import support.AppDispatchers
import support.runReplayUiTest
import data.project.Car
import data.project.ProjectStore
import domain.port.DispatcherProvider
import support.PointerHooks
import support.PointerProbe
import support.TestCarFixture
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Base of the customer / car / revision replay tests: the app is started the way `Main.main()` starts
 * it ([data.repository.AppProjectController.startup] on a store root of the test's own), the user
 * clicks through the real screens with a [FakeFileChooser] for the file dialogs, and a restart is a
 * fresh [TestCarFixture] on the same root.
 */
@OptIn(ExperimentalTestApi::class)
abstract class ProjectReplayTest : ReplayTestBase() {

    companion object {
        val WINDOW = Size(1480f, 1080f)
        const val WAIT_MS = 60_000L
    }

    private val temps = mutableListOf<File>()
    private val tempPrefNodes = mutableListOf<Preferences>()

    protected var projectFixture: TestCarFixture? = null
        private set

    /**
     * The dispatchers the next [restart] gives the real Koin graph: the app's own unless a test that controls
     * when background work finishes (the lost-click regressions) sets them first.
     */
    protected var fixtureDispatchers: DispatcherProvider = AppDispatchers

    protected fun tempDir(prefix: String = "mxt-project"): File =
        Files.createTempDirectory(prefix).toFile().also { temps += it }

    /** Creates an isolated temporary `java.util.prefs.Preferences` root node cleaned up in teardown. */
    protected fun isolatedPrefsRoot(prefix: String = "mxt_proj_replay"): Preferences {
        val path = "com/tracqi/mxt/test/${prefix}_${UUID.randomUUID().toString().replace("-", "")}"
        return Preferences.userRoot().node(path).also { tempPrefNodes += it }
    }

    @AfterTest
    fun removeProjectTemps() {
        projectFixture?.close()
        projectFixture = null
        tempPrefNodes.forEach { node ->
            runCatching { node.removeNode() }
        }
        runCatching { Preferences.userRoot().flush() }
        tempPrefNodes.clear()
        temps.forEach { dir -> dir.walkBottomUp().forEach { it.setWritable(true); it.delete() } }
        temps.clear()
    }

    /** A first start: empty isolated preferences, a store root of its own, nothing open. */
    protected fun firstStart(root: File = tempDir("mxt-store")): ProjectStore =
        restart(root, legacyPrefsRoot = isolatedPrefsRoot("empty"))

    /** A restart: a fresh [TestCarFixture] on the same store root, then `controller.startup(...)`. */
    protected fun restart(
        root: File,
        legacyPrefsRoot: Preferences = isolatedPrefsRoot("empty"),
    ): ProjectStore {
        projectFixture?.let { prev ->
            runCatching { prev.koinApp.close() }
        }
        val fresh = TestCarFixture(root = root, dispatchers = fixtureDispatchers, deleteRootOnClose = false)
        projectFixture = fresh
        ReplayHarness.setActiveFixture(fresh)
        fresh.controller.startup(legacyPrefsRoot = legacyPrefsRoot)
        return fresh.store
    }

    /** The clipboard the app pastes from, where a test sets one: the machine's own is shared, and absent headless. */
    protected var clipboard: ClipboardManager? = null

    protected fun app(
        chooser: FileChooser,
        window: Size = WINDOW,
        pointer: PointerHooks? = null,
        paint: Boolean = false,
        test: SkikoComposeUiTest.() -> Unit,
    ) {
        val active = projectFixture ?: ReplayHarness.currentFixture()
        val navState = NavigationState()
        runReplayUiTest(size = window, testTimeout = 10.minutes, paint = paint) {
            setContent {
                active.ProvideKoin {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        val system = LocalClipboardManager.current
                        CompositionLocalProvider(LocalClipboardManager provides (clipboard ?: system)) {
                            if (pointer == null) MxTApp(navState)
                            else PointerProbe(pointer) { MxTApp(navState) }
                        }
                    }
                }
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

    /** The torque page's one write put KFMIRL in the file too: read again, it is the inverse of the KFMIOP shown, to a count. */
    protected fun SkikoComposeUiTest.assertKfmirlFollows(tab: String = "KFMIRL") {
        openStep(ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING, tab)
        val fixture = projectFixture ?: ReplayHarness.currentFixture()
        val (definition, parsed) = requireNotNull(fixture.findMap(domain.port.CalibrationMapSlot.KFMIRL))
        val image = fixture.controller.openBinFlow.value.readBytes()
        val candidates = fixture.openCar?.definitions?.xdf?.let { RawXdf(File(it)) }?.tables.orEmpty()
            .filter { it.z.address == definition.zAxis.address }
        val table = candidates.firstOrNull { it.title == definition.tableName } ?: candidates.firstOrNull()
        val file = if (table == null) {
            val physics = ecu.registry.EcuModules.forPlatform(fixture.openCar!!.family).physics
            physics.normalizeKfmirl(parsed, definition).zAxis.map { it.toList() }
        } else {
            val values = table.z.values(image)
            if (table.speedAxis(image) === table.x) values.first().indices.map { c -> values.map { it[c] } } else values
        }
        val cell = Regex("kfmirl-calculated-cell-(\\d+)-(\\d+)")
        fun shown(): Map<Pair<Int, Int>, Double> = onAllNodes(SemanticsMatcher("a KFMIRL cell") { node ->
            node.config.getOrNull(SemanticsProperties.TestTag)?.matches(cell) == true
        }).fetchSemanticsNodes().associate { node ->
            val (r, c) = cell.matchEntire(node.config[SemanticsProperties.TestTag])!!.destructured
            (r.toInt() to c.toInt()) to node.config[SemanticsProperties.Text].joinToString("") { it.text }.toDouble()
        }
        waitUntil("the file holds the $tab the page works out", timeoutMillis = 30_000) {
            val calculated = shown()
            calculated.size == file.sumOf { it.size } && calculated.size > 50 && file.indices.all { r ->
                file[r].indices.all { c ->
                    calculated[r to c]?.let { kotlin.math.abs(it - file[r][c]) <= 0.05 } == true
                }
            }
        }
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
        val active = projectFixture ?: ReplayHarness.currentFixture()
        click("customer-home-new-car")
        chooser.queueOpen(bin)
        click("new-car-choose-bin")
        waitForTag("new-car-detection")
        waitForTag("new-car-name")
        if (chooseProfileOption != null) click("new-car-profile-option-$chooseProfileOption")
        typeInto("new-car-name", name)
        click("new-car-create")
        waitForTag("revisions-title")
        return active.openCar ?: error("no car is open after Create car")
    }

    protected fun SkikoComposeUiTest.waitForMap(title: String, check: (data.parser.xdf.TableDefinition, domain.math.map.Map3d) -> Boolean) {
        val active = projectFixture ?: ReplayHarness.currentFixture()
        waitUntil(timeoutMillis = WAIT_MS) {
            active.calibration.state.value.tables.any { (def, map) -> def.tableName == title && check(def, map) }
        }
    }

    protected fun assertNotWritable(file: File) = assertTrue(!file.canWrite(), "${file.name} must be read-only")

    protected fun assertFinishedRevisionLocked(file: File, number: Int) {
        val before = file.readBytes()
        val writer = requireNotNull(projectFixture).binWriter
        val refused = assertFailsWith<IllegalStateException> { writer.writeBatchToFile(file, emptyList()) }
        assertEquals("Rev. $number is finished; MxT writes only into the draft.", refused.message)
        assertContentEquals(before, file.readBytes())
    }
}
