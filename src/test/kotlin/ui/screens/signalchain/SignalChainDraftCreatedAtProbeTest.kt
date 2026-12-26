package ui.screens.signalchain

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
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.kfmiop.KfmiopHandoff
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.vemodel.VeModelViewModel
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SignalChainDraftCreatedAtProbeTest {

    private val rpm = arrayOf(3000.0, 4000.0)
    private val duty = arrayOf(20.0, 35.0, 50.0, 65.0, 80.0)
    private val load = arrayOf(50.0, 100.0, 150.0)

    private val iopDef = fakeTableDef(
        name = "KFMIOP",
        description = "KFMIOP",
        unit = "%",
        rows = 2,
        cols = 3,
        xAddress = 0x100,
        yAddress = 0x120,
        zAddress = 0x140,
        xUnit = "%",
        yUnit = "1/min",
    )
    private val drlDef = fakeTableDef(
        name = "KFLDRL",
        description = "KFLDRL",
        unit = "%",
        rows = 2,
        cols = 5,
        xAddress = 0x200,
        yAddress = 0x220,
        zAddress = 0x240,
        xUnit = "%",
        yUnit = "1/min",
    )
    private val imxDef = fakeTableDef(
        name = "KFLDIMX",
        description = "KFLDIMX",
        unit = "%",
        rows = 2,
        cols = 4,
        xAddress = 0x300,
        yAddress = 0x320,
        zAddress = 0x340,
        xUnit = "mbar",
        yUnit = "1/min",
    )

    private val iopStock = Map3d(load, rpm, arrayOf(arrayOf(30.0, 55.0, 80.0), arrayOf(32.0, 58.0, 84.0)))
    private val iopRaised = Map3d(load, rpm, arrayOf(arrayOf(30.0, 55.0, 80.0), arrayOf(34.0, 62.0, 90.0)))
    private val drl = Map3d(duty, rpm, arrayOf(arrayOf(20.0, 35.0, 50.0, 65.0, 80.0), arrayOf(22.0, 37.0, 52.0, 67.0, 82.0)))
    private val imx = Map3d(arrayOf(400.0, 700.0, 1000.0, 1300.0), rpm, Array(2) { arrayOf(20.0, 40.0, 60.0, 80.0) })

    private val risingBoost: EcuLogAdapter.ParsedLdrpidLogs = run {
        val rows = duty.zip(listOf(250.0, 500.0, 780.0, 1050.0, 1320.0)).flatMap { row -> List(12) { row } }
        EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = mapOf(
                Header.TIME_STAMP_COLUMN_HEADER to rows.indices.map { it * 0.1 },
                Header.RPM_COLUMN_HEADER to rows.map { 4000.0 },
                Header.THROTTLE_PLATE_ANGLE_HEADER to rows.map { 99.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to rows.map { it.first },
                Header.BAROMETRIC_PRESSURE_HEADER to rows.map { 1000.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to rows.map { 1000.0 + it.second },
                Header.REQUESTED_PRESSURE_HEADER to rows.map { 1000.0 + it.second },
            )
        )
    }

    @Test
    fun `confirming after discarding and recreating the same draft number and parent writes nothing`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "R1.bin").apply { writeBytes(ByteArray(2048)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(iopDef to iopStock, drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(iopDef, drlDef, imxDef),
                binFile = bin,
                mapSource = bin,
                xdfSource = File(tmp, "8D0907551M.xdf"),
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, iopDef to iopStock)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)

        val originalDraft = Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH)
        val recreatedDraft = originalDraft.copy(createdAt = Instant.EPOCH.plusMillis(1))
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(originalDraft))
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = risingBoost }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, session) = MxTKoin.openCarScope(koin.koin, context, "draft-created-at-probe")
            val torque = scope.get<TorqueTimingViewModel> { parametersOf(context) }
            val veModel = scope.get<VeModelViewModel> { parametersOf(context) }
            val boost = scope.get<LdrpidViewModel> { parametersOf(context) }
            boost.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log from Rev. 0", hasLogs = true)
            advanceUntilIdle()

            val band = SignalChainBand(session, torque, veModel, boost)
            val handoff = KfmiopHandoff(map = iopRaised, source = iopStock, keptRpm = emptyList(), maximum = 99.998, logs = "rev0:wot.csv")
            band.offer(kfmiop = handoff, offersVeModel = false, hasRows = true, asked = setOf(ChainStep.TORQUE, ChainStep.BOOST))

            band.requestWrite(writer.resolveWriteTarget())
            assertEquals(originalDraft, band.state.value.pending?.draft)
            assertEquals(handoff, torque.uiState.value.kfmiopState.handoff)

            // Same carId, revision number (1), parent (0), and file (R1.bin), recreated 1 ms later.
            writer.writeTarget = WriteTarget.ToDraft(recreatedDraft)
            band.confirmWrite()

            assertEquals(0L, writer.commitCount.value, "Confirmation for discarded Rev. 1 must not commit to recreated Rev. 1")
            assertEquals(
                "The draft changed while the question was open. Nothing was written.",
                band.state.value.refusal,
            )
            assertNull(band.state.value.outcome)
            assertNull(torque.uiState.value.kfmiopState.handoff, "Handed KFMIOP must be taken back when confirmation refuses")

            // Asking again binds to the recreated draft and commits once.
            band.requestWrite(writer.resolveWriteTarget())
            assertEquals(recreatedDraft, band.state.value.pending?.draft)
            band.confirmWrite()
            assertEquals(1L, writer.commitCount.value)
            assertTrue(band.state.value.outcome is BinWriteOutcome.Success)

            boost.close()
            scope.close()
        } finally {
            koin.close()
        }
    }
}
