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
import data.model.EcuPlatform
import data.project.CarHardware
import data.project.CarSetup
import data.project.LegacyInjectorConflict
import domain.model.me7.mapSensorPointsForRange
import support.TestCarFixture
import support.onAllNodesWithTagExists
import support.runDesktopComposeUiTest
import ui.navigation.NavigationState
import ui.screens.dualinjection.Med17InjectorsScreen
import ui.screens.dualinjection.Med17InjectorsView
import ui.screens.fueling.FuelingScreen
import ui.screens.me7maps.Me7ProtectionScreen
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
            assertEquals(mapSensorPointsForRange(3000.0), hardware().mapSensor)

            show(Page.MAP_SENSOR)
            onNodeWithTag("map-wizard-p2").assertExists()
            check(fieldShows("3000")) { "MAP Sensor opens on the sensor on the car, not the file's" }
            type("map-wizard-range", "4000")
            assertEquals(mapSensorPointsForRange(4000.0), hardware().mapSensor)

            // A point typed by hand is the sensor too; half a number is not.
            type("map-wizard-p2", "5")
            assertEquals(mapSensorPointsForRange(4000.0), hardware().mapSensor)
            type("map-wizard-p2", "4100")
            assertEquals(4100.0, hardware().mapSensor?.p2Hpa)
            assertEquals(4000.0, hardware().mapSensorRangeMbar, "A typed point leaves the range above it")

            show(Page.SETUP)
            onNodeWithTag("setup-map-sensor").performScrollTo()
            check(fieldShows("4000")) { "Setup shows the range saved with the points" }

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

    private fun writeMed17PortXdfAndBin(dir: File): Pair<File, File> {
        val xdf = File(dir, "med17_port.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFTABLE uniqueid="0x1">
                    <title>KRKATE</title>
                    <description>KRKATE</description>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x04" mmedelementsizebits="16" mmedtypeflags="0x02" mmedrowcount="1" mmedcolcount="1"/>
                      <units>ms/%</units>
                      <MATH equation="0.0001 * X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2">
                    <title>KRKATEPFI</title>
                    <description>KRKATEPFI</description>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x02" mmedelementsizebits="16" mmedtypeflags="0x02" mmedrowcount="1" mmedcolcount="1"/>
                      <units>ms/%</units>
                      <MATH equation="0.0001 * X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent(),
            )
        }
        val bin = File(dir, "med17_port.bin").apply {
            val bytes = ByteArray(64)
            bytes[0x04] = 0x42.toByte(); bytes[0x05] = 0x01.toByte()
            bytes[0x02] = 0xA8.toByte(); bytes[0x03] = 0x02.toByte()
            writeBytes(bytes)
        }
        return xdf to bin
    }

    private fun bundledMed17(marker: String) =
        fixture.controller.defaultProfiles.value.single {
            it.ecuPlatform == EcuPlatform.MED17.name && it.name.contains(marker)
        }

    @Test
    fun `a new DNWA car shows DNWA original in Setup, picking DAZA matches a new DAZA car, DAZA to DNWA shows DNWA original, and a typed size stays`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val (xdf, bin) = writeMed17PortXdfAndBin(fixture.root)
            val dnwa = bundledMed17("DNWA")
            val daza = bundledMed17("DAZA")

            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
                carName = "RS3 DNWA",
                profileName = dnwa.name,
            )
            showPages()

            // New DNWA car: hardware empty, settings 1333, Setup picker reads "DNWA original".
            assertNull(hardware().directCcMinAt100Bar)
            assertEquals(1333.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
            onNodeWithTag("setup-direct-injectors").assertTextEquals("DNWA original")

            // Pick DAZA by hand: settings 1077, Setup reads "Unspecified" (same as a new DAZA car).
            fixture.applyProfile(daza)
            waitForIdle()
            assertNull(hardware().directCcMinAt100Bar)
            assertEquals(1077.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
            onNodeWithTag("setup-direct-injectors").assertTextEquals("Unspecified")

            // Pick DNWA by hand from DAZA: settings 1333, Setup reads "DNWA original".
            fixture.applyProfile(dnwa)
            waitForIdle()
            assertNull(hardware().directCcMinAt100Bar)
            assertEquals(1333.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
            onNodeWithTag("setup-direct-injectors").assertTextEquals("DNWA original")

            // Picking a size in Setup records it as hardware and keeps it through both picks.
            pick("setup-direct-injectors", "DAZA original")
            assertEquals(1077.0, hardware().directCcMinAt100Bar)
            fixture.applyProfile(dnwa)
            waitForIdle()
            assertEquals(1077.0, hardware().directCcMinAt100Bar)
            assertEquals(1077.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
            onNodeWithTag("setup-direct-injectors").assertTextEquals("DAZA original")

            fixture.applyProfile(daza)
            waitForIdle()
            assertEquals(1077.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
            onNodeWithTag("setup-direct-injectors").assertTextEquals("DAZA original")

            // Confirm a fresh DAZA car also reads "Unspecified".
            val freshDaza = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = File(fixture.root, "med17_daza.bin").apply { bin.copyTo(this) },
                xdf = xdf,
                carName = "RS3 DAZA",
                profileName = daza.name,
            )
            assertEquals(freshDaza.car.id, fixture.openCar?.id)
            assertEquals(opened.car.family, freshDaza.car.family)
            waitForIdle()
            onNodeWithTag("setup-direct-injectors").assertTextEquals("Unspecified")
        }

    @Test
    fun `picking Unspecified on a new DNWA car stays Unspecified and resets settings to 1077`() =
        runDesktopComposeUiTest(width = 1440, height = 4000) {
            val (xdf, bin) = writeMed17PortXdfAndBin(fixture.root)
            val dnwa = bundledMed17("DNWA")
            fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
                carName = "RS3 DNWA Unspecified",
                profileName = dnwa.name,
            )
            showPages()

            assertNull(hardware().directCcMinAt100Bar)
            onNodeWithTag("setup-direct-injectors").assertTextEquals("DNWA original")

            pick("setup-direct-injectors", "Unspecified")

            onNodeWithTag("setup-direct-injectors").assertTextEquals("Unspecified")
            assertNull(hardware().directCcMinAt100Bar)
            assertEquals(1077.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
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
