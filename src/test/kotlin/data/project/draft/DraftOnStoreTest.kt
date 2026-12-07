package data.project.draft

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.CurrentProject
import data.project.ProjectStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * The draft on the app's real project store. The store makes R0 read-only; a draft made from it
 * must still be a file the writer can replace, or no write could ever land.
 */
class DraftOnStoreTest {

    private lateinit var root: File
    private lateinit var car: DraftCar

    @BeforeEach
    fun openCar() {
        root = Files.createTempDirectory("draft_on_store_").toFile()
        val store = ProjectStore(root)
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        val created = store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(), profileName = null, partNumber = null,
        )
        CurrentProject.openCar(created.id)
        car = DraftCar(created.id, store.carDir(created.id))
    }

    @AfterEach
    fun close() {
        CurrentProject.resetForTesting()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    @Test
    fun `a draft made from the read-only R0 can be written, and R0 keeps its bytes`() {
        val r0 = CurrentProject.store.value.revisionBin(car.id, 0)
        assertTrue(!r0.canWrite(), "the store keeps R0 read-only")
        val r0Bytes = r0.readBytes()

        val draft = Drafts.create(car)
        assertTrue(draft.binFile.canWrite(), "the draft's BIN must be writable")

        val written = byteArrayOf(0x40, 0x51)
        java.io.RandomAccessFile(draft.binFile, "rw").use { it.seek(0x10); it.write(written) }
        assertContentEquals(written, draft.binFile.readBytes().copyOfRange(0x10, 0x12), "the bytes land in the draft")
        assertContentEquals(r0Bytes, r0.readBytes(), "R0 is untouched")
    }
}
