package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import domain.model.fueltrim.FuelTrimSettings
import domain.port.ClosedLoopFilterSettings
import domain.port.DualInjectionSettings
import domain.port.OpenLoopFilterSettings
import domain.port.OptimizerSettings
import domain.port.PlsolSettings
import domain.port.PrimaryFuelingSettings
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CarSettingsIsolationTddTest {

    @Test
    fun `all per-car settings persist synchronously in car json and never leak between cars`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val customer = store.addCustomer("Tuner")
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256) { it.toByte() }) }
        val xdf = File(dir, "def.xdf").apply { writeText("<XDFFORMAT></XDFFORMAT>") }

        val controller = AppProjectController(store)
        val repo = StoreCarSettingsRepository(controller)
        try {
            val carA = store.createCar(
                customerId = customer.id,
                name = "Audi S4",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = Car.NO_PROFILE,
                partNumber = null
            )
            val carB = store.createCar(
                customerId = customer.id,
                name = "Audi RS3",
                family = EcuPlatform.MED17,
                stockBin = bin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = Car.NO_PROFILE,
                partNumber = null
            )

            controller.openCar(carA.id)

            val customFuelTrim = FuelTrimSettings(
                trimThresholdPercent = 4.5,
                minimumSamples = 9,
                outlierTolerancePercent = 7.5,
                maximumRpmChangePerSecond = 650.0,
                requireClosedLoopWhenAvailable = false,
                maximumLambdaDeviation = 0.04,
                includeWotWideband = true
            )
            val customOptimizer = OptimizerSettings(
                mapToleranceMbar = 45.0,
                ldrxnTarget = 225.0,
                kfldimxOverheadPercent = 12.0,
                minThrottleAngle = 88.0,
                kfurl = 0.112
            )
            val customClosedLoop = ClosedLoopFilterSettings(
                minThrottleAngle = 5.0,
                minRpm = 1200.0,
                maxDerivative = 35.0,
                mlofsKgH = 200.0,
                useRobustEstimator = true
            )
            val customOpenLoop = OpenLoopFilterSettings(
                minThrottleAngle = 85.0,
                minRpm = 2500.0,
                minMe7Points = 90,
                minAfrPoints = 180,
                maxAfr = 15.2,
                fuelInjectorSize = 1000.0,
                gasolineGramsPerCubicCentimeter = 0.785,
                numFuelInjectors = 6.0,
                stoichAfr = 9.765,
                transportLagMs = 65.0,
                mlofsKgH = 200.0,
                widebandMe75Mode = true,
                cleanBinning = true,
                tvubDeadTimeMs = 0.72
            )
            val customPrimary = PrimaryFuelingSettings(
                airDensity = 1.25,
                displacement = 2.7,
                numCylinders = 6,
                stoichiometricAfr = 9.765,
                gasolineGramsPerCubicCentimeter = 0.785,
                fuelInjectorSize = 1000.0,
                e0Density = 0.742,
                e0Afr = 14.4,
                e100Density = 0.791,
                e100Afr = 9.05
            )
            val customPlsol = PlsolSettings(
                barometricPressure = 985.0,
                intakeAirTemperature = 32.0,
                kfurl = 0.109,
                pbrints = 75.0,
                displacement = 2.7,
                rpm = 6800
            )
            val customDual = DualInjectionSettings(
                portInjectorFlowRateCcMin = 980.0,
                portInjectorFuelPressureBar = 4.5,
                portInjectorDeadTimeMs = 0.65,
                directInjectorFlowRateCcMin = 1200.0,
                directInjectorFuelPressureBar = 250.0,
                directInjectorDeadTimeMs = 0.35,
                portSharePercentDefault = 42.0,
                krkateAlreadyPressureCompensated = true,
                referencePortDifferentialPressureBar = 3.5,
                operatingManifoldPressureBarGauge = 2.2,
                referenceDirectPressureBarAbsolute = 220.0,
                numPortInjectors = 5,
                numDirectInjectors = 5
            )

            repo.saveFuelTrimSettings(customFuelTrim)
            repo.saveOptimizerSettings(customOptimizer)
            repo.saveClosedLoopSettings(customClosedLoop)
            repo.saveOpenLoopSettings(customOpenLoop)
            repo.savePrimaryFuelingSettings(customPrimary)
            repo.savePlsolSettings(customPlsol)
            repo.saveDualInjectionSettings(customDual)

            // Switch to Car B immediately (no sleep / EDT wait!) -> Car B must NOT inherit Car A's settings
            controller.openCar(carB.id)
            assertEquals(FuelTrimSettings(), repo.loadFuelTrimSettings(), "Car B must not inherit Car A's FuelTrimSettings")
            assertEquals(OptimizerSettings(), repo.loadOptimizerSettings(), "Car B must not inherit Car A's OptimizerSettings")
            assertEquals(0.0, repo.loadClosedLoopSettings().mlofsKgH, 1e-6, "Car B must not inherit Car A's mlofsKgH")
            assertFalse(repo.loadClosedLoopSettings().useRobustEstimator, "Car B must not inherit Car A's useRobustEstimator")
            assertEquals(14.7, repo.loadOpenLoopSettings().stoichAfr, 1e-6, "Car B must not inherit Car A's stoichAfr")
            assertEquals(0.0, repo.loadOpenLoopSettings().transportLagMs, 1e-6)
            assertFalse(repo.loadOpenLoopSettings().widebandMe75Mode)
            assertEquals(0.7135, repo.loadPrimaryFuelingSettings().e0Density, 1e-6)
            assertEquals(0.0, repo.loadPlsolSettings().pbrints, 1e-6)
            assertEquals(0.0, repo.loadDualInjectionSettings().portInjectorDeadTimeMs, 1e-6)
            assertFalse(repo.loadDualInjectionSettings().krkateAlreadyPressureCompensated)

            // Reopen Car A from a fresh ProjectStore instance (proves durable car.json persistence, not RAM!)
            val reopenedStore = ProjectStore(File(dir, "store"))
            val reopenedController = AppProjectController(reopenedStore)
            val reopenedRepo = StoreCarSettingsRepository(reopenedController)
            try {
                reopenedController.openCar(carA.id)

                assertEquals(customFuelTrim, reopenedRepo.loadFuelTrimSettings())
                assertEquals(customOptimizer, reopenedRepo.loadOptimizerSettings())
                assertEquals(customClosedLoop, reopenedRepo.loadClosedLoopSettings())
                assertEquals(customOpenLoop, reopenedRepo.loadOpenLoopSettings())
                assertEquals(customPrimary, reopenedRepo.loadPrimaryFuelingSettings())
                assertEquals(customPlsol, reopenedRepo.loadPlsolSettings())
                assertEquals(customDual, reopenedRepo.loadDualInjectionSettings())
            } finally {
                reopenedRepo.close()
                reopenedController.close()
            }
        } finally {
            repo.close()
            controller.close()
        }
    }

    @Test
    fun `legacy minimal ConfigurationProfile JSON without new fields still deserializes cleanly`() {
        val legacyJson = """{"name":"Legacy ME7","ecuPlatform":"ME7","kfmiop":{"maxMapPressure":2600.0,"maxBoostPressure":2200.0}}"""
        val json = Json { ignoreUnknownKeys = true }
        val profile = json.decodeFromString(ConfigurationProfile.serializer(), legacyJson)
        assertEquals("Legacy ME7", profile.name)
        assertEquals(2600.0, profile.kfmiop.maxMapPressure, 1e-6)
        assertEquals(2200.0, profile.kfmiop.maxBoostPressure, 1e-6)
    }
}
