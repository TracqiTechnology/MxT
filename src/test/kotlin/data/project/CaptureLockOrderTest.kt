package data.project

import data.model.EcuPlatform
import data.preferences.kfmiop.KfmiopPreferences
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A numeric setting changes while the UI thread is inside the UI dispatcher (Compose's
 * FlushCoroutineDispatcher runs resumed collectors under a lock): the capture on the AWT thread
 * persists the car, and publishing the new record resumes a collector that needs that lock. The UI
 * thread, holding it, asks for a capture too (AutoApplyProfile -> applyProfile -> captureNow). The
 * capture must not hold what the UI thread asks for while it waits for the UI.
 */
@OptIn(DelicateCoroutinesApi::class)
class CaptureLockOrderTest {

    private lateinit var root: File
    private lateinit var carId: String
    private var boostBefore = 0.0

    @BeforeEach
    fun openCar() {
        root = Files.createTempDirectory("capture_lock_order_").toFile()
        val store = ProjectStore(root)
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        carId = store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(), profileName = null, partNumber = null,
        ).id
        CurrentProject.openCar(carId)
        boostBefore = KfmiopPreferences.maxBoostPressure
    }

    @AfterEach
    fun close() {
        // A deadlocked run holds the project lock for good: clean up on a thread that is given up on.
        val cleanup = Thread({
            KfmiopPreferences.maxBoostPressure = boostBefore
            CurrentProject.resetForTesting()
        }, "test-cleanup").apply { isDaemon = true; start() }
        cleanup.join(10_000)
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    /**
     * Runs what it is given under [uiLock], as Compose's dispatcher does, on whatever thread resumed the collector.
     * Compose waits for the lock as long as it takes; this one gives up after [GIVE_UP_SECONDS] so that a
     * deadlocked run unwinds and the test JVM can still exit (the shutdown hook captures too).
     */
    private class UiDispatcher(private val uiLock: ReentrantLock) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            check(uiLock.tryLock(GIVE_UP_SECONDS, TimeUnit.SECONDS)) { "the UI dispatcher's lock was never released" }
            try { block.run() } finally { uiLock.unlock() }
        }
    }

    @Test
    fun `a settings capture off the UI thread does not deadlock with a UI thread asking for a capture inside the UI dispatcher`() {
        val uiLock = ReentrantLock()
        val store = CurrentProject.store.value
        val seen = CountDownLatch(1)
        val collector: Job = GlobalScope.launch(UiDispatcher(uiLock)) { store.cars.collect { seen.countDown() } }
        assertTrue(seen.await(10, TimeUnit.SECONDS), "the UI collector started")

        val typed = boostBefore + 123.0
        val finished = CountDownLatch(1)
        val ui = Thread({
            uiLock.lock()
            try {
                // The user's change: the preference event reaches the AWT thread, which captures.
                KfmiopPreferences.maxBoostPressure = typed
                val awt = awaitBlockedOnAwtThread()
                // The UI work in this dispatcher turn asks for a capture as well.
                CurrentProject.captureNow()
                check(awt != null) { "the capture on the AWT thread never reached the UI dispatcher" }
            } finally {
                uiLock.unlock()
            }
            finished.countDown()
        }, "test-ui").apply { isDaemon = true; start() }

        val completed = finished.await(20, TimeUnit.SECONDS)
        assertTrue(completed, "the UI thread and the capture are deadlocked: ${blockedStacks()}")
        ui.join(10_000)
        // Once the UI lock is free the capture finishes: the car's record has what was typed.
        val deadline = System.currentTimeMillis() + 10_000
        fun recorded() = store.cars.value.single { it.id == carId }.setup.settings?.kfmiop?.maxBoostPressure
        while (recorded() != typed && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(typed, recorded(), "the car's record has the typed max boost")
        collector.cancel()
    }

    private companion object {
        /** Longer than the 20 s the test waits for the UI thread, so the test fails first. */
        const val GIVE_UP_SECONDS = 25L

        /** The bounded wait for the UI dispatcher's lock shows up as TIMED_WAITING. */
        val WAITING_FOR_LOCK = setOf(Thread.State.BLOCKED, Thread.State.TIMED_WAITING)
    }

    /** The AWT thread, once it is waiting for the UI dispatcher's lock; null after 10 s. */
    private fun awaitBlockedOnAwtThread(): Thread? {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val awt = Thread.getAllStackTraces().keys.firstOrNull { it.name.startsWith("AWT-EventQueue") }
            if (awt != null && awt.state in WAITING_FOR_LOCK) return awt
            Thread.sleep(20)
        }
        return null
    }

    private fun blockedStacks(): String = Thread.getAllStackTraces().entries
        .filter { (t, _) -> t.name.startsWith("AWT-EventQueue") || t.name == "test-ui" }
        .joinToString("\n") { (t, s) -> "${t.name} ${t.state}: " + s.take(6).joinToString(" <- ") { "${it.className}.${it.methodName}" } }
}
