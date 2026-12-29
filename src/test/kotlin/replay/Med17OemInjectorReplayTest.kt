package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextReplacement
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.assertEquals

/**
 * A MED17 car whose definition holds no Dyno Spectrum map switch opens with the OEM strategy. It still has a port and a
 * direct injector, so the KRKATE tab must work on the maps Setup offers for them. Expected values: [InjectionW7].
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
@Tag("replay")
class Med17OemInjectorReplayTest : ProjectReplayTest() {

    @Test
    fun `404E without DS1 maps - the KRKATE tab writes the port and the direct injector picked in Setup`() {
        val folder = tempDir("mxt-oem-injector")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(folder, "MED17_1_62_STOCK.bin"))
        File(folder, "oem.xdf").writeText(
            """<XDFFORMAT version="1.60"><XDFHEADER><BASEOFFSET offset="0" subtract="0"/></XDFHEADER>
            ${scalar("KRKATEPFI", InjectionW7.KRKTE_PFI)}${scalar("KRKATE", InjectionW7.KRKTE_GDI)}</XDFFORMAT>"""
        )
        val store = firstStart()
        val chooser = FakeFileChooser()
        app(chooser, window = Size(1600f, 2000f)) {
            addCustomer("OEM")
            click("customer-home-new-car")
            chooser.queueOpen(stock)
            click("new-car-choose-bin")
            waitUntil(timeoutMillis = WAIT_MS) { exists("new-car-family-chip") || exists("new-car-no-family") }
            if (exists("new-car-no-family")) click("new-car-family-MED17")
            waitForTag("new-car-name")
            typeInto("new-car-name", "OEM TT RS")
            click("new-car-profile-none")
            click("new-car-create")
            waitForTag("revisions-title")
            val car = projectFixture!!.openCar!!
            openSection("Setup")
            waitForMap("KRKATEPFI") { _, _ -> true }
            pick("KRKATE (Port)", "KRKATEPFI")
            pick("KRKATE (Direct)", "KRKATE")
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(car.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }

            openStep(CalibrationStepId.INJECTORS)
            // Direct Injector opens first on MED17.
            waitUntil("the page reads the direct injector's map", timeoutMillis = 5_000) {
                writeBandBefore("med17-direct-write-band").firstOrNull() == "0.032156"
            }
            onAllNodesWithTag("map-switch-picker").assertCountEquals(0)
            assertEquals(1, writeBandAfter("med17-direct-write-band").size, "E0 and E100 values belong to the DS1 map switch")

            showInjectorsView("port")
            waitUntil("the page reads the port injector's map", timeoutMillis = 5_000) {
                writeBandBefore("med17-port-write-band").firstOrNull() == "0.238396"
            }
            // No profile fits an OEM car, so the fields start on other values: the tuner enters the 2.5's engine, fuel and injector.
            typeInjectorField("med17-displacement", "2.48")
            typeInjectorField("med17-cylinders", "5")
            typeInjectorField("med17-fuel-density", "0.755")
            typeInjectorField("med17-injector-flow", "440")
            writeInjectorBand("KRKATE_PFI")
            assertEquals(InjectionW7.PFI_440, InjectionW7.bytes(draft.readBytes(), InjectionW7.KRKTE_PFI, 2), "the port injector's constant")
            assertEquals(InjectionW7.GDI_STOCK, InjectionW7.bytes(draft.readBytes(), InjectionW7.KRKTE_GDI, 2), "the direct injector's constant")

            showInjectorsView("direct")
            waitUntil(timeoutMillis = 5_000) { writeBandBefore("med17-direct-write-band").firstOrNull() == "0.032156" }
            typeInjectorField("med17-injector-flow", "440")
            writeInjectorBand("KRKATE")
            assertEquals(InjectionW7.PFI_440, InjectionW7.bytes(draft.readBytes(), InjectionW7.KRKTE_PFI, 2), "the port injector's constant")
            assertEquals(InjectionW7.PFI_440, InjectionW7.bytes(draft.readBytes(), InjectionW7.KRKTE_GDI, 2), "the direct injector's constant")
        }
    }

    private fun SkikoComposeUiTest.pick(row: String, map: String) {
        click("config-map-select-$row")
        onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(map)
        waitForTag("map-picker-item-$map")
        click("map-picker-item-$map")
        click("map-picker-set")
        waitUntil(timeoutMillis = 5_000) { map in text("config-map-row-name-$row") }
    }

    private fun scalar(title: String, address: Int) =
        """<XDFTABLE uniqueid="0x$address" flags="0x0"><title>$title</title><XDFAXIS id="z">
        <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/>
        <units>ms/%</units><MATH equation="X/96000"><VAR id="X"/></MATH></XDFAXIS></XDFTABLE>"""
}
