package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.repository.AppProjectController
import domain.port.CalibrationMapSlot
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UserProfilePersistenceAndCarRenameTest {

    private lateinit var root: File

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("mxt-user-profile-rename").toFile()
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `setCarName trims and persists across store reload while rejecting blank names`() {
        val store = ProjectStore(root)
        val customer = store.addCustomer("Marco Ruiz")
        val bin = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        val car = store.createCar(
            customerId = customer.id,
            name = "2001 Audi S4",
            family = EcuPlatform.ME7,
            stockBin = bin,
            definitions = CarDefinitions(),
            profileName = null,
            partNumber = null,
        )

        val renamed = store.setCarName(car.id, "  2001 Audi S4 Stage 3  ")
        assertEquals("2001 Audi S4 Stage 3", renamed.name)

        assertFailsWith<IllegalArgumentException> {
            store.setCarName(car.id, "   ")
        }

        val reloaded = ProjectStore(root)
        assertEquals("2001 Audi S4 Stage 3", reloaded.cars.value.single().name)
    }

    @Test
    fun `controller setCarName updates open car and ignores blank input`() {
        val fixture = TestCarFixture()
        try {
            val bin = File(fixture.root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, carName = "Initial Name", awaitParse = false)

            fixture.controller.setCarName("   ")
            assertEquals("Initial Name", fixture.controller.openCar.value?.name)

            fixture.controller.setCarName("Renamed Car")
            assertEquals("Renamed Car", fixture.controller.openCar.value?.name)
            assertEquals("Renamed Car", ProjectStore(fixture.root).cars.value.first { it.id == opened.car.id }.name)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `file-loaded user profile persists across restart and keeps unresolved slot refs`() {
        val customProfile = ConfigurationProfile(
            name = "Custom Track RS4",
            ecuPlatform = EcuPlatform.ME7.name,
            mapDefinitions = mapOf(
                "KRKTE" to MapDefinitionRef("KRKTE_CUSTOM_ONLY", "Custom KRKTE", "ms/%"),
                "MLHFM" to MapDefinitionRef("MLHFM_CUSTOM_ONLY", "Custom MLHFM", "kg/h"),
            ),
        )

        val store1 = ProjectStore(root)
        val controller1 = AppProjectController(store1)
        try {
            val customer = controller1.addCustomer("Marco Ruiz")
            val bin = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
            val car = controller1.createCar(
                customerId = customer.id,
                name = "Track S4",
                family = EcuPlatform.ME7,
                stockBin = bin,
                definitions = CarDefinitions(),
                profileName = customProfile.name,
                partNumber = null,
            )
            controller1.openCar(car.id)
            controller1.addUserProfile(customProfile)
            assertTrue(
                controller1.userProfiles.value.any { it.name == customProfile.name },
                "profile added to live controller"
            )
        } finally {
            controller1.close()
        }

        // Write a malformed JSON file next to it to prove startup skips bad files without failing.
        val profilesDir = File(root, "profiles")
        assertTrue(profilesDir.isDirectory, "profiles directory created on save")
        File(profilesDir, "corrupt.mxtprofile.json").writeText("{ not valid json")

        // Simulate process restart with a brand new ProjectStore + AppProjectController.
        val store2 = ProjectStore(root)
        val controller2 = AppProjectController(store2)
        try {
            controller2.startup()
            val reloadedProfile = controller2.userProfiles.value.firstOrNull { it.name == customProfile.name }
            assertNotNull(reloadedProfile, "persisted user profile must survive restart")
            assertEquals("KRKTE_CUSTOM_ONLY", reloadedProfile.mapDefinitions["KRKTE"]?.tableName)

            val openCar = assertNotNull(controller2.openCar.value, "last car reopened on startup")
            val (unresolvedMaps, _) = controller2.profileCatalog.profileRefsFor(openCar)
            assertEquals(
                "KRKTE_CUSTOM_ONLY",
                unresolvedMaps[CalibrationMapSlot.KRKTE.storageKey]?.tableName,
                "profile refs remain resolvable after restart for Setup unresolved reasons (#331)"
            )
        } finally {
            controller2.close()
        }
    }

    @Test
    fun `importing first BIN into a BIN-less car opens Rev 0 even when onTheCar is false`() {
        val fixture = TestCarFixture()
        try {
            val customer = fixture.controller.addCustomer("Marco Ruiz")
            val car = fixture.controller.createCarWithoutBin(
                customerId = customer.id,
                name = "Log-only S4",
                family = EcuPlatform.ME7,
                workingBin = null,
                definitions = CarDefinitions(),
                profileName = Car.NO_PROFILE,
                partNumber = null,
            )
            fixture.controller.openCar(car.id)
            assertEquals(null, fixture.controller.openCar.value?.workingBin)

            val stock = File(fixture.root, "first-import.bin").apply { writeBytes(ByteArray(128) { it.toByte() }) }
            val created = fixture.controller.importRevision(
                carId = car.id,
                bin = stock,
                name = "Stock",
                flashedOn = null,
                onTheCar = false,
            )
            assertEquals(0, created.number)

            val open = assertNotNull(fixture.controller.openCar.value)
            assertEquals(0, open.activeRevision)
            assertEquals(fixture.store.revisionBin(car.id, 0).absolutePath, open.workingBin)
            assertEquals(fixture.store.revisionBin(car.id, 0).absolutePath, fixture.controller.openBinFlow.value.absolutePath)
        } finally {
            fixture.close()
        }
    }
}
