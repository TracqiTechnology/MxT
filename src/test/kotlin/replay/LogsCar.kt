package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CurrentProject
import data.project.ProjectStore
import ui.components.LocalFileChooser
import ui.screens.axisrescaler.InMemoryClipboard
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.logger.LocalLoggerManager
import data.logger.LoggerManager
import ui.screens.logs.LogChoices
import java.io.File
import java.nio.file.Files

/**
 * A car with a real stock BIN in a fresh project folder, for the sessions about the logs a car owns. [root] stays
 * on disk so [reopen] can start the app again over the same folder.
 */
class LogsCar(val root: File, var car: Car) {
    val id get() = car.id

    /** Changes the car's record and waits until the open car shows the change. */
    fun edit(transform: (Car) -> Car) {
        val updated = CurrentProject.store.value.updateCar(id, transform)
        val deadline = System.currentTimeMillis() + 10_000
        while (CurrentProject.car.value != updated && System.currentTimeMillis() < deadline) Thread.sleep(20)
        car = CurrentProject.car.value ?: updated
    }

    /** The app started again over the same project folder: what is in memory (the log choices) is gone. */
    fun reopen() {
        LogChoices.clear()
        val store = ProjectStore(root)
        CurrentProject.useStore(store)
        val customer = store.customers.value.first()
        CurrentProject.openCustomer(customer.id)
        CurrentProject.openCar(id)
        car = CurrentProject.car.value!!
    }

    companion object {
        fun install(
            family: EcuPlatform, bin: File, xdf: File, name: String = "Test car",
            partNumber: String? = null, vin: String? = null,
        ): LogsCar {
            ReplayFixtures.require(bin)
            ReplayFixtures.require(xdf)
            val root = Files.createTempDirectory("mxt-logs-store").toFile().also { it.deleteOnExit() }
            LogChoices.clear()
            val store = ProjectStore(root)
            CurrentProject.useStore(store)
            val customer = store.addCustomer("You")
            val car = store.createCar(customer.id, name, family, bin, CarDefinitions(xdf = xdf.absolutePath), null, partNumber)
            if (vin != null) store.updateCar(car.id) { it.copy(vin = Car.normalizeVin(vin)) }
            store.setOnTheCar(car.id, 0)
            CurrentProject.openCustomer(customer.id)
            CurrentProject.openCar(car.id)
            return LogsCar(root, CurrentProject.car.value ?: car)
        }
    }
}

/** The app over the open car, with [chooser] answering file dialogs and [logger] standing in for the ECU logger. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.showCarApp(chooser: FakeFileChooser, nav: NavigationState, logger: LoggerManager? = null) {
    setContent {
        CompositionLocalProvider(
            LocalFileChooser provides chooser,
            LocalClipboardManager provides InMemoryClipboard(),
            LocalLoggerManager provides logger,
        ) { MxTApp(nav) }
    }
    waitForIdle()
}
