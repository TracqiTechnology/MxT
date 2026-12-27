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
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.ldrpid.LDRPID_NOTHING_TO_WRITE
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.vemodel.VeModelViewModel
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/** What Signal Chain's write band says of a step whose own page has nothing to write. */
@OptIn(ExperimentalCoroutinesApi::class)
class SignalChainBandTest {

    private val rpm = arrayOf(3000.0, 4000.0)
    private val duty = arrayOf(20.0, 35.0, 50.0, 65.0, 80.0)
    private val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 2, cols = 5, xUnit = "%", yUnit = "1/min")
    private val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 2, cols = 4, xUnit = "mbar", yUnit = "1/min")
    private val drl = Map3d(duty, rpm, arrayOf(arrayOf(20.0, 35.0, 50.0, 65.0, 80.0), arrayOf(22.0, 37.0, 52.0, 67.0, 82.0)))
    private val imx = Map3d(arrayOf(400.0, 700.0, 1000.0, 1300.0), rpm, Array(2) { arrayOf(20.0, 40.0, 60.0, 80.0) })

    /** Boost falls as duty rises: Boost Control cannot linearize these rows and proposes nothing. */
    private val unusable: EcuLogAdapter.ParsedLdrpidLogs = run {
        val rows = duty.zip(listOf(1200.0, 1100.0, 1000.0, 800.0, 400.0)).flatMap { row -> List(12) { row } }
        EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = mapOf(
                Header.TIME_STAMP_COLUMN_HEADER to rows.indices.map { it * 0.1 },
                Header.RPM_COLUMN_HEADER to rows.map { 4000.0 },
                Header.THROTTLE_PLATE_ANGLE_HEADER to rows.map { 99.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to rows.map { it.first },
                Header.BAROMETRIC_PRESSURE_HEADER to rows.map { 1000.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to rows.map { 1000.0 + it.second },
                Header.REQUESTED_PRESSURE_HEADER to rows.map { 1000.0 + it.second }
            )
        )
    }

    @Test
    fun `a step the chain asks for keeps an unticked row with its page's reason when the page has nothing to write`(
        @TempDir tmp: File
    ) = runTest {
        band(tmp) { band ->
            band.offer(kfmiop = null, offersVeModel = false, hasRows = true, asked = setOf(ChainStep.BOOST))

            val row = band.state.value.steps.single()
            assertEquals(ChainStep.BOOST, row.step)
            assertEquals(LDRPID_NOTHING_TO_WRITE, row.reason)
            assertEquals(emptyList(), row.maps)
            assertEquals(false, row.writable)
            assertEquals(emptyList(), band.state.value.names, "nothing to write")
        }
    }

    @Test
    fun `a step the chain finds OK shows no row when its page has nothing to write`(@TempDir tmp: File) = runTest {
        band(tmp) { band ->
            band.offer(kfmiop = null, offersVeModel = false, hasRows = true, asked = emptySet())
            assertEquals(emptyList(), band.state.value.steps)
        }
    }

    @Test
    fun `without WOT rows no step shows a row`(@TempDir tmp: File) = runTest {
        band(tmp) { band ->
            band.offer(kfmiop = null, offersVeModel = false, hasRows = false, asked = setOf(ChainStep.BOOST))
            assertEquals(emptyList(), band.state.value.steps)
        }
    }

    private fun TestScope.band(tmp: File, test: TestScope.(SignalChainBand) -> Unit) {
        val bin = File(tmp, "8D0907551M.bin").apply { writeBytes(ByteArray(64)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(drlDef, imxDef),
                binFile = bin,
                mapSource = bin,
                xdfSource = File(tmp, "8D0907551M.xdf")
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = unusable }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, session) = MxTKoin.openCarScope(koin.koin, context, "signal-chain-band")
            val boost = scope.get<LdrpidViewModel> { parametersOf(context) }
            boost.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log from Rev. 0", hasLogs = true)
            advanceUntilIdle()
            test(
                SignalChainBand(
                    session, scope.get<TorqueTimingViewModel> { parametersOf(context) },
                    scope.get<VeModelViewModel> { parametersOf(context) }, boost
                )
            )
            boost.close()
            scope.close()
        } finally {
            koin.close()
        }
    }
}
