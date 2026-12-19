package ui.screens.projects

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import domain.port.QuickStartRefused
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * What an export may write, what a delete may report, and which log files may start a car: the user's own
 * files stay as they are, a failed removal is told, and a log with nothing to plot makes no car.
 */
class QuickCarSafetyTest {

    private val temps = mutableListOf<File>()
    private val me7Bin = File(System.getProperty("user.dir"), "example/me7/bin/8D0907551M-0002.bin")

    private fun tempDir(): File = Files.createTempDirectory("mxt-quick-safety").toFile().also { temps += it }

    @AfterTest
    fun cleanUp() {
        temps.forEach { dir -> dir.walkBottomUp().forEach { it.setWritable(true); it.delete() } }
        temps.clear()
    }

    private class Started(val controller: AppProjectController, val store: ProjectStore, val carId: String, val userBin: File)

    /** A quick car from a copy of the ME7 BIN in the user's own folder, with one byte of the draft edited. */
    private fun startedCar(): Started {
        val userBin = File(tempDir(), "my tune.bin").also { me7Bin.copyTo(it) }
        val store = ProjectStore(tempDir())
        val controller = AppProjectController(store)
        val car = controller.startCarFromBin(userBin, "my tune", EcuPlatform.ME7, CarDefinitions(), null, null)
        RandomAccessFile(File(store.carDir(car.id), "draft/R1.bin"), "rw").use { it.seek(0x12B1C); it.write(byteArrayOf(0x40, 0x51)) }
        return Started(controller, store, car.id, userBin)
    }

    @Test
    fun `an export never replaces the user's own BIN, by its path or through a link, after the draft was edited`() {
        val s = startedCar()
        try {
            val original = s.userBin.readBytes()
            val modified = s.userBin.lastModified()

            val refused = assertFailsWith<QuickStartRefused> { s.controller.exportRevisionBin(s.carId, 1, s.userBin) }
            assertTrue(refused.reason.contains("my tune.bin"), refused.reason)
            assertContentEquals(original, s.userBin.readBytes(), "the user's BIN is not replaced by the edited draft")
            assertEquals(modified, s.userBin.lastModified())

            val link = File(tempDir(), "shortcut.bin")
            val linked = runCatching { Files.createSymbolicLink(link.toPath(), s.userBin.toPath()) }.isSuccess
            if (linked) {
                assertFailsWith<QuickStartRefused> { s.controller.exportRevisionBin(s.carId, 1, link) }
                assertContentEquals(original, s.userBin.readBytes(), "a link to it is the same file")
                assertTrue(Files.isSymbolicLink(link.toPath()))
            }

            val copy = File(tempDir(), "edited.bin")
            s.controller.exportRevisionBin(s.carId, 1, copy)
            assertContentEquals(File(s.store.carDir(s.carId), "draft/R1.bin").readBytes(), copy.readBytes())
            assertEquals(0x40.toByte(), copy.readBytes()[0x12B1C], "the export carries the edit")
        } finally {
            s.controller.close()
        }
    }

    @Test
    fun `an export keeps a file named like its staging copy, and does not write through a link at that name`() {
        val s = startedCar()
        try {
            val dir = tempDir()
            val target = File(dir, "tune.bin")
            val sibling = File(dir, "tune.bin.tmp").apply { writeText("the user's notes") }
            s.controller.exportRevisionBin(s.carId, 1, target)
            assertEquals("the user's notes", sibling.readText(), "a file of the user's, next to the target, survives")
            assertContentEquals(File(s.store.carDir(s.carId), "draft/R1.bin").readBytes(), target.readBytes())
            assertEquals(listOf("tune.bin", "tune.bin.tmp"), dir.list()!!.sorted(), "no staging file is left")

            // A link at the old staging name, pointing at the draft itself, is not written through either.
            val other = tempDir()
            val draft = File(s.store.carDir(s.carId), "draft/R1.bin")
            val draftBytes = draft.readBytes()
            val trap = File(other, "second.bin.tmp")
            val linked = runCatching { Files.createSymbolicLink(trap.toPath(), draft.toPath()) }.isSuccess
            assumeTrue(linked, "this file system has no symbolic links")
            s.controller.exportRevisionBin(s.carId, 1, File(other, "second.bin"))
            assertContentEquals(draftBytes, draft.readBytes(), "the draft is untouched")
            assertContentEquals(draftBytes, File(other, "second.bin").readBytes())
            assertTrue(Files.isSymbolicLink(trap.toPath()))
        } finally {
            s.controller.close()
        }
    }

