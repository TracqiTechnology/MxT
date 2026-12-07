package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.preferences.bin.BinFilePreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import support.RequiresPrivateTestData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The upgrade for a MED17 404E user. The old state is built at runtime the way the old build built it:
 * the platform preference set as the old switcher did, the XDF and the BIN loaded through the real
 * parsers, the bundled MED17 profile applied (the steps of [Med17KfmiopReplayTest]). No private
 * string is committed.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
@Tag("replay")
class MigrationMed17ReplayTest : ProjectReplayTest() {

    @Test
    fun `a MED17 404E user's files and assignments become customer You with one MED17 car and R0 equal to the BIN`() {
        val binSource = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdfSource = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        clearAllPreferences()
        val tune = loadTune(
            platform = EcuPlatform.MED17,
            xdfSource = xdfSource,
            binSource = binSource,
            profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { defs -> defs.any { it.tableName == "Opt eng tq" } },
            mapsReady = { maps -> maps.any { it.first.tableName == "Opt eng tq" } },
        )
        val binBytesBefore = tune.binFile.readBytes()
        val mtimeBefore = tune.binFile.lastModified()
        assertEquals("Opt eng tq", KfmiopPreferences.snapshotState().title, "the old state has the KFLMIOP assignment")

        val store = restart(tempDir("mxt-store"))

        val customer = store.customers.value.single()
        assertEquals("You", customer.name)
        val car = store.cars.value.single()
        assertEquals(customer.id, car.customerId)
        assertEquals(EcuPlatform.MED17, car.family)
        assertEquals(tune.binFile.absolutePath, car.workingBin)
        assertEquals(tune.xdfFile.absolutePath, car.definitions.xdf)
        assertNull(car.profileName, "no profile is claimed for a migrated car")
        assertEquals("Opt eng tq", car.setup.maps.values.firstOrNull { it.title == "Opt eng tq" }?.title)

        val r0 = car.revisions.single()
        assertEquals(tune.binFile.name, r0.name)
        assertFalse(r0.onTheCar)
        assertContentEquals(binSource.readBytes(), store.revisionBin(car.id, 0).readBytes(), "R0 equals the BIN")
        assertNotWritable(store.revisionBin(car.id, 0))

        // nothing of the user's changed
        assertContentEquals(binBytesBefore, tune.binFile.readBytes())
        assertEquals(mtimeBefore, tune.binFile.lastModified())
        assertEquals(tune.binFile.absolutePath, BinFilePreferences.getStoredFile().absolutePath)
        assertEquals(tune.xdfFile.absolutePath, XdfFilePreferences.getStoredFile().absolutePath)
        assertEquals(EcuPlatform.MED17, EcuPlatformPreference.platform)

        // the app opens on the MED17 car; a second start makes no second customer
        app(FakeFileChooser()) {
            assertEquals(car.id, data.project.CurrentProject.car.value?.id)
            assertText("rail-family-MED17", "MED17 BETA")   // the family kicker with its tier tag
        }
        val again = restart(store.root)
        assertEquals(1, again.customers.value.size)
        assertEquals(1, again.cars.value.size)
        assertTrue(again.migratedFromPreferences)
    }
}
