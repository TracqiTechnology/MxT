package data.profile

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.assertTextEquals
import data.model.EcuPlatform
import data.preferences.MapPreferenceManager
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.plsol.PlsolPreferences
import data.preferences.primaryfueling.PrimaryFuelingPreferences
import data.preferences.wdkugdn.WdkugdnPreferences
import data.preferences.xdf.XdfFilePreferences
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.CaptureTestSupport
import data.project.CurrentProject
import data.project.ProjectStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #183: #152 changed the bundled profiles to store the TOTAL displacement, but a car, a saved profile or the
 * stored preferences recorded before it still hold the per-cylinder figure. Opening them must give the total
 * (what the KRKATE screen divides by the cylinder count).
 *
 * The expected totals are hand-derived: per-cylinder figure x cylinders (e.g. 0.496 dm3 x 5 = 2.48 dm3, the RS3's
 * 2.480 l engine).
 */
@OptIn(ExperimentalTestApi::class)
class LegacyDisplacementTest {

    private data class Legacy(val perCylinder: Double, val cylinders: Int, val family: EcuPlatform, val total: Double)

    private val cases = listOf(
        Legacy(0.4496, 6, EcuPlatform.ME7, 2.6976),     // ABox, MBox, 2.7T
        Legacy(0.45, 4, EcuPlatform.ME7, 1.8),          // 1.8T
        Legacy(0.496, 5, EcuPlatform.MED17, 2.48),      // RS3
        Legacy(0.496, 4, EcuPlatform.MED9, 1.984),      // 2.0 TFSI
        Legacy(0.4453, 4, EcuPlatform.MOTRONIC, 1.7812) // 1.8T AGU
    )

    private lateinit var root: File
    private lateinit var settingsBefore: ConfigurationProfile
    private lateinit var mapsBefore: MapPreferenceManager.Snapshot
    private lateinit var platformBefore: EcuPlatform
    private lateinit var xdfBefore: File
    private lateinit var binBefore: File

    @BeforeEach
    fun setUp() {
        settingsBefore = ProfileManager.exportSettings("before")
        mapsBefore = MapPreferenceManager.snapshot()
        platformBefore = EcuPlatformPreference.platform
        xdfBefore = XdfFilePreferences.getStoredFile()
        binBefore = BinFilePreferences.getStoredFile()
        root = Files.createTempDirectory("legacy_displacement_").toFile()
    }

