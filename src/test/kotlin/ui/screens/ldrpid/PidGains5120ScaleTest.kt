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
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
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
    ) : BinWriteGateway by FakeBinWriteGateway(target) {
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
        override fun writeToDraft(definition: TableDefinition, values: Map3d, asked: WriteTarget): BinWriteOutcome =
            if (asked == target) writeToDraft(definition, values) else BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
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
        initialPlatformBin: File = sourceBin,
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
        val platform = CalibrationPlatformService.binary(EcuPlatform.ME7, initialPlatformBin, defs)
        val settings = FakeCarSettingsRepository(
            initialHack5120 = CalibrationPlatformService.effectiveHack5120(platform, revision = hack5120)
        )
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
            // The limit 0.6 * 7.4 = 4.44 at 4000 rpm is the one cell these two steps round differently:
            // 88 counts of 0.05 on the stock car, 177 counts of 0.025 on the 5120 car.
            assertEquals(listOf(0.0, 4.4, 4.4, 0.0), stockCalcQ2!![5])
            val calc5120Q2 = stockCalcQ2!!.toMutableList().apply { set(5, listOf(0.0, 4.425, 4.425, 0.0)) }
            assertEquals(calc5120Q2, state.suggested("KFLDRQ2")!!.zAxis.map { it.toList() })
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

    /** What the app does after a confirmed write: it reads the BIN again and publishes the tables. */
    private fun TestScope.readBack(bin: File, cal: FakeCalibrationRepository, defs: List<TableDefinition>) {
        val parsed = bin.inputStream().use { BinParser.parseToList(it, defs) }
        cal.updateState { it.copy(tables = parsed, readCommit = it.readCommit + 1, writeCommit = it.writeCommit + 1) }
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, parsed.first { it.first.tableName == "KFLDRQ2" })
        advanceUntilIdle()
    }

    private fun sweepForEmax(emax: Double): PidSweepInputs = sweepForEmax800().copy(
        fullLoadOverAmbientHpa = mapOf(2520.0 to 450.0 + emax, 3000.0 to 450.0 + emax)
    )

    private fun PidGainsViewModel.suggestedAt(symbol: String, row: Int, column: Int): Double =
        assertNotNull(uiState.value.suggested(symbol)).zAxis[row][column]

    private fun PidGainsViewModel.writtenNames(): List<String> = uiState.value.writes.map { it.first.tableName }

    private fun PidGainsViewModel.fileMap(symbol: String): Map3d = assertNotNull(uiState.value.maps[symbol]).second

    /** LDRQ0DY as the file holds it, with [value] typed at 4000 rpm. */
    private fun PidGainsViewModel.typePGainAt4000(value: Double) {
        val file = fileMap("LDRQ0DY")
        val z = Array(file.zAxis.size) { file.zAxis[it].clone() }
        z[0][10] = value
        edit("LDRQ0DY", Map3d(file.xAxis, file.yAxis, z))
    }

    private fun PidGainsViewModel.write() {
        requestWrite()
        assertEquals(BinWriteOutcome.Success, confirmWrite())
    }

    // KFLDRQ2 is 8 rpm rows by 4 deviation columns from 0x1D8EE; row 5 is 4000 rpm, column 1 is 300 hPa.
    // LDRQ0DY is 16 cells from 0x1D958; cell 10 is 4000 rpm, stock 148 counts = 7.4.

    @Test
    fun `a KFLDRQ2 limit is rounded down to the step of the definition in use`(@TempDir dir: File) = runTest {
        // emax 800 leaves LDRQ0DY at 7.4, so the limit is 0.6 * 7.4 = 4.44.
        // Steps of 0.05 hold 4.40 (88 counts), steps of 0.025 hold 4.425 (177 counts).
        listOf(Triple(stockBin, false, 4.40 to 88), Triple(bin5120, true, 4.425 to 177)).forEach { (source, hack, expected) ->
            val (limit, counts) = expected
            openPage(File(dir, "$hack").apply { mkdirs() }, source, hack) { vm, bin, _, cal, defs ->
                vm.onSweepChanged(sweepForEmax800())
                assertEquals(limit, vm.suggestedAt("KFLDRQ2", 5, 1), 1e-9)

                vm.write()
                readBack(bin, cal, defs)

                assertEquals(counts, readRow(bin.readBytes(), 0x1D8EE, row = 5, cols = 4)[1])
                assertEquals(emptyList(), vm.writtenNames())
            }
        }
    }

    @Test
    fun `KFLDRQ2 is limited by the LDRQ0DY the same write stores, and the band is then settled`(@TempDir dir: File) = runTest {
        openPage(dir, stockBin, hack5120 = false) { vm, bin, _, cal, defs ->
            // emax 1410: P = 7.092, stored as 141 counts = 7.05. 0.6 * 7.05 = 4.23, stored as 84 counts = 4.20.
            vm.onSweepChanged(sweepForEmax(1410.0))
            assertEquals(7.05, vm.suggestedAt("LDRQ0DY", 0, 10), 1e-9)
            assertEquals(4.20, vm.suggestedAt("KFLDRQ2", 5, 1), 1e-9)

            vm.write()
            readBack(bin, cal, defs)

            val after = bin.readBytes()
            assertEquals(141, readU16Le(after, 0x1D958 + 10 * 2))
            assertEquals(84, readRow(after, 0x1D8EE, row = 5, cols = 4)[1])
            assertEquals(emptyList(), vm.writtenNames())
        }
    }

    @Test
    fun `typing and resetting LDRQ0DY updates the KFLDRQ2 suggestion at once`(@TempDir dir: File) = runTest {
        openPage(dir, stockBin, hack5120 = false) { vm, bin, _, _, _ ->
            vm.onSweepChanged(sweepForEmax800())

            // 5.09 rounds to 102 counts = 5.10. 0.6 * 5.10 = 3.06, floored to 61 counts = 3.05.
            vm.typePGainAt4000(5.09)
            assertEquals(3.05, vm.suggestedAt("KFLDRQ2", 5, 1), 1e-9)

            vm.reset("LDRQ0DY")
            assertEquals(4.40, vm.suggestedAt("KFLDRQ2", 5, 1), 1e-9)

            vm.typePGainAt4000(5.09)
            vm.write()
            val after = bin.readBytes()
            assertEquals(102, readU16Le(after, 0x1D958 + 10 * 2))
            assertEquals(61, readRow(after, 0x1D8EE, row = 5, cols = 4)[1])
        }
    }

    @Test
    fun `a KFLDRQ2 typed back to the file stays unwritten after a write until its inputs change`(@TempDir dir: File) = runTest {
        openPage(dir, stockBin, hack5120 = false) { vm, bin, _, cal, defs ->
            vm.onSweepChanged(sweepForEmax(1410.0))
            vm.edit("KFLDRQ2", vm.fileMap("KFLDRQ2"))
            assertEquals(listOf("LDRQ0DY"), vm.writtenNames())

            vm.write()
            readBack(bin, cal, defs)
            assertEquals(380, readRow(bin.readBytes(), 0x1D8EE, row = 5, cols = 4)[1])
            assertEquals(emptyList(), vm.writtenNames())

            // A lower P gain is a new limit: emax 2000 gives P = 5.0.
            vm.onSweepChanged(sweepForEmax(2000.0))
            assertTrue("KFLDRQ2" in vm.writtenNames(), "written: ${vm.writtenNames()}")
            assertEquals(3.00, vm.suggestedAt("KFLDRQ2", 5, 1), 1e-9)
            assertEquals(3.00, vm.uiState.value.calculated("KFLDRQ2")!!.zAxis[5][1], 1e-9)
        }
        openPage(File(dir, "typed-p").apply { mkdirs() }, stockBin, hack5120 = false) { vm, bin, _, cal, defs ->
            vm.onSweepChanged(sweepForEmax(1410.0))
            vm.edit("KFLDRQ2", vm.fileMap("KFLDRQ2"))
            vm.write()
            readBack(bin, cal, defs)

            // A P gain typed lower is a new limit too: 5.09 rounds to 5.10, giving 0.6 * 5.10 = 3.06 -> 3.05.
            vm.typePGainAt4000(5.09)
            assertEquals(3.05, vm.uiState.value.calculated("KFLDRQ2")!!.zAxis[5][1], 1e-9)
        }
    }

    @Test
    fun `a KFLDRQ2 typed back to the file stays unwritten when the sweep is read again before the tables`(@TempDir dir: File) = runTest {
        openPage(dir, stockBin, hack5120 = false) { vm, bin, _, cal, defs ->
            vm.onSweepChanged(sweepForEmax(1410.0))
            vm.edit("KFLDRQ2", vm.fileMap("KFLDRQ2"))
            vm.write()

            // Boost Control drops its sweep as soon as the draft changes, here before the page gets the new tables.
            vm.onSweepChanged(null)
            readBack(bin, cal, defs)
            vm.onSweepChanged(sweepForEmax(1410.0))
            assertEquals(4.20, vm.suggestedAt("KFLDRQ2", 5, 1), 1e-9)
            assertEquals(emptyList(), vm.writtenNames())

            // A lower P gain is still a new limit: emax 2000 gives P = 5.0.
            vm.onSweepChanged(sweepForEmax(2000.0))
            assertEquals(3.00, vm.uiState.value.calculated("KFLDRQ2")!!.zAxis[5][1], 1e-9)
        }
        openPage(File(dir, "new-limit").apply { mkdirs() }, stockBin, hack5120 = false) { vm, bin, _, cal, defs ->
            vm.onSweepChanged(sweepForEmax(1410.0))
            vm.edit("KFLDRQ2", vm.fileMap("KFLDRQ2"))
            vm.write()

            // The sweep comes back with another result, so its limit was never declined.
            vm.onSweepChanged(null)
            readBack(bin, cal, defs)
            vm.onSweepChanged(sweepForEmax(2000.0))
            assertEquals(3.00, vm.uiState.value.calculated("KFLDRQ2")!!.zAxis[5][1], 1e-9)
        }
    }

    @Test
    fun `an optimizer that stands in for the sweep right after a write is not what was declined`(@TempDir dir: File) = runTest {
        openPage(dir, stockBin, hack5120 = false, logsToServe = overshootAt300HpaLog()) { vm, bin, _, cal, defs ->
            vm.onSweepChanged(sweepForEmax(1410.0))
            assertEquals(PidGainMethod.FR_SWEEP, vm.uiState.value.method("KFLDRQ2"))
            vm.edit("KFLDRQ2", vm.fileMap("KFLDRQ2"))
            vm.write()

            vm.onSweepChanged(null)
            assertEquals(PidGainMethod.OPTIMIZER, vm.uiState.value.method("KFLDRQ2"))
            readBack(bin, cal, defs)
            vm.onSweepChanged(sweepForEmax(1410.0))
            assertEquals(4.20, vm.suggestedAt("KFLDRQ2", 5, 1), 1e-9)
            assertEquals(emptyList(), vm.writtenNames().filter { it != "LDRQ1DY" })
        }
    }

    @Test
    fun `KFLDRQ2 follows the P gain that is offered again, not the one typed back before`(@TempDir dir: File) = runTest {
        openPage(dir, stockBin, hack5120 = false) { vm, bin, _, cal, defs ->
            // emax 1410 offers LDRQ0DY 7.05. Typed back to the file's 7.4 it is not written, and 7.4 limits
            // KFLDRQ2 to 4.44, stored as 4.40.
            vm.onSweepChanged(sweepForEmax(1410.0))
            vm.edit("LDRQ0DY", vm.fileMap("LDRQ0DY"))
            assertEquals(listOf("KFLDRQ2"), vm.writtenNames())
            vm.write()
            readBack(bin, cal, defs)
            assertEquals(emptyList(), vm.writtenNames())

            // emax 2000 offers P = 5.0 again, so the limit is 0.6 * 5.0 = 3.00.
            vm.onSweepChanged(sweepForEmax(2000.0))
            assertEquals(5.00, vm.uiState.value.calculated("LDRQ0DY")!!.zAxis[0][10], 1e-9)
            assertEquals(3.00, vm.uiState.value.calculated("KFLDRQ2")!!.zAxis[5][1], 1e-9)
        }
    }

    @Test
    fun `a KFLDRQ2 declined from the optimizer is offered again when a baseline gives a limit`(@TempDir dir: File) = runTest {
        openPage(dir, stockBin, hack5120 = false, logsToServe = overshootAt300HpaLog()) { vm, bin, _, cal, defs ->
            // Without a 0 % baseline KFLDRQ2 comes from the optimizer. Row 4 is 3000 rpm, stock 23.0 at 300 hPa.
            assertEquals(PidGainMethod.OPTIMIZER, vm.uiState.value.method("KFLDRQ2"))
            assertNotEquals(23.0, vm.suggestedAt("KFLDRQ2", 4, 1), "the optimizer must have something to decline")
            vm.edit("KFLDRQ2", vm.fileMap("KFLDRQ2"))
            vm.typePGainAt4000(7.0)
            vm.write()
            readBack(bin, cal, defs)
            assertEquals(emptyList(), vm.writtenNames().filter { it != "LDRQ1DY" })

            // emax 1410: P at 3000 rpm is 7.092, stored as 7.05. 0.6 * 7.05 = 4.23, stored as 4.20.
            vm.onSweepChanged(sweepForEmax(1410.0))
            assertEquals(PidGainMethod.FR_SWEEP, vm.uiState.value.method("KFLDRQ2"))
            assertEquals(4.20, vm.uiState.value.calculated("KFLDRQ2")!!.zAxis[4][1], 1e-9)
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
    fun `changing the detected revision scale updates the view and drops typed edits`(@TempDir dir: File) = runTest {
        // Keep the gain tables fixed so this exercises the settings flow even before maps reload.
        openPage(dir, bin5120, hack5120 = false, initialPlatformBin = stockBin) { vm, bin, settings, _, defs ->
            val stockEq = vm.uiState.value.maps["KFLDRQ2"]!!.first.zAxis.equation
            val stockVal = vm.uiState.value.maps["KFLDRQ2"]!!.second.zAxis[4][1]
            assertTrue(stockEq.contains("0.050"), "Expected 0.050 view before the revision scale updates, got $stockEq")
            assertEquals(46.0, stockVal, 1e-6)

            val edited = Map3d(vm.uiState.value.maps["KFLDRQ2"]!!.second).apply { zAxis[4][1] = 15.0 }
            vm.edit("KFLDRQ2", edited)
            assertTrue(vm.uiState.value.writes.isNotEmpty())

            val detected = CalibrationPlatformService.binary(EcuPlatform.ME7, bin, defs)
            assertEquals(CalibrationPlatform.ME7_5120, detected)
            settings.setHack5120(CalibrationPlatformService.effectiveHack5120(detected))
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

    @Test
    fun `5120 car with stock-only 0_05 gain views writes same raw counts as both views and steady LDRQ1ST`(@TempDir dir: File) = runTest {
        val gainNames = setOf("KFLDRQ2", "LDRQ0DY", "LDRQ1DY", "LDRQ0S", "LDRQ1ST")
        val h5120Dir = File(dir, "stock-only-5120").apply { mkdirs() }
        val bin = File(h5120Dir, bin5120.name)
        bin5120.copyTo(bin, overwrite = true)
        val (_, rawDefs) = XdfParser.parseToList(FileInputStream(xdf2017))
        val merged = BinParser.mergeDefinitions(rawDefs, emptyList())
        // Drop every 0.025 view of the gains so only the stock 0.05 * X views remain.
        val stockOnlyDefs = merged.filterNot {
            it.tableName in gainNames && it.zAxis.equation.contains("0.025")
        }
        val parsed = bin.inputStream().use { BinParser.parseToList(it, stockOnlyDefs) }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = parsed, tableDefinitions = stockOnlyDefs, binFile = bin, mapSource = bin)
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, parsed.first { it.first.tableName == "KFLDRQ2" })
        parsed.firstOrNull { it.first.tableName == "KFLDRL" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDRL, it) }
        parsed.firstOrNull { it.first.tableName == "KFLDIMX" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDIMX, it) }

        val target = WriteTarget.ToDraft(Draft("s4", 1, 0, bin, Instant.EPOCH))
        val writer = RealBinGateway(bin, stockOnlyDefs, target)
        val settings = FakeCarSettingsRepository(initialHack5120 = true)
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, settings = settings), module { single<BinWriteGateway> { writer } })
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "pid-5120-stock-only")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            advanceUntilIdle()

            // Dynamic write: same raw counts as with both views.
            vm.onSweepChanged(sweepForEmax800())
            vm.requestWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val afterDyn = bin.readBytes()
            assertEquals(listOf(0, 300, 200, 0), readRow(afterDyn, 0x1D8EE, row = 3, cols = 4))
            assertEquals(listOf(0, 252, 252, 0), readRow(afterDyn, 0x1D8EE, row = 4, cols = 4))
            assertEquals(500, readU16Le(afterDyn, 0x1D958 + 6 * 2))

            // Oscillation run at 10.0 real writes 400 counts into stock-only 0.05*X LDRQ0S.
            vm.setSteadyTicked(true)
            vm.setGainForRunText("10.0")
            vm.requestOscillationRunWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val steadyPAddr = vm.uiState.value.steadyMaps.steadyP!!.first.zAxis.address
            assertEquals(400, readU16Le(bin.readBytes(), steadyPAddr))
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `stock car with KFLDRQ2 only at 0_025 and LDRQ0DY at 0_05 writes stock raw counts 150 and 100 at 2520 rpm`(@TempDir dir: File) = runTest {
        val bin = File(dir, stockBin.name)
        stockBin.copyTo(bin, overwrite = true)
        val (_, rawDefs) = XdfParser.parseToList(FileInputStream(xdf2017))
        val merged = BinParser.mergeDefinitions(rawDefs, emptyList())
        // Mirror private 5120-nyet: KFLDRQ2 only has 0.025*X, while LDRQ0DY keeps 0.05*X.
        val nyetLikeDefs = merged.filterNot {
            it.tableName == "KFLDRQ2" && it.zAxis.equation.contains("0.050")
        }
        val parsed = bin.inputStream().use { BinParser.parseToList(it, nyetLikeDefs) }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = parsed, tableDefinitions = nyetLikeDefs, binFile = bin, mapSource = bin)
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, parsed.first { it.first.tableName == "KFLDRQ2" })
        parsed.firstOrNull { it.first.tableName == "KFLDRL" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDRL, it) }
        parsed.firstOrNull { it.first.tableName == "KFLDIMX" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDIMX, it) }

        val target = WriteTarget.ToDraft(Draft("s4", 1, 0, bin, Instant.EPOCH))
        val writer = RealBinGateway(bin, nyetLikeDefs, target)
        val settings = FakeCarSettingsRepository(initialHack5120 = false)
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, settings = settings), module { single<BinWriteGateway> { writer } })
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "pid-stock-nyet-q2")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            advanceUntilIdle()
            vm.onSweepChanged(sweepForEmax800())
            vm.requestWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val after = bin.readBytes()
            assertEquals(listOf(0, 150, 100, 0), readRow(after, 0x1D8EE, row = 3, cols = 4))
            assertEquals(listOf(0, 126, 126, 0), readRow(after, 0x1D8EE, row = 4, cols = 4))
            assertEquals(250, readU16Le(after, 0x1D958 + 6 * 2))
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `steady result LDRQ0S and LDRQ1ST write exact raw counts on stock, 5120 dual, and 5120 mixed-scale XDFs`(@TempDir dir: File) = runTest {
        // Kkrit = 10.0 real, period = 0.5 s, T0 = 0.05 s -> steadyP = 4.0 real, steadyI = 0.5 real.
        // Stock (0.05*X): LDRQ0S = 4.0/0.05 = 80 counts, LDRQ1ST = 0.5/0.05 = 10 counts.
        // 5120 (0.025*X): LDRQ0S = 4.0/0.025 = 160 counts, LDRQ1ST = 0.5/0.025 = 20 counts.
        // 5120 mixed (LDRQ0S 0.05*X, LDRQ1ST 0.025*X): LDRQ0S = 4.0/0.5/0.05 = 160 counts, LDRQ1ST = 0.5/1.0/0.025 = 20 counts.
        val spec = assertNotNull(domain.model.pidgains.SteadyGains.fromOscillation(criticalGain = 10.0, periodSec = 0.5, sampleTimeSec = 0.05))
        assertEquals(4.0, spec.steadyP, 1e-9)
        assertEquals(0.5, assertNotNull(spec.steadyI), 1e-9)

        fun verifyRestore(name: String, srcBin: File, hack5120: Boolean, drop025P: Boolean, expectedP: Int, expectedI: Int) {
            val d = File(dir, name).apply { mkdirs() }
            val bin = File(d, srcBin.name)
            srcBin.copyTo(bin, overwrite = true)
            val (_, rawDefs) = XdfParser.parseToList(FileInputStream(xdf2017))
            val defs = BinParser.mergeDefinitions(rawDefs, emptyList()).filterNot {
                drop025P && it.tableName == "LDRQ0S" && it.zAxis.equation.contains("0.025")
            }
            val parsed = bin.inputStream().use { BinParser.parseToList(it, defs) }
            val maps = domain.model.pidgains.SteadyGainMaps.resolve(parsed, hack5120)
            val pScale = domain.model.pidgains.SteadyGainMaps.toRealScale(maps.steadyP!!.first, hack5120)
            val iScale = domain.model.pidgains.SteadyGainMaps.toRealScale(maps.steadyI!!.first, hack5120)
            val batch = domain.model.pidgains.OscillationRun.restore(
                current = maps, base = maps, result = spec,
                steadyPToReal = pScale, steadyIToReal = iScale
            )
            BinWriter.writeBatch(bin, batch, defs)
            val after = bin.readBytes()
            assertEquals(expectedP, readU16Le(after, maps.steadyP!!.first.zAxis.address), "$name LDRQ0S")
            assertEquals(expectedI, readU16Le(after, maps.steadyI!!.first.zAxis.address), "$name LDRQ1ST")
        }

        verifyRestore("stock", stockBin, hack5120 = false, drop025P = false, expectedP = 80, expectedI = 10)
        verifyRestore("5120-dual", bin5120, hack5120 = true, drop025P = false, expectedP = 160, expectedI = 20)
        verifyRestore("5120-mixed", bin5120, hack5120 = true, drop025P = true, expectedP = 160, expectedI = 20)
    }

    @Test
    fun `5120 car through shipped 5120 XDF keeps 20x axis, bins 300 hPa in col 1, writes 920 and 0 252 252 0`(@TempDir dir: File) = runTest {
        val shipped5120 = ReplayFixtures.file("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")
        ReplayFixtures.require(shipped5120)
        ReplayFixtures.require(bin5120)
        val bin = File(dir, "5120-shipped.bin").also { bin5120.copyTo(it, overwrite = true) }
        val (_, rawDefs) = XdfParser.parseToList(FileInputStream(shipped5120))
        val merged = BinParser.mergeDefinitions(rawDefs, emptyList())
        val parsed = bin.inputStream().use { BinParser.parseToList(it, merged) }
        val q2Pair = parsed.first { it.first.tableName == "KFLDRQ2" }
        assertEquals(listOf(0.0, 300.0, 500.0, 700.0), q2Pair.second.xAxis.toList())
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = parsed, tableDefinitions = merged, binFile = bin, mapSource = bin)
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Pair)
        parsed.firstOrNull { it.first.tableName == "KFLDRL" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDRL, it) }
        parsed.firstOrNull { it.first.tableName == "KFLDIMX" }?.let { cal.assignSlot(CalibrationMapSlot.KFLDIMX, it) }
        val target = WriteTarget.ToDraft(Draft("s4", 1, 0, bin, Instant.EPOCH))
        val writer = RealBinGateway(bin, merged, target)
        val settings = FakeCarSettingsRepository(initialHack5120 = true)
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = overshootAt300HpaLog() }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, settings = settings, logsFactory = { logs }), module { single<BinWriteGateway> { writer } })
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "pid-shipped-5120")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(dir, "wot.csv")), "1 log", hasLogs = true)
            advanceUntilIdle()
            val state = vm.uiState.value
            // Axis must NOT be doubled (already 20*X = 0, 300, 500, 700).
            assertEquals(listOf(0.0, 300.0, 500.0, 700.0), state.normalizedPidMaps["KFLDRQ2"]!!.forAnalysis!!.xAxis.toList())
            // Logged 300 hPa adjusts col 1 at 3000 rpm (optimizer path).
            val optSug = assertNotNull(state.suggested("KFLDRQ2"))
            val orig = state.maps["KFLDRQ2"]!!.second
            // Check typed 23.0 writes 920 counts (zero cell first so write is non-empty).
            val zeroedBytes = bin.readBytes()
            val cellOff = 0x1D8EE + (4 * 4 + 1) * 2
            val savedLo = zeroedBytes[cellOff]; val savedHi = zeroedBytes[cellOff + 1]
            zeroedBytes[cellOff] = 0; zeroedBytes[cellOff + 1] = 0
            bin.writeBytes(zeroedBytes)
            val edited23 = Map3d(orig).apply { zAxis[4][1] = 23.0 }
            // Reset then apply edit against modified cell count via BinWriter.writeBatch.
            BinWriter.writeBatch(bin, listOf(q2Pair.first to Map3d(emptyArray(), emptyArray(), edited23.zAxis)), merged)
            assertEquals(920, readU16Le(bin.readBytes(), cellOff))
            // Restore original bytes and verify FR limit gives [0, 252, 252, 0] at 3000 rpm.
            val restoreBytes = bin.readBytes(); restoreBytes[cellOff] = savedLo; restoreBytes[cellOff + 1] = savedHi; bin.writeBytes(restoreBytes)
            // Verify optimizer changed col 1 at 3000 rpm (compare against non-adjusted cols 0 and 3).
            assertNotEquals(orig.zAxis[4][1], optSug.zAxis[4][1], "300 hPa log must adjust col 1 at 3000 rpm on shipped 5120 XDF")
            vm.onSweepChanged(sweepForEmax800())
            vm.requestWrite()
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals(listOf(0, 252, 252, 0), readRow(bin.readBytes(), 0x1D8EE, row = 4, cols = 4))
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `MED17 car with KFLDRQ2 at half of KFLDRQ0 slope gets no 5120 rescaling`(@TempDir dir: File) = runTest {
        val bin = File(dir, "med17.bin").apply { writeBytes(ByteArray(0x2000)) }
        val rpm = arrayOf(2000.0, 3000.0, 4000.0)
        val lde = arrayOf(0.0, 300.0, 500.0)
        fun zAxis(addr: Int, eq: String) = AxisDefinition(
            id = "z", type = 0, address = addr, indexCount = 0, sizeBits = 16,
            rowCount = 3, columnCount = 3, unit = "%/100hPa", equation = eq, varId = "X", axisValues = emptyList()
        )
        val q0Def = TableDefinition("KFLDRQ0", "KFLDRQ0", null, null, zAxis(0x100, "0.050000 * X"))
        val q2Def = TableDefinition("KFLDRQ2", "KFLDRQ2", null, null, zAxis(0x200, "0.025000 * X"))
        val drlDef = TableDefinition("KFLDRL", "KFLDRL", null, null, zAxis(0x300, "0.01 * X"))
        val imxDef = TableDefinition("KFLDIMX", "KFLDIMX", null, null, zAxis(0x400, "0.01 * X"))
        val q0Map = Map3d(lde, rpm, Array(3) { Array(3) { 10.0 } })
        val q2Map = Map3d(lde, rpm, Array(3) { Array(3) { 5.0 } })
        val drlMap = Map3d(arrayOf(10.0, 50.0, 90.0), rpm, Array(3) { Array(3) { 50.0 } })
        val imxMap = Map3d(lde, rpm, Array(3) { Array(3) { 80.0 } })
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(q0Def to q0Map, q2Def to q2Map, drlDef to drlMap, imxDef to imxMap),
                tableDefinitions = listOf(q0Def, q2Def, drlDef, imxDef),
                binFile = bin, mapSource = bin
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRQ0, q0Def to q0Map)
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2Map)
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drlMap)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imxMap)
        }
        val settings = FakeCarSettingsRepository(initialHack5120 = true)
        val writer = RealBinGateway(bin, listOf(q0Def, q2Def, drlDef, imxDef), WriteTarget.ToDraft(Draft("rs3", 1, 0, bin, Instant.EPOCH)))
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, settings = settings), module { single<BinWriteGateway> { writer } })
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "med17-no-5120-rescale")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            advanceUntilIdle()
            val state = vm.uiState.value
            assertEquals(1.0, state.dynamicToReal["KFLDRQ0"] ?: 1.0, 1e-9)
            assertEquals(1.0, state.dynamicToReal["KFLDRQ2"] ?: 1.0, 1e-9)
            assertEquals(1.0, state.steadyPToReal, 1e-9)
            assertEquals(1.0, state.steadyIToReal, 1e-9)
            vm.close()
        } finally {
            koin.close()
        }
    }
}
