package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarContext
import data.project.Revision
import data.project.draft.Draft
import data.project.draft.WriteTarget
import data.writer.BinWriter
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FixedDutySweep
import domain.model.ldrpid.OverboostCut
import domain.model.me7.Me7ProtectionMaps
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import replay.ReplayFixtures
import support.PrivateTestData
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Verifies KFDLULS raw counts across stock (5*X) and 5120 (10*X and stock-only 5*X) definitions
 * through LdrpidViewModel's real cutScale/axisScale path (LdrpidViewModel.kt:1244, FixedDutyState.kt:92).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Kfdluls5120ScaleTest {

    private val stockBin = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val bin5120 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")
    private val xdf2017_16 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
    private val xdf2019 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val xdfShipped5120 = ReplayFixtures.file("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")

    private class RealBinGateway(
        private val binFile: File,
        private val defs: List<TableDefinition>,
        private val target: WriteTarget
    ) : BinWriteGateway by FakeBinWriteGateway(target) {
        private val _commitCount = MutableStateFlow(0L)
        override val commitCount: StateFlow<Long> = _commitCount
        private val _writeTargetFlow = MutableStateFlow(target)
        override val writeTargetFlow: StateFlow<WriteTarget> = _writeTargetFlow
        private val _lastChecksumStatus = MutableStateFlow<BinWriter.ChecksumWriteStatus?>(null)
        override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> = _lastChecksumStatus
        override fun resolveWriteTarget(): WriteTarget = target
        override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? = BinWriter.encodableRange(axis)
        override fun decodeRaw(axis: AxisDefinition, raw: Long): Double = BinWriter.decodeRaw(axis, raw)
        override fun storedValue(axis: AxisDefinition, value: Double): Double = BinWriter.storedValue(axis, value)
        override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) = BinWriter.checkBatch(file, writes, defs)
        override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
            BinWriter.writeBatch(file, writes, defs); _commitCount.value += 1L
        }
        override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> = Result.success(0)
        override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome {
            BinWriter.writeBatch(binFile, writes, defs); _commitCount.value += 1L; return BinWriteOutcome.Success
        }
        override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>, asked: WriteTarget): BinWriteOutcome =
            if (asked == target) writeBatchToDraft(writes) else BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
        override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome =
            writeBatchToDraft(listOf(definition to values))
        override fun writeToDraft(definition: TableDefinition, values: Map3d, asked: WriteTarget): BinWriteOutcome =
            if (asked == target) writeToDraft(definition, values) else BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
    }

    private fun readCutRow(bytes: ByteArray, addr: Int, row: Int, cols: Int = 8): List<Int> =
        (0 until cols).map { col -> bytes[addr + row * cols + col].toInt() and 0xFF }

    private fun TestScope.checkBaseBoostAndRunCut(
        dir: File,
        label: String,
        srcBin: File,
        xdf: File,
        hack5120: Boolean,
        drop10xCut: Boolean,
        expectedRow: List<Int>,
        expectedRunByte: Int
    ) {
        val d = File(dir, label).apply { mkdirs() }
        val bin = File(d, "R0.bin").also { srcBin.copyTo(it, overwrite = true) }
        val (_, rawDefs) = XdfParser.parseToList(FileInputStream(xdf))
        val merged = BinParser.mergeDefinitions(rawDefs, emptyList()).filterNot {
            drop10xCut && it.tableName.equals("KFDLULS", ignoreCase = true) && it.zAxis.equation.contains("10.0")
        }
        val parsed = bin.inputStream().use { BinParser.parseToList(it, merged) }
        val kfdluls = assertNotNull(Me7ProtectionMaps.resolve(parsed, Me7ProtectionMaps.Me7MapSpec.KFDLULS, hack5120))
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = parsed, tableDefinitions = merged, binFile = bin, mapSource = bin)
        ).apply {
            revisionBins["s4" to 0] = bin
        }
        val realCal = object : domain.port.CalibrationRepository by cal {
            override fun readTablesFromBin(binFile: File, definitions: List<TableDefinition>) =
                runCatching { binFile.inputStream().use { BinParser.parseToList(it, definitions) } }
        }
        parsed.firstOrNull { it.first.tableName == "KFLDRL" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDRL, it) }
        parsed.firstOrNull { it.first.tableName == "KFLDIMX" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDIMX, it) }
        val draft = Draft("s4", 1, 0, bin, Instant.EPOCH)
        val car = Car("s4", "owner", "551M", EcuPlatform.ME7, createdAt = Instant.EPOCH.toString(), revisions = listOf(
            Revision(0, "Stock", binFileName = bin.name, sourceFileName = bin.name, createdAt = Instant.EPOCH.toString())
        ), hack5120 = hack5120)
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = car.id,
                binFile = bin,
                revisions = listOf(WorkspaceRevisionBin(0, "Stock", onTheCar = false, file = bin, hack5120 = hack5120)),
                openDraft = WorkspaceOpenDraft(1, 0, bin, hack5120 = hack5120)
            )
        )
        val settings = FakeCarSettingsRepository(initialHack5120 = hack5120)
        val writer = RealBinGateway(bin, merged, WriteTarget.ToDraft(draft))
        val logs = FakeLogSessionRepository()
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(dispatchers, cal, settings = settings, workspace = workspace, logsFactory = { logs }),
                module {
                    single<BinWriteGateway> { writer }
                    single<domain.port.CalibrationRepository> { realCal }
                }
            )
        )
        try {
            val context = CarContext.forCar(car)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "kfdluls-$label")
            val vm = scope.get<LdrpidViewModel> { parametersOf(context) }
            advanceUntilIdle()
            val fdContext = assertNotNull(vm.uiState.value.fixedDuty, "$label fixedDuty context")
            val rpmAxis = if (kfdluls.first.xAxis?.unit.equals("rpm", ignoreCase = true)) kfdluls.second.xAxis else kfdluls.second.yAxis
            // Build LdrpidUiState with a 0 % baseline of 1550 hPa absolute (550 over 1000 ambient)
            // and 1000 hPa requested / 1350 hPa over ambient measured -> run needs ceil(350 + 150) = 500 hPa.
            val drl = parsed.first { it.first.tableName == "KFLDRL" }.second
            val imx = parsed.first { it.first.tableName == "KFLDIMX" }.second
            val curve = domain.model.ldrpid.FixedDutyMeasurements.Curve(
                rpm = rpmAxis,
                held = mapOf(0 to List(rpmAxis.size) { domain.model.ldrpid.FixedDutyMeasurements.Cell(550.0, 1000.0, 5) }),
                older = emptyMap(),
                nativeDuties = arrayOf(0.0, 10.0)
            )
            val uiState = LdrpidUiState(
                fixedDuty = fdContext,
                tracking = rpmAxis.map { r ->
                    domain.model.ldrpid.BoostTracking.Row(r, requested = 1000.0, logged = 1000.0, ambient = 1000.0)
                },
                proposal = domain.model.ldrpid.BoostControlProposal.Proposal(
                    domain.model.optimizer.OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
                    domain.model.ldrpid.LdrpidCalculator.LdrpidResult(drl, drl, drl, imx),
                    drl, imx, false, false, null, null, emptyArray(), emptyArray(), 0, false,
                    sweepCurve = curve
                )
            )
            val cutProduct = assertNotNull(uiState.sweepProducts()[FixedDutyMap.CUT], "$label sweepProducts[CUT]")
            val tmpCut = File(d, "cut.bin").also { bin.copyTo(it, overwrite = true) }
            BinWriter.writeBatch(tmpCut, listOf(kfdluls.first to Map3d(emptyArray(), emptyArray(), cutProduct.zAxis)), merged)
            assertEquals(expectedRow, readCutRow(tmpCut.readBytes(), kfdluls.first.zAxis.address, row = 4), "$label base-boost KFDLULS raw row")

            // Fixed-duty run needing 500 hPa real through vm.previewRunCut: held 10 % run at 1350 over ambient
            // vs 1000 requested -> overRequest = 350 -> ceil(350 + 150) = 500 hPa. Every cell below 500 becomes
            // expectedRunByte (100 stock, 50 on 5120); cells already higher stay untouched.
            val runCurve = domain.model.ldrpid.FixedDutyMeasurements.Curve(
                rpm = rpmAxis,
                held = mapOf(
                    0 to List(rpmAxis.size) { domain.model.ldrpid.FixedDutyMeasurements.Cell(550.0, 1000.0, 5) },
                    10 to List(rpmAxis.size) { domain.model.ldrpid.FixedDutyMeasurements.Cell(1350.0, 1000.0, 5) }
                ),
                older = emptyMap(),
                nativeDuties = arrayOf(0.0, 10.0)
            )
            val runUiState = uiState.copy(proposal = uiState.proposal!!.copy(sweepCurve = runCurve))
            val origBytes = bin.readBytes()
            val change = assertNotNull(vm.previewRunCut(runUiState, duty = 10), "$label previewRunCut")
            val tmpRun = File(d, "run.bin").also { bin.copyTo(it, overwrite = true) }
            BinWriter.writeBatch(tmpRun, listOf(kfdluls.first to Map3d(emptyArray(), emptyArray(), change.table.zAxis)), merged)
            val afterRun = tmpRun.readBytes()
            val totalCells = kfdluls.second.zAxis.size * kfdluls.second.zAxis[0].size
            for (i in 0 until totalCells) {
                val beforeByte = origBytes[kfdluls.first.zAxis.address + i].toInt() and 0xFF
                val afterByte = afterRun[kfdluls.first.zAxis.address + i].toInt() and 0xFF
                val expectedByte = maxOf(beforeByte, expectedRunByte)
                assertEquals(expectedByte, afterByte, "$label run cell $i (before=$beforeByte)")
            }
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `KFDLULS writes exact raw counts on stock 5x and 5120 10x and 5x definitions`(@TempDir dir: File) = runTest {
        val stockRow = listOf(210, 210, 210, 70, 70, 70, 70, 70)
        val h5120Row = listOf(105, 105, 105, 35, 35, 35, 35, 35)
        checkBaseBoostAndRunCut(dir, "stock-5x", stockBin, xdf2019, hack5120 = false, drop10xCut = false, stockRow, 100)
        checkBaseBoostAndRunCut(dir, "5120-2017-16", bin5120, xdf2017_16, hack5120 = true, drop10xCut = false, h5120Row, 50)
        checkBaseBoostAndRunCut(dir, "5120-2019", bin5120, xdf2019, hack5120 = true, drop10xCut = false, h5120Row, 50)
        checkBaseBoostAndRunCut(dir, "5120-shipped-10-20", bin5120, xdfShipped5120, hack5120 = true, drop10xCut = false, h5120Row, 50)
        checkBaseBoostAndRunCut(dir, "5120-5x-only", bin5120, xdf2019, hack5120 = true, drop10xCut = true, h5120Row, 50)
    }

    @Test
    fun `5120 KFDLULS with unknown value or axis slope writes nothing and refuses`(@TempDir dir: File) = runTest {
        val baseBin = File(dir, "R0.bin").also { bin5120.copyTo(it, overwrite = true) }
        val bin = File(dir, "R1.bin").also { bin5120.copyTo(it, overwrite = true) }
        val (_, rawDefs) = XdfParser.parseToList(FileInputStream(xdf2017_16))
        val merged = BinParser.mergeDefinitions(rawDefs, emptyList()).map { def ->
            if (!def.tableName.equals("KFDLULS", ignoreCase = true)) def
            else def.copy(
                xAxis = def.xAxis?.copy(equation = "14.000000 * X"),
                zAxis = def.zAxis.copy(equation = "7.000000 * X")
            )
        }
        // Zero KFLDRL in R1.bin so Rev. 1 is recognised as a 0 % held baseline run.
        val drlDef = merged.first { it.tableName == "KFLDRL" }
        val drlBase = baseBin.inputStream().use { BinParser.parseToList(it, listOf(drlDef)).single().second }
        BinWriter.writeBatch(
            bin,
            listOf(drlDef to Map3d(emptyArray(), emptyArray(), Array(drlBase.zAxis.size) { Array(drlBase.zAxis[0].size) { 0.0 } })),
            merged
        )
        val parsed = bin.inputStream().use { BinParser.parseToList(it, merged) }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = parsed, tableDefinitions = merged, binFile = bin, mapSource = bin)
        ).apply {
            revisionBins["s4" to 0] = baseBin
            revisionBins["s4" to 1] = bin
        }
        val realCal = object : domain.port.CalibrationRepository by cal {
            override fun readTablesFromBin(binFile: File, definitions: List<TableDefinition>) =
                runCatching { binFile.inputStream().use { BinParser.parseToList(it, definitions) } }
        }
        parsed.firstOrNull { it.first.tableName == "KFLDRL" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDRL, it) }
        parsed.firstOrNull { it.first.tableName == "KFLDIMX" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDIMX, it) }
        val draft = Draft("s4", 1, 0, bin, Instant.EPOCH)
        val car = Car("s4", "owner", "551M", EcuPlatform.ME7, createdAt = Instant.EPOCH.toString(), revisions = listOf(
            Revision(0, "Stock", binFileName = baseBin.name, sourceFileName = baseBin.name, createdAt = Instant.EPOCH.toString()),
            Revision(1, "0% run", parent = 0, binFileName = bin.name, sourceFileName = bin.name, createdAt = Instant.EPOCH.toString())
        ), hack5120 = true)
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = car.id, binFile = bin,
                revisions = listOf(
                    WorkspaceRevisionBin(0, "Stock", onTheCar = false, file = baseBin, hack5120 = true),
                    WorkspaceRevisionBin(1, "0% run", onTheCar = false, file = bin, hack5120 = true)
                ),
                openDraft = WorkspaceOpenDraft(1, 0, bin, hack5120 = true)
            )
        )
        val settings = FakeCarSettingsRepository(initialHack5120 = true)
        val writer = RealBinGateway(bin, merged, WriteTarget.ToDraft(draft))
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val baselineLogs = FakeLogSessionRepository().apply {
            val rpms = listOf(2000.0, 2500.0, 3000.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0).flatMap { r -> List(10) { r } }
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Header.TIME_STAMP_COLUMN_HEADER to List(rpms.size) { it * 0.05 },
                    Header.RPM_COLUMN_HEADER to rpms,
                    Header.THROTTLE_PLATE_ANGLE_HEADER to List(rpms.size) { 95.0 },
                    Header.WASTEGATE_DUTY_CYCLE_HEADER to List(rpms.size) { 0.0 },
                    Header.BAROMETRIC_PRESSURE_HEADER to List(rpms.size) { 1000.0 },
                    Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(rpms.size) { 1550.0 },
                    Header.REQUESTED_PRESSURE_HEADER to List(rpms.size) { 1000.0 }
                )
            )
        }
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(dispatchers, cal, settings = settings, workspace = workspace, logsFactory = { baselineLogs }),
                module {
                    single<BinWriteGateway> { writer }
                    single<domain.port.CalibrationRepository> { realCal }
                }
            )
        )
        try {
            val context = CarContext.forCar(car)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "kfdluls-unknown")
            val vm = scope.get<LdrpidViewModel> { parametersOf(context) }
            advanceUntilIdle()
            val fd = assertNotNull(vm.uiState.value.fixedDuty)
            kotlin.test.assertTrue(fd.cutHpaPerUnit.isNaN(), "Expected unknown value scale (NaN), got ${fd.cutHpaPerUnit}")
            kotlin.test.assertNull(fd.cutAxisHpaPerUnit, "Expected unknown axis scale (null)")
            // Leaving KFDLULS out of sweepProducts keeps the file's KFDLULS.
            val rpmAxis = parsed.first { it.first.tableName == "KFDLULS" }.second.yAxis
            val drl = parsed.first { it.first.tableName == "KFLDRL" }.second
            val imx = parsed.first { it.first.tableName == "KFLDIMX" }.second
            val curve = domain.model.ldrpid.FixedDutyMeasurements.Curve(
                rpm = rpmAxis,
                held = mapOf(0 to List(rpmAxis.size) { domain.model.ldrpid.FixedDutyMeasurements.Cell(550.0, 1000.0, 5) }),
                older = emptyMap(),
                nativeDuties = arrayOf(0.0, 10.0)
            )
            val uiState = LdrpidUiState(
                fixedDuty = fd,
                tracking = rpmAxis.map { r ->
                    domain.model.ldrpid.BoostTracking.Row(r, requested = 1000.0, logged = 1000.0, ambient = 1000.0)
                },
                proposal = domain.model.ldrpid.BoostControlProposal.Proposal(
                    domain.model.optimizer.OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
                    domain.model.ldrpid.LdrpidCalculator.LdrpidResult(drl, drl, drl, imx),
                    drl, imx, false, false, null, null, emptyArray(), emptyArray(), 0, false,
                    sweepCurve = curve
                )
            )
            // Unknown slope: on a held run forceCut retains the file's own KFDLULS unchanged (never rescaled).
            val fileCut = parsed.first { it.first.tableName == "KFDLULS" }.second
            assertEquals(
                fileCut.zAxis.map { it.toList() },
                uiState.sweepProducts()[FixedDutyMap.CUT]?.zAxis?.map { it.toList() },
                "Unknown slope must keep the file's KFDLULS unchanged"
            )
            // previewRunCut leaves KFDLULS out (returns null) and runCut refuses with Unknown pressure scale.
            kotlin.test.assertNull(vm.previewRunCut(uiState, duty = 10))
            // Seed vm with a 0 % baseline log so requestRunWrite(duty = 10) enters runCut directly.
            val before = bin.readBytes()
            val baseLogFile = File(dir, "base.csv")
            vm.onToolLogsChanged("rev1:base.csv", listOf(baseLogFile), "1 log", hasLogs = true, logsByRevision = mapOf(baseLogFile to 1))
            advanceUntilIdle()
            vm.requestRunWrite(WriteTarget.ToDraft(draft), duty = 10)
            val outcome = vm.uiState.value.writeOutcome
            assertEquals(before.toList(), bin.readBytes().toList())
            kotlin.test.assertTrue(
                outcome is BinWriteOutcome.Error && outcome.message.contains("Unknown pressure scale"),
                "Expected Unknown pressure scale refusal, got $outcome (activeDuty=${vm.uiState.value.fixedDuty?.activeDuty} reach=${vm.uiState.value.sweep.reach} logCalls=${baselineLogs.ldrpidParseCalls})"
            )
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `private 20170411 KFDLULS writes exact 5120 raw counts`(@TempDir dir: File) = runTest {
        val xdf2017Priv = PrivateTestData.file("example/me7/s4/8D0907551M-20170411.xdf")
        val h5120Row = listOf(105, 105, 105, 35, 35, 35, 35, 35)
        checkBaseBoostAndRunCut(dir, "5120-2017-priv", bin5120, xdf2017Priv, hack5120 = true, drop10xCut = false, h5120Row, 50)
    }
}
