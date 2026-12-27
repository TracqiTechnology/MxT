package data.project

import data.model.EcuPlatform
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import java.io.File
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnprofiledCarSettingsTest {
    @Test
    fun `unprofiled MED17 keeps family settings after an unrelated hardware edit and reopen`(@TempDir directory: File) {
        val store = ProjectStore(directory)
        val customer = store.addCustomer("Workshop")
        val bin = File(directory, "rs3.bin").apply { writeBytes("test\u00008V0907404E\u0000".toByteArray(Charsets.US_ASCII)) }
        val car = store.createCar(customer.id, "RS3", EcuPlatform.MED17, bin, CarDefinitions(), Car.NO_PROFILE, null)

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
    fun `other MED17 engines and logger only cars keep generic engine settings`(@TempDir directory: File) {
        val store = ProjectStore(directory)
        val customer = store.addCustomer("Workshop")
        val bin = File(directory, "other.bin").apply { writeBytes("test\u00004G0906014C\u0000".toByteArray(Charsets.US_ASCII)) }
        val withBin = store.createCar(customer.id, "Other", EcuPlatform.MED17, bin, CarDefinitions(), Car.NO_PROFILE, null)
        val withoutBin = store.createCarWithoutBin(customer.id, "Logger", EcuPlatform.MED17, null, CarDefinitions(), Car.NO_PROFILE, null)

        assertGenericMed17Defaults(withBin)
        assertGenericMed17Defaults(withoutBin)
    }

    @Test
    fun `another valid prefix also gets the 2 point 5 TFSI settings`(@TempDir directory: File) {
        val store = ProjectStore(directory)
        val customer = store.addCustomer("Workshop")
        val bin = File(directory, "other-prefix.bin").apply { writeBytes("test\u00009Z9907404X\u0000".toByteArray(Charsets.US_ASCII)) }
        val car = store.createCar(customer.id, "Other prefix", EcuPlatform.MED17, bin, CarDefinitions(), Car.NO_PROFILE, null)
        val settings = requireNotNull(car.setup.settings).primaryFueling

        assertEquals(2.48, settings.displacement)
        assertEquals(5, settings.numCylinders)
        assertEquals(145.0, settings.fuelInjectorSize)
        for (family in listOf(EcuPlatform.ME7, EcuPlatform.MED9)) {
            val other = store.createCar(customer.id, family.name, family, bin, CarDefinitions(), Car.NO_PROFILE, null)
            assertNull(other.setup.settings, "An MED17 part number must not seed ${family.name} settings")
        }
    }

    @Test
    @Tag("internal-fixture")
    fun `a full S6 read cannot inherit the RS3 profile or engine defaults`(@TempDir directory: File) {
        val relativeFolder = "med17/4.0T-S6-4G0906014C"
        val fixtureFolder = assertNotNull(
            listOfNotNull(
                System.getProperty("mxt.internal.fixtures")?.let { File(it, relativeFolder) },
                File("../me7-internal", relativeFolder),
                File("../../me7-internal", relativeFolder),
            ).firstOrNull(File::isDirectory),
            "Private 4G0906014C fixture directory missing under mxt.internal.fixtures",
        )
        val source = assertNotNull(
            File(fixtureFolder, "pcmflash_4G0906014C__0006.bin").takeIf(File::isFile),
            "Private 4G0906014C full read 0006 is missing",
        )
        val bin = source.copyTo(File(directory, "S6.bin"))
        val store = ProjectStore(File(directory, "projects"))
        val customer = store.addCustomer("Workshop")

        val detection = EcuDetector.detect(bin)
        assertNull(detection.preselectedProfile)
        assertTrue(detection.profiles.isEmpty())
        val car = store.createCar(customer.id, "S6", EcuPlatform.MED17, bin, CarDefinitions(), Car.NO_PROFILE, null)
        assertEquals(Car.NO_PROFILE, car.profileName)
        assertGenericMed17Defaults(car)
    }

    private fun assertGenericMed17Defaults(car: Car) {
        val settings = requireNotNull(car.setup.settings).primaryFueling
        assertEquals(2.6976, settings.displacement)
        assertEquals(6, settings.numCylinders)
        assertEquals(349.0, settings.fuelInjectorSize)
        assertEquals(0.7135, settings.gasolineGramsPerCcm)
        assertEquals(14.7, settings.stoichiometricAfr)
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
