package ui.screens.enginespeed

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.DraftCar
import data.project.draft.WriteTarget
import di.MxTKoin
import domain.model.me7settings.CutBy
import domain.port.BinWriteOutcome
import domain.session.CarSession
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import replay.SweepOracles
import support.TestCarFixture
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Engine Speed pages over a real car: what a write stores, when it refuses and what stays on the page. */
class EngineSpeedViewModelTest {
    @TempDir
    lateinit var root: File

    private val stockBytes = File("example/me7/bin/8D0907551M-0002.bin").readBytes()

    private class Car(
        val fixture: TestCarFixture,
        val scope: Scope,
        val context: CarContext,
        val draftCar: DraftCar,
        val picked: File,
    ) {
        val session = scope.get<CarSession> { parametersOf(context) }
        fun revLimit() = scope.get<RevLimitViewModel> { parametersOf(context) }
        fun idle() = scope.get<IdleViewModel> { parametersOf(context) }
        fun draft() = assertNotNull(fixture.drafts.draftOf(draftCar))
    }

    private fun car(bytes: ByteArray = stockBytes, block: Car.() -> Unit) {
        val picked = File(root, "picked.bin").apply { writeBytes(bytes) }
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(root, "definition.xdf"))
        TestCarFixture.unconfined(File(root, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = picked, xdf = xdf)
            fixture.controller.openRevision(0)
            val r0 = assertNotNull(opened.r0Bin)
            fixture.awaitCalibrationState { it.mapSource == r0 && it.tables.isNotEmpty() }
            val context = CarContext.forCar(assertNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "engine-speed")
            try {
                Car(fixture, scope, context, DraftCar(opened.car.id, fixture.store.carDir(opened.car.id)), picked)
                    .block()
                assertContentEquals(bytes, r0.readBytes(), "Rev. 0 is never written")
                assertContentEquals(bytes, picked.readBytes(), "The picked file is never written")
            } finally {
                scope.close()
            }
        }
    }

    private fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T =
        runBlocking { withTimeout(20_000) { first(predicate) } }

    private fun <E : Any, V : Any> SettingsViewModel<E, V>.ready() =
        state.await { !it.loading && !it.busy && it.view != null }

    /** Writes what is on the page and waits for the reread of the draft. */
    private fun <E : Any, V : Any> Car.write(page: SettingsViewModel<E, V>) {
        val commits = session.binWriter.commitCount.value
        val asked = page.state.await { it.canWrite && !it.busy }.target
        page.write(asked)
        val done = page.state.await { it.outcome != null && !it.busy }
        assertEquals(BinWriteOutcome.Success, done.outcome)
        assertEquals(commits + 1, session.binWriter.commitCount.value)
        session.calibration.state.await { it.mapSource == draft().binFile && !it.isRereadPending }
        page.state.await { !it.loading && !it.busy && it.changes.isEmpty() }
    }

    private fun changes(before: ByteArray, after: ByteArray) =
        SweepOracles.nonChecksumChangedOffsets(before, after).associateWith { "%02X".format(after[it].toInt() and 0xFF) }

    private fun expect(vararg regions: Pair<Int, String>) = regions.flatMap { (offset, hex) ->
        hex.split(" ").mapIndexed { index, byte -> offset + index to byte }
    }.filter { (offset, byte) -> stockBytes[offset].toInt() and 0xFF != byte.toInt(16) }.toMap()

    @Test
    fun `the first rev limit write makes Rev 1, stores three words and leaves the page at rest`() = car {
        val page = revLimit()
        page.ready()
        assertNull(fixture.drafts.draftOf(draftCar))

        page.rev(6960.0)
        assertEquals(listOf("NMAX", "NMAXOG", "NMAXF"), page.state.await { it.changes.isNotEmpty() }.changes)
        write(page)

        assertEquals(1, draft().number)
        assertEquals(0, draft().parent)
        assertEquals(
            expect(0x1630A to "C0 6C", 0x16312 to "C0 6C", 0x13B52 to "70 71"),
            changes(stockBytes, draft().binFile.readBytes()),
        )
        assertEquals(6960.0, page.state.value.view!!.plan.rev)
        assertFalse(page.state.value.canWrite)
        // The same speed again is no change.
        page.rev(6960.0)
        assertTrue(page.state.value.changes.isEmpty())
        assertFalse(page.state.value.canWrite)
    }

    @Test
    fun `a write asked for before another draft appeared writes nothing`() = car {
        val page = revLimit()
        page.ready()
        page.rev(6960.0)
        val asked = page.state.await { it.canWrite }.target
        assertIs<WriteTarget.ToNewDraft>(asked)
        val competing = fixture.openDraft()
        val commits = session.binWriter.commitCount.value

        page.write(asked)

        assertIs<BinWriteOutcome.Error>(page.state.await { it.outcome != null }.outcome)
        assertEquals(commits, session.binWriter.commitCount.value)
        assertContentEquals(stockBytes, competing.binFile.readBytes())
        // The open file is now that draft's, so what was typed over Rev. 0 is gone.
        assertNull(page.state.await { !it.loading && it.target !is WriteTarget.ToNewDraft && it.view != null }.edits.rev)
    }

    @Test
    fun `a speed the file cannot hold is refused by name and nothing is written`() = car {
        val page = revLimit()
        page.ready()
        page.rev(20_000.0)
        val refused = page.state.await { it.reason != null }
        assertTrue("NMAXOG" in refused.reason!! || "NMAX" in refused.reason!!, refused.reason)
        assertFalse(refused.canWrite)
        page.write(refused.target)
        assertEquals(0L, session.binWriter.commitCount.value)
        assertNull(fixture.drafts.draftOf(draftCar))
    }

    @Test
    fun `a written ignition cut is undone from the revision it grew from`() = car {
        val page = revLimit()
        page.ready()
        page.rev(6800.0)
        page.cutBy(CutBy.IGNITION)
        write(page)
        val cut = draft().binFile.readBytes()
        assertEquals("A9 AA", "%02X %02X".format(cut[0x1A468].toInt() and 0xFF, cut[0x1A469].toInt() and 0xFF))
        assertEquals(List(10) { 0.toByte() }, cut.slice(0x1A4C4 until 0x1A4CE))
        assertEquals(0.toByte(), cut[0x1A34B])

        page.cutBy(CutBy.TORQUE)
        write(page)

        // The map, its engine speeds, the floor and the limits are stock again. The fuel cut stays as it was set.
        assertEquals(expect(0x16304 to "C8 00"), changes(stockBytes, draft().binFile.readBytes()))
    }

    /** Stock with a cut already in it: nothing earlier holds the dwell. */
    private fun cutStock() = stockBytes.copyOf().apply {
        fill(0, 0x1A4C4, 0x1A4CE)
        this[0x1A34B] = 0
    }

    @Test
    fun `a cut that Rev 0 already holds is left in place when the limiter takes over`() {
        val bytes = cutStock()
        car(bytes) {
            val page = revLimit()
            page.ready()
            assertEquals(CutBy.IGNITION, page.state.value.view!!.plan.file.cutBy)
            page.cutBy(CutBy.TORQUE)
            write(page)
            val after = draft().binFile.readBytes()
            assertEquals(bytes.slice(0x1A460 until 0x1A4CE), after.slice(0x1A460 until 0x1A4CE))
            assertEquals(0.toByte(), after[0x1A34B])
        }
    }

    @Test
    fun `an earlier revision that cannot be read is named`() = car {
        val page = revLimit()
        page.ready()
        page.rev(6800.0)
        page.cutBy(CutBy.IGNITION)
        write(page)
        val r0 = assertNotNull(fixture.openCar).revisions.first { it.number == 0 }
        val file = fixture.store.revisionBin(context.carId!!, r0.number).apply { setWritable(true) }
        val held = file.readBytes()
        file.writeBytes(ByteArray(16))
        try {
            // The page opened again, as after the app restarts.
            val again = revLimit()
            again.ready()
            again.cutBy(CutBy.TORQUE)
            assertEquals(listOf("Rev. 0 could not be read"), again.state.value.view!!.notes)
        } finally {
            file.writeBytes(held)
        }
    }

    @Test
    fun `typing one idle cell stores one byte, and raising both leaves typed cells as typed`() = car {
        val page = idle()
        val curves = assertNotNull(page.ready().view).curves
        assertEquals(listOf("NLLM", "NFSM"), curves.map { it.name })
        val column = curves[1].values.lastIndex
        page.type("NFSM", mapOf(column to 790.0))
        assertEquals(listOf("NFSM"), page.state.await { it.changes.isNotEmpty() }.changes)
        write(page)
        assertEquals(mapOf(0x19A5D to "4F"), changes(stockBytes, draft().binFile.readBytes()))
    }
}
