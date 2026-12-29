package ui.screens.kfvpdksd

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.DraftCar
import di.MxTKoin
import di.TestDispatcherProvider
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import replay.SweepOracles
import support.TestCarFixture
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Throttle Handoff on a real car store: the public 551M BIN and XDF with its public logs.
 *
 * The addresses are the XDF's: ratio axis 0x12B42, KFVPDKSD 0x1546A, KFVPDKSE 0x1558A, each map 12 rpm rows by
 * 12 ratios of unsigned 16-bit words. A count is 2/65536 of a ratio; the ratio axis stores 0.000061 per count.
 */
class ThrottleHandoffStoreTest {

    private companion object {
        const val X_AXIS = 0x12B42
        const val KFVPDKSD = 0x1546A
        const val KFVPDKSE = 0x1558A
        const val THROTTLED = 31129
        const val OPEN = 32768
        val BIN = File("example/me7/bin/8D0907551M-0002.bin")
        val XDF = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val LOGS = File("example/me7/logs/me7").listFiles()!!.filter { it.extension == "csv" }.sortedBy { it.name }

        /**
         * The highest pvdks_w / pus_w the logs hold per rpm row (mean of the top 5 % above 80 degrees plate), from a
         * separate reading of the CSVs. No full-throttle sample at 800 or 1000 rpm.
         */
        val HELD = listOf(0.0, 0.0, 1.0617, 1.1402, 1.1635, 1.2387, 1.5286, 2.2079, 3.1895, 3.8118, 3.86354532, 3.825)

        /** The file's ratio axis. */
        val STOCK_X = listOf(17203, 17859, 18678, 19169, 19661, 20480, 20972, 21627, 22282, 22938, 24576, 26214)

        /** The file's axis stretched to end at the highest held ratio, its first breakpoint kept. */
        val NEW_X: List<Double> = HELD.max().let { top ->
            val first = STOCK_X.first() * 0.000061
            val last = STOCK_X.last() * 0.000061
            STOCK_X.map { first + (it * 0.000061 - first) / (last - first) * (top - first) }
        }
    }

    private fun words(file: File, address: Int, count: Int): List<Int> {
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return List(count) { buffer.getShort(address + it * 2).toInt() and 0xFFFF }
    }

    private fun rows(file: File, address: Int) = words(file, address, 144).chunked(12)

    private fun dispatchers() = TestDispatcherProvider(Dispatchers.Unconfined)

    private fun TestCarFixture.vm(id: String): KfvpdksdViewModel {
        val context = CarContext.forCar(assertNotNull(openCar))
        val (scope, _) = MxTKoin.openCarScope(koin, context, id)
        return scope.get<KfvpdksdViewModel> { parametersOf(context) }
    }

    private fun open(root: File, openDraft: Boolean = false): TestCarFixture {
        val fixture = TestCarFixture(root = root, dispatchers = dispatchers(), deleteRootOnClose = false)
        fixture.openCar(EcuPlatform.ME7, bin = BIN, xdf = XDF, openDraft = openDraft)
        fixture.selectMaps()
        return fixture
    }

    private fun TestCarFixture.selectMaps() {
        val definition = defs.first { it.tableName == "KFVPDKSD" }
        calibration.selectMap(CalibrationMapSlot.KFVPDKSD, definition)
    }

    /** The car in [root] opened again, as after a restart. */
    private fun reopen(root: File): TestCarFixture {
        val fixture = TestCarFixture(root = root, dispatchers = dispatchers(), deleteRootOnClose = false)
        val car = fixture.store.cars.value.single()
        fixture.controller.openCustomer(car.customerId)
        fixture.controller.openCar(car.id)
        runBlocking { withTimeout(60_000) { fixture.calibration.state.first { it.tables.isNotEmpty() } } }
        return fixture
    }

    private fun KfvpdksdViewModel.load() = runBlocking {
        loadLogFiles(LOGS, "Rev. 0")
        withTimeout(60_000) { uiState.first { !it.isLoading && it.hasResult && !it.binReading } }
    }

    private fun KfvpdksdViewModel.write(): BinWriteOutcome {
        requestWrite()
        assertNotNull(uiState.value.pendingWrite, uiState.value.writeBlockedReason)
        return assertNotNull(confirmWrite())
    }

    private fun TestCarFixture.draftCar(): DraftCar {
        val car = assertNotNull(openCar)
        return DraftCar(car.id, store.carDir(car.id))
    }

    private fun TestCarFixture.awaitDraftParsed() = runBlocking {
        val draft = assertNotNull(drafts.draftOf(draftCar())).binFile.canonicalFile
        withTimeout(60_000) {
            calibration.state.first { !it.isReading && it.mapSource?.canonicalFile == draft && it.tables.isNotEmpty() }
        }
    }

