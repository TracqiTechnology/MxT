package ui.screens.configuration

import DefinitionMenuActions
import ui.components.DefinitionMenuFeedback
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.PrimaryFuelingConfig
import data.profile.ProfileCatalog
import data.project.CarContext
import data.project.ProjectStore
import di.MxTKoin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #564: loading a profile from Setup or Profiles > Load Profile must atomically update both
 * `car.json` and `<root>/profiles/`, or leave both unchanged and report the reason.
 */
class AtomicLoadProfileTest {

    private val defaultMover = ProjectStore.atomicMover

    @AfterEach
    fun restoreMover() {
        ProjectStore.atomicMover = defaultMover
    }

    private fun writeProfileFile(dir: File, name: String, airDensity: Double): File {
        val file = File(dir, "profile-${name.ifBlank { "blank" }}-$airDensity.mxtprofile.json")
        ProfileCatalog.saveToFile(
            ConfigurationProfile(
                name = name,
                ecuPlatform = EcuPlatform.ME7.name,
                primaryFueling = PrimaryFuelingConfig(airDensity = airDensity),
            ),
            file,
        )
        return file
    }

    private data class StoreSnapshot(
        val carJsonBytes: ByteArray,
        val profileFiles: Map<String, ByteArray>,
        val userProfiles: List<ConfigurationProfile>,
        val resolvedAirDensity: Double?,
    )

    private fun snapshot(fixture: TestCarFixture, carId: String): StoreSnapshot {
        val carFile = File(fixture.store.carDir(carId), "car.json")
        val profilesDir = File(fixture.root, "profiles")
        val files = profilesDir.listFiles { f -> f.isFile }.orEmpty()
            .sortedBy { it.name }
            .associate { it.name to it.readBytes() }
        val ws = fixture.workspace.state.value
        val car = fixture.openCar!!
        val resolved = car.profileFrom(ws.defaultProfiles, ws.userProfiles)
        return StoreSnapshot(
            carJsonBytes = carFile.readBytes(),
            profileFiles = files,
            userProfiles = ws.userProfiles,
            resolvedAirDensity = resolved?.primaryFueling?.airDensity,
        )
    }

    private fun assertSnapshotUnchanged(expected: StoreSnapshot, actual: StoreSnapshot, context: String) {
        assertContentEquals(expected.carJsonBytes, actual.carJsonBytes, "$context: car.json changed")
        assertEquals(expected.profileFiles.keys, actual.profileFiles.keys, "$context: profile files set changed")
        for ((name, bytes) in expected.profileFiles) {
            assertContentEquals(bytes, actual.profileFiles[name], "$context: profile file $name changed")
        }
        assertEquals(expected.userProfiles, actual.userProfiles, "$context: userProfiles changed")
        assertEquals(expected.resolvedAirDensity, actual.resolvedAirDensity, "$context: car.profileFrom changed")
    }

