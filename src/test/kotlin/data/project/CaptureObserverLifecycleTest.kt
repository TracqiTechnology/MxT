package data.project

import data.model.EcuPlatform
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.xdf.XdfFilePreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.awt.AWTEvent
import java.awt.EventQueue
import java.awt.Toolkit
import java.awt.event.InvocationEvent
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #262: CurrentProject's observers belong to the open car. Once the car is closed (or the state is reset
 * after a test) a preference change must queue no capture on the AWT thread, and reopening a car must
 * record changes again.
 */
class CaptureObserverLifecycleTest {

    private lateinit var root: File
    private lateinit var store: ProjectStore
    private lateinit var carId: String
    private var boostBefore = 0.0
    private lateinit var xdfBefore: File

    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").absolutePath
    private val otherXdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf").absolutePath

    @BeforeEach
    fun openCar() {
        xdfBefore = XdfFilePreferences.getStoredFile()
        boostBefore = KfmiopPreferences.maxBoostPressure
        root = Files.createTempDirectory("capture_observers_").toFile()
        store = ProjectStore(root)
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        carId = store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(xdf = xdf), profileName = null, partNumber = null,
        ).id
        CurrentProject.openCar(carId)
        CaptureTestSupport.awaitCapturesSettled()
    }

    @AfterEach
    fun close() {
        CurrentProject.resetForTesting()
        KfmiopPreferences.maxBoostPressure = boostBefore
        if (xdfBefore.path.isEmpty()) XdfFilePreferences.clear() else XdfFilePreferences.setFile(xdfBefore)
        CaptureTestSupport.awaitPreferenceEventsDelivered()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    /** Counts the invocation events the AWT thread dispatches (what `EventQueue.invokeLater` posts). */
    private class CountingQueue : EventQueue() {
        val invocations = AtomicInteger()
        fun unpush() = pop()
        override fun dispatchEvent(event: AWTEvent) {
            if (event is InvocationEvent) invocations.incrementAndGet()
            super.dispatchEvent(event)
        }
    }

    /** Captures queued on the AWT thread by a settings change made now, with no car open. */
    private fun capturesQueuedByASettingsChange(): Int {
        val counting = CountingQueue()
        val system = Toolkit.getDefaultToolkit().systemEventQueue
        system.push(counting)
        try {
            KfmiopPreferences.maxBoostPressure = boostBefore + 1.0
            CaptureTestSupport.awaitPreferenceEventsDelivered()
            // Anything the listeners posted is dispatched before this task; the task itself is one dispatch.
            EventQueue.invokeAndWait { }
            return counting.invocations.get() - 1
        } finally {
            counting.unpush()
        }
    }

    @Test
    fun `closing the car removes the observers, a settings change queues no capture`() {
        CurrentProject.closeCar()
        assertEquals(0, capturesQueuedByASettingsChange())
    }

    @Test
    fun `resetting the project state removes the observers, a settings change queues no capture`() {
        CurrentProject.resetForTesting()
        assertEquals(0, capturesQueuedByASettingsChange())
    }

    @Test
    fun `a reopened car records settings and file changes again`() {
        CurrentProject.closeCar()
        CurrentProject.openCar(carId)
        CaptureTestSupport.awaitCapturesSettled()

        val typed = boostBefore + 7.0
        KfmiopPreferences.maxBoostPressure = typed
        CaptureTestSupport.awaitCapturesSettled()
        XdfFilePreferences.setFile(File(otherXdf))
        CaptureTestSupport.awaitCapturesSettled()

        val record = store.cars.value.single { it.id == carId }
        assertEquals(typed, record.setup.settings?.kfmiop?.maxBoostPressure, "the typed max boost is recorded")
        assertEquals(otherXdf, record.definitions.xdf, "the new XDF is recorded")
        assertTrue(ProjectStore(root).cars.value.single { it.id == carId }.definitions.xdf == otherXdf, "car.json has it")
    }
}
