package di

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.assertFalse

/**
 * The Torque & Timing page calls from one timing view model into the other while the first holds its lock. Two threads do
 * that for real: the one that pulls knock out of KFZW, and the one that types into KFZWOP.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TimingPageLockTest {

    private val rpm = arrayOf(2000.0, 5000.0)

    private fun table(name: String, z: Int, axes: Int, cell: Double): Pair<TableDefinition, Map3d> =
        fakeTableDef(name, name, "deg", rows = 2, cols = 3, xAddress = axes, yAddress = axes + 0x10, zAddress = z) to
            Map3d(arrayOf(50.0, 100.0, 150.0), rpm, Array(2) { Array(3) { cell } })

    private val torqueLimit: Pair<TableDefinition, Map3d> =
        fakeTableDef("KFMIOP", "Scalar", "%", rows = 1, cols = 1) to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(465.0)))

    @Test
    fun `two threads that rebuild KFZW and KFZWOP at once both come back`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "me7.bin").apply { writeBytes(ByteArray(64)) }
        val kfzw = table("KFZW", z = 0x120, axes = 0x100, cell = 10.0)
        val kfzwop = table("KFZWOP", z = 0x140, axes = 0x300, cell = 20.0)
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(kfzw, kfzwop, torqueLimit), tableDefinitions = listOf(kfzw.first, kfzwop.first, torqueLimit.first), binFile = bin, mapSource = bin))
        cal.assignSlot(CalibrationMapSlot.KFZW, kfzw)
        cal.assignSlot(CalibrationMapSlot.KFZWOP, kfzwop)
        cal.assignSlot(CalibrationMapSlot.KFMIOP, torqueLimit)
        val koinApp = MxTKoin.createApplication(listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal)))
        val hooks = CoroutineScope(Dispatchers.Unconfined)
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "timing-lock")
            val session = scope.get<CarSession> { parametersOf(ctx) }
            val zw = KfzwViewModel(session = session)
            val op = KfzwopViewModel(session = session)

            var knock: Thread? = null
            var typing: Thread? = null
            val armed = AtomicBoolean(false)
            val knockInside = AtomicBoolean(false)
            val typingInside = AtomicBoolean(false)
            /** Holds its thread where it has rebuilt, under its own lock, until the other one has too or waits for that lock. */
            fun meet(mine: AtomicBoolean, theirs: AtomicBoolean, other: () -> Thread?) {
                if (!armed.get() || !mine.compareAndSet(false, true)) return
                val end = System.nanoTime() + 10_000_000_000L
                while (!theirs.get() && other()?.state != Thread.State.BLOCKED && System.nanoTime() < end) Thread.onSpinWait()
            }
            // Subscribed before the page is built, so these run on the emitting thread before the page's own collectors.
            hooks.launch(start = CoroutineStart.UNDISPATCHED) { zw.uiState.drop(1).collect { if (Thread.currentThread() == knock) meet(knockInside, typingInside) { typing } } }
            hooks.launch(start = CoroutineStart.UNDISPATCHED) { op.uiState.drop(1).collect { if (Thread.currentThread() == typing) meet(typingInside, knockInside) { knock } } }

            val page = TorqueTimingViewModel(session, KfmiopViewModel(session = session), op, zw, ownsChildren = true)
            page.updateEditedScalarValue("300")

            // A write has put new maps in the file, and the view models' own collectors have not run yet: each thread's
            // rebuild reads them, so the page passes the target on to the other map again.
            cal.slotMaps[CalibrationMapSlot.KFZW] = table("KFZW", z = 0x120, axes = 0x100, cell = 11.0)
            cal.slotMaps[CalibrationMapSlot.KFZWOP] = table("KFZWOP", z = 0x140, axes = 0x300, cell = 21.0)

            knock = thread(start = false, isDaemon = true) { zw.resetSingle() }
            typing = thread(start = false, isDaemon = true) { op.resetShown() }
            armed.set(true)
            knock.start()
            typing.start()
            knock.join(20_000)
            typing.join(20_000)

            assertFalse(knock.isAlive || typing.isAlive, "hung: the knock thread is ${knock.state}, the typing thread ${typing.state}")
            page.close()
            scope.close()
        } finally {
            hooks.cancel()
            koinApp.close()
        }
    }
}
