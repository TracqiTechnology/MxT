package ui.screens.projects

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.ProjectStore
import data.project.draft.DraftCar
import data.project.draft.DraftService
import data.project.draft.StoreBackedDraftProjects
import data.repository.AppProjectController
import domain.port.AppProjectRepository
import domain.port.DispatcherProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.core.module.Module
import org.koin.dsl.module
import replay.FakeFileChooser
import support.TestCarFixture
import ui.components.DraftBanner
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.configuration.ConfigurationScreen
import ui.theme.MxTTheme
import java.io.File
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A definition the tuner chooses is recorded on what is open (the draft, or the open revision) and on nothing else.
 * Every test drives the real Setup page and draft bar, on a car as New car leaves it: the picked BIN is still the
 * open one, not Rev. 0's copy.
 */
@OptIn(ExperimentalTestApi::class)
class ChosenDefinitionTest {

    private lateinit var fixture: TestCarFixture
    private lateinit var carId: String
    private lateinit var xdf: File
    private lateinit var other: File
    private lateinit var kp: File

    private val originalMaps = mapOf("original-slot" to MapAssignment("KFMIRL", "original", "%"))
    private val otherMaps = mapOf("other-slot" to MapAssignment("KFMIOP", "other", "%"))

    private object Inline : DispatcherProvider {
        override val main = Dispatchers.Unconfined
        override val io = Dispatchers.Unconfined
        override val default = Dispatchers.Unconfined
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    private fun ComposeUiTest.open(
        vararg picks: File,
        kpAttached: Boolean = false,
        registerOther: Boolean = false,
        modules: List<Module> = emptyList(),
    ) {
        fixture = TestCarFixture(dispatchers = Inline, extraModules = modules)
        xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").absoluteFile
        other = File(fixture.root, "other.xdf").apply { xdf.copyTo(this) }
        kp = File(fixture.root, "added-damos.kp").apply { File("example/me7/kp/8D0907551M-20190711.kp").copyTo(this) }
        val bin = File(fixture.root, "stock.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this) }
        carId = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = bin,
            xdf = xdf,
            kp = kp.takeIf { kpAttached },
            carName = "2001 Audi S4",
            profileName = Car.NO_PROFILE,
            setup = CarSetup(maps = originalMaps),
        ).car.id
        if (registerOther) fixture.store.addDefinition(carId, CarDefinitions(xdf = other.absolutePath), maps = otherMaps)
        setContent {
            MxTTheme {
                CompositionLocalProvider(LocalFileChooser provides FakeFileChooser(openAnswers = picks.toList())) {
                    fixture.ProvideKoin {
                        Column {
                            DraftBanner()
                            ConfigurationScreen(NavigationState())
                        }
                    }
                }
            }
        }
        awaitTag("setup-add-definition")
    }

    private fun ComposeUiTest.awaitTag(tag: String) = waitUntil(timeoutMillis = 30_000) {
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun ComposeUiTest.click(tag: String, scroll: Boolean = tag.startsWith("setup-")) {
        awaitTag(tag)
        val node = onNodeWithTag(tag)
        if (scroll) node.performScrollTo()
        node.performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.textUnder(tag: String): String {
        fun walk(n: SemanticsNode): List<String> =
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + n.children.flatMap(::walk)
        awaitTag(tag)
        return walk(onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()).joinToString(" | ")
    }

    private fun car() = fixture.controller.cars.value.first { it.id == carId }

    private fun entry(file: File) = car().effectiveLibrary().first { it.definitions.normalized().primaryFileName == file.name }

    private fun ComposeUiTest.useInSetup(file: File) = click("setup-definition-use-${entry(file).id}")

    private fun ComposeUiTest.pickInBar(file: File) {
        click("draft-context-def")
        click("draft-def-option-${car().effectiveLibrary().indexOf(entry(file))}")
    }

    private fun ComposeUiTest.createDraft() {
        click("draft-create")
        awaitTag("draft-banner")
        waitForIdle()
    }

    private fun ComposeUiTest.openRev0ThenContinue() {
        fixture.controller.openRevision(0)
        waitForIdle()
        click("draft-continue")
        awaitTag("draft-banner")
        waitForIdle()
    }

    private fun assertInUse(definitions: CarDefinitions, maps: Map<String, MapAssignment>) {
        assertEquals(definitions.normalized(), car().definitions.normalized(), "definition files")
        assertEquals(maps, car().setup.maps, "map assignments")
    }

    private val original get() = CarDefinitions(xdf = xdf.absolutePath)
    private val chosenOther get() = CarDefinitions(xdf = other.absolutePath)

    /** The draft's choice as a fresh start of MxT reads it from disk. */
    private fun assertDraftReopensFromDisk(definitions: CarDefinitions, maps: Map<String, MapAssignment>) {
        AppProjectController(ProjectStore(fixture.root)).use { fresh ->
            fresh.openCar(carId)
            fresh.openRevision(0)
            fresh.draftService.open(DraftCar(carId, fresh.store.carDir(carId)))
            val reopened = fresh.cars.value.first { it.id == carId }
            assertEquals(definitions.normalized(), reopened.definitions.normalized(), "definition files from disk")
            assertEquals(maps, reopened.setup.maps, "map assignments from disk")
        }
    }

    // ── Chosen before the first draft ───────────────────────────────────────────────────────────

    @Test
    fun `using the original again after adding a definition is what the first draft opens with`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(File("unused"), registerOther = true)
            useInSetup(other)
            useInSetup(xdf)

            createDraft()

            assertInUse(original, originalMaps)
            assertEquals(xdf.name, textUnder("draft-context-def"))
        }

    @Test
    fun `a definition added in Setup and then dropped for the original stays dropped in the first draft`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val added = File.createTempFile("added-", ".xdf").apply { deleteOnExit() }
            File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(added, overwrite = true)
            open(added)
            click("setup-add-definition")
            useInSetup(xdf)

            createDraft()

            assertInUse(original, originalMaps)
            assertEquals(xdf.name, textUnder("draft-context-def"))
        }

