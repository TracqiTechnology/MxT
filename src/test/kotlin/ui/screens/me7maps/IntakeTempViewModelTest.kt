package ui.screens.me7maps

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Intake Temp tab's state on the public stock 551M; the expected factors are IntakeTempCalibratorTest's. */
@OptIn(ExperimentalCoroutinesApi::class)
class IntakeTempViewModelTest {

    private fun onStock(tmp: File, xdf: String = "8D0907551M-20190711.xdf", test: TestScope.(Me7ProtectionViewModel, FakeBinWriteGateway) -> Unit) = runTest {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(tmp, "R1.bin"))
        val definitions = File("example/me7/xdf/$xdf").inputStream().use { XdfParser.parseToList(it) }.second
        val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        val calibration = FakeCalibrationRepository(CalibrationState(tables = tables, tableDefinitions = definitions, binFile = bin, mapSource = bin))
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH)))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), calibration, writer, FakeCarSettingsRepository(initialHack5120 = false)))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "intake-temp")
            val vm = scope.get<Me7ProtectionViewModel> { parametersOf(context) }
            vm.refreshIntakeTemp(emptyList())
            assertTrue(vm.uiState.value.intakeTemp.isAnalyzing)
            assertEquals(emptyList(), vm.uiState.value.intakeTemp.toWrite, "nothing can be written before the answer is there")
            advanceUntilIdle()
            test(vm, writer)
            vm.close()
            scope.close()
        } finally {
            koin.close()
        }
    }

    private val Me7ProtectionViewModel.tab get() = uiState.value.intakeTemp
    private fun Me7ProtectionViewModel.coldAt5000() = tab.result!!.kftarx!!.proposed.zAxis[6][0]

    @Test
    fun `the peak load field moves the proposal, and an impossible load stops the write`(@TempDir tmp: File) = onStock(tmp) { vm, _ ->
        assertEquals(1.0759, vm.coldAt5000(), 5e-4)
        vm.updateIntakeTempPeakLoad("137,0")
        advanceUntilIdle()
        assertEquals(137.0 / 135.003, vm.coldAt5000(), 1e-4, "a decimal comma")
        for (text in listOf("20", "900", "abc")) {
            vm.updateIntakeTempPeakLoad(text)
            advanceUntilIdle()
            assertFalse(vm.tab.validPeakLoad, text)
            assertEquals(emptyList(), vm.tab.toWrite, text)
        }
        vm.updateIntakeTempPeakLoad("")
        advanceUntilIdle()
        assertEquals(1.0759, vm.coldAt5000(), 5e-4)
    }

    @Test
    fun `the write takes the ticked tables in one batch and says how it went`(@TempDir tmp: File) = onStock(tmp) { vm, writer ->
        vm.requestIntakeTempWrite()
        // Six engine speeds at -20.25 and 0 °C, and the four from 2000 to 4000 rpm that the file cuts at 20.25 °C.
        assertEquals("Write 16 KFTARX cell(s), 2 LDIATA cell(s) to the draft BIN? Axes remain untouched.", assertNotNull(vm.uiState.value.pendingWrite).message)
        assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
        assertEquals(listOf("KFTARX", "LDIATA"), writer.writtenBatches.single().second.map { it.first.tableName })
        assertEquals(1.0759, writer.writtenBatches.single().second[0].second.zAxis[6][0], 5e-4)
        assertEquals(BinWriteOutcome.Success, vm.tab.writeOutcome)

        vm.setIntakeTempTableIncluded("KFTARX", false)
        vm.requestIntakeTempWrite()
        writer.failingTableNames += "LDIATA"
        assertTrue(vm.confirmWrite() is BinWriteOutcome.Error)
        assertTrue(vm.tab.writeOutcome is BinWriteOutcome.Error)
        assertEquals(1, writer.writtenBatches.size)
        vm.setIntakeTempTableIncluded("LDIATA", false)
        assertEquals(emptyList(), vm.tab.toWrite)
    }

    @Test
    fun `a definition with the wrong KFTARX axis offers nothing to write`(@TempDir tmp: File) = onStock(tmp, "8D0907551M-20170411-16bit-kfzw.xdf") { vm, _ ->
        assertEquals(emptyList(), vm.tab.toWrite)
        assertTrue("0x15FD8" in vm.tab.result!!.notes.single())
        vm.requestIntakeTempWrite()
        assertNull(vm.uiState.value.pendingWrite)
    }
}
