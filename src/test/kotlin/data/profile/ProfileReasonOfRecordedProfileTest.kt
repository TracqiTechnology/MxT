package data.profile

import data.model.EcuPlatform
import data.preferences.MapPreferenceManager
import data.preferences.bin.BinFilePreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.project.Car
import data.project.CarDefinitions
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
 * #206: after a restart the map references the Configuration screen explains come from the profile the car
 * RECORDED, not from the first bundled profile of its family. The two bundled 2.7T profiles name KFZW differently
 * (profiles/MBox.mxtprofile.json: "KFZW"; profiles/ABox.mxtprofile.json: "KFZW (16-bit load)"); MBox is the first
 * ME7 profile of profiles/index.txt.
 */
class ProfileReasonOfRecordedProfileTest {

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
        root = Files.createTempDirectory("profile_reason_recorded_").toFile()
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

    /** An ME7 car whose record names [profileName], then a start of the app over that store. */
    private fun startOverCar(profileName: String?) {
        val store = ProjectStore(root)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(), profileName = profileName, partNumber = null,
        )
        store.lastCarId = store.cars.value.single().id
        store.markMigratedFromPreferences()
        CurrentProject.startup(ProjectStore(root))
        CaptureTestSupport.awaitCapturesSettled()
    }

    private fun kfzwNamed(): String? = ProfileManager.unresolvedRefs.value.maps[KfzwPreferences]?.tableName

    @Test
    fun `a car that recorded the ABox profile is explained by the ABox profile after a start`() {
        startOverCar("Audi B5 RS4 2.7T — ABox")
        assertEquals("KFZW (16-bit load)", kfzwNamed())
    }

    @Test
    fun `a car with no profile recorded is explained by the first bundled profile of its family`() {
        startOverCar(null)
        assertEquals("KFZW", kfzwNamed())
    }

    @Test
    fun `a car with No profile, or a recorded profile that no longer exists, names no table`() {
        startOverCar(Car.NO_PROFILE)
        assertTrue(ProfileManager.unresolvedRefs.value.maps.isEmpty(), "No profile: ${ProfileManager.unresolvedRefs.value.maps}")
        CurrentProject.resetForTesting()
        root.deleteRecursively(); root.mkdirs()
        startOverCar("A profile loaded from a file in an earlier run")
        assertTrue(ProfileManager.unresolvedRefs.value.maps.isEmpty(), "unknown name: ${ProfileManager.unresolvedRefs.value.maps}")
    }
}
