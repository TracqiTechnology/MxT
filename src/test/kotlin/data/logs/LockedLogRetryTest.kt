package data.logs

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import di.TestDispatcherProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.UnreadableFile
import java.io.File
import kotlin.test.assertEquals

/** How often a log that could not be read is tried (#535), with the tries counted and the test scheduler's time. */
class LockedLogRetryTest {
    @TempDir
    lateinit var root: File

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val source = File("example/me7/logs/me7/me7logger.csv")

    private class Bench(
        val project: ProjectStore,
        val car: Car,
        val controller: AppProjectController,
        val library: StoreCarLogLibraryRepository,
        val clock: TestCoroutineScheduler,
        /** The names of the files tried, in order. */
        val reads: MutableList<String>,
    )

    private fun newCar(project: ProjectStore): Car {
        val customer = project.addCustomer("You")
        return project.createCar(customer.id, "Test car", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
    }

    private fun bench(open: Boolean = true, block: Bench.() -> Unit) {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val controller = AppProjectController(project)
        val clock = TestCoroutineScheduler()
        val library = StoreCarLogLibraryRepository(controller, TestDispatcherProvider(StandardTestDispatcher(clock)))
        val reads = mutableListOf<String>()
        controller.logStore.onRead = { reads += it.name }
        try {
            if (open) controller.openCar(car.id)
            Bench(project, car, controller, library, clock, reads).block()
        } finally {
            library.close()
            controller.close()
        }
    }

    private fun Bench.folder() = project.revisionLogDir(car.id, 0).apply { mkdirs() }

    private fun Bench.dropLog() = source.copyTo(File(folder(), "from the car.csv"))

    private fun lock(file: File): UnreadableFile.Unreadable {
        val held = UnreadableFile.make(file)
        if (held.skipped) held.close()
        assumeFalse(held.skipped, "this user reads a file whatever its permissions")
        return held
    }

    /** Lists once, which starts the first read, and runs it. */
    private fun Bench.listAndRead() {
        library.listCarCached(car)
        clock.runCurrent()
    }

    /** Runs everything due up to [millis] on the scheduler's clock. */
    private fun Bench.at(millis: Long) {
        clock.advanceTimeBy(millis - clock.currentTime)
        clock.runCurrent()
    }

    @Test
    fun `a file that stays locked is tried after ever longer pauses, however often the car is listed`() = bench {
        val file = dropLog()
        lock(file).use {
            listAndRead()
            // 0, then pauses of 2, 4, 8, 16, 32, 60, 60 s.
            val tries = listOf(0L, 2_000, 6_000, 14_000, 30_000, 62_000, 122_000, 182_000)
            for ((done, time) in tries.withIndex().drop(1)) {
                at(time - 1)
                repeat(3) { library.listCarCached(car) }
                clock.runCurrent()
                assertEquals(done, reads.size, "just before $time ms")
                at(time)
                assertEquals(done + 1, reads.size, "at $time ms")
            }
            at(200_000)
            assertEquals(8, reads.size)
            assertEquals(listOf(file), library.listCarCached(car).unreadable)
        }
    }

    @Test
    fun `a file that is read and is no log is read once`() = bench {
        File(folder(), "notes.txt").writeText("bring the wideband\nand a cable\n")
        File(folder(), "empty.csv").writeText("")
        File(folder(), "photo.jpg").writeBytes(byteArrayOf(-1, -40, 0, 16, 74, 70))

        listAndRead()
        repeat(3) {
            library.listCarCached(car)
            library.list(car.id, 0)
            at(clock.currentTime + 100_000)
        }

        val listing = library.listCarCached(car)
        assertEquals(emptyList(), listing.byRevision[0].orEmpty().map { it.name })
        assertEquals(emptyList(), listing.unread)
        assertEquals(emptyList(), listing.unreadable)
        assertEquals(listOf("empty.csv", "notes.txt", "photo.jpg"), reads.sorted())
    }

    @Test
    fun `no try is made once the car is closed`() = bench {
        val file = dropLog()
        lock(file).use {
            listAndRead()
            at(10_000)
            val before = reads.size

            controller.closeCar()
            at(3_600_000)

            assertEquals(before, reads.size)
        }
    }

    @Test
    fun `another car opened ends the tries, and coming back starts them again`() = bench {
        val other = newCar(project)
        val file = dropLog()
        lock(file).use {
            listAndRead()
            at(10_000)
            val before = reads.size

            controller.openCar(other.id)
            at(3_600_000)
            assertEquals(before, reads.size)

            controller.openCar(car.id)
            library.listCarCached(car)
            at(3_602_000)
            assertEquals(before + 1, reads.size)
        }
    }

    @Test
    fun `a car that is not open is read once and not tried again until it is`() = bench(open = false) {
        val file = dropLog()
        lock(file).use {
            listAndRead()
            library.listCarCached(car)
            at(3_600_000)
            assertEquals(1, reads.size)

            controller.openCar(car.id)
            library.listCarCached(car)
            at(3_602_000)
            assertEquals(2, reads.size)
        }
    }

    @Test
    fun `a locked file that is deleted is not tried again, and the pages are told once`() = bench {
        val file = dropLog()
        lock(file).use { listAndRead() }
        // The lock is off only between two tries: the last one was at 62 s, the next is at 122 s.
        val held = lock(file)
        at(100_000)
        held.close()
        assertEquals(true, file.delete())
        val before = reads.size
        val told = library.changes.value

        at(3_600_000)

        assertEquals(before, reads.size)
        assertEquals(told + 1, library.changes.value)
        assertEquals(emptyList(), library.listCarCached(car).unreadable)
    }

    @Test
    fun `a locked file that changes is tried from the first pause again`() = bench {
        val file = dropLog()
        var held = lock(file)
        try {
            listAndRead()
            at(100_000)
            held.close()
            file.appendText("\n")
            held = lock(file)
            val before = reads.size

            at(122_000)
            assertEquals(before + 1, reads.size)
            at(124_000)
            assertEquals(before + 2, reads.size)
            at(128_000)
            assertEquals(before + 3, reads.size)
        } finally {
            held.close()
        }
    }

    @Test
    fun `a read that failed under the detector is not kept`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val file = source.copyTo(File(project.revisionLogDir(car.id, 0).apply { mkdirs() }, "from the car.csv"))
        // Skips here if this user cannot be kept from a file: inside a read, the skip would be caught.
        lock(file).close()
        var held: UnreadableFile.Unreadable? = null
        // The first time, the file is taken away once it is open, and the detector says what it says of a failed read.
        val store = RevisionLogStore(project) { asked ->
            if (held != null) return@RevisionLogStore LogDetector.inspect(asked)
            held = lock(asked)
            LogFacts(kind = LogKind.UNKNOWN, reason = "could not be read: locked")
        }
        try {
            assertEquals(emptyList(), store.list(car.id, 0).map { it.name })
        } finally {
            held?.close()
        }

        assertEquals(listOf(file.name), store.list(car.id, 0).map { it.name })
    }
}
