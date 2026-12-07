package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ProfileManager
import data.project.CarDefinitions
import data.project.CurrentProject
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The app starts over a car record and preferences that disagree (an older record, preferences another
 * build or a hard kill left behind): the car record wins, before any screen reads the preferences.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class RestartReconcileReplayTest : ProjectReplayTest() {

    private val me7Bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    private val otherBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val me7Xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
    private val otherXdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")

    private fun userFolder(): File = tempDir("mxt-user-folder").also {
        for (f in listOf(me7Bin, otherBin, me7Xdf, otherXdf)) f.copyTo(File(it, f.name))
    }

    private fun title() = KfmiopPreferences.snapshotState().title

    @Test
    fun `the car record wins over preferences that say something else`() {
        val folder = userFolder()
        val bin = File(folder, me7Bin.name)
        val xdf = File(folder, me7Xdf.name)
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val customer = store.addCustomer("Customer B")
        val car = store.createCar(
            customer.id, "Test car 551M", EcuPlatform.ME7, bin,
            CarDefinitions(xdf = xdf.absolutePath), profileName = null, partNumber = "8D0907551M",
        )
        CurrentProject.openCustomer(customer.id)
        CurrentProject.openCar(car.id)
        // The profile resolves its maps against the parsed XDF, which the app reads when the car is opened
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (XdfParser.tableDefinitions.value.none { it.tableName == "KFMIOP" }) {
            assertTrue(System.currentTimeMillis() < deadline, "the app never parsed ${xdf.name}")
            Thread.sleep(50)
        }
        val profile = ProfileManager.defaultProfiles.value.first { it.name.startsWith("Audi B5 S4 2.7T") }
        assertNull(CurrentProject.applyProfile(profile))
        assertEquals("KFMIOP", title())

        // The app is gone; the preferences are left holding another car's state
        CurrentProject.resetForTesting()
        BinFilePreferences.setFile(File(folder, otherBin.name))
        XdfFilePreferences.setFile(File(folder, otherXdf.name))
        EcuPlatformPreference.platform = EcuPlatform.MED17
        KfmiopPreferences.clear()
        assertEquals("", title() ?: "")

        restart(root)

        assertEquals(bin.absolutePath, BinFilePreferences.getStoredFile().absolutePath, "the BIN is the car's")
        assertEquals(xdf.absolutePath, XdfFilePreferences.getStoredFile().absolutePath, "the XDF is the car's")
        assertEquals(EcuPlatform.ME7, EcuPlatformPreference.platform, "the family is the car's")
        assertEquals("KFMIOP", title(), "the KFMIOP assignment is the car's")
        assertEquals(car.id, CurrentProject.car.value?.id)
        assertEquals(EcuPlatform.ME7, CurrentProject.ecuFamily.value)

        // and the screen the user sees agrees
        app(FakeFileChooser()) {
            assertText("revisions-title", "Test car 551M")
            openSection("Setup")
            assertEquals(xdf.name, text("config-file-name-xdf"))
            assertEquals(bin.name, text("config-file-name-bin"))
        }
    }

    @Test
    fun `a change made on Setup is in the car record at once, before any restart`() {
        val folder = userFolder()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val customer = store.addCustomer("Customer B")
        val car = store.createCar(
            customer.id, "Test car 551M", EcuPlatform.ME7, File(folder, me7Bin.name),
            CarDefinitions(xdf = File(folder, me7Xdf.name).absolutePath), null, null,
        )
        CurrentProject.openCustomer(customer.id)
        CurrentProject.openCar(car.id)

        XdfFilePreferences.setFile(File(folder, otherXdf.name))   // what choosing another XDF on Setup does

        val recorded = store.cars.value.single().definitions.xdf
        assertEquals(File(folder, otherXdf.name).absolutePath, recorded, "no restart or close was needed")
        // (a hard kill right now) the next start finds it
        CurrentProject.resetForTesting()
        XdfFilePreferences.clear()
        restart(root)
        assertEquals(File(folder, otherXdf.name).absolutePath, XdfFilePreferences.getStoredFile().absolutePath)
    }

    @Test
    fun `a working BIN that is gone does not stop the app from opening the car`() {
        val folder = userFolder()
        val bin = File(folder, me7Bin.name)
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val customer = store.addCustomer("Customer B")
        val car = store.createCar(customer.id, "Test car 551M", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
        CurrentProject.openCustomer(customer.id)
        CurrentProject.openCar(car.id)
        CurrentProject.resetForTesting()
        assertTrue(bin.delete())

        restart(root)

        assertNotNull(CurrentProject.car.value, "the car opens")
        assertEquals(bin.absolutePath, store.cars.value.single().workingBin, "the record keeps the path")
        assertTrue(store.revisionBin(car.id, 0).isFile, "R0 is still there")
        app(FakeFileChooser()) { assertText("revisions-title", "Test car 551M") }
    }
}
