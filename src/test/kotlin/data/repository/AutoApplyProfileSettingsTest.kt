package data.repository

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import di.fakeTableDef
import domain.port.CalibrationMapSlot
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #638: automatic profile apply brings settings only while a car has none, and otherwise only picks maps.
 * First writes on a car that records a profile start from that profile so typed edits win without losing
 * the profile's other settings.
 */
class AutoApplyProfileSettingsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun dummyTableDef(name: String, desc: String = name, unit: String = "%") =
        fakeTableDef(name = name, description = desc, unit = unit)

    @Test
    fun `auto-apply on MED17 DNWA car with settings leaves displacement, cylinders, density, plsol and log headers unchanged`(
        @TempDir dir: File,
    ) {
        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val dnwa = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.MED17.name && it.name.contains("DNWA")
            }
            val customer = fixture.ensureCustomer("Shop")
            val bin = File(dir, "med17.bin").apply { writeBytes(ByteArray(4096)) }
            val car = fixture.controller.createCar(
                customerId = customer.id,
                name = "RS3 Custom",
                family = EcuPlatform.MED17,
                stockBin = bin,
                definitions = CarDefinitions(),
                profileName = dnwa.name,
                partNumber = null,
                workingBin = bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(car.id)

            // Type values that differ from profiles/MED17_162_RS3_TTRS_2_5T_DNWA.mxtprofile.json.
            fixture.settings.savePrimaryFuelingSettings(
                fixture.settings.loadPrimaryFuelingSettings().copy(
                    displacement = 3.0,
                    numCylinders = 6,
                    e0Density = 0.725,
                    gasolineGramsPerCubicCentimeter = 0.725,
                ),
            )
            fixture.settings.savePlsolSettings(
                fixture.settings.loadPlsolSettings().copy(
                    kfurl = 0.1234,
                    pbrints = 15.0,
                    rpm = 7800,
                ),
            )
            fixture.workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "custom_med17_rpm")

            val before = fixture.openCar!!
            val beforeSettings = assertNotNull(before.setup.settings)
            val beforeHardware = before.setup.hardware

            fixture.controller.autoApplyProfileForCar(
                car.id,
                dnwa,
                listOf(dummyTableDef("UNRELATED_TABLE", "none", "deg")),
            )

            val after = fixture.openCar!!
            assertEquals(beforeSettings, after.setup.settings)
            assertEquals(beforeHardware, after.setup.hardware)
        }
    }

    @Test
    fun `auto-apply on ME7 car with settings leaves typed settings and ME7 log header unchanged`(
        @TempDir dir: File,
    ) {
        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val tt = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.ME7.name && it.name.contains("180-225hp")
            }
            val customer = fixture.ensureCustomer("Shop")
            val bin = File(dir, "me7.bin").apply { writeBytes(ByteArray(4096)) }
            val car = fixture.controller.createCar(
                customerId = customer.id,
                name = "TT 1.8T",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(),
                profileName = tt.name,
                partNumber = null,
                workingBin = bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(car.id)

            // Seed once, then customize an ME7 log header and numeric settings.
            fixture.controller.autoApplyProfileForCar(car.id, tt, emptyList())
            fixture.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "custom_me7_rpm")
            fixture.settings.savePrimaryFuelingSettings(
                fixture.settings.loadPrimaryFuelingSettings().copy(displacement = 2.0, numCylinders = 4),
            )
            fixture.settings.savePlsolSettings(
                fixture.settings.loadPlsolSettings().copy(kfurl = 0.128, rpm = 7400),
            )
            fixture.settings.saveKfmiopSettings(
                fixture.settings.loadKfmiopSettings().copy(maxMapPressure = 3000.0),
            )

            val before = fixture.openCar!!
            val beforeSettings = assertNotNull(before.setup.settings)
            val beforeHardware = before.setup.hardware

            fixture.controller.autoApplyProfileForCar(
                car.id,
                tt,
                listOf(dummyTableDef("UNRELATED_ME7_TABLE", "none", "deg")),
            )

            val after = fixture.openCar!!
            assertEquals(beforeSettings, after.setup.settings)
            assertEquals(beforeHardware, after.setup.hardware)
        }
    }

    @Test
    fun `auto-apply on car with settings and no maps still assigns resolved maps while keeping settings`(
        @TempDir dir: File,
    ) {
        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val mbox = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.ME7.name && it.name == "Audi B5 S4 2.7T — MBox"
            }
            val customer = fixture.ensureCustomer("Shop")
            val bin = File(dir, "s4.bin").apply { writeBytes(ByteArray(4096)) }
            val xdf = File(dir, "s4.xdf").apply { writeText("<XDFFORMAT version=\"1.60\"></XDFFORMAT>") }
            val car = fixture.controller.createCar(
                customerId = customer.id,
                name = "S4 Maps",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = mbox.name,
                partNumber = null,
                workingBin = bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(car.id)

            // Car already has settings (including a customized header and kfurl), but no maps yet.
            fixture.settings.savePlsolSettings(fixture.settings.loadPlsolSettings().copy(kfurl = 0.133))
            fixture.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "my_s4_rpm")
            assertTrue(fixture.openCar!!.setup.maps.isEmpty())
            val settingsBefore = assertNotNull(fixture.openCar!!.setup.settings)
            val hardwareBefore = fixture.openCar!!.setup.hardware

            val resolvingDefs = listOf(
                dummyTableDef("KRKTE", "Conversion of relative fuel mass (rk) to effective injector on time (te)", "ms/%"),
                dummyTableDef("KFMIOP", "Optimal engine torque map", "%"),
            )
            fixture.controller.autoApplyProfileForCar(car.id, mbox, resolvingDefs)

            val after = fixture.openCar!!
            assertEquals("KRKTE", after.setup.maps[CalibrationMapSlot.KRKTE.storageKey]?.title)
            assertEquals("KFMIOP", after.setup.maps[CalibrationMapSlot.KFMIOP.storageKey]?.title)
            assertEquals(after.setup.maps, after.definitionLibrary.single().maps)
            assertEquals(settingsBefore, after.setup.settings)
            assertEquals(hardwareBefore, after.setup.hardware)
        }
    }

    @Test
    fun `new ME7 car starts without settings and gets bundled profile on first auto-apply while new MED17 car starts with them`(
        @TempDir dir: File,
    ) {
        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val tt = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.ME7.name && it.name.contains("180-225hp")
            }
            val dnwa = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.MED17.name && it.name.contains("DNWA")
            }
            val customer = fixture.ensureCustomer("Shop")
            val me7Bin = File(dir, "tt.bin").apply { writeBytes(ByteArray(4096)) }
            val med17Bin = File(dir, "rs3.bin").apply { writeBytes(ByteArray(4096)) }

            val me7Car = fixture.controller.createCar(
                customerId = customer.id,
                name = "TT New",
                family = EcuPlatform.ME7,
                stockBin = me7Bin,
                definitions = CarDefinitions(),
                profileName = tt.name,
                partNumber = null,
                workingBin = me7Bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            assertNull(me7Car.setup.settings, "forNewCar does not seed settings outside MED17")

            fixture.controller.autoApplyProfileForCar(me7Car.id, tt, emptyList())
            val me7After = fixture.store.cars.value.single { it.id == me7Car.id }.setup.settings
            assertNotNull(me7After)
            // Values from profiles/ME7_18T_TT_225hp.mxtprofile.json
            assertEquals(1.8, me7After.primaryFueling.displacement, 1e-6)
            assertEquals(4, me7After.primaryFueling.numCylinders)
            assertEquals(0.745, me7After.primaryFueling.gasolineGramsPerCcm, 1e-6)
            assertEquals(210.0, me7After.primaryFueling.fuelInjectorSize, 1e-6)
            assertEquals(0.115, me7After.plsol.kfurl, 1e-6)
            assertEquals(7000, me7After.plsol.rpm)
            assertEquals(2200.0, me7After.kfmiop.maxMapPressure, 1e-6)
            assertEquals("nmot", me7After.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER.name])

            val med17Car = fixture.controller.createCar(
                customerId = customer.id,
                name = "RS3 New",
                family = EcuPlatform.MED17,
                stockBin = med17Bin,
                definitions = CarDefinitions(),
                profileName = dnwa.name,
                partNumber = null,
                workingBin = med17Bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            val med17Initial = assertNotNull(med17Car.setup.settings, "MED17 car has settings from creation")
            // Values from profiles/MED17_162_RS3_TTRS_2_5T_DNWA.mxtprofile.json + MED17 creation density 0.7135
            assertEquals(1333.0, med17Initial.dualInjection.directInjectorFlowRateCcMin, 1e-6)
            assertEquals(2.48, med17Initial.primaryFueling.displacement, 1e-6)
            assertEquals(5, med17Initial.primaryFueling.numCylinders)
            assertEquals(0.7135, med17Initial.primaryFueling.e0Density, 1e-6)
        }
    }

    @Test
    fun `typing one field in a block and a log header before tables load on a new ME7 car keeps them and brings the profile's other values`(
        @TempDir dir: File,
    ) {
        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            // Expected values read by hand from core/src/main/resources/profiles/ME7_18T_TT_225hp.mxtprofile.json:
            // primaryFueling: displacement=1.8, numCylinders=4, gasolineGramsPerCcm=0.745, fuelInjectorSize=210.0, stoichiometricAfr=14.7
            // plsol: kfurl=0.115, displacement=1.8, rpm=7000
            // kfmiop: maxMapPressure=2200.0, maxBoostPressure=2100.0
            // openLoopFueling: minRpm=2000.0, fuelInjectorSize=210.0, gasolineGramsPerCcm=0.745, numFuelInjectors=4.0
            // logHeaders: RPM_COLUMN_HEADER="nmot", MAF_VOLTAGE_HEADER="uhfm_w", WASTEGATE_DUTY_CYCLE_HEADER="ldtvm"
            val tt = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.ME7.name && it.name.contains("180-225hp")
            }
            val customer = fixture.ensureCustomer("Shop")
            val bin = File(dir, "tt.bin").apply { writeBytes(ByteArray(4096)) }

            // Car 1: load primaryFueling block via real StoreCarSettingsRepository, change ONE field, save; also change one log header; then auto-apply.
            val car1 = fixture.controller.createCar(
                customerId = customer.id,
                name = "TT Block Edit First",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(),
                profileName = tt.name,
                partNumber = null,
                workingBin = bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            assertNull(car1.setup.settings)
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(car1.id)

            val loadedPrimary = fixture.settings.loadPrimaryFuelingSettings()
            fixture.settings.savePrimaryFuelingSettings(loadedPrimary.copy(stoichiometricAfr = 14.4))
            fixture.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "custom_tt_rpm")

            fixture.controller.autoApplyProfileForCar(car1.id, tt, emptyList())

            val saved1 = assertNotNull(fixture.openCar!!.setup.settings)
            // Typed values win:
            assertEquals(14.4, saved1.primaryFueling.stoichiometricAfr, 1e-6)
            assertEquals("custom_tt_rpm", saved1.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER.name])
            // Same block's other fields came from ME7_18T_TT_225hp.mxtprofile.json (not app defaults 2.6976 / 6 / 0.7 / 349.0):
            assertEquals(1.8, saved1.primaryFueling.displacement, 1e-6)
            assertEquals(4, saved1.primaryFueling.numCylinders)
            assertEquals(0.745, saved1.primaryFueling.gasolineGramsPerCcm, 1e-6)
            assertEquals(210.0, saved1.primaryFueling.fuelInjectorSize, 1e-6)
            // Other blocks and headers came from ME7_18T_TT_225hp.mxtprofile.json:
            assertEquals(0.115, saved1.plsol.kfurl, 1e-6)
            assertEquals(1.8, saved1.plsol.displacement, 1e-6)
            assertEquals(7000, saved1.plsol.rpm)
            assertEquals(2200.0, saved1.kfmiop.maxMapPressure, 1e-6)
            assertEquals(210.0, saved1.openLoopFueling.fuelInjectorSize, 1e-6)
            assertEquals(0.745, saved1.openLoopFueling.gasolineGramsPerCcm, 1e-6)
            assertEquals(4.0, saved1.openLoopFueling.numFuelInjectors, 1e-6)
            assertEquals("uhfm_w", saved1.logHeaders[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER.name])
            assertEquals("ldtvm", saved1.logHeaders[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER.name])

            // Car 2: load openLoopFueling block as the FIRST write, change ONE field (minRpm), save; then auto-apply.
            val car2 = fixture.controller.createCar(
                customerId = customer.id,
                name = "TT OpenLoop First",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(),
                profileName = tt.name,
                partNumber = null,
                workingBin = bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            assertNull(car2.setup.settings)
            fixture.controller.openCar(car2.id)

            val loadedOpenLoop = fixture.settings.loadOpenLoopSettings()
            fixture.settings.saveOpenLoopSettings(loadedOpenLoop.copy(minRpm = 2600.0))

            fixture.controller.autoApplyProfileForCar(car2.id, tt, emptyList())

            val saved2 = assertNotNull(fixture.openCar!!.setup.settings)
            assertEquals(2600.0, saved2.openLoopFueling.minRpm, 1e-6)
            assertEquals(210.0, saved2.openLoopFueling.fuelInjectorSize, 1e-6)
            assertEquals(0.745, saved2.openLoopFueling.gasolineGramsPerCcm, 1e-6)
            assertEquals(4.0, saved2.openLoopFueling.numFuelInjectors, 1e-6)
            assertEquals(1.8, saved2.primaryFueling.displacement, 1e-6)
            assertEquals(0.115, saved2.plsol.kfurl, 1e-6)
            assertEquals(2200.0, saved2.kfmiop.maxMapPressure, 1e-6)

            // Car 3: setLogHeader is the FIRST write before any settings write, then auto-apply.
            val car3 = fixture.controller.createCar(
                customerId = customer.id,
                name = "TT Header First",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(),
                profileName = tt.name,
                partNumber = null,
                workingBin = bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            assertNull(car3.setup.settings)
            fixture.controller.openCar(car3.id)

            fixture.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "header_first_rpm")
            fixture.controller.autoApplyProfileForCar(car3.id, tt, emptyList())

            val saved3 = assertNotNull(fixture.openCar!!.setup.settings)
            assertEquals("header_first_rpm", saved3.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER.name])
            assertEquals("uhfm_w", saved3.logHeaders[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER.name])
            assertEquals(1.8, saved3.primaryFueling.displacement, 1e-6)
            assertEquals(4, saved3.primaryFueling.numCylinders)
            assertEquals(2200.0, saved3.kfmiop.maxMapPressure, 1e-6)

            // Car 4: recorded user profile file is missing -> first write proceeds cleanly on app defaults (D2).
            val car4 = fixture.controller.createCar(
                customerId = customer.id,
                name = "TT Missing Profile",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(),
                profileName = "Deleted User Profile",
                partNumber = null,
                workingBin = bin,
                profileSource = Car.USER_PROFILE,
            )
            assertNull(car4.setup.settings)
            fixture.controller.openCar(car4.id)

            fixture.settings.savePlsolSettings(fixture.settings.loadPlsolSettings().copy(kfurl = 0.144))
            val saved4 = assertNotNull(fixture.openCar!!.setup.settings)
            assertEquals(0.144, saved4.plsol.kfurl, 1e-6)
            assertEquals(2.6976, saved4.primaryFueling.displacement, 1e-6)
        }
    }

    @Test
    fun `older car json without setup settings gets profile on first auto-apply, and one with setup settings stays unchanged`(
        @TempDir dir: File,
    ) {
        val storeDir = File(dir, "store")
        val initialStore = ProjectStore(storeDir)
        val customer = initialStore.addCustomer("Legacy Shop")
        val ttName = "Audi TT / A4 1.8T 180-225hp — ME7.1/ME7.5"
        val dnwaName = "Audi RS3 / TTRS 2.5T DNWA (OPF) — MED17.1.62 (DS1)"

        val carNoSettingsId = "legacy-no-settings"
        val carWithSettingsId = "legacy-with-settings"

        val noSettingsJson = """
            {
              "id": "$carNoSettingsId",
              "customerId": "${customer.id}",
              "name": "Legacy TT No Settings",
              "family": "ME7",
              "profileName": "$ttName",
              "setup": {
                "maps": {},
                "kfzwSwitchMaps": []
              },
              "revisions": [],
              "createdAt": "2025-01-01T00:00:00Z"
            }
        """.trimIndent()

        val withSettingsJson = """
            {
              "id": "$carWithSettingsId",
              "customerId": "${customer.id}",
              "name": "Legacy DNWA With Settings",
              "family": "MED17",
              "profileName": "$dnwaName",
              "profileSource": "bundled",
              "setup": {
                "maps": {},
                "kfzwSwitchMaps": [],
                "settings": {
                  "name": "$dnwaName",
                  "ecuPlatform": "MED17",
                  "primaryFueling": {
                    "airDensity": 1.2929,
                    "displacement": 3.2,
                    "numCylinders": 6,
                    "stoichiometricAfr": 14.5,
                    "gasolineGramsPerCcm": 0.72,
                    "fuelInjectorSize": 145.0,
                    "e0Density": 0.72,
                    "e0Afr": 14.7,
                    "e100Density": 0.789,
                    "e100Afr": 9.0
                  },
                  "plsol": {
                    "barometricPressure": 1013.0,
                    "intakeAirTemperature": 20.0,
                    "kfurl": 0.123,
                    "pbrints": 12.0,
                    "typedPbrints": 12.0,
                    "displacement": 3.2,
                    "rpm": 7600
                  },
                  "dualInjection": {
                    "portInjectorFlowRateCcMin": 145.0,
                    "portInjectorFuelPressureBar": 4.0,
                    "directInjectorFlowRateCcMin": 1077.0,
                    "directInjectorFuelPressureBar": 240.0,
                    "portSharePercentDefault": 30.0,
                    "numPortInjectors": 5,
                    "numDirectInjectors": 5
                  },
                  "med17LogHeaders": {
                    "RPM_COLUMN_HEADER": "legacy_custom_rpm"
                  }
                }
              },
              "revisions": [],
              "createdAt": "2025-01-01T00:00:00Z"
            }
        """.trimIndent()

        // Decode expected settings directly from the fixture JSON before MxT opens it.
        val expectedLegacySettings: ConfigurationProfile =
            assertNotNull(json.decodeFromString(Car.serializer(), withSettingsJson).setup.settings)

        File(storeDir, "cars/$carNoSettingsId").mkdirs()
        File(storeDir, "cars/$carNoSettingsId/car.json").writeText(noSettingsJson)
        File(storeDir, "cars/$carWithSettingsId").mkdirs()
        File(storeDir, "cars/$carWithSettingsId/car.json").writeText(withSettingsJson)

        TestCarFixture.unconfined(root = storeDir).use { fixture ->
            val tt = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.ME7.name && it.name == ttName
            }
            val dnwa = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.MED17.name && it.name == dnwaName
            }

            val loadedNoSettings = fixture.store.cars.value.single { it.id == carNoSettingsId }
            assertNull(loadedNoSettings.setup.settings)
            fixture.controller.autoApplyProfileForCar(carNoSettingsId, tt, emptyList())
            val afterNoSettings = assertNotNull(fixture.store.cars.value.single { it.id == carNoSettingsId }.setup.settings)
            assertEquals(1.8, afterNoSettings.primaryFueling.displacement, 1e-6)
            assertEquals(4, afterNoSettings.primaryFueling.numCylinders)
            assertEquals(2200.0, afterNoSettings.kfmiop.maxMapPressure, 1e-6)

            fixture.controller.openCar(carWithSettingsId)
            fixture.controller.autoApplyProfileForCar(carWithSettingsId, dnwa, emptyList())
            val afterWithSettings = fixture.store.cars.value.single { it.id == carWithSettingsId }.setup.settings
            assertEquals(expectedLegacySettings, afterWithSettings)
            // Also verify the car.json on disk decodes to the exact same settings.
            val persisted = json.decodeFromString(
                Car.serializer(),
                File(storeDir, "cars/$carWithSettingsId/car.json").readText(),
            )
            assertEquals(expectedLegacySettings, persisted.setup.settings)
        }
    }
}
