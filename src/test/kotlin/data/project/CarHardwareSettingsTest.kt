package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.PrimaryFuelingConfig
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The car's hardware and the numbers the calculator pages keep are one value, per car, saved in `car.json`. */
class CarHardwareSettingsTest {

    private fun ProjectStore.newCar(family: EcuPlatform, name: String = family.name, setup: CarSetup = CarSetup()) =
        createCarWithoutBin(
            customers.value.firstOrNull()?.id ?: addCustomer("Shop").id,
            name, family, null, CarDefinitions(), null, null, setup = setup,
        )

    private fun ProjectStore.car(id: String) = cars.value.single { it.id == id }

    @Test
    fun `a size set on the car is the size of every page, for that car alone and after a restart`(@TempDir dir: File) {
        val store = ProjectStore(dir)
        val s4 = store.newCar(EcuPlatform.ME7)
        val rs3 = store.newCar(EcuPlatform.MED17)
        val controller = AppProjectController(store)
        val a = StoreCarSettingsRepository(controller, s4.id)
        val b = StoreCarSettingsRepository(controller, rs3.id)

        a.updateHardware { it.copy(injectorCcMin = 630.0, mafHousingMm = 85.0) }
        b.updateHardware { it.copy(portCcMinAt3Bar = 360.0, directCcMinAt100Bar = 1400.0, pressureSensorsBar = 4) }

        assertEquals(630.0, a.primaryFuelingSettings.value.fuelInjectorSize)
        assertEquals(630.0, a.openLoopSettings.value.fuelInjectorSize)
        assertEquals(360.0, b.dualInjectionSettings.value.portInjectorFlowRateCcMin)
        assertEquals(1400.0, b.dualInjectionSettings.value.directInjectorFlowRateCcMin)
        assertEquals(349.0, b.primaryFuelingSettings.value.fuelInjectorSize)

        val reopened = ProjectStore(dir)
        assertEquals(CarHardware(injectorCcMin = 630.0, mafHousingMm = 85.0), reopened.car(s4.id).setup.hardware)
        assertEquals(
            CarHardware(
                portCcMinAt3Bar = 360.0,
                directCcMinAt100Bar = 1400.0,
                pressureSensorsBar = 4,
                displacementUnset = true,
                cylindersUnset = true,
            ),
            reopened.car(rs3.id).setup.hardware,
        )
        assertEquals(630.0, reopened.car(s4.id).setup.settings!!.openLoopFueling.fuelInjectorSize)
        a.close(); b.close(); controller.close()
    }

    @Test
    fun `a later save of other fields, or a profile, does not put another size back`(@TempDir dir: File) {
        val store = ProjectStore(dir)
        val car = store.newCar(EcuPlatform.ME7)
        val controller = AppProjectController(store)
        val settings = StoreCarSettingsRepository(controller, car.id)
        val stale = settings.loadPrimaryFuelingSettings()
        settings.updateHardware { it.copy(injectorCcMin = 630.0) }

        settings.savePrimaryFuelingSettings(stale.copy(airDensity = 1.2))
        assertEquals(630.0, settings.primaryFuelingSettings.value.fuelInjectorSize)
        assertEquals(1.2, settings.primaryFuelingSettings.value.airDensity)

        controller.autoApplyProfileForCar(
            car.id,
            ConfigurationProfile(name = "stock", primaryFueling = PrimaryFuelingConfig(fuelInjectorSize = 440.0)),
            emptyList(),
        )
        assertEquals(630.0, settings.primaryFuelingSettings.value.fuelInjectorSize)
        assertEquals(630.0, ProjectStore(dir).car(car.id).setup.settings!!.primaryFueling.fuelInjectorSize)
        settings.close(); controller.close()
    }

    @Test
    fun `clearing a size takes its number out of the pages and it does not come back`(@TempDir dir: File) {
        val store = ProjectStore(dir)
        val car = store.newCar(EcuPlatform.ME7)
        val controller = AppProjectController(store)
        val settings = StoreCarSettingsRepository(controller, car.id)
        settings.updateHardware { it.copy(injectorCcMin = 630.0) }

        settings.updateHardware { it.copy(injectorCcMin = null) }

        assertNull(settings.hardware.value.injectorCcMin)
        assertEquals(349.0, settings.primaryFuelingSettings.value.fuelInjectorSize)
        assertEquals(349.0, settings.openLoopSettings.value.fuelInjectorSize)
        assertNull(ProjectStore(dir).car(car.id).setup.hardware.injectorCcMin)
        settings.close(); controller.close()
    }

