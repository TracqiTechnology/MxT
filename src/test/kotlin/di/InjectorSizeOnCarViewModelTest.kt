package di

import data.model.EcuPlatform
import data.project.CarContext
import domain.port.CalibrationState
import domain.port.ClosedLoopFilterSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import ui.screens.fueling.FuelingViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.maf.MafViewModel
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which of the sizes typed on a calculator page are the car's injector size. */
@OptIn(ExperimentalCoroutinesApi::class)
class InjectorSizeOnCarViewModelTest {

    private fun TestScope.car(platform: EcuPlatform, block: (Scope, CarContext, FakeCarSettingsRepository) -> Unit) {
        val settings = FakeCarSettingsRepository(ClosedLoopFilterSettings(minThrottleAngle = 5.0, minRpm = 1000.0, maxDerivative = 500.0))
        val app = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    FakeCalibrationRepository(CalibrationState()),
                    settings = settings,
                ) { FakeLogSessionRepository() },
            ),
        )
        try {
            val context = CarContext.forPlatform(platform)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "injectors-on-car")
            block(scope, context, settings)
            scope.close()
        } finally {
            app.close()
        }
    }

    @Test
    fun `an open-loop filter save on the MAF page names the car's injectors only when the size changed`() = runTest {
        car(EcuPlatform.ME7) { scope, context, settings ->
            val vm = scope.get<MafViewModel> { parametersOf(context) }

            vm.saveOpenLoopSettings(vm.uiState.value.openSettings.copy(stoichAfr = 9.765))
            assertNull(settings.hardware.value.injectorCcMin, "The size the filter starts with says nothing about the car")

            vm.saveOpenLoopSettings(vm.uiState.value.openSettings.copy(fuelInjectorSize = 630.0))
            assertEquals(630.0, settings.hardware.value.injectorCcMin)
        }
    }

    @Test
    fun `a size typed on KRKTE of a MED17 car is neither its port nor its direct injector`() = runTest {
        car(EcuPlatform.MED17) { scope, context, settings ->
            val vm = scope.get<KrkteViewModel> { parametersOf(context) }

            vm.updateFuelInjectorSize("750")

            assertNull(settings.hardware.value.injectorCcMin)
            assertNull(settings.hardware.value.portCcMinAt3Bar)
            assertNull(settings.hardware.value.directCcMinAt100Bar)
            assertEquals(750.0, settings.primaryFuelingSettings.value.fuelInjectorSize)
        }
    }

    @Test
    fun `a size typed as New flow on Injector Scaling is the car's, and Reset returns to it`() = runTest {
        car(EcuPlatform.ME7) { scope, _, settings ->
            val vm = FuelingViewModel(scope.get())
            vm.updateOldFlowRate("349")

            vm.updateNewFlowRate("7")
            vm.updateNewFlowRate("72")
            vm.updateNewFlowRate("720,5")
            assertEquals(720.5, settings.hardware.value.injectorCcMin)
            assertEquals("720,5", vm.uiState.value.newFlowRate, "What is typed stays as typed")
            assertEquals("349", vm.uiState.value.oldFlowRate, "The stock flow is the page's own")

            vm.updateNewFlowRate("72x")
            assertEquals(720.5, settings.hardware.value.injectorCcMin, "Text that is no number saves nothing")

            vm.resetScaling()
            assertEquals("720.5", vm.uiState.value.newFlowRate)
            vm.close()
        }
    }
}
