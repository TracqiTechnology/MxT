package ui.screens.projects

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.Detection
import data.project.FoundDefinitions
import di.FakeAppProjectRepository
import di.FakeCarLogLibraryRepository
import di.TestDispatcherProvider
import domain.port.AppProjectRepository
import domain.port.RecordingCoordinator
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.CoroutineScope
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QuickCarStrategyTest {

    private class Started(val setup: CarSetup, val profileName: String?, val family: EcuPlatform)

    private class Harness(family: EcuPlatform, profiles: Boolean) {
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
        val quick: QuickStart
        init {
            val unconfined = UnconfinedTestDispatcher()
            val coordinator = RecordingCoordinator(repo, FakeCarLogLibraryRepository(), TestDispatcherProvider(unconfined))
            quick = QuickStart(
                repo, coordinator, NavigationState(),
                CoroutineScope(unconfined), io = unconfined, cpu = unconfined,
            )
        }
    }

    @Test
    fun `unmatched MED17 starts without a strategy prompt or an arbitrary profile`() {
        val h = Harness(EcuPlatform.MED17, profiles = false)
        h.quick.openFile(h.file)
        assertNull(h.quick.dialog)
        val car = h.started.single()
        assertEquals(EcuPlatform.MED17, car.family)
        assertEquals(Car.NO_PROFILE, car.profileName)
        assertNull(car.setup.calibrationStrategy)
    }

    @Test
    fun `a matched MED17 profile is kept without storing a strategy`() {
        val h = Harness(EcuPlatform.MED17, profiles = true)
        h.quick.openFile(h.file)
        assertNull(h.quick.dialog)
        assertEquals("DS1 profile", h.started.single().profileName)
        assertNull(h.started.single().setup.calibrationStrategy)
    }
}
