package data.logs

import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.model.EcuPlatform
import data.parser.me7log.SetpointSource
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import domain.port.CarLogLibraryRepository
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.UnreadableFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RevisionLogStoreTest {
    @TempDir
    lateinit var root: File

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val source = File("example/me7/logs/me7/me7logger.csv")

    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    private fun newCar(project: ProjectStore, family: EcuPlatform = EcuPlatform.ME7): Car {
        val customer = project.addCustomer("You")
        return project.createCar(customer.id, "Test car", family, bin, CarDefinitions(), null, null)
    }

    @Test
    fun `a DS1 log already indexed before milliseconds were recognized shows seconds on reopen`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project, EcuPlatform.MED17)
        val directory = project.revisionLogDir(car.id, 0).apply { mkdirs() }
        val file = File(directory, "old.csv").apply {
            writeText(buildString {
                appendLine("DS1 firmware:1.0,V,E,Modified,Last flash:/a.bin")
                appendLine("Time(s),Engine speed(nmot_w) (1/min)")
                repeat(600) { appendLine("${it * 10},3000") }
            })
        }
        File(directory, "logs.json").writeText("""
            {"schemaVersion":1,"entries":[{"fileName":"old.csv","origin":"IMPORTED",
             "originalName":"before.csv","addedAt":"2026-12-01T14:00:00Z","sha256":"${sha(file)}",
             "facts":{"kind":"DS1_CSV","durationSeconds":5990.0,"rows":600}}]}
        """.trimIndent())
        val reopened = RevisionLogStore(project, timeNameForCar = { null }).list(car.id, 0).single()
        assertEquals(5.99, checkNotNull(reopened.facts.durationSeconds), 1e-9)
        assertEquals("before.csv", reopened.originalName)
        assertEquals("2026-12-01T14:00:00Z", reopened.addedAt)
    }

    @Test
    fun `an import copies the bytes, leaves the source alone and records the log`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val before = sha(source)
        val modified = source.lastModified()
        val store = RevisionLogStore(project, timeNameForCar = { null })

        val result = store.importOne(car, 0, source)

        val imported = assertIs<ImportResult.Imported>(result)
        assertEquals(before, sha(imported.log.file))
        assertEquals(project.revisionLogDir(car.id, 0), imported.log.file.parentFile)
        assertEquals(before, sha(source))
        assertEquals(modified, source.lastModified())
        val listed = store.list(car.id, 0)
        assertEquals(listOf("me7logger.csv"), listed.map { it.name })
        assertEquals(LogOrigin.IMPORTED, listed.single().origin)
        assertEquals("8D0907551M", listed.single().facts.partNumber)
    }

    @Test
    fun `the same bytes again are already in the revision and are not copied`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val store = RevisionLogStore(project, timeNameForCar = { null })
        store.importOne(car, 0, source)
        val copy = File(root, "elsewhere/renamed.csv").apply { parentFile.mkdirs(); writeBytes(source.readBytes()) }

        val again = store.importOne(car, 0, copy)

        val already = assertIs<ImportResult.AlreadyIn>(again)
        assertEquals(0, already.revision)
        assertEquals(1, project.revisionLogDir(car.id, 0).listFiles()!!.count { it.name != RevisionLogStore.INDEX })
        assertTrue(again.summary(0).contains("already in Rev. 0"))
    }

    @Test
    fun `a log named like the store's own files is kept under another name and stays a readable log`() {
        for (reserved in listOf(RevisionLogStore.INDEX, "LOGS.JSON", "keep.csv.tmp", ".hidden.csv")) {
            val project = ProjectStore(File(root, "p-" + reserved.filter { it.isLetterOrDigit() }))
            val car = newCar(project)
            val store = RevisionLogStore(project, timeNameForCar = { null })
            val named = File(root, "named-" + reserved.filter { it.isLetterOrDigit() } + "/" + reserved)
                .apply { parentFile.mkdirs(); writeBytes(source.readBytes()) }

            val result = store.importOne(car, 0, named)

            val imported = assertIs<ImportResult.Imported>(result, reserved)
            assertEquals(sha(source), sha(imported.log.file), "$reserved: the log's bytes are on disk")
            assertTrue(imported.log.name != reserved && !imported.log.name.equals(RevisionLogStore.INDEX, ignoreCase = true), imported.log.name)
            // The log is still listed after the index has been written, and again by a fresh store.
            assertEquals(listOf(imported.log.name), store.list(car.id, 0).map { it.name }, reserved)
            assertEquals(listOf(imported.log.name), RevisionLogStore(project, timeNameForCar = { null }).list(car.id, 0).map { it.name }, reserved)
            assertEquals(sha(source), sha(store.list(car.id, 0).single().file), reserved)
        }
    }

    @Test
    fun `a same name with different bytes is kept as a second file, never overwritten`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val store = RevisionLogStore(project, timeNameForCar = { null })
        store.importOne(car, 0, source)
        val other = File(root, "other/me7logger.csv").apply {
            parentFile.mkdirs()
            writeBytes(source.readBytes() + "\n".toByteArray())
        }

        val result = assertIs<ImportResult.Imported>(store.importOne(car, 0, other))

        assertEquals("me7logger (2).csv", result.log.name)
        assertEquals(sha(source), sha(File(project.revisionLogDir(car.id, 0), "me7logger.csv")))
        assertEquals(2, store.list(car.id, 0).size)
    }

    @Test
    fun `a duplicate in another revision of the car is found`() {
        val project = ProjectStore(File(root, "p"))
        val car0 = newCar(project)
        project.importRevision(car0.id, bin, "Second", null, onTheCar = true)
        val car = project.cars.value.single { it.id == car0.id }
        val store = RevisionLogStore(project, timeNameForCar = { null })
        store.importOne(car, 0, source)

        val result = assertIs<ImportResult.AlreadyIn>(store.importOne(car, 1, source))

        assertEquals(0, result.revision)
        assertEquals(0, store.count(car.id, 1))
    }

    @Test
    fun `a new store over the same folders lists the same logs`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        RevisionLogStore(project, timeNameForCar = { null }).importOne(car, 0, source)
        val first = RevisionLogStore(project, timeNameForCar = { null }).list(car.id, 0)

        val second = RevisionLogStore(ProjectStore(File(root, "p")), timeNameForCar = { null }).list(car.id, 0)

        assertEquals(first, second)
        assertEquals(1, second.size)
    }

    @Test
    fun `a refused file copies nothing`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val store = RevisionLogStore(project, timeNameForCar = { null })
        val ds1 = File(root, "2025-01-21_16.24.32_log.csv")
        ds1.writeText("DS1 firmware:1,V,E,Modified,Last flash:/a.bin\nTime(s),x(-)\n1,2\n")

        val result = assertIs<ImportResult.Refused>(store.importOne(car, 0, ds1))

        assertTrue("Dyno Spectrum DS1" in result.reason)
        assertEquals(0, project.revisionLogDir(car.id, 0).listFiles()!!.size)
    }

    @Test
    fun `a folder that cannot be written fails with a reason and leaves no file`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        // A regular file where the log folder should be: nothing can be created inside it on any OS or user.
        val dir = project.revisionLogDir(car.id, 0)
        dir.deleteRecursively()
        assertTrue(dir.createNewFile(), "the blocker is in place")
        val siblings = dir.parentFile.list()!!.toSet()

        val result = RevisionLogStore(project, timeNameForCar = { null }).importOne(car, 0, source)

        val failed = assertIs<ImportResult.Failed>(result)
        assertTrue(failed.reason.isNotBlank(), "a reason is given")
        assertTrue(dir.isFile && dir.length() == 0L, "the blocker is untouched")
        assertEquals(siblings, dir.parentFile.list()!!.toSet(), "no partial or index file")
    }

    @Test
    fun `a recording is stored as a log of the revision with the session's start`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val store = RevisionLogStore(project, timeNameForCar = { null })
        val session = LogSession(
            variables = listOf(LogVariable("TimeStamp", "TIME", "sec.ms", 0), LogVariable("nmot_w", "EngineSpeed", "1/min", 1)),
            samples = mutableListOf(LogSample(0.0, doubleArrayOf(0.0, 2400.0)), LogSample(0.5, doubleArrayOf(0.5, 2500.0))),
            startTime = java.time.LocalDateTime.of(2024, 3, 2, 10, 0, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),
        )

        val result = assertIs<ImportResult.Imported>(store.saveRecording(car, 0, session, "recording.csv"))

        assertEquals(LogOrigin.RECORDED, result.log.origin)
        assertEquals(LogKind.MXT_LOGGER_CSV, result.log.facts.kind)
        assertEquals("2024-03-02T10:00:00", result.log.facts.startedAt)
        assertEquals(2, result.log.facts.rows)
        assertFalse(project.revisionLogDir(car.id, 0).listFiles()!!.any { it.name.endsWith(".tmp") })
    }

    @Test
    fun `importing an ME7Logger CSV copies its companion ecu file and hides ecu files from log listings`() {
        val project = ProjectStore(File(root, "p-ecu"))
        val car = newCar(project)
        val store = RevisionLogStore(project, timeNameForCar = { null })
        val srcDir = File(root, "me7-src").apply { mkdirs() }
        val ecuFile = File(srcDir, "custom_5120.ecu").apply {
            writeText(
                "; Custom ECU definition\n" +
                    "plsol, {BoostPressureDesired}, 0x00F9A4, 1, 0x0000, {hPa}, 0, 0, 20.0, 0, {}\n"
            )
        }
        val csvFile = File(srcDir, "pull_with_ecu.csv").apply {
            writeText(
                "###################################################################################\n" +
                    "Logfile created by ME7-Logger v1.20\n" +
                    "Used EcuDefinition file: custom_5120.ecu\n" +
                    "PartNumber = 8D0907551M\n" +
                    "Log started at: 22.07.2018 13:10:00.000\n" +
                    "TIME, nmot, wdkba, ldtvm, pvdks_w, pus_w, plsol\n" +
                    "sec.ms, 1/min, %, %, hPa, hPa, hPa\n" +
                    "0.0, 3000, 99.0, 60.0, 2200, 1000, 2200\n"
            )
        }

        val imported = assertIs<ImportResult.Imported>(store.importOne(car, 0, csvFile))
        val copiedEcu = File(project.revisionLogDir(car.id, 0), "custom_5120.ecu")
        assertTrue(copiedEcu.isFile, "companion .ecu should be copied beside the imported log")
        assertEquals(sha(ecuFile), sha(copiedEcu))
        assertEquals(listOf("pull_with_ecu.csv"), store.list(car.id, 0).map { it.name }, ".ecu files must not appear as logs")
        assertEquals(20.0, SetpointSource.definitionFactor(imported.log.file.parentFile, "custom_5120.ecu", "plsol"))
    }

    @Test
    fun `moveToRevision moves bytes and metadata, remaps tool log choices, and preserves source on target failure`() {
        val project = ProjectStore(File(root, "p-move"))
        val car0 = newCar(project)
        project.importRevision(car0.id, bin, "Second", null, onTheCar = false)
        val car = project.cars.value.single { it.id == car0.id }
        val controller = AppProjectController(project)
        val repo = StoreCarLogLibraryRepository(controller)
        try {
            val imported = assertIs<ImportResult.Imported>(repo.import(car, 0, listOf(source)).single())
            val originalSha = imported.log.sha256
            val originalAddedAt = imported.log.addedAt
            val picked = setOf(imported.log.id)
            repo.setChoice(car.id, "ldrpid", CarLogLibraryRepository.ToolLogChoice(0, picked, autoImportedIds = picked))

            val moved = repo.moveToRevision(car, imported.log.id, 1)
            assertEquals("R1/${imported.log.name}", moved.id)
            assertEquals(1, moved.revision)
            assertEquals(originalSha, moved.sha256)
            assertEquals(originalSha, sha(moved.file))
            assertEquals(originalAddedAt, moved.addedAt)
            assertEquals(0, repo.count(car.id, 0))
            assertEquals(1, repo.count(car.id, 1))
            assertEquals(setOf(moved.id), repo.getChoice(car.id, "ldrpid")?.ids)
            assertEquals(setOf(moved.id), repo.getChoice(car.id, "ldrpid")?.autoImportedIds)

            // A copy left by an interrupted move preserves an explicit pick that already names the destination.
            val r0LogDir = project.revisionLogDir(car.id, 0).apply { mkdirs() }
            moved.file.copyTo(File(r0LogDir, moved.name))
            val duplicate = repo.list(car.id, 0).single()
            repo.setChoice(car.id, "ldrpid", CarLogLibraryRepository.ToolLogChoice(
                0, setOf(duplicate.id, moved.id), autoImportedIds = setOf(duplicate.id),
            ))
            assertEquals(moved.id, repo.moveToRevision(car, duplicate.id, 1).id)
            assertEquals(setOf(moved.id), repo.getChoice(car.id, "ldrpid")?.ids)
            assertEquals(emptySet<String>(), repo.getChoice(car.id, "ldrpid")?.autoImportedIds)

            // Rollback safety: block destination R0 log folder with a regular file; move back fails and leaves R1 intact.
            val r0Dir = project.revisionLogDir(car.id, 0)
            r0Dir.deleteRecursively()
            assertTrue(r0Dir.createNewFile())
            assertFailsWith<Exception> { repo.moveToRevision(car, moved.id, 0) }
            assertEquals(1, repo.count(car.id, 1))
            assertTrue(moved.file.isFile)
        } finally {
            repo.close()
            controller.close()
        }
    }

    @Test
    fun `a move that stopped after the copy is finished by moving again, without a second file`() {
        val project = ProjectStore(File(root, "p-half"))
        val car0 = newCar(project)
        project.importRevision(car0.id, bin, "Second", null, onTheCar = false)
        val car = project.cars.value.single { it.id == car0.id }
        val store = RevisionLogStore(project, timeNameForCar = { null })
        val log = assertIs<ImportResult.Imported>(store.importOne(car, 0, source)).log
        // The copy reached Rev. 1; the original was never removed.
        log.file.copyTo(File(project.revisionLogDir(car.id, 1), log.name))

        val moved = store.moveToRevision(car, log.id, 1)

        assertEquals(listOf(log.name), store.list(car.id, 1).map { it.name })
        assertEquals(emptyList(), store.list(car.id, 0))
        assertEquals(log.sha256, sha(moved.file))
        assertEquals(LogOrigin.IMPORTED, store.list(car.id, 1).single().origin)
    }

    /** A car whose move of [log] from Rev. 0 to Rev. 1 stopped after [copy] and its index entry were written. */
    private class HalfMoved(val car: Car, val store: RevisionLogStore, val log: StoredLog, val copy: File)

    private fun halfMoved(folder: String): HalfMoved {
        val project = ProjectStore(File(root, folder))
        val car0 = newCar(project)
        project.importRevision(car0.id, bin, "Second", null, onTheCar = false)
        val car = project.cars.value.single { it.id == car0.id }
        val store = RevisionLogStore(project, timeNameForCar = { null })
        val log = assertIs<ImportResult.Imported>(store.importOne(car, 0, source)).log
        val copy = log.file.copyTo(File(project.revisionLogDir(car.id, 1), log.name))
        File(log.file.parentFile, RevisionLogStore.INDEX).copyTo(File(copy.parentFile, RevisionLogStore.INDEX))
        return HalfMoved(car, store, log, copy)
    }

    private fun otherBytesOfTheSameLength(file: File): ByteArray {
        val bytes = file.readBytes()
        val last = bytes.indexOfLast { it.toInt().toChar().isDigit() }
        bytes[last] = if (bytes[last] == '1'.code.toByte()) '2'.code.toByte() else '1'.code.toByte()
        return bytes
    }

    private fun assertRetryKeepsTheOriginalBytes(half: HalfMoved, damaged: ByteArray) {
        half.copy.writeBytes(damaged)

        val moved = half.store.moveToRevision(half.car, half.log.id, 1)

        assertEquals(half.log.sha256, sha(moved.file), "retry lost the only intact revision copy")
        assertTrue(moved.file != half.copy, "the damaged file is not the moved log")
        assertTrue(half.copy.readBytes().contentEquals(damaged), "the damaged file is left as it is")
        assertEquals(
            listOf(moved.name),
            half.store.list(half.car.id, 1).filter { it.sha256 == half.log.sha256 }.map { it.name },
        )
        assertEquals(emptyList(), half.store.list(half.car.id, 0))
    }

    @Test
    fun `retrying a move does not take a truncated copy for the log`() {
        assertRetryKeepsTheOriginalBytes(halfMoved("p-truncated"), ByteArray(0))
    }

    @Test
    fun `retrying a move does not take a copy of the same length with other bytes for the log`() {
        val half = halfMoved("p-altered")
        assertRetryKeepsTheOriginalBytes(half, otherBytesOfTheSameLength(half.log.file))
    }

    @Test
    fun `after a retry past a damaged copy, importing the original again finds the good log`() {
        val half = halfMoved("p-reimport")
        half.copy.writeBytes(ByteArray(0))
        half.store.moveToRevision(half.car, half.log.id, 1)

        val again = assertIs<ImportResult.AlreadyIn>(half.store.importOne(half.car, 0, source))

        assertEquals(1, again.revision)
        assertEquals(sha(source), sha(again.log.file))
    }

    @Test
    fun `retrying a move does not take a copy that cannot be read for the log`() {
        val half = halfMoved("p-copy-unreadable")
        UnreadableFile.make(half.copy).use { held ->
            assumeFalse(held.skipped, "this user can read any file")

            val moved = half.store.moveToRevision(half.car, half.log.id, 1)

            assertTrue(moved.file != half.copy)
            assertEquals(half.log.sha256, sha(moved.file))
        }
    }

    @Test
    fun `a move whose original cannot be read changes nothing`() {
        val half = halfMoved("p-source-unreadable")
        val indexes = listOf(half.log.file, half.copy).map { File(it.parentFile, RevisionLogStore.INDEX) }
        val before = indexes.map { it.readText() }
        UnreadableFile.make(half.log.file).use { held ->
            assumeFalse(held.skipped, "this user can read any file")

            assertFailsWith<IOException> { half.store.moveToRevision(half.car, half.log.id, 1) }

            assertTrue(half.log.file.isFile)
            assertEquals(before, indexes.map { it.readText() })
        }
        assertEquals(half.log.sha256, sha(half.log.file))
    }

    @Test
    fun `a copy damaged while the move is being recorded leaves the original where it was`() {
        val half = halfMoved("p-damaged-late")
        val targetIndex = File(half.copy.parentFile, RevisionLogStore.INDEX)
        val mover = ProjectStore.atomicMover
        try {
            ProjectStore.atomicMover = { from, to ->
                mover(from, to)
                if (to.toFile() == targetIndex) half.copy.writeBytes(ByteArray(0))
            }

            assertFailsWith<IOException> { half.store.moveToRevision(half.car, half.log.id, 1) }
        } finally {
            ProjectStore.atomicMover = mover
        }
        assertEquals(half.log.sha256, sha(half.log.file))
        assertEquals(listOf(half.log.id), half.store.list(half.car.id, 0).map { it.id })
        assertEquals(emptyList(), half.store.list(half.car.id, 1), "the damaged file is not listed as the log")
    }

    @Test
    fun `analysisSnapshot is non-blocking, bumps changes when io finishes, and parses unchanged files once`() {
        val project = ProjectStore(File(root, "p-analyze"))
        val car = newCar(project)
        val controller = AppProjectController(project)
        val scheduler = TestCoroutineScheduler()
        val ioDispatcher = StandardTestDispatcher(scheduler)
        val testDispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = ioDispatcher
            override val io: CoroutineDispatcher = ioDispatcher
            override val default: CoroutineDispatcher = ioDispatcher
        }
        val parseCount = AtomicInteger(0)
        val analyzer = RevisionLogAnalyzer(
            fileAnalyzer = { file, kind, headers, hack ->
                parseCount.incrementAndGet()
                BoostAgreement.extractLogBoost(file, kind, headers, hack)
            },
        )
        val repo = StoreCarLogLibraryRepository(controller, dispatchers = testDispatchers, analyzer = analyzer)
        try {
            val imported = assertIs<ImportResult.Imported>(repo.import(car, 0, listOf(source)).single())
            val tickBefore = repo.changes.value

            // Initial call returns immediately without executing any file parse on the caller thread.
            val initial = repo.analysisSnapshot(car)
            assertFalse(initial.ready)
            assertEquals(0, parseCount.get(), "caller thread must never parse CSVs synchronously")

            // Advance background io dispatcher: file parses once and bumps changes.
            scheduler.advanceUntilIdle()
            assertEquals(1, parseCount.get())
            assertTrue(repo.changes.value > tickBefore)

            // Repeated calls on unchanged files return ready=true with zero re-parses.
            val ready1 = repo.analysisSnapshot(car)
            val ready2 = repo.analysisSnapshot(car)
            assertTrue(ready1.ready)
            assertTrue(ready2.ready)
            assertTrue(imported.log.id in ready1.boostCells)
            scheduler.advanceUntilIdle()
            assertEquals(1, parseCount.get(), "unchanged files must not be re-parsed")
        } finally {
            repo.close()
            controller.close()
        }
    }

    @Test
    fun `a log and a BIN that cannot be read end as no data, once, and nothing stays pending`() {
        val project = ProjectStore(File(root, "p-unreadable"))
        val car0 = newCar(project)
        project.importRevision(car0.id, bin, "Second", null, onTheCar = false)
        val car = project.cars.value.single { it.id == car0.id }
        val controller = AppProjectController(project)
        val immediate = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = Dispatchers.Unconfined
            override val default: CoroutineDispatcher = Dispatchers.Unconfined
        }
        val parses = AtomicInteger(0)
        val analyzer = RevisionLogAnalyzer(
            fileAnalyzer = { file, kind, headers, hack ->
                parses.incrementAndGet()
                if (file.name.startsWith("broken")) throw java.io.IOException("cannot read")
                BoostAgreement.extractLogBoost(file, kind, headers, hack)
            },
        )
        val repo = StoreCarLogLibraryRepository(controller, dispatchers = immediate, analyzer = analyzer)
        try {
            val broken = File(root, "broken.csv").apply { writeText(source.readText() + "\n") }
            val bad = assertIs<ImportResult.Imported>(repo.import(car, 0, listOf(broken)).single()).log
            val good = assertIs<ImportResult.Imported>(repo.import(car, 1, listOf(source)).single()).log

            repo.analysisSnapshot(car)
            val first = repo.analysisSnapshot(car)
            val again = repo.analysisSnapshot(car)

            assertTrue(first.ready && again.ready)
            assertEquals(emptyMap(), first.boostCells.getValue(bad.id))
            assertTrue(good.id in first.boostCells)
            assertEquals(2, parses.get())
        } finally {
            repo.close()
            controller.close()
        }
    }
}
