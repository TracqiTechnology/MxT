package data.repository

import data.logger.CsvExporter
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.Revision
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Logs go to the newest finished revision, which then counts as the one on the car": what logs arriving in a car,
 * imported or recorded, do to the revision marked on the car. The car starts with Rev. 0 marked on it.
 */
class LogArrivalTest {

    @TempDir
    lateinit var dir: File

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")

    private lateinit var store: ProjectStore
    private lateinit var controller: AppProjectController
    private lateinit var library: StoreCarLogLibraryRepository
    private lateinit var carId: String

    @BeforeTest
    fun install() {
        store = ProjectStore(File(dir, "store"))
        controller = AppProjectController(store)
        library = StoreCarLogLibraryRepository(controller)
        val customer = controller.addCustomer("You")
        carId = controller.createCar(customer.id, "Test car", EcuPlatform.ME7, bin, CarDefinitions(), null, null).id
        store.setOnTheCar(carId, 0)
    }

    @AfterTest
    fun close() {
        library.close()
        controller.close()
        dir.walkBottomUp().forEach { it.setWritable(true) }
    }

    private fun car(): Car = store.cars.value.single { it.id == carId }
    private fun revision(number: Int): Revision = car().revisions.single { it.number == number }
    private fun onTheCar(): Int? = car().revisions.singleOrNull { it.onTheCar }?.number

    private fun finish(name: String, flashed: LocalDate? = null): Int =
        store.importRevision(carId, bin, name, flashed, onTheCar = false).number

    private fun millis(day: String, time: String = "12:00:00"): Long =
        java.time.LocalDateTime.parse("${day}T$time").atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun session(day: String, rows: Int = 3, time: String = "12:00:00"): LogSession {
        val variables = listOf(
            LogVariable("TimeStamp", "TIME", "sec.ms", 0), LogVariable("nmot", "EngineSpeed", "rpm", 1),
        )
        val samples = MutableList(rows) { LogSample(it * 0.05, doubleArrayOf(it * 0.05, 2000.0 + it)) }
        return LogSession(variables, samples, millis(day, time))
    }

    /** A log file as MxT's Logger writes it, recorded on [day]. */
    private fun log(name: String, day: String, time: String = "12:00:00"): File =
        File(dir, name).also { CsvExporter.export(session(day, time = time), it) }

    @Test
    fun `logs imported into the newest revision mark it on the car, dated by the earliest of them`() {
        val newest = finish("Stage 1")
        val results = library.import(car(), newest, listOf(log("late.csv", "2026-03-09"), log("early.csv", "2026-03-02", "23:59:00")))

        assertEquals(2, results.filterIsInstance<ImportResult.Imported>().size, results.toString())
        assertEquals(1, onTheCar())
        assertEquals("2026-03-02", revision(1).flashedOn)
        assertNull(revision(0).flashedOn)
        // The next one does not move the date, and it is all still there after the store is read again.
        library.import(car(), newest, listOf(log("earlier.csv", "2026-02-20")))
        assertEquals("2026-03-02", revision(1).flashedOn)
        val reread = ProjectStore(File(dir, "store")).cars.value.single { it.id == carId }
        assertEquals(listOf(false, true), reread.revisions.map { it.onTheCar })
        assertEquals("2026-03-02", reread.revisions.single { it.number == 1 }.flashedOn)
    }

    @Test
    fun `a date the tuner typed for the revision stays when its first logs mark it on the car`() {
        finish("Stage 1", LocalDate.of(2026, 1, 15))
        library.import(car(), 1, listOf(log("first.csv", "2026-03-02")))

        assertEquals(1, onTheCar())
        assertEquals("2026-01-15", revision(1).flashedOn)
    }

    @Test
    fun `an import into the revision already on the car fills in no date`() {
        finish("Stage 1")
        store.setOnTheCar(carId, 1)
        library.import(car(), 1, listOf(log("later.csv", "2026-03-02")))

        assertEquals(1, onTheCar())
        assertNull(revision(1).flashedOn)
    }

    @Test
    fun `an import into an older revision never moves the mark`() {
        finish("Stage 1")
        finish("Stage 2")
        // Rev. 2 is where new logs go: Rev. 1 is older than that, and newer than the one on the car.
        library.import(car(), 1, listOf(log("stage1.csv", "2026-03-01")))
        library.import(car(), 0, listOf(log("stock.csv", "2026-03-02")))

        assertEquals(0, onTheCar())
        assertNull(revision(0).flashedOn)
        assertNull(revision(1).flashedOn)
    }

