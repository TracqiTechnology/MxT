package di

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.CarContext
import data.project.CarHardware
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.mlhfm.HousingScaling
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import ui.screens.closedloop.ClosedLoopViewModel
import ui.screens.fueling.CurveChoice
import ui.screens.openloop.OpenLoopViewModel
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The MAF housing on Closed Loop: what is scaled, what the logs correct, and when a written curve is remembered. */
@OptIn(ExperimentalCoroutinesApi::class)
class MlhfmHousingViewModelTest {

    private val volts = Array(16) { 0.5 + it * 0.25 }
    private val definition = fakeTableDef("MLHFM", "MAF Transfer Function", "kg/h", rows = 16, cols = 1)

    private fun curve(flows: (Int) -> Double) = Map3d(emptyArray(), volts, Array(16) { arrayOf(flows(it)) })

    /** 40, 80, 120 … kg/h. */
    private val inFile = curve { 40.0 * (it + 1) }

    /** The same curve from 60 mm on 90 mm: 2.25 times as much. */
    private val onNinety = curve { 90.0 * (it + 1) }

    private fun Map3d.flows() = zAxis.map { it[0] }

    private val logs: Map<Header, List<Double>> = run {
        val samples = 80
        mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(samples) { it * 0.1 },
            Header.MAF_VOLTAGE_HEADER to List(samples) { 1.0 + (it % 8) * 0.25 },
            Header.RPM_COLUMN_HEADER to List(samples) { 2500.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(samples) { 25.0 },
            Header.STFT_COLUMN_HEADER to List(samples) { 1.06 },
            Header.LTFT_COLUMN_HEADER to List(samples) { 1.02 },
            Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(samples) { 1.0 },
        )
    }

    private class Session(
        val vm: ClosedLoopViewModel,
        val calibration: FakeCalibrationRepository,
        val settings: FakeCarSettingsRepository,
        val gateway: FakeBinWriteGateway,
        val openLoop: () -> OpenLoopViewModel,
    ) {
        /** The flows of each MLHFM write the gateway took. */
        fun written() = gateway.writtenSingles.map { write -> write.second.zAxis.map { it[0] } }
    }

