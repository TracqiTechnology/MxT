package data.writer

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.DraftCar
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import support.TestCarFixture
import java.io.File
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every store-backed BinWriteGateway entry point refuses, before staging, a BIN that is R0 or a
 * finished revision; the draft BIN of the same car stays writable.
 */
class BinWriterLockedFileTest {
    private lateinit var fixture: TestCarFixture
    private lateinit var opened: TestCarFixture.OpenedCar
    private lateinit var draftCar: DraftCar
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
        fixture = TestCarFixture.unconfined()
        val source = File(fixture.root, "source.bin").also { it.writeBytes(ByteArray(0x200)) }
        opened = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = source,
            openDraft = false,
            awaitParse = false,
        )
        r0 = requireNotNull(opened.r0Bin) { "Expected R0 BIN to be created" }
        draftCar = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `write refuses R0 before staging and leaves its bytes`() {
        val before = sha(r0)
        val e = assertFailsWith<IllegalStateException> {
            fixture.binWriter.writeBatchToFile(r0, listOf(table() to map()))
        }
        assertContains(e.message!!, "Rev. 0 is the stock BIN and is locked; MxT writes only into the draft.")
        assertEquals(before, sha(r0))
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(table(), map()))
        val draft = assertNotNull(fixture.drafts.draftOf(draftCar))
        assertEquals(1, draft.number)
        assertEquals(0, draft.parent)
        assertContentEquals(byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0), draft.binFile.readBytes().copyOfRange(0x100, 0x108))
        assertEquals(before, sha(r0))
    }

    @Test
    fun `writeBatch refuses R0 before staging and leaves its bytes`() {
        val before = sha(r0)
        val e = assertFailsWith<IllegalStateException> {
            fixture.binWriter.writeBatchToFile(r0, listOf(table("KFMIOP") to map(), table("KFZW") to map()))
        }
        assertContains(e.message!!, "Rev. 0 is the stock BIN and is locked")
        assertEquals(before, sha(r0))
    }

    @Test
    fun `a finished revision is refused and named`() {
        fixture.drafts.create(draftCar)
        fixture.drafts.finish(draftCar, "First")
        val r1 = fixture.store.revisionBin(opened.car.id, 1)
        val before = sha(r1)
        val e = assertFailsWith<IllegalStateException> {
            fixture.binWriter.writeBatchToFile(r1, listOf(table() to map()))
        }
        assertContains(e.message!!, "Rev. 1 is finished; MxT writes only into the draft.")
        assertEquals(before, sha(r1))
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(table(), map()))
        val draft = assertNotNull(fixture.drafts.draftOf(draftCar))
        assertEquals(2, draft.number)
        assertEquals(1, draft.parent)
        assertContentEquals(byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0), draft.binFile.readBytes().copyOfRange(0x100, 0x108))
        assertEquals(before, sha(r1))
    }

    @Test
    fun `the open draft of the same car is writable`() {
        val draft = fixture.openDraft(awaitParse = false)
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(table(), map()))
        assertTrue(draft.binFile.readBytes().any { it != 0.toByte() })
        assertTrue(r0.readBytes().all { it == 0.toByte() }, "R0 must stay all zero")
    }

    @Test
    fun `a BIN outside every car is not locked`() {
        val loose = File(fixture.root, "loose.bin").also { it.writeBytes(ByteArray(0x200)) }
        fixture.binWriter.writeBatchToFile(loose, listOf(table() to map()))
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
        val e = assertFailsWith<IllegalStateException> { fixture.binWriter.writeBatchToFile(r0, batch) }
        assertContains(e.message!!, "Rev. 0 is the stock BIN and is locked")
        assertEquals(before, sha(r0))
    }
}
