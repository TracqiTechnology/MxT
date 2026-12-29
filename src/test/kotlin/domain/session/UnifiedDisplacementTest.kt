package domain.session

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.CarSetup
import data.project.CarContext
import di.MxTKoin
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.ALPHA_N
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.DISPLACEMENT
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.api.Test
import support.RealWiringTestBase.Companion.ME7_BIN
import support.RealWiringTestBase.Companion.ME7_XDF
import support.TestCarFixture
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class UnifiedDisplacementTest {
    @ParameterizedTest
    @CsvSource(
        "2.6976, 2.7, 2.6976, 2.7",
        "3.0, 2.7, 3.0, 3.0",
        "2.6976, 3.1, 3.1, 3.1",
        "3.0, 3.1, 3.0, 3.0",
        "0.4496, 2.5, 2.6976, 2.6976",
        "2.6976, 2.5, 2.5, 2.5",
    )
    fun `opening legacy car settings uses the customized displacement and prefers primary when both changed`(
        oldPrimary: Double,
        oldPlsol: Double,
        expected: Double,
        storedPlsol: Double,
    ) {
        TestCarFixture().use { fixture ->
            val bin = File(ME7_BIN).copyTo(File(fixture.root, "picked.bin"))
            val opened = fixture.openCar(bin = bin, xdf = File(ME7_XDF), openDraft = false)
            val car = assertNotNull(fixture.openCar)
            val carFile = File(fixture.store.carDir(car.id), "car.json")
            val r0 = assertNotNull(opened.r0Bin)
            val stockBytes = r0.readBytes()
            fixture.controller.closeCar()
            val defaults = ConfigurationProfile()
            fixture.store.updateCar(car.id) {
                it.copy(profileName = null, setup = it.setup.copy(settings = defaults.copy(
                    primaryFueling = defaults.primaryFueling.copy(displacement = oldPrimary),
                    plsol = defaults.plsol.copy(displacement = oldPlsol),
                )))
            }
            val beforeOpen = carFile.readBytes()
            fixture.controller.openCar(car.id)
            fixture.awaitCalibrationState { it.mapSource != null && it.tables.isNotEmpty() }

            val settings = fixture.settings
            assertEquals(expected, settings.loadPrimaryFuelingSettings().displacement)
            assertEquals(expected, settings.loadPlsolSettings().displacement)
            val savedCar = fixture.store.cars.value.single { it.id == car.id }
            assertEquals(expected, savedCar.setup.settings?.primaryFueling?.displacement)
            assertEquals(storedPlsol, savedCar.setup.settings?.plsol?.displacement)
            assertContentEquals(stockBytes, r0.readBytes())
            if (oldPrimary == 0.4496) {
                val migrated = carFile.readBytes()
                fixture.store.markMigratedFromPreferences()
                fixture.controller.startup()
                assertContentEquals(migrated, carFile.readBytes(), "the second start keeps the migrated settings")
                assertEquals(expected, settings.loadPrimaryFuelingSettings().displacement)
                assertEquals(expected, settings.loadPlsolSettings().displacement)
            }
            if (oldPrimary == 2.6976 && oldPlsol == 2.7) {
                assertContentEquals(beforeOpen, carFile.readBytes(), "two defaults do not migrate")
                val (scope, _) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(savedCar))
                try {
                    val scanner = scope.get<CarFlowService>()
                    scanner.start()
                    val flow = runBlocking { withTimeout(30_000) { scanner.state.first { it.settled } } }
                    assertEquals(StepStatus.NONE, flow.status(ALPHA_N))
                    assertEquals(StepStatus.NONE, flow.status(DISPLACEMENT))
                } finally {
                    scope.close()
                }
            }
        }
    }

    @Test
    fun `saving Boost Request does not supply missing MED17 engine inputs`() {
        TestCarFixture().use { fixture ->
            val defaults = ConfigurationProfile(ecuPlatform = EcuPlatform.MED17.name)
            fixture.openCar(
                family = EcuPlatform.MED17,
                setup = CarSetup(settings = defaults.copy(
                    primaryFueling = defaults.primaryFueling.copy(displacement = 0.0, numCylinders = 0),
                )),
            )
            val settings = fixture.settings
            settings.savePlsolSettings(settings.loadPlsolSettings().copy(displacement = 2.5))
            val recorded = assertNotNull(fixture.openCar?.setup?.settings)
            assertEquals(0.0, recorded.primaryFueling.displacement)
            assertEquals(0, recorded.primaryFueling.numCylinders)
            assertEquals(2.5, settings.loadPlsolSettings().displacement)
        }
    }
}
