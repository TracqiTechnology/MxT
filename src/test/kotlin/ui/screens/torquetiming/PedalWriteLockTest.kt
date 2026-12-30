package ui.screens.torquetiming

import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.draft.WriteTarget
import di.MxTKoin
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.DispatcherProvider
import domain.session.CarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.torquetiming.pedal.PedalViewModel
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A Pedal write meets a calibration that is being read again on another thread, through the real repositories and their
 * locks: both have to finish.
 */
class PedalWriteLockTest {

    @Test
    fun `confirming while the calibration is emitting does not deadlock`(@TempDir dir: File) {
        // The file is read again on an IO thread of its own, which emits under the repository's lock. It is held back
        // until the write that asks for the read is done, so that the view model is idle when the emission reaches it.
        val executor = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD).apply { isDaemon = true } }
        val io = executor.asCoroutineDispatcher()
        val fixture = TestCarFixture(
            dispatchers = object : DispatcherProvider {
                override val main = Dispatchers.Unconfined
                override val io = io
                override val default = Dispatchers.Default
            },
        )
        val source = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "source.bin"))
        fixture.openCar(
            EcuPlatform.ME7, bin = source, xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
            openDraft = true, profileName = Car.NO_PROFILE,
        )
        val context = CarContext.forCar(checkNotNull(fixture.openCar))
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
        val calibration = scope.get<CarSession>().calibration

        // Holds the first emission of the reread up until the write is under way. A StateFlow calls its collectors in the
        // order of their slots, so enough of them are in place before the view model that one is called before it.
        val armed = AtomicBoolean(false)
        val emitting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val collectors = CoroutineScope(Dispatchers.Unconfined)
        repeat(16) {
            collectors.launch(start = CoroutineStart.UNDISPATCHED) {
                calibration.state.collect {
                    if (Thread.currentThread().name.startsWith(IO_THREAD) && armed.compareAndSet(true, false)) {
                        emitting.countDown()
                        release.await(20, TimeUnit.SECONDS)
                    }
                }
            }
        }
        val pedal = scope.get<PedalViewModel> { parametersOf(context) }
        val gateway = fixture.koin.get<BinWriteGateway>()
        val target: WriteTarget = gateway.writeTargetFlow.value
        val knob = pedal.uiState.value.boostFrom.first()
        pedal.setBoostFrom(knob.rpm, (knob.value * 0.6).toString())
        pedal.requestWrite(target)

        // Another table's write makes the calibration read the file again.
        val (definition, map) = calibration.state.value.tables.first { it.first.tableName.startsWith("KFLDRL") }
        val other = Map3d(map).also { it.zAxis[0][0] = if (map.zAxis[0][0] < 50.0) map.zAxis[0][0] + 1.0 else map.zAxis[0][0] - 1.0 }
        val read = CountDownLatch(1)
        executor.execute { read.await() }
        assertEquals(BinWriteOutcome.Success, gateway.writeBatchToDraft(listOf(definition to other), asked = target))
        armed.set(true)
        read.countDown()
        assertTrue(emitting.await(20, TimeUnit.SECONDS), "the reread never emitted")

        var outcome: BinWriteOutcome? = null
        val confirm = thread(name = "confirm", isDaemon = true) { outcome = pedal.confirmWrite() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (confirm.isAlive && confirm.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.onSpinWait()
        release.countDown()
        confirm.join(10_000)

        // A deadlocked run is left open: closing it would wait for the same locks.
        if (confirm.isAlive) {
            val locked = ManagementFactory.getThreadMXBean().findMonitorDeadlockedThreads()?.size ?: 0
            fail("the write never finished; $locked threads hold each other's locks")
        }
        assertEquals(BinWriteOutcome.Success, outcome)
        collectors.cancel()
        scope.close()
        fixture.close()
        executor.shutdown()
    }

    private companion object {
        const val IO_THREAD = "pedal-lock-io"
    }
}
