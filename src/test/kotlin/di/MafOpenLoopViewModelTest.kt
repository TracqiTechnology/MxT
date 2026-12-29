package di

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.LogPairKey
import domain.model.openloopfueling.align.OpenLoopMe7Log
import domain.model.openloopfueling.align.OpenLoopWidebandLog
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.OpenLoopFilterSettings
import domain.port.OpenLoopLogsOutcome
import domain.port.WidebandLogsOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.maf.MafAirflowPlot
import ui.screens.maf.MafPlots
import ui.screens.maf.MafViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Open-loop and wideband logs on the MAF page's [MafViewModel], pure fake-backed: zero disk parsing, zero `BinWriter`,
 * zero `OpenLoopLogParser`/`AfrLogParser`, zero `java.util.prefs`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MafMafViewModelTest {

    private fun syntheticMlhfm(): Pair<TableDefinition, Map3d> {
        val voltages = Array(16) { i -> 0.5 + i * 0.3 }
        val flows = Array(16) { i -> arrayOf(10.0 + i * 35.0) }
        return fakeTableDef("MLHFM", "MAF linearization", "kg/h", rows = 16, cols = 1) to
            Map3d(emptyArray(), voltages, flows)
    }

    /** One 12 s pull from 2500 rpm at 350 rpm/s; the log starts on the hour. */
    private fun syntheticMe7Log(includeWideband: Boolean = false): Map<Me7LogFileContract.Header, List<Double>> {
        val n = 240
        val times = List(n) { i -> i * 0.05 }
        val rpms = List(n) { i -> 2500.0 + i * 17.5 }
        val tps = List(n) { 95.0 }
        val lambdaActive = List(n) { 0.0 }
        val reqLambda = List(n) { 0.80 }
        val voltage = List(n) { i -> 1.8 + (i.toDouble() / n) * 2.6 }
        val mafGs = List(n) { i -> 40.0 + i * 0.75 }
        val injMs = List(n) { i -> 8.0 + i * 0.0375 }
        val baro = List(n) { 1013.0 }
        val absBoost = List(n) { 2100.0 }
        return buildMap {
            put(Me7LogFileContract.Header.START_TIME_HEADER, listOf(0.0))
            put(Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER, times)
            put(Me7LogFileContract.Header.RPM_COLUMN_HEADER, rpms)
            put(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER, tps)
            put(Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER, lambdaActive)
            put(Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER, reqLambda)
            put(Me7LogFileContract.Header.STFT_COLUMN_HEADER, List(n) { 1.0 })
            put(Me7LogFileContract.Header.LTFT_COLUMN_HEADER, List(n) { 1.0 })
            put(Me7LogFileContract.Header.MAF_VOLTAGE_HEADER, voltage)
            put(Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER, mafGs)
            put(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER, injMs)
            put(Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER, baro)
            put(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, absBoost)
            if (includeWideband) {
                put(Me7LogFileContract.Header.WIDE_BAND_O2_HEADER, List(n) { 0.84 })
            }
        }
    }

    /** The same pull from [startRpm], on a clock that starts [clock] seconds past the hour. */
    private fun syntheticExternalAfrLog(startRpm: Double = 2500.0, clock: Double = 0.0): Map<String, List<Double>> {
        val n = 240
        return mapOf(
            AfrLogFileContract.START_TIME to listOf(clock),
            AfrLogFileContract.TIMESTAMP to List(n) { i -> clock + i * 0.05 },
            AfrLogFileContract.RPM_HEADER to List(n) { i -> startRpm + i * 17.5 },
            AfrLogFileContract.TPS_HEADER to List(n) { 95.0 },
            AfrLogFileContract.AFR_HEADER to List(n) { 12.2 },
            AfrLogFileContract.BOOST_HEADER to List(n) { 16.0 }
        )
    }

    private fun MafViewModel.pickMe7(signature: String, file: File = File("me7.csv")) =
        onLogsChanged(signature, listOf(pickedLog(file)), "Rev. 0")

    private fun me7(includeWideband: Boolean = false) =
        OpenLoopLogsOutcome(listOf(OpenLoopMe7Log("me7", "me7.csv", syntheticMe7Log(includeWideband))))

    private fun wideband(log: Map<String, List<Double>> = syntheticExternalAfrLog()) =
        WidebandLogsOutcome(listOf(OpenLoopWidebandLog("afr", "afr.csv", log)))

    @Test
    fun `loads ME7 and AFR logs, computes correction and airflow, fits polynomial, and writes once via BinWriteGateway`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(16)) }
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "car-1", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val settings = FakeCarSettingsRepository(
            initialOpenLoop = OpenLoopFilterSettings(minMe7Points = 10, minAfrPoints = 10)
        )
        val logsRepo = FakeLogSessionRepository().apply {
            nextOpenLoopOutcome = me7()
            nextWidebandOutcome = wideband()
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ol-happy")
            val vm = scope.get<MafViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.hasMap)
            assertNull(vm.uiState.value.correction)

            vm.pickMe7("rev0:me7", File(tmp, "me7.csv"))
            vm.onAfrLogsChanged("rev0:afr", listOf(File(tmp, "afr.csv")))
            advanceUntilIdle()

            val state = vm.uiState.value
            assertTrue(state.me7Logs.isNotEmpty())
            assertTrue(state.widebandLogs.isNotEmpty())
            assertNotNull(assertNotNull(state.correction, "Expected open-loop MLHFM correction").open)
            assertTrue(state.airflowPlot.estimatedSeries.isNotEmpty(), "Expected airflow estimation")
            assertTrue(state.fuelingPlot.desiredAfrSeries.isNotEmpty())
            assertTrue(state.fuelingPlot.actualAfrSeries.isNotEmpty())

            // Invalid degree surfaces fitError
            vm.updatePolynomialDegreeText("abc")
            vm.fitPolynomial()
            assertNotNull(vm.uiState.value.fitError)

            // Valid degree fits polynomial and clears fitError
            vm.updatePolynomialDegreeText("5")
            vm.setEnforceMonotone(true)
            vm.fitPolynomial()
            assertNull(vm.uiState.value.fitError)
            assertTrue(vm.uiState.value.correction!!.fitMlhfm.yAxis.isNotEmpty())

            // The one write of the page routes through FakeBinWriteGateway
            assertEquals(BinWriteOutcome.Success, vm.write())
            assertEquals(listOf("MLHFM"), writer.writtenBatches.single().second.map { it.first.tableName })

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `embedded wideband ME7 log derives AFR directly and respects updated stoichAfr`() = runTest {
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm)))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val settings = FakeCarSettingsRepository(
            initialOpenLoop = OpenLoopFilterSettings(minMe7Points = 10, minAfrPoints = 10, stoichAfr = 14.7)
        )
        val logsRepo = FakeLogSessionRepository().apply {
            nextOpenLoopOutcome = me7(includeWideband = true)
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, settings = settings) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ol-wb")
            val vm = scope.get<MafViewModel> { parametersOf(ctx) }

            vm.pickMe7("rev0:wb", File("wb.csv"))
            advanceUntilIdle()

            val afrBefore = vm.uiState.value.fuelingPlot.actualAfrSeries.single().second.first().second
            assertEquals(0.84 * 14.7, afrBefore, 1e-6)
            assertNotNull(vm.uiState.value.correction)

            // Switch to E85 stoich AFR via settings repository -> embedded AFR recomputes
            assertNull(vm.saveOpenLoopSettings(vm.uiState.value.openSettings.copy(stoichAfr = 9.765)))
            advanceUntilIdle()

            val afrAfter = vm.uiState.value.fuelingPlot.actualAfrSeries.single().second.first().second
            assertEquals(0.84 * 9.765, afrAfter, 1e-6)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    /** Runs [check] on a view model that holds one ME7 log and [afr]. */
    private fun withLogs(
        name: String,
        afr: Map<String, List<Double>>,
        me7: OpenLoopLogsOutcome = me7(),
        filter: OpenLoopFilterSettings = OpenLoopFilterSettings(minMe7Points = 10, minAfrPoints = 10),
        reopened: (TestScope.(MafViewModel) -> Unit)? = null,
        check: TestScope.(MafViewModel) -> Unit
    ) = runTest {
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm)))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val settings = FakeCarSettingsRepository(initialOpenLoop = filter)
        val logsRepo = FakeLogSessionRepository().apply {
            nextOpenLoopOutcome = me7
            nextWidebandOutcome = wideband(afr)
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, settings = settings) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, name)
            // The screen makes a view model when it is shown and closes it when the user leaves.
            for (visit in listOfNotNull(check, reopened)) {
                val vm = scope.get<MafViewModel> { parametersOf(ctx) }
                vm.pickMe7("rev0:me7")
                vm.onAfrLogsChanged("rev0:afr", listOf(File("afr.csv")))
                advanceUntilIdle()
                visit(vm)
                vm.close()
            }
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    private fun MafViewModel.alignment(): LogAlignment =
        uiState.value.matches.logs.single().widebands.single().alignment

    @Test
    fun `a wideband log of another drive is refused and nothing is corrected`() =
        // 1000 rpm higher all the way: the clocks agree, the engine speeds don't.
        withLogs("ol-refused", syntheticExternalAfrLog(startRpm = 3500.0)) { vm ->
            val state = vm.uiState.value
            val refused = vm.alignment() as LogAlignment.Refused
            assertEquals(LogAlignment.Reason.RPM_DIFFERS, refused.reason)
            assertEquals(1, state.matches.logs.single().openLoopPulls)
            assertEquals(0, state.matches.measuredPulls)
            assertNull(state.correction)
            assertEquals(MafAirflowPlot(), state.airflowPlot)
            assertNull(state.effectiveMlhfm)
            assertEquals(1, state.fuelingPlot.desiredAfrSeries.size)
            assertTrue(state.fuelingPlot.actualAfrSeries.isEmpty(), "AFR of another drive must not be drawn as this one's")
        }

    @Test
    fun `a pair aligned by hand is corrected until the automatic alignment is asked for again`() =
        // The clocks are 100 s apart and one pull is too short to go by RPM alone.
        withLogs("ol-manual", syntheticExternalAfrLog(clock = 100.0)) { vm ->
            assertEquals(LogAlignment.Reason.TOO_SHORT, (vm.alignment() as LogAlignment.Refused).reason)
            assertNull(vm.uiState.value.correction)

            val key = LogPairKey("me7", "afr")
            val before = assertNotNull(MafPlots.alignment(vm.uiState.value, key))
            assertEquals(0.0, before.shiftSeconds, 1e-9)

            vm.setManualOffset(key, 100.0)
            advanceUntilIdle()
            val aligned = vm.alignment() as LogAlignment.Aligned
            assertTrue(aligned.manual)
            assertEquals(100.0, aligned.offsetSeconds, 1e-9)
            assertEquals(0.0, aligned.rpmDifference, 1e-6)
            assertNotNull(vm.uiState.value.correction)
            val view = assertNotNull(MafPlots.alignment(vm.uiState.value, key))
            assertEquals(0.0, view.shiftSeconds, 1e-9, "the clocks put the logs apart, so the shift counts from where both start")
            assertEquals(0.0, view.widebandRpm.first().first, 1e-9, "the wideband trace is drawn on the ME7 log's time")

            // 2 s out is 700 rpm at 350 rpm/s: no longer the same pull.
            vm.setManualOffset(key, 102.0)
            advanceUntilIdle()
            assertEquals(LogAlignment.Reason.RPM_DIFFERS, (vm.alignment() as LogAlignment.Refused).reason)
            assertNull(vm.uiState.value.correction)
            assertEquals(2.0, assertNotNull(MafPlots.alignment(vm.uiState.value, key)).shiftSeconds, 1e-9, "the shift stays to go on from")

            vm.setManualOffset(key, null)
            advanceUntilIdle()
            assertEquals(LogAlignment.Reason.TOO_SHORT, (vm.alignment() as LogAlignment.Refused).reason)
            assertNull(vm.uiState.value.correction)
        }

    @Test
    fun `a pair aligned by hand is still aligned when the user comes back to the screen`() {
        val key = LogPairKey("me7", "afr")
        withLogs(
            "ol-reopened", syntheticExternalAfrLog(clock = 100.0),
            reopened = { vm ->
                val aligned = vm.alignment() as? LogAlignment.Aligned
                assertEquals(100.0, aligned?.offsetSeconds, "the alignment by hand was lost: ${vm.alignment()}")
                assertTrue(aligned!!.manual)
                assertNotNull(vm.uiState.value.correction)
            },
        ) { vm ->
            vm.setManualOffset(key, 100.0)
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.correction)
        }
    }

    @Test
    fun `a shift of several minutes is shown as it was set`() =
        withLogs("ol-far-shift", syntheticExternalAfrLog(clock = 100.0)) { vm ->
            val key = LogPairKey("me7", "afr")
            fun shift() = assertNotNull(MafPlots.alignment(vm.uiState.value, key)).shiftSeconds
            assertEquals(0.0, shift(), 1e-9)
            vm.setManualOffset(key, 800.0)
            advanceUntilIdle()
            assertEquals(700.0, shift(), 1e-9, "not the distance to the next time zone")
        }

    @Test
    fun `the transport lag of the settings reaches the correction, the plot and the airflow`() {
        // The request rises from lambda 0.70 by 0.01 a second and the sensor reads it a second late, so with that lag
        // set the AFR is what the ECU asked for: nothing to correct.
        fun lambda(t: Double) = 0.70 + t / 100.0
        val log = syntheticMe7Log() + (Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to List(240) { lambda(it * 0.05) })
        val afr = syntheticExternalAfrLog() + (AfrLogFileContract.AFR_HEADER to List(240) { 14.7 * lambda(it * 0.05 - 1.0) })
        withLogs(
            "ol-lag", afr, OpenLoopLogsOutcome(listOf(OpenLoopMe7Log("me7", "me7.csv", log)), emptyList()),
            OpenLoopFilterSettings(minMe7Points = 10, minAfrPoints = 10, transportLagMs = 1000.0),
        ) { vm ->
            val state = vm.uiState.value
            val stock = syntheticMlhfm().second
            assertNotNull(state.correction).correctedMlhfm.zAxis.forEachIndexed { i, row ->
                assertEquals(stock.zAxis[i][0], row[0], stock.zAxis[i][0] * 1e-6, "MLHFM[$i]")
            }
            fun time(rpm: Double) = (rpm - 2500.0) / 350.0
            val (rpm, actual) = state.fuelingPlot.actualAfrSeries.single().second.first()
            assertEquals(14.7 * lambda(time(rpm)), actual, 1e-6)

            // Fuel per second = share of the 2-revolution cycle the injectors are open x their flow; air = fuel x AFR.
            val s = state.openSettings
            val estimated = state.airflowPlot.estimatedSeries.single().second
            estimated.forEachIndexed { i, (r, grams) ->
                val t = time(r)
                if (t > 10.9) return@forEachIndexed // the export ends at 11.95 s
                val open = (8.0 + t / 0.05 * 0.0375 - s.tvubDeadTimeMs) / (120_000.0 / r)
                val fuel = open * s.fuelInjectorSize * s.numFuelInjectors * s.gasolineGramsPerCubicCentimeter / 60.0
                assertEquals(fuel * 14.7 * lambda(t), grams, fuel * 1e-4, "at $t s")
            }
        }
    }

    @Test
    fun `taking the wideband log away takes its AFR out of the correction`() =
        withLogs("ol-none", syntheticExternalAfrLog()) { vm ->
            assertNotNull(vm.uiState.value.correction)
            vm.onAfrLogsChanged("rev0:none", emptyList())
            advanceUntilIdle()
            val state = vm.uiState.value
            assertEquals(0, state.matches.measuredPulls)
            assertNull(state.correction)
            assertTrue(state.fuelingPlot.actualAfrSeries.isEmpty())
        }

    @Test
    fun `an ME7 log of another drive is not drawn beside the measured one`() =
        withLogs(
            "ol-mixed", syntheticExternalAfrLog(),
            OpenLoopLogsOutcome(
                listOf(
                    OpenLoopMe7Log(
                        "other", "other.csv",
                        syntheticMe7Log() + (Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(240) { 3500.0 + it * 17.5 })
                    ),
                    OpenLoopMe7Log("me7", "me7.csv", syntheticMe7Log()),
                ),
                emptyList(),
            ),
        ) { vm ->
            val state = vm.uiState.value
            assertEquals(listOf(0, 1), state.matches.logs.map { it.measuredPulls })
            assertEquals(listOf(1, 1), state.matches.logs.map { it.openLoopPulls })
            assertEquals(2500.0, state.fuelingPlot.desiredAfrSeries.single().second.first().first, 100.0)
            assertEquals(1, state.fuelingPlot.actualAfrSeries.size)
        }

    @Test
    fun `closing CarScope mid-parse cancels in-flight open-loop and wideband loads cleanly`() = runTest {
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm)))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val gate = CompletableDeferred<Unit>()
        val logsRepo = FakeLogSessionRepository().apply {
            suspendGate = gate
            nextOpenLoopOutcome = me7(includeWideband = true)
            nextWidebandOutcome = wideband()
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ol-cancel")
            val vm = scope.get<MafViewModel> { parametersOf(ctx) }

            vm.pickMe7("rev0:slow", File("slow.csv"))
            vm.onAfrLogsChanged("rev0:afr", listOf(File("afr.csv")))
            testScheduler.runCurrent()
            assertEquals(1, logsRepo.closedLoopLoadCalls)
            assertEquals(1, logsRepo.afrLoadCalls)

            scope.close()
            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(0, logsRepo.openLoopLoadCalls, "The load stops where it was cancelled")
            assertTrue(logsRepo.widebandLogs.value.isEmpty())
            assertNull(vm.uiState.value.correction, "Cancelled open-loop load must never populate correction after CarScope close")
        } finally {
            koinApp.close()
        }
    }
}
