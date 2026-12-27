package di

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #439: the tuner's choice of boost control is saved with the car, and starts on Bosch PID. */
class BoostStrategyChoiceTest {

    private fun ProjectStore.newCar(customerId: String, name: String, family: EcuPlatform) =
        createCarWithoutBin(customerId, name, family, null, CarDefinitions(), null, null)

    private fun ProjectStore.car(id: String) = cars.value.single { it.id == id }

    @Test
    fun `the choice is Bosch PID until the tuner picks Feed-forward, and is kept for that car alone`(@TempDir root: File) {
        val store = ProjectStore(root)
        val customer = store.addCustomer("Workshop")
        val s4 = store.newCar(customer.id, "S4", EcuPlatform.ME7)
        val rs3 = store.newCar(customer.id, "RS3", EcuPlatform.MED17)
        val controller = AppProjectController(store)
        val settings = StoreCarSettingsRepository(controller, s4.id)
        val other = StoreCarSettingsRepository(controller, rs3.id)
        assertFalse(settings.feedForward.value)

        settings.setFeedForward(true)

        assertTrue(settings.feedForward.value)
        assertFalse(other.feedForward.value)
        val reopened = ProjectStore(root)
        assertEquals(true, reopened.car(s4.id).setup.feedForward)
        assertNull(reopened.car(rs3.id).setup.feedForward, "a car nobody chose for has no saved choice")
        settings.close()
        other.close()
    }

    @Test
    fun `a car saved before the choice existed opens on Bosch PID and is not rewritten`(@TempDir root: File) {
        val store = ProjectStore(root)
        val car = store.newCar(store.addCustomer("Workshop").id, "S4", EcuPlatform.ME7)
        val file = root.walkTopDown().single { it.name == "car.json" }
        val before = file.readText().replace(Regex(",?\\s*\"feedForward\"\\s*:\\s*(true|false)"), "")
        file.writeText(before)

        val reopened = ProjectStore(root)

        assertNull(reopened.car(car.id).setup.feedForward)
        assertEquals(before, file.readText())
    }
}
