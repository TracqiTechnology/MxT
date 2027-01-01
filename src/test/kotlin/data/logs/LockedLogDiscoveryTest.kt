package data.logs

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.draft.DraftState
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import di.TestDispatcherProvider
import domain.session.CarCardMetadata
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.UnreadableFile
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A log another program holds is not read, and is read once it is free (#535): unlocking changes neither its size nor
 * its time, so no answer from the locked file may be kept. Time is the test scheduler's.
 */
class LockedLogDiscoveryTest {
    @TempDir
    lateinit var root: File

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val source = File("example/me7/logs/me7/me7logger.csv")

    private fun project() = ProjectStore(File(root, "p"))

    private fun newCar(project: ProjectStore, family: EcuPlatform = EcuPlatform.ME7): Car {
        val customer = project.addCustomer("You")
        return project.createCar(customer.id, "Test car", family, bin, CarDefinitions(), null, null)
    }

    /** The example log put into Rev. 0's folder by hand, so that no `logs.json` lists it. */
    private fun dropLog(project: ProjectStore, car: Car): File {
        val directory = project.revisionLogDir(car.id, 0).apply { mkdirs() }
        return source.copyTo(File(directory, "from the car.csv"))
    }

    private fun lock(file: File): UnreadableFile.Unreadable {
        val held = UnreadableFile.make(file)
        if (held.skipped) held.close()
        assumeFalse(held.skipped, "this user reads a file whatever its permissions")
        return held
    }

    private fun CarLogListing.names() = byRevision[0].orEmpty().map { it.name }

    private fun withOpenCar(block: (ProjectStore, Car, StoreCarLogLibraryRepository, TestCoroutineScheduler) -> Unit) {
        val project = project()
        val car = newCar(project)
        val controller = AppProjectController(project)
        val scheduler = TestCoroutineScheduler()
        val library = StoreCarLogLibraryRepository(controller, TestDispatcherProvider(StandardTestDispatcher(scheduler)))
        try {
            controller.openCar(car.id)
            block(project, car, library, scheduler)
        } finally {
            library.close()
            controller.close()
        }
    }

    @Test
    fun `a locked log appears by itself once it is free, and the pages are told once`() = withOpenCar { project, car, library, clock ->
        val file = dropLog(project, car)
        val written = file.length() to file.lastModified()
        lock(file).use {
            library.listCarCached(car)
            clock.advanceTimeBy(1_000)
            assertEquals(emptyList(), library.listCarCached(car).names())
        }
        assertEquals(written, file.length() to file.lastModified(), "unlocking changes neither")
        val told = library.changes.value

        // The first try after the failed read comes 2 s after it.
        clock.advanceTimeBy(1_000)
        clock.runCurrent()

        assertEquals(listOf(file.name), library.listCarCached(car).names())
        assertEquals(told + 1, library.changes.value)
    }

    @Test
    fun `a log locked for ten minutes is still tried once a minute`() = withOpenCar { project, car, library, clock ->
        val file = dropLog(project, car)
        lock(file).use {
            library.listCarCached(car)
            clock.advanceTimeBy(600_000)
        }
        val told = library.changes.value

        // Pauses of 2, 4, 8, 16 and 32 s end at 62 s; from there a try every 60 s: 122, ..., 542, 602.
        clock.advanceTimeBy(1_999)
        assertEquals(emptyList(), library.listCarCached(car).names())
        clock.advanceTimeBy(1)
        clock.runCurrent()

        assertEquals(listOf(file.name), library.listCarCached(car).names())
        assertEquals(told + 1, library.changes.value)
    }

    @Test
    fun `a listing that reads in place reads a failed log again on the next call`() {
        val project = project()
        val car = newCar(project)
        val file = dropLog(project, car)
        val store = RevisionLogStore(project, timeNameForCar = { null })
        lock(file).use {
            assertEquals(emptyList(), store.list(car.id, 0).map { it.name })
            assertEquals(emptyList(), store.listCar(car)[0].orEmpty().map { it.name })
        }

        assertEquals(listOf(file.name), store.list(car.id, 0).map { it.name })
        assertEquals(listOf(file.name), store.listCar(car)[0].orEmpty().map { it.name })
    }

    @Test
    fun `a revision whose only log stays locked is read through and does not wait for logs`() =
        withOpenCar { project, car, library, clock ->
            val file = dropLog(project, car)
            lock(file).use {
                assertEquals(listOf(file), library.listCarCached(car).unread, "not read yet")
                clock.runCurrent()
                val told = library.changes.value

                clock.advanceTimeBy(200_000)
                val listing = library.listCarCached(car)

                assertEquals(emptyList(), listing.unread, "a failed file keeps no page at Reading logs…")
                assertNull(CarCardMetadata.read(car, DraftState.None, listing).waitingRevision)
                assertEquals(told, library.changes.value, "a file that stays locked redraws nothing")
            }
        }

    @Test
    fun `a registered DS1 log from before milliseconds stays listed while locked and shows seconds once free`() {
        val project = project()
        val car = newCar(project, EcuPlatform.MED17)
        val directory = project.revisionLogDir(car.id, 0).apply { mkdirs() }
        // 600 rows, 10 ms apart: the last is 5990 ms after the first.
        val file = File(directory, "old.csv").apply {
            writeText(buildString {
                appendLine("DS1 firmware:1.0,V,E,Modified,Last flash:/a.bin")
                appendLine("Time(s),Engine speed(nmot_w) (1/min)")
                repeat(600) { appendLine("${it * 10},3000") }
            })
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        File(directory, RevisionLogStore.INDEX).writeText(
            """
            {"schemaVersion":1,"entries":[{"fileName":"old.csv","origin":"IMPORTED",
             "originalName":"before.csv","addedAt":"2026-12-01T14:00:00Z","sha256":"$sha",
             "facts":{"kind":"DS1_CSV","durationSeconds":5990.0,"rows":600}}]}
            """.trimIndent()
        )
        val store = RevisionLogStore(project, timeNameForCar = { null })
        lock(file).use {
            val locked = store.list(car.id, 0).single()
            assertEquals("before.csv", locked.originalName)
            assertNull(locked.facts.durationSeconds, "5990 is milliseconds: not shown as seconds")
        }

        assertEquals(5.99, checkNotNull(store.list(car.id, 0).single().facts.durationSeconds), 1e-9)
    }

    @Test
    fun `a registered DS1 log from before milliseconds refreshes its cached duration once free`() {
        val project = project()
        val car = newCar(project, EcuPlatform.MED17)
        val directory = project.revisionLogDir(car.id, 0).apply { mkdirs() }
        // 600 rows, 10 ms apart: the last is 5990 ms after the first.
        val file = File(directory, "old.csv").apply {
            writeText(buildString {
                appendLine("DS1 firmware:1.0,V,E,Modified,Last flash:/a.bin")
                appendLine("Time(s),Engine speed(nmot_w) (1/min)")
                repeat(600) { appendLine("${it * 10},3000") }
            })
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        File(directory, RevisionLogStore.INDEX).writeText(
            """
            {"schemaVersion":1,"entries":[{"fileName":"old.csv","origin":"IMPORTED",
             "originalName":"before.csv","addedAt":"2026-12-01T14:00:00Z","sha256":"$sha",
             "facts":{"kind":"DS1_CSV","durationSeconds":5990.0,"rows":600}}]}
            """.trimIndent()
        )
        val controller = AppProjectController(project)
        val clock = TestCoroutineScheduler()
        val library = StoreCarLogLibraryRepository(controller, TestDispatcherProvider(StandardTestDispatcher(clock)))
        try {
            controller.openCar(car.id)
            lock(file).use {
                val first = library.listCarCached(car)
                assertEquals(listOf(file), first.unread)
                assertNull(first.byRevision.getValue(0).single().facts.durationSeconds)
                clock.runCurrent()
                val settled = library.listCarCached(car)
                assertEquals(emptyList(), settled.unread)
                assertNull(settled.byRevision.getValue(0).single().facts.durationSeconds)
            }
            val told = library.changes.value

            clock.advanceTimeBy(2_000)
            clock.runCurrent()

            val refreshed = library.listCarCached(car)
            assertEquals(5.99, checkNotNull(refreshed.byRevision.getValue(0).single().facts.durationSeconds), 1e-9)
            assertEquals(told + 1, library.changes.value)
        } finally {
            library.close()
            controller.close()
        }
    }
}