    @Test
    fun `refused, repeated and empty imports mark nothing`() {
        val first = log("first.csv", "2026-03-02")
        library.import(car(), 0, listOf(first))
        finish("Stage 1")

        library.import(car(), 1, emptyList())
        val again = library.import(car(), 1, listOf(first))
        assertTrue(again.single() is ImportResult.AlreadyIn, again.toString())
        val notALog = File(dir, "notes.csv").apply { writeText("shopping list\nmilk\n") }
        val refused = library.import(car(), 1, listOf(notALog))
        assertTrue(refused.single() is ImportResult.Refused, refused.toString())

        assertEquals(0, onTheCar())
        assertNull(revision(1).flashedOn)
    }

    @Test
    fun `an unmarked car takes its newest revision even when that already has logs`() {
        finish("Stage 1")
        store.setOnTheCar(carId, 1)
        library.import(car(), 1, listOf(log("first.csv", "2026-03-02")))
        store.setOnTheCar(carId, null)

        library.import(car(), 1, listOf(log("second.csv", "2026-03-05")))

        assertEquals(1, onTheCar())
        assertEquals("2026-03-05", revision(1).flashedOn)
    }

    @Test
    fun `an older revision marked by hand keeps the logs until a newer one is finished`() {
        finish("Stage 1")
        finish("Stage 2")
        store.setOnTheCar(carId, 0) // flashed back, with Rev. 2 finished and empty
        library.import(car(), 2, listOf(log("held.csv", "2026-03-02")))
        assertEquals(0, onTheCar(), "the hand mark wins")

        finish("Stage 3")
        library.import(car(), 3, listOf(log("new.csv", "2026-03-09")))
        assertEquals(3, onTheCar())
        assertEquals("2026-03-09", revision(3).flashedOn)
    }

    @Test
    fun `a saved recording marks the revision it was started for, dated by its start`() {
        finish("Stage 1")
        val atStart = car()
        val result = library.saveRecording(atStart, 1, session("2026-04-11", time = "23:59:59"), "run.csv")

        assertTrue(result is ImportResult.Imported, result.toString())
        assertEquals(1, onTheCar())
        assertEquals("2026-04-11", revision(1).flashedOn)
    }

    @Test
    fun `a recording keeps its right to mark when another draft is finished while it runs`() {
        finish("Stage 1")
        val atStart = car()
        finish("Stage 2")

        library.saveRecording(atStart, 1, session("2026-04-11"), "run.csv")

        assertEquals(1, onTheCar())
        assertEquals("2026-04-11", revision(1).flashedOn)
        assertEquals(1, library.count(carId, 1))
        // Rev. 2 has no logs, so the next one is its.
        library.saveRecording(car(), 2, session("2026-04-12"), "next.csv")
        assertEquals(2, onTheCar())
    }

    @Test
    fun `a mark made by hand while the recording runs wins over it`() {
        finish("Stage 1")
        val atStart = car()
        store.setOnTheCar(carId, 0)

        library.saveRecording(atStart, 1, session("2026-04-11"), "run.csv")

        assertEquals(0, onTheCar())
        assertNull(revision(1).flashedOn)
        assertEquals(1, library.count(carId, 1), "the file is where the recording was started for")
    }

    @Test
    fun `a recording with no rows marks nothing`() {
        finish("Stage 1")
        library.saveRecording(car(), 1, session("2026-04-11", rows = 0), "run.csv")

        assertEquals(0, onTheCar())
        assertNull(revision(1).flashedOn)
    }

    @Test
    fun `a mark that cannot be written leaves the log, says so, and saving again writes it without a second file`() {
        finish("Stage 1")
        val atStart = car()
        val carJson = File(store.carDir(carId), "car.json")
        val kept = carJson.readBytes()
        // A folder where car.json goes: nothing can be moved onto it, on any system.
        assertTrue(carJson.delete())
        assertTrue(File(carJson, "in the way").mkdirs())
        val recording = session("2026-04-11")

        val failed = runCatching { library.saveRecording(atStart, 1, recording, "run.csv") }
        assertEquals(1, library.count(carId, 1), "the recording is kept")
        assertTrue(failed.isFailure || failed.getOrNull() is ImportResult.Failed, "the save says it is not done: $failed")

        carJson.walkBottomUp().forEach { it.delete() }
        carJson.writeBytes(kept)
        val retried = library.saveRecording(atStart, 1, recording, "run.csv")

        assertTrue(retried is ImportResult.Imported, retried.toString())
        assertEquals(1, library.count(carId, 1), "no second copy")
        assertEquals(1, onTheCar())
        assertEquals("2026-04-11", revision(1).flashedOn)
    }
}
