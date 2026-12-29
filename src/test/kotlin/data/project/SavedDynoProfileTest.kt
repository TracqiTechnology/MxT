package data.project

import data.model.EcuPlatform
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import domain.model.logplotter.DynoCorrectionStandard
import domain.model.logplotter.VehicleDynoProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What car.json may hold as a car's dyno profile, and what of it is used. */
class SavedDynoProfileTest {
    @TempDir
    lateinit var dir: File

    private val changed = VehicleDynoProfile.RS3_8V.copy(curbWeightKg = 1700.0)

    private fun savedCar(): File {
        val store = ProjectStore(dir)
        val car = store.createCarWithoutBin(
            customerId = store.addCustomer("Shop").id,
            name = "Test car",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = null,
            partNumber = null,
        )
        store.updateCar(car.id) { it.copy(setup = it.setup.copy(dynoProfile = changed)) }
        return File(store.carDir(car.id), "car.json")
    }

    private fun File.editProfile(edit: (JsonObject) -> JsonElement) {
        val car = Json.parseToJsonElement(readText()).jsonObject
        val setup = car.getValue("setup").jsonObject
        val profile = edit(setup.getValue("dynoProfile").jsonObject)
        writeText(JsonObject(car + ("setup" to JsonObject(setup + ("dynoProfile" to profile)))).toString())
    }

    private fun used(): VehicleDynoProfile? {
        val store = ProjectStore(dir)
        assertEquals(emptyList(), store.unreadableCars.value)
        return store.cars.value.single().setup.usableDynoProfile
    }

    @Test
    fun `every preset is usable and a saved profile comes back whole`() {
        VehicleDynoProfile.ALL_PRESETS.forEach { assertNull(it.unusableReason(), it.name) }
        savedCar()
        assertEquals(changed, used())
    }

    @Test
    fun `an older car_json without a profile loads`() {
        val file = savedCar()
        val car = Json.parseToJsonElement(file.readText()).jsonObject
        file.writeText(JsonObject(car + ("setup" to JsonObject(car.getValue("setup").jsonObject - "dynoProfile"))).toString())
        assertNull(used())
    }

    @Test
    fun `an unknown enum name takes the default and keeps the rest`() {
        savedCar().editProfile { JsonObject(it + ("correctionStandard" to JsonPrimitive("DIN_70020"))) }
        val profile = assertNotNull(used())
        assertEquals(DynoCorrectionStandard.UNCORRECTED, profile.correctionStandard)
        assertEquals(1700.0, profile.curbWeightKg)
    }

    @Test
    fun `a profile that cannot be read or used counts as none and the file stays`() {
        val broken: List<(JsonObject) -> JsonElement> = listOf(
            { JsonObject(it - "curbWeightKg") },
            { JsonObject(it + ("curbWeightKg" to JsonPrimitive(-1.0))) },
            { JsonObject(it + ("finalDriveRatio" to JsonPrimitive(0.0))) },
            { JsonObject(it + ("tireSizeSpec" to JsonPrimitive("wide"))) },
            { JsonObject(it + ("gearRatios" to JsonObject(emptyMap()))) },
            { JsonObject(it + ("defaultGear" to JsonPrimitive(9))) },
            { JsonPrimitive("none") },
        )
        for (edit in broken) {
            dir.listFiles()?.forEach { it.deleteRecursively() }
            val file = savedCar()
            file.editProfile(edit)
            val before = file.readText()
            assertNull(used(), before)
            assertEquals(before, file.readText())
        }
    }

    @Test
    fun `the repository refuses unusable settings and saves nothing`() {
        val file = savedCar()
        val controller = AppProjectController(ProjectStore(dir))
        try {
            controller.openCar(controller.cars.value.single().id)
            val settings = StoreCarSettingsRepository(controller)
            val opened = file.readText()
            assertFailsWith<IllegalArgumentException> { settings.saveDynoProfile(changed.copy(dragCoefficientCd = Double.NaN)) }
            assertEquals(opened, file.readText())
            assertEquals(changed, settings.dynoProfile.value)
            settings.close()
        } finally {
            controller.close()
        }
    }
}
