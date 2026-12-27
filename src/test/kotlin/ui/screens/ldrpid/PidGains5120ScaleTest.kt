package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import data.writer.BinWriter
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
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
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PidGains5120ScaleTest {

    private val xdf2017 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
    private val stockBin = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val bin5120 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")

    private class RealBinGateway(
        private val binFile: File,
        private val knownDefs: List<TableDefinition>,
        private val target: WriteTarget
    ) : BinWriteGateway {
        private val _commitCount = MutableStateFlow(0L)
        override val commitCount: StateFlow<Long> = _commitCount
        private val _writeTargetFlow = MutableStateFlow(target)
        override val writeTargetFlow: StateFlow<WriteTarget> = _writeTargetFlow
        private val _lastChecksumStatus = MutableStateFlow<BinWriter.ChecksumWriteStatus?>(null)
        override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> = _lastChecksumStatus

        override fun resolveWriteTarget(): WriteTarget = target
        override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? =
            BinWriter.encodableRange(axis)
        override fun decodeRaw(axis: AxisDefinition, raw: Long): Double = BinWriter.decodeRaw(axis, raw)
        override fun storedValue(axis: AxisDefinition, value: Double): Double = BinWriter.storedValue(axis, value)
        override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
            BinWriter.checkBatch(file, writes, knownDefs)
        }
        override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
            BinWriter.writeBatch(file, writes, knownDefs)
            _commitCount.value += 1L
        }
        override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> =
            Result.success(0)
        override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome {
            BinWriter.writeBatch(binFile, writes, knownDefs)
            _commitCount.value += 1L
            return BinWriteOutcome.Success
        }
        override fun writeBatchToDraft(
            writes: List<Pair<TableDefinition, Map3d>>,
            asked: WriteTarget
        ): BinWriteOutcome = writeBatchToDraft(writes)
        override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome =
            writeBatchToDraft(listOf(definition to values))
    }

    private fun readU16Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readRow(bytes: ByteArray, base: Int, row: Int, cols: Int): List<Int> =
        (0 until cols).map { col -> readU16Le(bytes, base + (row * cols + col) * 2) }

    private fun TestScope.openPage(
        dir: File,
        sourceBin: File,
        hack5120: Boolean,
        logsToServe: EcuLogAdapter.ParsedLdrpidLogs? = null,
        q2Override: Pair<TableDefinition, Map3d>? = null,
        extraTables: List<Pair<TableDefinition, Map3d>> = emptyList(),
        test: TestScope.(
            vm: PidGainsViewModel,
            bin: File,
            settings: FakeCarSettingsRepository,
            cal: FakeCalibrationRepository,
            defs: List<TableDefinition>
        ) -> Unit
    ) {
        ReplayFixtures.require(xdf2017)
        ReplayFixtures.require(sourceBin)
        val bin = File(dir, sourceBin.name)
        sourceBin.copyTo(bin, overwrite = true)
        val (_, rawDefs) = XdfParser.parseToList(FileInputStream(xdf2017))
        val merged = BinParser.mergeDefinitions(rawDefs, emptyList())
        val parsed = bin.inputStream().use { BinParser.parseToList(it, merged) } + extraTables
        val defs = merged + extraTables.map { it.first }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = parsed,
                tableDefinitions = defs,
                binFile = bin,
                mapSource = bin
            )
        )
        // Simulate Setup choosing the FIRST KFLDRQ2 entry (0.050 * X stock view in 2017 XDF).
        val chosenQ2 = q2Override ?: parsed.first { it.first.tableName == "KFLDRQ2" }
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, chosenQ2)
        parsed.firstOrNull { it.first.tableName == "KFLDRL" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDRL, it) }
        parsed.firstOrNull { it.first.tableName == "KFLDIMX" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDIMX, it) }

        val target = WriteTarget.ToDraft(Draft("s4", 1, 0, bin, Instant.EPOCH))
        val writer = RealBinGateway(bin, defs, target)
        val settings = FakeCarSettingsRepository(initialHack5120 = hack5120)
        val logs = FakeLogSessionRepository().apply {
            if (logsToServe != null) nextLdrpidLogs = logsToServe
        }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(dispatchers, cal, settings = settings, logsFactory = { logs }),
                module { single<BinWriteGateway> { writer } }
            )
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "pid-5120-scale")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            if (logsToServe != null) {
                vm.onToolLogsChanged("rev0:wot.csv", listOf(File(dir, "wot.csv")), "1 log", hasLogs = true)
            }
            advanceUntilIdle()
            test(vm, bin, settings, cal, defs)
            vm.close()
        } finally {
            koin.close()
        }
    }

    private fun sweepForEmax800(): PidSweepInputs = PidSweepInputs(
        baseOverAmbientHpa = mapOf(2520.0 to 450.0, 3000.0 to 450.0),
        fullLoadOverAmbientHpa = mapOf(2520.0 to 1250.0, 3000.0 to 1250.0),
        hasBaselineRun = true,
        pressureHpaPerUnit = 1.0
    )

    private fun overshootAt300HpaLog(): EcuLogAdapter.ParsedLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
        me7FormatValues = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(20) { it * 0.05 },
            Header.RPM_COLUMN_HEADER to List(20) { 3000.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(20) { 99.0 },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to List(20) { 70.0 },
            Header.BAROMETRIC_PRESSURE_HEADER to List(20) { 1000.0 },
            // 300 hPa deviation over request (2500 - 2200 = 300 hPa -> col 1 on both stock and 5120).
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(20) { if (it < 10) 2200.0 else 2800.0 },
            Header.REQUESTED_PRESSURE_HEADER to List(20) { 2500.0 }
        )
    )

    @Test
    fun `stock and 5120 cars write exact hand-worked raw counts and show identical numbers`(@TempDir dir: File) = runTest {
        val stockDir = File(dir, "stock").apply { mkdirs() }
        val h5120Dir = File(dir, "5120").apply { mkdirs() }

        var stockShownQ2: List<List<Double>>? = null
        var stockCalcQ2: List<List<Double>>? = null
        var stockShownQ0: List<List<Double>>? = null
        var stockCalcQ0: List<List<Double>>? = null

        openPage(stockDir, stockBin, hack5120 = false) { vm, bin, _, _, _ ->
            val before = bin.readBytes()
            assertEquals(listOf(200, 500, 100, 0), readRow(before, 0x1D8EE, row = 3, cols = 4))
            assertEquals(listOf(160, 460, 200, 0), readRow(before, 0x1D8EE, row = 4, cols = 4))
            assertEquals(284, readU16Le(before, 0x1D958 + 6 * 2))

            vm.onSweepChanged(sweepForEmax800())
            val state = vm.uiState.value
            stockShownQ2 = state.maps["KFLDRQ2"]!!.second.zAxis.map { it.toList() }
            stockCalcQ2 = state.suggested("KFLDRQ2")!!.zAxis.map { it.toList() }
            stockShownQ0 = state.maps["LDRQ0DY"]!!.second.zAxis.map { it.toList() }
            stockCalcQ0 = state.suggested("LDRQ0DY")!!.zAxis.map { it.toList() }

            vm.requestWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val after = bin.readBytes()
            assertEquals(listOf(0, 150, 100, 0), readRow(after, 0x1D8EE, row = 3, cols = 4))
            assertEquals(listOf(0, 126, 126, 0), readRow(after, 0x1D8EE, row = 4, cols = 4))
            assertEquals(250, readU16Le(after, 0x1D958 + 6 * 2))
            // Axis bytes stay untouched.
            assertEquals(before.sliceArray(0x10070 until 0x10074).toList(), after.sliceArray(0x10070 until 0x10074).toList())
        }

        openPage(h5120Dir, bin5120, hack5120 = true) { vm, bin, _, _, _ ->
            val before = bin.readBytes()
            assertEquals(listOf(400, 1000, 200, 0), readRow(before, 0x1D8EE, row = 3, cols = 4))
            assertEquals(listOf(320, 920, 400, 0), readRow(before, 0x1D8EE, row = 4, cols = 4))
            assertEquals(568, readU16Le(before, 0x1D958 + 6 * 2))

            vm.onSweepChanged(sweepForEmax800())
            val state = vm.uiState.value
            val q2Entry = state.maps["KFLDRQ2"]!!
            assertTrue(q2Entry.first.zAxis.equation.contains("0.025"), "Expected 0.025 view on 5120, got ${q2Entry.first.zAxis.equation}")
            assertEquals(stockShownQ2, q2Entry.second.zAxis.map { it.toList() })
            assertEquals(stockCalcQ2, state.suggested("KFLDRQ2")!!.zAxis.map { it.toList() })
            assertEquals(stockShownQ0, state.maps["LDRQ0DY"]!!.second.zAxis.map { it.toList() })
            assertEquals(stockCalcQ0, state.suggested("LDRQ0DY")!!.zAxis.map { it.toList() })

            vm.requestWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val after = bin.readBytes()
            assertEquals(listOf(0, 300, 200, 0), readRow(after, 0x1D8EE, row = 3, cols = 4))
            assertEquals(listOf(0, 252, 252, 0), readRow(after, 0x1D8EE, row = 4, cols = 4))
            assertEquals(500, readU16Le(after, 0x1D958 + 6 * 2))
            // Axis bytes stay untouched (write is z only).
            assertEquals(before.sliceArray(0x10070 until 0x10074).toList(), after.sliceArray(0x10070 until 0x10074).toList())
        }
    }

    @Test
    fun `steady run on stock and 5120 writes 200 and 400 counts for 10_0`(@TempDir dir: File) = runTest {
        openPage(File(dir, "stock").apply { mkdirs() }, stockBin, hack5120 = false) { vm, bin, _, _, _ ->
            vm.onSweepChanged(sweepForEmax800())
            vm.setSteadyTicked(true)
            vm.setGainForRunText("10.0")
            vm.requestOscillationRunWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val addr = vm.uiState.value.steadyMaps.steadyP!!.first.zAxis.address
            assertEquals(200, readU16Le(bin.readBytes(), addr))
        }
        openPage(File(dir, "5120").apply { mkdirs() }, bin5120, hack5120 = true) { vm, bin, _, _, _ ->
            val steadyP = assertNotNull(vm.uiState.value.steadyMaps.steadyP)
            val addr = steadyP.first.zAxis.address
            assertEquals(80, readU16Le(bin.readBytes(), addr))
            assertEquals(2.0, steadyP.second.zAxis[0][0], 1e-6)
            vm.onSweepChanged(sweepForEmax800())
            vm.setSteadyTicked(true)
            vm.setGainForRunText("10.0")
            vm.requestOscillationRunWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals(400, readU16Le(bin.readBytes(), addr))
        }
    }

    @Test
    fun `typed 23_0 writes 460 on stock and 920 on 5120, and logged 300 hPa changes the same cell on both`(@TempDir dir: File) = runTest {
        fun zeroCell41(file: File) {
            val bytes = file.readBytes()
            val off = 0x1D8EE + (4 * 4 + 1) * 2
            bytes[off] = 0; bytes[off + 1] = 0
            file.writeBytes(bytes)
        }
        val stockCopy = File(dir, "stock-copy.bin").also { stockBin.copyTo(it, overwrite = true); zeroCell41(it) }
        val h5120Copy = File(dir, "5120-copy.bin").also { bin5120.copyTo(it, overwrite = true); zeroCell41(it) }

        openPage(File(dir, "stock").apply { mkdirs() }, stockCopy, hack5120 = false, logsToServe = overshootAt300HpaLog()) { vm, bin, _, _, _ ->
            val q2 = vm.uiState.value.maps["KFLDRQ2"]!!.second
            assertEquals(0.0, q2.zAxis[4][1], 1e-6)
            val edited = Map3d(q2).apply { zAxis[4][1] = 23.0 }
            vm.edit("KFLDRQ2", edited)
            vm.requestWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals(460, readU16Le(bin.readBytes(), 0x1D8EE + (4 * 4 + 1) * 2))

            // Optimizer path without baseline: 300 hPa logged deviation hits col 1 (row 4 = 3000 rpm).
            val sug = assertNotNull(vm.uiState.value.suggested("KFLDRQ2"))
            assertNotEquals(q2.zAxis[4][1], sug.zAxis[4][1], "300 hPa log must adjust col 1 at 3000 rpm on stock")
        }

        openPage(File(dir, "5120").apply { mkdirs() }, h5120Copy, hack5120 = true, logsToServe = overshootAt300HpaLog()) { vm, bin, _, _, _ ->
            val q2 = vm.uiState.value.maps["KFLDRQ2"]!!.second
            assertEquals(0.0, q2.zAxis[4][1], 1e-6)
            val edited = Map3d(q2).apply { zAxis[4][1] = 23.0 }
            vm.edit("KFLDRQ2", edited)
            vm.requestWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals(920, readU16Le(bin.readBytes(), 0x1D8EE + (4 * 4 + 1) * 2))

            // Optimizer path without baseline: 300 hPa logged deviation hits the SAME col 1 (row 4 = 3000 rpm).
            val sug = assertNotNull(vm.uiState.value.suggested("KFLDRQ2"))
            assertNotEquals(q2.zAxis[4][1], sug.zAxis[4][1], "300 hPa log must adjust col 1 at 3000 rpm on 5120")
        }
    }

    @Test
    fun `switching 5120 setting updates view at once and drops typed edits`(@TempDir dir: File) = runTest {
        openPage(dir, bin5120, hack5120 = false) { vm, _, settings, _, _ ->
            val stockEq = vm.uiState.value.maps["KFLDRQ2"]!!.first.zAxis.equation
            val stockVal = vm.uiState.value.maps["KFLDRQ2"]!!.second.zAxis[4][1]
            assertTrue(stockEq.contains("0.050"), "Expected 0.050 view before toggle, got $stockEq")
            assertEquals(46.0, stockVal, 1e-6)

            val edited = Map3d(vm.uiState.value.maps["KFLDRQ2"]!!.second).apply { zAxis[4][1] = 15.0 }
            vm.edit("KFLDRQ2", edited)
            assertTrue(vm.uiState.value.writes.isNotEmpty())

            settings.setHack5120(true)
            advanceUntilIdle()

            val after = vm.uiState.value
            assertTrue(after.maps["KFLDRQ2"]!!.first.zAxis.equation.contains("0.025"))
            assertEquals(23.0, after.maps["KFLDRQ2"]!!.second.zAxis[4][1], 1e-6)
            assertTrue(after.edited.isEmpty(), "Typed edits from the old scale must be dropped")
            assertTrue(after.writes.isEmpty(), "Nothing typed in the old scale may remain to write")
        }
    }

    @Test
    fun `chosen KFLDRQ2 at a different address stays as chosen`(@TempDir dir: File) = runTest {
        val customZ = AxisDefinition(
            id = "z", type = 0, address = 0x1F500, indexCount = 0, sizeBits = 16,
            rowCount = 8, columnCount = 4, unit = "%/100hPa", equation = "0.050000 * X",
            varId = "X", axisValues = emptyList()
        )
        val customDef = TableDefinition("KFLDRQ2", "Custom KFLDRQ2", null, null, customZ)
        val customMap = Map3d(arrayOf(0.0, 300.0, 500.0, 700.0), arrayOf(1000.0, 1520.0, 2000.0, 2520.0, 3000.0, 4000.0, 5000.0, 6000.0), Array(8) { Array(4) { 12.0 } })
        val customPair = customDef to customMap
        openPage(dir, bin5120, hack5120 = true, q2Override = customPair, extraTables = listOf(customPair)) { vm, _, _, _, _ ->
            val picked = vm.uiState.value.maps["KFLDRQ2"]!!.first
            assertEquals(0x1F500, picked.zAxis.address)
            assertEquals("0.050000 * X", picked.zAxis.equation)
        }
    }
}
