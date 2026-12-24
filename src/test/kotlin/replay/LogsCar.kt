package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.logger.LoggerManager
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import domain.port.DispatcherProvider
import support.AppDispatchers
import support.TestCarFixture
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import ui.screens.logger.LocalLoggerManager
import java.io.Closeable
import java.io.File
import java.nio.file.Files

/**
 * A store-backed car with a real stock BIN in a fresh project folder, for sessions about the logs
 * a car owns. [root] stays on disk so [reopen] can start a fresh [TestCarFixture] over the same folder.
 */
class LogsCar(
    val root: File,
    var car: Car,
    var fixture: TestCarFixture,
) : Closeable {
    val id get() = car.id

    /** Changes the car's record and waits until the open car shows the change. */
    fun edit(transform: (Car) -> Car) {
        val updated = fixture.store.updateCar(id, transform)
        val deadline = System.currentTimeMillis() + 10_000
        while (fixture.openCar != updated && System.currentTimeMillis() < deadline) Thread.sleep(20)
        car = fixture.openCar ?: updated
    }

    /** The app started again over the same project folder: in-memory log choices are gone cleanly. */
    fun reopen() {
        val old = fixture
        runCatching { old.koinApp.close() }
        val fresh = TestCarFixture(root = root, deleteRootOnClose = false)
        val customer = fresh.store.customers.value.first()
        fresh.controller.openCustomer(customer.id)
        fresh.controller.openCar(id)
        fixture = fresh
        ReplayHarness.setActiveFixture(fresh)
        car = fresh.openCar!!
    }

    override fun close() {
        if (ReplayHarness.activeFixture === fixture) {
            ReplayHarness.setActiveFixture(null)
        }
        fixture.close()
    }

    companion object {
        fun install(
            family: EcuPlatform,
            bin: File,
            xdf: File,
            name: String = "Test car",
            partNumber: String? = null,
            vin: String? = null,
            dispatchers: DispatcherProvider = AppDispatchers,
        ): LogsCar {
            ReplayFixtures.require(bin)
            ReplayFixtures.require(xdf)
            val root = Files.createTempDirectory("mxt-logs-store").toFile().also { it.deleteOnExit() }
            val fixture = TestCarFixture(root = root, dispatchers = dispatchers, deleteRootOnClose = false)
            val customer = fixture.ensureCustomer("You")
            val car = fixture.controller.createCar(
                customerId = customer.id,
                name = name,
                family = family,
                stockBin = bin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = null,
                partNumber = partNumber,
            )
            if (vin != null) fixture.store.updateCar(car.id) { it.copy(vin = Car.normalizeVin(vin)) }
            fixture.store.setOnTheCar(car.id, 0)
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(car.id)
            ReplayHarness.setActiveFixture(fixture)
            return LogsCar(root, fixture.openCar ?: car, fixture)
        }
    }
}

/** The app over the open car, with [chooser] answering file dialogs and [logger] standing in for the ECU logger. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.showCarApp(
    chooser: FakeFileChooser,
    nav: NavigationState,
    logger: LoggerManager? = null,
    fixture: TestCarFixture? = null,
) {
    val active = fixture ?: ReplayHarness.currentFixture()
    setContent {
        active.ProvideKoin {
            CompositionLocalProvider(
                LocalFileChooser provides chooser,
                LocalClipboardManager provides InMemoryClipboard(),
                LocalLoggerManager provides logger,
            ) { MxTApp(nav) }
        }
    }
    waitForIdle()
}
