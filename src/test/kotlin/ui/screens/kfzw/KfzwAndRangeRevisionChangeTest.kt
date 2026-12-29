package ui.screens.kfzw

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationExportGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogPlotterRepository
import di.FakeLogSessionRepository
import di.FakeLoggerGateway
import di.FakeProjectWorkspaceRepository
import di.FakeSharedAxisWorkspace
import di.FakeSimulationGateway
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeAxisSpec
import domain.model.range.RangeQuantity
import domain.model.range.RangeSpec
import domain.model.range.RangeSyntheticBin
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.range.RangeViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #471: KFZW and Range must clear typed edits when Rev. 0 opens again before the page sees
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

    // ── KFZW single-map mode ────────────────────────────────────────────────

    @Test
    fun `KFZW single map clears typed cells when Rev 0 opens again before Rev 1 maps arrive`(@TempDir dir: File) =
        kfzwSinglePage(dir) { vm, calibration, rev0, rev1 ->
            val stock = calibration.state.value
            calibration.afterMapLookup = {
                calibration.afterMapLookup = null
                calibration.updateState { it.copy(mapSource = rev1.binFile) }
                calibration.updateState { stock }
            }
            calibration.updateState { it.copy(binFile = rev1.binFile, firstDraftWrite = FirstDraftWrite(rev0, rev1)) }

            assertEquals(rev0, calibration.state.value.binFile, "premise: Rev. 0 is open again")
            assertNull(vm.uiState.value.edits, "typed single-map cells must be cleared on Rev. 0 reopen")
            assertEquals(STOCK_IGN, vm.uiState.value.outputKfzw?.zAxis?.first()?.first(), "single-map cell back to stock")
        }

    // ── Range page ──────────────────────────────────────────────────────────

    @Test
    fun `Range keeps typed ticks, tops and breakpoints when Rev 1 opens by the first write`(@TempDir dir: File) =
        rangePage(dir) { vm, calibration, rev0, rev1, typedRow ->
            calibration.updateState { it.copy(binFile = rev1.binFile, firstDraftWrite = FirstDraftWrite(rev0, rev1)) }
            assertFalse(vm.uiState.value.rows.first { it.id == "load-fuel" }.ticked, "tick stays while Rev. 1 is read")
            assertEquals(140.0, vm.uiState.value.rows.first { it.id == "load-fuel" }.newTop, "top stays while Rev. 1 is read")
            assertEquals(typedRow, vm.uiState.value.selected?.breakpoints?.first()?.new, "edited row stays while Rev. 1 is read")

            // Rev. 1 tables arrive with only load-ign moved; load-fuel stays unmoved and keeps what was typed.
            val moved = calibration.state.value.tables.map { (def, map) ->
                if (def.tableName != "IGN main") def to map
                else def to Map3d(arrayOf(10.0, 25.0, 45.0, 65.0, 85.0, 120.0), map.yAxis, map.zAxis)
            }
            calibration.updateState { it.copy(tables = moved, mapSource = rev1.binFile) }
            assertFalse(vm.uiState.value.rows.first { it.id == "load-fuel" }.ticked, "unmoved tick stays after Rev. 1 is read")
            assertEquals(140.0, vm.uiState.value.rows.first { it.id == "load-fuel" }.newTop, "unmoved top stays after Rev. 1 is read")
            assertEquals(typedRow, vm.uiState.value.selected?.breakpoints?.first()?.new, "unmoved edited row stays after Rev. 1 is read")
        }

    @Test
    fun `Range clears typed ticks, tops and breakpoints when Rev 0 opens again before Rev 1 maps arrive`(@TempDir dir: File) =
        rangePage(dir) { vm, calibration, rev0, rev1, typedRow ->
            val stock = calibration.state.value
            // Simulate StateFlow conflation dropping the intermediate mapSource = rev1 state:
            // Range sees binFile = rev1 (with Rev. 0 tables) followed immediately by stock (Rev. 0).
            calibration.updateState { it.copy(binFile = rev1.binFile, firstDraftWrite = FirstDraftWrite(rev0, rev1)) }
            calibration.updateState { stock }

            assertEquals(rev0, calibration.state.value.binFile, "premise: Rev. 0 is open again")
            val fuelRow = vm.uiState.value.rows.first { it.id == "load-fuel" }
            assertTrue(fuelRow.ticked, "typed untick must be cleared on Rev. 0 reopen")
            assertEquals(130.0, fuelRow.newTop, "typed top must be cleared back to logged peak (130)")
            assertNotEquals(typedRow, vm.uiState.value.selected?.breakpoints?.first()?.new, "typed breakpoints must be cleared")
        }

    // ── harnesses ───────────────────────────────────────────────────────────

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

    private fun kfzwSinglePage(
        dir: File,
        block: (KfzwViewModel, FakeCalibrationRepository, File, Draft) -> Unit
    ) {
        val rev0 = File(dir, "R0.bin").apply { writeBytes(ByteArray(1024)) }
        val rev1 = Draft("c-1", number = 1, parent = 0, binFile = File(dir, "R1.bin").apply { writeBytes(ByteArray(1024)) }, createdAt = Instant.EPOCH)
        val load = arrayOf(20.0, 60.0, 100.0, 140.0)
        val rpm = arrayOf(1000.0, 3000.0, 5000.0)
        val kfzwDef = fakeTableDef("KFZW", unit = "deg", rows = 3, cols = 4, xAddress = 0x100, yAddress = 0x120, zAddress = 0x200)
        val kfzw = kfzwDef to Map3d(load.copyOf(), rpm.copyOf(), Array(3) { Array(4) { STOCK_IGN } })
        val tables = listOf(kfzw)
        val calibration = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = rev0, mapSource = rev0)
        ).apply {
            assignSlot(CalibrationMapSlot.KFZW, kfzw)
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
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "kfzw-single-rev")
            val vm = scope.get<KfzwViewModel> { parametersOf(context) }
            try {
                val typed = Map3d(load.copyOf(), rpm.copyOf(), Array(3) { r -> Array(4) { c -> if (r == 0 && c == 0) TYPED_IGN else STOCK_IGN } })
                vm.updateSingleCalculated(typed)
                assertEquals(TYPED_IGN, vm.uiState.value.outputKfzw?.zAxis?.first()?.first(), "premise: single edit held")
                block(vm, calibration, rev0, rev1)
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koin.close()
        }
    }

    private fun rangePage(
        dir: File,
        block: (RangeViewModel, FakeCalibrationRepository, File, Draft, List<Double>) -> Unit
    ) {
        val bin = RangeSyntheticBin()
        val fuelLoad = bin.axis("fuel-load", 0x100, listOf(10, 20, 40, 60, 80, 100))
        val ignLoad = bin.axis("ign-load", 0x200, listOf(10, 25, 45, 65, 85, 100))
        val rpm = bin.axis("rpm", 0x300, listOf(1000, 2000, 3000))
        bin.map(
            "FUEL mass", 0x1000, fuelLoad, rpm,
            listOf(1000, 2000, 3000).map { n -> listOf(10, 20, 40, 60, 80, 100).map { it * 10 + n / 100 } },
            perCount = 0.001,
        )
        bin.map(
            "IGN main", 0x1100, ignLoad, rpm,
            listOf(listOf(40, 36, 30, 22, 16, 12), listOf(44, 40, 33, 26, 19, 15), listOf(48, 43, 37, 29, 22, 17)),
            perCount = 0.75, unit = "°CRK",
        )
        val spec = RangeSpec(
            axes = listOf(
                RangeAxisSpec("load-fuel", "Load · fuel mass", RangeQuantity.LOAD, "%", RangeAnchorAxis.X, { t -> t.filter { it.first.tableName == "FUEL mass" } }, "FUEL mass", "FUEL mass"),
                RangeAxisSpec("load-ign", "Load · ignition", RangeQuantity.LOAD, "%", RangeAnchorAxis.X, { t -> t.filter { it.first.tableName == "IGN main" } }, "IGN main", "IGN main"),
            ),
            kindOf = RangeSyntheticBin::kindByName,
        )
        val rev0 = bin.file
        val rev1 = Draft("car", number = 1, parent = 0, binFile = File(dir, "R1.bin").also { rev0.copyTo(it) }, createdAt = Instant.EPOCH)
        val calibration = FakeCalibrationRepository(bin.calibration().copy(mapSource = rev0))
        val logs = FakeLogSessionRepository().apply {
            nextKfmiopEnvelope = Kfmiop.LoggedEnvelopeSummary(
                wotSampleCount = 10, peakLoadPercent = 130.0, p95LoadPercent = 130.0, peakBoostMbarAbs = 2000.0,
                peakRpm = 3400.0, meanFupsrls = null, meanPbrintsMbar = null, currentLoadCeiling = null,
                currentRpmCeiling = null, exceedsCurrentLoadCeiling = false, exceedsCurrentRpmCeiling = false,
            )
        }
        val session = CarSession(
            context = CarContext.forPlatform(EcuPlatform.MED17),
            calibration = calibration,
            binWriter = bin.gateway(WriteTarget.ToNewDraft("car", number = 1, parent = 0)),
            settings = FakeCarSettingsRepository(),
            logs = logs,
            sharedAxes = FakeSharedAxisWorkspace(),
            workspace = FakeProjectWorkspaceRepository(),
            simulator = FakeSimulationGateway(),
            plotter = FakeLogPlotterRepository(),
            loggerGateway = FakeLoggerGateway(),
            exporter = FakeCalibrationExportGateway(),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
        )
        val vm = RangeViewModel(session, spec)
        try {
            vm.syncLogs("sig", listOf(File(dir, "run.csv")))
            vm.select("load-fuel")
            vm.setTicked("load-fuel", false)
            vm.setTop("load-fuel", "140")
            val keys = vm.uiState.value.selected!!.breakpoints.first().keys
            val typedRow = listOf(10.0, 22.0, 44.0, 70.0, 105.0, 140.0)
            vm.setBreakpoints("load-fuel", keys, typedRow)
            assertFalse(vm.uiState.value.rows.first { it.id == "load-fuel" }.ticked, "premise: untick held")
            assertEquals(140.0, vm.uiState.value.rows.first { it.id == "load-fuel" }.newTop, "premise: top held")
            assertEquals(typedRow, vm.uiState.value.selected!!.breakpoints.first().new, "premise: edited row held")
            block(vm, calibration, rev0, rev1, typedRow)
        } finally {
            vm.close()
        }
    }

    private companion object {
        const val STOCK_IGN = 15.0
        const val TYPED_IGN = 11.25
    }
}
