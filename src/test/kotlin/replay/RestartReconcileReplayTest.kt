package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.project.CarDefinitions
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import support.TestCarFixture
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The app starts over a car record and legacy preferences that disagree (an older record, preferences another
 * build or a hard kill left behind): the car record wins, before any screen reads the state.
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

    private fun kfmiopTitle(): String? =
        projectFixture!!.openCar?.setup?.maps?.get(CalibrationMapSlot.KFMIOP.storageKey)?.title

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
        projectFixture!!.controller.openCustomer(customer.id)
        projectFixture!!.controller.openCar(car.id)
        // The profile resolves its maps against the parsed XDF, which the app reads when the car is opened
        projectFixture!!.awaitDefs(WAIT_MS) { defs -> defs.any { it.tableName == "KFMIOP" } }
        val profile = projectFixture!!.controller.defaultProfiles.value.first { it.name.startsWith("Audi B5 S4 2.7T") }
        assertNull(projectFixture!!.applyProfile(profile))
        assertEquals("KFMIOP", kfmiopTitle())

        // The app is gone; legacy preferences are left holding another car's state
        val dirtyPrefs = isolatedPrefsRoot("dirty_other_car").apply {
            node("data.preferences.bin.BinFilePreferences").put("file_path_key", File(folder, otherBin.name).absolutePath)
            node("data.preferences.xdf.XdfFilePreferences").put("file_path_key", File(folder, otherXdf.name).absolutePath)
            node("data/preferences/platform").put("ecu_platform", EcuPlatform.MED17.name)
            flush()
        }

        restart(root, legacyPrefsRoot = dirtyPrefs)

        val reopened = assertNotNull(projectFixture!!.openCar)
        assertEquals(bin.absolutePath, reopened.workingBin, "the BIN is the car's")
        assertEquals(xdf.absolutePath, reopened.definitions.xdf, "the XDF is the car's")
        assertEquals(EcuPlatform.ME7, reopened.family, "the family is the car's")
        assertEquals("KFMIOP", kfmiopTitle(), "the KFMIOP assignment is the car's")
        assertEquals(car.id, reopened.id)
        assertEquals(EcuPlatform.ME7, projectFixture!!.controller.openEcuFamily.value)
        projectFixture!!.awaitTables(WAIT_MS) { tables -> tables.any { it.first.tableName == "KFMIOP" } }
        assertEquals("KFMIOP", projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.first?.tableName, "the resolved KFMIOP is the car's")

        // and the screen the user sees agrees
        app(FakeFileChooser()) {
            assertText("revisions-title", "Test car 551M")
            openSection("Setup")
            assertEquals(xdf.name, text(setupFileNameTag("xdf")))
            assertEquals(bin.name, text(setupFileNameTag("bin")))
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
        projectFixture!!.controller.openCustomer(customer.id)
        projectFixture!!.controller.openCar(car.id)

        val switchedXdf = File(folder, otherXdf.name)
        projectFixture!!.controller.switchDefinitionFile(xdf = switchedXdf)   // what choosing another XDF on Setup does

        val recorded = store.cars.value.single().definitions.xdf
        assertEquals(switchedXdf.absolutePath, recorded, "no restart or close was needed")
        // (a hard kill right now) the next start finds it
        restart(root)
        assertEquals(switchedXdf.absolutePath, projectFixture!!.openCar?.definitions?.xdf)
        projectFixture!!.awaitCalibrationState(WAIT_MS) { TestCarFixture.sameFile(it.xdfSource, switchedXdf) }
    }

    @Test
    fun `a working BIN that is gone does not stop the app from opening the car`() {
        val folder = userFolder()
        val bin = File(folder, me7Bin.name)
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val customer = store.addCustomer("Customer B")
        val car = store.createCar(customer.id, "Test car 551M", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
        projectFixture!!.controller.openCustomer(customer.id)
        projectFixture!!.controller.openCar(car.id)
        assertTrue(bin.delete())

        restart(root)

        assertNotNull(projectFixture!!.openCar, "the car opens")
        assertEquals(bin.absolutePath, store.cars.value.single().workingBin, "the record keeps the path")
        assertTrue(store.revisionBin(car.id, 0).isFile, "R0 is still there")
        app(FakeFileChooser()) { assertText("revisions-title", "Test car 551M") }
    }
}
