package data.project

import java.awt.EventQueue
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.prefs.PreferenceChangeListener
import java.util.prefs.Preferences
import kotlin.test.assertTrue

/** Shared waits for the capture tests: the JDK delivers preference events on one thread, in order. */
internal object CaptureTestSupport {

    const val BARRIER_SECONDS = 60L

    /**
     * Waits until every preference event written so far was delivered: a change to a scratch node outside
     * the settings comes back after all earlier ones, and by then each listener has posted what it posts.
     */
    fun awaitPreferenceEventsDelivered() {
        val scratch = Preferences.userRoot().node("capture-barrier-${UUID.randomUUID()}")
        val delivered = CountDownLatch(1)
        val listener = PreferenceChangeListener { delivered.countDown() }
        scratch.addPreferenceChangeListener(listener)
        try {
            scratch.put("probe", "1")
            assertTrue(
                delivered.await(BARRIER_SECONDS, TimeUnit.SECONDS),
                "the preference events were never delivered (within $BARRIER_SECONDS s)",
            )
        } finally {
            scratch.removePreferenceChangeListener(listener)
            scratch.removeNode()
        }
    }

    /** Waits until the preference events were delivered and the AWT thread ran everything they queued. */
    fun awaitCapturesSettled() {
        awaitPreferenceEventsDelivered()
        EventQueue.invokeAndWait { }
    }
}
