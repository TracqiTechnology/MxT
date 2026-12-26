package ui.screens.dualinjection

import data.model.EcuPlatform
import data.preferences.InMemoryUiPreferencesStore
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import di.MxTKoin
import di.TestDispatcherProvider
import di.mxTStoreAppModule
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The numbers of the MED17 Injectors page, typed with a decimal comma, over the real store: car.json and back. */
class Med17DecimalCommaReadBackTest {

    @Test
    fun `numbers typed with a decimal comma are on the page when the car is opened again`(@TempDir dir: File) {
        val root = File(dir, "store")
        val carId = ProjectStore(root).let { store ->
            store.createCar(
                customerId = store.addCustomer("Tuner").id,
                name = "RS3",
                family = EcuPlatform.MED17,
                stockBin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256) { it.toByte() }) },
                definitions = CarDefinitions(xdf = File(dir, "def.xdf").apply { writeText("<XDFFORMAT></XDFFORMAT>") }.absolutePath),
                profileName = Car.NO_PROFILE,
                partNumber = null,
            ).id
        }

        withInjectors(root, carId) { vm ->
            vm.updateCylinders("5")
            vm.updateDisplacement("2,52")
            vm.updateAirDensity("1,25")
            vm.updateE0Density("0,745")
            vm.updateE0Afr("14,1")
            vm.updateE100Density("0,785")
            vm.updateE100Afr("9,2")
            vm.updateNativeDensity("0,742")
            vm.updateNativeAfr("14,3")
            vm.updatePortTvub14v("0,85")
        }

        withInjectors(root, carId) { vm ->
            assertEquals(
                Med17EngineFuelInputs(
                    airDensity = "1.25",
                    displacement = "2.52",
                    cylinders = "5",
                    e0Density = "0.745",
                    e0Afr = "14.1",
                    e100Density = "0.785",
                    e100Afr = "9.2",
                    nativeDensity = "0.742",
                    nativeAfr = "14.3",
                ),
                vm.uiState.value.engineFuel,
            )
            assertEquals("0.85", vm.uiState.value.port.tvubDeadTime14v)
        }
    }

    /** The page's view model on a store read from disk, as after a restart of the app. */
    private fun withInjectors(root: File, carId: String, block: (DualInjectionViewModel) -> Unit) {
        val dispatchers = TestDispatcherProvider(Dispatchers.Unconfined)
        val controller = AppProjectController(ProjectStore(root), dispatchers = dispatchers)
        val koinApp = MxTKoin.createApplication(listOf(mxTStoreAppModule(controller, InMemoryUiPreferencesStore(), dispatchers)))
        try {
            controller.openCar(carId)
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, context, "comma")
            scope.get<DualInjectionViewModel> { parametersOf(context) }.use(block)
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
