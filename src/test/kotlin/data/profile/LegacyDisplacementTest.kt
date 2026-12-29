package data.profile

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.ProjectStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runComposeUiTest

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
    private var activeFixture: TestCarFixture? = null

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("legacy_displacement_").toFile()
    }

    @AfterEach
    fun tearDown() {
        activeFixture?.close()
        activeFixture = null
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    private fun settings(displacement: Double, cylinders: Int) = ConfigurationProfile(
        name = "recorded",
        primaryFueling = PrimaryFuelingConfig(displacement = displacement, numCylinders = cylinders),
        plsol = PlsolConfig(displacement = 2.5),
        wdkugdn = WdkugdnConfig(displacement = 2.5),
    )

    /** A car whose record holds [settings], then a restart of the app over the same store folder. */
    private fun restartOverCarWith(family: EcuPlatform, settings: ConfigurationProfile): TestCarFixture {
        activeFixture?.close()
        activeFixture = null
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
        return TestCarFixture.unconfined(root = root, deleteRootOnClose = false).also { fixture ->
            activeFixture = fixture
            fixture.controller.startup()
        }
    }

    private fun recordedDisplacementOnDisk() =
        ProjectStore(root).cars.value.single().setup.settings!!.primaryFueling.displacement

    private fun freshRoot() {
        activeFixture?.close()
        activeFixture = null
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        root.mkdirs()
    }

    @Test
    fun `a car recorded before 152 opens with the total displacement and records it`() {
        val failures = mutableListOf<String>()
        for (c in cases) {
            freshRoot()
            val fixture = restartOverCarWith(c.family, settings(c.perCylinder, c.cylinders))
            val label = "${c.family} ${c.perCylinder} x ${c.cylinders}"
            val pf = fixture.settings.loadPrimaryFuelingSettings()
            if (kotlin.math.abs(pf.displacement - c.total) > 1e-9) failures += "$label: setting reads ${pf.displacement}, expected ${c.total}"
            if (pf.numCylinders != c.cylinders) {
                failures += "$label: cylinders ${pf.numCylinders}"
            }
            val onDisk = recordedDisplacementOnDisk()
            if (kotlin.math.abs(onDisk - c.total) > 1e-9) failures += "$label: car.json holds $onDisk, expected ${c.total}"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `the KRKATE screen after a restart shows the cylinder displacement of the total`() {
        // RS3: 2.48 dm3 over 5 cylinders = 0.496 dm3 per cylinder (Funktionsrahmen Vhzyl).
        val fixture = restartOverCarWith(EcuPlatform.MED17, settings(0.496, 5))
        runComposeUiTest {
            setContent { fixture.ProvideKoin { ui.screens.dualinjection.Med17InjectorsScreen() } }
            onNodeWithTag("med17-cylinder-displacement").assertTextEquals("0.496")
        }
        assertEquals("2.48", fixture.settings.loadPrimaryFuelingSettings().displacement.toString())
    }

    @Test
    fun `a profile saved before 152 and loaded from disk applies the total`() {
        // The car is open (ME7), the way Profiles > Load Profile needs it.
        val fixture = restartOverCarWith(EcuPlatform.ME7, settings(2.0, 4))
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
        val profile = ProfileCatalog.loadFromFile(file)
        fixture.applyProfile(profile)
        assertEquals(2.6976, fixture.settings.loadPrimaryFuelingSettings().displacement, 1e-9)
        assertEquals(2.6976, recordedDisplacementOnDisk(), 1e-9)
    }

    @Test
    fun `totals the user entered survive a restart unchanged (Verify-Guard control)`() {
        val failures = mutableListOf<String>()
        for ((disp, cyl) in listOf(2.0 to 4, 1.984 to 4, 2.7 to 6)) {
            freshRoot()
            val fixture = restartOverCarWith(EcuPlatform.ME7, settings(disp, cyl))
            val pf = fixture.settings.loadPrimaryFuelingSettings()
            val plsol = fixture.settings.loadPlsolSettings()
            val wdkDisp = fixture.openCar!!.setup.settings!!.wdkugdn.displacement
            if (pf.displacement != disp) failures += "$disp x $cyl became ${pf.displacement}"
            val storedPlsol = ProjectStore(root).cars.value.single().setup.settings!!.plsol.displacement
            if (plsol.displacement != disp || storedPlsol != disp) {
                failures += "Expected shared PLSOL displacement $disp, read ${plsol.displacement}, stored $storedPlsol"
            }
            if (wdkDisp != 2.5) failures += "WDKUGDN displacement became $wdkDisp"
        }
        // Already migrated: a second start must not multiply again.
        freshRoot()
        val firstFixture = restartOverCarWith(EcuPlatform.MED17, settings(2.48, 5))
        firstFixture.controller.startup()
        val secondDisp = firstFixture.settings.loadPrimaryFuelingSettings().displacement
        if (secondDisp != 2.48) failures += "2.48 became $secondDisp"
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `a small total that is not a pre-152 figure survives a restart unchanged`() {
        // #183 names four figures (0.4496, 0.45, 0.496, 0.4453). Any other value is the user's own, also below 1 dm3:
        // 0.999 dm3 over 3 cylinders (a 1.0 l three-cylinder) and 0.5 dm3 over 4 are not per-cylinder leftovers.
        val failures = mutableListOf<String>()
        for ((disp, cyl) in listOf(0.999 to 3, 0.5 to 4, 0.449 to 6)) {
            freshRoot()
            val fixture = restartOverCarWith(EcuPlatform.ME7, settings(disp, cyl))
            val actual = fixture.settings.loadPrimaryFuelingSettings().displacement
            if (actual != disp) failures += "$disp x $cyl became $actual"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }
}
