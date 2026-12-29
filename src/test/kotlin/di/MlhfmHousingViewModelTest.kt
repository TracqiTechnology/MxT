package di

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.CarHardware
import data.project.draft.Draft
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
import ui.screens.maf.MafViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The MAF housing on the MAF page: what is scaled, what the logs correct, and when a written curve is remembered. */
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

    private val carId = "car-1"
    private val car = Car(id = carId, customerId = "c-1", name = "Car", family = EcuPlatform.ME7, createdAt = "2026-01-01T00:00:00Z")
    private val draft = WriteTarget.ToDraft(
        Draft(carId = carId, number = 1, parent = 0, binFile = File("draft.bin"), createdAt = Instant.EPOCH)
    )

    private inner class Session(
        val vm: MafViewModel,
        val calibration: FakeCalibrationRepository,
        val settings: FakeCarSettingsRepository,
        val gateway: FakeBinWriteGateway,
        val logs: FakeLogSessionRepository,
        /** The page as the app builds it again after it was left. */
        val reopen: () -> MafViewModel,
    ) {
        /** The flows of each MLHFM write the gateway took. */
        fun written() = gateway.writtenBatches.map { batch -> batch.second.single().second.flows() }

        /** The BIN of revision [number], which holds [curve]. */
        fun revision(number: Int, curve: Map3d) {
            val bin = File("r$number.bin")
            calibration.revisionBins[carId to number] = bin
            calibration.binTables[bin] = listOf(definition to curve)
        }
    }

    private fun TestScope.mafPage(
        onCarMm: Double?,
        inFileMm: Double?,
        file: Map3d = inFile,
        trims: Map<Header, List<Double>> = logs,
        mlofsKgH: Double = 0.0,
        target: WriteTarget = WriteTarget.ToNewDraft("cl-housing", 1, 0),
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
        val gateway = FakeBinWriteGateway(target)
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
            val context = CarContext.forPlatform(EcuPlatform.ME7, car)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "cl-housing")
            Session(
                vm = scope.get { parametersOf(context) },
                calibration = calibration,
                settings = settings,
                gateway = gateway,
                logs = logsRepo,
                reopen = { scope.get { parametersOf(context) } },
            ).apply { revision(0, file) }.block()
            scope.close()
        } finally {
            app.close()
        }
    }

    /** What the screen does with the ticked logs, here one log of revision [revision]. */
    private fun TestScope.pickLogs(vm: MafViewModel, revision: Int = 0) {
        vm.onLogsChanged("rev$revision:log", listOf(pickedLog(File("log.csv"), revision)), "Rev. $revision")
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
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            val state = vm.uiState.value
            assertEquals(onNinety.flows(), assertNotNull(state.startingMlhfm).flows())
            assertEquals(onNinety.flows(), assertNotNull(state.effectiveMlhfm).flows())
            assertEquals(inFile.flows(), state.mlhfmPair?.second?.flows(), "The file's curve is shown unchanged")
            assertEquals(2.25, state.housing.areaRatio)
        }
    }

    @Test
    fun `an unknown file housing, or the same one, moves nothing`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = null) {
            assertNull(vm.uiState.value.startingMlhfm)
            assertNull(vm.uiState.value.effectiveMlhfm)
        }
        mafPage(onCarMm = 90.0, inFileMm = 90.0) {
            assertNull(vm.uiState.value.startingMlhfm)
        }
        mafPage(onCarMm = null, inFileMm = 60.0) {
            assertNull(vm.uiState.value.startingMlhfm)
        }
    }

    @Test
    fun `logs correct nothing while the curve is moved, and the file's curve once the housing is back`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            pickLogs(vm)
            assertNull(vm.uiState.value.correction)
            assertEquals(onNinety.flows(), assertNotNull(vm.uiState.value.effectiveMlhfm).flows(), "No trim on the starting curve")

            vm.editMlhfm(curve { 1.0 })
            vm.setHousingOnCar(60.0)
            advanceUntilIdle()

            assertNull(vm.uiState.value.startingMlhfm)
            assertNull(vm.uiState.value.editedMlhfm, "An edit of the other housing's curve is gone")
            pickLogs(vm)
            assertEquals(inFile.flows(), assertNotNull(vm.uiState.value.correction).inputMlhfm.flows())
        }
    }

    @Test
    fun `the curve read back after a write is saved as the car's housing and not moved again`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            vm.write()
            reread(this, onNinety)

            assertEquals(90.0, savedFor(onNinety))
            assertEquals(60.0, savedFor(inFile))
            assertNull(vm.uiState.value.startingMlhfm)
            assertNull(vm.uiState.value.effectiveMlhfm)
        }
    }

    @Test
    fun `a BIN that reads back some other curve is not taken for the one offered`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            val other = curve { 55.0 * (it + 1) }
            reread(this, other)

            assertNull(savedFor(other))
            assertNull(vm.uiState.value.startingMlhfm, "Its housing is not known")
        }
    }

    @Test
    fun `a written curve already saved for another housing is not claimed for the car's`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            vm.write()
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
        mafPage(onCarMm = 90.0, inFileMm = 60.0, file = withOffset) {
            assertEquals(curve { 200.0 + 90.0 * it }.flows(), vm.uiState.value.startingMlhfm?.flows())
        }
    }

    @Test
    fun `an edit can be pasted over the moved curve before any log`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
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
    fun `the filter's MLOFS is left out of the trim, on the page and in the write`() = runTest {
        // 200, 240, 280 … kg/h with the offset in the values.
        val withOffset = curve { 200.0 + 40.0 * it }
        mafPage(
            onCarMm = 90.0, inFileMm = 90.0, file = withOffset, trims = trimmedByTenPercent, mlofsKgH = 200.0,
        ) {
            pickLogs(vm)

            // 240 becomes 200 + 40 × 1.1 = 244, not 264.
            val corrected = assertNotNull(vm.uiState.value.correction).correctedMlhfm.flows()
            assertEquals(244.0, corrected[1], 1e-6)
            assertEquals(200.0, corrected[0], 1e-6)

            assertEquals(BinWriteOutcome.Success, vm.write())
            assertEquals(244.0, written().single()[1], 1e-6)
        }
    }

    @Test
    fun `with logs already picked a new housing shows and writes the starting curve without their trims`() = runTest {
        mafPage(onCarMm = null, inFileMm = 60.0) {
            pickLogs(vm)
            assertNotNull(vm.uiState.value.correction)

            vm.setHousingOnCar(90.0)
            advanceUntilIdle()

            assertEquals(onNinety.flows(), vm.uiState.value.effectiveMlhfm?.flows())
            assertEquals(BinWriteOutcome.Success, vm.write())
            assertEquals(listOf(onNinety.flows()), written())
        }
    }

    @Test
    fun `an unknown file housing writes nothing, not even the curve the logs corrected`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = null) {
            pickLogs(vm)

            // The logs are kept and correct the file's curve; which housing that curve is for is still to be said.
            assertEquals(0, vm.uiState.value.logsOfAnotherHousing)
            assertNotNull(vm.uiState.value.correction)
            assertEquals(BinWriteOutcome.Error("Choose the MAF housing the file's MLHFM was made for"), vm.write())
            assertEquals(emptyList(), written())
        }
    }

    @Test
    fun `a housing changed before the BIN is read again does not lose the written curve`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            vm.write()
            vm.setHousingOnCar(80.0)
            advanceUntilIdle()

            reread(this, onNinety)

            assertEquals(90.0, savedFor(onNinety))
            assertEquals(80.0, settings.hardware.value.mafHousingMm)
        }
    }

    @Test
    fun `no second write goes out of the old bytes while the BIN is being read again`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            vm.write()

            assertEquals(BinWriteOutcome.Error("Reading the BIN…"), vm.write())
            assertEquals(1, written().size)
        }
    }

    @Test
    fun `a written curve whose housing cannot be saved says so and writes nothing more until the housing is known`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            vm.write()
            settings.housingRecordFailure = java.io.IOException("disk full")

            reread(this, onNinety)

            val error = assertNotNull(vm.uiState.value.housing.error)
            assertTrue(error.contains("MLHFM was written") && error.contains("disk full"), error)
            assertNull(vm.uiState.value.housing.inFileMm, "Its housing is not guessed")
            vm.write()
            assertEquals(1, written().size)
        }
    }

    @Test
    fun `trims are applied once, from the draft's parent, so a second write adds nothing`() = runTest {
        mafPage(onCarMm = null, inFileMm = null, trims = trimmedByTenPercent, target = draft) {
            pickLogs(vm)
            assertFlows({ 44.0 * (it + 1) }, vm.uiState.value.effectiveMlhfm?.flows(), "The log correction")

            assertEquals(BinWriteOutcome.Success, vm.write())
            reread(this, gateway.writtenBatches.single().second.single().second)

            assertFlows({ 44.0 * (it + 1) }, vm.uiState.value.effectiveMlhfm?.flows(), "Not 48.4: the parent's curve")
            assertNull(vm.write(), "Nothing differs from the draft")
            assertEquals(1, written().size)
        }
    }

    @Test
    fun `a typed point is not left by hand when the BIN is read back before the write returns`() = runTest {
        mafPage(onCarMm = null, inFileMm = null, trims = trimmedByTenPercent, target = draft) {
            pickLogs(vm)
            val typed = curve { if (it == 5) 250.0 else 44.0 * (it + 1) }
            vm.editMlhfm(typed)
            // The write's commit is one more than the count it starts at; the read of it is delivered first.
            gateway.beforeWriteBatchToDraft = { calibration.publishReread(CalibrationMapSlot.MLHFM, definition to typed) }

            assertEquals(BinWriteOutcome.Success, vm.write())
            advanceUntilIdle()

            assertNull(vm.uiState.value.editedMlhfm, "Written, so no longer pending")
            assertFlows({ if (it == 5) 250.0 else 44.0 * (it + 1) }, vm.uiState.value.effectiveMlhfm?.flows(), "The typed point stays")
        }
    }

    @Test
    fun `an edit made over the starting curve goes when the housing changes`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            val edit = curve { 7.0 * (it + 1) }
            vm.editMlhfm(edit)
            assertEquals(edit.flows(), vm.uiState.value.effectiveMlhfm?.flows())

            vm.setHousingOnCar(80.0)
            advanceUntilIdle()

            assertNull(vm.uiState.value.editedMlhfm)
            // 40 kg/h a row on 60 mm, times (80/60)².
            assertFlows({ 40.0 * 16.0 / 9.0 * (it + 1) }, vm.uiState.value.effectiveMlhfm?.flows(), "The starting curve")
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

    /** Where a log correction comes from: trims, or a wideband log beside the pull. */
    private enum class Source { CLOSED, OPEN }

    /** The page with its ticked logs from [source]; they read +10 %. */
    private fun TestScope.pick(session: Session, source: Source, revision: Int = 0) {
        if (source == Source.OPEN) {
            session.logs.nextClosedLoopOutcome = ClosedLoopLogOutcome.Empty("No trims")
            session.logs.nextOpenLoopOutcome = openLoopMe7
            if (session.logs.widebandLogs.value.isEmpty()) {
                session.logs.nextWidebandOutcome = wideband("afr", 1.10)
                session.vm.onAfrLogsChanged("rev0:afr", listOf(File("afr.csv")))
            }
        }
        pickLogs(session.vm, revision)
    }

    /** Logs that read +20 % instead of +10 %. */
    private fun Session.pickOtherLogs(source: Source) {
        if (source == Source.CLOSED) {
            logs.nextClosedLoopOutcome = ClosedLoopLogOutcome.Loaded(closedLoopTrims(1.20))
            vm.onLogsChanged("rev0:other", listOf(pickedLog(File("other.csv"))), "Rev. 0")
        } else {
            logs.nextWidebandOutcome = wideband("lean", 1.20)
            vm.onAfrLogsChanged("rev0:lean", listOf(File("lean.csv")))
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
     * What happens between the write and the reread, and the factor on the written curve of what the page then holds:
     * the curve moved to the car's new housing, or the trim of the logs then ticked.
     */
    private enum class Change(val factor: Double) {
        CAR_CHANGED(64.0 / 81.0),
        CAR_CLEARED(1.10),
        FILE_CHANGED(1.10),
        OTHER_LOGS(1.20),
    }

    @Test
    fun `the page can write when the latest snapshot equals the one on screen`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0, trims = trimmedByTenPercent) {
            val applied = calibration.state.value
            // A publish followed by a return to the previous value can conflate to no UI update.
            calibration.pendingDelivery = applied.copy()

            assertEquals(BinWriteOutcome.Success, vm.write())
            assertFlows({ 90.0 * (it + 1) }, written().single(), "The current starting curve")
        }
    }

    @Test
    fun `the fit leaves what is below the filter's MLOFS alone`() {
        assertAll(Source.entries.map { source ->
            Executable {
                runTest {
                    val file = curve { 200.0 + 5.0 * it * it }
                    mafPage(onCarMm = 90.0, inFileMm = 90.0, file = file, trims = trimmedByTenPercent, mlofsKgH = 340.0) {
                        pick(this, source)
                        val correction = assertNotNull(vm.uiState.value.effectiveMlhfm, "$source").flows()
                        assertEquals(220.0, correction[2], "$source keeps this row below the configured offset")
                        // 340 + (1325 − 340) × 1.1
                        assertEquals(1423.5, correction.last(), 1e-6, "$source")

                        vm.updatePolynomialDegreeText("1")
                        vm.fitPolynomial()

                        val fitted = assertNotNull(vm.uiState.value.effectiveMlhfm).flows()
                        assertEquals(220.0, fitted[2], "$source fit preserves the same row")
                        assertNotEquals(correction.last(), fitted.last(), "$source applies the fit above the offset")
                    }
                }
            }
        })
    }

    @Test
    fun `the reread is protected after writing a starting curve`() = rereadScenarios(Written.STARTING)

    @Test
    fun `the reread is protected after writing an edited log correction`() = rereadScenarios(Written.EDITED_LOG)

    /** What was written: the 90 mm starting curve, or the log correction edited to 108 kg/h at the first cell. */
    private enum class Written(val firstFlow: Double) { STARTING(90.0), EDITED_LOG(108.0) }

    private fun rereadScenarios(written: Written) =
        assertAll(Source.entries.flatMap { source ->
            Change.entries.map { change ->
                Executable {
                    assertAll("$source after $change", Executable {
                        runTest { betweenWriteAndReread(source, written, change) }
                    })
                }
            }
        })

    private fun TestScope.betweenWriteAndReread(source: Source, what: Written, change: Change) {
        // A log correction can only be written while the file's curve is already the car's housing's.
        val inFileMm = if (what == Written.STARTING) 60.0 else 90.0
        mafPage(onCarMm = 90.0, inFileMm = inFileMm, trims = trimmedByTenPercent) {
            pick(this, source)
            val curveWritten = { row: Int -> what.firstFlow * (row + 1) }
            if (what == Written.EDITED_LOG) vm.editMlhfm(curve(curveWritten))
            vm.write()
            assertFlows(curveWritten, written().singleOrNull(), "The first write")
            writeLanded()
            assertEquals("Reading the BIN…", vm.uiState.value.writeRefusal)

            when (change) {
                Change.CAR_CHANGED -> vm.setHousingOnCar(80.0)
                Change.CAR_CLEARED -> vm.setHousingOnCar(null)
                Change.FILE_CHANGED -> vm.setHousingInFile(70.0)
                Change.OTHER_LOGS -> pickOtherLogs(source)
            }
            advanceUntilIdle()

            assertEquals("Reading the BIN…", vm.uiState.value.writeRefusal, "Still not read again")
            vm.write()
            assertEquals(1, written().size, "A second write out of the old bytes")

            val readBack = gateway.writtenBatches.single().second.single().second
            readAgain(readBack)

            // Before anything is calculated again: only a curve of the BIN just read, or no write.
            val expected = { row: Int -> curveWritten(row) * change.factor }
            if (change == Change.CAR_CHANGED) {
                assertFlows(expected, vm.uiState.value.effectiveMlhfm?.flows(), "Right after the reread")
            } else {
                assertNotEquals(BinWriteOutcome.Success, vm.write(), "Right after the reread")
                assertEquals(1, written().size)
            }
            advanceUntilIdle()

            // The written curve is in the next revision, and its logs are ticked.
            revision(1, readBack)
            pick(this, source, revision = 1)
            assertNull(vm.uiState.value.writeRefusal)
            assertEquals(BinWriteOutcome.Success, vm.write())
            assertEquals(2, written().size)
            assertFlows(expected, written().last(), "What is written after the reread")
        }
    }

    @Test
    fun `a reread published during the preceding curve lookup is recorded`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0, trims = trimmedByTenPercent) {
            vm.write()
            assertFlows({ 90.0 * (it + 1) }, written().single(), "The starting curve written")
            writeLanded()
            advanceUntilIdle()
            assertEquals("Reading the BIN…", vm.uiState.value.writeRefusal)

            calibration.afterMapLookup = {
                calibration.afterMapLookup = null
                readAgain(onNinety)
            }
            calibration.updateState { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
            advanceUntilIdle()

            assertNull(calibration.afterMapLookup, "The reread arrived between map resolution and use")
            assertEquals(90.0, savedFor(onNinety), "The housing was recorded for the curve in the reread")
            assertNull(vm.uiState.value.writeRefusal)
        }
    }

    @Test
    fun `a finished BIN reread does not reopen the band until the page applies it`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0, trims = trimmedByTenPercent) {
            gateway.beforeWriteBatchToDraft = {
                val commit = gateway.commitCount.value + 1
                calibration.pendingDelivery = calibration.state.value.copy(
                    tables = listOf(definition to onNinety), readCommit = commit, writeCommit = commit,
                )
            }
            assertEquals(BinWriteOutcome.Success, vm.write())
            assertEquals("Reading the BIN…", vm.uiState.value.writeRefusal, "The page still shows the old curve")
            calibration.pendingDelivery = null
            writeLanded()
            readAgain(onNinety)
            advanceUntilIdle()

            assertEquals(90.0, savedFor(onNinety))
            assertNull(vm.uiState.value.writeRefusal)
        }
    }

    @Test
    fun `no old proposal is written over a newly read BIN even with no housing set`() {
        assertAll(Source.entries.map { source ->
            Executable {
                runTest {
                    mafPage(onCarMm = null, inFileMm = null, trims = trimmedByTenPercent) {
                        pick(this, source)
                        val replacement = curve { 55.0 * (it + 1) }
                        val reread = calibration.state.value.copy(
                            tables = listOf(definition to replacement), readCommit = 1L, writeCommit = 1L,
                        )
                        calibration.slotMaps[CalibrationMapSlot.MLHFM] = definition to replacement
                        calibration.pendingDelivery = reread

                        assertEquals(BinWriteOutcome.Error("Reading the BIN…"), vm.write(), "$source still shows the old curve")
                        assertEquals(emptyList(), written())

                        calibration.pendingDelivery = null
                        calibration.updateState { reread }
                        advanceUntilIdle()
                        assertEquals(BinWriteOutcome.Success, vm.write())
                        assertFlows({ 60.5 * (it + 1) }, written().single(), "$source writes from the new curve")
                    }
                }
            }
        })
    }

    @Test
    fun `a page left during the reread keeps the write it is waiting for`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            vm.write()
            // Gone to Setup to clear the car's housing, before the calibration has even heard of the write.
            vm.close()
            settings.updateHardware { it.copy(mafHousingMm = null) }
            val back = reopen()
            advanceUntilIdle()

            assertEquals("Reading the BIN…", back.uiState.value.writeRefusal)
            back.write()
            assertEquals(1, written().size)

            writeLanded()
            readAgain(gateway.writtenBatches.single().second.single().second)
            advanceUntilIdle()

            assertEquals(90.0, savedFor(onNinety))
            assertNull(back.uiState.value.writeRefusal)
        }
    }

    @Test
    fun `saving the housing again records it without writing the BIN again`() = runTest {
        mafPage(onCarMm = 90.0, inFileMm = 60.0) {
            vm.write()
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
