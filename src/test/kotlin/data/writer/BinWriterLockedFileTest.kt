package data.writer

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.project.draft.Drafts
import domain.math.map.Map3d
import support.FakeDraftProjects
import support.GlobalTestStateSnapshot
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Every BinWriter entry point refuses, before staging, a BIN that is R0 or a finished revision;
 * the draft BIN of the same car stays writable.
 */
class BinWriterLockedFileTest {
    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var root: File
    private lateinit var projects: FakeDraftProjects
    private lateinit var r0: File

    private fun table(name: String = "KFMIOP"): TableDefinition {
        val x = AxisDefinition("${name}_x", 0, 0x40, 2, 16, 1, 2, "%", "X", "X", emptyList())
        val y = AxisDefinition("${name}_y", 0, 0x60, 2, 16, 1, 2, "1/min", "X", "X", emptyList())
        val z = AxisDefinition(name, 0, 0x100, 4, 16, 2, 2, "%", "X", "X", emptyList())
        return TableDefinition(name, "test table", x, y, z)
    }

    private fun map(): Map3d = Map3d(
        arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0),
        arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0))
    )

    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).toList()

    @BeforeTest
    fun setUp() {
        snapshot = GlobalTestStateSnapshot.capture()
        EcuPlatformPreference.platform = EcuPlatform.ME7
        root = Files.createTempDirectory("locked_file_").toFile()
        val source = File(root, "source.bin").also { it.writeBytes(ByteArray(0x200)) }
        projects = FakeDraftProjects(File(root, "cars"))
        projects.addCar("car-a", source)
        Drafts.bind(projects)
        r0 = projects.revisions("car-a").single().binFile
        BinFilePreferences.setFile(r0)
    }

    @AfterTest
    fun tearDown() {
        Drafts.unbind()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }   // R0 is read-only: a read-only file is not deletable on Windows
        snapshot.restore()
    }

    @Test
    fun `write refuses R0 before staging and leaves its bytes`() {
        val before = sha(r0)
        val e = assertFailsWith<IllegalArgumentException> { BinWriter.write(r0, table(), map()) }
        assertContains(e.message!!, "Refusing to write 'KFMIOP': R0 is the stock BIN and is locked; MxT writes only into the draft.")
        assertEquals(before, sha(r0))
    }

    @Test
    fun `writeBatch refuses R0 before staging and leaves its bytes`() {
        val before = sha(r0)
        val e = assertFailsWith<IllegalArgumentException> {
            BinWriter.writeBatch(r0, listOf(table("KFMIOP") to map(), table("KFZW") to map()))
        }
        assertContains(e.message!!, "Refusing to write 'KFMIOP': R0 is the stock BIN and is locked")
        assertEquals(before, sha(r0))
    }

    @Test
    fun `a finished revision is refused and named`() {
        val car = projects.currentCar.value!!
        Drafts.create(car)
        Drafts.finish(car, "First")
        val r1 = projects.revisions("car-a").single { it.number == 1 }.binFile
        val before = sha(r1)
        val e = assertFailsWith<IllegalArgumentException> { BinWriter.write(r1, table(), map()) }
        assertContains(e.message!!, "Refusing to write 'KFMIOP': R1 is finished; MxT writes only into the draft.")
        assertEquals(before, sha(r1))
    }

    @Test
    fun `the open draft of the same car is writable`() {
        val car = projects.currentCar.value!!
        val draft = Drafts.create(car)
        BinWriter.write(draft.binFile, table(), map())
        assertTrue(draft.binFile.readBytes().any { it != 0.toByte() })
        assertTrue(r0.readBytes().all { it == 0.toByte() }, "R0 must stay all zero")
    }

    @Test
    fun `a BIN outside every car is not locked`() {
        val loose = File(root, "loose.bin").also { it.writeBytes(ByteArray(0x200)) }
        BinWriter.write(loose, table(), map())
        assertTrue(loose.readBytes().any { it != 0.toByte() })
    }

    @Test
    fun `a shared-axis batch is refused on R0 before staging`() {
        fun sharing(name: String, zAddr: Int): TableDefinition {
            val x = AxisDefinition("${name}_x", 0, 0x40, 2, 16, 1, 2, "%", "X", "X", emptyList())
            val y = AxisDefinition("${name}_y", 0, 0x60, 2, 16, 1, 2, "1/min", "X", "X", emptyList())
            val z = AxisDefinition(name, 0, zAddr, 4, 16, 2, 2, "%", "X", "X", emptyList())
            return TableDefinition(name, "test table", x, y, z)
        }
        // The primary moves the shared X breakpoints, so the sibling is resampled into the batch.
        val moved = Map3d(
            arrayOf(11.0, 21.0), arrayOf(1000.0, 2000.0),
            arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0))
        )
        val primary = sharing("KFZWOP", 0x100) to moved
        val sibling = sharing("KFMIOP", 0x140) to map()
        val batch = SharedAxisBatch.build(primary, listOf(sibling))
        assertEquals(2, batch.size, "the batch carries the shared-axis sibling")
        val before = sha(r0)
        val e = assertFailsWith<IllegalArgumentException> { BinWriter.writeBatch(r0, batch) }
        assertContains(e.message!!, "R0 is the stock BIN and is locked")
        assertEquals(before, sha(r0))
    }
}
