package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.ProfileCatalog
import data.repository.AppProjectController
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** #331: a car keeps which of two profiles of one name was applied to it, the bundled one or the tuner's own. */
class ProfileNameClashSourceTest {

    private lateinit var root: File
    private val controllers = mutableListOf<AppProjectController>()

    private val bundled = ConfigurationProfile(name = "MBox", description = "bundled", ecuPlatform = "ME7")
    private val mine = ConfigurationProfile(name = "MBox", description = "loaded from my file", ecuPlatform = "ME7")

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("mxt-profile-source").toFile()
    }

    @AfterTest
    fun tearDown() {
        controllers.forEach { it.close() }
        root.deleteRecursively()
    }

    /** The app over the same folder: started again, it has only what was written to disk. */
    private fun start(): AppProjectController =
        AppProjectController(ProjectStore(root), ProfileCatalog(initialDefaults = listOf(bundled))).also { controllers += it }

    private fun AppProjectController.newCar(profileName: String?): Car {
        val customer = addCustomer("Marco Ruiz")
        val bin = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        val car = createCar(
            customerId = customer.id, name = "2001 Audi S4", family = EcuPlatform.ME7, stockBin = bin,
            definitions = CarDefinitions(), profileName = profileName, partNumber = null,
        )
        openCar(car.id)
        return car
    }

    private fun AppProjectController.profileOfOnlyCar(): String? =
        profileCatalog.profileFor(cars.value.single())?.description

    @Test
    fun `the user's profile stays the car's after a restart when a bundled profile has its name`() {
        val app = start()
        app.newCar(profileName = null)
        app.addUserProfile(mine)
        app.applyProfile(mine, emptyList())

        assertEquals("loaded from my file", app.profileOfOnlyCar())
        assertEquals("loaded from my file", start().profileOfOnlyCar())
    }

    @Test
    fun `the bundled profile stays the car's after a restart when a user profile has its name`() {
        val app = start()
        app.newCar(profileName = null)
        app.addUserProfile(mine)
        app.applyProfile(bundled, emptyList())

        assertEquals("bundled", app.profileOfOnlyCar())
        assertEquals("bundled", start().profileOfOnlyCar())
    }

    @Test
    fun `a car saved with only a profile name resolves to the bundled profile as before`() {
        val app = start()
        app.addUserProfile(mine)
        app.newCar(profileName = "MBox")

        assertEquals("bundled", app.profileOfOnlyCar())
        assertEquals("bundled", start().profileOfOnlyCar())
    }

    @Test
    fun `a car created with the user's profile keeps it, and choosing no profile forgets which it was`() {
        val app = start()
        app.addUserProfile(mine)
        val customer = app.addCustomer("Marco Ruiz")
        val bin = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        val car = app.createCar(
            customerId = customer.id, name = "2001 Audi S4", family = EcuPlatform.ME7, stockBin = bin,
            definitions = CarDefinitions(), profileName = mine.name, partNumber = null,
            profileSource = Car.sourceOf(mine, listOf(bundled)),
        )
        assertEquals("loaded from my file", start().profileOfOnlyCar())

        app.openCar(car.id)
        app.setProfileName(Car.NO_PROFILE)
        assertEquals(null, start().cars.value.single().profileSource)
    }
}
