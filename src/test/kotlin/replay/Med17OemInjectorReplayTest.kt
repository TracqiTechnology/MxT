package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
            waitUntil(timeoutMillis = WAIT_MS) { text("strategy-hint").contains("OEM Bosch") }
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

            openStep(CalibrationStepId.INJECTORS, "Fueling")
            openView("KRKATE")
            waitUntil("the KRKATE tab reads the port injector's map", timeoutMillis = 5_000) { exists("krkte-bin-value") }
            assertEquals("In BIN: 0.238396 ms/%", text("krkte-bin-value"))
            assertFalse(exists("krkte-dual-fuel-toggle"), "E0 and E100 values belong to the DS1 map switch")
            // No profile fits an OEM car, so the fields start on the 2.7T's values: the tuner enters the 2.5's engine, fuel and injector.
            for ((held, entered) in listOf("2.6976" to "2.48", "6" to "5", "0.7" to "0.755", "349.0" to "440"))
                onNode(hasSetTextAction() and hasText(held)).performScrollTo().performTextReplacement(entered)
            waitForIdle()
            write()
            assertEquals(InjectionW7.PFI_440, InjectionW7.bytes(draft.readBytes(), InjectionW7.KRKTE_PFI, 2), "the port injector's constant")
            assertEquals(InjectionW7.GDI_STOCK, InjectionW7.bytes(draft.readBytes(), InjectionW7.KRKTE_GDI, 2), "the direct injector's constant")

            click("krkte-target-gdi")
            waitUntil(timeoutMillis = 5_000) { text("krkte-bin-value") == "In BIN: 0.032156 ms/%" }
            write()
            assertEquals(InjectionW7.PFI_440, InjectionW7.bytes(draft.readBytes(), InjectionW7.KRKTE_PFI, 2), "the port injector's constant")
            assertEquals(InjectionW7.PFI_440, InjectionW7.bytes(draft.readBytes(), InjectionW7.KRKTE_GDI, 2), "the direct injector's constant")
        }
    }

    private fun SkikoComposeUiTest.write() {
        onNodeWithText("Write KRKATE", substring = true).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Yes").performClick()
        waitUntil(timeoutMillis = WAIT_MS) { exists("krkte-write-status") }
        assertTrue("ritten" in text("krkte-write-status"), text("krkte-write-status"))
        waitForIdle()
        mainClock.advanceTimeBy(3_500) // the status line goes away
        waitForIdle()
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