    @AfterEach
    fun tearDown() {
        CurrentProject.resetForTesting()
        MapPreferenceManager.restore(mapsBefore)
        EcuPlatformPreference.platform = platformBefore
        if (xdfBefore.path.isEmpty()) XdfFilePreferences.clear() else XdfFilePreferences.setFile(xdfBefore)
        if (binBefore.path.isEmpty()) BinFilePreferences.clear() else BinFilePreferences.setFile(binBefore)
        ProfileManager.applySettings(settingsBefore)
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    private fun settings(displacement: Double, cylinders: Int) = ConfigurationProfile(
        name = "recorded",
        primaryFueling = PrimaryFuelingConfig(displacement = displacement, numCylinders = cylinders),
        plsol = PlsolConfig(displacement = 2.5),
        wdkugdn = WdkugdnConfig(displacement = 2.5),
    )

    /** A car whose record holds [settings], then a restart of the app over the same store folder. */
    private fun restartOverCarWith(family: EcuPlatform, settings: ConfigurationProfile) {
        val store = ProjectStore(root)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        store.createCar(
            customer.id, "Car", family, stock, CarDefinitions(), profileName = null, partNumber = null,
            setup = CarSetup(settings = settings),
        )
        store.lastCarId = store.cars.value.single().id
        // The user is past the first-start migration: the preferences of this machine are not adopted as a car.
        store.markMigratedFromPreferences()
        CurrentProject.startup(ProjectStore(root))
        CaptureTestSupport.awaitCapturesSettled()
    }

    private fun recordedDisplacementOnDisk() =
        ProjectStore(root).cars.value.single().setup.settings!!.primaryFueling.displacement

    private fun freshRoot() {
        CurrentProject.resetForTesting()
        root.deleteRecursively()
        root.mkdirs()
    }

    @Test
    fun `a car recorded before 152 opens with the total displacement and records it`() {
        val failures = mutableListOf<String>()
        for (c in cases) {
            freshRoot()
            restartOverCarWith(c.family, settings(c.perCylinder, c.cylinders))
            val label = "${c.family} ${c.perCylinder} x ${c.cylinders}"
            val shown = PrimaryFuelingPreferences.displacement
            if (kotlin.math.abs(shown - c.total) > 1e-9) failures += "$label: preference reads $shown, expected ${c.total}"
            if (PrimaryFuelingPreferences.numCylinders != c.cylinders) {
                failures += "$label: cylinders ${PrimaryFuelingPreferences.numCylinders}"
            }
            CurrentProject.captureNow()
            val onDisk = recordedDisplacementOnDisk()
            if (kotlin.math.abs(onDisk - c.total) > 1e-9) failures += "$label: car.json holds $onDisk, expected ${c.total}"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `the KRKATE screen after a restart shows the cylinder displacement of the total`() {
        // RS3: 2.48 dm3 over 5 cylinders = 0.496 dm3 per cylinder (Funktionsrahmen Vhzyl).
        restartOverCarWith(EcuPlatform.MED17, settings(0.496, 5))
        runComposeUiTest {
            setContent { ui.screens.krkte.KrkteScreen() }
            onNodeWithTag("krkte-cylinder-displacement").assertTextEquals("0.496")
        }
        assertEquals("2.48", PrimaryFuelingPreferences.displacement.toString())
    }

    @Test
    fun `a profile saved before 152 and loaded from disk applies the total`() {
        // The car is open (ME7), the way Profiles > Load Profile needs it.
        restartOverCarWith(EcuPlatform.ME7, settings(2.0, 4))
        val file = File(root, "old.mxtprofile.json")
        file.writeText(
            """
            {
              "name": "Old 2.7T",
              "ecuPlatform": "ME7",
              "primaryFueling": {
                "airDensity": 1.2929,
                "displacement": 0.4496,
                "numCylinders": 6,
                "stoichiometricAfr": 14.7,
                "gasolineGramsPerCcm": 0.7,
                "fuelInjectorSize": 349.0
              }
            }
            """.trimIndent()
        )
        val profile = ProfileManager.loadFromFile(file)
        CurrentProject.applyProfile(profile)
        assertEquals(2.6976, PrimaryFuelingPreferences.displacement, 1e-9)
        CurrentProject.captureNow()
        assertEquals(2.6976, recordedDisplacementOnDisk(), 1e-9)
    }

    @Test
    fun `totals the user entered survive a restart unchanged (Verify-Guard control)`() {
        val failures = mutableListOf<String>()
        for ((disp, cyl) in listOf(2.0 to 4, 1.984 to 4, 2.7 to 6)) {
            freshRoot()
            restartOverCarWith(EcuPlatform.ME7, settings(disp, cyl))
            if (PrimaryFuelingPreferences.displacement != disp) failures += "$disp x $cyl became ${PrimaryFuelingPreferences.displacement}"
            if (PlsolPreferences.displacement != 2.5) failures += "PLSOL displacement became ${PlsolPreferences.displacement}"
            if (WdkugdnPreferences.displacement != 2.5) failures += "WDKUGDN displacement became ${WdkugdnPreferences.displacement}"
        }
        // Already migrated: a second start must not multiply again.
        freshRoot()
        restartOverCarWith(EcuPlatform.MED17, settings(2.48, 5))
        CurrentProject.startup(ProjectStore(root))
        if (PrimaryFuelingPreferences.displacement != 2.48) failures += "2.48 became ${PrimaryFuelingPreferences.displacement}"
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `a small total that is not a pre-152 figure survives a restart unchanged`() {
        // #183 names four figures (0.4496, 0.45, 0.496, 0.4453). Any other value is the user's own, also below 1 dm3:
        // 0.999 dm3 over 3 cylinders (a 1.0 l three-cylinder) and 0.5 dm3 over 4 are not per-cylinder leftovers.
        val failures = mutableListOf<String>()
        for ((disp, cyl) in listOf(0.999 to 3, 0.5 to 4, 0.449 to 6)) {
            freshRoot()
            restartOverCarWith(EcuPlatform.ME7, settings(disp, cyl))
            if (PrimaryFuelingPreferences.displacement != disp) failures += "$disp x $cyl became ${PrimaryFuelingPreferences.displacement}"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }
}
