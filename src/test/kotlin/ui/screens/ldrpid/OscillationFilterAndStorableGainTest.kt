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
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.pidgains.SteadyGains
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import domain.session.CarSession
import ecu.api.EcuLogAdapter
import ecu.registry.EcuModules
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers #496:
 * 1. An oscillation-run log that would produce a KFLDIMX proposal on an ordinary revision is
 *    excluded from KFLDRL and KFLDIMX proposals on an oscillation-run revision.
 * 2. On a 5120 car whose steady P gain has 0.025 physical steps, the default and stepped run
 *    gains are always storable (3 decimals on odd counts), while a manually typed unstorable
 *    value is still refused.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OscillationFilterAndStorableGainTest {

    private class RealEncodeGateway(
        private val target: WriteTarget,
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
        override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) = Unit
        override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>, asked: WriteTarget): BinWriteOutcome =
            BinWriteOutcome.Success
    }

    @Test
    fun `5120 car with odd LDRQ0S raw count offers storable default and stepped run gains while still refusing typed unstorable gain`(
        @TempDir dir: File,
    ) = runTest {
        val bin = File(dir, "R1.bin").apply { writeBytes(ByteArray(0x2000)) }
        val draft = Draft("me7-5120", 1, 0, bin, Instant.EPOCH)
        fun zAxis(addr: Int, rows: Int, cols: Int, eq: String) = AxisDefinition(
            id = "z", type = 0, address = addr, indexCount = 0, sizeBits = 16,
            rowCount = rows, columnCount = cols, unit = "%/100hPa", equation = eq, varId = "X", axisValues = emptyList()
        )
        // ME7 5120: native LDRQ0S step is 0.05 * X; steadyPToReal = 0.5 -> physical step is 0.025.
        // Odd raw count 41 -> table 2.05 -> physical 1.025 (3 decimals).
        val sPDef = TableDefinition("LDRQ0S", "LDRQ0S", null, null, zAxis(0x100, 1, 1, "0.050000 * X"))
        val sIDef = TableDefinition("LDRQ1ST", "LDRQ1ST", null, null, zAxis(0x120, 1, 3, "0.050000 * X"))
        val limDef = TableDefinition("UMDYLDR", "UMDYLDR", null, null, zAxis(0x140, 1, 1, "0.0390625 * X"))
        val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 1, cols = 3, xUnit = "%", yUnit = "1/min")
        val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 1, cols = 3, xUnit = "mbar", yUnit = "1/min")

        val sPMap = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.05)))
        val sIMap = Map3d(arrayOf(2000.0, 3000.0, 4000.0), arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3)))
        val limMap = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0)))
        val drlMap = Map3d(arrayOf(0.0, 50.0, 95.0), arrayOf(3000.0), arrayOf(arrayOf(0.0, 50.0, 95.0)))
        val imxMap = Map3d(arrayOf(200.0, 500.0, 800.0), arrayOf(3000.0), arrayOf(arrayOf(15.0, 25.0, 40.0)))

        val tables = listOf(sPDef to sPMap, sIDef to sIMap, limDef to limMap, drlDef to drlMap, imxDef to imxMap)
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = tables.map { it.first },
                binFile = bin,
                mapSource = bin,
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drlMap)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imxMap)
        }
        val settings = FakeCarSettingsRepository(initialHack5120 = true)
        val writer = RealEncodeGateway(WriteTarget.ToDraft(draft))
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, settings = settings), module { single<BinWriteGateway> { writer } })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, ctx, "pid-5120-storable")
            val vm = scope.get<PidGainsViewModel> { parametersOf(ctx) }
            advanceUntilIdle()
            vm.onRunContext(context = null)
            advanceUntilIdle()

            // Default gain must preserve exact 3-decimal storable value 1.025 (not rounded 1.03) and plan cleanly.
            assertEquals("1.025", vm.uiState.value.gainForRunText, "default run gain on 5120 odd count")
            vm.requestOscillationRunWrite(WriteTarget.ToDraft(draft))
            assertNotNull(vm.uiState.value.pendingWrite, "default run gain must be storable: ${vm.uiState.value.writeOutcome}")
            vm.dismissWrite()

            // Stepping up (+0.5) must land on storable 1.525 and plan cleanly.
            vm.stepGainForRun(0.5)
            assertEquals("1.525", vm.uiState.value.gainForRunText, "stepped-up run gain on 5120 odd count")
            vm.requestOscillationRunWrite(WriteTarget.ToDraft(draft))
            assertNotNull(vm.uiState.value.pendingWrite, "stepped-up run gain must be storable: ${vm.uiState.value.writeOutcome}")
            vm.dismissWrite()

            // Manually typing an unstorable value (1.03) must still be refused naming nearest step 1.025.
            vm.setGainForRunText("1.03")
            vm.requestOscillationRunWrite(WriteTarget.ToDraft(draft))
            assertNull(vm.uiState.value.pendingWrite, "typed unstorable gain must stay refused")
            val err = vm.uiState.value.writeOutcome as? BinWriteOutcome.Error
            assertNotNull(err, "typed unstorable gain must report Error")
            assertTrue("1.025" in err.message, "refusal must name nearest step 1.025, got: ${err.message}")

            // Stepping from a typed unstorable value (1.03 + 0.5 = 1.53) must snap back to a storable step (1.525).
            vm.stepGainForRun(0.5)
            assertEquals("1.525", vm.uiState.value.gainForRunText, "stepping from unstorable typed value snaps to storable step")
            vm.requestOscillationRunWrite(WriteTarget.ToDraft(draft))
            assertNotNull(vm.uiState.value.pendingWrite, "stepped gain after unstorable input must be storable")

            vm.close()
            scope.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `oscillation-run log that would propose KFLDIMX on an ordinary revision is filtered out for KFLDRL and KFLDIMX`(
        @TempDir dir: File,
    ) = runTest {
        val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdfFile = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val realLog = File("example/me7/logs/me7/log_typical_20200922_105012.csv")
        val defs = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }.second
        val baseTables = FileInputStream(stockBin).use { BinParser.parseToList(it, defs) }
        val drlPair = baseTables.first { it.first.tableName == "KFLDRL" }
        val imxPair = baseTables.first { it.first.tableName == "KFLDIMX" }

        // Build Rev. 1 as an oscillation-run binary: steadyP = 10, steadyI = 0, limiters = encodable max.
        val spec = EcuModules.forPlatform(EcuPlatform.ME7).workflow.oscillationRun
        val steadyMaps = domain.model.pidgains.SteadyGainMaps.resolve(baseTables, hack5120 = false, spec = spec)
        val steadyP = requireNotNull(steadyMaps.steadyP)
        val steadyI = requireNotNull(steadyMaps.steadyI)
        val limiters = steadyMaps.limiters.map { it.table }
        // Keep one unique TableDefinition per name so FakeCalibrationRepository.readTablesFromBin resolves by name cleanly.
        val minimalBase = (listOf(drlPair, imxPair, steadyP, steadyI) + limiters).distinctBy { it.first.tableName }
        val limiterAddrs = limiters.mapTo(HashSet()) { it.first.zAxis.address }
        val oscTables = minimalBase.map { (def, map) ->
            when (def.zAxis.address) {
                steadyP.first.zAxis.address -> def to SteadyGains.filled(map, 10.0)
                steadyI.first.zAxis.address -> def to SteadyGains.filled(map, 0.0)
                in limiterAddrs -> def to SteadyGains.filled(map, requireNotNull(BinWriter.encodableRange(def.zAxis)).endInclusive)
                else -> def to map
            }
        }
        val minimalDefs = minimalBase.map { it.first }
        val stock = stockBin.copyTo(File(dir, "R0.bin"))
        val oscBin = stockBin.copyTo(File(dir, "R1.bin"))
        val draft = Draft("me7-osc-filter", 2, 1, oscBin, Instant.EPOCH)
        val car = Car(
            id = "me7-osc-filter",
            customerId = "owner",
            name = "551M",
            family = EcuPlatform.ME7,
            createdAt = Instant.EPOCH.toString(),
            revisions = listOf(
                Revision(0, "Stock", binFileName = stock.name, sourceFileName = stock.name, createdAt = Instant.EPOCH.toString()),
                Revision(1, "Oscillation", parent = 0, binFileName = oscBin.name, sourceFileName = oscBin.name, createdAt = Instant.EPOCH.toString()),
            ),
        )
        val parsedRealLog = EcuModules.forPlatform(EcuPlatform.ME7).logs.parseLdrpidLogs(
            files = listOf(realLog),
            label = realLog.name,
            emptyMessage = null,
            kfldimxXSlope = domain.model.ldrpid.BoostControlProposal.loadAxisSlope(imxPair),
            carIs5120 = false,
        )

        fun runForLogRevision(logRevision: Int): LdrpidUiState {
            val calibration = FakeCalibrationRepository(
                CalibrationState(
                    binFile = oscBin,
                    mapSource = oscBin,
                    tables = oscTables,
                    tableDefinitions = minimalDefs,
                )
            ).apply {
                assignSlot(CalibrationMapSlot.KFLDRL, drlPair)
                assignSlot(CalibrationMapSlot.KFLDIMX, imxPair)
                revisionBins[car.id to 0] = stock
                revisionBins[car.id to 1] = oscBin
                binTables[stock] = minimalBase
                binTables[oscBin] = oscTables
            }
            val workspace = FakeProjectWorkspaceRepository(
                ProjectWorkspaceState(
                    openCarId = car.id,
                    binFile = oscBin,
                    revisions = listOf(
                        WorkspaceRevisionBin(0, "Stock", false, stock),
                        WorkspaceRevisionBin(1, "Oscillation", false, oscBin),
                    ),
                )
            )
            val writer = RealEncodeGateway(WriteTarget.ToDraft(draft))
            val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
            val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = parsedRealLog }
            val koin = MxTKoin.createApplication(
                listOf(fakeMxTModule(dispatchers, calibration, workspace = workspace, logsFactory = { logs }), module { single<BinWriteGateway> { writer } })
            )
            val context = CarContext.forCar(car)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "osc-filter-$logRevision")
            return try {
                val session = scope.get<CarSession> { parametersOf(context) }
                LdrpidViewModel(session).use { vm ->
                    vm.onToolLogsChanged(
                        signature = "sig-$logRevision",
                        files = listOf(realLog),
                        label = realLog.name,
                        hasLogs = true,
                        logsByRevision = mapOf(realLog to logRevision),
                    )
                    advanceUntilIdle()
                    vm.uiState.value
                }
            } finally {
                scope.close()
                koin.close()
            }
        }

        // Control: the exact same real log on ordinary revision 0 produces both KFLDRL and KFLDIMX proposals.
        val ordinaryState = runForLogRevision(logRevision = 0)
        val ordinaryProposal = assertNotNull(ordinaryState.proposal, "ordinary revision must produce a proposal")
        assertTrue(ordinaryProposal.proposesKfldrl, "premise: this log proposes KFLDRL on an ordinary revision")
        assertTrue(ordinaryProposal.proposesKfldimx, "premise: this log proposes KFLDIMX on an ordinary revision")

        // On oscillation-run revision 1, the filter excludes the log from both KFLDRL and KFLDIMX.
        val oscState = runForLogRevision(logRevision = 1)
        val oscProposal = assertNotNull(oscState.proposal, "oscillation revision must still return a proposal shell")
        assertFalse(oscProposal.proposesKfldrl, "oscillation-run log must not feed KFLDRL")
        assertFalse(oscProposal.proposesKfldimx, "oscillation-run log must not feed KFLDIMX")
        assertEquals("Logs driven on an oscillation run cannot feed KFLDRL.", oscProposal.kfldrlNote)
        assertEquals("Logs driven on an oscillation run cannot feed KFLDIMX.", oscProposal.kfldimxNote)
    }
}
