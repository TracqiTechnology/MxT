package di

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.CarContext
import data.project.CarHardware
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.mlhfm.HousingScaling
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import domain.port.OpenLoopFilterSettings
import domain.port.OpenLoopLogsOutcome
import domain.port.WidebandLogsOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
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
        val logs: FakeLogSessionRepository,
        val openLoop: () -> OpenLoopViewModel,
        /** Closed Loop as the app builds it again after the page was left. */
        val reopenClosedLoop: () -> ClosedLoopViewModel,
    ) {
        /** The flows of each MLHFM write the gateway took. */
        fun written() = gateway.writtenSingles.map { write -> write.second.zAxis.map { it[0] } }
    }

    private fun TestScope.closedLoop(
        onCarMm: Double?,
        inFileMm: Double?,
        file: Map3d = inFile,
        trims: Map<Header, List<Double>> = logs,
        mlofsKgH: Double = 0.0,
        block: Session.() -> Unit,
    ) {
        val bin = File("unused.bin")
        val pair = definition to file
        val calibration = FakeCalibrationRepository(CalibrationState(tables = listOf(pair), binFile = bin, mapSource = bin))
        calibration.assignSlot(CalibrationMapSlot.MLHFM, pair)
        val settings = FakeCarSettingsRepository(
            ClosedLoopFilterSettings(
                minThrottleAngle = 5.0, minRpm = 1000.0, maxDerivative = 500.0, mlofsKgH = mlofsKgH,
            ),
            initialHardware = CarHardware(mafHousingMm = onCarMm),
            initialOpenLoop = OpenLoopFilterSettings(
                minMe7Points = 10,
                minAfrPoints = 10,
                maxAfr = 20.0,
                cleanBinning = true,
                mlofsKgH = mlofsKgH,
            ),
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
            Session(
                vm = scope.get { parametersOf(context) },
                calibration = calibration,
                settings = settings,
                gateway = gateway,
                logs = logsRepo,
                openLoop = { scope.get { parametersOf(context) } },
                reopenClosedLoop = { scope.get { parametersOf(context) } },
            ).block()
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

    // ── between a write and the reread of the BIN ─────────────────────────

    /** A 12 s pull from 2500 rpm; fifteen samples at each of the curve's voltages, so every point is corrected alike. */
    private val pullSamples = 16 * 15
    private val pullRpm = List(pullSamples) { 2500.0 + it * 17.5 }

    private val openLoopMe7 = OpenLoopLogsOutcome(
        listOf(
            OpenLoopMe7Log(
                "me7",
                "me7.csv",
                mapOf(
                    Header.START_TIME_HEADER to listOf(0.0),
                    Header.TIME_STAMP_COLUMN_HEADER to List(pullSamples) { it * 0.05 },
                    Header.RPM_COLUMN_HEADER to pullRpm,
                    Header.THROTTLE_PLATE_ANGLE_HEADER to List(pullSamples) { 95.0 },
                    Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(pullSamples) { 0.0 },
                    Header.REQUESTED_LAMBDA_HEADER to List(pullSamples) { 1.0 },
                    Header.STFT_COLUMN_HEADER to List(pullSamples) { 1.0 },
                    Header.LTFT_COLUMN_HEADER to List(pullSamples) { 1.0 },
                    Header.MAF_VOLTAGE_HEADER to List(pullSamples) { 0.5 + (it / 15) * 0.25 },
                    Header.MAF_GRAMS_PER_SECOND_HEADER to List(pullSamples) { 40.0 + it },
                    Header.FUEL_INJECTOR_ON_TIME_HEADER to List(pullSamples) { 8.0 + it * 0.05 },
                    Header.BAROMETRIC_PRESSURE_HEADER to List(pullSamples) { 1013.0 },
                    Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(pullSamples) { 2100.0 },
                ),
            ),
        ),
    )

    /** The wideband beside [openLoopMe7], reading [leanBy] times the requested mixture. */
    private fun wideband(id: String, leanBy: Double) = WidebandLogsOutcome(
        listOf(
            OpenLoopWidebandLog(
                id,
                "$id.csv",
                mapOf(
                    AfrLogFileContract.START_TIME to listOf(0.0),
                    AfrLogFileContract.TIMESTAMP to List(pullSamples) { it * 0.05 },
                    AfrLogFileContract.RPM_HEADER to pullRpm,
                    AfrLogFileContract.TPS_HEADER to List(pullSamples) { 95.0 },
                    AfrLogFileContract.AFR_HEADER to List(pullSamples) { 14.7 * leanBy },
                    AfrLogFileContract.BOOST_HEADER to List(pullSamples) { 16.0 },
                ),
            ),
        ),
    )

    private fun closedLoopTrims(trim: Double): Map<Header, List<Double>> =
        trimmedByTenPercent + (Header.STFT_COLUMN_HEADER to List(16 * 10) { trim })

    /** A loop's page, as far as its write band goes. */
    private interface Page {
        val effective: Map3d?
        val refusal: String?
        fun write(): BinWriteOutcome?
        fun chooseLog()
        fun autoFit()
        fun edit(curve: Map3d)
        fun setCar(mm: Double?)
        fun setFile(mm: Double)

        /** Logs that read +20 % instead of +10 %. */
        fun pickOtherLogs()
    }

    private enum class Loop { CLOSED, OPEN }

    private fun TestScope.page(session: Session, loop: Loop): Page = when (loop) {
        Loop.CLOSED -> {
            pickLogs(session.vm)
            object : Page {
                override val effective get() = session.vm.uiState.value.effectiveMlhfm
                override val refusal get() = session.vm.uiState.value.writeRefusal
                override fun write() = session.vm.writeMlhfmToDraft()
                override fun chooseLog() = session.vm.chooseCurve(CurveChoice.LOG)
                override fun autoFit() = session.vm.applyAutoFit(1)
                override fun edit(curve: Map3d) = session.vm.editMlhfm(curve)
                override fun setCar(mm: Double?) = session.vm.setHousingOnCar(mm)
                override fun setFile(mm: Double) = session.vm.setHousingInFile(mm)
                override fun pickOtherLogs() {
                    session.logs.nextClosedLoopOutcome = ClosedLoopLogOutcome.Loaded(closedLoopTrims(1.20))
                    session.vm.onToolLogsChanged("rev0:log2", listOf(File("other.csv")), "Rev. 0", hasLogs = true)
                }
            }
        }
        Loop.OPEN -> {
            val vm = session.openLoop()
            session.logs.nextOpenLoopOutcome = openLoopMe7
            session.logs.nextWidebandOutcome = wideband("afr", 1.10)
            vm.onMe7ToolLogsChanged("rev0:me7", listOf(File("me7.csv")))
            vm.onAfrToolLogsChanged("rev0:afr", listOf(File("afr.csv")))
            advanceUntilIdle()
            object : Page {
                override val effective get() = vm.uiState.value.effectiveMlhfm
                override val refusal get() = vm.uiState.value.writeRefusal
                override fun write() = vm.writeFromMlhfmTab()
                override fun chooseLog() = vm.chooseCurve(CurveChoice.LOG)
                override fun autoFit() = vm.autoFitPolynomial(1)
                override fun edit(curve: Map3d) = vm.editMlhfm(curve)
                override fun setCar(mm: Double?) = vm.setHousingOnCar(mm)
                override fun setFile(mm: Double) = vm.setHousingInFile(mm)
                override fun pickOtherLogs() {
                    session.logs.nextWidebandOutcome = wideband("lean", 1.20)
                    vm.onAfrToolLogsChanged("rev0:lean", listOf(File("lean.csv")))
                }
            }
        }
    }

    /** The write is in the BIN and the calibration knows it, but has not read it again. */
    private fun Session.writeLanded() =
        calibration.updateState { it.copy(writeCommit = gateway.commitCount.value) }

    private fun Session.readAgain(written: Map3d) {
        calibration.slotMaps[CalibrationMapSlot.MLHFM] = definition to written
        calibration.updateState { it.copy(tables = listOf(definition to written), readCommit = it.writeCommit) }
    }

    private fun assertFlows(expected: (Int) -> Double, actual: List<Double>?, message: String) {
        val values = assertNotNull(actual, "$message: no curve")
        values.forEachIndexed { row, value -> assertEquals(expected(row), value, 1e-6, "$message, row $row") }
    }

    /**
     * What happens between the write and the reread, and what the page holds after it: the factor on the written
     * curve for its starting curve (null when there is nothing to move), and the trim of the logs then picked.
     */
    private enum class Change(val startingFactor: Double?, val trim: Double, val apply: Page.() -> Unit) {
        CAR_CHANGED(64.0 / 81.0, 1.10, { setCar(80.0) }),
        CAR_CLEARED(null, 1.10, { setCar(null) }),
        FILE_CHANGED(null, 1.10, { setFile(70.0) }),
        OTHER_LOGS(null, 1.20, { pickOtherLogs() }),
    }

    @Test
    fun `both loops can write when the latest snapshot equals the one on screen`() {
        assertAll(Loop.entries.map { loop ->
            Executable {
                runTest {
                    closedLoop(onCarMm = 90.0, inFileMm = 60.0, trims = trimmedByTenPercent) {
                        val page = page(this, loop)
                        val applied = calibration.state.value
                        // A publish followed by a return to the previous value can conflate to no UI update.
                        calibration.pendingDelivery = applied.copy()

                        assertEquals(BinWriteOutcome.Success, page.write(), "$loop still has the current curve")
                        assertFlows({ 90.0 * (it + 1) }, written().single(), "$loop writes the current starting curve")
                    }
                }
            }
        })
    }

    @Test
    fun `both loops auto-fit above the configured MLOFS when housings differ`() {
        assertAll(Loop.entries.map { loop ->
            Executable {
                runTest {
                    // The file carries a detectable 200 kg/h offset; the filter explicitly holds 340 kg/h.
                    val file = curve { 200.0 + 5.0 * it * it }
                    closedLoop(onCarMm = 90.0, inFileMm = 60.0, file = file, trims = trimmedByTenPercent, mlofsKgH = 340.0) {
                        val page = page(this, loop)
                        page.chooseLog()
                        val correction = assertNotNull(page.effective).flows()
                        assertEquals(220.0, correction[2], "$loop keeps this row below the configured offset")

                        page.autoFit()

                        val fitted = assertNotNull(page.effective).flows()
                        assertEquals(220.0, fitted[2], "$loop auto-fit preserves the same row")
                        assertNotEquals(correction.last(), fitted.last(), "$loop applies the fit above the offset")
                    }
                }
            }
        })
    }

    /** What the band wrote: the 90 mm starting curve, or the log correction edited to 108 kg/h at the first cell. */
    private enum class Written(val firstFlow: Double) { STARTING(90.0), EDITED_LOG(108.0) }

    @Test
    fun `Closed Loop protects the reread after writing a starting curve`() =
        rereadScenarios(Loop.CLOSED, Written.STARTING)

    @Test
    fun `Closed Loop protects the reread after writing an edited log correction`() =
        rereadScenarios(Loop.CLOSED, Written.EDITED_LOG)

    @Test
    fun `Open Loop protects the reread after writing a starting curve`() =
        rereadScenarios(Loop.OPEN, Written.STARTING)

    @Test
    fun `Open Loop protects the reread after writing an edited log correction`() =
        rereadScenarios(Loop.OPEN, Written.EDITED_LOG)

    private fun rereadScenarios(loop: Loop, written: Written) =
        assertAll(Change.entries.map { change ->
            Executable {
                assertAll("After $change", Executable {
                    runTest { betweenWriteAndReread(loop, written, change) }
                })
            }
        })

    private fun TestScope.betweenWriteAndReread(loop: Loop, what: Written, change: Change) {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0, trims = trimmedByTenPercent) {
            val page = page(this, loop)
            val curveWritten = { row: Int -> what.firstFlow * (row + 1) }
            if (what == Written.EDITED_LOG) {
                page.chooseLog()
                page.edit(curve(curveWritten))
            }
            page.write()
            assertFlows(curveWritten, written().singleOrNull(), "The first write")
            writeLanded()
            assertEquals("Reading the BIN…", page.refusal)

            change.apply(page)
            advanceUntilIdle()

            assertEquals("Reading the BIN…", page.refusal, "Still not read again")
            page.write()
            assertEquals(1, written().size, "A second write out of the old bytes")

            readAgain(gateway.writtenSingles.single().second)

            // Before the new correction is ready: only a curve of the BIN just read, or nothing, with the reason.
            val starting = change.startingFactor?.let { factor -> { row: Int -> curveWritten(row) * factor } }
            if (starting != null) assertFlows(starting, page.effective?.flows(), "Right after the reread")
            else assertNull(page.effective, "Right after the reread")
            if (starting == null || loop == Loop.OPEN) {
                assertEquals("Reading the logs", page.refusal)
                page.write()
                assertEquals(1, written().size, "A write before the correction is ready")
            } else {
                assertNull(page.refusal)
            }

            advanceUntilIdle()

            assertNull(page.refusal)
            val corrected = { row: Int -> (starting?.invoke(row) ?: curveWritten(row)) * change.trim }
            if (starting != null) {
                assertFlows(starting, page.effective?.flows(), "It opens on the starting curve")
                page.chooseLog()
            }
            page.write()
            assertEquals(2, written().size)
            assertFlows(corrected, written().last(), "What the band writes after the reread")
        }
    }

    @Test
    fun `Closed Loop records a reread published during the preceding curve lookup`() = runTest {
        rereadDuringLookup(Loop.CLOSED)
    }

    @Test
    fun `Open Loop records a reread published during the preceding curve lookup`() = runTest {
        rereadDuringLookup(Loop.OPEN)
    }

    private fun TestScope.rereadDuringLookup(loop: Loop) {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0, trims = trimmedByTenPercent) {
            if (loop == Loop.OPEN) vm.close()
            val page = page(this, loop)
            page.write()
            assertFlows({ 90.0 * (it + 1) }, written().single(), "The starting curve written")
            writeLanded()
            advanceUntilIdle()
            assertEquals("Reading the BIN…", page.refusal)

            calibration.afterMapLookup = {
                calibration.afterMapLookup = null
                readAgain(onNinety)
            }
            calibration.updateState { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
            advanceUntilIdle()

            assertNull(calibration.afterMapLookup, "The reread arrived between map resolution and use")
            assertEquals(90.0, savedFor(onNinety), "The housing was recorded for the curve in the reread")
            assertNull(page.refusal)
        }
    }

    @Test
    fun `a finished BIN reread does not reopen either band until the page applies it`() {
        assertAll(Loop.entries.map { loop ->
            Executable {
                runTest {
                    closedLoop(onCarMm = 90.0, inFileMm = 60.0, trims = trimmedByTenPercent) {
                        val page = page(this, loop)
                        gateway.afterSingleWrite = {
                            val commit = gateway.commitCount.value
                            calibration.pendingDelivery = calibration.state.value.copy(
                                tables = listOf(definition to onNinety), readCommit = commit, writeCommit = commit,
                            )
                        }
                        assertEquals(BinWriteOutcome.Success, page.write())
                        assertEquals("Reading the BIN…", page.refusal, "$loop still shows the old curve")
                        calibration.pendingDelivery = null
                        writeLanded()
                        readAgain(onNinety)
                        advanceUntilIdle()

                        assertEquals(90.0, savedFor(onNinety))
                        assertNull(page.refusal)
                    }
                }
            }
        })
    }

    @Test
    fun `neither loop writes its old proposal over a newly read BIN even with no housing set`() {
        assertAll(Loop.entries.map { loop ->
            Executable {
                runTest {
                    closedLoop(onCarMm = null, inFileMm = null, trims = trimmedByTenPercent) {
                        val page = page(this, loop)
                        val replacement = curve { 55.0 * (it + 1) }
                        val reread = calibration.state.value.copy(
                            tables = listOf(definition to replacement), readCommit = 1L, writeCommit = 1L,
                        )
                        calibration.slotMaps[CalibrationMapSlot.MLHFM] = definition to replacement
                        calibration.pendingDelivery = reread

                        assertEquals(BinWriteOutcome.Error("Reading the BIN…"), page.write(), "$loop still shows the old curve")
                        assertEquals(emptyList(), written())

                        calibration.pendingDelivery = null
                        calibration.updateState { reread }
                        advanceUntilIdle()
                        assertEquals(BinWriteOutcome.Success, page.write())
                        assertFlows({ 60.5 * (it + 1) }, written().single(), "$loop writes from the new curve")
                    }
                }
            }
        })
    }

    @Test
    fun `the loop that did not write drops its correction of the old bytes too`() = runTest {
        // The same housing on both sides, so the pair on the page stays 90 and 90 across the write.
        closedLoop(onCarMm = 90.0, inFileMm = 90.0, trims = trimmedByTenPercent) {
            val open = page(this, Loop.OPEN)
            val closed = page(this, Loop.CLOSED)
            assertFlows({ 44.0 * (it + 1) }, open.effective?.flows(), "Open Loop before the write")

            closed.edit(curve { 108.0 * (it + 1) })
            closed.write()
            writeLanded()
            assertEquals("Reading the BIN…", open.refusal)
            settings.recordMlhfmHousing(HousingScaling.curveKey(definition, curve { 108.0 * (it + 1) }), 90.0)
            readAgain(gateway.writtenSingles.single().second)

            assertNull(open.effective)
            assertEquals("Reading the logs", open.refusal)
            advanceUntilIdle()
            assertFlows({ 118.8 * (it + 1) }, open.effective?.flows(), "Open Loop after the reread")
        }
    }

    @Test
    fun `a page left during the reread keeps the write it is waiting for`() = runTest {
        closedLoop(onCarMm = 90.0, inFileMm = 60.0) {
            vm.writeMlhfmToDraft()
            // Gone to Setup to clear the car's housing, before the calibration has even heard of the write.
            vm.close()
            settings.updateHardware { it.copy(mafHousingMm = null) }
            val back = reopenClosedLoop()
            advanceUntilIdle()

            assertEquals("Reading the BIN…", back.uiState.value.writeRefusal)
            back.writeMlhfmToDraft()
            assertEquals(1, written().size)

            writeLanded()
            readAgain(gateway.writtenSingles.single().second)
            advanceUntilIdle()

            assertEquals(90.0, savedFor(onNinety))
            assertNull(back.uiState.value.writeRefusal)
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
