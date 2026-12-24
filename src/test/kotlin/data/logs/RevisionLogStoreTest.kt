package data.logs

import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertEquals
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
    fun `an import copies the bytes, leaves the source alone and records the log`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val before = sha(source)
        val modified = source.lastModified()
        val store = RevisionLogStore(project)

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
        val store = RevisionLogStore(project)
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
            val store = RevisionLogStore(project)
            val named = File(root, "named-" + reserved.filter { it.isLetterOrDigit() } + "/" + reserved)
                .apply { parentFile.mkdirs(); writeBytes(source.readBytes()) }

            val result = store.importOne(car, 0, named)

            val imported = assertIs<ImportResult.Imported>(result, reserved)
            assertEquals(sha(source), sha(imported.log.file), "$reserved: the log's bytes are on disk")
            assertTrue(imported.log.name != reserved && !imported.log.name.equals(RevisionLogStore.INDEX, ignoreCase = true), imported.log.name)
            // The log is still listed after the index has been written, and again by a fresh store.
            assertEquals(listOf(imported.log.name), store.list(car.id, 0).map { it.name }, reserved)
            assertEquals(listOf(imported.log.name), RevisionLogStore(project).list(car.id, 0).map { it.name }, reserved)
            assertEquals(sha(source), sha(store.list(car.id, 0).single().file), reserved)
        }
    }

    @Test
    fun `a same name with different bytes is kept as a second file, never overwritten`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val store = RevisionLogStore(project)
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
        val store = RevisionLogStore(project)
        store.importOne(car, 0, source)

        val result = assertIs<ImportResult.AlreadyIn>(store.importOne(car, 1, source))

        assertEquals(0, result.revision)
        assertEquals(0, store.count(car.id, 1))
    }

    @Test
    fun `a new store over the same folders lists the same logs`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        RevisionLogStore(project).importOne(car, 0, source)
        val first = RevisionLogStore(project).list(car.id, 0)

        val second = RevisionLogStore(ProjectStore(File(root, "p"))).list(car.id, 0)

        assertEquals(first, second)
        assertEquals(1, second.size)
    }

    @Test
    fun `a refused file copies nothing`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val store = RevisionLogStore(project)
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

        val result = RevisionLogStore(project).importOne(car, 0, source)

        val failed = assertIs<ImportResult.Failed>(result)
        assertTrue(failed.reason.isNotBlank(), "a reason is given")
        assertTrue(dir.isFile && dir.length() == 0L, "the blocker is untouched")
        assertEquals(siblings, dir.parentFile.list()!!.toSet(), "no partial or index file")
    }

    @Test
    fun `a recording is stored as a log of the revision with the session's start`() {
        val project = ProjectStore(File(root, "p"))
        val car = newCar(project)
        val store = RevisionLogStore(project)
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
}