    @Test
    fun `one write holds both maps and the ratio axis, and changes only their bytes`(@TempDir directory: Path) {
        open(directory.toFile(), openDraft = true).use { fixture ->
            val draft = assertNotNull(fixture.drafts.draftOf(fixture.draftCar())).binFile
            val before = draft.readBytes()
            val vm = fixture.vm("handoff-write")
            vm.load()
            assertEquals(listOf("KFVPDKSD", "KFVPDKSE"), vm.uiState.value.changedMaps)
            assertEquals(BinWriteOutcome.Success, vm.write())

            val axis = words(draft, X_AXIS, 12)
            assertEquals(STOCK_X.first(), axis.first())
            // The writer truncates to the stored count.
            NEW_X.forEachIndexed { i, ratio -> assertEquals((ratio / 0.000061 + 1e-6).toInt(), axis[i], "breakpoint $i") }

            val steady = rows(draft, KFVPDKSE)
            val dynamic = rows(draft, KFVPDKSD)
            for (row in 2 until 12) {
                // Throttled up to the held ratio, open above it.
                val firstOpen = (1 until 12).firstOrNull { NEW_X[it] > HELD[row] } ?: 12
                assertEquals(List(12) { if (it < firstOpen) THROTTLED else OPEN }, steady[row], "KFVPDKSE row $row")
                // The dynamic map never lets go later.
                for (column in 0 until 12) assertTrue(dynamic[row][column] >= steady[row][column], "row $row, column $column")
            }
            // At 1500 rpm the boost is not there within 0.5 s: the plate lets go earlier than the steady map's.
            assertTrue(dynamic.indices.any { dynamic[it] != steady[it] })
            // The lowest rpm row stays below PSPVDKUG, assumed 0.95 (31130), in both maps.
            assertTrue(steady[0].all { it <= THROTTLED } && dynamic[0].all { it <= THROTTLED }, "${steady[0]} ${dynamic[0]}")

            val after = draft.readBytes()
            val written = listOf(X_AXIS until X_AXIS + 24, KFVPDKSD until KFVPDKSD + 288, KFVPDKSE until KFVPDKSE + 288)
            // The ME7 checksums the writer keeps are left out, and have to verify.
            val elsewhere = SweepOracles.nonChecksumChangedOffsets(before, after).filter { i -> written.none { i in it } }
            assertEquals(emptyList(), elsewhere.take(20), "bytes outside the two maps and their ratio axis")

            // Nothing changed since: nothing to write, also with the logs read again.
            fixture.awaitDraftParsed()
            vm.load()
            assertEquals(emptyList(), vm.uiState.value.changedMaps)
            assertEquals(false, vm.uiState.value.canWrite)
            vm.close()
        }
    }

    @Test
    fun `a longer window moves only the dynamic map`(@TempDir directory: Path) {
        open(directory.toFile(), openDraft = true).use { fixture ->
            val vm = fixture.vm("handoff-window")
            vm.load()
            val soon = vm.uiState.value
            assertEquals("0.5", soon.windowText)
            vm.updateWindow("2.5")
            val later = vm.uiState.value
            assertContentEquals(soon.steadyMap!!.zAxis.map { it.toList() }.toTypedArray(), later.steadyMap!!.zAxis.map { it.toList() }.toTypedArray())
            assertTrue(soon.outputMap!!.zAxis.indices.any { !soon.outputMap!!.zAxis[it].contentEquals(later.outputMap!!.zAxis[it]) })

            // Outside 0.1 to 3.0 s the field is invalid and the last valid window stands.
            vm.updateWindow("9")
            assertTrue(vm.uiState.value.isWindowInvalid)
            assertEquals(2.5, vm.uiState.value.windowSeconds)
            vm.close()
        }
    }

    @Test
    fun `a written window is the finished revision's and the parent keeps its own`(@TempDir directory: Path) {
        val root = directory.toFile()
        open(root).use { fixture ->
            assertNull(fixture.settings.loadHandoffWindowSeconds())
            val vm = fixture.vm("handoff-finish")
            vm.load()
            vm.updateWindow("0.8")
            assertEquals(BinWriteOutcome.Success, vm.write())
            assertEquals(0.8, fixture.settings.loadHandoffWindowSeconds())
            fixture.drafts.finish(fixture.draftCar(), "Handoff")
            vm.close()
        }
        reopen(root).use { fixture ->
            val revisions = fixture.store.cars.value.single().revisions.associateBy { it.number }
            assertEquals(0.8, revisions.getValue(1).handoffWindowSeconds)
            assertNull(revisions.getValue(0).handoffWindowSeconds)
            assertEquals(0.8, fixture.settings.loadHandoffWindowSeconds())
            val vm = fixture.vm("handoff-reopened")
            assertEquals("0.8", vm.uiState.value.windowText)
            vm.close()
        }
    }

    @Test
    fun `a discarded draft takes its window with it`(@TempDir directory: Path) {
        val root = directory.toFile()
        open(root).use { fixture ->
            val vm = fixture.vm("handoff-discard")
            vm.load()
            vm.updateWindow("0.8")
            assertEquals(BinWriteOutcome.Success, vm.write())
            fixture.drafts.discard(fixture.draftCar())
            vm.close()
        }
        reopen(root).use { fixture ->
            assertNull(fixture.settings.loadHandoffWindowSeconds())
            fixture.drafts.create(fixture.draftCar())
            fixture.drafts.open(fixture.draftCar())
            fixture.awaitDraftParsed()
            assertNull(fixture.settings.loadHandoffWindowSeconds())
            fixture.selectMaps()
            val vm = fixture.vm("handoff-next-draft")
            assertEquals("0.5", vm.uiState.value.windowText)
            vm.close()
        }
    }
}
