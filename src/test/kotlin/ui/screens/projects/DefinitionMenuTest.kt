package ui.screens.projects

import DefinitionMenuActions
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import domain.port.ProjectWorkspaceRepository
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.assertAll
import support.TestCarFixture
import support.UnreadableFile
import support.runDesktopComposeUiTest
import ui.components.DefinitionMenuFeedback
import ui.components.DraftBanner
import ui.components.LocalDefinitionMenuFeedback
import ui.theme.MxTTheme
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DefinitionMenuTest {
    private val assignments = mapOf("original-slot" to MapAssignment("KFMIRL", "original", "%"))

    private class Definitions(root: File) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(root, "original.xdf"))
        val kp = File("example/me7/kp/8D0907551M-20190711.kp").copyTo(File(root, "original.kp"))
        val csv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(root, "original.csv"))
        val otherXdf = xdf.copyTo(File(root, "other.xdf"))
        val otherKp = kp.copyTo(File(root, "other.kp"))
        val otherCsv = csv.copyTo(File(root, "other.csv"))
    }

    private fun TestCarFixture.open(defs: Definitions, draft: Boolean = false) = openCar(
        family = EcuPlatform.ME7,
        bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(root, "stock.bin")),
        xdf = defs.xdf,
        kp = defs.kp,
        winOlsCsv = defs.csv,
        profileName = Car.NO_PROFILE,
        setup = CarSetup(maps = assignments),
        openDraft = draft,
    ).also { if (!draft) controller.openRevision(0) }

    private fun ComposeUiTest.showBar(
        fixture: TestCarFixture,
        feedback: DefinitionMenuFeedback,
        section: () -> Int = { 0 },
    ) {
        setContent {
            MxTTheme {
                CompositionLocalProvider(LocalDefinitionMenuFeedback provides feedback) {
                    fixture.ProvideKoin { key(section()) { DraftBanner() } }
                }
            }
        }
        onNodeWithTag("draft-context-def").assertTextContains("original.xdf")
    }

    @Test
    fun `menu keeps the draft definition when the draft cannot record a choice`() = checkBlockedMenuWrites(draft = true)

    @Test
    fun `menu keeps the revision definition when the store cannot record a choice`() = checkBlockedMenuWrites(draft = false)

    private fun checkBlockedMenuWrites(draft: Boolean) = runDesktopComposeUiTest(width = 1100, height = 180) {
        TestCarFixture.unconfined().use { fixture ->
            val defs = Definitions(fixture.root)
            val opened = fixture.open(defs, draft)
            val before = requireNotNull(fixture.openCar)
            val draftDefinition = opened.draftCar?.let { fixture.drafts.draftOf(it)?.definitionId }
            val carDir = fixture.store.carDir(before.id)
            val carJson = File(carDir, "car.json")
            val savedCar = carJson.readText()
            val blocker = File(carDir, if (draft) "draft/draft.json.tmp" else "car.json.tmp")
            assertTrue(File(blocker, "held").mkdirs())

            val feedback = DefinitionMenuFeedback()
            val menu = DefinitionMenuActions(fixture.workspace, feedback)
            showBar(fixture, feedback)
            val message = onNodeWithTag(if (draft) "draft-error" else "draft-bar-reason")
            val actions = listOf<Pair<String, () -> Unit>>(
                "Could not use other.xdf: " to { menu.selectXdf(defs.otherXdf) },
                "Could not attach other.kp: " to { menu.openKp(defs.otherKp) },
                "Could not clear the KP: " to { menu.clearKp() },
                "Could not attach other.csv: " to { menu.openCsv(defs.otherCsv) },
                "Could not clear the CSV: " to { menu.clearCsv() },
            )
            for ((prefix, action) in actions) {
                val failure = runOnIdle { runCatching(action).exceptionOrNull() }
                message.assertTextContains(prefix, substring = true)
                message.assertTextContains(blocker.name, substring = true)
                assertNull(failure, "The native callback must return after reporting the error")

                val after = requireNotNull(fixture.openCar)
                assertEquals(before.definitions, after.definitions)
                assertEquals(assignments, after.setup.maps)
                assertEquals(before.revisions, after.revisions)
                assertEquals(savedCar, carJson.readText(), "car.json must remain unchanged")
                assertEquals(draftDefinition, opened.draftCar?.let { fixture.drafts.draftOf(it)?.definitionId })
                val workspace = fixture.workspace.state.value
                assertEquals(defs.xdf, workspace.xdfFile)
                assertEquals(defs.kp, workspace.kpFile)
                assertEquals(defs.csv, workspace.csvFile)
                onNodeWithTag("draft-context-def").assertTextContains("original.xdf")
            }
        }
    }

    @Test
    fun `menu error shows the exception reason and clears on success or section change`() =
        runDesktopComposeUiTest(width = 1100, height = 180) {
            TestCarFixture.unconfined().use { fixture ->
                val defs = Definitions(fixture.root)
                fixture.open(defs)
                var blocked = true
                val workspace = object : ProjectWorkspaceRepository by fixture.workspace {
                    override fun selectXdfFile(file: File) {
                        if (blocked) throw IOException("No space left on device")
                        fixture.workspace.selectXdfFile(file)
                    }
                }
                val feedback = DefinitionMenuFeedback()
                val menu = DefinitionMenuActions(workspace, feedback)
                val section = mutableIntStateOf(0)
                showBar(fixture, feedback) { section.intValue }
                val message = onNodeWithTag("draft-bar-reason")
                val expected = "Could not use other.xdf: No space left on device"

                fun fail() {
                    val failure = runOnIdle { runCatching { menu.selectXdf(defs.otherXdf) }.exceptionOrNull() }
                    message.assertTextContains(expected)
                    assertNull(failure)
                }

                fail()
                System.getenv("MXT_SCREENSHOT_DIR")?.let { directory ->
                    val folder = File(directory).apply { mkdirs() }
                    val image = onNodeWithTag("draft-bar").captureToImage().toAwtImage()
                    ImageIO.write(image, "png", File(folder, "definition-menu-error-1100-dark.png"))
                }
                onNodeWithTag("draft-context-def").performClick()
                onNodeWithTag("draft-def-option-0").performClick()
                message.assertDoesNotExist()

                fail()
                runOnIdle { section.intValue++ }
                message.assertDoesNotExist()

                fail()
                runOnIdle {
                    blocked = false
                    menu.selectXdf(defs.otherXdf)
                }
                onNodeWithTag("draft-context-def").assertTextContains("other.xdf")
                message.assertDoesNotExist()
            }
        }

    /** A car with a profile and a BIN open, and a menu whose reasons the bar shows. */
    private class MenuCar(
        val fixture: TestCarFixture,
        val menu: DefinitionMenuActions,
        val bin: File,
    ) {
        val carDir = fixture.store.carDir(requireNotNull(fixture.openCar).id)
        val carJson = File(carDir, "car.json")
        private val before = snapshot()

        private fun snapshot(): List<Any?> {
            val car = requireNotNull(fixture.openCar)
            val workspace = fixture.workspace.state.value
            return listOf(
                carJson.readText(),
                workspace.binFile,
                car.workingBin,
                car.profileName,
                car.setup,
                bin.readBytes().toList(),
            )
        }

        fun assertCarAsItWas() = assertEquals(before, snapshot(), "the car's BIN and profile must stay as they were")

        fun userProfiles() = fixture.workspace.state.value.userProfiles.map { it.name }
    }

    private fun ComposeUiTest.showMenuCar(fixture: TestCarFixture, draft: Boolean): MenuCar {
        fixture.open(Definitions(fixture.root), draft)
        val feedback = DefinitionMenuFeedback()
        val menu = DefinitionMenuActions(fixture.workspace, feedback)
        showBar(fixture, feedback)
        return MenuCar(fixture, menu, fixture.workspace.state.value.binFile)
    }

    private fun ComposeUiTest.assertReason(tag: String, vararg parts: String, action: () -> Unit) {
        val failure = runOnIdle { runCatching(action).exceptionOrNull() }
        assertNull(failure, "The native callback must return after reporting the error")
        parts.forEach { onNodeWithTag(tag).assertTextContains(it, substring = true) }
    }

    private fun profileFile(root: File, name: String, family: String = "ME7", airDensity: Double = 1.2) =
        File(root, "picked-$family.mxtprofile.json").apply {
            writeText("""{"name":"$name","ecuPlatform":"$family","primaryFueling":{"airDensity":$airDensity}}""")
        }

    private fun blockCarJson(carDir: File): File =
        File(carDir, "car.json.tmp").also { assertTrue(File(it, "held").mkdirs()) }

    @Test
    fun `Open Bin names why a draft's bar could not open a file`() = checkOpenBinFailures(draft = true)

    @Test
    fun `Open Bin names why a revision's bar could not open a file`() = checkOpenBinFailures(draft = false)

    private fun checkOpenBinFailures(draft: Boolean) = runDesktopComposeUiTest(width = 1100, height = 180) {
        TestCarFixture.unconfined().use { fixture ->
            val car = showMenuCar(fixture, draft)
            val tag = if (draft) "draft-error" else "draft-bar-reason"
            val missing = File(fixture.root, "gone.bin")
            val folder = File(fixture.root, "folder.bin").apply { assertTrue(mkdirs()) }
            for (file in listOf(missing, folder)) {
                assertReason(tag, "Could not open ${file.name}: ") { car.menu.openBin(file) }
                car.assertCarAsItWas()
            }

            val good = car.bin.copyTo(File(fixture.root, "other.bin"))
            val blocker = blockCarJson(car.carDir)
            assertReason(tag, "Could not open other.bin: ", blocker.name) { car.menu.openBin(good) }
            car.assertCarAsItWas()
        }
    }

    @Test
    fun `Open Bin names why it could not read a file and keeps the BIN`() =
        runDesktopComposeUiTest(width = 1100, height = 180) {
            TestCarFixture.unconfined().use { fixture ->
                val car = showMenuCar(fixture, draft = false)
                val locked = car.bin.copyTo(File(fixture.root, "locked.bin"))
                UnreadableFile.make(locked).use { unreadable ->
                    assumeFalse(unreadable.skipped, "this user reads every file")
                    assertReason("draft-bar-reason", "Could not open locked.bin: ") { car.menu.openBin(locked) }
                    car.assertCarAsItWas()
                }
            }
        }

    @Test
    fun `Load Profile names why a draft's car did not take the profile`() = checkLoadProfileFailures(draft = true)

    @Test
    fun `Load Profile names why a revision's car did not take the profile`() = checkLoadProfileFailures(draft = false)

    private fun checkLoadProfileFailures(draft: Boolean) = runDesktopComposeUiTest(width = 1100, height = 180) {
        TestCarFixture.unconfined().use { fixture ->
            val car = showMenuCar(fixture, draft)
            val tag = if (draft) "draft-error" else "draft-bar-reason"
            val kept = car.userProfiles()
            fun refused(file: File, vararg parts: String) {
                assertReason(tag, *parts) { car.menu.loadProfile(file) }
                car.assertCarAsItWas()
                assertEquals(kept, car.userProfiles())
            }

            val broken = File(fixture.root, "broken.mxtprofile.json").apply { writeText("{ broken") }
            refused(broken, "Failed to load profile: ")
            refused(File(fixture.root, "gone.mxtprofile.json"), "Failed to load profile: ", "gone.mxtprofile.json")
            refused(profileFile(fixture.root, "Other car", "MED17"), "This profile is for MED17; this car is ME7")
            assertEquals(emptyList(), fixture.store.loadUserProfiles(), "another family's profile is not kept")
            refused(profileFile(fixture.root, " "), "Failed to load profile: A profile needs a name")

            // The profile list's folder cannot be written: nothing of the profile reaches the car.
            val profiles = File(fixture.root, "profiles")
            profiles.deleteRecursively()
            profiles.writeText("not a folder")
            refused(profileFile(fixture.root, "Stage 1"), "Failed to load profile: ")
            assertTrue(profiles.delete())

            val blocker = blockCarJson(car.carDir)
            assertReason(tag, "Failed to load profile: ", blocker.name) {
                car.menu.loadProfile(profileFile(fixture.root, "Stage 1"))
            }
            car.assertCarAsItWas()
        }
    }

    /** A car whose active profile is the user's own "Stage 1", with an air density of 1.11. */
    private fun ComposeUiTest.showCarOnStage1(fixture: TestCarFixture): MenuCar {
        val shown = showMenuCar(fixture, draft = false)
        runOnIdle { shown.menu.loadProfile(profileFile(fixture.root, "Stage 1", airDensity = 1.11)) }
        return MenuCar(fixture, shown.menu, shown.bin)
    }

    /** "Stage 1" in the list, on disk and as the car resolves it. */
    private fun assertStage1(fixture: TestCarFixture, airDensity: Double) {
        val users = fixture.workspace.state.value.userProfiles
        assertEquals(listOf(airDensity), users.map { it.primaryFueling.airDensity })
        assertEquals(listOf(airDensity), fixture.store.loadUserProfiles().map { it.primaryFueling.airDensity })
        assertEquals(airDensity, fixture.openCar?.profileFrom(emptyList(), users)?.primaryFueling?.airDensity)
    }

    @Test
    fun `a profile the car cannot take leaves the one of the same name`() =
        runDesktopComposeUiTest(width = 1100, height = 180) {
            TestCarFixture.unconfined().use { fixture ->
                val car = showCarOnStage1(fixture)
                val blocker = blockCarJson(car.carDir)

                assertReason("draft-bar-reason", "Failed to load profile: ", blocker.name) {
                    car.menu.loadProfile(profileFile(fixture.root, "Stage 1", airDensity = 1.33))
                }

                car.assertCarAsItWas()
                assertStage1(fixture, 1.11)
            }
        }

    @Test
    fun `a disk that fills at the car's write leaves the active profile`() =
        runDesktopComposeUiTest(width = 1100, height = 180) {
            TestCarFixture.unconfined().use { fixture ->
                fixture.open(Definitions(fixture.root))
                // Once the car cannot be written, nothing else can be either.
                var full = false
                var filling = false
                val workspace = object : ProjectWorkspaceRepository by fixture.workspace {
                    override fun addUserProfile(profile: ConfigurationProfile) {
                        if (full) throw IOException("No space left on device")
                        fixture.workspace.addUserProfile(profile)
                    }

                    override fun applyProfileToCar(profile: ConfigurationProfile): String? {
                        if (filling) {
                            full = true
                            throw IOException("No space left on device")
                        }
                        return fixture.workspace.applyProfileToCar(profile)
                    }
                }
                val feedback = DefinitionMenuFeedback()
                val menu = DefinitionMenuActions(workspace, feedback)
                showBar(fixture, feedback)
                runOnIdle { menu.loadProfile(profileFile(fixture.root, "Stage 1", airDensity = 1.11)) }
                val car = MenuCar(fixture, menu, fixture.workspace.state.value.binFile)

                filling = true
                assertReason("draft-bar-reason", "Failed to load profile: No space left on device") {
                    menu.loadProfile(profileFile(fixture.root, "Stage 1", airDensity = 1.33))
                }

                car.assertCarAsItWas()
                assertStage1(fixture, 1.11)
            }
        }

    @Test
    fun `a profile list that cannot replace a profile leaves the car on the earlier one`() =
        runDesktopComposeUiTest(width = 1100, height = 180) {
            TestCarFixture.unconfined().use { fixture ->
                val car = showCarOnStage1(fixture)
                val kept = File(fixture.root, "profiles").listFiles().orEmpty().single()
                val blocker = File(kept.parentFile, kept.name + ".tmp")
                assertTrue(File(blocker, "held").mkdirs())

                assertReason("draft-bar-reason", "Failed to load profile: ", blocker.name) {
                    car.menu.loadProfile(profileFile(fixture.root, "Stage 1", airDensity = 1.33))
                }

                car.assertCarAsItWas()
                assertStage1(fixture, 1.11)
            }
        }

    @Test
    fun `a loaded profile replaces the one of the same name`() = runDesktopComposeUiTest(width = 1100, height = 180) {
        TestCarFixture.unconfined().use { fixture ->
            val car = showCarOnStage1(fixture)

            runOnIdle { car.menu.loadProfile(profileFile(fixture.root, "Stage 1", airDensity = 1.33)) }

            onNodeWithTag("draft-bar-reason").assertDoesNotExist()
            assertStage1(fixture, 1.33)
            assertEquals(1.33, fixture.openCar?.setup?.settings?.primaryFueling?.airDensity)
        }
    }

    @Test
    fun `Load Profile names why it could not read a profile`() = runDesktopComposeUiTest(width = 1100, height = 180) {
        TestCarFixture.unconfined().use { fixture ->
            val car = showMenuCar(fixture, draft = false)
            val locked = profileFile(fixture.root, "Stage 1")
            UnreadableFile.make(locked).use { unreadable ->
                assumeFalse(unreadable.skipped, "this user reads every file")
                assertReason("draft-bar-reason", "Failed to load profile: ") { car.menu.loadProfile(locked) }
                car.assertCarAsItWas()
                assertEquals(emptyList(), car.userProfiles())
            }
        }
    }

    @Test
    fun `Save Profile names why a draft's car could not save`() = checkSaveProfileFailure(draft = true)

    @Test
    fun `Save Profile names why a revision's car could not save`() = checkSaveProfileFailure(draft = false)

    private fun checkSaveProfileFailure(draft: Boolean) = runDesktopComposeUiTest(width = 1100, height = 180) {
        TestCarFixture.unconfined().use { fixture ->
            val car = showMenuCar(fixture, draft)
            // A folder where the file would go refuses the write on Windows and POSIX alike.
            val target = File(fixture.root, "taken.mxtprofile.json").apply { assertTrue(mkdirs()) }
            assertReason(
                if (draft) "draft-error" else "draft-bar-reason",
                "Failed to save profile: ",
                target.name,
            ) { car.menu.saveProfile("Stage 1", target) }
            car.assertCarAsItWas()
        }
    }

    @Test
    fun `a menu action that succeeds clears the older reason`() = runDesktopComposeUiTest(width = 1100, height = 180) {
        TestCarFixture.unconfined().use { fixture ->
            val car = showMenuCar(fixture, draft = false)
            val reason = onNodeWithTag("draft-bar-reason")
            fun fail() = assertReason("draft-bar-reason", "Could not open gone.bin: ") {
                car.menu.openBin(File(fixture.root, "gone.bin"))
            }

            fail()
            val saved = File(fixture.root, "saved.mxtprofile.json")
            runOnIdle { car.menu.saveProfile("Saved here", saved) }
            reason.assertDoesNotExist()
            assertTrue(""""name": "Saved here"""" in saved.readText())

            fail()
            runOnIdle { car.menu.loadProfile(profileFile(fixture.root, "Stage 1")) }
            reason.assertDoesNotExist()
            assertEquals("Stage 1", fixture.openCar?.profileName)
            assertEquals(listOf("Stage 1"), car.userProfiles())

            fail()
            val other = car.bin.copyTo(File(fixture.root, "other.bin"))
            runOnIdle { car.menu.openBin(other) }
            reason.assertDoesNotExist()
            assertEquals(other, fixture.workspace.state.value.binFile)
        }
    }

    @Test
    fun `Save Profile is off and writes nothing while no car is open`() {
        TestCarFixture.unconfined().use { fixture ->
            fixture.open(Definitions(fixture.root))
            val feedback = DefinitionMenuFeedback()
            val menu = DefinitionMenuActions(fixture.workspace, feedback)
            assertTrue(menu.canSaveProfile(fixture.openCar))
            assertFalse(menu.canSaveProfile(null))

            fixture.controller.closeCar()
            val target = File(fixture.root, "none.mxtprofile.json")
            menu.saveProfile("Stage 1", target)

            assertFalse(target.exists(), "without a car there is nothing to save")
            assertNull(feedback.pending)
        }
    }

    @Test
    fun `Clear is off for a sole definition and clearing attachments survives reopening the revision`() {
        TestCarFixture.unconfined().use { fixture ->
            val defs = Definitions(fixture.root)
            val opened = fixture.open(defs)
            val car = requireNotNull(fixture.openCar)
            val menu = DefinitionMenuActions(fixture.workspace, DefinitionMenuFeedback())

            assertFalse(menu.canClearKp(null))
            assertFalse(menu.canClearCsv(null))
            assertAll(
                {
                    assertFalse(
                        menu.canClearKp(car.copy(definitions = CarDefinitions(kp = defs.kp.absolutePath))),
                        "Clear KP is disabled when the KP is the only source",
                    )
                },
                {
                    assertFalse(
                        menu.canClearCsv(car.copy(definitions = CarDefinitions(winOlsCsv = defs.csv.absolutePath))),
                        "Clear CSV is disabled when the CSV is the only source",
                    )
                },
            )
            assertTrue(menu.canClearKp(car.copy(definitions = CarDefinitions())))
            assertTrue(menu.canClearCsv(car.copy(definitions = CarDefinitions())))

            assertTrue(menu.canClearKp(car))
            menu.clearKp()
            fixture.controller.closeCar()
            fixture.controller.openCar(opened.car.id)
            fixture.controller.openRevision(0)
            val withoutKp = requireNotNull(fixture.openCar)
            assertNull(withoutKp.definitions.kp)
            assertEquals("", fixture.workspace.state.value.kpFile.path)

            assertTrue(menu.canClearCsv(withoutKp))
            menu.clearCsv()
            fixture.controller.closeCar()
            fixture.controller.openCar(opened.car.id)
            fixture.controller.openRevision(0)
            val withoutCsv = requireNotNull(fixture.openCar)
            assertEquals(CarDefinitions(xdf = defs.xdf.absolutePath), withoutCsv.definitions)
            assertEquals("", fixture.workspace.state.value.csvFile.path)
        }
    }

    @Test
    fun `a KP beside a WinOLS CSV can be cleared, and the CSV left in use is on the library and the open revision`() {
        TestCarFixture.unconfined().use { fixture ->
            val defs = Definitions(fixture.root)
            val opened = fixture.openCar(
                family = EcuPlatform.ME7,
                bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin")),
                kp = defs.kp,
                winOlsCsv = defs.csv,
                profileName = Car.NO_PROFILE,
            )
            fixture.controller.openRevision(0)
            val menu = DefinitionMenuActions(fixture.workspace, DefinitionMenuFeedback())

            assertTrue(menu.canClearCsv(fixture.openCar))
            assertTrue(menu.canClearKp(fixture.openCar), "Clear KP is off although the CSV stays")
            menu.clearKp()
            fixture.controller.closeCar()
            fixture.controller.openCar(opened.car.id)

            val car = requireNotNull(fixture.openCar)
            assertEquals(CarDefinitions(winOlsCsv = defs.csv.absolutePath), car.definitions)
            val entry = car.definitionLibrary.single { it.definitions == car.definitions }
            assertEquals(entry.id, car.revisions.single().definitionId)
            assertFalse(menu.canClearCsv(car), "Clear CSV would leave the car with no definition")
        }
    }
}
