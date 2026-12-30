package ui.screens.kfzw

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #471: KFZW must clear typed edits when Rev. 0 opens again before the page sees
 * Rev. 1's re-read tables (StateFlow conflating the intermediate mapSource change), while
 * keeping typed edits when Rev. 1 itself opens via [FirstDraftWrite].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KfzwAndRangeRevisionChangeTest {

    // ── KFZW switch-map mode ────────────────────────────────────────────────

    @Test
    fun `KFZW switch maps keep typed switch cells when Rev 1 opens by the first write`(@TempDir dir: File) =
        kfzwSwitchPage(dir) { vm, calibration, rev0, rev1 ->
            calibration.updateState { it.copy(binFile = rev1.binFile, firstDraftWrite = FirstDraftWrite(rev0, rev1)) }
            assertEquals(TYPED_IGN, vm.uiState.value.activeSwitchOutput?.zAxis?.first()?.first(), "while Rev. 1 is read")
            assertTrue(vm.uiState.value.activeSwitchIsEdited, "switch edits stay while Rev. 1 is read")

            calibration.updateState { it.copy(mapSource = rev1.binFile) }
            assertEquals(TYPED_IGN, vm.uiState.value.activeSwitchOutput?.zAxis?.first()?.first(), "with Rev. 1 read")
            assertTrue(vm.uiState.value.activeSwitchIsEdited, "switch edits stay after Rev. 1 is read")
        }

    @Test
    fun `KFZW switch maps clear typed switch cells when Rev 0 opens again before Rev 1 maps arrive`(@TempDir dir: File) =
        kfzwSwitchPage(dir) { vm, calibration, rev0, rev1 ->
            val stock = calibration.state.value
            // Hold the collector inside findMap so Rev. 1's mapSource and Rev. 0's reopen arrive while it is busy;
            // StateFlow conflates mapSource = rev1 away and the collector sees binFile = rev1 then stock.
            calibration.afterMapLookup = {
                calibration.afterMapLookup = null
                calibration.updateState { it.copy(mapSource = rev1.binFile) }
                calibration.updateState { stock }
            }
            calibration.updateState { it.copy(binFile = rev1.binFile, firstDraftWrite = FirstDraftWrite(rev0, rev1)) }

            assertEquals(rev0, calibration.state.value.binFile, "premise: Rev. 0 is open again")
            assertFalse(vm.uiState.value.activeSwitchIsEdited, "typed switch cells must be cleared on Rev. 0 reopen")
            assertEquals(STOCK_IGN, vm.uiState.value.activeSwitchOutput?.zAxis?.first()?.first(), "active switch cell back to stock")
        }

    private fun kfzwSwitchPage(
        dir: File,
        block: (KfzwViewModel, FakeCalibrationRepository, File, Draft) -> Unit
    ) {
        val rev0 = File(dir, "R0.bin").apply { writeBytes(ByteArray(1024)) }
        val rev1 = Draft("c-1", number = 1, parent = 0, binFile = File(dir, "R1.bin").apply { writeBytes(ByteArray(1024)) }, createdAt = Instant.EPOCH)
        val load = arrayOf(20.0, 60.0, 100.0, 140.0)
        val rpm = arrayOf(1000.0, 3000.0, 5000.0)
        val sw0Def = fakeTableDef("Ignition GDI Gasoline 0", unit = "deg", rows = 3, cols = 4, xAddress = 0x100, yAddress = 0x120, zAddress = 0x200)
        val sw1Def = fakeTableDef("Ignition GDI Gasoline 1", unit = "deg", rows = 3, cols = 4, xAddress = 0x100, yAddress = 0x120, zAddress = 0x300)
        val kfmiopScalarDef = fakeTableDef("Maximum engine torque", unit = "%", rows = 1, cols = 1, xAddress = 0, yAddress = 0, zAddress = 0x400)
        val kfmiopScalar = kfmiopScalarDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(400.0)))
        val sw0 = sw0Def to Map3d(load.copyOf(), rpm.copyOf(), Array(3) { Array(4) { STOCK_IGN } })
        val sw1 = sw1Def to Map3d(load.copyOf(), rpm.copyOf(), Array(3) { Array(4) { STOCK_IGN } })
        val tables = listOf(kfmiopScalar, sw0, sw1)
        val calibration = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = rev0, mapSource = rev0)
        ).apply {
            assignSlot(CalibrationMapSlot.KFMIOP, kfmiopScalar)
            assignSlot(CalibrationMapSlot.KFZW, sw0)
            replaceAllKfzwSwitchMaps(listOf(sw0Def, sw1Def))
        }
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(UnconfinedTestDispatcher()),
                    calibration = calibration,
                    binWriter = FakeBinWriteGateway(WriteTarget.ToNewDraft("c-1", number = 1, parent = 0)),
                )
            )
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "kfzw-switch-rev")
            val vm = scope.get<KfzwViewModel> { parametersOf(context) }
            try {
                assertTrue(vm.uiState.value.useMultiSwitchMode, "premise: multi-switch mode active")
                val typed = Map3d(load.copyOf(), rpm.copyOf(), Array(3) { r -> Array(4) { c -> if (r == 0 && c == 0) TYPED_IGN else STOCK_IGN } })
                vm.updateSwitchCalculated(typed)
                assertEquals(TYPED_IGN, vm.uiState.value.activeSwitchOutput?.zAxis?.first()?.first(), "premise: switch edit held")
                block(vm, calibration, rev0, rev1)
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koin.close()
        }
    }

    private companion object {
        const val STOCK_IGN = 15.0
        const val TYPED_IGN = 11.25
    }
}
