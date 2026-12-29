package di

import data.model.EcuPlatform
import data.project.CarContext
import domain.math.map.Map3d
import domain.model.me7.Me7Checksum
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.fueling.FuelingViewModel
import ui.screens.krkte.KrkteViewModel
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InjectorTableWritesTest {
    @Test
    fun `TVUB writes the five native dead times and leaves the voltage axis alone`(@TempDir dir: File) =
        withMBox(dir) { vm, _, fixture, draft ->
            val before = draft.readBytes()
            val commit = fixture.binWriter.commitCount.value
            vm.requestTvubWrite()
            assertNull(vm.confirmWrite())
            assertContentEquals(before, draft.readBytes())

            vm.updateTvubAt14V("0.800")
            val filled = assertNotNull(vm.uiState.value.tvubCurve?.proposed)
            // Type the 12.0384 V cell over the 1/V fill.
            vm.editTvub(Map3d(filled).also { it.zAxis[0][2] = 1.0668 })
            assertTrue(assertNotNull(vm.uiState.value.tvubCurve?.edits).isTyped(0, 2))
            vm.requestTvubWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isRereadPending }

            // XDF TVUB: 0x14EE9 × 0.0704 V, Z from 0x14EEE, LE16 × 0.002667 ms.
            val after = draft.readBytes()
            val stored = assertNotNull(vm.uiState.value.tvubPair?.second).zAxis.single()
            val expected = listOf(1.590909, 1.112524, 1.0668, 0.795455, 0.626342)
            for ((i, time) in expected.withIndex()) {
                assertEquals(time, u16(after, 0x14EEE + i * 2) * 0.002667, 0.002667, "Z cell $i")
                assertEquals(time, stored[i], 0.002667, "Readback cell $i")
            }
            assertChangedOnly(before, after, 0x14EEE..0x14EF7)
            vm.requestTvubWrite()
            assertNull(vm.confirmWrite())
            assertContentEquals(after, draft.readBytes())
        }

    @Test
    fun `TEMINVA goes with TEMIN only when checked and a second write changes nothing`(@TempDir dir: File) =
        withMBox(dir) { vm, _, fixture, draft ->
            val before = draft.readBytes()
            vm.requestTeminWrite()
            assertNull(vm.confirmWrite())
            assertContentEquals(before, draft.readBytes())

            vm.setAlsoWriteTeminVa(false)
            vm.updateTargetTeminText("0.8001")
            val commit = fixture.binWriter.commitCount.value
            vm.requestTeminWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isRereadPending }
            val teminOnly = draft.readBytes()
            // TEMIN at 0x14EE4 and TEMINVA at 0x14EE6; each LE16 × 0.002667 ms.
            assertChangedOnly(before, teminOnly, 0x14EE4..0x14EE5)
            assertEquals(0.8001, u16(teminOnly, 0x14EE4) * 0.002667, 0.002667)
            assertEquals(0.8001, assertNotNull(vm.uiState.value.currentTeminMs), 0.002667)

            vm.setAlsoWriteTeminVa(true)
            vm.updateTargetTeminText("0.5334")
            val nextCommit = fixture.binWriter.commitCount.value
            vm.requestTeminWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            fixture.awaitCalibrationState { it.readCommit > nextCommit && !it.isRereadPending }
            val both = draft.readBytes()
            assertChangedOnly(teminOnly, both, 0x14EE4..0x14EE7)
            assertEquals(0.5334, u16(both, 0x14EE4) * 0.002667, 0.002667)
            assertEquals(0.5334, u16(both, 0x14EE6) * 0.002667, 0.002667)
            assertEquals(0.5334, assertNotNull(vm.uiState.value.currentTeminVaMs), 0.002667)

            vm.requestTeminWrite()
            assertNull(vm.confirmWrite())
            assertContentEquals(both, draft.readBytes())
        }

    @Test
    fun `FKKVS writes a typed cell and leaves both native axes alone`(@TempDir dir: File) =
        withMBox(dir) { vm, _, fixture, draft ->
            val before = draft.readBytes()
            vm.requestFkkvsWrite()
            assertNull(vm.confirmWrite())
            assertContentEquals(before, draft.readBytes())

            val stock = assertNotNull(vm.uiState.value.effectiveFkkvs)
            vm.editFkkvs(Map3d(stock).also { it.zAxis[0][0] = 1.0625 })
            val commit = fixture.binWriter.commitCount.value
            vm.requestFkkvsWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isRereadPending }

            // FKKVS is LE16 × 2^-15 at 0x1C08E; 1.0625 is 0x8800.
            val after = draft.readBytes()
            assertEquals(0x8800, u16(after, 0x1C08E))
            assertChangedOnly(before, after, 0x1C08E..0x1C08F)
            val reread = assertNotNull(vm.uiState.value.fkkvsPair?.second)
            assertEquals(1.0625, reread.zAxis[0][0], 1.0 / 32768)
            vm.requestFkkvsWrite()
            assertNull(vm.confirmWrite())
            assertContentEquals(after, draft.readBytes())
        }

    @Test
    fun `FKKVS stops using the parent logs once the draft changes MLHFM`(@TempDir dir: File) =
        withMBox(dir) { vm, _, fixture, _ ->
            val logs = listOf(fkkvsLog(dir))
            vm.refreshFkkvsAnalysis(logs)
            assertEquals(1, vm.awaitFkkvs().fkkvsModifiedCount)

            val (definition, current) = assertNotNull(fixture.findMap(CalibrationMapSlot.MLHFM))
            val next = Map3d(emptyArray(), emptyArray(), current.zAxis)
            next.zAxis[0][0] += 3.0
            val commit = fixture.binWriter.commitCount.value
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, next))
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isRereadPending }

            vm.refreshFkkvsAnalysis(logs)
            assertNull(vm.awaitFkkvs().fkkvsAnalysis)
            vm.requestFkkvsWrite()
            assertNull(vm.confirmWrite())
        }

    @Test
    fun `FKKVS does not compound a correction when the same logs are read after writing`(@TempDir dir: File) =
        withMBox(dir) { vm, _, fixture, draft ->
            val logs = listOf(fkkvsLog(dir))
            vm.refreshFkkvsAnalysis(logs)
            assertEquals(1, vm.awaitFkkvs().fkkvsModifiedCount)

            val commit = fixture.binWriter.commitCount.value
            vm.requestFkkvsWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isRereadPending }
            val after = draft.readBytes()
            // 720 rpm and 1 ms select the first cell. Stock 1.0 × 1.125 = 1.125, raw 0x9000.
            assertEquals(0x9000, u16(after, 0x1C08E))

            vm.refreshFkkvsAnalysis(logs)
            assertEquals(0, vm.awaitFkkvs().fkkvsModifiedCount)
            // Ten samples still qualify. A new setting forces analysis from the same parent.
            vm.updateFkkvsMinSamples("6")
            assertEquals(0, vm.awaitFkkvs().fkkvsModifiedCount)
            vm.requestFkkvsWrite()
            assertNull(vm.confirmWrite())
            assertContentEquals(after, draft.readBytes())
        }

    private fun fkkvsLog(dir: File): File = File(dir, "steady-idle.csv").apply {
        writeText(buildString {
            appendLine("TimeStamp,nmot,ti_b1,fr_w,fra_w,b_lr,lamsbg_w,tmot")
            appendLine("s,rpm,ms,-,-,-,-,C")
            repeat(10) { second -> appendLine("$second,720,1.00,1.125,1.0,1,1.0,90") }
        })
    }

    private fun FuelingViewModel.awaitFkkvs() = runBlocking {
        withTimeout(10_000) { uiState.first { !it.isAnalyzingFkkvs } }
    }

    @Test
    fun `a KVB-only write leaves KRKTE and FKVA alone and oversized flow still writes KRKTE`(@TempDir dir: File) =
        withMBox(dir) { _, vm, fixture, draft ->
            vm.updateFuelInjectorSize("585")
            vm.updateOffsetPercent(0.1f)
            val primary = assertNotNull(vm.uiState.value.krkteMapPair).first
            val commit = fixture.binWriter.commitCount.value
            // Prepare a draft whose KRKTE already holds the proposed count, 523 (0.058053 ms/%).
            val prefilled = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.058053)))
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(primary, prefilled))
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isRereadPending }
            assertEquals("KVB", vm.uiState.value.singleWriteTitle)
            val before = draft.readBytes()
            vm.requestSingleWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val after = draft.readBytes()
            assertEquals(192, after[0x1A4D7].toUByte().toInt())
            assertChangedOnly(before, after, 0x1A4D7..0x1A4D7)

            vm.updateFuelInjectorSize("900")
            assertEquals("KRKTE", vm.uiState.value.singleWriteTitle)
            assertEquals(776.953125, assertNotNull(vm.uiState.value.consumptionMax), 1e-8)
            vm.requestSingleWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertChangedOnly(after, draft.readBytes(), 0x1C2BC..0x1C2BD)
        }

    private fun withMBox(
        dir: File,
        check: (FuelingViewModel, KrkteViewModel, TestCarFixture, File) -> Unit,
    ) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "stock.xdf"))
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.ME7, bin, xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val context = CarContext.forCar(opened.car)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
            try {
                check(scope.get { parametersOf(context) }, scope.get { parametersOf(context) }, fixture, opened.draft!!.binFile)
            } finally {
                scope.close()
            }
        }
    }

    private fun u16(bytes: ByteArray, address: Int): Int =
        bytes[address].toUByte().toInt() + 256 * bytes[address + 1].toUByte().toInt()

    private fun assertChangedOnly(before: ByteArray, after: ByteArray, cells: IntRange) {
        val checksums = Me7Checksum.checksumByteRanges(before)
        val changed = before.indices.filter { before[it] != after[it] && checksums.none { range -> it in range } }
        assertTrue(changed.isNotEmpty())
        assertTrue(changed.all { it in cells }, "Unexpected calibration bytes: ${changed.filterNot { it in cells }}")
        assertTrue(Me7Checksum.verify(after).allValid)
    }
}