    @Test
    fun `a delete that cannot remove the folder says so and leaves the car whole and listed`() {
        val s = startedCar()
        try {
            val carsDir = File(s.store.root, "cars")
            val carDir = s.store.carDir(s.carId)
            val r0 = s.store.revisionBin(s.carId, 0)
            val before = r0.readBytes()
            val draftBin = File(carDir, "draft/R1.bin")
            val editedDraft = draftBin.readBytes()
            assertEquals(0x40.toByte(), editedDraft[0x12B1C], "the draft carries an edit to lose")
            carsDir.setWritable(false)
            assumeTrue(!carsDir.canWrite(), "this file system lets a read-only folder be changed (running as root?)")
            try {
                assertFailsWith<java.io.IOException> { s.controller.deleteCar(s.carId) }
                assertEquals(listOf(s.carId), s.store.cars.value.map { it.id }, "still listed: it is still there")
                assertTrue(File(carDir, "car.json").isFile)
                assertContentEquals(before, r0.readBytes())
                assertTrue(draftBin.isFile, "the draft is still there")
                assertContentEquals(editedDraft, draftBin.readBytes(), "and so are the user's edits to it")
                assertEquals(listOf(s.carId), ProjectStore(s.store.root).cars.value.map { it.id }, "and a reload agrees")
            } finally {
                carsDir.setWritable(true)
            }
            s.controller.deleteCar(s.carId)
            assertFalse(carDir.exists())
            assertTrue(s.store.cars.value.isEmpty())
            assertTrue(File(s.store.root, "trash").listFiles().orEmpty().isEmpty(), "nothing is left of it")
        } finally {
            s.controller.close()
        }
    }

    @Test
    fun `an export never replaces the original BIN of another car in the store`() {
        val s = startedCar()
        try {
            val second = File(tempDir(), "other tune.bin").also { me7Bin.copyTo(it) }
            s.controller.startCarFromBin(second, "other tune", EcuPlatform.ME7, CarDefinitions(), null, null)
            val original = second.readBytes()
            val modified = second.lastModified()

            val refused = assertFailsWith<QuickStartRefused> { s.controller.exportRevisionBin(s.carId, 1, second) }
            assertTrue(refused.reason.contains("other tune.bin"), refused.reason)
            assertContentEquals(original, second.readBytes(), "the other car's original is not replaced by this car's edited draft")
            assertEquals(modified, second.lastModified())
        } finally {
            s.controller.close()
        }
    }

    @Test
    fun `clearing the trash never follows a link out of it`() {
        val root = tempDir()
        val outside = tempDir()
        val note = File(outside, "note").apply { writeText("the user's file") }
        val trash = File(root, "trash").apply { mkdirs() }
        val linked = runCatching { Files.createSymbolicLink(File(trash, "stray").toPath(), outside.toPath()) }.isSuccess
        assumeTrue(linked, "this file system has no symbolic links")
        File(trash, "leftover/inner").apply { parentFile.mkdirs(); writeText("old car") }

        ProjectStore(root)

        assertEquals("the user's file", note.readText(), "a file behind a link in the trash is not ours to delete")
        assertTrue(outside.isDirectory)
        assertTrue(trash.listFiles().orEmpty().isEmpty(), "the link and the leftovers are gone")
    }

    @Test
    fun `a log with only a banner, or no samples, is refused before any car is made`() {
        val storeRoot = tempDir()
        val controller = AppProjectController(ProjectStore(storeRoot))
        try {
            val banner = File(tempDir(), "truncated.csv").apply { writeText("; MxT Logger Export\n") }
            val noRows = File(tempDir(), "header-only.csv").apply { writeText("; MxT Logger Export\nTime,RPM\n") }
            for (file in listOf(banner, noRows)) {
                val guess = controller.inspectLog(file)
                assertTrue(guess.candidates.isEmpty(), "${file.name}: no family is offered for a log with nothing in it")
                val refused = assertFailsWith<QuickStartRefused> { controller.startCarFromLog(file, file.nameWithoutExtension, EcuPlatform.ME7) }
                assertTrue(refused.reason.contains("nothing to plot"), refused.reason)
            }
            assertEquals(0, File(storeRoot, "cars").listFiles().orEmpty().size)
            assertFalse(File(storeRoot, "customers/unfiled.json").exists(), "nothing was written")
        } finally {
            controller.close()
        }
    }
}
