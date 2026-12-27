package data.project

import data.model.EcuPlatform
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import java.io.File
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals

class UnprofiledCarSettingsTest {
    @Test
    fun `unprofiled MED17 keeps family settings after an unrelated hardware edit and reopen`(@TempDir directory: File) {
        val store = ProjectStore(directory)
        val customer = store.addCustomer("Workshop")
        val car = store.createCarWithoutBin(customer.id, "RS3", EcuPlatform.MED17, null, CarDefinitions(), Car.NO_PROFILE, null)

        fun verifySettings(store: ProjectStore, editHardware: Boolean) {
            AppProjectController(store).use { projects ->
                StoreCarSettingsRepository(projects, car.id).use { repository ->
                    val settings = repository.loadPrimaryFuelingSettings()
                    assertEquals(2.48, settings.displacement)
                    assertEquals(5, settings.numCylinders)
                    assertEquals(0.7135, settings.gasolineGramsPerCubicCentimeter)
                    assertEquals(14.7, settings.stoichiometricAfr)
                    assertEquals(145.0, settings.fuelInjectorSize)
                    if (editHardware) repository.updateHardware { it.copy(portCcMinAt3Bar = 360.0) }
                }
            }
        }

        verifySettings(store, editHardware = true)
        verifySettings(ProjectStore(directory), editHardware = false)
    }

    @Test
    fun `an existing MED17 car without settings retains its previous defaults`(@TempDir directory: File) {
        val store = ProjectStore(directory)
        val customer = store.addCustomer("Workshop")
        val car = store.createCarWithoutBin(customer.id, "Legacy RS3", EcuPlatform.MED17, null, CarDefinitions(), Car.NO_PROFILE, null)
        store.updateCar(car.id) { it.copy(setup = it.setup.copy(settings = null)) }

        AppProjectController(ProjectStore(directory)).use { projects ->
            StoreCarSettingsRepository(projects, car.id).use { repository ->
                val settings = repository.loadPrimaryFuelingSettings()
                assertEquals(2.6976, settings.displacement)
                assertEquals(349.0, settings.fuelInjectorSize)
                assertEquals(0.700, settings.gasolineGramsPerCubicCentimeter)
                assertEquals(14.7, settings.stoichiometricAfr)
            }
        }
    }

}
