package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.preferences.kfmiop.KfmiopPreferences
import data.project.CurrentProject
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A numeric setting edited on a Calibration screen must reach the car's record when it is edited,
 * not when a map or file changes, the car is switched or the window closes: a crash, a force-quit
 * or Cmd+Q ends the app without the window's close handler, and the next start applies the record.
 *
 * Max boost pressure (KFMIOP screen, "Boost Pressure Max"): typed, then the app "dies" (a new store
 * on the same root, then what Main.main() does at start-up, with no window close in between).
 * The expected value is the one typed (2345 mbar); the default is 2100.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class SettingsCaptureReplayTest : ProjectReplayTest() {

    private val typed = "2345"

    // The test run turns the capture off (build.gradle.kts); this test is about it.
    @org.junit.jupiter.api.BeforeEach
    fun captureOn() { CurrentProject.settingsCaptureOnChange = true }

    @org.junit.jupiter.api.AfterEach
    fun captureOff() { CurrentProject.settingsCaptureOnChange = false }

    @Test
    fun `max boost typed on the KFMIOP screen survives an exit without the window's close handler`() {
        val folder = tempDir("mxt-user-folder")
        val bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin").copyTo(File(folder, "8D0907551M-0002.bin"))
        File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(folder, "8D0907551M-20190711.xdf"))
        val root = tempDir("mxt-store")
        firstStart(root)
        val chooser = FakeFileChooser()
        lateinit var carId: String

        app(chooser) {
            addCustomer("Customer B")
            carId = createCar(chooser, bin, "Settings car").id
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) { KfmiopPreferences.getSelectedMap() != null }
            openSection("Calibration")
            openTab("KFMIOP")
            waitForTag("kfmiop-target-boost-pressure")
            typeInto("kfmiop-target-boost-pressure", typed)
            assertEquals(2345.0, KfmiopPreferences.maxBoostPressure, "the screen applied what was typed")
        }

        // The app is gone without closing the window: the next start reads the car's record
        val restarted = restart(root)
        val settings = assertNotNull(restarted.cars.value.single { it.id == carId }.setup.settings, "the car recorded its settings")
        assertEquals(2345.0, settings.kfmiop.maxBoostPressure, "the car's record has the typed max boost")
        assertEquals(2345.0, KfmiopPreferences.maxBoostPressure, "start-up applies the record: the typed value is back")
        assertEquals(carId, assertNotNull(CurrentProject.car.value).id)
    }
}