    private fun withSetupVm(fixture: TestCarFixture, block: (ConfigurationViewModel) -> Unit) {
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "atomic-load-profile")
        val vm = scope.get<ConfigurationViewModel> { parametersOf(ctx) }
        try {
            block(vm)
        } finally {
            vm.close()
            scope.close()
        }
    }

    @Test
    fun `Setup load profile with blocked profiles folder leaves car and profile list unchanged and reports reason`(
        @TempDir tempDir: File,
    ) {
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = null, carName = "S4 Setup")
            withSetupVm(fixture) { vm ->
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.11))
                val before = snapshot(fixture, opened.car.id)
                assertEquals(1.11, before.resolvedAirDensity)

                // Block replacing the existing user profile .tmp in a cross-platform (Windows + POSIX) way.
                val kept = File(fixture.root, "profiles").listFiles { f -> f.isFile }.orEmpty().single()
                val blocker = File(kept.parentFile, kept.name + ".tmp")
                assertTrue(File(blocker, "held").mkdirs())

                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.33))

                val status = vm.uiState.value.profileStatusMessage
                assertNotNull(status, "Setup must report a status message on failure")
                assertTrue(status.contains("Failed to load profile"), "Expected failure reason, got: $status")
                assertSnapshotUnchanged(before, snapshot(fixture, opened.car.id), "Setup blocked profiles")
            }
        }
    }

    @Test
    fun `Setup load profile with blocked car json leaves car and profile list unchanged and reports reason`(
        @TempDir tempDir: File,
    ) {
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = null, carName = "S4 CarBlocked")
            withSetupVm(fixture) { vm ->
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.11))
                val before = snapshot(fixture, opened.car.id)
                assertEquals(1.11, before.resolvedAirDensity)

                val blocker = File(fixture.store.carDir(opened.car.id), "car.json.tmp")
                assertTrue(File(blocker, "held").mkdirs())

                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.33))

                val status = vm.uiState.value.profileStatusMessage
                assertNotNull(status, "Setup must report a status message on failure")
                assertTrue(status.contains("Failed to load profile"), "Expected failure reason, got: $status")
                assertSnapshotUnchanged(before, snapshot(fixture, opened.car.id), "Setup blocked car.json")
            }
        }
    }

    @Test
    fun `Setup load profile with blank profile name leaves car and profile list unchanged and reports reason`(
        @TempDir tempDir: File,
    ) {
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = null, carName = "S4 BlankName")
            withSetupVm(fixture) { vm ->
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.11))
                val before = snapshot(fixture, opened.car.id)

                vm.onLoadProfileFile(writeProfileFile(tempDir, "   ", airDensity = 1.33))

                val status = vm.uiState.value.profileStatusMessage
                assertNotNull(status, "Setup must report a status message for blank profile name")
                assertTrue(status.contains("Failed to load profile"), "Expected failure reason, got: $status")
                assertSnapshotUnchanged(before, snapshot(fixture, opened.car.id), "Setup blank name")
            }
        }
    }

    @Test
    fun `Menu load profile failing when replacing same-named user profile leaves car and profile list unchanged`(
        @TempDir tempDir: File,
    ) {
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = null, carName = "S4 Menu")
            val feedback = DefinitionMenuFeedback()
            val menu = DefinitionMenuActions(fixture.workspace, feedback)

            menu.loadProfile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.11))
            val before = snapshot(fixture, opened.car.id)
            assertEquals(1.11, before.resolvedAirDensity)

            // Fail only when moving the new 1.33 profile into place under profiles/.
            ProjectStore.atomicMover = { source, target ->
                if (target.fileName.toString().endsWith(".mxtprofile.json") &&
                    Files.readString(source).contains("1.33")
                ) {
                    throw IOException("simulated profile replace failure")
                }
                defaultMover(source, target)
            }

            menu.loadProfile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.33))

            val reason = feedback.pending?.message
            assertNotNull(reason, "Menu must report failure reason")
            assertTrue(reason.contains("Failed to load profile"), "Expected failure reason, got: $reason")
            assertTrue(reason.contains("simulated profile replace failure"), "Expected cause, got: $reason")
            assertSnapshotUnchanged(before, snapshot(fixture, opened.car.id), "Menu profile replace failure")
        }
    }

    @Test
    fun `Setup load profile failing at car json move rolls back same-named user profile and reports reason`(
        @TempDir tempDir: File,
    ) {
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = null, carName = "S4 Rollback")
            withSetupVm(fixture) { vm ->
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.11))
                val before = snapshot(fixture, opened.car.id)

                ProjectStore.atomicMover = { source, target ->
                    if (target.fileName.toString() == "car.json") {
                        throw IOException("simulated car.json move failure")
                    }
                    defaultMover(source, target)
                }

                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.33))

                val status = vm.uiState.value.profileStatusMessage
                assertNotNull(status, "Setup must report failure reason")
                assertTrue(status.contains("Failed to load profile"), "Expected failure reason, got: $status")
                assertTrue(status.contains("simulated car.json move failure"), "Expected cause, got: $status")
                assertSnapshotUnchanged(before, snapshot(fixture, opened.car.id), "Setup car.json rollback")
            }
        }
    }

    @Test
    fun `an earlier profile that cannot be put back stays beside its file and the reason names it`(
        @TempDir tempDir: File,
    ) {
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = null, carName = "S4 Lost share")
            withSetupVm(fixture) { vm ->
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.11))
                val profile = File(fixture.root, "profiles").listFiles { f -> f.isFile }.orEmpty().single()
                val earlier = profile.readBytes()

                // car.json cannot be replaced, and by then nothing can be moved over the profile either.
                ProjectStore.atomicMover = { source, target ->
                    if (target.fileName.toString() == "car.json") {
                        assertTrue(profile.delete())
                        assertTrue(File(profile, "held").mkdirs())
                        throw IOException("simulated car.json move failure")
                    }
                    defaultMover(source, target)
                }

                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.33))

                val kept = File(profile.parentFile, profile.name + ".bak")
                assertTrue(kept.isFile, "the only copy of the earlier profile must stay")
                assertContentEquals(earlier, kept.readBytes())
                val status = vm.uiState.value.profileStatusMessage
                assertNotNull(status)
                assertTrue(status.contains("simulated car.json move failure"), "Expected cause, got: $status")
                assertTrue(status.contains(kept.name), "Expected the kept file, got: $status")
            }
        }
    }

    @Test
    fun `a kept backup survives loading the same name again until it succeeds twice and leaves no extra backup`(
        @TempDir tempDir: File,
    ) {
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = null, carName = "S4 Kept Backup")
            withSetupVm(fixture) { vm ->
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.11))
                val profilesDir = File(fixture.root, "profiles")
                val profile = profilesDir.listFiles { f -> f.isFile }.orEmpty().single()
                val firstBytes = profile.readBytes()

                ProjectStore.atomicMover = { source, target ->
                    if (target.fileName.toString() == "car.json") {
                        assertTrue(profile.delete())
                        assertTrue(File(profile, "held").mkdirs())
                        throw IOException("simulated car.json move failure")
                    }
                    defaultMover(source, target)
                }
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.22))

                val kept = File(profilesDir, profile.name + ".bak")
                assertTrue(kept.isFile, "first backup must stay")
                assertContentEquals(firstBytes, kept.readBytes())

                // Remove the obstacle and load the same profile name twice cleanly.
                ProjectStore.atomicMover = defaultMover
                assertTrue(profile.deleteRecursively())

                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.33))
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.44))

                assertTrue(kept.isFile, "first kept backup must survive later loads")
                assertContentEquals(firstBytes, kept.readBytes(), "first kept backup bytes must not be overwritten")
                val remainingBackups = profilesDir.listFiles { f -> f.name.contains(".bak") }.orEmpty().map { it.name }.sorted()
                assertEquals(listOf(kept.name), remainingBackups, "no extra backup file may remain after clean loads")
                assertEquals(1, fixture.store.loadUserProfiles().size, "backups must not be listed as user profiles")
            }
        }
    }

    @Test
    fun `two failed profile loads in a row keep both earlier copies under distinct names and report each`(
        @TempDir tempDir: File,
    ) {
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = null, carName = "S4 Two Backups")
            withSetupVm(fixture) { vm ->
                val profilesDir = File(fixture.root, "profiles")
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.11))
                val profile = profilesDir.listFiles { f -> f.isFile }.orEmpty().single()
                val firstBytes = profile.readBytes()

                fun failWithUnrestorableProfile(nextDensity: Double): String {
                    ProjectStore.atomicMover = { source, target ->
                        if (target.fileName.toString() == "car.json") {
                            assertTrue(profile.delete())
                            assertTrue(File(profile, "held").mkdirs())
                            throw IOException("simulated car.json move failure")
                        }
                        defaultMover(source, target)
                    }
                    vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = nextDensity))
                    return assertNotNull(vm.uiState.value.profileStatusMessage)
                }

                val status1 = failWithUnrestorableProfile(1.22)
                val firstBackup = File(profilesDir, profile.name + ".bak")
                assertTrue(firstBackup.isFile)
                assertTrue(status1.contains(firstBackup.name), "First failure must name ${firstBackup.name}, got: $status1")

                // Clear obstacle and install a second version cleanly so a second failure replaces it.
                ProjectStore.atomicMover = defaultMover
                assertTrue(profile.deleteRecursively())
                vm.onLoadProfileFile(writeProfileFile(tempDir, "Stage 1", airDensity = 1.33))
                val secondBytes = profile.readBytes()

                val status2 = failWithUnrestorableProfile(1.44)
                val secondBackup = File(profilesDir, profile.name + ".bak2")
                assertTrue(firstBackup.isFile, "first backup must still exist")
                assertTrue(secondBackup.isFile, "second backup must be kept under a distinct name")
                assertContentEquals(firstBytes, firstBackup.readBytes())
                assertContentEquals(secondBytes, secondBackup.readBytes())
                assertTrue(status2.contains(secondBackup.name), "Second failure must name ${secondBackup.name}, got: $status2")
            }
        }
    }
}
