package di

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.med17.PressureSensorConstant.Factor
import domain.model.med17.PressureSensorConstant.Offset
import domain.model.med17.PressureSensorKey
import domain.model.med17.PressureSensorPosition.BeforeThrottle
import domain.model.med17.PressureSensorPosition.Manifold
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import ui.screens.pressuresensors.PressureSensorsModelTest
import ui.screens.pressuresensors.PressureSensorsViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is typed over the file's constants on Pressure Sensors. */
@OptIn(ExperimentalCoroutinesApi::class)
class PressureSensorsViewModelTest {

    private class Page(
        val vm: PressureSensorsViewModel,
        val repository: FakeCalibrationRepository,
        val writer: FakeBinWriteGateway,
        val scheduler: () -> Unit,
    )

    private fun TestScope.page(
        tables: List<Pair<TableDefinition, Map3d>> = PressureSensorsModelTest.analogTables(),
        block: Page.() -> Unit,
    ) {
        val bin = File("unused.bin")
        val repository = FakeCalibrationRepository(CalibrationState(tables = tables, binFile = bin, mapSource = bin))
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "rs3", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val app = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), repository, writer) {
                FakeLogSessionRepository()
            }),
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "pressure-sensors")
            val vm = PressureSensorsViewModel(scope.get<CarSession> { parametersOf(context) })
            advanceUntilIdle()
            Page(vm, repository, writer) { advanceUntilIdle() }.block()
            vm.close()
            scope.close()
        } finally {
            app.close()
        }
    }

    private val factor = PressureSensorKey(Manifold, Factor)

    @Test
    fun `the file's own value typed back is no typed value`() = runTest {
        page {
            vm.type(factor, "1250")
            scheduler()
            assertEquals(mapOf(factor to "1250"), vm.state.value.typed)
            assertEquals(1, vm.state.value.changeCount)

            vm.type(factor, "900.00")
            scheduler()
            assertTrue(vm.state.value.typed.isEmpty())
            assertEquals(0, vm.state.value.changeCount)
            assertTrue(vm.state.value.canWrite)
        }
    }

    @Test
    fun `Reset takes back one card's values only`() = runTest {
        page {
            vm.type(factor, "1250")
            vm.type(PressureSensorKey(BeforeThrottle, Offset), "-100")
            vm.reset(Manifold)
            scheduler()
            assertEquals(setOf(PressureSensorKey(BeforeThrottle, Offset)), vm.state.value.typed.keys)
        }
    }

    @Test
    fun `text that is no number greys the write with its reason`() = runTest {
        page {
            vm.type(factor, "12x")
            scheduler()
            assertFalse(vm.state.value.canWrite)
            assertEquals("Manifold factor is not a number", vm.state.value.reason)
        }
    }

    @Test
    fun `a write with nothing changed writes nothing and asks nothing`() = runTest {
        page {
            vm.requestWrite(writer.writeTarget)
            scheduler()
            assertNull(vm.state.value.confirmation)
            assertTrue(vm.state.value.nothingToWrite)
            assertTrue(writer.writtenBatches.isEmpty())
        }
    }

    @Test
    fun `typed values stay while the file's do and go when they change`() = runTest {
        page {
            vm.type(factor, "1250")
            repository.updateState { it.copy(readCommit = it.readCommit + 1) }
            scheduler()
            assertEquals("1250", vm.state.value.typed[factor])

            repository.updateState { state ->
                state.copy(tables = state.tables.map { (definition, map) ->
                    definition to if (definition.tableName == "PIntkVUs_facCnvnSlopAdc_C")
                        Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(950.0))) else map
                })
            }
            scheduler()
            assertTrue(vm.state.value.typed.isEmpty())
        }
    }
}
