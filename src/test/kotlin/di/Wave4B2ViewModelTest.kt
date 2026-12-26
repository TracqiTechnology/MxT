package di

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import domain.port.CalibrationMapSlot
import domain.port.ProjectWorkspaceState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.components.BinWriteStatus
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.optimizer.OptimizerToolLogsInput
import ui.screens.optimizer.OptimizerViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure in-memory unit tests for Wave 4B-2 ([OptimizerViewModel]) running against isolated
 * Koin car scopes and fake domain ports (zero disk I/O, zero legacy singletons).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Wave4B2ViewModelTest {

    private fun sampleMe7LogValues(): Map<Me7LogFileContract.Header, List<Double>> {
        val n = 40
        val rpms = (0 until n).map { 2500.0 + it * 100.0 }
        return mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to (0 until n).map { it * 0.1 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1000.0 },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to List(n) { 2200.0 },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 2150.0 },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to List(n) { 68.0 },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to List(n) { 190.0 },
            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to List(n) { 182.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 182.0 },
            Me7LogFileContract.Header.SELECTED_GEAR_HEADER to List(n) { 3.0 }
        )
    }

    @Test
    fun `OptimizerViewModel analyzes ME7 logs, strips KFPBRK on duplicate KFURL, guards invalid params, and drops results on new BIN`(@TempDir tmp: File) = runTest {
        val binA = File(tmp, "551M_A.bin").apply { writeBytes(ByteArray(32)) }
        val binB = File(tmp, "551M_B.bin").apply { writeBytes(ByteArray(32)) }
        val logFile = File(tmp, "pull.csv").apply { writeText("rpm\n3000\n") }

        val rpmAxis = arrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0)
        val dutyAxis = arrayOf(10.0, 30.0, 50.0, 70.0, 90.0)
        val pressAxis = arrayOf(400.0, 800.0, 1200.0, 1600.0)
        val loadAxis = arrayOf(40.0, 80.0, 120.0, 160.0)

        val kfldrlDef = fakeTableDef("KFLDRL", unit = "%", rows = 5, cols = 5, zAddress = 0x1000)
        val kfldrlMap = Map3d(dutyAxis, rpmAxis, Array(5) { Array(5) { c -> dutyAxis[c] } })
        val kfldimxDef = fakeTableDef("KFLDIMX", unit = "%", rows = 5, cols = 4, zAddress = 0x2000)
        val kfldimxMap = Map3d(pressAxis, rpmAxis, Array(5) { r -> Array(4) { c -> 40.0 + r * 4.0 + c * 8.0 } })
        val kfpbrkDef = fakeTableDef("KFPBRK", unit = "-", rows = 5, cols = 4, zAddress = 0x3000)
        val kfpbrkMap = Map3d(loadAxis, rpmAxis, Array(5) { Array(4) { 1.0 } })
        val kfurlA = fakeTableDef("KFURL (A)", unit = "%/hPa", rows = 4, cols = 4, zAddress = 0x4000)
        val kfurlB = fakeTableDef("KFURL (B)", unit = "%/hPa", rows = 4, cols = 4, zAddress = 0x4100)
        val kfurlMap = Map3d(arrayOf(0.0, 10.0, 20.0, 30.0), arrayOf(1000.0, 2000.0, 3000.0, 4000.0), Array(4) { Array(4) { 0.106 } })

        val cal = FakeCalibrationRepository().apply {
            updateState {
                it.copy(
                    tables = listOf(
                        kfldrlDef to kfldrlMap,
                        kfldimxDef to kfldimxMap,
                        kfpbrkDef to kfpbrkMap,
                        kfurlA to kfurlMap,
                        kfurlB to kfurlMap
                    ),
                    tableDefinitions = listOf(kfldrlDef, kfldimxDef, kfpbrkDef, kfurlA, kfurlB),
                    binFile = binA,
                    mapSource = binA
                )
            }
            assignSlot(CalibrationMapSlot.KFLDRL, kfldrlDef to kfldrlMap)
            assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to kfldimxMap)
            assignSlot(CalibrationMapSlot.KFPBRK, kfpbrkDef to kfpbrkMap)
        }
        val settings = FakeCarSettingsRepository()
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = binA, createdAt = Instant.EPOCH))
        )
        val logsRepo = FakeLogSessionRepository().apply {
            // The first ten samples are above the default threshold of 80 % and below one of 100 %.
            nextOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(
                me7FormatValues = sampleMe7LogValues() + (
                    Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(40) { if (it < 10) 90.0 else 100.0 }
                )
            )
        }
        val ws = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "s4", openCarFamily = EcuPlatform.ME7, binFile = binA)
        )

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    calibration = cal,
                    binWriter = writer,
                    settings = settings,
                    workspace = ws,
                    logsFactory = { logsRepo }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "opt-me7")
            val vm = scope.get<OptimizerViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.hasKfpbrk)
            assertEquals(8, vm.uiState.value.tabTitles.size)
            assertTrue(vm.uiState.value.kfurlDefinedTwice)

            // Attach logs -> runs analysis and strips KFPBRK while KFURL is defined twice & unassigned
            vm.onToolLogsChanged(OptimizerToolLogsInput("rev0:pull.csv", listOf(logFile), "1 log from Rev. 0"))
            advanceUntilIdle()

            val res = vm.uiState.value.result
            assertNotNull(res)
            assertEquals(40, res.wotEntries.size)
            assertNull(res.kfpbrkMultipliers, "KFPBRK must be withheld while KFURL is defined twice and unassigned")
            assertTrue(res.warnings.firstOrNull()?.contains("KFURL is defined twice") == true)
            assertEquals(1, logsRepo.optimizerParseCalls)

            // Invalid/non-finite inputs must NOT poison saved OptimizerSettings (the first three are typed in Setup)
            val setup = scope.get<ConfigurationViewModel> { parametersOf(ctx) }
            setup.onMapToleranceChanged("NaN")
            vm.onLdrxnTargetChanged("-50")
            setup.onKfldimxOverheadChanged("Infinity")
            setup.onMinThrottleChanged("999")
            vm.onKfurlChanged("0")
            assertEquals(30.0, settings.loadOptimizerSettings().mapToleranceMbar)
            assertEquals(191.0, settings.loadOptimizerSettings().ldrxnTarget)
            assertEquals(8.0, settings.loadOptimizerSettings().kfldimxOverheadPercent)
            assertEquals(80.0, settings.loadOptimizerSettings().minThrottleAngle)
            assertEquals(0.106, settings.loadOptimizerSettings().kfurl)

            // Writing KFLDIMX goes through BinWriteGateway
            res.suggestedKfldimx?.let { suggested ->
                vm.writeSuggestedKfldimx(suggested)
                assertEquals(BinWriteStatus.Success, vm.uiState.value.kfldimxWriteStatus)
                assertEquals(1, writer.writtenSingles.size)
                assertEquals("KFLDIMX", writer.writtenSingles.single().first.tableName)
            }

            // A value set in Setup reaches the open Optimizer, and survives its own LDRXN and KFURL edits
            setup.onMinThrottleChanged("100")
            setup.onKfldimxOverheadChanged("15")
            setup.onMapToleranceChanged("25,5")
            advanceUntilIdle()
            assertEquals(30, vm.uiState.value.result?.wotEntries?.size, "ten samples are below a threshold of 100 %")
            setup.onMinThrottleChanged("80")
            vm.onLdrxnTargetChanged("220")
            vm.onKfurlChanged("0.11")
            advanceUntilIdle()
            val kept = settings.loadOptimizerSettings()
            assertEquals(25.5, kept.mapToleranceMbar)
            assertEquals(15.0, kept.kfldimxOverheadPercent)
            assertEquals(80.0, kept.minThrottleAngle)
            assertEquals(220.0, kept.ldrxnTarget)
            assertEquals(0.11, kept.kfurl)
            setup.close()

            // #201: switching mapSource to a new BIN drops the old BIN's results synchronously!
            val gate = CompletableDeferred<Unit>()
            logsRepo.suspendGate = gate
            cal.updateState { it.copy(binFile = binB, mapSource = null) }
            assertNull(vm.uiState.value.result, "Opening another BIN must drop previous BIN's results immediately")
            assertFalse(vm.uiState.value.showProgress)

            // Publishing binB starts a fresh run; releasing gate completes it cleanly
            cal.updateState { it.copy(mapSource = binB) }
            assertTrue(vm.uiState.value.showProgress)
            gate.complete(Unit)
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.result)
            assertFalse(vm.uiState.value.showProgress)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `OptimizerViewModel batch writeSelectedChanges writes via BinWriteGateway and hides VE Model tab on MED17`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "404E.bin").apply { writeBytes(ByteArray(32)) }
        val kfldimxDef = fakeTableDef("KFLDIMX", unit = "%", rows = 2, cols = 2, zAddress = 0x2000)
        val kfldimxMap = Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(50.0, 60.0), arrayOf(55.0, 65.0)))
        val suggested = Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(52.0, 63.0), arrayOf(57.0, 68.0)))

        val cal = FakeCalibrationRepository().apply {
            updateState { it.copy(tables = listOf(kfldimxDef to kfldimxMap), tableDefinitions = listOf(kfldimxDef), binFile = bin, mapSource = bin) }
            assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to kfldimxMap)
        }
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "rs3", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val ws = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "rs3", openCarFamily = EcuPlatform.MED17, binFile = bin)
        )

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, workspace = ws))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "opt-med17")
            val vm = scope.get<OptimizerViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.isAdaptiveVe)
            assertFalse(vm.uiState.value.hasKfpbrk)
            assertEquals(7, vm.uiState.value.tabTitles.size)
            assertFalse("VE Model" in vm.uiState.value.tabTitles)

            val deltaMap = Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(2.0, 3.0), arrayOf(2.0, 3.0)))
            val deltaPct = Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(4.0, 5.0), arrayOf(3.6, 4.6)))
            val delta = domain.model.optimizer.MapDelta(
                mapName = "KFLDIMX",
                current = kfldimxMap,
                suggested = suggested,
                delta = deltaMap,
                deltaPercent = deltaPct,
                sampleCounts = Array(2) { IntArray(2) { 10 } },
                cellsWithData = 4,
                totalCells = 4,
                avgSamplesPerModifiedCell = 10.0
            )
            val change = SignalChain.Change(SignalChain.MapKey.KFLDIMX, "KFLDIMX", delta, "Boost headroom", SignalChain.LinkId.BOOST)
            val status = vm.writeSelectedChanges(listOf(change), kfldimxAxis = null)

            assertEquals("OK: 1 map(s) written to BIN successfully", status)
            assertEquals(1, writer.writtenBatches.size)
            assertEquals("KFLDIMX", writer.writtenBatches.single().second.single().first.tableName)

            val q0Def = fakeTableDef("KFLDRQ0", "KFLDRQ0", "%", rows = 2, cols = 2)
            val q0ZOnly = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(12.0, 14.0), arrayOf(15.0, 18.0)))
            val pidOutcome = vm.writePidGainsBatch(listOf(q0Def to q0ZOnly))
            assertEquals(domain.port.BinWriteOutcome.Success, pidOutcome)
            assertEquals(2, writer.writtenBatches.size)
            assertEquals("KFLDRQ0", writer.writtenBatches.last().second.single().first.tableName)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `OptimizerViewModel delegates ME7 5120 KFURL, KFLDIMX, and PID map normalization and denormalization to EcuMapCatalog`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "551M_5120.bin").apply { writeBytes(ByteArray(32)) }
        val logFile = File(tmp, "pull_5120.csv").apply { writeText("rpm\n3000\n") }

        // Overshoot/oscillating WOT pull across 1900..5500 RPM with tracking rows spanning 550..950 mbar rel boost
        // so KFLDIMX bins across cols 2..3 (physical 600..1000 hPa, ECU 300..500 hPa) and PidGainOptimizer hits
        // Finding-10 (<2500 RPM) AND raises D-gain into the zScale*maxEncodable ceiling!
        val n = 60
        val rpms = (0 until n).map { 1900.0 + it * 62.0 }
        val reqMap = (0 until n).map { i -> if (i < 20) 1600.0 else if (i < 40) 2000.0 else 2200.0 }
        val actMap = (0 until n).map { i ->
            when {
                i < 12 -> 1400.0 + i * 35.0         // overshoots even around 2000 RPM
                i < 20 -> 1600.0                     // tracking at 600 mbar rel boost -> ECU KFLDIMX col 2 (300 hPa)
                i < 32 -> 2200.0 - (i - 20) * 20.0   // overshoot > +150 mbar -> lowers Q0/Q1, raises Q2
                i < 44 -> 1820.0 + (i - 32) * 26.0   // oscillation reversal
                i < 52 -> 2400.0 - (i - 44) * 12.0   // high-RPM overshoot (~200 mbar |lde|)
                else -> 2000.0                       // tracking at 1000 mbar rel boost -> ECU KFLDIMX col 3 (500 hPa)
            }
        }
        val overshootLogs = mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to (0 until n).map { it * 0.05 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1000.0 },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to reqMap,
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to actMap,
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to List(n) { 62.0 },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to List(n) { 190.0 },
            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to List(n) { 185.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 185.0 },
            Me7LogFileContract.Header.SELECTED_GEAR_HEADER to List(n) { 3.0 }
        )

        val rpmAxis = arrayOf(2000.0, 3000.0, 4000.0, 5000.0)
        val dutyAxis = arrayOf(10.0, 30.0, 50.0, 70.0, 90.0)
        // Native 0.039063*X ECU-halved KFLDIMX X-axis [125, 200, 300, 500] hPa (= [250, 400, 600, 1000] physical!)
        val imxPressAxisEcu = arrayOf(125.0, 200.0, 300.0, 500.0)
        // Non-square 3-entry lde axis so transposed KFLDRQ2 is 3x4 (distinguishes transposed vs non-transposed shapes!)
        val ldeAxisEcu3 = arrayOf(100.0, 200.0, 350.0)
        val ldeAxisEcu4 = arrayOf(100.0, 200.0, 300.0, 400.0)

        val kfldrlDef = fakeTableDef("KFLDRL", unit = "%", rows = 4, cols = 5, zAddress = 0x1000)
        val kfldrlMap = Map3d(dutyAxis, rpmAxis, Array(4) { Array(5) { c -> dutyAxis[c] } })
        val kfldimxBase = fakeTableDef("KFLDIMX", unit = "%", rows = 4, cols = 4, zAddress = 0x2000)
        val kfldimxDef = kfldimxBase.copy(xAxis = kfldimxBase.xAxis?.copy(equation = "0.039063 * X"))
        val kfldimxMap = Map3d(imxPressAxisEcu, rpmAxis, Array(4) { Array(4) { 80.0 } })
        // Competing 5120-scaled KFLDIMX in cal.tables (unassigned) to pin preferExplicitPairs = true in OptimizerViewModel!
        val kfldimx5120CompetingBase = fakeTableDef("KFLDIMX (5120)", unit = "%", rows = 4, cols = 4, zAddress = 0x2080)
        val kfldimx5120CompetingDef = kfldimx5120CompetingBase.copy(xAxis = kfldimx5120CompetingBase.xAxis?.copy(equation = "0.078125 * X"))
        val kfldimx5120CompetingMap = Map3d(arrayOf(250.0, 400.0, 600.0, 1000.0), rpmAxis, Array(4) { Array(4) { 80.0 } })

        // 5120 2x-slope KFURL (0.000003 * X, maxU = 0.20 > 0.17): already scaled for 5120, must NOT be double-halved!
        val kfurl2xBase = fakeTableDef("KFURL", "KFURL 2x value", unit = "%/hPa", rows = 4, cols = 4, zAddress = 0x3000)
        val kfurl2xDef = kfurl2xBase.copy(zAxis = kfurl2xBase.zAxis.copy(equation = "0.000003 * X"))
        val kfurl2xMap = Map3d(rpmAxis, arrayOf(0.0, 10.0, 20.0, 30.0), Array(4) { Array(4) { 0.20 } })

        // KFLDRQ0 initialized to 30.0 native (15.0 physical -> even after overshoot reduction 0.6 * P_new >= 7.5 > Q2 ceiling 6.375!),
        // KFLDRQ1 (0.05*X -> max 12.75 native = 6.375 physical),
        // Non-square 3x4 transposed KFLDRQ2 (x=RPM 4 cols, y=lde 3 rows, 0.05*X -> max 12.75 native = 6.375 physical, init 12.0 native = 6.0 physical)
        fun pidDef(name: String, zAddr: Int, zEq: String, rows: Int, cols: Int, transposed: Boolean): data.parser.xdf.TableDefinition {
            val base = fakeTableDef(name, name, unit = "%", rows = rows, cols = cols, zAddress = zAddr)
            return base.copy(
                xAxis = base.xAxis?.copy(equation = if (transposed) "0.25 * X" else "10.0 * X"),
                yAxis = base.yAxis?.copy(equation = if (transposed) "10.0 * X" else "0.25 * X"),
                zAxis = base.zAxis.copy(equation = zEq, sizeBits = 8)
            )
        }
        // Non-square 4x3 non-transposed KFLDRQ0 (x=lde 3 cols, y=RPM 4 rows) pins non-transposed sampleCounts shape!
        val q0Def = pidDef("KFLDRQ0", 0x4000, "0.2 * X", rows = 4, cols = 3, transposed = false)
        val q0Map = Map3d(ldeAxisEcu3, rpmAxis, Array(4) { Array(3) { 30.0 } })
        val q1Def = pidDef("KFLDRQ1", 0x4100, "0.05 * X", rows = 4, cols = 4, transposed = false)
        val q1Map = Map3d(ldeAxisEcu4, rpmAxis, Array(4) { Array(4) { 10.0 } })
        val q2Def = pidDef("KFLDRQ2", 0x4200, "0.05 * X", rows = 3, cols = 4, transposed = true)
        val q2Map = Map3d(rpmAxis, ldeAxisEcu3, Array(3) { Array(4) { 12.0 } })

        // 5120 BIN marker (DSLGRAD = 562.5) to verify stock-scale logs + hack5120=false still preserve #317 KFLDIMX own-axis
        val dslgradDef = fakeTableDef("DSLGRAD", "DSLGRAD", unit = "hPa/V", rows = 1, cols = 1, zAddress = 0x5000)
        val dslgradMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(562.5)))

        val cal = FakeCalibrationRepository().apply {
            updateState {
                it.copy(
                    tables = listOf(
                        kfldrlDef to kfldrlMap,
                        kfldimx5120CompetingDef to kfldimx5120CompetingMap,
                        kfldimxDef to kfldimxMap,
                        kfurl2xDef to kfurl2xMap,
                        q0Def to q0Map,
                        q1Def to q1Map,
                        q2Def to q2Map,
                        dslgradDef to dslgradMap
                    ),
                    tableDefinitions = listOf(kfldrlDef, kfldimx5120CompetingDef, kfldimxDef, kfurl2xDef, q0Def, q1Def, q2Def, dslgradDef),
                    binFile = bin,
                    mapSource = bin
                )
            }
            assignSlot(CalibrationMapSlot.KFLDRL, kfldrlDef to kfldrlMap)
            assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to kfldimxMap)
            assignSlot(CalibrationMapSlot.KFURL, kfurl2xDef to kfurl2xMap)
            assignSlot(CalibrationMapSlot.KFLDRQ0, q0Def to q0Map)
            assignSlot(CalibrationMapSlot.KFLDRQ1, q1Def to q1Map)
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2Map)
        }
        val settings = FakeCarSettingsRepository(initialHack5120 = false)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        ).apply {
            encodableRangeResolver = { axis ->
                when {
                    axis.equation.contains("0.05") -> 0.0..12.75
                    axis.equation.contains("0.2") -> 0.0..32.0
                    else -> 0.0..100.0
                }
            }
        }
        // Boost Control's parse of the same rows: on KFLDIMX's own scale, half the sensor's on a 5120 file.
        fun boostRows(scale: Double) = EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = overshootLogs.mapValues { (header, values) ->
                if (header == Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER ||
                    header == Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER ||
                    header == Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER
                ) values.map { it * scale } else values
            }
        )
        val logsRepo = FakeLogSessionRepository().apply {
            nextLdrpidLogs = boostRows(0.5)
            nextOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(
                me7FormatValues = overshootLogs,
                normalizedFrom5120 = true
            )
        }
        val ws = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "s4", openCarFamily = EcuPlatform.ME7, binFile = bin)
        )

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    calibration = cal,
                    binWriter = writer,
                    settings = settings,
                    workspace = ws,
                    logsFactory = { logsRepo }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "opt-5120-delegation")
            val vm = scope.get<OptimizerViewModel> { parametersOf(ctx) }

            vm.onKfldimxFromSteadyDutyChanged(true)
            vm.onToolLogsChanged(OptimizerToolLogsInput("rev0:pull_5120.csv", listOf(logFile), "1 log"))
            advanceUntilIdle()

            val res = assertNotNull(vm.uiState.value.result, "Expected optimizer result")

            // 1. 2x-slope KFURL (0.000003 * X, 0.20) must NOT be double-halved to 0.10.
            val meanSimPssol = res.simulationResults.map { it.simulatedPssol }.average()
            assertTrue(
                meanSimPssol in 950.0..1450.0,
                "2x-slope KFURL (0.20) must NOT be double-halved to 0.10; mean simulatedPssol=$meanSimPssol mbar"
            )

            // 2. KFLDIMX on native 0.039063*X [125..500] ECU must be un-halved to [250..1000] physical for binning
            //    (so 600 mbar rel boost lands in col 2, NOT clamped into col 3!) AND denormalized back to [125..500] ECU!
            val imxDelta = assertNotNull(res.suggestedMaps.kfldimx, "Expected KFLDIMX delta")
            val sugImx = assertNotNull(res.suggestedKfldimx, "Expected suggestedKfldimx")
            assertEquals(imxPressAxisEcu.toList(), sugImx.xAxis.toList(), "suggestedKfldimx must denormalize X axis back to ECU [125..500]")
            assertEquals(imxPressAxisEcu.toList(), imxDelta.current.xAxis.toList())
            assertEquals(imxPressAxisEcu.toList(), imxDelta.suggested.xAxis.toList())
            assertEquals(imxPressAxisEcu.toList(), imxDelta.delta.xAxis.toList())
            assertEquals(imxPressAxisEcu.toList(), imxDelta.deltaPercent.xAxis.toList())
            assertEquals(rpmAxis.toList(), imxDelta.deltaPercent.yAxis.toList())
            assertEquals(4, imxDelta.deltaPercent.zAxis.size)
            assertEquals(4, imxDelta.deltaPercent.zAxis[0].size)
            for (r in 0 until 4) {
                for (c in 0 until 4) {
                    assertEquals(
                        imxDelta.suggested.zAxis[r][c] - imxDelta.current.zAxis[r][c],
                        imxDelta.delta.zAxis[r][c],
                        1e-4
                    )
                    assertEquals(
                        ((imxDelta.suggested.zAxis[r][c] - imxDelta.current.zAxis[r][c]) / imxDelta.current.zAxis[r][c]) * 100.0,
                        imxDelta.deltaPercent.zAxis[r][c],
                        1e-4
                    )
                }
            }
            val col2Samples = imxDelta.sampleCounts.sumOf { it[2] }
            assertTrue(
                col2Samples > 0,
                "600 mbar physical tracking rows must bin into col 2 (300 ECU = 600 physical), not clamp to col 3; colCounts=${(0..3).map { c -> imxDelta.sampleCounts.sumOf { it[c] } }}"
            )

            // 3. Non-square 3x4 transposed 5120 KFLDRQ2:
            //    P=30 native (15 physical -> 0.6*P_new >= 7.5), Q2=12 native (6 physical -> raised ~1.25x = 7.5)
            //    MUST clamp at zScale*maxEncodable = 0.5*12.75 = 6.375 physical -> denormalized = 12.75 native exact!
            val pidOpt = assertNotNull(res.pidOptimization, "Expected PID optimization result")
            val sugQ2 = assertNotNull(pidOpt.suggestedKfldrq2, "Expected KFLDRQ2 suggestion")
            val deltaQ2 = assertNotNull(pidOpt.kfldrq2Delta, "Expected KFLDRQ2 delta")
            assertEquals(rpmAxis.toList(), sugQ2.xAxis.toList())
            assertEquals(ldeAxisEcu3.toList(), sugQ2.yAxis.toList())
            assertEquals(3, sugQ2.zAxis.size, "Non-square 3x4 transposed KFLDRQ2 must keep 3 rows (lde)")
            assertEquals(4, sugQ2.zAxis[0].size, "Non-square 3x4 transposed KFLDRQ2 must keep 4 cols (RPM)")
            // Finding 10 on col 0 (2000 RPM < 2500 RPM): stays 12.0
            for (r in sugQ2.zAxis.indices) {
                assertEquals(12.0, sugQ2.zAxis[r][0], 1e-6)
            }
            // High-RPM overshoot row 0 (ECU 100 = 200 mbar physical) MUST hit exact 12.75 native ceiling!
            val row0HighRpmMax = (1 until sugQ2.zAxis[0].size).maxOf { c -> sugQ2.zAxis[0][c] }
            assertEquals(
                12.75,
                row0HighRpmMax,
                1e-4,
                "KFLDRQ2 must clamp at maxEncodable*zScale (6.375 phys -> 12.75 native); got $row0HighRpmMax"
            )
            // Assert ALL denormalizeDelta fields on non-square 3x4 KFLDRQ2 (current, suggested, delta, deltaPercent, sampleCounts)
            assertEquals(3, deltaQ2.current.zAxis.size)
            assertEquals(4, deltaQ2.current.zAxis[0].size)
            assertEquals(3, deltaQ2.suggested.zAxis.size)
            assertEquals(4, deltaQ2.suggested.zAxis[0].size)
            assertEquals(3, deltaQ2.deltaPercent.zAxis.size)
            assertEquals(4, deltaQ2.deltaPercent.zAxis[0].size)
            assertEquals(3, deltaQ2.sampleCounts.size)
            assertEquals(4, deltaQ2.sampleCounts[0].size)
            assertEquals(rpmAxis.toList(), deltaQ2.deltaPercent.xAxis.toList())
            assertEquals(ldeAxisEcu3.toList(), deltaQ2.deltaPercent.yAxis.toList())
            for (r in 0 until 3) {
                for (c in 0 until 4) {
                    assertEquals(12.0, deltaQ2.current.zAxis[r][c], 1e-6)
                    assertEquals(sugQ2.zAxis[r][c], deltaQ2.suggested.zAxis[r][c], 1e-6)
                    assertEquals(sugQ2.zAxis[r][c] - 12.0, deltaQ2.delta.zAxis[r][c], 1e-6)
                    assertEquals(((sugQ2.zAxis[r][c] - 12.0) / 12.0) * 100.0, deltaQ2.deltaPercent.zAxis[r][c], 1e-4)
                }
            }
            assertTrue(deltaQ2.sampleCounts[0].drop(1).sum() > 0)
            assertEquals(0, deltaQ2.sampleCounts[1].sum())
            assertEquals(0, deltaQ2.sampleCounts[2].sum())

            // 4. Non-transposed non-square 4x3 KFLDRQ0 & 4x4 KFLDRQ1 suggestions + deltas must be non-null and denormalized to native Z & X!
            val sugQ0 = assertNotNull(pidOpt.suggestedKfldrq0, "Expected non-null KFLDRQ0 suggestion")
            val deltaQ0 = assertNotNull(pidOpt.kfldrq0Delta, "Expected non-null KFLDRQ0 delta")
            assertEquals(ldeAxisEcu3.toList(), sugQ0.xAxis.toList())
            assertEquals(ldeAxisEcu3.toList(), deltaQ0.current.xAxis.toList())
            assertEquals(ldeAxisEcu3.toList(), deltaQ0.suggested.xAxis.toList())
            assertEquals(ldeAxisEcu3.toList(), deltaQ0.deltaPercent.xAxis.toList())
            assertEquals(30.0, deltaQ0.current.zAxis[0][0], 1e-6, "KFLDRQ0 delta.current must be denormalized back to 30.0 native")
            assertTrue(sugQ0.zAxis.flatMap { it.asList() }.min() in 22.0..29.5, "KFLDRQ0 must reduce in native scale (22..29.5), not left halved at ~13")
            assertEquals(sugQ0.zAxis[1][0] - 30.0, deltaQ0.delta.zAxis[1][0], 1e-6)
            assertEquals(4, deltaQ0.deltaPercent.zAxis.size)
            assertEquals(3, deltaQ0.deltaPercent.zAxis[0].size)
            assertEquals(((sugQ0.zAxis[1][0] - 30.0) / 30.0) * 100.0, deltaQ0.deltaPercent.zAxis[1][0], 1e-4)
            assertEquals(4, deltaQ0.sampleCounts.size, "Non-transposed 4x3 KFLDRQ0 sampleCounts must preserve 4 RPM rows")
            assertEquals(3, deltaQ0.sampleCounts[0].size, "Non-transposed 4x3 KFLDRQ0 sampleCounts must preserve 3 lde cols")
            assertTrue(deltaQ0.sampleCounts.sumOf { it.sum() } > 0)

            val sugQ1 = assertNotNull(pidOpt.suggestedKfldrq1, "Expected non-null KFLDRQ1 suggestion")
            val deltaQ1 = assertNotNull(pidOpt.kfldrq1Delta, "Expected non-null KFLDRQ1 delta")
            assertEquals(ldeAxisEcu4.toList(), sugQ1.xAxis.toList())
            assertEquals(ldeAxisEcu4.toList(), deltaQ1.current.xAxis.toList())
            assertEquals(10.0, deltaQ1.current.zAxis[0][0], 1e-6, "KFLDRQ1 delta.current must be denormalized back to 10.0 native")
            assertTrue(sugQ1.zAxis.flatMap { it.asList() }.min() in 7.0..9.8, "KFLDRQ1 must reduce in native scale (7..9.8), not left halved at ~4.5")
            assertEquals(4, deltaQ1.deltaPercent.zAxis.size)
            assertEquals(4, deltaQ1.deltaPercent.zAxis[0].size)
            assertEquals(((sugQ1.zAxis[1][0] - 10.0) / 10.0) * 100.0, deltaQ1.deltaPercent.zAxis[1][0], 1e-4)
            assertEquals(4, deltaQ1.sampleCounts.size)
            assertTrue(deltaQ1.sampleCounts.sumOf { it.sum() } > 0)

            // 5. Sluggish low-boost pull (zero overshoot, wgdc < imax): raises KFLDRQ0 & KFLDRQ1 into their
            //    zScale*maxEncodable ceilings (32.0 and 12.75 native), killing removal of *.times(zScale) on Q0 & Q1!
            val sluggishLogs = overshootLogs.toMutableMap().apply {
                put(Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER, List(n) { 2100.0 })
                put(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, List(n) { 1880.0 }) // lde = +220 mbar physical
                put(Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER, List(n) { 55.0 }) // below 80% imax -> sluggish, not windup
            }
            val q1NearMax = Map3d(ldeAxisEcu4, rpmAxis, Array(4) { Array(4) { 12.0 } })
            cal.assignSlot(CalibrationMapSlot.KFLDRQ1, q1Def to q1NearMax)
            logsRepo.nextOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(
                me7FormatValues = sluggishLogs,
                normalizedFrom5120 = true
            )
            vm.onToolLogsChanged(OptimizerToolLogsInput("rev0:pull_sluggish_5120.csv", listOf(logFile), "1 log"))
            advanceUntilIdle()
            val sluggishPid = assertNotNull(vm.uiState.value.result?.pidOptimization)
            val sluggishQ0 = assertNotNull(sluggishPid.suggestedKfldrq0)
            val sluggishQ1 = assertNotNull(sluggishPid.suggestedKfldrq1)
            assertEquals(
                32.0,
                sluggishQ0.zAxis.flatMap { it.asList() }.max(),
                1e-4,
                "KFLDRQ0 must clamp at maxEncodable*zScale (16.0 phys -> 32.0 native)"
            )
            assertEquals(
                12.75,
                sluggishQ1.zAxis.flatMap { it.asList() }.max(),
                1e-4,
                "KFLDRQ1 must clamp at maxEncodable*zScale (6.375 phys -> 12.75 native)"
            )

            // 6. Native-slope KFURL (0.00000457763671875 * X, [0][0]=0.165 <= 0.17, other cells=0.21 > 0.17)
            //    with settings.hack5120=true AND physical-scale logs (normalizedFrom5120=false):
            //    - Halves kfurlMap (maxU=0.21 -> kfurlZScale=0.5)
            //    - Halves auto-populated scalar 0.165 via rawAuto match (<= 0.17, pinning OptimizerViewModel rawAuto forwarding!)
            //    - Keeps simulatedPssol ≈ 2129 mbar AND predictedLoadSeries realistic (<240%, never doubled ~310%)!
            val kfurlNativeDef = kfurl2xBase.copy(
                tableName = "KFURL",
                tableDescription = "KFURL native",
                zAxis = kfurl2xBase.zAxis.copy(equation = "0.00000457763671875 * X")
            )
            val kfurlNativeMap = Map3d(
                rpmAxis,
                arrayOf(0.0, 10.0, 20.0, 30.0),
                Array(4) { r -> Array(4) { c -> if (r == 0 && c == 0) 0.165 else 0.21 } }
            )
            cal.assignSlot(CalibrationMapSlot.KFURL, kfurlNativeDef to kfurlNativeMap)
            cal.updateState {
                it.copy(
                    tables = it.tables.filterNot { (d, _) -> d.tableName == "KFURL" } + (kfurlNativeDef to kfurlNativeMap),
                    tableDefinitions = it.tableDefinitions.filterNot { d -> d.tableName == "KFURL" } + kfurlNativeDef
                )
            }
            logsRepo.nextOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(
                me7FormatValues = overshootLogs,
                normalizedFrom5120 = false
            )
            vm.onKfurlChanged("0.1650")
            settings.setHack5120(true)
            advanceUntilIdle()
            val car5120Res = assertNotNull(vm.uiState.value.result)
            val car5120MeanPssol = car5120Res.simulationResults.map { it.simulatedPssol }.average()
            assertTrue(
                car5120MeanPssol in 1850.0..2400.0,
                "settings.hack5120=true with physical-scale logs MUST halve native KFURL (0.21->0.105); pssol=$car5120MeanPssol"
            )
            val meanPredictedLoad = assertNotNull(car5120Res.prediction).predictedLoadSeries.map { it.second }.average()
            assertTrue(
                meanPredictedLoad in 120.0..220.0,
                "Normalized scalar KFURL (0.165->0.0825 via rawAuto) must keep predicted load realistic (120..220%), not ~305%; got $meanPredictedLoad"
            )
            assertTrue(
                car5120Res.warnings.none { it.contains("(current: 0.165)") },
                "KFURL solver warning must report physical normalized scalar, not raw doubled 0.165: ${car5120Res.warnings}"
            )

            // 6b. Workspace openCarHack5120=true with settings.hack5120=false AND normalizedFrom5120=false MUST ALSO
            //     trigger 5120 normalization (pins the workspace.state.value.openCarHack5120 half of currentHack5120)!
            settings.setHack5120(false)
            ws.setState(ws.state.value.copy(openCarHack5120 = true))
            advanceUntilIdle()
            val ws5120Res = assertNotNull(vm.uiState.value.result)
            val ws5120MeanPssol = ws5120Res.simulationResults.map { it.simulatedPssol }.average()
            assertTrue(
                ws5120MeanPssol in 1850.0..2400.0,
                "workspace.openCarHack5120=true must halve native KFURL even when settings.hack5120=false; pssol=$ws5120MeanPssol"
            )
            val wsImxDelta = assertNotNull(ws5120Res.suggestedMaps.kfldimx)
            assertTrue(wsImxDelta.sampleCounts.sumOf { it[2] } > 0, "workspace.openCarHack5120=true must un-halve KFLDIMX for binning")

            // 6c. 5120 car with NO KFURL map (e.g. XDF omits KFURL or duplicate-KFURL unassigned) and raw doubled scalar 0.20:
            //     scalar > 0.17 MUST still halve to 0.10 so simulatedPssol stays physical (~2100 mbar), not collapsed (~1100 mbar)!
            cal.assignSlot(CalibrationMapSlot.KFURL, null)
            cal.updateState {
                it.copy(
                    tables = it.tables.filterNot { (d, _) -> d.tableName == "KFURL" },
                    tableDefinitions = it.tableDefinitions.filterNot { d -> d.tableName == "KFURL" }
                )
            }
            vm.onKfurlChanged("0.2000")
            advanceUntilIdle()
            val noMap5120Res = assertNotNull(vm.uiState.value.result)
            val noMap5120Pssol = noMap5120Res.simulationResults.map { it.simulatedPssol }.average()
            assertTrue(
                noMap5120Pssol in 1850.0..2400.0,
                "5120 mode without KFURL map must still halve scalar 0.20 -> 0.10; pssol=$noMap5120Pssol"
            )
            // Restore KFURL map before Step 7
            cal.assignSlot(CalibrationMapSlot.KFURL, kfurlNativeDef to kfurlNativeMap)
            cal.updateState {
                it.copy(
                    tables = it.tables + (kfurlNativeDef to kfurlNativeMap),
                    tableDefinitions = it.tableDefinitions + kfurlNativeDef
                )
            }

            logsRepo.nextLdrpidLogs = boostRows(1.0)
            // 7. With settings.hack5120=false, workspace.openCarHack5120=false, AND normalizedFrom5120=false
            //    (even with DSLGRAD=562.5 in tables), UI must NOT auto-halve KFURL or auto-double KFLDIMX.
            ws.setState(ws.state.value.copy(openCarHack5120 = false))
            advanceUntilIdle()
            val stockLogRes = assertNotNull(vm.uiState.value.result)
            val stockLogMeanPssol = stockLogRes.simulationResults.map { it.simulatedPssol }.average()
            assertTrue(
                stockLogMeanPssol in 900.0..1400.0,
                "car.hack5120=false + normalizedFrom5120=false must NOT auto-halve KFURL from BIN DSLGRAD; pssol=$stockLogMeanPssol"
            )
            val stockImxDelta = assertNotNull(stockLogRes.suggestedMaps.kfldimx)
            assertEquals(0, stockImxDelta.sampleCounts.sumOf { it[2] }, "Un-doubled ECU [125..500] KFLDIMX clamps >=600 mbar into col 3")
            assertTrue(stockImxDelta.sampleCounts.sumOf { it[3] } > 0)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
