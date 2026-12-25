package ui.screens.projects

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import support.TestCarFixture
import support.onAllNodesWithTagExists
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.AppScreen
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.screens.plotter.LogPlotterScreen
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ChooseCustomerBackAndQuickRowsTest {

    private lateinit var fixture: TestCarFixture

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `issue 277 - ChooseCustomerScreen hides back link without open car and returns to open car when one is active`() = runComposeUiTest {
        val nav = NavigationState().apply { navigateToChooseCustomer() }

        setContent {
            MxTTheme {
                fixture.ProvideKoin {
                    ChooseCustomerScreen(nav)
                }
            }
        }
        waitForIdle()
        assertFalse(onAllNodesWithTagExists("customer-back-to-car"), "no back link when no car is open")

        // QuickCustomers icon badges & chevrons are present.
        onNodeWithTag("quick-open-bin-icon", useUnmergedTree = true).assertExists()
        onNodeWithTag("quick-open-bin-chevron", useUnmergedTree = true).assertExists()
        onNodeWithTag("quick-open-log-icon", useUnmergedTree = true).assertExists()
        onNodeWithTag("quick-open-log-chevron", useUnmergedTree = true).assertExists()
        onNodeWithTag("quick-unfiled-icon", useUnmergedTree = true).assertExists()
        onNodeWithTag("quick-unfiled-chevron", useUnmergedTree = true).assertDoesNotExist()

        // Open a car and navigate to ChooseCustomer from it.
        val bin = File(fixture.root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        fixture.openCar(family = EcuPlatform.ME7, bin = bin, carName = "2001 Audi S4", awaitParse = false)
        nav.syncOpen(hasCustomer = true, hasCar = true)
        nav.navigateToCar(CarSection.Setup)
        nav.navigateToChooseCustomer()
        waitForIdle()

        onNodeWithTag("customer-back-to-car").assertExists()
        onNodeWithTag("customer-back-to-car").assertTextEquals("← 2001 Audi S4")
        onNodeWithTag("customer-back-to-car").performClick()
        waitForIdle()

        assertEquals(AppScreen.Car(CarSection.Setup), nav.screen)
        assertEquals(CarSection.Setup, nav.carSection)
        assertEquals("2001 Audi S4", fixture.controller.openCar.value?.name)
    }

    @Test
    fun `QuickPlotter shows no-BIN notice with Import a BIN link only for a BIN-less car and imports Rev 0`() = runComposeUiTest {
        val customer = fixture.controller.addCustomer("Marco Ruiz")
        val car = fixture.controller.createCarWithoutBin(
            customerId = customer.id,
            name = "Log-only S4",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = Car.NO_PROFILE,
            partNumber = null,
        )
        fixture.controller.openCar(car.id)

        val stock = File(fixture.root, "imported-from-plotter.bin").apply { writeBytes(ByteArray(128) { it.toByte() }) }
        val chooser = object : FileChooser {
            override fun open(title: String, filter: ((String) -> Boolean)?): File? = stock
            override fun save(title: String, suggestedName: String?): File? = null
        }

        setContent {
            MxTTheme {
                CompositionLocalProvider(LocalFileChooser provides chooser) {
                    fixture.ProvideKoin {
                        val open = fixture.controller.openCar.value ?: car
                        LogPlotterScreen(car = open)
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithTag("plotter-no-bin-notice").assertExists()
        onNodeWithText("This car has no BIN yet.").assertExists()
        onNodeWithTag("plotter-import-bin").performClick()
        waitForIdle()
        onNodeWithTag("import-confirm").performClick()
        waitForIdle()

        val updated = fixture.controller.openCar.value!!
        assertEquals(1, updated.revisions.size)
        assertEquals(0, updated.revisions.single().number)
        assertEquals(0, updated.activeRevision)
        assertTrue(updated.workingBin != null && File(updated.workingBin!!).isFile)
    }

    @Test
    fun `Plotter import of a BIN that cannot be read says so and leaves the car without a BIN`() = runComposeUiTest {
        val customer = fixture.controller.addCustomer("Marco Ruiz")
        val car = fixture.controller.createCarWithoutBin(
            customerId = customer.id,
            name = "Log-only S4",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = Car.NO_PROFILE,
            partNumber = null,
        )
        fixture.controller.openCar(car.id)

        // Picked in the chooser, gone by the time it is copied.
        val gone = File(fixture.root, "8D0907551M-0002.bin")
        val chooser = object : FileChooser {
            override fun open(title: String, filter: ((String) -> Boolean)?): File? = gone
            override fun save(title: String, suggestedName: String?): File? = null
        }

        setContent {
            MxTTheme {
                CompositionLocalProvider(LocalFileChooser provides chooser) {
                    fixture.ProvideKoin { LogPlotterScreen(car = fixture.controller.openCar.value ?: car) }
                }
            }
        }
        waitForIdle()
        onNodeWithTag("plotter-import-bin").performClick()
        waitForIdle()
        if (onAllNodesWithTagExists("import-confirm")) onNodeWithTag("import-confirm").performClick()
        waitForIdle()

        onNodeWithTag("plotter-import-error").assertTextContains("Could not import 8D0907551M-0002.bin", substring = true)
        assertTrue(fixture.controller.openCar.value!!.revisions.isEmpty(), "nothing was imported")
        onNodeWithTag("plotter-import-bin").assertExists()
    }
}
