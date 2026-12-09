package data.project

import data.model.EcuPlatform
import data.preferences.xdf.XdfFilePreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.awt.EventQueue
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * #249: a capture that read the preferences earlier must not overwrite a newer one. The store's lock only
 * forces the interleaving: the AWT thread's capture has read the old XDF and waits for the store, the Setup
 * change is captured meanwhile, and then the AWT capture reaches the store.
 */
class CaptureOrderTest {

    private lateinit var root: File
    private lateinit var store: ProjectStore
    private lateinit var carId: String
    private lateinit var storedBefore: File

    private val oldXdf = File("example/me7/xdf/8D0907551M-20190711.xdf").absolutePath
    private val newXdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf").absolutePath

    @BeforeEach
    fun openCar() {
        storedBefore = XdfFilePreferences.getStoredFile()
        root = Files.createTempDirectory("capture_order_").toFile()
        store = ProjectStore(root)
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        carId = store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(xdf = oldXdf), profileName = null, partNumber = null,
        ).id
        CurrentProject.openCar(carId)
        CaptureTestSupport.awaitCapturesSettled()
    }

    @AfterEach
    fun close() {
        CurrentProject.resetForTesting()
        if (storedBefore.path.isEmpty()) XdfFilePreferences.clear() else XdfFilePreferences.setFile(storedBefore)
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    private fun recordedXdf() = store.cars.value.single { it.id == carId }.definitions.xdf
    private fun onDiskXdf() = ProjectStore(root).cars.value.single { it.id == carId }.definitions.xdf

    @Test
    fun `a capture queued on the AWT thread before a Setup change does not overwrite it`() {
        var edt: Thread? = null
        EventQueue.invokeAndWait { edt = Thread.currentThread() }
        val awt = edt!!

        // Holding the store's lock (the transform runs under it) is what lets the AWT capture read first
        // and arrive last. The lock is reentrant, so this thread's own capture still writes.
        store.updateCar(carId) { held ->
            EventQueue.invokeLater { CurrentProject.captureNow() }
            val deadline = System.currentTimeMillis() + 30_000
            while (!(awt.state == Thread.State.BLOCKED && awt.stackTrace.any { it.className == "data.project.ProjectStore" })) {
                if (System.currentTimeMillis() > deadline) {
                    fail("setup: the AWT capture never blocked on the store's lock: ${awt.state} ${awt.stackTrace.take(8).joinToString(" <- ")}")
                }
                Thread.sleep(10)
            }
            XdfFilePreferences.setFile(File(newXdf))
            assertEquals(newXdf, recordedInside(), "the Setup change is captured while the AWT capture waits")
            held
        }
        EventQueue.invokeAndWait { }

        assertEquals(newXdf, recordedXdf(), "the car record keeps the newer XDF")
        assertEquals(newXdf, onDiskXdf(), "car.json keeps the newer XDF")
    }

    /** What the nested capture wrote: the record as the store holds it under its lock. */
    private fun recordedInside(): String? = store.updateCar(carId) { it }.definitions.xdf

    @Test
    fun `sequential Setup changes still record the latest one`() {
        XdfFilePreferences.setFile(File(newXdf))
        CaptureTestSupport.awaitCapturesSettled()
        assertEquals(newXdf, recordedXdf())

        XdfFilePreferences.setFile(File(oldXdf))
        CaptureTestSupport.awaitCapturesSettled()
        assertEquals(oldXdf, recordedXdf(), "the newest capture wins")
        assertEquals(oldXdf, onDiskXdf(), "car.json has the newest XDF")
    }
}
