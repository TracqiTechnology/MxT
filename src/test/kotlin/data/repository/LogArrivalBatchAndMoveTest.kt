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
import domain.port.CarLogLibraryRepository
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogArrivalBatchAndMoveTest {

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
    }

    private fun car(): Car = store.cars.value.single { it.id == carId }
    private fun revision(number: Int): Revision = car().revisions.single { it.number == number }
    private fun onTheCar(): Int? = car().revisions.singleOrNull { it.onTheCar }?.number

    private fun finish(name: String): Int =
        store.importRevision(carId, bin, name, null, onTheCar = false).number

    private fun log(name: String, day: String, time: String = "12:00:00"): File {
        val startMillis = LocalDateTime.parse("${day}T$time").atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val variables = listOf(
            LogVariable("TimeStamp", "TIME", "sec.ms", 0),
            LogVariable("nmot", "EngineSpeed", "rpm", 1),
        )
        val samples = MutableList(3) { LogSample(it * 0.05, doubleArrayOf(it * 0.05, 2000.0 + it)) }
        return File(dir, name).also { CsvExporter.export(LogSession(variables, samples, startMillis), it) }
    }

    @Test
    fun `mixed import batch promotes and dates from newly imported logs only, ignoring earlier duplicates and refused files`() {
        val earlierOnRev0 = log("rev0.csv", "2026-01-10")
        assertTrue(library.import(car(), 0, listOf(earlierOnRev0)).single() is ImportResult.Imported)

        val newest = finish("Stage 1")
        val notALog = File(dir, "notes.csv").apply { writeText("notes\nnot a log\n") }
        val firstOnRev1 = log("rev1.csv", "2026-03-14")

        val results = library.import(car(), newest, listOf(earlierOnRev0, notALog, firstOnRev1))

        assertTrue(results[0] is ImportResult.AlreadyIn, results.toString())
        assertTrue(results[1] is ImportResult.Refused, results.toString())
        assertTrue(results[2] is ImportResult.Imported, results.toString())
        assertEquals(1, onTheCar())
        assertEquals("2026-03-14", revision(1).flashedOn)
    }

    @Test
    fun `moving an existing log into the empty newest revision neither marks it nor leaves it waiting for logs`() {
        val movedSource = (library.import(car(), 0, listOf(log("stock.csv", "2026-03-01"))).single() as ImportResult.Imported).log
        val newest = finish("Stage 1")
        assertEquals(newest, CarLogLibraryRepository.logTarget(car(), library.listCarCached(car()))?.number)

        library.moveToRevision(car(), movedSource.id, newest)

        assertEquals(0, onTheCar())
        assertNull(revision(newest).flashedOn)
        assertEquals(0, CarLogLibraryRepository.logTarget(car(), library.listCarCached(car()))?.number)

        library.import(car(), newest, listOf(log("later.csv", "2026-03-15")))
        assertEquals(0, onTheCar())
        assertNull(revision(newest).flashedOn)
    }
}
