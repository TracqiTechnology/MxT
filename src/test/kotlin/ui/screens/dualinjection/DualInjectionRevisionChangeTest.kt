package ui.screens.dualinjection

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals

/** What the injector page keeps of the last write, the typed TVUB and the PFI share ticks when another revision opens. */
@OptIn(ExperimentalCoroutinesApi::class)
class DualInjectionRevisionChangeTest {
    @Test
    fun `Rev 1 opened by the first write keeps the outcome and the unwritten TVUB edit`(@TempDir dir: File) = page(dir) {
        calibration.updateState { it.copy(binFile = rev1.binFile, firstDraftWrite = FirstDraftWrite(rev0, rev1)) }
        assertPage("while Rev. 1 is read", BinWriteOutcome.Success, edited = true)

        calibration.updateState { it.copy(mapSource = rev1.binFile) }
        assertPage("with Rev. 1 read", BinWriteOutcome.Success, edited = true)
    }

    @Test
    fun `Rev 0 opened again before the page has seen the maps of Rev 1 clears the outcome and the TVUB edit`(@TempDir dir: File) = page(dir) {
        val stock = calibration.state.value
        // Holds the collector: the maps of Rev. 1 and then Rev. 0 arrive while the page still takes over that Rev. 1
        // opened, so of the two it is handed only the last.
        calibration.afterMapLookup = {
            calibration.afterMapLookup = null
            calibration.updateState { it.copy(mapSource = rev1.binFile) }
            calibration.updateState { stock }
        }
        calibration.updateState { it.copy(binFile = rev1.binFile, firstDraftWrite = FirstDraftWrite(rev0, rev1)) }

        assertEquals(rev0, calibration.state.value.binFile, "the open BIN")
        assertPage("back on Rev. 0", outcome = null, edited = false)
    }

    private class Page(val vm: DualInjectionViewModel, val calibration: FakeCalibrationRepository, val rev0: File, val rev1: Draft) {
        fun assertPage(at: String, outcome: BinWriteOutcome?, edited: Boolean) {
            val state = vm.uiState.value
            assertAll(
                { assertEquals(outcome, state.port.writeOutcome, "KRKATE_PFI outcome $at") },
                { assertEquals(edited, state.port.tvubEdited, "TVUB edit $at") },
                { assertEquals(if (edited) TYPED else STOCK, state.port.tvubCalculatedMap?.zAxis?.first()?.first(), "TVUB $at") },
                { assertEquals(edited, state.split.averageTables, "average-temperature tick $at") },
            )
        }
    }

    /** The page on Rev. 0 with TVUB typed over, both PFI share ticks set and KRKATE_PFI written into the new Rev. 1. */
    private fun page(dir: File, block: Page.() -> Unit) {
        val rev0 = File(dir, "R0.bin").apply { writeBytes(ByteArray(1024)) }
        val rev1 = Draft("c-1", number = 1, parent = 0, binFile = File(dir, "R1.bin").apply { writeBytes(ByteArray(1024)) }, createdAt = Instant.EPOCH)
        val krkate = fakeTableDef("KRKATEPFI Gasoline 0", unit = "ms/%", rows = 1, zAddress = 0x100) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.23)))
        val volts = arrayOf(8.0, 10.0, 12.0, 14.0)
        val tvub = fakeTableDef("TVUB_PFI", unit = "ms", rows = 1, cols = 4, zAddress = 0x200) to
            Map3d(volts, emptyArray(), arrayOf(Array(4) { STOCK }))
        val tables = listOf(krkate, tvub)
        val calibration = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = rev0, mapSource = rev0),
        ).apply { slotMaps[CalibrationMapSlot.TVUB_PFI] = tvub }
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(UnconfinedTestDispatcher()),
                    calibration = calibration,
                    binWriter = FakeBinWriteGateway(WriteTarget.ToNewDraft("c-1", number = 1, parent = 0)),
                    settings = FakeCarSettingsRepository(
                        initialPrimaryFueling = PrimaryFuelingSettings(displacement = 2.48, numCylinders = 5),
                        initialDualInjection = DualInjectionSettings(),
                    ),
                ),
            ),
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "revision-change")
            val vm = scope.get<DualInjectionViewModel> { parametersOf(context) }
            try {
                vm.updatePortFlowRate("440")
                assertEquals(BinWriteOutcome.Success, vm.writePortInjector())
                vm.editTvubMap(Map3d(volts, emptyArray(), arrayOf(Array(4) { TYPED })))
                vm.setAllPfiMapSwitches(true)
                vm.setPfiAverageTables(true)
                Page(vm, calibration, rev0, rev1).run {
                    assertPage("after the write", BinWriteOutcome.Success, edited = true)
                    block()
                }
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koin.close()
        }
    }

    private companion object {
        const val STOCK = 0.5
        const val TYPED = 1.234
    }
}