    private fun TestScope.closedLoop(
        onCarMm: Double?,
        inFileMm: Double?,
        file: Map3d = inFile,
        trims: Map<Header, List<Double>> = logs,
        block: Session.() -> Unit,
    ) {
        val bin = File("unused.bin")
        val pair = definition to file
        val calibration = FakeCalibrationRepository(CalibrationState(tables = listOf(pair), binFile = bin, mapSource = bin))
        calibration.assignSlot(CalibrationMapSlot.MLHFM, pair)
        val settings = FakeCarSettingsRepository(
            ClosedLoopFilterSettings(minThrottleAngle = 5.0, minRpm = 1000.0, maxDerivative = 500.0),
            initialHardware = CarHardware(mafHousingMm = onCarMm),
        )
        inFileMm?.let { settings.recordMlhfmHousing(HousingScaling.curveKey(definition, file), it) }
        val logsRepo = FakeLogSessionRepository().apply { nextClosedLoopOutcome = ClosedLoopLogOutcome.Loaded(trims) }
        val gateway = FakeBinWriteGateway(WriteTarget.ToNewDraft("cl-housing", 1, 0))
        val app = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    calibration,
                    binWriter = gateway,
                    settings = settings,
                ) { logsRepo },
            ),
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "cl-housing")
            Session(scope.get { parametersOf(context) }, calibration, settings, gateway) {
                scope.get { parametersOf(context) }
            }.block()
            scope.close()
        } finally {
            app.close()
        }
    }

    private fun TestScope.pickLogs(vm: ClosedLoopViewModel) {
        vm.onToolLogsChanged("rev0:log1", listOf(File("log.csv")), "Rev. 0", hasLogs = true)
        advanceUntilIdle()
    }

    /** The BIN is read again after a write, holding [written]. */
    private fun TestScope.reread(session: Session, written: Map3d) {
        session.calibration.publishReread(CalibrationMapSlot.MLHFM, definition to written)
        advanceUntilIdle()
    }

    private fun Session.savedFor(curve: Map3d) = settings.mlhfmHousingByCurve.value[HousingScaling.curveKey(definition, curve)]

    @Test
    fun `without logs the file's curve moved to the car's housing is what a write offers`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            val state = vm.uiState.value
            assertEquals(onNinety.flows(), assertNotNull(state.startingMlhfm).flows())
            assertEquals(onNinety.flows(), assertNotNull(state.effectiveMlhfm).flows())
            assertEquals(inFile.flows(), state.mlhfmPair?.second?.flows(), "The file's curve is shown unchanged")
            assertEquals(2.25, state.housing.areaRatio)
        }
    }

    @Test
    fun `an unknown file housing, or the same one, moves nothing`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = null) {
            assertNull(vm.uiState.value.startingMlhfm)
            assertNull(vm.uiState.value.effectiveMlhfm)
        }
        closedLoop(onCarMm = 90.0, inFileMm = 90.0) {
            assertNull(vm.uiState.value.startingMlhfm)
        }
        closedLoop(onCarMm = null, inFileMm = 60.0) {
            assertNull(vm.uiState.value.startingMlhfm)
        }
    }

    @Test
    fun `trims correct the moved curve, and the file's curve once the housing is back`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            pickLogs(vm)
            val correction = assertNotNull(vm.uiState.value.correction)
            assertEquals(onNinety.flows(), correction.inputMlhfm.flows())
            assertEquals(onNinety.flows(), assertNotNull(vm.uiState.value.startingMlhfm).flows(), "No trim on the starting curve")

            vm.editMlhfm(curve { 1.0 })
            vm.setHousingOnCar(60.0)
            advanceUntilIdle()

            assertNull(vm.uiState.value.startingMlhfm)
            assertNull(vm.uiState.value.editedMlhfm, "An edit of the other housing's curve is gone")
            assertEquals(inFile.flows(), assertNotNull(vm.uiState.value.correction).inputMlhfm.flows())
        }
    }

    @Test
    fun `the curve read back after a write is saved as the car's housing and not moved again`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            vm.writeMlhfmToDraft()
            reread(this, onNinety)

            assertEquals(90.0, savedFor(onNinety))
            assertEquals(60.0, savedFor(inFile))
            assertNull(vm.uiState.value.startingMlhfm)
            assertNull(vm.uiState.value.effectiveMlhfm)
        }
    }

    @Test
    fun `a BIN that reads back some other curve is not taken for the one offered`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            val other = curve { 55.0 * (it + 1) }
            reread(this, other)

            assertNull(savedFor(other))
            assertNull(vm.uiState.value.startingMlhfm, "Its housing is not known")
        }
    }

    @Test
    fun `a written curve already saved for another housing is not claimed for the car's`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            vm.writeMlhfmToDraft()
            settings.recordMlhfmHousing(HousingScaling.curveKey(definition, onNinety), 70.0)
            advanceUntilIdle()

            reread(this, onNinety)

            assertEquals(70.0, savedFor(onNinety))
            assertEquals("This curve is already saved as 70 mm", vm.uiState.value.housing.error)
        }
    }

    @Test
    fun `a curve that carries the 200 offset is scaled above it, with no MLOFS typed in the filter`() = runTest {
        val withOffset = curve { 200.0 + 40.0 * it }
        closedLoop(onCarMm = 90.0, inFileMm = 60.0, file = withOffset) {
            assertEquals(curve { 200.0 + 90.0 * it }.flows(), vm.uiState.value.startingMlhfm?.flows())
        }
    }

    @Test
    fun `an edit can be pasted over the moved curve before any log`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            val pasted = curve { 100.0 + it }

            assertNull(vm.pasteMlhfm(pasted))

            assertContentEquals(volts, assertNotNull(vm.uiState.value.effectiveMlhfm).yAxis)
            assertEquals(pasted.flows(), vm.uiState.value.effectiveMlhfm?.flows())
        }
    }

    // ── what the band writes ──────────────────────────────────────────────

    /** Every voltage of the curve, ten times over, with the mixture trimmed by +10 %. */
    private val trimmedByTenPercent: Map<Header, List<Double>> = run {
        val samples = 16 * 10
        mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(samples) { it * 0.1 },
            Header.MAF_VOLTAGE_HEADER to List(samples) { 0.5 + (it / 10) * 0.25 },
            Header.RPM_COLUMN_HEADER to List(samples) { 2500.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(samples) { 25.0 },
            Header.STFT_COLUMN_HEADER to List(samples) { 1.10 },
            Header.LTFT_COLUMN_HEADER to List(samples) { 1.0 },
            Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(samples) { 1.0 },
        )
    }

    @Test
    fun `with logs already picked a new housing shows and writes the starting curve without their trims`() = runTest {
        closedLoop(onCarMm = null, inFileMm = 60.0) {
            pickLogs(vm)
            assertNotNull(vm.uiState.value.correction)

            vm.setHousingOnCar(90.0)
            advanceUntilIdle()

            assertEquals(onNinety.flows(), vm.uiState.value.effectiveMlhfm?.flows())
            assertEquals(BinWriteOutcome.Success, vm.writeMlhfmToDraft())
            assertEquals(listOf(onNinety.flows()), written())
        }
    }

    @Test
    fun `an unknown file housing writes nothing, not even the curve the logs corrected`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = null) {
            pickLogs(vm)

            vm.writeMlhfmToDraft()

            assertEquals(emptyList(), written())
        }
    }

    @Test
    fun `the 200 offset the curve carries is left out of the trim as well as of the scaling`() = runTest {
        // 200, 240, 280 … kg/h, the offset in the values and none in the filter.
        val withOffset = curve { 200.0 + 40.0 * it }
        closedLoop(onCarMm = 90.0, inFileMm = 60.0, file = withOffset, trims = trimmedByTenPercent) {
            pickLogs(vm)

            // 240 becomes 200 + 40 × 2.25 = 290 on the housing, and 200 + 90 × 1.1 = 299 with the trim; not 319.
            val corrected = assertNotNull(vm.uiState.value.correction).correctedMlhfm.flows()
            assertEquals(299.0, corrected[1], 1e-6)
            assertEquals(200.0, corrected[0], 1e-6)
        }
    }

    @Test
    fun `a housing changed before the BIN is read again does not lose the written curve`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            vm.writeMlhfmToDraft()
            vm.setHousingOnCar(80.0)
            advanceUntilIdle()

            reread(this, onNinety)

            assertEquals(90.0, savedFor(onNinety))
            assertEquals(80.0, settings.hardware.value.mafHousingMm)
        }
    }

    @Test
    fun `no second write goes out of the old bytes while the BIN is being read again`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            vm.writeMlhfmToDraft()

            assertNotEquals(BinWriteOutcome.Success, vm.writeMlhfmToDraft())
            assertEquals(1, written().size)
        }
    }

    @Test
    fun `a written curve whose housing cannot be saved says so and writes nothing more until the housing is known`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            vm.writeMlhfmToDraft()
            settings.housingRecordFailure = java.io.IOException("disk full")

            reread(this, onNinety)

            val error = assertNotNull(vm.uiState.value.housing.error)
            assertTrue(error.contains("MLHFM was written") && error.contains("disk full"), error)
            assertNull(vm.uiState.value.housing.inFileMm, "Its housing is not guessed")
            vm.writeMlhfmToDraft()
            assertEquals(1, written().size)
        }
    }

    @Test
    fun `Open Loop shows the starting curve without a wideband log and writes nothing`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            val open = openLoop()
            advanceUntilIdle()
            assertEquals(onNinety.flows(), open.uiState.value.effectiveMlhfm?.flows())

            open.writeFromMlhfmTab()

            assertEquals(emptyList(), written())
        }
    }

    @Test
    fun `the tuner chooses the log correction, and its trims are applied to the written curve only once`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0, trims = trimmedByTenPercent) {
            pickLogs(vm)
            assertEquals(onNinety.flows(), vm.uiState.value.effectiveMlhfm?.flows(), "It opens on the starting curve")

            vm.chooseCurve(CurveChoice.LOG)
            val corrected = assertNotNull(vm.uiState.value.effectiveMlhfm)
            assertEquals(90.0 * 1.1, corrected.flows()[0], 1e-6)
            assertEquals(BinWriteOutcome.Success, vm.writeMlhfmToDraft())
            assertEquals(listOf(corrected.flows()), written())

            reread(this, corrected)

            assertEquals(90.0, savedFor(corrected))
            assertNull(vm.uiState.value.startingMlhfm)
            assertEquals(corrected.flows(), vm.uiState.value.effectiveMlhfm?.flows())
        }
    }

    @Test
    fun `the chosen log correction of a curve with its offset writes 299, not 319`() = runTest {
        val withOffset = curve { 200.0 + 40.0 * it }
        closedLoop(onCarMm = 90.0, inFileMm = 60.0, file = withOffset, trims = trimmedByTenPercent) {
            pickLogs(vm)
            vm.chooseCurve(CurveChoice.LOG)

            assertEquals(BinWriteOutcome.Success, vm.writeMlhfmToDraft())

            assertEquals(299.0, written().single()[1], 1e-6)
        }
    }

    @Test
    fun `an edit belongs to the curve it was made on, and a new housing goes back to the starting curve`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            pickLogs(vm)
            val edit = curve { 7.0 * (it + 1) }
            vm.editMlhfm(edit)

            vm.chooseCurve(CurveChoice.LOG)
            assertNotEquals(edit.flows(), vm.uiState.value.effectiveMlhfm?.flows())
            vm.chooseCurve(CurveChoice.STARTING)
            assertEquals(edit.flows(), vm.uiState.value.effectiveMlhfm?.flows())

            vm.chooseCurve(CurveChoice.LOG)
            vm.setHousingOnCar(80.0)
            advanceUntilIdle()

            assertEquals(CurveChoice.STARTING, vm.uiState.value.curveChoice)
            assertNull(vm.uiState.value.editedStarting)
        }
    }

    @Test
    fun `saving the housing again records it without writing the BIN again`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            vm.writeMlhfmToDraft()
            settings.housingRecordFailure = java.io.IOException("disk full")
            reread(this, onNinety)
            assertTrue(vm.uiState.value.housing.canRetry)

            settings.housingRecordFailure = null
            vm.retryHousingSave()
            advanceUntilIdle()

            assertEquals(90.0, savedFor(onNinety))
            assertEquals(90.0, vm.uiState.value.housing.inFileMm)
            assertNull(vm.uiState.value.housing.error)
            assertEquals(1, written().size)
        }
    }
}
