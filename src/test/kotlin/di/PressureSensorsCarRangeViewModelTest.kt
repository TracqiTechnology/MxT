package di

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarContext
import data.project.CarHardware
import domain.math.map.Map3d
import domain.model.med17.pressureSensorPresets
import domain.model.med17.resolvePressureSensors
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.pressuresensors.PressureSensorsModelTest
import ui.screens.pressuresensors.PressureSensorsViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The Pressure Sensors page and the sensor range saved with the car are one value. */
@OptIn(ExperimentalCoroutinesApi::class)
class PressureSensorsCarRangeViewModelTest {

    /** Analog sensors on a line no data sheet has. */
    private val unmatched = PressureSensorsModelTest.analogTables()

    /** The constants with the [bar] sensor's line in them. */
    private fun fileHolding(bar: Int): List<Pair<TableDefinition, Map3d>> {
        val definition = resolvePressureSensors(unmatched)
        val writes = assertNotNull(definition.writes(pressureSensorPresets(definition).single { it.bar == bar }))
        return unmatched.map { before -> writes.singleOrNull { it.first == before.first } ?: before }
    }

    private class Session(
        val vm: PressureSensorsViewModel,
        val setup: ConfigurationViewModel,
        val settings: FakeCarSettingsRepository,
    ) {
        val selected: Int? get() = vm.state.value.selected?.bar
        val stored: Int? get() = settings.hardware.value.pressureSensorsBar
    }

    private fun TestScope.page(
        stored: Int?,
        tables: List<Pair<TableDefinition, Map3d>> = fileHolding(5),
        block: Session.() -> Unit,
    ) {
        val bin = File("unused.bin")
        val settings = FakeCarSettingsRepository(initialHardware = CarHardware(pressureSensorsBar = stored))
        val app = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    FakeCalibrationRepository(CalibrationState(tables = tables, binFile = bin, mapSource = bin)),
                    settings = settings,
                ) { FakeLogSessionRepository() },
            ),
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "pressure-range")
            val session = scope.get<CarSession> { parametersOf(context) }
            val vm = PressureSensorsViewModel(session)
            val setup = ConfigurationViewModel(session)
            advanceUntilIdle()
            Session(vm, setup, settings).block()
            setup.close()
            vm.close()
            scope.close()
        } finally {
            app.close()
        }
    }

    @Test
    fun `the car's range wins over the file's`() = runTest {
        page(stored = 3) {
            assertEquals(3, selected)
            assertEquals(5, vm.state.value.matched?.bar, "The file still holds the 5 bar line")
        }
    }

    @Test
    fun `with nothing saved the page shows the file's range, or none, and saves nothing`() = runTest {
        page(stored = null) {
            assertEquals(5, selected)
            assertNull(stored)
        }
        page(stored = null, tables = unmatched) {
            assertNull(selected)
            assertNull(stored)
        }
    }

    @Test
    fun `a range picked on the page is saved with the car`() = runTest {
        page(stored = null) {
            vm.select(4)
            advanceUntilIdle()
            assertEquals(4, stored)
            assertEquals(4, selected)
        }
    }

    @Test
    fun `a range changed in Setup reaches the open page`() = runTest {
        page(stored = null) {
            settings.updateHardware { it.copy(pressureSensorsBar = 4) }
            advanceUntilIdle()
            assertEquals(4, selected)

            settings.updateHardware { it.copy(pressureSensorsBar = null) }
            advanceUntilIdle()
            assertEquals(5, selected, "Cleared: the file's range again")
        }
    }

    @Test
    fun `a pick that cannot be saved is reported and the saved range stays`() = runTest {
        page(stored = 3) {
            settings.hardwareSaveFailure = IllegalStateException("disk full")
            vm.select(4)
            advanceUntilIdle()
            assertEquals(3, stored)
            assertEquals(3, selected)
            assertEquals("Could not save: disk full", vm.state.value.reason)
        }
    }

    @Test
    fun `a saved range this file cannot hold is kept, and nothing is picked or offered`() = runTest {
        // Limits that end at 4198 hPa hold 3 and 4 bar (4100 exactly), not the 5100 of a 5 bar sensor.
        val narrow = fileHolding(4).map { (definition, map) ->
            if (definition.tableName in setOf("PVDMX", "PSRMX")) {
                definition.copy(zAxis = definition.zAxis.copy(equation = "0.0640625 * X")) to map
            } else definition to map
        }
        page(stored = 5, tables = narrow) {
            assertEquals(listOf(3, 4), vm.state.value.presets.map { it.bar })
            assertEquals(4, vm.state.value.matched?.bar, "The file holds 4 bar, which is not picked in its place")
            assertNull(selected)
            assertFalse(vm.state.value.canWrite)
            assertEquals(5, stored)
            assertEquals("5 bar is not available on this car", vm.state.value.reason)
        }
    }

    @Test
    fun `Setup offers the ranges the sensor function returns for the open file`() = runTest {
        page(stored = null) {
            advanceUntilIdle()
            assertEquals(listOf(3, 4, 5), setup.uiState.value.pressureRanges)
        }
    }

    @Test
    fun `a digital car past its factory revision still offers the factory range in Setup`() = runTest {
        val factory = PressureSensorsModelTest.sentTables()
        val definition = resolvePressureSensors(factory)
        val four = pressureSensorPresets(definition).single { it.bar == 4 }
        val writes = assertNotNull(definition.writes(four))
        val current = factory.map { before -> writes.singleOrNull { it.first == before.first } ?: before }
        val stock = File("R0.bin")
        val calibration = FakeCalibrationRepository(
            CalibrationState(tables = current, binFile = File("R2.bin"), mapSource = File("R2.bin")),
        ).apply {
            revisionBins["rs3" to 0] = stock
            binTables[stock] = factory
        }
        val app = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), calibration) {
                    FakeLogSessionRepository()
                },
            ),
        )
        try {
            val car = Car(id = "rs3", customerId = "you", name = "RS3", family = EcuPlatform.MED17, createdAt = "2026-12-26T00:00:00Z")
            val context = CarContext.forCar(car)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "pressure-factory")
            val setup = ConfigurationViewModel(scope.get<CarSession> { parametersOf(context) })
            advanceUntilIdle()
            assertEquals(listOf(3, 4), setup.uiState.value.pressureRanges)
            setup.close()
            scope.close()
        } finally {
            app.close()
        }
    }
}
