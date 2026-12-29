package ui.screens.ldrpid

import domain.session.PidGainMap
import domain.session.optimizePidGains

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.Revision
import data.project.draft.Draft
import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import data.writer.BinWriter
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FixedDutyRevision
import domain.model.pidgains.OscillationDetector
import domain.model.pidgains.OscillationSpec
import domain.model.pidgains.SteadyGainMaps
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository.Companion.UNASSIGNED_REVISION
import domain.port.ProjectWorkspaceState
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import domain.session.CarSession
import ecu.api.EcuLogAdapter
import kotlin.math.PI
import kotlin.math.round
import kotlin.math.sin
import kotlin.test.assertFalse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The PID gains view of an ME7 car, whose one 2D gain map is KFLDRQ2, over a pull that overshoots its request. */
@OptIn(ExperimentalCoroutinesApi::class)
class PidGainsViewModelTest {

    private val rpm = arrayOf(2000.0, 3500.0, 5000.0, 6500.0)
    private val lde = arrayOf(50.0, 100.0, 200.0, 400.0)

    private val q2Def = fakeTableDef("KFLDRQ2", "KFLDRQ2", "%", rows = 4, cols = 4, xUnit = "mbar", yUnit = "1/min")
    private val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 30.0 } })
    private val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 4, cols = 3, xUnit = "%", yUnit = "1/min")
    private val drl = Map3d(arrayOf(20.0, 50.0, 80.0), rpm, Array(4) { arrayOf(20.0, 50.0, 80.0) })
    private val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 4, cols = 2, xUnit = "mbar", yUnit = "1/min")
    private val imx = Map3d(arrayOf(500.0, 1500.0), rpm, Array(4) { Array(2) { 80.0 } })

    /** Short of the request for five samples, then 200 mbar over it. */
    private val overshoot = EcuLogAdapter.ParsedLdrpidLogs(
        me7FormatValues = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(20) { it * 0.05 },
            Header.RPM_COLUMN_HEADER to List(20) { 3500.0 + it * 25.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(20) { 99.0 },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to List(20) { 70.0 },
            Header.BAROMETRIC_PRESSURE_HEADER to List(20) { 1000.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(20) { if (it < 5) 2200.0 else 2700.0 },
            Header.REQUESTED_PRESSURE_HEADER to List(20) { 2500.0 }
        )
    )

    private class Page(
        val vm: PidGainsViewModel,
        val calibration: FakeCalibrationRepository,
        val writer: FakeBinWriteGateway,
        val logs: FakeLogSessionRepository
    )

    private fun TestScope.page(tmp: File, gate: CompletableDeferred<Unit>? = null, test: TestScope.(Page) -> Unit) {
        val bin = File(tmp, "8D0907551M.bin").apply { writeBytes(ByteArray(64)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(q2Def to q2, drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(q2Def, drlDef, imxDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = overshoot
            suspendGate = gate
        }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log from Rev. 0", hasLogs = true)
            advanceUntilIdle()
            test(Page(vm, cal, writer, logs))
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `the one write holds the changed gain map without its axes`(@TempDir tmp: File) = runTest {
        page(tmp) { page ->
            assertEquals("KFLDRQ2", page.vm.uiState.value.gain)
            val suggested = assertNotNull(page.vm.uiState.value.suggested("KFLDRQ2"))
            assertTrue(suggested.zAxis.any { row -> row.any { it > 30.0 } }, "an overshoot raises D")

            page.vm.requestWrite()
            assertEquals("Are you sure you want to write KFLDRQ2 to the binary?", page.vm.uiState.value.pendingWrite?.message)
            assertEquals(BinWriteOutcome.Success, page.vm.confirmWrite())

            val (definition, map) = page.writer.writtenBatches.single().second.single()
            assertEquals("KFLDRQ2", definition.tableName)
            assertEquals(0, map.xAxis.size + map.yAxis.size, "the lde and rpm axes are shared and stay")
            assertEquals(suggested.zAxis.map { it.toList() }, map.zAxis.map { it.toList() })
        }
    }

    @Test
    fun `a typed gain is what is written, and reset goes back to the suggestion`(@TempDir tmp: File) = runTest {
        page(tmp) { page ->
            val typed = Map3d(lde, rpm, Array(4) { Array(4) { 31.0 } })
            page.vm.edit("KFLDRQ2", typed)
            assertEquals(31.0, page.vm.uiState.value.writes.single().second.zAxis[0][0])

            page.vm.reset("KFLDRQ2")

            assertEquals(
                page.vm.uiState.value.suggested("KFLDRQ2")?.zAxis?.map { it.toList() },
                page.vm.uiState.value.writes.single().second.zAxis.map { it.toList() }
            )
        }
    }

    @Test
    fun `KFLDRQ2 with a 0 pct baseline uses FR cap directly and ignores optimizer`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val pDef = fakeTableDef("LDRQ0DY", "LDRQ0DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val pMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(5.0, 20.0, 20.0, 20.0)))
        val iDef = fakeTableDef("LDRQ1DY", "LDRQ1DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val iMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0, 10.0, 10.0)))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(pDef to pMap, iDef to iMap, q2Def to q2, drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(pDef, iDef, q2Def, drlDef, imxDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid-fr")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log", hasLogs = true)
            vm.onSweepChanged(
                PidSweepInputs(
                    baseOverAmbientHpa = mapOf(3500.0 to 450.0, 5000.0 to 450.0),
                    fullLoadOverAmbientHpa = mapOf(3500.0 to 1250.0, 5000.0 to 1250.0),
                    hasBaselineRun = true
                )
            )
            advanceUntilIdle()
            val s = vm.uiState.value
            // LDRQ1DY is typeable and gets a load-step suggestion when the pull overshoots after a load step (#472).
            assertTrue(s.entries.any { it.symbol == "LDRQ1DY" })
            assertFalse(s.isFileOnly("LDRQ1DY"))
            val iSug = assertNotNull(s.suggested("LDRQ1DY"))
            assertTrue(iSug.zAxis[0][1] in 7.8..9.2, "3500 rpm LDRQ1DY must step down on overshoot, got ${iSug.zAxis[0][1]}")
            assertEquals(10.0, iSug.zAxis[0][0], 1e-6)
            assertTrue("LDRQ1DY" in s.bandMapNames)
            assertTrue(s.writes.any { it.first.tableName == "LDRQ1DY" })

            // emax = 800 hPa -> P = 12.5 %/100 hPa; 2000 rpm stays 5.0 (never raise), others lowered to 12.5.
            val pSug = assertNotNull(s.suggested("LDRQ0DY"))
            assertEquals(listOf(5.0, 12.5, 12.5, 12.5), pSug.zAxis[0].toList())

            // KFLDRQ2 uses FR cap directly (0.6 * 12.5 = 7.5), NOT optimizer's > 30!
            val q2Sug = assertNotNull(s.suggested("KFLDRQ2"))
            assertEquals(PidGainMethod.FR_SWEEP, s.method("KFLDRQ2"))
            assertEquals(listOf(0.0, 0.0, 0.0, 0.0), q2Sug.zAxis[0].toList()) // 2000 rpm < 2500
            assertEquals(listOf(0.0, 7.5, 7.5, 7.5), q2Sug.zAxis[1].toList()) // 3500 rpm: 50 < 100
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `without baseline 2D KFLDRQ2 keeps optimizer while LDRQ0DY asks for Measured and tick stays hidden`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val pDef = fakeTableDef("LDRQ0DY", "LDRQ0DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val pMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(5.0, 20.0, 20.0, 20.0)))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(pDef to pMap, q2Def to q2, drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(pDef, q2Def, drlDef, imxDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid-nobase")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log", hasLogs = true)
            advanceUntilIdle()
            val s = vm.uiState.value
            assertTrue(s.activeNeedsBaseline)
            assertTrue(s.showNoBaselineBanner)
            assertFalse(s.canOfferSteadyTick)
            assertEquals(PidGainMethod.OPTIMIZER, s.method("KFLDRQ2"))
            val q2Suggested = assertNotNull(s.suggested("KFLDRQ2"))
            // Without a 0% baseline, 1D LDRQ0DY is never passed as a reference P cap: row 1 (3500 rpm)
            // stays above 0.6 * 20.0 = 12.0 (same as without LDRQ0DY).
            assertTrue(
                q2Suggested.zAxis[1].all { it >= 30.0 * 0.75 - 1e-6 && it <= 30.0 * 1.30 + 1e-6 },
                "Expected KFLDRQ2 row 1 within 0.75..1.30 of 30.0, got ${q2Suggested.zAxis[1].toList()}"
            )
            assertTrue(
                q2Suggested.zAxis[1].any { it > 30.0 },
                "Overshoot pull must raise KFLDRQ2 above 30.0 without a 0% baseline, got ${q2Suggested.zAxis[1].toList()}"
            )
            assertNull(s.suggested("LDRQ0DY"))
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `without baseline 1D LDRQ0DY and LDRQ1DY do not change KFLDRQ2 suggestion or exceed 0_75 to 1_30`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val pDef = fakeTableDef("LDRQ0DY", "LDRQ0DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val pMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(5.0, 10.0, 10.0, 10.0)))
        val iDef = fakeTableDef("LDRQ1DY", "LDRQ1DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val iMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(4.0, 4.0, 4.0, 4.0)))

        suspend fun runCase(with1d: Boolean): PidGainsUiState {
            val tables = buildList {
                if (with1d) {
                    add(pDef to pMap)
                    add(iDef to iMap)
                }
                add(q2Def to q2)
                add(drlDef to drl)
                add(imxDef to imx)
            }
            val cal = FakeCalibrationRepository(
                CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = bin, mapSource = bin)
            )
            cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
            cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
            val writer = FakeBinWriteGateway(
                WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
            )
            val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
            val koin = MxTKoin.createApplication(
                listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
            )
            return try {
                val context = CarContext.forPlatform(EcuPlatform.ME7)
                val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid-1d-$with1d")
                val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
                vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log", hasLogs = true)
                advanceUntilIdle()
                vm.uiState.value.also { vm.close() }
            } finally {
                koin.close()
            }
        }

        val without1d = runCase(with1d = false)
        val with1d = runCase(with1d = true)
        val expected = assertNotNull(without1d.suggested("KFLDRQ2")).zAxis
        val actual = assertNotNull(with1d.suggested("KFLDRQ2")).zAxis
        assertEquals(
            expected.map { it.toList() },
            actual.map { it.toList() },
            "Adding 1D LDRQ0DY and LDRQ1DY must not change KFLDRQ2 suggestion without a 0% baseline"
        )
        for (r in actual.indices) {
            for (c in actual[r].indices) {
                val was = q2.zAxis[r][c]
                val now = actual[r][c]
                if (now == was) continue
                if (rpm[r] < 2500.0) {
                    assertEquals(0.0, now, 1e-6, "Below 2500 rpm KFLDRQ2 must be 0")
                } else if (was > 0.0) {
                    assertTrue(
                        now in (was * 0.75 - 1e-6)..(was * 1.30 + 1e-6),
                        "KFLDRQ2[$r][$c] moved from $was to $now (outside 0.75..1.30)"
                    )
                }
            }
        }
        assertNull(with1d.suggested("LDRQ0DY"))
        val iSug = assertNotNull(with1d.suggested("LDRQ1DY"))
        assertTrue(iSug.zAxis[0][1] in (4.0 * 0.78 - 1e-6)..(4.0 * 0.92 + 1e-6))
        val writeNames = with1d.writes.map { it.first.tableName }.toSet()
        assertFalse("LDRQ0DY" in writeNames, "LDRQ0DY must not be written without a baseline")
        assertTrue("LDRQ1DY" in writeNames, "LDRQ1DY enters writes when the load step moves it")
    }

    @Test
    fun `MED17 car with 2D KFLDRQ0 and KFLDRQ1 keeps optimizer suggestions for all three maps`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "rs3.bin").apply { writeBytes(ByteArray(64)) }
        val q0Def = fakeTableDef("KFLDRQ0", "KFLDRQ0", "%/100hPa", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
        val q1Def = fakeTableDef("KFLDRQ1", "KFLDRQ1", "%/100hPa", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
        val q0 = Map3d(lde, rpm, Array(4) { Array(4) { 10.0 } })
        val q1 = Map3d(lde, rpm, Array(4) { Array(4) { 5.0 } })
        val tables = listOf(q0Def to q0, q1Def to q1, q2Def to q2, drlDef to drl, imxDef to imx)
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = bin, mapSource = bin)
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ0, q0Def to q0)
        cal.assignSlot(CalibrationMapSlot.KFLDRQ1, q1Def to q1)
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "rs3", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "med17-2d-opt")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log", hasLogs = true)
            advanceUntilIdle()
            val s = vm.uiState.value
            val direct = assertNotNull(
                optimizePidGains(
                    overshoot.me7FormatValues,
                    PidGainMap(q0, null),
                    PidGainMap(q1, null),
                    PidGainMap(q2, null),
                    drl, imx, EcuPlatform.MED17
                )
            )
            val cases = listOf(
                Triple("KFLDRQ0", q0, assertNotNull(direct.suggestedKfldrq0) to (0.75..1.25)),
                Triple("KFLDRQ1", q1, assertNotNull(direct.suggestedKfldrq1) to (0.75..1.25)),
                Triple("KFLDRQ2", q2, assertNotNull(direct.suggestedKfldrq2) to (0.75..1.30))
            )
            for ((name, orig, expectedAndBounds) in cases) {
                val (expectedMap, bounds) = expectedAndBounds
                assertEquals(PidGainMethod.OPTIMIZER, s.method(name))
                val actual = assertNotNull(s.suggested(name)).zAxis
                assertEquals(
                    expectedMap.zAxis.map { it.toList() },
                    actual.map { it.toList() },
                    "$name suggestion must match optimizePidGains cell by cell"
                )
                for (r in actual.indices) for (c in actual[r].indices) {
                    val was = orig.zAxis[r][c]; val now = actual[r][c]
                    if (now == was) continue
                    assertTrue(
                        now in (was * bounds.start - 1e-6)..(was * bounds.endInclusive + 1e-6),
                        "$name[$r][$c] moved from $was to $now (outside $bounds)"
                    )
                }
            }
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `MED17 offers no write for an optimizer step smaller than one stored count`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "rs3.bin").apply { writeBytes(ByteArray(64)) }
        // Whole counts: at 3.0 every raise of at most 30 % is stored as 3 again.
        val q0Def = fakeTableDef("KFLDRQ0", "KFLDRQ0", "%/100hPa", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
        val q1Def = fakeTableDef("KFLDRQ1", "KFLDRQ1", "%/100hPa", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
        val three = Map3d(lde, rpm, Array(4) { Array(4) { 3.0 } })
        val tables = listOf(q0Def to three, q1Def to three, q2Def to three, drlDef to drl, imxDef to imx)
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = bin, mapSource = bin)
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ0, q0Def to three)
        cal.assignSlot(CalibrationMapSlot.KFLDRQ1, q1Def to three)
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to three)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "rs3", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        ).apply { storedValueResolver = BinWriter::storedValue }
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "med17-step")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log", hasLogs = true)
            advanceUntilIdle()

            val optimized = assertNotNull(vm.uiState.value.optimization?.suggestedKfldrq2)
            assertTrue(optimized.zAxis.any { row -> row.any { it > 3.0 && it < 4.0 } }, "the overshoot raises D by less than a count")
            val state = vm.uiState.value
            for (name in listOf("KFLDRQ0", "KFLDRQ1", "KFLDRQ2")) {
                for (row in assertNotNull(state.suggested(name)).zAxis) {
                    for (value in row) assertEquals(kotlin.math.floor(value), value, "$name suggests a value the map cannot store")
                }
            }
            assertFalse("KFLDRQ2" in state.writes.map { it.first.tableName })
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `fixed-duty run blocks steady tick and oscillation run hides dynamic suggestions`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "s4.bin").apply { writeBytes(ByteArray(64)) }
        val sPDef = fakeTableDef("LDRQ0S", "LDRQ0S", "%/100hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val sP = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(10.0)))
        val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val sI = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.0, 0.0, 0.0, 0.0)))
        val limDef = fakeTableDef("UMDYLDR", "UMDYLDR", "hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val lim = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2550.0)))
        val sineLogs = EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = mapOf(
                Header.TIME_STAMP_COLUMN_HEADER to List(60) { it * 0.05 },
                Header.RPM_COLUMN_HEADER to List(60) { 4000.0 },
                Header.THROTTLE_PLATE_ANGLE_HEADER to List(60) { 100.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to List(60) { 70.0 },
                Header.BAROMETRIC_PRESSURE_HEADER to List(60) { 1000.0 },
                Header.REQUESTED_PRESSURE_HEADER to List(60) { 2500.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(60) { 2500.0 - 80.0 * sin(2.0 * PI * 2.0 * it * 0.05) }
            )
        )
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(sPDef to sP, sIDef to sI, limDef to lim, q2Def to q2, drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(sPDef, sIDef, limDef, q2Def, drlDef, imxDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = sineLogs }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid-osc")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            val spec = OscillationSpec("LDRQ0S", "LDRQ1ST", listOf("UMDYLDR"), 0.05)
            val baseSteady = SteadyGainMaps.resolve(
                listOf(
                    sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.0))),
                    sIDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3, 0.3))),
                    limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0)))
                ),
                spec = spec
            )
            val baseMaps = BoostRunMaps(drlDef to drl, null, null, null, null, null, null, null, steadyGains = baseSteady)
            val runMaps = baseMaps.copy(steadyGains = SteadyGainMaps.resolve(listOf(sPDef to sP, sIDef to sI, limDef to lim), spec = spec))
            val baseSnap = FixedDutyRevision.Snapshot(0, null, baseMaps)

            // Fixed-duty run blocks steady tick.
            vm.onSweepChanged(PidSweepInputs(mapOf(3500.0 to 400.0), mapOf(3500.0 to 1200.0), hasBaselineRun = true))
            vm.onRunContext(FixedDutyContext(runMaps, FixedDutyRevision.Resolution(baseSnap, heldDuty = 10, retainedCutDuty = null), 1, true, false, 1.0, 1.0))
            assertFalse(vm.uiState.value.canOfferSteadyTick)

            // Oscillation run hides dynamic suggestions and computes steady P=4.0, I=0.5.
            val oscFile = File(tmp, "osc.csv")
            vm.onRunContext(FixedDutyContext(runMaps, FixedDutyRevision.Resolution(baseSnap, null, null, oscillationBase = baseSnap), 1, true, false, 1.0, 1.0))
            vm.onToolLogsChanged("rev1:osc.csv", listOf(oscFile), "1 log", hasLogs = true, logsByRevision = mapOf(oscFile to 1))
            advanceUntilIdle()
            val s = vm.uiState.value
            assertTrue(s.holdsOscillationRun)
            assertNull(s.suggested("KFLDRQ2"))
            val res = assertNotNull(s.steadyResult)
            assertEquals(4.0, res.steadyP, 0.05)
            assertEquals(0.5, assertNotNull(res.steadyI), 0.05)

            // Tick on -> writes oscillation result + restores UMDYLDR to base 100.0.
            vm.setSteadyTicked(true)
            val onWrites = vm.uiState.value.writes.associateBy { it.first.tableName }
            assertEquals(4.0, onWrites["LDRQ0S"]!!.second.zAxis[0][0], 0.05)
            assertEquals(0.5, onWrites["LDRQ1ST"]!!.second.zAxis[0][0], 0.05)
            assertEquals(100.0, onWrites["UMDYLDR"]!!.second.zAxis[0][0], 1e-6)

            // Tick off -> restores all three to base values!
            vm.setSteadyTicked(false)
            val offWrites = vm.uiState.value.writes.associateBy { it.first.tableName }
            assertEquals(2.0, offWrites["LDRQ0S"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(0.3, offWrites["LDRQ1ST"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(100.0, offWrites["UMDYLDR"]!!.second.zAxis[0][0], 1e-6)
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `MED17 missing gear or factor map falls back to optimizer dynamically and restores base steady I`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "404e.bin").apply { writeBytes(ByteArray(64)) }
        val q0Def = fakeTableDef("KFLDRQ0", "KFLDRQ0", "%/100hPa", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
        val q1Def = fakeTableDef("KFLDRQ1", "KFLDRQ1", "%/100hPa", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
        val q0 = Map3d(lde, rpm, Array(4) { Array(4) { 40.0 } })
        val q1 = Map3d(lde, rpm, Array(4) { Array(4) { 15.0 } })
        val sPDef = fakeTableDef("LDRQ0ST", "LDRQ0ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val limLDef = fakeTableDef("KLUMDYLDRL", "KLUMDYLDRL", "hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val limRDef = fakeTableDef("KLUMDYLDRR", "KLUMDYLDRR", "hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val sP = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0, 10.0, 10.0)))
        val sI = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.0, 0.0, 0.0, 0.0)))
        val limL = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(2550.0, 2550.0, 2550.0, 2550.0)))
        val limR = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(2550.0, 2550.0, 2550.0, 2550.0)))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(q0Def to q0, q1Def to q1, q2Def to q2, drlDef to drl, imxDef to imx, sPDef to sP, sIDef to sI, limLDef to limL, limRDef to limR),
                tableDefinitions = listOf(q0Def, q1Def, q2Def, drlDef, imxDef, sPDef, sIDef, limLDef, limRDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ0, q0Def to q0)
        cal.assignSlot(CalibrationMapSlot.KFLDRQ1, q1Def to q1)
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "rs3", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid-med17-fallback")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log", hasLogs = true)
            vm.onSweepChanged(PidSweepInputs(mapOf(3500.0 to 450.0), mapOf(3500.0 to 1250.0), hasBaselineRun = true))
            advanceUntilIdle()

            // Factor maps are absent -> dynamic FR must NOT apply; optimizer stays for KFLDRQ0/1/2.
            val dyn = vm.uiState.value
            assertEquals(PidGainMethod.OPTIMIZER, dyn.method("KFLDRQ0"))
            assertEquals(PidGainMethod.OPTIMIZER, dyn.method("KFLDRQ1"))
            assertEquals(PidGainMethod.OPTIMIZER, dyn.method("KFLDRQ2"))

            // On oscillation run with missing factor maps: steadyP = 4.0, steadyI = null -> LDRQ1ST restores to base 0.35!
            val sineLogs = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Header.TIME_STAMP_COLUMN_HEADER to List(60) { it * 0.05 },
                    Header.RPM_COLUMN_HEADER to List(60) { 4000.0 },
                    Header.THROTTLE_PLATE_ANGLE_HEADER to List(60) { 100.0 },
                    Header.WASTEGATE_DUTY_CYCLE_HEADER to List(60) { 70.0 },
                    Header.BAROMETRIC_PRESSURE_HEADER to List(60) { 1013.0 },
                    Header.REQUESTED_PRESSURE_HEADER to List(60) { 2500.0 },
                    Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(60) { 2500.0 - 80.0 * sin(2.0 * PI * 2.0 * it * 0.05) }
                )
            )
            logs.nextLdrpidLogs = sineLogs
            val spec = assertNotNull(ecu.registry.EcuModules.forPlatform(EcuPlatform.MED17).workflow.oscillationRun)
            val baseSteady = SteadyGainMaps.resolve(
                listOf(
                    sPDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(2.0, 2.0, 2.0, 2.0))),
                    sIDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.35, 0.35, 0.35, 0.35))),
                    limLDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(100.0, 100.0, 100.0, 100.0))),
                    limRDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(120.0, 120.0, 120.0, 120.0)))
                ),
                spec = spec
            )
            val baseMaps = BoostRunMaps(drlDef to drl, null, null, null, null, null, null, null, steadyGains = baseSteady)
            val runMaps = baseMaps.copy(steadyGains = SteadyGainMaps.resolve(listOf(sPDef to sP, sIDef to sI, limLDef to limL, limRDef to limR), spec = spec))
            val baseSnap = FixedDutyRevision.Snapshot(0, null, baseMaps)
            val med17OscFile = File(tmp, "osc.csv")
            vm.onRunContext(FixedDutyContext(runMaps, FixedDutyRevision.Resolution(baseSnap, null, null, oscillationBase = baseSnap), 1, true, false, 1.0, 1.0))
            vm.onToolLogsChanged("rev1:osc.csv", listOf(med17OscFile), "1 log", hasLogs = true, logsByRevision = mapOf(med17OscFile to 1))
            advanceUntilIdle()

            val res = assertNotNull(vm.uiState.value.steadyResult)
            assertEquals(4.0, res.steadyP, 0.05)
            assertNull(res.steadyI)
            vm.setSteadyTicked(true)
            val writes = vm.uiState.value.writes.associateBy { it.first.tableName }
            assertEquals(4.0, writes["LDRQ0ST"]!!.second.zAxis[0][0], 0.05)
            assertEquals(0.35, writes["LDRQ1ST"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(100.0, writes["KLUMDYLDRL"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(120.0, writes["KLUMDYLDRR"]!!.second.zAxis[0][0], 1e-6)
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `default run gain and stepper round 8_2 and 2_3 so oscillation run writes are accepted`(@TempDir tmp: File) = runTest {
        suspend fun runCase(initialGain: Double, expectedDefault: String, expectedStepped: String) {
            val bin = File(tmp, "s4-$expectedDefault.bin").apply { writeBytes(ByteArray(64)) }
            val sPDef = fakeTableDef("LDRQ0S", "LDRQ0S", "%/100hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
            val sP = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(initialGain)))
            val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
            val sI = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3, 0.3)))
            val limDef = fakeTableDef("UMDYLDR", "UMDYLDR", "hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
            val lim = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0)))
            val cal = FakeCalibrationRepository(
                CalibrationState(
                    tables = listOf(sPDef to sP, sIDef to sI, limDef to lim, q2Def to q2, drlDef to drl, imxDef to imx),
                    tableDefinitions = listOf(sPDef, sIDef, limDef, q2Def, drlDef, imxDef),
                    binFile = bin,
                    mapSource = bin
                )
            )
            cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
            cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
            val writer = FakeBinWriteGateway(
                WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
            ).apply {
                encodableRangeResolver = { axis ->
                    when (axis) {
                        limDef.zAxis -> 0.0..2550.0
                        sPDef.zAxis -> 0.0..100.0
                        else -> 0.0..100.0
                    }
                }
                storedValueResolver = { axis, value ->
                    when (axis) {
                        sPDef.zAxis -> round(value / 0.05) * 0.05
                        else -> value
                    }
                }
            }
            val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
            val koin = MxTKoin.createApplication(
                listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
            )
            try {
                val context = CarContext.forPlatform(EcuPlatform.ME7)
                val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid-round-$expectedDefault")
                val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
                advanceUntilIdle()

                assertEquals(expectedDefault, vm.uiState.value.gainForRunText)
                vm.requestOscillationRunWrite()
                assertNotNull(
                    vm.uiState.value.pendingWrite,
                    "Default gain $expectedDefault must be accepted, got ${vm.uiState.value.writeOutcome}"
                )
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
                val firstBatch = writer.writtenBatches.last().second.associateBy { it.first.tableName }
                assertEquals(initialGain, firstBatch["LDRQ0S"]!!.second.zAxis[0][0], 1e-6)

                vm.stepGainForRun(0.5)
                assertEquals(expectedStepped, vm.uiState.value.gainForRunText)
                vm.requestOscillationRunWrite()
                assertNotNull(
                    vm.uiState.value.pendingWrite,
                    "Stepped gain $expectedStepped must be accepted, got ${vm.uiState.value.writeOutcome}"
                )
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
                val steppedBatch = writer.writtenBatches.last().second.associateBy { it.first.tableName }
                assertEquals(initialGain + 0.5, steppedBatch["LDRQ0S"]!!.second.zAxis[0][0], 1e-6)

                vm.stepGainForRun(-0.5)
                assertEquals(expectedDefault, vm.uiState.value.gainForRunText)
                vm.close()
            } finally {
                koin.close()
            }
        }

        runCase(initialGain = 8.2, expectedDefault = "8.2", expectedStepped = "8.7")
        runCase(initialGain = 2.3, expectedDefault = "2.3", expectedStepped = "2.8")
    }

    private fun sineLogs(freqHz: Double, count: Int = 100, ampHpa: Double = 80.0): EcuLogAdapter.ParsedLdrpidLogs =
        EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = mapOf(
                Header.TIME_STAMP_COLUMN_HEADER to List(count) { it * 0.05 },
                Header.RPM_COLUMN_HEADER to List(count) { 4000.0 },
                Header.THROTTLE_PLATE_ANGLE_HEADER to List(count) { 100.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to List(count) { 70.0 },
                Header.BAROMETRIC_PRESSURE_HEADER to List(count) { 1000.0 },
                Header.REQUESTED_PRESSURE_HEADER to List(count) { 2500.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(count) { 2500.0 - ampHpa * sin(2.0 * PI * freqHz * it * 0.05) }
            )
        )

    private fun mergeLdrpidLogs(parts: List<EcuLogAdapter.ParsedLdrpidLogs>): EcuLogAdapter.ParsedLdrpidLogs {
        val merged = linkedMapOf<Header, MutableList<Double>>()
        for (part in parts) {
            for ((k, v) in part.me7FormatValues) merged.getOrPut(k) { mutableListOf() }.addAll(v)
        }
        return EcuLogAdapter.ParsedLdrpidLogs(me7FormatValues = merged)
    }

    private fun runRevisionFilteringScenario(
        tmp: File,
        isFixedDutyRun: Boolean,
        testScope: TestScope,
        check: TestScope.(LdrpidViewModel, PidGainsViewModel, FakeLogSessionRepository, File, File, File, File) -> Unit
    ) {
        val r0File = File(tmp, "R0.bin").apply { writeBytes(byteArrayOf(0)) }
        val r1File = File(tmp, "R1.bin").apply { writeBytes(byteArrayOf(1)) }
        val r2File = File(tmp, "R2.bin").apply { writeBytes(byteArrayOf(2)) }
        val car = Car(
            "s4", "owner", "551M", EcuPlatform.ME7, createdAt = Instant.EPOCH.toString(),
            revisions = listOf(
                Revision(0, "Stock", parent = null, binFileName = r0File.name, sourceFileName = r0File.name, createdAt = Instant.EPOCH.toString()),
                Revision(1, if (isFixedDutyRun) "0% run" else "Osc run", parent = 0, binFileName = r1File.name, sourceFileName = r1File.name, createdAt = Instant.EPOCH.toString()),
                Revision(2, "After run", parent = 1, binFileName = r2File.name, sourceFileName = r2File.name, createdAt = Instant.EPOCH.toString())
            )
        )
        val sPDef = fakeTableDef("LDRQ0S", "LDRQ0S", "%/100hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val limDef = fakeTableDef("UMDYLDR", "UMDYLDR", "hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val cwDef = fakeTableDef("CWMDAPP", "CWMDAPP", "", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val tvDef = fakeTableDef("TVLDMX", "TVLDMX", "%", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val flatDrl = Map3d(drl.xAxis, drl.yAxis, Array(drl.yAxis.size) { Array(drl.xAxis.size) { 0.0 } })

        val ordinaryTables = listOf(
            drlDef to drl, imxDef to imx, q2Def to q2,
            sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.0))),
            sIDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3, 0.3))),
            limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0))),
            cwDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
            tvDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0)))
        )
        val runTables = if (isFixedDutyRun) {
            listOf(
                drlDef to flatDrl, imxDef to imx, q2Def to q2,
                sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.0))),
                sIDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3, 0.3))),
                limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0))),
                cwDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
                tvDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0)))
            )
        } else {
            listOf(
                drlDef to drl, imxDef to imx, q2Def to q2,
                sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(10.0))),
                sIDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.0, 0.0, 0.0, 0.0))),
                limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2550.0))),
                cwDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
                tvDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0)))
            )
        }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = ordinaryTables,
                tableDefinitions = ordinaryTables.map { it.first },
                binFile = r2File,
                mapSource = r2File
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
            revisionBins[car.id to 0] = r0File
            revisionBins[car.id to 1] = r1File
            revisionBins[car.id to 2] = r2File
            binTables[r0File] = ordinaryTables
            binTables[r1File] = runTables
            binTables[r2File] = ordinaryTables
        }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = car.id,
                binFile = r2File,
                revisions = listOf(
                    WorkspaceRevisionBin(0, "Stock", false, r0File),
                    WorkspaceRevisionBin(1, "Run", false, r1File),
                    WorkspaceRevisionBin(2, "After run", false, r2File),
                    WorkspaceRevisionBin(9, "Unreadable", false, File(tmp, "missing.bin"), hasOpenDefinition = false)
                )
            )
        )
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft(car.id, 3, 2, r2File, Instant.EPOCH))).apply {
            encodableRangeResolver = { axis -> if (axis == limDef.zAxis) 0.0..2550.0 else 0.0..1000.0 }
        }
        val ordinaryLog = File(tmp, "ordinary.csv")
        val runLog = File(tmp, "run.csv")
        val unassignedLog = File(tmp, "unassigned.csv")
        val unreadableLog = File(tmp, "unreadable.csv")
        // Distinct pull shapes: ordinary overshoots (2700 mbar), run undershoots badly (1900 mbar), unassigned/unreadable are gentle.
        val undershoot = EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = mapOf(
                Header.TIME_STAMP_COLUMN_HEADER to List(20) { it * 0.05 },
                Header.RPM_COLUMN_HEADER to List(20) { 3500.0 + it * 25.0 },
                Header.THROTTLE_PLATE_ANGLE_HEADER to List(20) { 99.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to List(20) { 70.0 },
                Header.BAROMETRIC_PRESSURE_HEADER to List(20) { 1000.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(20) { 1900.0 },
                Header.REQUESTED_PRESSURE_HEADER to List(20) { 2500.0 }
            )
        )
        val byFile = mapOf(
            ordinaryLog to overshoot,
            runLog to undershoot,
            unassignedLog to overshoot,
            unreadableLog to overshoot
        )
        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = overshoot
            ldrpidLogsFor = { files -> mergeLdrpidLogs(files.map { byFile.getValue(it) }) }
        }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScope.testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, binWriter = writer, workspace = workspace, logsFactory = { logs }))
        )
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-filter-$isFixedDutyRun")
        try {
            val session = scope.get<CarSession> { parametersOf(context) }
            LdrpidViewModel(session).use { ldrVm ->
                PidGainsViewModel(session).use { pidVm ->
                    testScope.check(ldrVm, pidVm, logs, ordinaryLog, runLog, unassignedLog, unreadableLog)
                }
            }
        } finally {
            scope.close()
            koin.close()
        }
    }

    @Test
    fun `revision after oscillation run excludes oscillation run log and matches ordinary log alone`(@TempDir tmp: File) = runTest {
        runRevisionFilteringScenario(tmp, isFixedDutyRun = false, testScope = this) { ldrVm, pidVm, logs, ordinaryLog, runLog, unassignedLog, unreadableLog ->
            // Baseline: ordinary log alone.
            val aloneMap = mapOf(ordinaryLog to 0)
            ldrVm.onToolLogsChanged("sig-alone", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = aloneMap)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0))
            pidVm.onToolLogsChanged("sig-alone", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = aloneMap)
            advanceUntilIdle()
            val expectedQ2 = assertNotNull(pidVm.uiState.value.suggested("KFLDRQ2")).zAxis.map { it.toList() }
            val expectedTracking = pidVm.uiState.value.tracking

            // Pooled: ordinary log (Rev. 0) + oscillation run log (Rev. 1).
            val mixedMap = mapOf(ordinaryLog to 0, runLog to 1)
            ldrVm.onToolLogsChanged("sig-mixed", listOf(ordinaryLog, runLog), "2 logs", hasLogs = true, logsByRevision = mixedMap)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0, 1))
            pidVm.onToolLogsChanged("sig-mixed", listOf(ordinaryLog, runLog), "2 logs", hasLogs = true, logsByRevision = mixedMap)
            advanceUntilIdle()
            assertEquals(listOf(ordinaryLog), logs.lastLdrpidFiles)
            assertEquals(expectedQ2, assertNotNull(pidVm.uiState.value.suggested("KFLDRQ2")).zAxis.map { it.toList() })
            assertEquals(expectedTracking, pidVm.uiState.value.tracking)

            // Only the oscillation run log selected: behaves as without logs.
            val callsBefore = logs.ldrpidParseCalls
            val onlyRunMap = mapOf(runLog to 1)
            ldrVm.onToolLogsChanged("sig-run-only", listOf(runLog), "1 log", hasLogs = true, logsByRevision = onlyRunMap)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(1))
            pidVm.onToolLogsChanged("sig-run-only", listOf(runLog), "1 log", hasLogs = true, logsByRevision = onlyRunMap)
            advanceUntilIdle()
            assertNull(pidVm.uiState.value.optimization)
            assertTrue(pidVm.uiState.value.tracking.isEmpty())
            // LdrpidViewModel calls parseLdrpidLogs once for the sweep context; PidGainsViewModel must NOT call it again.
            assertEquals(callsBefore + 1, logs.ldrpidParseCalls)

            // Unassigned log and unreadable revision stay in.
            val keptMap = mapOf(unassignedLog to UNASSIGNED_REVISION, unreadableLog to 9, runLog to 1)
            ldrVm.onToolLogsChanged("sig-kept", listOf(unassignedLog, unreadableLog, runLog), "3 logs", hasLogs = true, logsByRevision = keptMap)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(UNASSIGNED_REVISION, 9, 1))
            pidVm.onToolLogsChanged("sig-kept", listOf(unassignedLog, unreadableLog, runLog), "3 logs", hasLogs = true, logsByRevision = keptMap)
            advanceUntilIdle()
            assertEquals(listOf(unassignedLog, unreadableLog), logs.lastLdrpidFiles)
        }
    }

    @Test
    fun `ordinary revision excludes fixed-duty run log and matches ordinary log alone`(@TempDir tmp: File) = runTest {
        runRevisionFilteringScenario(tmp, isFixedDutyRun = true, testScope = this) { ldrVm, pidVm, logs, ordinaryLog, runLog, _, _ ->
            // Baseline: ordinary log alone.
            val aloneMap = mapOf(ordinaryLog to 0)
            ldrVm.onToolLogsChanged("sig-alone", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = aloneMap)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0))
            pidVm.onToolLogsChanged("sig-alone", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = aloneMap)
            advanceUntilIdle()
            val expectedQ2 = assertNotNull(pidVm.uiState.value.suggested("KFLDRQ2")).zAxis.map { it.toList() }
            val expectedTracking = pidVm.uiState.value.tracking

            // Pooled: ordinary log (Rev. 0) + 0 % fixed-duty run log (Rev. 1).
            val mixedMap = mapOf(ordinaryLog to 0, runLog to 1)
            ldrVm.onToolLogsChanged("sig-mixed", listOf(ordinaryLog, runLog), "2 logs", hasLogs = true, logsByRevision = mixedMap)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0, 1))
            pidVm.onToolLogsChanged("sig-mixed", listOf(ordinaryLog, runLog), "2 logs", hasLogs = true, logsByRevision = mixedMap)
            advanceUntilIdle()
            assertEquals(listOf(ordinaryLog), logs.lastLdrpidFiles)
            assertEquals(expectedQ2, assertNotNull(pidVm.uiState.value.suggested("KFLDRQ2")).zAxis.map { it.toList() })
            assertEquals(expectedTracking, pidVm.uiState.value.tracking)

            // Only the fixed-duty run log left: no optimizer result and no tracking.
            val onlyRunMap = mapOf(runLog to 1)
            ldrVm.onToolLogsChanged("sig-run-only", listOf(runLog), "1 log", hasLogs = true, logsByRevision = onlyRunMap)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(1))
            pidVm.onToolLogsChanged("sig-run-only", listOf(runLog), "1 log", hasLogs = true, logsByRevision = onlyRunMap)
            advanceUntilIdle()
            assertNull(pidVm.uiState.value.optimization)
            assertTrue(pidVm.uiState.value.tracking.isEmpty())
        }
    }

    @Test
    fun `changing open revision between two oscillation runs reloads and computes the new run result`(@TempDir tmp: File) = runTest {
        val bin1 = File(tmp, "r1.bin").apply { writeBytes(ByteArray(64) { 1 }) }
        val bin2 = File(tmp, "r2.bin").apply { writeBytes(ByteArray(64) { 2 }) }
        val sPDef = fakeTableDef("LDRQ0S", "LDRQ0S", "%/100hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val limDef = fakeTableDef("UMDYLDR", "UMDYLDR", "hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val sI = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.0, 0.0, 0.0, 0.0)))
        val lim = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2550.0)))
        val spec = OscillationSpec("LDRQ0S", "LDRQ1ST", listOf("UMDYLDR"), 0.05)

        val run1P = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(10.0)))
        val run2P = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(12.0)))
        val baseSteady = SteadyGainMaps.resolve(
            listOf(
                sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.0))),
                sIDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3, 0.3))),
                limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0)))
            ),
            spec = spec
        )
        val baseMaps = BoostRunMaps(drlDef to drl, null, null, null, null, null, null, null, steadyGains = baseSteady)
        val run1Maps = baseMaps.copy(steadyGains = SteadyGainMaps.resolve(listOf(sPDef to run1P, sIDef to sI, limDef to lim), spec = spec))
        val run2Maps = baseMaps.copy(steadyGains = SteadyGainMaps.resolve(listOf(sPDef to run2P, sIDef to sI, limDef to lim), spec = spec))
        val baseSnap = FixedDutyRevision.Snapshot(0, null, baseMaps)

        val log1 = File(tmp, "rev1_1_25hz.csv")
        val log2 = File(tmp, "rev2_2_0hz.csv")
        val logByFile = mapOf(
            log1 to sineLogs(freqHz = 1.25, count = 100, ampHpa = 80.0), // T = 0.8 s -> P = 4.0, I = 0.3125
            log2 to sineLogs(freqHz = 2.0, count = 100, ampHpa = 80.0)   // T = 0.5 s -> P = 4.8, I = 0.6
        )
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(sPDef to run1P, sIDef to sI, limDef to lim, q2Def to q2, drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(sPDef, sIDef, limDef, q2Def, drlDef, imxDef),
                binFile = bin1,
                mapSource = bin1
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        }
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("s4", 1, 0, bin1, Instant.EPOCH)))
        val logs = FakeLogSessionRepository().apply {
            ldrpidLogsFor = { files -> mergeLdrpidLogs(files.map { logByFile.getValue(it) }) }
        }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid-switch-runs")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            val byRev = mapOf(log1 to 1, log2 to 2)
            vm.onToolLogsChanged("pooled", listOf(log1, log2), "2 logs", hasLogs = true, logsByRevision = byRev)
            vm.onRunContext(FixedDutyContext(run1Maps, FixedDutyRevision.Resolution(baseSnap, null, null, oscillationBase = baseSnap), 1, false, false, 1.0, 1.0))
            advanceUntilIdle()
            assertEquals(listOf(log1), logs.lastLdrpidFiles)
            val res1 = assertNotNull(vm.uiState.value.steadyResult)
            assertEquals(4.0, res1.steadyP, 0.05)
            assertEquals(0.3125, assertNotNull(res1.steadyI), 0.02)

            // Switch to Rev. 2 with the exact same logSignature and logsByRevision!
            cal.updateState {
                it.copy(
                    tables = listOf(sPDef to run2P, sIDef to sI, limDef to lim, q2Def to q2, drlDef to drl, imxDef to imx),
                    binFile = bin2,
                    mapSource = bin2
                )
            }
            vm.onRunContext(FixedDutyContext(run2Maps, FixedDutyRevision.Resolution(baseSnap, null, null, oscillationBase = baseSnap), 2, false, false, 1.0, 1.0))
            advanceUntilIdle()
            assertEquals(listOf(log2), logs.lastLdrpidFiles)
            val res2 = assertNotNull(vm.uiState.value.steadyResult)
            assertEquals(4.8, res2.steadyP, 0.05)
            assertEquals(0.6, assertNotNull(res2.steadyI), 0.03)
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `a load in flight when the BIN changes does not land`(@TempDir tmp: File) = runTest {
        val first = CompletableDeferred<Unit>()
        page(tmp, gate = first) { page ->
            val second = CompletableDeferred<Unit>()
            page.logs.suspendGate = second
            val other = File(tmp, "4Z7907551R.bin").apply { writeBytes(ByteArray(64)) }
            page.calibration.updateState { it.copy(binFile = other, mapSource = other) }
            runCurrent()
            first.complete(Unit)
            advanceUntilIdle()

            assertNull(page.vm.uiState.value.optimization, "the load of the BIN that is gone landed")
            assertEquals(2, page.logs.ldrpidParseCalls)
        }
    }

    @Test
    fun `when Boost Control log read fails PID gains ends progress and shows the error`(@TempDir tmp: File) = runTest {
        runRevisionFilteringScenario(tmp, isFixedDutyRun = false, testScope = this) { ldrVm, pidVm, logs, ordinaryLog, _, _, _ ->
            logs.ldrpidFailure = IllegalArgumentException("No usable log data in ordinary.csv: no throttle column.")
            val byRev = mapOf(ordinaryLog to 0)
            ldrVm.onToolLogsChanged("bad", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, ldrVm.uiState.value.loggedRevisions)
            pidVm.onToolLogsChanged("bad", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            advanceUntilIdle()

            val state = pidVm.uiState.value
            assertFalse(state.showProgress, "PID gains still shows progress; fixedDuty=${ldrVm.uiState.value.fixedDuty} loadError=${state.loadError}")
            val err = assertNotNull(state.loadError, "PID gains did not show the log read error")
            assertTrue(err.contains("no throttle column."), "Unexpected error: $err")
        }
    }

    @Test
    fun `after a failed log read PID gains recovers when readable logs follow`(@TempDir tmp: File) = runTest {
        runRevisionFilteringScenario(tmp, isFixedDutyRun = false, testScope = this) { ldrVm, pidVm, logs, ordinaryLog, _, _, _ ->
            val byRev = mapOf(ordinaryLog to 0)
            logs.ldrpidFailure = IllegalArgumentException("No usable log data in ordinary.csv: no throttle column.")
            ldrVm.onToolLogsChanged("bad", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, ldrVm.uiState.value.loggedRevisions)
            pidVm.onToolLogsChanged("bad", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            advanceUntilIdle()
            assertFalse(pidVm.uiState.value.showProgress)
            assertNotNull(pidVm.uiState.value.loadError)

            logs.ldrpidFailure = null
            ldrVm.onToolLogsChanged("good", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, ldrVm.uiState.value.loggedRevisions)
            pidVm.onToolLogsChanged("good", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            advanceUntilIdle()

            val state = pidVm.uiState.value
            assertFalse(state.showProgress, "PID gains stayed in progress after readable logs arrived")
            assertNull(state.loadError, "Stale read error remained after readable logs arrived")
            assertNotNull(state.optimization, "PID gains did not analyze the readable logs")
            assertNotNull(state.suggested("KFLDRQ2"))
        }
    }

    @Test
    fun `a typed gain stays when the first write elsewhere creates a draft`(@TempDir tmp: File) = runTest {
        val r0File = File(tmp, "R0.bin").apply { writeBytes(byteArrayOf(0)) }
        val r1File = File(tmp, "R1.bin").apply { writeBytes(byteArrayOf(1)) }
        val car = Car(
            "s4", "owner", "551M", EcuPlatform.ME7, createdAt = Instant.EPOCH.toString(),
            revisions = listOf(
                Revision(0, "Stock", parent = null, binFileName = r0File.name, sourceFileName = r0File.name, createdAt = Instant.EPOCH.toString())
            )
        )
        val sPDef = fakeTableDef("LDRQ0S", "LDRQ0S", "%/100hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val limDef = fakeTableDef("UMDYLDR", "UMDYLDR", "hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val cwDef = fakeTableDef("CWMDAPP", "CWMDAPP", "", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val tvDef = fakeTableDef("TVLDMX", "TVLDMX", "%", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val ordinaryTables = listOf(
            drlDef to drl, imxDef to imx, q2Def to q2,
            sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.0))),
            sIDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3, 0.3))),
            limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0))),
            cwDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
            tvDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0)))
        )
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = ordinaryTables,
                tableDefinitions = ordinaryTables.map { it.first },
                binFile = r0File,
                mapSource = r0File
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
            revisionBins[car.id to 0] = r0File
            binTables[r0File] = ordinaryTables
        }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = car.id,
                binFile = r0File,
                revisions = listOf(WorkspaceRevisionBin(0, "Stock", false, r0File))
            )
        )
        val draft = Draft(car.id, 1, 0, r1File, Instant.EPOCH)
        val writer = FakeBinWriteGateway(WriteTarget.ToNewDraft(car.id, parent = 0, number = 1))
        val ordinaryLog = File(tmp, "ordinary.csv")
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, binWriter = writer, workspace = workspace, logsFactory = { logs }))
        )
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-draft-edit")
        try {
            val session = scope.get<CarSession> { parametersOf(context) }
            LdrpidViewModel(session).use { ldrVm ->
                PidGainsViewModel(session).use { pidVm ->
                    val byRev = mapOf(ordinaryLog to 0)
                    ldrVm.onToolLogsChanged("sig", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
                    advanceUntilIdle()
                    pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0))
                    pidVm.onToolLogsChanged("sig", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
                    advanceUntilIdle()
                    assertNotNull(pidVm.uiState.value.optimization)
                    assertEquals(0, ldrVm.uiState.value.fixedDuty?.revision)
                    assertEquals(false, ldrVm.uiState.value.fixedDuty?.draft)

                    val typed = Map3d(lde, rpm, Array(4) { Array(4) { 37.5 } })
                    pidVm.edit("KFLDRQ2", typed)
                    assertEquals(37.5, pidVm.uiState.value.edited["KFLDRQ2"]?.zAxis?.get(0)?.get(0))

                    // First write on another page opens draft Rev. 1 with identical boost/gain maps.
                    writer.writeTarget = WriteTarget.ToDraft(draft)
                    cal.revisionBins[car.id to 1] = r1File
                    cal.binTables[r1File] = ordinaryTables
                    workspace.updateState {
                        it.copy(
                            binFile = r1File,
                            openDraft = WorkspaceOpenDraft(1, 0, r1File)
                        )
                    }
                    cal.updateState {
                        it.copy(
                            binFile = r1File,
                            mapSource = r1File,
                            firstDraftWrite = FirstDraftWrite(r0File, draft)
                        )
                    }
                    advanceUntilIdle()
                    pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0))
                    advanceUntilIdle()

                    assertEquals(1, ldrVm.uiState.value.fixedDuty?.revision)
                    assertEquals(true, ldrVm.uiState.value.fixedDuty?.draft)
                    assertEquals(37.5, pidVm.uiState.value.edited["KFLDRQ2"]?.zAxis?.get(0)?.get(0), "typed gain lost when the draft was created")
                    pidVm.requestWrite()
                    assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite())
                    val (writtenDef, writtenMap) = writer.writtenBatches.single().second.single()
                    assertEquals("KFLDRQ2", writtenDef.tableName)
                    assertEquals(37.5, writtenMap.zAxis[0][0])
                }
            }
        } finally {
            scope.close()
            koin.close()
        }
    }

    @Test
    fun `a typed gain stays when the run context goes null and returns unchanged`(@TempDir tmp: File) = runTest {
        runRevisionFilteringScenario(tmp, isFixedDutyRun = false, testScope = this) { ldrVm, pidVm, _, ordinaryLog, _, _, _ ->
            val byRev = mapOf(ordinaryLog to 0)
            ldrVm.onToolLogsChanged("sig", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            advanceUntilIdle()
            val savedCtx = assertNotNull(ldrVm.uiState.value.fixedDuty)
            pidVm.onRunContext(savedCtx, setOf(0))
            pidVm.onToolLogsChanged("sig", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            advanceUntilIdle()
            assertNotNull(pidVm.uiState.value.optimization)

            val typed = Map3d(lde, rpm, Array(4) { Array(4) { 37.5 } })
            pidVm.edit("KFLDRQ2", typed)

            pidVm.onRunContext(null)
            advanceUntilIdle()
            pidVm.onRunContext(savedCtx, setOf(0))
            advanceUntilIdle()

            assertFalse(pidVm.uiState.value.showProgress)
            assertNotNull(pidVm.uiState.value.optimization)
            assertEquals(37.5, pidVm.uiState.value.edited["KFLDRQ2"]?.zAxis?.get(0)?.get(0), "typed gain lost when the run context was re-read unchanged")
            pidVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite())
            assertEquals(37.5, pidVm.uiState.value.writes.single().second.zAxis[0][0])
        }
    }

    @Test
    fun `a gain typed while Boost Control is reading the logs stays when classification arrives`(@TempDir tmp: File) = runTest {
        runRevisionFilteringScenario(tmp, isFixedDutyRun = false, testScope = this) { ldrVm, pidVm, logs, ordinaryLog, _, _, _ ->
            val gate = CompletableDeferred<Unit>()
            logs.suspendGate = gate
            val byRev = mapOf(ordinaryLog to 0)
            ldrVm.onToolLogsChanged("sig", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            runCurrent()
            assertNull(ldrVm.uiState.value.fixedDuty)
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, ldrVm.uiState.value.loggedRevisions)
            pidVm.onToolLogsChanged("sig", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
            runCurrent()
            assertTrue(pidVm.uiState.value.showProgress)

            val typed = Map3d(lde, rpm, Array(4) { Array(4) { 37.5 } })
            pidVm.edit("KFLDRQ2", typed)
            assertEquals(37.5, pidVm.uiState.value.edited["KFLDRQ2"]?.zAxis?.get(0)?.get(0))

            gate.complete(Unit)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, ldrVm.uiState.value.loggedRevisions)
            advanceUntilIdle()

            assertFalse(pidVm.uiState.value.showProgress)
            assertNotNull(pidVm.uiState.value.optimization)
            assertEquals(37.5, pidVm.uiState.value.edited["KFLDRQ2"]?.zAxis?.get(0)?.get(0), "typed gain lost when classification arrived")
        }
    }

    @Test
    fun `a typed gain stays when the first draft write happens while the run context is null`(@TempDir tmp: File) = runTest {
        val r0File = File(tmp, "R0.bin").apply { writeBytes(byteArrayOf(0)) }
        val r1File = File(tmp, "R1.bin").apply { writeBytes(byteArrayOf(1)) }
        val car = Car(
            "s4", "owner", "551M", EcuPlatform.ME7, createdAt = Instant.EPOCH.toString(),
            revisions = listOf(
                Revision(0, "Stock", parent = null, binFileName = r0File.name, sourceFileName = r0File.name, createdAt = Instant.EPOCH.toString())
            )
        )
        val sPDef = fakeTableDef("LDRQ0S", "LDRQ0S", "%/100hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val limDef = fakeTableDef("UMDYLDR", "UMDYLDR", "hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val cwDef = fakeTableDef("CWMDAPP", "CWMDAPP", "", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val tvDef = fakeTableDef("TVLDMX", "TVLDMX", "%", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val ordinaryTables = listOf(
            drlDef to drl, imxDef to imx, q2Def to q2,
            sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.0))),
            sIDef to Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3, 0.3))),
            limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0))),
            cwDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
            tvDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0)))
        )
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = ordinaryTables,
                tableDefinitions = ordinaryTables.map { it.first },
                binFile = r0File,
                mapSource = r0File
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
            revisionBins[car.id to 0] = r0File
            binTables[r0File] = ordinaryTables
        }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = car.id,
                binFile = r0File,
                revisions = listOf(WorkspaceRevisionBin(0, "Stock", false, r0File))
            )
        )
        val draft = Draft(car.id, 1, 0, r1File, Instant.EPOCH)
        val writer = FakeBinWriteGateway(WriteTarget.ToNewDraft(car.id, parent = 0, number = 1))
        val ordinaryLog = File(tmp, "ordinary.csv")
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshoot }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, binWriter = writer, workspace = workspace, logsFactory = { logs }))
        )
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-draft-null-ctx")
        try {
            val session = scope.get<CarSession> { parametersOf(context) }
            LdrpidViewModel(session).use { ldrVm ->
                PidGainsViewModel(session).use { pidVm ->
                    val byRev = mapOf(ordinaryLog to 0)
                    val gate = CompletableDeferred<Unit>()
                    logs.suspendGate = gate
                    ldrVm.onToolLogsChanged("sig", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
                    runCurrent()
                    assertNull(ldrVm.uiState.value.fixedDuty)
                    pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0))
                    pidVm.onToolLogsChanged("sig", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = byRev)
                    runCurrent()
                    assertTrue(pidVm.uiState.value.showProgress)

                    val typed = Map3d(lde, rpm, Array(4) { Array(4) { 37.5 } })
                    pidVm.edit("KFLDRQ2", typed)

                    // First draft write lands on R1.bin while runContext is still null and loadedKey is null.
                    writer.writeTarget = WriteTarget.ToDraft(draft)
                    cal.revisionBins[car.id to 1] = r1File
                    cal.binTables[r1File] = ordinaryTables
                    workspace.updateState {
                        it.copy(binFile = r1File, openDraft = WorkspaceOpenDraft(1, 0, r1File))
                    }
                    cal.updateState {
                        it.copy(binFile = r1File, mapSource = r1File, firstDraftWrite = FirstDraftWrite(r0File, draft))
                    }
                    runCurrent()
                    assertEquals(37.5, pidVm.uiState.value.edited["KFLDRQ2"]?.zAxis?.get(0)?.get(0), "typed gain lost during first draft write while waiting")

                    gate.complete(Unit)
                    advanceUntilIdle()
                    pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0))
                    advanceUntilIdle()

                    assertFalse(pidVm.uiState.value.showProgress)
                    assertEquals(1, ldrVm.uiState.value.fixedDuty?.revision)
                    assertEquals(true, ldrVm.uiState.value.fixedDuty?.draft)
                    assertEquals(37.5, pidVm.uiState.value.edited["KFLDRQ2"]?.zAxis?.get(0)?.get(0), "typed gain lost after first draft write classified")
                }
            }
        } finally {
            scope.close()
            koin.close()
        }
    }

    @Test
    fun `selecting another log clears the typed gain on entering the wait`(@TempDir tmp: File) = runTest {
        runRevisionFilteringScenario(tmp, isFixedDutyRun = false, testScope = this) { ldrVm, pidVm, logs, ordinaryLog, _, unassignedLog, _ ->
            val firstByRev = mapOf(ordinaryLog to 0)
            ldrVm.onToolLogsChanged("sig-1", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = firstByRev)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0))
            pidVm.onToolLogsChanged("sig-1", listOf(ordinaryLog), "1 log", hasLogs = true, logsByRevision = firstByRev)
            advanceUntilIdle()
            assertNotNull(pidVm.uiState.value.optimization)

            val typed = Map3d(lde, rpm, Array(4) { Array(4) { 37.5 } })
            pidVm.edit("KFLDRQ2", typed)
            assertEquals(37.5, pidVm.uiState.value.edited["KFLDRQ2"]?.zAxis?.get(0)?.get(0))

            val gate = CompletableDeferred<Unit>()
            logs.suspendGate = gate
            val secondByRev = mapOf(ordinaryLog to 0, unassignedLog to 0)
            pidVm.onRunContext(null)
            ldrVm.onToolLogsChanged("sig-2", listOf(ordinaryLog, unassignedLog), "2 logs", hasLogs = true, logsByRevision = secondByRev)
            runCurrent()
            pidVm.onToolLogsChanged("sig-2", listOf(ordinaryLog, unassignedLog), "2 logs", hasLogs = true, logsByRevision = secondByRev)
            runCurrent()
            assertNull(pidVm.uiState.value.edited["KFLDRQ2"], "typed gain should clear when another log is selected")

            gate.complete(Unit)
            advanceUntilIdle()
            pidVm.onRunContext(ldrVm.uiState.value.fixedDuty, setOf(0))
            advanceUntilIdle()
            assertNull(pidVm.uiState.value.edited["KFLDRQ2"])
        }
    }
}
