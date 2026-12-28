package ui.screens.fueltrim

import data.adapter.WriteCommitObservable
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.WriteTarget
import di.MxTKoin
import domain.model.fueltrim.FuelTrimSettings
import domain.session.CarSession
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.GatedDispatchers
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.WorkGate
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real-wiring ordering checks for Fuel Trim writes and BIN re-reads (#475):
 * whether the re-read finishes after the completion banner (Order B) or a first write's
 * new draft is read before the commit is counted (Order A), the ViewModel must end with
 * the completion banner intact, no pending re-read, and nothing left to write.
 */
@RequiresPrivateTestData
class FuelTrimWriteOrderTest {

    @TempDir
    lateinit var tmp: File

    private val xdf404e = File("example/med17/404E/404E_normal.xdf")
    private val bin404e = File("example/med17/404E/MED17_1_62_STOCK.bin")
    private val log404e = PrivateTestData.file("example/med17/logs/2024-10-25_17.50.39_log.csv")

    private fun <T> StateFlow<T>.await(timeoutMs: Long = 30_000, predicate: (T) -> Boolean): T =
        runBlocking { withTimeout(timeoutMs) { first(predicate) } }

    @Test
    fun `holding the BIN reread until after the write banner still ends on Nothing to write`() {
        val gate = WorkGate()
        val dispatchers = GatedDispatchers(gate, gateDefault = false)
        TestCarFixture(File(tmp, "store-order-b"), dispatchers = dispatchers).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.MED17, bin = bin404e, xdf = xdf404e, openDraft = true)
            fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
            fixture.settings.saveFuelTrimSettings(FuelTrimSettings())
            val r1 = assertNotNull(opened.draft?.binFile)
            fixture.awaitCalibrationState { it.mapSource == r1 && it.tables.isNotEmpty() }

            val ctx = CarContext.forCar(assertNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "ft-order-b")
            try {
                val session = scope.get<CarSession> { parametersOf(ctx) }
                val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
                val target = session.binWriter.resolveWriteTarget()
                vm.syncToolContext(opened.car.id, "log1", listOf(log404e), setOf(0), true, target)
                vm.uiState.await { it.trimResult != null && it.canWrite && !it.showProgress }
                vm.setSelectActiveSwitchOnly(false)
                vm.uiState.await { it.writeTableCount == 63 && it.hasChangeToWrite }

                (session.binWriter as WriteCommitObservable).addWriteCommitListener { gate.hold() }
                vm.executeBulkApply(target)

                val whileHeld = vm.uiState.await { it.bulkApplyProgress == "✓ Applied corrections to 63 table(s)" }
                assertTrue(whileHeld.rereadPending, "reread must be pending while held on the gate")
                assertFalse(whileHeld.canWrite, "writing must stay blocked while reread is pending")

                gate.release()
                session.calibration.state.await { !it.isRereadPending && !it.isReading && it.readCommit >= 1 }
                val settled = vm.uiState.await { !it.rereadPending && it.canWrite }
                assertEquals("✓ Applied corrections to 63 table(s)", settled.bulkApplyProgress)
                assertFalse(settled.hasChangeToWrite, "draft holds the written proposal so nothing differs")
                assertEquals(0, settled.changedCellCount)
                assertEquals(63, settled.selectedTables.size)
            } finally {
                gate.release()
                scope.close()
            }
        }
    }

    @Test
    fun `first write reading the new draft before the commit is counted ends on Nothing to write`() {
        val gate = WorkGate()
        val dispatchers = GatedDispatchers(gate, gateDefault = false)
        TestCarFixture(File(tmp, "store-order-a"), dispatchers = dispatchers).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.MED17, bin = bin404e, xdf = xdf404e, openDraft = false)
            fixture.controller.openRevision(0)
            fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
            fixture.settings.saveFuelTrimSettings(FuelTrimSettings())
            val r0 = assertNotNull(opened.r0Bin)
            fixture.awaitCalibrationState { it.mapSource == r0 && it.tables.isNotEmpty() }

            val ctx = CarContext.forCar(assertNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "ft-order-a")
            try {
                val session = scope.get<CarSession> { parametersOf(ctx) }
                val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
                val target = session.binWriter.resolveWriteTarget()
                assertTrue(target is WriteTarget.ToNewDraft, "premise: first write opens a new draft")
                vm.syncToolContext(opened.car.id, "log1", listOf(log404e), setOf(0), true, target)
                vm.uiState.await { it.trimResult != null && it.canWrite && !it.showProgress }
                vm.setSelectActiveSwitchOnly(false)
                vm.uiState.await { it.writeTableCount == 63 && it.hasChangeToWrite }

                val countedBefore = session.binWriter.commitCount.value
                var readBeforeCounted = false
                (session.binWriter as WriteCommitObservable).addWriteCommitListener { stamp ->
                    vm.uiState.await { it.binFilePath == stamp.file.absolutePath && !it.binReading }
                    readBeforeCounted = session.binWriter.commitCount.value == countedBefore
                }
                vm.executeBulkApply(target)
                val newTarget = session.binWriter.writeTargetFlow.await { it is WriteTarget.ToDraft }
                vm.syncToolContext(opened.car.id, "log1", listOf(log404e), setOf(0), true, newTarget)

                session.calibration.state.await { !it.isRereadPending && !it.isReading && it.readCommit >= 1 }
                val settled = vm.uiState.await { !it.rereadPending && it.canWrite && it.bulkApplyProgress != null }
                assertTrue(readBeforeCounted, "the page read the new draft before the first write was counted")
                assertEquals("✓ Applied corrections to 63 table(s)", settled.bulkApplyProgress)
                assertFalse(settled.hasChangeToWrite, "draft holds the written proposal so nothing differs")
                assertEquals(0, settled.changedCellCount)
                assertEquals(63, settled.selectedTables.size)
            } finally {
                gate.release()
                scope.close()
            }
        }
    }
}
