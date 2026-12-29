package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.project.CarSetup
import ecu.api.CalibrationStrategy
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import replay.FuelingBandTestHelpers.clickFuelingBandWrite

/**
 * The parts on the car are said in Setup, the pages start from them, and the BIN changes only from a write band. Through
 * the app, on real files, reading the written bytes back without the app's parser.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class CarHardwareReplayTest : ProjectReplayTest() {

    private fun u16(bin: ByteArray, at: Int) = (bin[at].toInt() and 0xFF) or ((bin[at + 1].toInt() and 0xFF) shl 8)

    /** DSLGRAD: unsigned, 0.015625 hPa/V a count. DSLOFS, the next word: signed, 0.039063 hPa a count. */
    private fun dslgrad(bin: ByteArray) = u16(bin, 0x13DEC) * 0.015625
    private fun dslofs(bin: ByteArray) = u16(bin, 0x13DEE).toShort() * 0.039063

    private fun SkikoComposeUiTest.fieldShows(text: String) =
        onAllNodes(hasText(text) and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()

    private fun SkikoComposeUiTest.pickOption(picker: String, option: String) {
        click(picker)
        onNodeWithTag("$picker-option-$option", useUnmergedTree = true).performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.typeSize(tag: String, value: String) {
        waitForTag(tag)
        onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
        waitForIdle()
    }

    @Test
    fun `an ME7 car's injectors and MAP sensor said in Setup reach the pages, and only the band writes them`() {
        val store = tempDir("mxt-store")
        firstStart(store)
        val fixture = projectFixture!!
        val bin = File(tempDir(), "8D0907551M.bin").also { File("example/me7/bin/8D0907551M-0002.bin").copyTo(it) }
        val stock = bin.readBytes()
        val opened = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = bin,
            xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
            carName = "2000 S4",
            openDraft = true,
        )
        val draftBin = fixture.workspace.state.value.openDraft!!.binFile
        assertEquals(541.0, dslgrad(stock), 0.04)

        app(FakeFileChooser()) {
            openSection("Setup")
            typeSize("setup-injectors", "630")
            typeSize("setup-map-sensor", "3000")
            assertContentEquals(stock, draftBin.readBytes(), "Saying what is on the car writes nothing")

            openStep(CalibrationStepId.INJECTORS)
            waitUntil("Injectors starts from 630", timeoutMillis = WAIT_MS) { fieldShows("630.0") }

            openStep(CalibrationStepId.MAP_SENSOR)
            waitForTag("map-sensor-write-band")
            assertContentEquals(stock, draftBin.readBytes(), "Opening the pages writes nothing")
            clickFuelingBandWrite("map-sensor-write-band")
            onNodeWithTag("write-confirm-yes").performClick()
            waitUntil("the sensor is in the draft", timeoutMillis = WAIT_MS) { dslgrad(draftBin.readBytes()) > 600.0 }
        }

        // 0.40 V = 200 hPa and 4.65 V = 3000 hPa: 2800 / 4.25 hPa/V, through 200 hPa at 0.40 V.
        val written = draftBin.readBytes()
        assertEquals(2800.0 / 4.25, dslgrad(written), 0.016)
        assertEquals(200.0 - 0.40 * (2800.0 / 4.25), dslofs(written), 0.040)
        // Besides the two words only ME7's checksums, which every write corrects, may change.
        val checksums = listOf(0x1FC1A, 0x1FC1E, 0x1FDBA, 0x1FDBE, 0xFFFE0, 0xFFFE4).flatMap { listOf(it, it + 1) } +
            (0x7A866..0x7A869)
        assertEquals(stock.size, written.size)
        assertEquals(
            emptyList(),
            stock.indices.filter { stock[it] != written[it] && it !in 0x13DEC..0x13DEF && it !in checksums },
        )
        assertContentEquals(stock, opened.r0Bin!!.readBytes(), "R0 is never written")

        restart(store)
        app(FakeFileChooser()) {
            openSection("Setup")
            waitUntil("Setup still says 630", timeoutMillis = WAIT_MS) { fieldShows("630") }
            val hardware = projectFixture!!.settings.hardware.value
            assertEquals(630.0, hardware.injectorCcMin)
            assertEquals(3000.0, hardware.mapSensorRangeMbar)
            val sensor = assertNotNull(hardware.mapSensor)
            assertEquals(3000.0, sensor.p2Hpa)
        }
    }

    @Test
    fun `a flow typed on KRKTE is the car's injector size in Setup and Open Loop`() {
        val store = tempDir("mxt-store")
        firstStart(store)
        val fixture = projectFixture!!
        val bin = File(tempDir(), "8D0907551M.bin").also { File("example/me7/bin/8D0907551M-0002.bin").copyTo(it) }
        val stock = bin.readBytes()
        fixture.openCar(
            family = EcuPlatform.ME7,
            bin = bin,
            xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
            carName = "2000 S4",
        )

        app(FakeFileChooser()) {
            openSection("Setup")
            typeSize("setup-injectors", "630")

            openStep(CalibrationStepId.INJECTORS, "KRKTE")
            waitUntil("Injector size starts from 630", timeoutMillis = WAIT_MS) { fieldShows("630.0") }
            onNode(hasText("630.0") and hasSetTextAction()).performTextReplacement("720")
            waitForIdle()

            openSection("Setup")
            waitUntil("Setup shows 720", timeoutMillis = WAIT_MS) { fieldShows("720") }
            openStep(CalibrationStepId.INJECTORS, "KRKTE")
            waitUntil("KRKTE shows 720", timeoutMillis = WAIT_MS) { fieldShows("720.0") }
            openStep(CalibrationStepId.OPEN_LOOP)
            click("ol-configure-filter")
            waitUntil("the Open Loop filter holds 720", timeoutMillis = WAIT_MS) { fieldShows("720.0") }
        }

        restart(store)
        app(FakeFileChooser()) {
            openStep(CalibrationStepId.INJECTORS, "KRKTE")
            waitUntil("Injector size is still 720", timeoutMillis = WAIT_MS) { fieldShows("720.0") }
        }
        assertContentEquals(stock, bin.readBytes(), "Saying the size writes nothing")
    }

    @Test
    @RequiresPrivateTestData
    fun `a MED17 port injector rated at 12 bar is kept as its size at 3 bar, and the BIN is not touched`() {
        val store = tempDir("mxt-store")
        firstStart(store)
        val fixture = projectFixture!!
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            .copyTo(File(tempDir(), "MED17_1_62_STOCK.bin"))
        val stock = bin.readBytes()
        val opened = fixture.openCar(
            family = EcuPlatform.MED17,
            bin = bin,
            xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
            carName = "TT RS",
            setup = CarSetup(calibrationStrategy = CalibrationStrategy.DS1),
            openDraft = true,
        )
        val draftBin = fixture.workspace.state.value.openDraft!!.binFile

        app(FakeFileChooser()) {
            openStep(CalibrationStepId.INJECTORS)
            waitForTag("med17-injectors-page")
            showInjectorsView("port")
            typeInjector("600", "12")
            // 600 cc/min at 12 bar flows 600 x sqrt(3 / 12) = 300 cc/min at 3 bar.
            assertEquals(300.0, assertNotNull(projectFixture!!.settings.hardware.value.portCcMinAt3Bar), 1e-9)

            showInjectorsView("direct")
            typeInjector("1200", "100")
            assertEquals(1200.0, assertNotNull(projectFixture!!.settings.hardware.value.directCcMinAt100Bar), 1e-9)

            openSection("Setup")
            waitUntil("Setup shows the size at 3 bar", timeoutMillis = WAIT_MS) { fieldShows("300") }
            typeSize("setup-port-injectors", "450")

            openStep(CalibrationStepId.INJECTORS)
            showInjectorsView("port")
            waitUntil("the page shows Setup's size", timeoutMillis = WAIT_MS) { fieldShows("450.0") }
            assertEquals("3.0", text("med17-injector-rated-pressure"))
        }

        assertContentEquals(stock, draftBin.readBytes(), "No write was asked for")
        assertContentEquals(stock, opened.r0Bin!!.readBytes())
    }

    private fun SkikoComposeUiTest.pressurePage() {
        openStep(CalibrationStepId.PRESSURE_SENSORS)
        waitForTag("pressure-sensors-card-manifold")
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 pressure sensors are typed on their page, and the first write opens a draft`() {
        val store = tempDir("mxt-store")
        firstStart(store)
        val fixture = projectFixture!!
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            .copyTo(File(tempDir(), "MED17_1_62_STOCK.bin"))
        val stock = bin.readBytes()
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val opened = fixture.openCar(
            family = EcuPlatform.MED17,
            bin = bin,
            xdf = xdf,
            carName = "TT RS",
            setup = CarSetup(calibrationStrategy = CalibrationStrategy.DS1),
        )
        assertNull(fixture.workspace.state.value.openDraft)
        val edits = sensorEdits(RawXdf(xdf), stock, analog = false)

        app(FakeFileChooser()) {
            openSection("Setup")
            waitForTag("setup-on-the-car")
            assertFalse(exists("setup-pressure-sensors"))
            pressurePage()
            typeSensors(edits)
            assertNull(fixture.workspace.state.value.openDraft, "Typing opens no draft")
            clickFuelingBandWrite("pressure-sensors-write-band")
            waitForTag("write-confirm-yes")
            onNodeWithTag("write-confirm-yes").performClick()
            waitUntil("the draft is written and read", timeoutMillis = WAIT_MS) {
                val draft = fixture.workspace.state.value.openDraft
                val calibration = fixture.calibration.state.value
                draft != null && calibration.mapSource == draft.binFile && !calibration.isRereadPending
            }
            waitForIdle()
        }
        assertContentEquals(stock, opened.r0Bin!!.readBytes(), "R0 is never written")
        assertSensorWords(edits.flatMap { it.words }, stock, fixture.workspace.state.value.openDraft!!.binFile.readBytes())
    }
}
