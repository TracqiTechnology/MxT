package ui.screens.projects

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.Detection
import data.project.FoundDefinitions
import di.FakeAppProjectRepository
import di.FakeCalibrationRepository
import di.FakeCarLogLibraryRepository
import di.TestDispatcherProvider
import domain.port.AppProjectRepository
import domain.port.RecordingCoordinator
import ecu.api.CalibrationStrategy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.CoroutineScope
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The calibration-strategy question of the quick BIN start, at the state-holder level: the MED17 fixtures that
 * would drive it through the window are private data, which the public replay runs do not have.
 */
class QuickCarStrategyTest {

    private class Started(val setup: CarSetup, val profileName: String?, val family: EcuPlatform)

    private class Harness(family: EcuPlatform, recommended: CalibrationStrategy?, profiles: Boolean) {
        val started = mutableListOf<Started>()
        private val bin = File.createTempFile("quick-strategy", ".bin").apply { writeBytes(ByteArray(64) { it.toByte() }); deleteOnExit() }
        val file: File get() = bin
        private val fake = FakeAppProjectRepository()
        private val profile = data.profile.ConfigurationProfile(name = "DS1 profile", ecuPlatform = family.name)
        val repo: AppProjectRepository = object : AppProjectRepository by fake {
            override fun detectEcuForBin(bin: File) = Detection(
                families = listOf(family), profiles = if (profiles) listOf(profile) else emptyList(), matchedPartNumber = null,
                definitions = FoundDefinitions(), reasons = emptyList(),
            )
            override fun startCarFromBin(
                bin: File, name: String, family: EcuPlatform, definitions: CarDefinitions,
                profileName: String?, partNumber: String?, setup: CarSetup, profileSource: String?,
            ): Car {
                started += Started(setup, profileName, family)
                return Car(id = "c1", customerId = "unfiled", name = name, family = family, createdAt = "2026-12-19T00:00:00Z", setup = setup)
            }
            override fun openCar(id: String) {}
        }
        private val calibration = object : domain.port.CalibrationRepository by FakeCalibrationRepository() {
            override fun supportsCalibrationStrategies(family: EcuPlatform) =
                ecu.registry.EcuModules.forPlatform(family).calibrationStrategies != null
            override suspend fun recommendStrategy(family: EcuPlatform, definitions: CarDefinitions) = recommended
        }
        val quick: QuickStart
        init {
            val unconfined = UnconfinedTestDispatcher()
            val coordinator = RecordingCoordinator(repo, FakeCarLogLibraryRepository(), TestDispatcherProvider(unconfined))
            quick = QuickStart(
                repo, coordinator, NavigationState(), calibration,
                CoroutineScope(unconfined), io = unconfined, cpu = unconfined,
            )
        }
    }

    @Test
    fun `MED17 with no recommendation asks which strategy and makes nothing until answered`() {
        val h = Harness(EcuPlatform.MED17, recommended = null, profiles = true)
        h.quick.openFile(h.file)
        val dialog = h.quick.dialog
        assertTrue(dialog is QuickDialog.Strategy, "dialog was $dialog")
        assertEquals(EcuPlatform.MED17, dialog.family)
        assertTrue(h.started.isEmpty(), "a car was made before the answer")
        h.quick.chooseStrategy(CalibrationStrategy.DS1)
        assertEquals(CalibrationStrategy.DS1, h.started.single().setup.calibrationStrategy)
        assertEquals("DS1 profile", h.started.single().profileName)
        assertNull(h.quick.dialog)
    }

    @Test
    fun `choosing OEM makes a car with that strategy and no profile`() {
        val h = Harness(EcuPlatform.MED17, recommended = null, profiles = true)
        h.quick.openFile(h.file)
        h.quick.chooseStrategy(CalibrationStrategy.OEM)
        assertEquals(CalibrationStrategy.OEM, h.started.single().setup.calibrationStrategy)
        assertEquals(Car.NO_PROFILE, h.started.single().profileName)
    }

    @Test
    fun `Cancel at the strategy question makes no car`() {
        val cancelled = Harness(EcuPlatform.MED17, recommended = null, profiles = false)
        cancelled.quick.openFile(cancelled.file)
        assertTrue(cancelled.quick.dialog is QuickDialog.Strategy)
        cancelled.quick.dismiss()
        assertNull(cancelled.quick.dialog)
        assertTrue(cancelled.started.isEmpty())
    }

    @Test
    fun `a recommendation is confirmed without asking`() {
        val h = Harness(EcuPlatform.MED17, recommended = CalibrationStrategy.DS1, profiles = true)
        h.quick.openFile(h.file)
        assertNull(h.quick.dialog)
        assertEquals(CalibrationStrategy.DS1, h.started.single().setup.calibrationStrategy)
    }

    @Test
    fun `a family with no strategies is never asked`() {
        val h = Harness(EcuPlatform.ME7, recommended = null, profiles = false)
        h.quick.openFile(h.file)
        assertNull(h.quick.dialog)
        assertNull(h.started.single().setup.calibrationStrategy)
        assertEquals(EcuPlatform.ME7, h.started.single().family)
    }
}
