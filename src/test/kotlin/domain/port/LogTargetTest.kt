package domain.port

import data.logs.CarLogListing
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.Revision
import data.project.draft.DraftState
import domain.session.CarCardMetadata
import domain.session.flowIdentity
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** Which revision new logs of a car go to: the newest finished one while it waits for its first log, else the one on the car. */
class LogTargetTest {

    private fun revision(number: Int, onTheCar: Boolean = false) =
        Revision(number, "Rev. $number", binFileName = "R$number.bin", sourceFileName = "a.bin", createdAt = "", onTheCar = onTheCar)

    private fun car(newest: Int, onTheCar: Int?, markedByHandThrough: Int? = null) = Car(
        id = "c", customerId = "u", name = "Car", family = EcuPlatform.ME7, createdAt = "",
        revisions = (0..newest).map { revision(it, it == onTheCar) }, manualMarkThroughRevision = markedByHandThrough,
    )

    private fun log(revision: Int) = StoredLog(
        "c", revision, File("R$revision.csv"), LogOrigin.IMPORTED, "R$revision.csv", null, "sha$revision",
        LogFacts(LogKind.ME7LOGGER_CSV),
    )

    private fun logsOn(vararg revisions: Int) = CarLogListing(revisions.associateWith { listOf(log(it)) })

    private fun target(car: Car, listing: CarLogListing = logsOn()) = CarLogLibraryRepository.logTarget(car, listing)?.number

    @Test
    fun `the newest finished revision takes the logs while it is newer than the one on the car and has none`() {
        assertEquals(2, target(car(newest = 2, onTheCar = 0)))
        assertEquals(0, target(car(newest = 2, onTheCar = 0), logsOn(2)))
        assertEquals(2, target(car(newest = 2, onTheCar = 2), logsOn(2)))
    }

    @Test
    fun `with none on the car it is the newest, logs or not, and without a BIN there is none`() {
        assertEquals(2, target(car(newest = 2, onTheCar = null), logsOn(2)))
        assertNull(target(Car(id = "c", customerId = "u", name = "Car", family = EcuPlatform.ME7, createdAt = "")))
    }

    @Test
    fun `a mark made by hand holds until a newer revision is finished`() {
        assertEquals(2, target(car(newest = 3, onTheCar = 2, markedByHandThrough = 3)))
        assertEquals(4, target(car(newest = 4, onTheCar = 2, markedByHandThrough = 3)))
    }

    @Test
    fun `a log that is not read yet, or cannot be, is a log all the same`() {
        val file = File("car/revisions/R2/logs/one.csv")
        val marked = car(newest = 2, onTheCar = 0)
        assertEquals(0, target(marked, CarLogListing(emptyMap(), unread = listOf(file))))
        assertEquals(0, target(marked, CarLogListing(emptyMap(), unreadable = listOf(file))))
        assertEquals(2, target(marked, CarLogListing(emptyMap(), unread = listOf(File("car/revisions/R1/logs/one.csv")))))
    }

    @Test
    fun `a car saved before this sends new logs to its newest finished revision while that has none`(@TempDir root: File) {
        fun revision(number: Int, onTheCar: Boolean) = """{"number":$number,"name":"Tune $number","binFileName":"R$number.bin",""" +
            """"sourceFileName":"tune$number.bin","onTheCar":$onTheCar,"createdAt":"2026-01-0${number + 1}T00:00:00Z"}"""
        File(root, "cars/saved-car").apply { mkdirs() }.resolve("car.json").writeText(
            """{"id":"saved-car","customerId":"unfiled","name":"S4","family":"ME7","createdAt":"2026-01-01T00:00:00Z",""" +
                """"revisions":[${revision(0, false)},${revision(1, true)},${revision(2, false)}]}""",
        )

        val opened = ProjectStore(root).cars.value.single()

        assertEquals(2, target(opened, logsOn(1)))
        assertEquals(1, target(opened, logsOn(1, 2)))
        assertEquals(listOf(1), opened.revisions.filter { it.onTheCar }.map { it.number }, "opening marks nothing")
    }

    @Test
    fun `the car card waits where the next log goes, while that has none`() {
        fun waiting(car: Car, listing: CarLogListing) = CarCardMetadata.read(car, DraftState.None, listing).waitingRevision

        assertEquals(2, waiting(car(newest = 2, onTheCar = 0), logsOn(0)))
        // Rev. 0 was flashed back and has logs: nothing is waited for, though Rev. 2 has none.
        assertNull(waiting(car(newest = 2, onTheCar = 0, markedByHandThrough = 2), logsOn(0)))
        assertEquals(1, waiting(car(newest = 2, onTheCar = 1, markedByHandThrough = 2), logsOn(2)))
    }

    @Test
    fun `a mark by hand is part of what a car's scan was made from`() {
        assertNotEquals(car(3, 2).flowIdentity(), car(3, 2, markedByHandThrough = 3).flowIdentity())
    }

    @Test
    fun `a hand mark, its date and how far it reaches are written together and kept`(@TempDir dir: File) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val store = ProjectStore(File(dir, "store"))
        val customer = store.addCustomer("You")
        val id = store.createCar(customer.id, "Car", EcuPlatform.ME7, bin, CarDefinitions(), null, null).id
        fun car(from: ProjectStore = store) = from.cars.value.single { it.id == id }
        assertNull(car().manualMarkThroughRevision, "a new car has no mark made by hand")
        store.importRevision(id, bin, "Stage 1", null, onTheCar = false)

        store.setOnTheCar(id, 0, LocalDate.of(2026, 2, 1))

        val reread = car(ProjectStore(File(dir, "store")))
        assertEquals(1, reread.manualMarkThroughRevision)
        assertEquals("2026-02-01", reread.revisions.single { it.number == 0 }.flashedOn)
        store.setOnTheCar(id, null)
        assertNull(car().manualMarkThroughRevision, "clearing the mark forgets it")
        // A BIN imported as the one on the car was marked by hand too.
        store.importRevision(id, bin, "Flashed elsewhere", null, onTheCar = true)
        assertEquals(2, car().manualMarkThroughRevision)
    }
}
