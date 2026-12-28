package ui.screens.configuration

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.project.CarHardware
import data.project.CarSetup
import data.project.LegacyInjectorConflict
import domain.model.me7.MapSensorWizard.MapSensorPill
import support.TestCarFixture
import support.onAllNodesWithTagExists
import ui.navigation.NavigationState
import ui.screens.dualinjection.Med17InjectorsScreen
import ui.screens.dualinjection.Med17InjectorsView
import ui.screens.fueling.FuelingScreen
import ui.screens.me7maps.Me7ProtectionScreen
import ui.screens.me7maps.points
import ui.screens.projects.NewCarScreen
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The parts on the car, said once: Setup and the calculator pages show and change the same values. */
@OptIn(ExperimentalTestApi::class)
class HardwareFieldsTest {

    private lateinit var fixture: TestCarFixture

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    private enum class Page { SETUP, INJECTORS, MAP_SENSOR, MED17_INJECTORS }

    private var page by mutableStateOf(Page.SETUP)

    private fun ComposeUiTest.showPages() {
        setContent {
            MxTTheme {
                fixture.ProvideKoin {
                    when (page) {
                        Page.SETUP -> ConfigurationScreen(NavigationState())
                        Page.INJECTORS -> FuelingScreen()
                        Page.MAP_SENSOR -> Me7ProtectionScreen()
                        Page.MED17_INJECTORS -> Med17InjectorsScreen(initialView = Med17InjectorsView.DIRECT_INJECTOR)
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.show(next: Page) {
        page = next
        waitForIdle()
    }

    private fun ComposeUiTest.type(tag: String, text: String) {
        onNodeWithTag(tag).performScrollTo().performTextReplacement(text)
        waitForIdle()
    }

    private fun ComposeUiTest.click(tag: String) {
        onNodeWithTag(tag, useUnmergedTree = true).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.pick(picker: String, option: String) {
        onNodeWithTag(picker).performScrollTo().performClick()
        waitForIdle()
        click("$picker-option-$option")
    }

    private fun ComposeUiTest.fieldShows(text: String) =
        onAllNodes(hasText(text) and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()

    private fun hardware() = fixture.settings.hardware.value

    @Test
    fun `an ME7 car's parts are the same values in Setup, on Injectors and on MAP Sensor, and no BIN changes`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val bin = File(fixture.root, "stock.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this) }
            val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf)
            val stock = opened.r0Bin!!.readBytes()
            val working = bin.readBytes()
            showPages()

            // Nothing was said, so nothing is claimed.
            assertNull(hardware().injectorCcMin)
            listOf("4", "42", "420").forEach { type("setup-injectors", it) }
            assertEquals(420.0, hardware().injectorCcMin)
            type("setup-injectors", "42x")
            assertEquals(420.0, hardware().injectorCcMin, "Text that is no number saves nothing")
            type("setup-injectors", "440")

            show(Page.INJECTORS)
            check(fieldShows("440.0")) { "Injectors starts from the size said in Setup" }
            onNode(hasText("440.0") and hasSetTextAction()).performTextReplacement("630")
            waitForIdle()
            assertEquals(630.0, hardware().injectorCcMin)

            show(Page.SETUP)
            check(fieldShows("630")) { "Setup shows the size typed on Injectors" }

            pick("setup-maf-housing", "82 mm RS4")
            assertEquals(82.0, hardware().mafHousingMm)
            type("setup-map-sensor", "3000")
            assertEquals(MapSensorPill.BAR_3_0.points(), hardware().mapSensor)

            show(Page.MAP_SENSOR)
            onNodeWithTag("map-wizard-p2").assertExists()
            check(fieldShows("3000.0")) { "MAP Sensor opens on the sensor on the car, not the file's" }
            click("map-preset-${MapSensorPill.BAR_4_0.ordinal}")
            assertEquals(MapSensorPill.BAR_4_0.points(), hardware().mapSensor)

            // A point typed by hand is the sensor too; half a number is not.
            onNode(hasText("4000.0") and hasSetTextAction()).performTextReplacement("5")
            waitForIdle()
            assertEquals(MapSensorPill.BAR_4_0.points(), hardware().mapSensor)
            onNode(hasText("5") and hasSetTextAction()).performTextReplacement("5000")
            waitForIdle()
            assertEquals(5000.0, hardware().mapSensor?.p2Hpa)

            show(Page.SETUP)
            onNodeWithTag("setup-map-sensor").performScrollTo()
            onNode(hasText("5000") and hasSetTextAction()).assertExists()

            click("setup-injectors-clear")
            assertNull(hardware().injectorCcMin)
            show(Page.INJECTORS)
            check(fieldShows("349.0")) { "A cleared size leaves the page on the family's value" }

            assertContentEquals(stock, opened.r0Bin.readBytes())
            assertContentEquals(working, bin.readBytes())
        }

    @Test
    fun `two sizes saved apart before are offered until one is chosen`() =
        runDesktopComposeUiTest(width = 1100, height = 2000) {
            fixture.openCar(
                family = EcuPlatform.ME7,
                setup = CarSetup(hardware = CarHardware(legacyInjectorConflict = LegacyInjectorConflict(630.0, 720.0))),
            )
            showPages()

            onNodeWithTag("setup-injector-conflict").assertExists()
            click("setup-injector-conflict-open-loop")

            assertEquals(720.0, hardware().injectorCcMin)
            assertNull(hardware().legacyInjectorConflict)
            assertEquals(0, onAllNodesWithTag("setup-injector-conflict").fetchSemanticsNodes().size)
        }

    @Test
    fun `each family is asked for the parts it has a calculation for`() =
        runDesktopComposeUiTest(width = 1100, height = 2000) {
            fixture.openCar(family = EcuPlatform.MED9, carName = "GTI")
            showPages()
            onNodeWithTag("setup-injectors").assertExists()
            assertEquals(0, onAllNodes(hasTestTag("setup-maf-housing")).fetchSemanticsNodes().size)
            assertEquals(0, onAllNodes(hasTestTag("setup-map-sensor")).fetchSemanticsNodes().size)

            fixture.openCar(family = EcuPlatform.MOTRONIC, carName = "TT")
            waitForIdle()
            onNodeWithTag("setup-injectors").assertExists()
            pick("setup-maf-housing", "70 mm")
            assertEquals(70.0, hardware().mafHousingMm)
            assertEquals(0, onAllNodes(hasTestTag("setup-map-sensor")).fetchSemanticsNodes().size)
        }

    @Test
    fun `a MED17 car's injector sizes are one value in Setup and on Injectors`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            fixture.openCar(family = EcuPlatform.MED17, carName = "RS3")
            showPages()
            assertEquals(0, onAllNodes(hasTestTag("setup-injectors")).fetchSemanticsNodes().size)
            type("setup-direct-injectors", "1200")
            assertEquals(1200.0, hardware().directCcMinAt100Bar)

            show(Page.MED17_INJECTORS)
            onNodeWithTag("med17-injector-flow").assertTextEquals("1200.0")
            type("med17-injector-flow", "1300")
            assertEquals(1300.0, hardware().directCcMinAt100Bar)

            show(Page.SETUP)
            check(fieldShows("1300"))
        }

    private fun ComposeUiTest.openNewCar() {
        val nav = NavigationState().apply { navigateToNewCar() }
        setContent {
            MxTTheme {
                CompositionLocalProvider {
                    fixture.ProvideKoin { NewCarScreen(nav) }
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun `New car asks for the injectors, keeps them, and leaves them unsaid when left empty`() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            fixture.controller.openCustomer(fixture.controller.addCustomer("Marco Ruiz").id)
            openNewCar()
            click("new-car-family-ME7")
            type("new-car-name", "2001 Audi S4")
            onNodeWithTag("new-car-create").assertIsEnabled()

            type("new-car-injectors", "44o")
            onNodeWithTag("new-car-create").assertIsNotEnabled()
            type("new-car-injectors", "440")
            onNodeWithTag("new-car-create").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.openCar != null }

            val car = fixture.openCar!!
            assertEquals(CarHardware(injectorCcMin = 440.0), car.setup.hardware)
            assertEquals(440.0, fixture.settings.loadPrimaryFuelingSettings().fuelInjectorSize)
        }

    @Test
    fun `New car asks a MED17 car with no definition for no injector`() =
        runDesktopComposeUiTest(width = 1100, height = 900) {
            fixture.controller.openCustomer(fixture.controller.addCustomer("Marco Ruiz").id)
            openNewCar()
            click("new-car-family-MED17")

            check(!onAllNodesWithTagExists("new-car-injectors"))
        }
}