    @Test
    fun `an entered size equal to the default stays said`(@TempDir dir: File) {
        val store = ProjectStore(dir)
        val car = store.newCar(EcuPlatform.ME7)
        val controller = AppProjectController(store)
        val settings = StoreCarSettingsRepository(controller, car.id)

        settings.updateHardware { it.copy(injectorCcMin = 349.0) }

        assertEquals(349.0, ProjectStore(dir).car(car.id).setup.hardware.injectorCcMin)
        settings.close(); controller.close()
    }

    @Test
    fun `picking a size settles two sizes from before`(@TempDir dir: File) {
        val store = ProjectStore(dir)
        val conflict = CarHardware(legacyInjectorConflict = LegacyInjectorConflict(630.0, 720.0))
        val car = store.newCar(EcuPlatform.ME7, setup = CarSetup(settings = ConfigurationProfile(), hardware = conflict))
        val controller = AppProjectController(store)
        val settings = StoreCarSettingsRepository(controller, car.id)
        assertEquals(630.0, settings.primaryFuelingSettings.value.fuelInjectorSize)
        assertEquals(720.0, settings.openLoopSettings.value.fuelInjectorSize)

        settings.updateHardware { it.copy(injectorCcMin = 720.0) }

        assertNull(settings.hardware.value.legacyInjectorConflict)
        assertEquals(720.0, settings.primaryFuelingSettings.value.fuelInjectorSize)
        assertEquals(720.0, settings.openLoopSettings.value.fuelInjectorSize)
        settings.close(); controller.close()
    }

    @Test
    fun `a first-start import takes its hardware from the settings it arrives with`(@TempDir dir: File) {
        val imported = ConfigurationProfile(primaryFueling = PrimaryFuelingConfig(fuelInjectorSize = 440.0))
        val car = ProjectStore(dir).newCar(EcuPlatform.ME7, setup = CarSetup(settings = imported))

        assertEquals(CarHardware(injectorCcMin = 440.0), car.setup.hardware)
        assertEquals(440.0, car.setup.settings!!.openLoopFueling.fuelInjectorSize)
    }

    @Test
    fun `a value no part can have changes nothing`(@TempDir dir: File) {
        val store = ProjectStore(dir)
        val car = store.newCar(EcuPlatform.ME7)
        val controller = AppProjectController(store)
        val settings = StoreCarSettingsRepository(controller, car.id)
        val file = File(store.carDir(car.id), "car.json")
        val before = file.readText()

        for (bad in listOf<(CarHardware) -> CarHardware>(
            { it.copy(injectorCcMin = 0.0) },
            { it.copy(mafHousingMm = Double.NaN) },
            { it.copy(pressureSensorsBar = 6) },
            { it.copy(mapSensor = MapSensorPoints(4.65, 200.0, 0.4, 3000.0)) },
        )) {
            assertFailsWith<IllegalArgumentException> { settings.updateHardware(bad) }
        }

        assertEquals(before, file.readText())
        assertEquals(CarHardware(), settings.hardware.value)
        settings.close(); controller.close()
    }

    @Test
    fun `a failed save shows nothing as saved, and the next one goes through`(@TempDir dir: File) {
        val store = ProjectStore(dir)
        val car = store.newCar(EcuPlatform.ME7)
        val controller = AppProjectController(store)
        val settings = StoreCarSettingsRepository(controller, car.id)
        val mover = ProjectStore.atomicMover
        try {
            ProjectStore.atomicMover = { _, _ -> throw IOException("disk full") }
            assertFailsWith<IOException> { settings.updateHardware { it.copy(injectorCcMin = 630.0) } }
        } finally {
            ProjectStore.atomicMover = mover
        }
        assertNull(settings.hardware.value.injectorCcMin)
        assertEquals(349.0, settings.primaryFuelingSettings.value.fuelInjectorSize)
        assertNull(ProjectStore(dir).car(car.id).setup.hardware.injectorCcMin)

        settings.updateHardware { it.copy(injectorCcMin = 630.0) }
        assertEquals(630.0, ProjectStore(dir).car(car.id).setup.hardware.injectorCcMin)
        settings.close(); controller.close()
    }

    @Test
    fun `the housing a curve was made for is kept with the car`(@TempDir dir: File) {
        val store = ProjectStore(dir)
        val car = store.newCar(EcuPlatform.ME7)
        val controller = AppProjectController(store)
        val settings = StoreCarSettingsRepository(controller, car.id)
        settings.updateHardware { it.copy(mafHousingMm = 85.0) }

        settings.recordMlhfmHousing("curve-a", 73.0)

        assertEquals(mapOf("curve-a" to 73.0), ProjectStore(dir).car(car.id).setup.mlhfmHousingByCurve)
        assertEquals(85.0, ProjectStore(dir).car(car.id).setup.hardware.mafHousingMm)
        assertEquals(mapOf("curve-a" to 73.0), settings.mlhfmHousingByCurve.value)
        settings.close(); controller.close()
    }
}
