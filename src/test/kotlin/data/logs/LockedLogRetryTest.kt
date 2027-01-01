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
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.UnreadableFile
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    private fun CarLogListing.names() = byRevision[0].orEmpty().map { it.name }

    /** Waits until [other] has ended or stands at a lock. */
    private fun awaitBlockedOrDone(other: Thread) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (other.isAlive && other.state != Thread.State.BLOCKED) {
            check(System.nanoTime() < end) { "neither ended nor blocked: ${other.state}" }
            Thread.sleep(5)
        }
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
        val store = RevisionLogStore(project, timeNameForCar = { null }) { asked ->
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

    @Test
    fun `a locked file that changes while it is being tried is still tried`() = bench {
        val file = dropLog()
        var held = lock(file)
        try {
            listAndRead()
            val told = library.changes.value
            var appended = false
            controller.logStore.onRead = {
                reads += it.name
                // A logger writes on between the try's look at the file and its read, and still holds it.
                if (!appended) {
                    appended = true
                    held.close()
                    file.appendText("\n")
                    held = lock(file)
                }
            }
            at(2_000)
            held.close()
            at(4_000)

            assertEquals(listOf(file.name), library.listCarCached(car).names())
            assertEquals(told + 1, library.changes.value)
            assertEquals(3, reads.size)
        } finally {
            held.close()
        }
    }

    @Test
    fun `a listing that reads in place during a try shares its read, and the pages are told once`() = bench {
        val file = dropLog()
        lock(file).use { listAndRead() }
        val told = library.changes.value
        reads.clear()
        var asked = false
        var plotter: Thread? = null
        var plotted = emptyList<String>()
        var composed = false
        controller.logStore.onRead = {
            reads += it.name
            if (!asked) {
                asked = true
                // The try is reading: the Log Plotter asks for the same file, and a page is composed.
                val inPlace = thread { plotted = library.listCar(car)[0].orEmpty().map { log -> log.name } }
                plotter = inPlace
                awaitBlockedOrDone(inPlace)
                val page = thread { library.listCarCached(car) }
                page.join(10_000)
                composed = !page.isAlive
            }
        }

        at(2_000)
        checkNotNull(plotter).join(10_000)

        assertEquals(listOf(file.name), plotted)
        assertTrue(composed, "a page waits for no read")
        assertEquals(listOf(file.name), reads)
        assertEquals(told + 1, library.changes.value)
    }

    @Test
    fun `a try that comes while a listing reads the same file waits for it, and the pages are told once`() = bench {
        val file = dropLog()
        lock(file).use { listAndRead() }
        val told = library.changes.value
        reads.clear()
        val reading = CountDownLatch(1)
        val mayEnd = CountDownLatch(1)
        controller.logStore.onRead = {
            reads += it.name
            if (reads.size == 1) {
                reading.countDown()
                mayEnd.await(30, TimeUnit.SECONDS)
            }
        }
        var plotted = emptyList<String>()
        val plotter = thread { plotted = library.listCar(car)[0].orEmpty().map { it.name } }
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        val due = thread { at(2_000) }
        awaitBlockedOrDone(due)
        mayEnd.countDown()
        plotter.join(10_000)
        due.join(10_000)

        assertEquals(listOf(file.name), plotted)
        assertEquals(listOf(file.name), reads)
        assertEquals(told + 1, library.changes.value)
    }

    @Test
    fun `a log whose read failed under the detector is tried again, though it reads again at once`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val file = source.copyTo(File(project.revisionLogDir(car.id, 0).apply { mkdirs() }, "from the car.csv"))
        var asks = 0
        // The detector's words for a read that failed, with the file free again before anyone looks.
        val store = RevisionLogStore(project, timeNameForCar = { null }) { asked ->
            if (++asks == 1) LogFacts(kind = LogKind.UNKNOWN, reason = "could not be read: locked")
            else LogDetector.inspect(asked)
        }

        assertEquals(true, store.detect(store.listCarNow(car).unread))
        assertEquals(listOf(file), store.listCarNow(car).unreadable)
        assertEquals(listOf(file.name), store.list(car.id, 0).map { it.name })
    }

    @Test
    fun `a range lock that fails only the detector's read leaves no answer behind`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"), "only Windows keeps readers from a part of a file")
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val file = source.copyTo(File(project.revisionLogDir(car.id, 0).apply { mkdirs() }, "from the car.csv"))
        // The first 4096 bytes are what the detector reads before the rest.
        assertTrue(file.length() > 4096)
        var underLock: LogFacts? = null
        val store = RevisionLogStore(project, timeNameForCar = { null }) { asked ->
            if (underLock != null) return@RevisionLogStore LogDetector.inspect(asked)
            RandomAccessFile(asked, "rw").use { other ->
                val range = other.channel.lock(4096, Long.MAX_VALUE - 4096, false)
                try {
                    LogDetector.inspect(asked).also { underLock = it }
                } finally {
                    range.release()
                }
            }
        }

        assertEquals(emptyList(), store.list(car.id, 0).map { it.name })
        assertEquals(LogKind.UNKNOWN, underLock?.kind, "the lock did not fail the detector: ${underLock?.reason}")
        assertEquals(listOf(file.name), store.list(car.id, 0).map { it.name })
    }
}
