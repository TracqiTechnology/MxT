package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The upgrade for a MED17 404E user. The old v1/v2 preference state is built at runtime from a
 * real 404E parse + bundled MED17 profile and stored in an isolated `java.util.prefs.Preferences`
 * subtree (never mutating host OS preferences). No private string is committed.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
@Tag("replay")
class MigrationMed17ReplayTest : ProjectReplayTest() {

    private fun writeLegacyMed17Prefs(tune: LoadedTune): Preferences {
        val root = isolatedPrefsRoot("med17_mig")
        root.node("data.preferences.bin.BinFilePreferences").put("file_path_key", tune.binFile.absolutePath)
        root.node("data.preferences.xdf.XdfFilePreferences").put("file_path_key", tune.xdfFile.absolutePath)
        val base = root.node("data/preferences")
        base.node("platform").put("ecu_platform", EcuPlatform.MED17.name)
        val openCar = requireNotNull(tune.fixture.openCar)
        for ((storageKey, assignment) in openCar.setup.maps) {
            val prefix = storageKey.removeSuffix("_title_preference")
            assignment.title?.let { base.put(storageKey, it) }
            assignment.description?.let { base.put("${prefix}_description_preference", it) }
            assignment.unit?.let { base.put("${prefix}_unit_preference", it) }
        }
        root.flush()
        return root
    }

    @Test
    fun `a MED17 404E user's files and assignments become customer You with one MED17 car and R0 equal to the BIN`() {
        val binSource = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdfSource = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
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
        assertEquals(
            "Opt eng tq",
            tune.fixture.findMap(CalibrationMapSlot.KFMIOP)?.first?.tableName,
            "the old state has the KFLMIOP assignment"
        )
        val legacyPrefs = writeLegacyMed17Prefs(tune)

        val store = restart(tempDir("mxt-store"), legacyPrefsRoot = legacyPrefs)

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
        assertEquals(tune.binFile.absolutePath, legacyPrefs.node("data.preferences.bin.BinFilePreferences").get("file_path_key", ""))
        assertEquals(tune.xdfFile.absolutePath, legacyPrefs.node("data.preferences.xdf.XdfFilePreferences").get("file_path_key", ""))
        assertEquals(EcuPlatform.MED17.name, legacyPrefs.node("data/preferences/platform").get("ecu_platform", ""))

        // the app opens on the MED17 car; a second start makes no second customer
        app(FakeFileChooser()) {
            assertEquals(car.id, projectFixture?.openCar?.id)
            assertText("rail-family-MED17", "MED17")
        }
        val again = restart(store.root, legacyPrefsRoot = legacyPrefs)
        assertEquals(1, again.customers.value.size)
        assertEquals(1, again.cars.value.size)
        assertTrue(again.migratedFromPreferences)
    }
}
