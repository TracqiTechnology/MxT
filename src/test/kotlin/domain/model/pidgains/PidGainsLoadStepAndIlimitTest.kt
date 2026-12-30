package domain.model.pidgains

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.ldrpid.PidGainsUiState
import ui.screens.ldrpid.PidGainsViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reproduce-first TDD tests for:
 * - Decision 8c: controller-domain I-limit guard & closed sluggish branch on I-gain.
 * - Decision 8d (#472): ME7 1-D LDRQ1DY load-step I-gain (lower on overshoot, raise on late arrival below I-limit,
 *   hold when pinned on I-limit, hold when no load step).
 * - Decision 8b: every cell typeable (including LDRQ1DY with no suggestion) while unmoved maps stay out of writes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PidGainsLoadStepAndIlimitTest {

    private val rpm = arrayOf(2000.0, 3500.0, 5000.0, 6500.0)
    private val lde = arrayOf(50.0, 100.0, 200.0, 400.0)

    // Nonlinear KFLDRL: controller duty [0, 50, 75, 100] -> actuator duty [0, 30, 60, 100].
    // An actuator duty of 60% in the log corresponds to 75% in the pre-KFLDRL controller domain.
    private val nonlinearDrl = Map3d(
        arrayOf(0.0, 50.0, 75.0, 100.0),
        rpm,
        Array(4) { arrayOf(0.0, 30.0, 60.0, 100.0) }
    )
    private val identityDrl = Map3d(
        arrayOf(0.0, 50.0, 100.0),
        rpm,
        Array(4) { arrayOf(0.0, 50.0, 100.0) }
    )
    private val imx70 = Map3d(arrayOf(500.0, 1500.0), rpm, Array(4) { Array(2) { 70.0 } })

    @Test
    fun `I-limit guard compares controller-domain duty against KFLDIMX and blocks I-gain raise when actuator wgdc is lower`() {
        val q0 = Map3d(lde, rpm, Array(4) { Array(4) { 10.0 } })
        val q1 = Map3d(lde, rpm, Array(4) { Array(4) { 5.0 } })
        val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 8.0 } })

        // Actuator wgdc = 60.0% (< imx 70 - 2), but through nonlinearDrl controller duty = 75.0% >= imx 70.0%!
        val pull = List(12) { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = 3500.0,
                requestedLoad = 180.0,
                actualLoad = 160.0,
                requestedMap = 2400.0,
                actualMap = 2150.0,
                barometricPressure = 1000.0,
                wgdc = 60.0,
                throttleAngle = 100.0,
                timestampSec = i * 0.05
            )
        }

        val opt = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = q0,
                kfldrq1 = q1,
                kfldrq2 = q2,
                kfldrl = nonlinearDrl,
                kfldimx = imx70,
                platform = EcuPlatform.MED17
            )
        )
        assertEquals(12, opt.atIlimitCount, "All 12 rows are pinned on KFLDIMX in the controller domain")
        val q1Out = opt.suggestedKfldrq1
        if (q1Out != null) {
            for (r in q1Out.zAxis.indices) {
                for (c in q1Out.zAxis[r].indices) {
                    assertTrue(
                        q1Out.zAxis[r][c] <= q1.zAxis[r][c] + 1e-6,
                        "Controller duty 75% is pinned at KFLDIMX=70% despite actuator wgdc=60%; KFLDRQ1[$r][$c] must not rise (got ${q1Out.zAxis[r][c]})"
                    )
                }
            }
        }
    }

    @Test
    fun `I-limit sluggish branch never raises KFLDRQ1 when 30 percent of samples in the cell sit on KFLDIMX`() {
        val q0 = Map3d(lde, rpm, Array(4) { Array(4) { 10.0 } })
        val q1 = Map3d(lde, rpm, Array(4) { Array(4) { 5.0 } })
        val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 8.0 } })

        // 3 of 10 samples (30%) sit on KFLDIMX (70.0%), 7 of 10 (70%) are below -> windupRate = 0.30, sluggishRate = 0.70.
        // Previously windupRate >= 0.35 was false and sluggishRate >= 0.30 had no windup guard, raising KFLDRQ1.
        val pull = List(10) { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = 3500.0,
                requestedLoad = 180.0,
                actualLoad = 160.0,
                requestedMap = 2400.0,
                actualMap = 2150.0,
                barometricPressure = 1000.0,
                wgdc = if (i < 3) 70.0 else 55.0,
                throttleAngle = 100.0,
                timestampSec = i * 0.05
            )
        }

        val opt = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = q0,
                kfldrq1 = q1,
                kfldrq2 = q2,
                kfldrl = identityDrl,
                kfldimx = imx70,
                platform = EcuPlatform.MED17
            )
        )
        val q1Out = opt.suggestedKfldrq1
        if (q1Out != null) {
            for (r in q1Out.zAxis.indices) {
                for (c in q1Out.zAxis[r].indices) {
                    assertTrue(
                        q1Out.zAxis[r][c] <= q1.zAxis[r][c] + 1e-6,
                        "With 30% of samples on KFLDIMX, sluggish branch must not raise KFLDRQ1[$r][$c] (got ${q1Out.zAxis[r][c]})"
                    )
                }
            }
        }
    }

    private fun TestScope.runMe7PidVm(
        tmp: File,
        logs: EcuLogAdapter.ParsedLdrpidLogs,
        kfldrlMap: Map3d = identityDrl,
        kfldimxMap: Map3d = imx70,
        block: TestScope.(PidGainsViewModel) -> Unit
    ) {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val pDef = fakeTableDef("LDRQ0DY", "LDRQ0DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val pMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0, 10.0, 10.0)))
        val iDef = fakeTableDef("LDRQ1DY", "LDRQ1DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val iMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0, 10.0, 10.0)))
        val q2Def = fakeTableDef("KFLDRQ2", "KFLDRQ2", "%", rows = 4, cols = 4, xUnit = "mbar", yUnit = "1/min")
        val q2Map = Map3d(lde, rpm, Array(4) { Array(4) { 20.0 } })
        val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 4, cols = kfldrlMap.xAxis.size, xUnit = "%", yUnit = "1/min")
        val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 4, cols = kfldimxMap.xAxis.size, xUnit = "mbar", yUnit = "1/min")

        val tables = listOf(pDef to pMap, iDef to iMap, q2Def to q2Map, drlDef to kfldrlMap, imxDef to kfldimxMap)
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = bin, mapSource = bin)
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2Map)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to kfldrlMap)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to kfldimxMap)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logRepo = FakeLogSessionRepository().apply { nextLdrpidLogs = logs }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logRepo }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "pid-load-step")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:step.csv", listOf(File(tmp, "step.csv")), "1 log", hasLogs = true)
            advanceUntilIdle()
            block(vm)
            vm.close()
        } finally {
            koin.close()
        }
    }

    private fun makeLog(
        size: Int,
        rpmFn: (Int) -> Double,
        reqFn: (Int) -> Double,
        actFn: (Int) -> Double,
        wgdcFn: (Int) -> Double,
    ) = EcuLogAdapter.ParsedLdrpidLogs(
        me7FormatValues = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(size) { it * 0.05 },
            Header.RPM_COLUMN_HEADER to List(size, rpmFn),
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(size) { 100.0 },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to List(size, wgdcFn),
            Header.BAROMETRIC_PRESSURE_HEADER to List(size) { 1000.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(size, actFn),
            Header.REQUESTED_PRESSURE_HEADER to List(size, reqFn),
        )
    )

    @Test
    fun `ME7 1D LDRQ1DY steps down on a load step that overshoots and leaves untouched RPM rows exact`(@TempDir tmp: File) = runTest {
        // Load step at 3500 rpm: 6 samples rising (+250 mbar deficit), then 10 samples overshooting (-180 mbar).
        val log = makeLog(
            size = 16,
            rpmFn = { 3500.0 },
            reqFn = { 2400.0 },
            actFn = { if (it < 6) 2150.0 else 2580.0 },
            wgdcFn = { 55.0 }
        )
        runMe7PidVm(tmp, log) { vm ->
            val s = vm.uiState.value
            val sug = assertNotNull(s.suggested("LDRQ1DY"), "Overshooting load step must suggest lower LDRQ1DY")
            assertEquals(10.0, sug.zAxis[0][0], 1e-6, "Untouched 2000 rpm point must stay 10.0")
            assertTrue(
                sug.zAxis[0][1] in 7.8..9.2,
                "3500 rpm LDRQ1DY must step down into 7.8..9.2 after overshoot, got ${sug.zAxis[0][1]}"
            )
            assertEquals(10.0, sug.zAxis[0][2], 1e-6, "Untouched 5000 rpm point must stay 10.0")
            assertEquals(10.0, sug.zAxis[0][3], 1e-6, "Untouched 6500 rpm point must stay 10.0")
        }
    }

    @Test
    fun `ME7 1D LDRQ1DY steps up on a slow load step with duty below I-limit`(@TempDir tmp: File) = runTest {
        // Slow load step at 3500 rpm: 10 samples (0.50 s) with +220 mbar deficit and duty 50% (< I-limit 70%),
        // then 6 samples settled cleanly at target without overshoot.
        val log = makeLog(
            size = 16,
            rpmFn = { 3500.0 },
            reqFn = { 2400.0 },
            actFn = { if (it < 10) 2180.0 else 2390.0 },
            wgdcFn = { 50.0 }
        )
        runMe7PidVm(tmp, log) { vm ->
            val s = vm.uiState.value
            val sug = assertNotNull(s.suggested("LDRQ1DY"), "Slow load step below I-limit must suggest higher LDRQ1DY")
            assertEquals(10.0, sug.zAxis[0][0], 1e-6, "Untouched 2000 rpm point must stay 10.0")
            assertTrue(
                sug.zAxis[0][1] in 11.0..12.5,
                "3500 rpm LDRQ1DY must step up into 11.0..12.5 on slow step below I-limit, got ${sug.zAxis[0][1]}"
            )
            assertEquals(10.0, sug.zAxis[0][2], 1e-6, "Untouched 5000 rpm point must stay 10.0")
            assertEquals(10.0, sug.zAxis[0][3], 1e-6, "Untouched 6500 rpm point must stay 10.0")
        }
    }

    @Test
    fun `ME7 1D LDRQ1DY stays unchanged when load step sits on the I-limit`(@TempDir tmp: File) = runTest {
        // Same slow load step at 3500 rpm, but actuator wgdc = 60% maps to controller duty 75% >= imx 70%.
        val log = makeLog(
            size = 16,
            rpmFn = { 3500.0 },
            reqFn = { 2400.0 },
            actFn = { if (it < 10) 2180.0 else 2390.0 },
            wgdcFn = { 60.0 }
        )
        runMe7PidVm(tmp, log, kfldrlMap = nonlinearDrl, kfldimxMap = imx70) { vm ->
            val s = vm.uiState.value
            assertNull(s.suggested("LDRQ1DY"), "Load step sitting on I-limit must not suggest a higher LDRQ1DY")
        }
    }

    @Test
    fun `ME7 1D LDRQ1DY stays unchanged on a pull with no load step and remains typeable`(@TempDir tmp: File) = runTest {
        // Pull already within toleranceMbar from sample 0: no load step.
        val log = makeLog(
            size = 16,
            rpmFn = { 3500.0 + it * 100.0 },
            reqFn = { 2400.0 },
            actFn = { 2390.0 },
            wgdcFn = { 55.0 }
        )
        runMe7PidVm(tmp, log) { vm ->
            val s = vm.uiState.value
            assertNull(s.suggested("LDRQ1DY"), "Pull with no load step must leave LDRQ1DY unchanged")
            assertTrue(s.noLoadStepsFor("LDRQ1DY"), "1-D LDRQ1DY with logs and 0 load steps must surface 'No load steps'")
            assertTrue(s.writes.isEmpty(), "Unmoved maps must stay out of writes")

            // Decision 8b: every cell is typeable even when no suggestion exists; only the typed map enters writes.
            val typed = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(10.0, 9.5, 10.0, 10.0)))
            vm.edit("LDRQ1DY", typed)
            val afterEdit: PidGainsUiState = vm.uiState.value
            assertEquals(listOf("LDRQ1DY"), afterEdit.writes.map { it.first.tableName })
            assertEquals(9.5, afterEdit.writes.single().second.zAxis[0][1], 1e-6)
        }
    }

    @Test
    fun `pull that reaches target then sags later does not raise 1D LDRQ1DY or 2D KFLDRQ1 at the sag`() {
        // Pull starts on target (4 rows within tolerance at 3500 rpm), then sags +250 mbar for 12 rows at 5000 rpm
        // with duty 50% well below KFLDIMX 70%. There is no load step at the sag.
        val pull = List(16) { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = if (i < 4) 3500.0 else 5000.0,
                requestedLoad = 180.0,
                actualLoad = 160.0,
                requestedMap = 2400.0,
                actualMap = if (i < 4) 2390.0 else 2150.0,
                barometricPressure = 1000.0,
                wgdc = 50.0,
                throttleAngle = 100.0,
                timestampSec = i * 0.05
            )
        }
        val ldrq1dy = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0, 10.0, 10.0)))
        val q0 = Map3d(lde, rpm, Array(4) { Array(4) { 10.0 } })
        val q1 = Map3d(lde, rpm, Array(4) { Array(4) { 5.0 } })
        val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 8.0 } })

        val opt1d = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = null,
                kfldrq1 = ldrq1dy,
                kfldrq2 = q2,
                kfldrl = identityDrl,
                kfldimx = imx70,
                platform = EcuPlatform.ME7
            )
        )
        assertEquals(0, opt1d.loadStepCount, "Later boost sag after reaching target must not open a load step")
        assertNull(opt1d.suggestedKfldrq1, "Later boost sag must not raise 1-D LDRQ1DY")

        val opt2d = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = q0,
                kfldrq1 = q1,
                kfldrq2 = q2,
                kfldrl = identityDrl,
                kfldimx = imx70,
                platform = EcuPlatform.MED17
            )
        )
        assertEquals(0, opt2d.loadStepCount, "Later boost sag after reaching target must not open a load step on MED17")
        val q1Out = opt2d.suggestedKfldrq1
        if (q1Out != null) {
            for (r in q1Out.zAxis.indices) {
                for (c in q1Out.zAxis[r].indices) {
                    assertTrue(
                        q1Out.zAxis[r][c] <= q1.zAxis[r][c] + 1e-6,
                        "Later boost sag must not raise 2-D KFLDRQ1[$r][$c] (got ${q1Out.zAxis[r][c]})"
                    )
                }
            }
        }
    }

    @Test
    fun `pull with initial load step then target then later sag raises only the initial load step RPM on LDRQ1DY and KFLDRQ1`() {
        // Rows 0..9: slow initial load step at 3500 rpm (+220 mbar deficit, wgdc 50% < imx 70%).
        // Rows 10..13: boost reaches target within tolerance at 4200 rpm (+10 mbar).
        // Rows 14..25: later boost sag at 5000 rpm (+220 mbar deficit, wgdc 50% < imx 70%).
        val pull = List(26) { i ->
            when {
                i < 10 -> OptimizerCalculator.WotLogEntry(
                    rpm = 3500.0, requestedLoad = 180.0, actualLoad = 160.0,
                    requestedMap = 2400.0, actualMap = 2180.0, barometricPressure = 1000.0,
                    wgdc = 50.0, throttleAngle = 100.0, timestampSec = i * 0.05
                )
                i < 14 -> OptimizerCalculator.WotLogEntry(
                    rpm = 4200.0, requestedLoad = 180.0, actualLoad = 180.0,
                    requestedMap = 2400.0, actualMap = 2390.0, barometricPressure = 1000.0,
                    wgdc = 55.0, throttleAngle = 100.0, timestampSec = i * 0.05
                )
                else -> OptimizerCalculator.WotLogEntry(
                    rpm = 5000.0, requestedLoad = 180.0, actualLoad = 160.0,
                    requestedMap = 2400.0, actualMap = 2180.0, barometricPressure = 1000.0,
                    wgdc = 50.0, throttleAngle = 100.0, timestampSec = i * 0.05
                )
            }
        }
        val ldrq1dy = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0, 10.0, 10.0)))
        val q0 = Map3d(lde, rpm, Array(4) { Array(4) { 10.0 } })
        val q1 = Map3d(lde, rpm, Array(4) { Array(4) { 5.0 } })
        val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 8.0 } })

        val opt1d = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = null,
                kfldrq1 = ldrq1dy,
                kfldrq2 = q2,
                kfldrl = identityDrl,
                kfldimx = imx70,
                platform = EcuPlatform.ME7
            )
        )
        assertEquals(1, opt1d.loadStepCount, "A pull has at most one load step from throttle crossing to first settlement")
        val dyOut = assertNotNull(opt1d.suggestedKfldrq1, "Initial slow load step at 3500 rpm must raise LDRQ1DY")
        assertTrue(dyOut.zAxis[0][1] > 10.0, "3500 rpm initial load step must rise, got ${dyOut.zAxis[0][1]}")
        assertEquals(10.0, dyOut.zAxis[0][2], 1e-6, "5000 rpm later sag must not raise LDRQ1DY")

        val opt2d = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = q0,
                kfldrq1 = q1,
                kfldrq2 = q2,
                kfldrl = identityDrl,
                kfldimx = imx70,
                platform = EcuPlatform.MED17
            )
        )
        assertEquals(1, opt2d.loadStepCount)
        val q1Out = assertNotNull(opt2d.suggestedKfldrq1, "Initial slow load step at 3500 rpm must raise KFLDRQ1")
        assertTrue(q1Out.zAxis[1][2] > 5.0, "3500 rpm / 200 mbar initial load step must rise, got ${q1Out.zAxis[1][2]}")
        for (c in q1Out.zAxis[2].indices) {
            assertEquals(5.0, q1Out.zAxis[2][c], 1e-6, "5000 rpm later sag must not raise KFLDRQ1[2][$c]")
        }
    }
}
