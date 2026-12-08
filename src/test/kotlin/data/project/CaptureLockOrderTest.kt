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
import java.awt.EventQueue
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java.util.prefs.PreferenceChangeListener
import java.util.prefs.Preferences
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A numeric setting changes while the UI thread is inside the UI dispatcher (Compose's
 * FlushCoroutineDispatcher runs resumed collectors under a lock): the capture on the AWT thread
 * persists the car, and publishing the new record resumes a collector that needs that lock. The UI
 * thread, holding it, asks for a capture too (AutoApplyProfile -> applyProfile -> captureNow). The
 * capture must not hold what the UI thread asks for while it waits for the UI.
 *
 * Two different failures must not look alike. A capture that holds a lock the UI thread asks for is a
 * deadlock ("deadlocked", with the stacks). A capture that never reaches the UI dispatcher in time (a cold
 * or starved runner: the AWT toolkit starting, the preference events queued behind the car being opened) is
 * a setup failure, reported as such. The cold start is drained before the timed part begins.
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
     * Once [armAwtArrival] was called, it also notes the first time it is entered on the AWT thread.
     */
    private class UiDispatcher(private val uiLock: ReentrantLock) : CoroutineDispatcher() {
        @Volatile private var awtArrival: CountDownLatch? = null

        /** Counts down when a dispatch happens on the AWT thread from now on, before it asks for the lock. */
        fun armAwtArrival(): CountDownLatch = CountDownLatch(1).also { awtArrival = it }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (EventQueue.isDispatchThread()) awtArrival?.countDown()
            check(uiLock.tryLock(GIVE_UP_SECONDS, TimeUnit.SECONDS)) { "the UI dispatcher's lock was never released" }
            try { block.run() } finally { uiLock.unlock() }
        }
    }

    @Test
    fun `a settings capture off the UI thread does not deadlock with a UI thread asking for a capture inside the UI dispatcher`() {
        // Opening the car queued preference events, each of which queues a capture on the AWT thread (and the
        // first of them starts the AWT toolkit). Let all of that run before anything is timed.
        awaitCarOpeningSettled()

        val uiLock = ReentrantLock()
        val dispatcher = UiDispatcher(uiLock)
        val store = CurrentProject.store.value
        val seen = CountDownLatch(1)
        val collector: Job = GlobalScope.launch(dispatcher) { store.cars.collect { seen.countDown() } }
        val prefEvents = AtomicInteger()
        val unwatch = watchPreferenceEvents(prefEvents)
        var ui: Thread? = null
        try {
            assertTrue(seen.await(10, TimeUnit.SECONDS), "the UI collector started")
            val reachedAwt = dispatcher.armAwtArrival()

            val typed = boostBefore + 123.0
            val finished = CountDownLatch(1)
            val uiFailure = AtomicReference<Throwable?>()
            ui = Thread({
                try {
                    uiLock.lock()
                    try {
                        // The user's change: the preference event reaches the AWT thread, which captures.
                        val typedAt = System.nanoTime()
                        KfmiopPreferences.maxBoostPressure = typed
                        val arrived = reachedAwt.await(SETUP_SECONDS, TimeUnit.SECONDS)
                        // Without the capture waiting in the dispatcher the scenario was never set up: say so
                        // here, not as a deadlock further down.
                        check(arrived) {
                            val ms = (System.nanoTime() - typedAt) / 1_000_000
                            "the capture on the AWT thread never reached the UI dispatcher within ${ms} ms " +
                                "(preference events delivered since the change: ${prefEvents.get()}); ${awtThreadState()}"
                        }
                        // The UI work in this dispatcher turn asks for a capture as well.
                        CurrentProject.captureNow()
                    } finally {
                        uiLock.unlock()
                    }
                } catch (t: Throwable) {
                    uiFailure.set(t)
                } finally {
                    finished.countDown()
                }
            }, "test-ui").apply { isDaemon = true; start() }

            // The capture is waited for for up to SETUP_SECONDS, then a deadlock gets DEADLOCK_SECONDS to show.
            val completed = finished.await(SETUP_SECONDS + DEADLOCK_SECONDS, TimeUnit.SECONDS)
            assertTrue(completed, "the UI thread and the capture are deadlocked: ${awtThreadState()}")
            uiFailure.get()?.let { fail(it.message ?: it.toString(), it) }
            // Once the UI lock is free the capture finishes: the car's record has what was typed.
            val deadline = System.currentTimeMillis() + 10_000
            fun recorded() = store.cars.value.single { it.id == carId }.setup.settings?.kfmiop?.maxBoostPressure
            while (recorded() != typed && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(typed, recorded(), "the car's record has the typed max boost")
        } finally {
            collector.cancel()
            unwatch()
            ui?.join(10_000)
        }
    }

    private companion object {
        /** How long the capture on the AWT thread is given to reach the UI dispatcher after the change. */
        const val SETUP_SECONDS = 30L

        /** How long a capture that did reach the dispatcher is given to finish before it counts as deadlocked. */
        const val DEADLOCK_SECONDS = 20L

        /** Bound on each step of draining the car opening; a slow runner gets far more than it needs. */
        const val BARRIER_SECONDS = 60L

        /**
         * Longer than [SETUP_SECONDS] + [DEADLOCK_SECONDS], the longest the test waits for the UI thread, so the
         * test fails (with its own message) before the dispatcher gives up.
         */
        const val GIVE_UP_SECONDS = 70L
    }

    /**
     * Waits until every preference event that opening the car queued has been delivered, and every capture
     * those events queued on the AWT thread has run. The JDK delivers the events of all nodes on one thread, in
     * order: a change to a scratch node outside the settings (which the capture listener does not watch) comes
     * back after all of them, and by then each has posted its capture to the AWT thread. A task posted to
     * the AWT thread after that runs behind all of those captures (and starts the AWT thread if it was not).
     */
    private fun awaitCarOpeningSettled() {
        val scratch = Preferences.userRoot().node("capture-lock-barrier-${UUID.randomUUID()}")
        val delivered = CountDownLatch(1)
        val listener = PreferenceChangeListener { delivered.countDown() }
        scratch.addPreferenceChangeListener(listener)
        try {
            scratch.put("probe", "1")
            assertTrue(
                delivered.await(BARRIER_SECONDS, TimeUnit.SECONDS),
                "the preference events of opening the car were never delivered (within $BARRIER_SECONDS s)",
            )
        } finally {
            scratch.removePreferenceChangeListener(listener)
            scratch.removeNode()
        }
        val ran = CountDownLatch(1)
        EventQueue.invokeLater { ran.countDown() }
        assertTrue(
            ran.await(BARRIER_SECONDS, TimeUnit.SECONDS),
            "the AWT thread never ran the captures queued by opening the car (within $BARRIER_SECONDS s): ${awtThreadState()}",
        )
    }

    /** Counts the preference events the settings nodes deliver, for the report of a setup failure; returns the undo. */
    private fun watchPreferenceEvents(count: AtomicInteger): () -> Unit {
        val listener = PreferenceChangeListener { count.incrementAndGet() }
        val nodes = mutableListOf<Preferences>()
        fun watch(node: Preferences) {
            node.addPreferenceChangeListener(listener)
            nodes += node
            node.childrenNames().forEach { watch(node.node(it)) }
        }
        watch(Preferences.userRoot().node("data/preferences"))
        return { nodes.forEach { if (it.nodeExists("")) it.removePreferenceChangeListener(listener) } }
    }

    /** What the AWT thread and the UI thread are doing, or that there is no AWT thread (it shuts down when idle). */
    private fun awtThreadState(): String {
        val threads = Thread.getAllStackTraces().entries
            .filter { (t, _) -> t.name.startsWith("AWT-EventQueue") || t.name == "test-ui" }
        val awt = if (threads.none { (t, _) -> t.name.startsWith("AWT-EventQueue") }) "no AWT-EventQueue thread is alive; " else ""
        return awt + threads.joinToString("\n") { (t, s) ->
            "${t.name} ${t.state}: " + s.take(6).joinToString(" <- ") { "${it.className}.${it.methodName}" }
        }
    }
}