    @Test
    fun `the original picked in the draft bar is what the first draft opens with`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            useInSetup(other)
            pickInBar(xdf)

            createDraft()

            assertInUse(original, originalMaps)
            assertEquals(xdf.name, textUnder("draft-context-def"))
        }

    @Test
    fun `a KP attached before the first draft is in the draft`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val overlay = File.createTempFile("overlay-", ".kp").apply { deleteOnExit() }
            File("example/me7/kp/8D0907551M-20190711.kp").copyTo(overlay, overwrite = true)
            open(overlay)
            click("setup-attach-overlay")
            val attached = car().definitions.normalized()
            assertEquals(overlay.name, attached.kp?.let { File(it).name })
            val maps = car().setup.maps

            createDraft()

            assertInUse(attached, maps)
        }

    @Test
    fun `a KP cleared before the first draft stays cleared in the draft`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(kpAttached = true)
            click("setup-clear-kp")
            assertEquals(original.normalized(), car().definitions.normalized())
            val maps = car().setup.maps

            createDraft()

            assertInUse(original, maps)
        }

    // ── Chosen with a draft open ────────────────────────────────────────────────────────────────

    @Test
    fun `a definition used in Setup with a draft open is still the draft's after viewing Rev 0`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            createDraft()
            useInSetup(other)

            openRev0ThenContinue()

            assertInUse(chosenOther, otherMaps)
            assertEquals(other.name, textUnder("draft-context-def"))
            assertDraftReopensFromDisk(chosenOther, otherMaps)
        }

    @Test
    fun `a definition picked in the draft bar is still the draft's after viewing Rev 0`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            createDraft()
            pickInBar(other)

            openRev0ThenContinue()

            assertInUse(chosenOther, otherMaps)
            assertEquals(other.name, textUnder("draft-context-def"))
            assertDraftReopensFromDisk(chosenOther, otherMaps)
        }

    @Test
    fun `a KP attached with a draft open is still the draft's after viewing Rev 0`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val overlay = File.createTempFile("overlay-", ".kp").apply { deleteOnExit() }
            File("example/me7/kp/8D0907551M-20190711.kp").copyTo(overlay, overwrite = true)
            open(overlay)
            createDraft()
            click("setup-attach-overlay")
            val attached = car().definitions.normalized()
            val maps = car().setup.maps

            openRev0ThenContinue()

            assertInUse(attached, maps)
        }

    @Test
    fun `choosing for one revision changes neither another revision nor the draft`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            val second = File(fixture.root, "second.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this) }
            fixture.controller.importRevision(carId, second, "second", null, false, definitionId = entry(xdf).id)
            createDraft()
            fixture.controller.openRevision(0)
            waitForIdle()

            useInSetup(other)

            val originalId = entry(xdf).id
            assertEquals(entry(other).id, car().revisions.first { it.number == 0 }.definitionId)
            assertEquals(originalId, car().revisions.first { it.number == 1 }.definitionId)
            click("draft-continue")
            awaitTag("draft-banner")
            assertInUse(original, originalMaps)
        }

    @Test
    fun `a car from before the definition library keeps its draft's definition when Rev 0 gets another`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val added = File.createTempFile("added-", ".xdf").apply { deleteOnExit() }
            File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(added, overwrite = true)
            open(added)
            fixture.store.updateCar(carId) { c ->
                c.copy(definitionLibrary = emptyList(), revisions = c.revisions.map { it.copy(definitionId = null) })
            }
            waitForIdle()
            createDraft()
            fixture.controller.openRevision(0)
            waitForIdle()

            click("setup-add-definition")
            click("draft-continue")
            awaitTag("draft-banner")
            waitForIdle()

            assertInUse(original, originalMaps)
        }

    @Test
    fun `a draft finished while a revision is being viewed keeps the draft's definition`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            createDraft()
            pickInBar(other)
            fixture.controller.openRevision(0)
            waitForIdle()

            val finished = fixture.drafts.finish(DraftCar(carId, fixture.store.carDir(carId)), "finished elsewhere")
            waitForIdle()

            assertEquals(entry(other).id, car().revisions.first { it.number == finished.number }.definitionId)
            assertInUse(chosenOther, otherMaps)
        }

    @Test
    fun `clearing a file that is not there changes no revision's definition`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            val second = File(fixture.root, "second.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this) }
            fixture.controller.importRevision(carId, second, "second", null, false, definitionId = entry(other).id)
            fixture.controller.openRevision(1)
            // As File > Open Bin leaves it: Rev. 0's BIN open, Rev. 1's definition still in use.
            fixture.workspace.selectBinFile(fixture.controller.revisionBin(carId, 0))

            fixture.workspace.clearCsvFile()
            fixture.workspace.clearKpFile()

            assertEquals(entry(xdf).id, car().revisions.first { it.number == 0 }.definitionId)
        }

    @Test
    fun `a draft finished without the app, as the agent does it, leaves its own definition in use`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            createDraft()
            pickInBar(other)
            fixture.controller.openRevision(0)
            waitForIdle()

            val projects = StoreBackedDraftProjects(fixture.store, MutableStateFlow(carId))
            DraftService(projects, dispatchers = Inline).use {
                it.finish(DraftCar(carId, fixture.store.carDir(carId)), "finished by the agent")
            }
            waitForIdle()

            assertInUse(chosenOther, otherMaps)
        }

    // ── A choice that cannot be kept ────────────────────────────────────────────────────────────

    /** draft.json is written through draft.json.tmp; a folder in that place makes the write fail on every system. */
    private fun blockDraftWrites() {
        File(fixture.store.carDir(carId), "draft/draft.json.tmp/held").mkdirs()
    }

    @Test
    fun `a pick the draft cannot record is reported in the bar and not put in use`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            createDraft()
            blockDraftWrites()

            pickInBar(other)

            assertTrue(other.name in textUnder("draft-error"), textUnder("draft-error"))
            assertInUse(original, originalMaps)
            assertEquals(xdf.name, textUnder("draft-context-def"))
        }

    @Test
    fun `a Use the draft cannot record is reported in Setup and not put in use`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            open(registerOther = true)
            createDraft()
            blockDraftWrites()

            useInSetup(other)

            assertTrue(onAllNodes(androidx.compose.ui.test.hasText("Could not use other.xdf", substring = true)).fetchSemanticsNodes().isNotEmpty())
            assertInUse(original, originalMaps)
        }

    private val refusingAdd = module {
        single<AppProjectRepository> {
            object : AppProjectRepository by get<AppProjectController>() {
                override fun addDefinition(carId: String, definitions: CarDefinitions) =
                    throw IOException("No space left on device")
            }
        }
    }

    @Test
    fun `an add that fails in the draft bar says so with a draft open`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val added = File.createTempFile("added-", ".xdf").apply { deleteOnExit() }
            open(added, modules = listOf(refusingAdd))
            createDraft()

            click("draft-context-def")
            click("draft-def-add")

            assertEquals("Could not add ${added.name}: No space left on device", textUnder("draft-error"))
            assertInUse(original, originalMaps)
        }

    @Test
    fun `an add that fails in the draft bar says so while viewing a revision`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val added = File.createTempFile("added-", ".xdf").apply { deleteOnExit() }
            open(added, modules = listOf(refusingAdd))

            click("draft-context-def")
            click("draft-def-add")

            assertEquals("Could not add ${added.name}: No space left on device", textUnder("draft-bar-reason"))
            assertInUse(original, originalMaps)
        }
}
