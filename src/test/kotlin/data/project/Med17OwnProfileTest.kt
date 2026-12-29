package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.DualInjectionConfig
import data.profile.OpenLoopFuelingConfig
import data.profile.PrimaryFuelingConfig
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a MED17 car takes from a profile its tuner saved: the density (#609) and the engine (#611), and nothing nobody typed. */
class Med17OwnProfileTest {

    private class Bench(val dir: File) : AutoCloseable {
        val store = ProjectStore(dir)
        val controller = AppProjectController(store)
        private val customer = store.addCustomer("Shop").id

        fun newCar(name: String, own: ConfigurationProfile? = null): Car {
            val bin = File(dir, "$name.bin").apply { writeBytes(ByteArray(4096)) }
            return controller.createCar(
                customerId = customer, name = name, family = EcuPlatform.MED17, stockBin = bin,
                definitions = CarDefinitions(), profileName = own?.name ?: Car.NO_PROFILE, partNumber = null,
                profileSource = own?.let { Car.USER_PROFILE },
            ).also { controller.openCar(it.id) }
        }

        fun car(id: String) = store.cars.value.single { it.id == id }
        fun engine(id: String) = car(id).setup.settings!!.primaryFueling
        fun hardware(id: String) = car(id).setup.hardware

        fun <T> settings(id: String, use: (StoreCarSettingsRepository) -> T): T {
            val settings = StoreCarSettingsRepository(controller, id)
            return try { use(settings) } finally { settings.close() }
        }

        /** Types as the Injectors page saves it: the value, and that it is no longer not set. */
        fun type(id: String, litres: Double? = null, cylinders: Int? = null) = settings(id) { settings ->
            if (litres != null) {
                settings.updateHardware { it.copy(displacementUnset = false) }
                settings.savePrimaryFuelingSettings(settings.loadPrimaryFuelingSettings().copy(displacement = litres))
            }
            if (cylinders != null) {
                settings.updateHardware { it.copy(cylindersUnset = false) }
                settings.savePrimaryFuelingSettings(settings.loadPrimaryFuelingSettings().copy(numCylinders = cylinders))
            }
        }

        /** The car's profile, saved to a file and loaded again. */
        fun saved(id: String, name: String): ConfigurationProfile {
            val file = File(dir, "$name.mxtprofile.json")
            controller.saveProfileToFile(controller.exportCarProfile(id, name, emptyList()), file).getOrThrow()
            return controller.loadProfileFromFile(file).getOrThrow()
        }

        fun pick(id: String, profile: ConfigurationProfile) {
            assertEquals(null, controller.applyProfileForCar(id, profile, emptyList()))
        }

        fun bundled(marker: String): ConfigurationProfile =
            controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.MED17.name && it.name.contains(marker)
            }

        fun newBundledCar(name: String, profile: ConfigurationProfile): Car {
            val bin = File(dir, "$name.bin").apply { writeBytes(ByteArray(4096)) }
            return controller.createCar(
                customerId = customer, name = name, family = EcuPlatform.MED17, stockBin = bin,
                definitions = CarDefinitions(), profileName = profile.name, partNumber = null,
                profileSource = Car.BUNDLED_PROFILE,
            ).also { controller.openCar(it.id) }
        }

        fun directFlow(id: String): Double = settings(id) { it.loadDualInjectionSettings().directInjectorFlowRateCcMin }

        override fun close() = controller.close()
    }

    private fun ConfigurationProfile.densities() = listOf(
        primaryFueling.e0Density, primaryFueling.gasolineGramsPerCcm, openLoopFueling.gasolineGramsPerCcm,
    )

    private val own = ConfigurationProfile(
        name = "Shop E10",
        ecuPlatform = EcuPlatform.MED17.name,
        primaryFueling = PrimaryFuelingConfig(
            displacement = 2.48, numCylinders = 5, e0Density = 0.7135, gasolineGramsPerCcm = 0.7135,
        ),
        openLoopFueling = OpenLoopFuelingConfig(gasolineGramsPerCcm = 0.7135),
        dualInjection = DualInjectionConfig(directInjectorFlowRateCcMin = 1333.0),
    )

    @Test
    fun `a new car opens on its own profile's density, whatever is saved before its maps load`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            bench.controller.addUserProfile(own)

            val sized = bench.newCar("Sized first", own)
            bench.settings(sized.id) { it.updateHardware { hw -> hw.copy(portCcMinAt3Bar = 500.0) } }
            val filtered = bench.newCar("Filtered first", own)
            bench.settings(filtered.id) { it.saveFuelTrimSettings(it.loadFuelTrimSettings().copy(minimumSamples = 7)) }
            val untouched = bench.newCar("Maps first", own)

            for (car in listOf(sized, filtered, untouched)) {
                bench.controller.autoApplyProfileForCar(car.id, own, emptyList())
                assertEquals(listOf(0.7135, 0.7135, 0.7135), bench.car(car.id).setup.settings!!.densities(), car.name)
                assertEquals(2.48 to 5, bench.engine(car.id).let { it.displacement to it.numCylinders }, car.name)
            }
            assertEquals(500.0, bench.hardware(sized.id).portCcMinAt3Bar)
        }
    }

    @Test
    fun `a density typed on the car before its maps load stays`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            bench.controller.addUserProfile(own)
            val car = bench.newCar("Typed", own)
            bench.settings(car.id) { it.savePrimaryFuelingSettings(it.loadPrimaryFuelingSettings().copy(e0Density = 0.755)) }

            bench.controller.autoApplyProfileForCar(car.id, own, emptyList())

            assertEquals(0.755, bench.engine(car.id).e0Density)
        }
    }

    @Test
    fun `a profile saved with only the displacement typed brings no cylinder count`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val source = bench.newCar("Source")
            bench.type(source.id, litres = 4.0)
            val profile = bench.saved(source.id, "4.0 only")

            val blank = bench.newCar("Blank")
            bench.pick(blank.id, profile)
            assertEquals(4.0, bench.engine(blank.id).displacement)
            assertFalse(bench.hardware(blank.id).displacementUnset)
            assertTrue(bench.hardware(blank.id).cylindersUnset, "nobody typed a cylinder count")

            val eight = bench.newCar("Eight")
            bench.type(eight.id, litres = 4.2, cylinders = 8)
            bench.pick(eight.id, profile)
            assertEquals(4.0 to 8, bench.engine(eight.id).let { it.displacement to it.numCylinders })
            assertFalse(bench.hardware(eight.id).cylindersUnset)

            // A car made with it, and a profile saved from that one, still say what is missing.
            bench.controller.addUserProfile(profile)
            val made = bench.newCar("Made with it", profile)
            bench.controller.autoApplyProfileForCar(made.id, profile, emptyList())
            assertEquals(4.0, bench.engine(made.id).displacement)
            assertFalse(bench.hardware(made.id).displacementUnset)
            assertTrue(bench.hardware(made.id).cylindersUnset)
            bench.pick(eight.id, bench.saved(made.id, "Saved again"))
            assertEquals(4.0 to 8, bench.engine(eight.id).let { it.displacement to it.numCylinders })

            // Typed at last, the count is in the next profile.
            bench.type(made.id, cylinders = 8)
            bench.pick(blank.id, bench.saved(made.id, "Complete"))
            assertEquals(4.0 to 8, bench.engine(blank.id).let { it.displacement to it.numCylinders })
            assertFalse(bench.hardware(blank.id).cylindersUnset)
        }
    }

    @Test
    fun `a profile saved with only the cylinders typed brings them, six included, and no displacement`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val source = bench.newCar("Source")
            bench.type(source.id, cylinders = 6)
            val profile = bench.saved(source.id, "Six only")

            val five = bench.newCar("Five")
            bench.type(five.id, litres = 2.48, cylinders = 5)
            bench.pick(five.id, profile)
            assertEquals(2.48 to 6, bench.engine(five.id).let { it.displacement to it.numCylinders })

            val blank = bench.newCar("Blank")
            bench.pick(blank.id, profile)
            assertEquals(6, bench.engine(blank.id).numCylinders)
            assertFalse(bench.hardware(blank.id).cylindersUnset)
            assertTrue(bench.hardware(blank.id).displacementUnset, "nobody typed a displacement")
        }
    }

    @Test
    fun `the injector sizes of the profile a car was made with give way to those of the next one`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            bench.controller.addUserProfile(own)
            val car = bench.newCar("Made with 1333", own)
            bench.controller.autoApplyProfileForCar(car.id, own, emptyList())
            assertEquals(1333.0, bench.settings(car.id) { it.loadDualInjectionSettings().directInjectorFlowRateCcMin })
            assertNull(bench.hardware(car.id).directCcMinAt100Bar, "nobody said what is fitted")

            bench.pick(car.id, own.copy(name = "Bigger", dualInjection = DualInjectionConfig(directInjectorFlowRateCcMin = 1500.0)))

            assertEquals(1500.0, bench.settings(car.id) { it.loadDualInjectionSettings().directInjectorFlowRateCcMin })
        }
    }

    @Test
    fun `a car with nothing saved takes a partial profile without the default`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val source = bench.newCar("Source")
            bench.type(source.id, litres = 4.0)
            // Its profile was never applied: a car made before cars started with their profile's settings.
            val car = bench.newCar("From before")
            bench.controller.updateCarSetup(car.id) { CarSetup() }

            bench.pick(car.id, bench.saved(source.id, "4.0 only"))

            assertEquals(4.0, bench.engine(car.id).displacement)
            assertFalse(bench.hardware(car.id).displacementUnset)
            assertTrue(bench.hardware(car.id).cylindersUnset, "nobody typed a cylinder count")
        }
    }

    @Test
    fun `a new car made with a profile that has no engine shows none`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val noEngine = own.copy(name = "Fuel only", primaryFueling = PrimaryFuelingConfig(e0Density = 0.7135))
            bench.controller.addUserProfile(noEngine)

            val car = bench.newCar("New", noEngine)
            bench.controller.autoApplyProfileForCar(car.id, noEngine, emptyList())

            assertTrue(bench.hardware(car.id).displacementUnset)
            assertTrue(bench.hardware(car.id).cylindersUnset)
            assertEquals(0.7135, bench.engine(car.id).e0Density)
        }
    }

    @Test
    fun `a profile file from before still brings both engine values`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val file = File(dir, "old.mxtprofile.json").apply {
                writeText("""{"name":"Old","ecuPlatform":"MED17","primaryFueling":{"displacement":4.0,"numCylinders":8}}""")
            }
            val car = bench.newCar("Blank")

            bench.pick(car.id, bench.controller.loadProfileFromFile(file).getOrThrow())

            assertEquals(4.0 to 8, bench.engine(car.id).let { it.displacement to it.numCylinders })
            assertFalse(bench.hardware(car.id).displacementUnset || bench.hardware(car.id).cylindersUnset)
        }
    }

    @Test
    fun `new DNWA car keeps hardware empty and picking bundled DAZA brings 1077 while DAZA to DNWA brings 1333`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val dnwa = bench.bundled("DNWA")
            val daza = bench.bundled("DAZA")

            val dnwaCar = bench.newBundledCar("DNWA then DAZA", dnwa)
            assertNull(bench.hardware(dnwaCar.id).directCcMinAt100Bar, "bundled profile must not be recorded as fitted hardware")
            assertEquals(1333.0, bench.directFlow(dnwaCar.id))

            bench.pick(dnwaCar.id, daza)
            assertNull(bench.hardware(dnwaCar.id).directCcMinAt100Bar)
            assertEquals(1077.0, bench.directFlow(dnwaCar.id))

            val dazaCar = bench.newBundledCar("DAZA then DNWA", daza)
            assertNull(bench.hardware(dazaCar.id).directCcMinAt100Bar)
            assertEquals(1077.0, bench.directFlow(dazaCar.id))

            bench.pick(dazaCar.id, dnwa)
            assertNull(bench.hardware(dazaCar.id).directCcMinAt100Bar)
            assertEquals(1333.0, bench.directFlow(dazaCar.id))
        }
    }

    @Test
    fun `a profile saved from a car and loaded again brings its injector sizes, 1077 included`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val dnwa = bench.bundled("DNWA")
            val daza = bench.bundled("DAZA")

            val source = bench.newBundledCar("Stock DAZA", daza)
            val savedDaza = bench.saved(source.id, "Saved DAZA")

            val target = bench.newBundledCar("Target DNWA", dnwa)
            assertEquals(1333.0, bench.directFlow(target.id))

            bench.pick(target.id, savedDaza)
            assertEquals(1077.0, bench.directFlow(target.id))
            assertEquals(145.0, bench.settings(target.id) { it.loadDualInjectionSettings().portInjectorFlowRateCcMin })
        }
    }

    @Test
    fun `a size typed on the car stays through both DNWA and DAZA picks`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val dnwa = bench.bundled("DNWA")
            val daza = bench.bundled("DAZA")
            val car = bench.newBundledCar("Typed", daza)
            bench.settings(car.id) { it.updateHardware { hw -> hw.copy(directCcMinAt100Bar = 1250.0, portCcMinAt3Bar = 520.0) } }

            bench.pick(car.id, dnwa)
            assertEquals(1250.0, bench.directFlow(car.id))
            assertEquals(520.0, bench.settings(car.id) { it.loadDualInjectionSettings().portInjectorFlowRateCcMin })

            bench.pick(car.id, daza)
            assertEquals(1250.0, bench.directFlow(car.id))
            assertEquals(520.0, bench.settings(car.id) { it.loadDualInjectionSettings().portInjectorFlowRateCcMin })
        }
    }

    @Test
    fun `a profile file without dualInjection leaves the car's sizes alone, also after store persistence and restart`(@TempDir dir: File) {
        val noBlockFile = File(dir, "no-dual-block.mxtprofile.json").apply {
            writeText("""{"name":"No Dual Block","ecuPlatform":"MED17","primaryFueling":{"displacement":2.48,"numCylinders":5}}""")
        }
        val storeDir = File(dir, "store")
        val carId: String
        Bench(storeDir).use { bench ->
            val dnwa = bench.bundled("DNWA")
            val car = bench.newBundledCar("DNWA", dnwa)
            carId = car.id
            val loaded = bench.controller.loadProfileFromFile(noBlockFile).getOrThrow()
            assertEquals(null, bench.controller.loadProfileForCar(car.id, loaded, emptyList()))
            assertEquals(1333.0, bench.directFlow(car.id))
        }

        // Restart over the same store: loadUserProfiles() reads the store's own copy (which has encodeDefaults = true).
        Bench(storeDir).use { reopened ->
            val userProfile = reopened.store.loadUserProfiles().single { it.name == "No Dual Block" }
            assertEquals(1333.0, reopened.directFlow(carId))
            reopened.pick(carId, userProfile)
            assertEquals(1333.0, reopened.directFlow(carId))
        }
    }

    @Test
    fun `auto-apply of DAZA on a car holding 1333 keeps 1333, and first-start import still records a non-default size`(@TempDir dir: File) {
        Bench(dir).use { bench ->
            val daza = bench.bundled("DAZA")
            val car = bench.newCar("Auto-apply")
            bench.settings(car.id) { it.saveDualInjectionSettings(it.loadDualInjectionSettings().copy(directInjectorFlowRateCcMin = 1333.0)) }
            assertNull(bench.hardware(car.id).directCcMinAt100Bar)

            bench.controller.autoApplyProfileForCar(car.id, daza, emptyList())
            assertEquals(1333.0, bench.directFlow(car.id))

            // First-start import passes setup.settings directly before forNewCar.
            val importedSettings = ConfigurationProfile(
                ecuPlatform = EcuPlatform.MED17.name,
                dualInjection = DualInjectionConfig(directInjectorFlowRateCcMin = 1333.0),
            )
            val customerId = bench.store.customers.value.first().id
            val importedCar = bench.store.createCarWithoutBin(
                customerId = customerId,
                name = "Imported MED17",
                family = EcuPlatform.MED17,
                workingBin = null,
                definitions = CarDefinitions(),
                profileName = null,
                partNumber = null,
                setup = CarSetup(settings = importedSettings),
            )
            assertEquals(1333.0, importedCar.setup.hardware.directCcMinAt100Bar)
        }
    }

    @Test
    fun `a stored car with 1333 as hardware keeps it on reopen and through a DAZA pick`(@TempDir dir: File) {
        val storeDir = File(dir, "store")
        val carId: String
        Bench(storeDir).use { bench ->
            val car = bench.newBundledCar("Legacy Hardware", bench.bundled("DAZA"))
            bench.settings(car.id) { it.updateHardware { hw -> hw.copy(directCcMinAt100Bar = 1333.0) } }
            carId = car.id
        }

        Bench(storeDir).use { reopened ->
            assertEquals(1333.0, reopened.hardware(carId).directCcMinAt100Bar)
            assertEquals(1333.0, reopened.directFlow(carId))

            reopened.pick(carId, reopened.bundled("DAZA"))
            assertEquals(1333.0, reopened.hardware(carId).directCcMinAt100Bar)
            assertEquals(1333.0, reopened.directFlow(carId))
        }
    }
}
