package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.project.Car
import data.project.ProjectStore
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unfiled in the picker, its home, filing a car under a customer, and deleting one. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class QuickCarUnfiledReplayTest : QuickCarBase() {

    /** Every file under [dir] with its bytes' hash, so "nothing else changed" is a comparison. */
    private fun snapshot(dir: File): Map<String, String> =
        dir.walkTopDown().filter { it.isFile && it.name != "car.json" }
            .associate { it.relativeTo(dir).path to ProjectStore.sha256(it) }

    @Test
    fun `the picker counts the unfiled cars and keeps Unfiled out of the customer list`() {
        val folder = userFolder()
        val store = firstStart()
        val chooser = FakeFileChooser()

        app(chooser) {
            assertEquals("No cars yet", text("quick-unfiled-sub"))
            openBin(chooser, File(folder, me7Bin.name))
            waitForTag("copy-notice")
            click("rail-customer")
            waitForTag("quick-unfiled")
            openLog(chooser, me7Log)
            waitForTag("plotter-data-panel")
            click("rail-customer")
            waitForTag("quick-unfiled")

            assertTrue(text("quick-unfiled-sub").startsWith("2 cars"), text("quick-unfiled-sub"))
            assertFalse(exists("customer-row-unfiled"), "Unfiled is not in the customer list")
            assertEquals("No customers yet.", text("customer-empty"))
        }
        assertEquals(2, store.cars.value.count { it.customerId == "unfiled" })
    }

    @Test
    fun `filing a car under a customer from the Unfiled home moves it and nothing else about it`() {
        val folder = userFolder()
        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val customer = store.addCustomer("Customer B")
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, File(folder, me7Bin.name))
            waitForTag("copy-notice")
            val car = carsOf(store).single()
            val carJson = File(store.carDir(car.id), "car.json")
            val before = carJson.readText()
            val filesBefore = snapshot(store.carDir(car.id))

            click("rail-customer")
            click("quick-unfiled")
            waitForTag("car-card-${car.id}")
            assertEquals("Unfiled", text("customer-home-title"))
            click("car-card-file-${car.id}")
            waitForTag("file-under-dialog")
            assertFalse(exists("file-under-customer-unfiled"), "Unfiled is not a place to file under")
            click("file-under-customer-${customer.id}")
            waitForIdle()

            assertEquals(customer.id, store.cars.value.single().customerId)
            assertEquals(
                before.replace("\"customerId\": \"unfiled\"", "\"customerId\": \"${customer.id}\""), carJson.readText(),
                "car.json differs only in customerId",
            )
            assertEquals(filesBefore, snapshot(store.carDir(car.id)), "R0, the draft and the logs are byte-identical")
            assertFalse(exists("car-card-${car.id}"), "gone from Unfiled")
            assertEquals("Unfiled", text("customer-home-title"), "the Unfiled home stays")
            click("rail-customer")
            click("customer-row-${customer.id}")
            waitForTag("car-card-${car.id}")
        }
    }

    @Test
    fun `filing the open car from the rail with a new customer keeps it open under that customer`() {
        val folder = userFolder()
        val store = firstStart()
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, File(folder, me7Bin.name))
            waitForTag("copy-notice")
            val car = carsOf(store).single()
            assertEquals("Unfiled", text("rail-customer-name"))
            assertEquals("+ Open a BIN", text("rail-open-bin"))
            click("rail-file-under")
            waitForTag("file-under-dialog")
            click("file-under-add-customer")
            typeInto("add-customer-name", "New Customer")
            click("add-customer-confirm")
            waitForIdle()

            val newCustomer = store.customers.value.single { it.name == "New Customer" }
            assertEquals(newCustomer.id, store.cars.value.single().customerId)
            assertEquals(car.id, projectFixture!!.openCar?.id, "the car stays open")
            assertEquals("New Customer", text("rail-customer-name"))
            assertFalse(exists("rail-file-under"), "a filed car has nothing more to file")
            assertTrue(exists("rail-new-car"))
        }
    }

    @Test
    fun `delete asks first, Cancel changes nothing, Delete removes the car with its draft`() {
        val folder = userFolder()
        val store = firstStart()
        val chooser = FakeFileChooser()

        app(chooser) {
            openBin(chooser, File(folder, me7Bin.name))
            waitForTag("copy-notice")
            val car: Car = carsOf(store).single()
            val dir = store.carDir(car.id)
            assertTrue(File(dir, "draft/R1.bin").isFile)
            click("rail-customer")
            click("quick-unfiled")
            waitForTag("car-card-${car.id}")

            click("car-card-delete-${car.id}")
            waitForTag("delete-car-dialog")
            click("delete-car-cancel")
            assertFalse(exists("delete-car-dialog"))
            assertTrue(dir.isDirectory)
            assertTrue(exists("car-card-${car.id}"))

            click("car-card-delete-${car.id}")
            click("delete-car-confirm")
            waitUntil(timeoutMillis = WAIT_MS) { !exists("car-card-${car.id}") }
            assertFalse(dir.exists(), "the car's folder is gone, the draft included")
            assertTrue(store.cars.value.isEmpty())
            assertTrue(exists("customer-home-empty"))
        }
    }
}
