package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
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
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import domain.session.CarSession
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.ldrpid.PidGainsViewModel
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BaseBoostRatioTest {

    private val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
    private val stockXdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")

    private val definitions: List<TableDefinition> by lazy {
        assertTrue(stockXdf.isFile && stockBin.isFile, "Public S4 551M BIN and XDF are required")
        stockXdf.inputStream().use { XdfParser.parseToList(it).second }
    }

    private fun parseTables(binFile: File, defs: List<TableDefinition> = definitions): List<Pair<TableDefinition, Map3d>> =
        binFile.inputStream().use { BinParser.parseToList(it, defs) }

    @Test
    fun `stock S4 KFVPLGU count 128 passes, one changed cell refuses, nonfinite refuses, and missing KFVPLGU passes`(@TempDir tmp: File) {
        val stockCopy = File(tmp, "stock.bin").apply { writeBytes(stockBin.readBytes()) }
        val stockTables = parseTables(stockCopy)
        val kfvplgu = assertNotNull(BaseBoostRatio.find(stockTables), "551M definition must contain KFVPLGU")
        assertEquals(0x11129, kfvplgu.first.zAxis.address)
        // Stored count 128 reads 1.000064 (within half a stored step of 1.0).
        assertEquals(1.000064, kfvplgu.second.zAxis[0][0], 1e-6)
        assertNull(BaseBoostRatio.refusal(stockTables, definitions))

        // Change one cell of KFVPLGU (0x11129, 8x8, 1 byte each): count 128 -> 129.
        val modifiedBytes = stockBin.readBytes()
        modifiedBytes[0x11129] = 129.toByte()
        val modifiedCopy = File(tmp, "modified.bin").apply { writeBytes(modifiedBytes) }
        val modifiedTables = parseTables(modifiedCopy)
        assertEquals(BaseBoostRatio.NOT_FLAT_ONE_REFUSAL, BaseBoostRatio.refusal(modifiedTables, definitions))

        // Non-finite cell refuses as unreadable.
        val nanZ = Array(kfvplgu.second.zAxis.size) { r -> kfvplgu.second.zAxis[r].copyOf() }
        nanZ[2][3] = Double.NaN
        val nanTable = kfvplgu.first to Map3d(kfvplgu.second.xAxis, kfvplgu.second.yAxis, nanZ)
        assertEquals(BaseBoostRatio.UNREADABLE_REFUSAL, BaseBoostRatio.refusal(listOf(nanTable)))

        // Definition without KFVPLGU is unaffected even when the bytes at 0x11129 are changed.
        val defsWithout = definitions.filterNot(BaseBoostRatio::matches)
        val tablesWithout = parseTables(modifiedCopy, defsWithout)
        assertNull(BaseBoostRatio.refusal(tablesWithout, defsWithout))
    }

    @Test
    fun `public S4 temp copy writes all four views as before, refuses all four with one KFVPLGU cell changed, and ignores missing KFVPLGU`(
        @TempDir tmp: File
    ) = runTest {
        // 1. Stock S4 copy: Linearization, fixed-run, PID gains, and Faults writes all succeed and modify BIN bytes.
        assertAllFourWrites(tmp, "stock", mutateKfvplgu = false, includeKfvplguInDef = true, expectRefused = false)

        // 2. One cell of KFVPLGU changed at 0x11129: all four writes are refused with exact text and BIN bytes do not change.
        assertAllFourWrites(tmp, "mutated", mutateKfvplgu = true, includeKfvplguInDef = true, expectRefused = true)

        // 3. Definition without KFVPLGU: unaffected even with byte 0x11129 changed.
        assertAllFourWrites(tmp, "no-kfvplgu", mutateKfvplgu = true, includeKfvplguInDef = false, expectRefused = false)
    }

    private fun TestScope.assertAllFourWrites(
        tmp: File,
        label: String,
        mutateKfvplgu: Boolean,
        includeKfvplguInDef: Boolean,
        expectRefused: Boolean,
    ) {
        val dir = File(tmp, label).apply { mkdirs() }
        val defs = if (includeKfvplguInDef) definitions else definitions.filterNot(BaseBoostRatio::matches)
        val stockBytes = stockBin.readBytes().also {
            if (mutateKfvplgu) it[0x11129] = 129.toByte()
        }

        fun runCase(caseName: String, body: TestScope.(LdrpidViewModel, PidGainsViewModel, FakeBinWriteGateway, WriteTarget.ToDraft, File) -> Unit) {
            val caseDir = File(dir, caseName).apply { mkdirs() }
            val stockFile = File(caseDir, "stock.bin").apply { writeBytes(stockBytes) }
            val draftFile = File(caseDir, "rev1.bin").apply { writeBytes(stockBytes) }
            val tables = parseTables(draftFile, defs)
            val drl = tables.first { it.first.tableName == "KFLDRL" }
            val imx = tables.first { it.first.tableName == "KFLDIMX" }
            val q2 = tables.first { it.first.tableName == "KFLDRQ2" }
            val car = Car(
                id = "s4-$label-$caseName",
                customerId = "owner",
                name = "S4",
                family = EcuPlatform.ME7,
                createdAt = Instant.EPOCH.toString(),
                revisions = listOf(
                    Revision(
                        number = 0,
                        name = "Stock",
                        binFileName = stockFile.name,
                        sourceFileName = stockFile.name,
                        createdAt = Instant.EPOCH.toString(),
                    )
                ),
            )
            val draft = Draft(car.id, 1, 0, draftFile, Instant.EPOCH)
            val target = WriteTarget.ToDraft(draft)
            val calibration = FakeCalibrationRepository(
                CalibrationState(
                    binFile = draftFile,
                    mapSource = draftFile,
                    tables = tables,
                    tableDefinitions = defs,
                )
            ).apply {
                assignSlot(CalibrationMapSlot.KFLDRL, drl)
                assignSlot(CalibrationMapSlot.KFLDIMX, imx)
                assignSlot(CalibrationMapSlot.KFLDRQ2, q2)
                revisionBins[car.id to 0] = stockFile
                binTables[stockFile] = tables
                binTables[draftFile] = tables
            }
            val workspace = FakeProjectWorkspaceRepository(
                ProjectWorkspaceState(
                    openCarId = car.id,
                    binFile = draftFile,
                    revisions = listOf(WorkspaceRevisionBin(0, "Stock", false, stockFile)),
                    openDraft = WorkspaceOpenDraft(1, 0, draftFile)
                )
            )
            val writer = FakeBinWriteGateway(target)
            val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
            val pullLog = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Header.TIME_STAMP_COLUMN_HEADER to List(16) { it * 0.05 },
                    Header.RPM_COLUMN_HEADER to List(16) { 3000.0 },
                    Header.THROTTLE_PLATE_ANGLE_HEADER to List(16) { 99.0 },
                    Header.WASTEGATE_DUTY_CYCLE_HEADER to List(16) { if (it < 8) 30.0 else 65.0 },
                    Header.BAROMETRIC_PRESSURE_HEADER to List(16) { 1000.0 },
                    Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(16) { if (it < 8) 1400.0 else 2100.0 },
                    Header.REQUESTED_PRESSURE_HEADER to List(16) { 1900.0 },
                    Header.INTAKE_TEMPERATURE_HEADER to List(16) { 20.0 },
                )
            )
            val logFile = File(caseDir, "pull.csv").apply { writeText("stub") }
            val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = pullLog }
            val koin = MxTKoin.createApplication(
                listOf(fakeMxTModule(dispatchers, calibration, binWriter = writer, workspace = workspace, logsFactory = { logs }))
            )
            val context = CarContext.forCar(car)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "base-boost-ratio-$label-$caseName")
            try {
                val session = scope.get<CarSession> { parametersOf(context) }
                LdrpidViewModel(session).use { ldrVm ->
                    PidGainsViewModel(session).use { pidVm ->
                        ldrVm.onToolLogsChanged("rev0:pull.csv", listOf(logFile), "1 log", hasLogs = true, mapOf(logFile to 0))
                        advanceUntilIdle()
                        body(ldrVm, pidVm, writer, target, draftFile)
                    }
                }
            } finally {
                scope.close()
                koin.close()
            }
        }

        // Case 1: Linearization write
        runCase("linearization") { ldrVm, _, writer, target, draftFile ->
            val before = draftFile.readBytes()
            val drlOrig = ldrVm.uiState.value.kfldrlPair!!.second
            val editedDrl = Map3d(drlOrig).also { it.zAxis[0][0] = (it.zAxis[0][0] + 5.0).coerceAtMost(95.0) }
            ldrVm.editKfldrl(editedDrl)
            advanceUntilIdle()
            ldrVm.requestWrite(target)
            advanceUntilIdle()
            if (expectRefused) {
                assertNull(ldrVm.uiState.value.pendingWrite)
                val err = assertIs<BinWriteOutcome.Error>(ldrVm.uiState.value.writeOutcome)
                assertEquals(BaseBoostRatio.NOT_FLAT_ONE_REFUSAL, err.message)
                assertEquals(0L, writer.commitCount.value)
                assertContentEquals(before, draftFile.readBytes())
            } else {
                assertNotNull(ldrVm.uiState.value.pendingWrite, "writeOutcome=${ldrVm.uiState.value.writeOutcome}")
                assertEquals(BinWriteOutcome.Success, ldrVm.confirmWrite())
                assertEquals(1L, writer.commitCount.value, "Expected Linearization write to commit")
            }
        }

        // Case 2: Fixed-duty run write (0 % run)
        runCase("fixed-run") { ldrVm, _, writer, target, draftFile ->
            val before = draftFile.readBytes()
            ldrVm.setFixedDutyRun(true)
            advanceUntilIdle()
            ldrVm.requestRunWrite(target, 0)
            advanceUntilIdle()
            if (expectRefused) {
                assertNull(ldrVm.uiState.value.pendingSweepWrite)
                val err = assertIs<BinWriteOutcome.Error>(ldrVm.uiState.value.writeOutcome)
                assertEquals(BaseBoostRatio.NOT_FLAT_ONE_REFUSAL, err.message)
                assertEquals(0L, writer.commitCount.value)
                assertContentEquals(before, draftFile.readBytes())
            } else {
                assertNotNull(ldrVm.uiState.value.pendingSweepWrite)
                assertEquals(BinWriteOutcome.Success, ldrVm.confirmSweepWrite())
                assertEquals(1L, writer.commitCount.value, "Expected fixed-run write to commit")
            }
        }

        // Case 3: PID gains write
        runCase("pid-gains") { _, pidVm, writer, target, draftFile ->
            val before = draftFile.readBytes()
            val q2Map = pidVm.uiState.value.maps.getValue("KFLDRQ2").second
            val editedQ2 = Map3d(q2Map).also { it.zAxis[0][0] = if (it.zAxis[0][0] > 5.0) 1.0 else 10.0 }
            pidVm.edit("KFLDRQ2", editedQ2)
            advanceUntilIdle()
            pidVm.requestWrite(target)
            advanceUntilIdle()
            if (expectRefused) {
                assertNull(pidVm.uiState.value.pendingWrite)
                val err = assertIs<BinWriteOutcome.Error>(pidVm.uiState.value.writeOutcome)
                assertEquals(BaseBoostRatio.NOT_FLAT_ONE_REFUSAL, err.message)
                assertEquals(0L, writer.commitCount.value)
                assertContentEquals(before, draftFile.readBytes())
            } else {
                assertNotNull(pidVm.uiState.value.pendingWrite)
                assertEquals(BinWriteOutcome.Success, pidVm.confirmWrite())
                assertEquals(1L, writer.commitCount.value, "Expected PID gains write to commit")
            }
        }

        // Case 4: Faults write
        runCase("faults") { ldrVm, _, writer, target, draftFile ->
            val before = draftFile.readBytes()
            val origTdldra = UnderboostFault.scalarValue(ldrVm.uiState.value.faultMaps.tdldra!!.second)!!
            ldrVm.editTdldra("%.2f".format(java.util.Locale.ROOT, origTdldra + 1.0))
            advanceUntilIdle()
            ldrVm.requestFaultWrite(target)
            advanceUntilIdle()
            if (expectRefused) {
                assertNull(ldrVm.uiState.value.pendingFaultWrite)
                val err = assertIs<BinWriteOutcome.Error>(ldrVm.uiState.value.faultWriteOutcome)
                assertEquals(BaseBoostRatio.NOT_FLAT_ONE_REFUSAL, err.message)
                assertEquals(0L, writer.commitCount.value)
                assertContentEquals(before, draftFile.readBytes())
            } else {
                assertNotNull(ldrVm.uiState.value.pendingFaultWrite)
                assertEquals(BinWriteOutcome.Success, ldrVm.confirmFaultWrite())
                assertEquals(1L, writer.commitCount.value, "Expected Faults write to commit")
            }
        }
    }
}
