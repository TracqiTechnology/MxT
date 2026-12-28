package ui.screens.fueltrim

import data.contract.Med17LogFileContract.Header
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
import domain.port.FuelTrimLogOutcome
import kotlinx.coroutines.Dispatchers
import org.koin.core.parameter.parametersOf
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which rk_w axes of a draft Fuel Trim carries the logged revision's factors onto, and which it refuses. */
class FuelTrimCarriedBaseTest {

    private val table = fakeTableDef("Rel fuel mass fac inj type corr HO1 Gasoline 0", "rk_w", "factor", rows = 2, cols = 3)
    private val rpm = arrayOf(1500.0, 3500.0)

    /** Factors that rise by 20 for every 20 % of load; the draft under test holds them on [load]. */
    private fun map(load: Array<Double>, columns: Int = load.size) =
        Map3d(load, rpm, Array(rpm.size) { Array(columns) { 100.0 + 20.0 * it } })

    private val base = map(arrayOf(20.0, 40.0, 60.0))
    private val refusal = "The draft's rk_w axes differ from Rev. 0's, so a correction cannot be carried across."

    private fun open(draft: Map3d, test: (FuelTrimViewModel, FakeBinWriteGateway) -> Unit) {
        val folder = Files.createTempDirectory("mxt-carried").toFile()
        val draftBin = File(folder, "R1.bin").apply { writeBytes(ByteArray(16)) }
        val baseBin = File(folder, "R0.bin").apply { writeBytes(ByteArray(16)) }
        val calibration = FakeCalibrationRepository(
            CalibrationState(
                binFile = draftBin,
                mapSource = draftBin,
                tables = listOf(table to draft),
                tableDefinitions = listOf(table),
            )
        ).apply {
            assignSlot(CalibrationMapSlot.RKW, table to draft)
            revisionBins["car" to 0] = baseBin
            binTables[baseBin] = listOf(table to base)
        }
        val target = WriteTarget.ToDraft(Draft("car", 1, 0, draftBin, Instant.EPOCH))
        val writer = FakeBinWriteGateway(target)
        val logged = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.1),
            Header.RPM_COLUMN_HEADER to listOf(2500.0, 2500.0),
            Header.ENGINE_LOAD_HEADER to listOf(30.0, 50.0),
            Header.STFT_COLUMN_HEADER to listOf(1.0, 1.0),
            Header.LTFT_COLUMN_HEADER to listOf(1.0, 1.0),
        )
        val logs = FakeLogSessionRepository().apply { nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(logged, 1, emptyList()) }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
                    calibration = calibration,
                    binWriter = writer,
                    logsFactory = { logs },
                )
            )
        )
        val car = CarContext.forPlatform(EcuPlatform.MED17)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, car, "fuel-trim-carried")
        val viewModel = scope.get<FuelTrimViewModel> { parametersOf(car) }
        try {
            viewModel.syncToolContext(
                carId = "car", logSignature = "run", logFiles = listOf(File("run.csv")), logRevisions = setOf(0),
                hasLogs = true, writeTarget = target,
            )
            test(viewModel, writer)
        } finally {
            viewModel.close()
            koinApp.close()
        }
    }

    private fun assertRefused(draft: Map3d) = open(draft) { viewModel, writer ->
        val state = viewModel.uiState.value
        assertEquals(refusal, state.baseProblem)
        assertNull(state.gridData)
        assertTrue(!state.canWrite)

        viewModel.executeBulkApply()

        assertTrue(writer.writtenBatches.isEmpty(), "nothing is written")
    }

    @Test
    fun `another load axis with as many breakpoints carries the factors onto it`() =
        open(map(arrayOf(20.0, 50.0, 80.0))) { viewModel, _ ->
            val state = viewModel.uiState.value
            assertNull(state.baseProblem)
            val grid = state.gridData!!
            assertContentEquals(arrayOf(20.0, 50.0, 80.0), grid.load)
            // Halfway between 40 % and 60 %; past the old top the last two go on: 140 + (140 - 120) / (60 - 40) * (80 - 60) = 160.
            grid.parent.forEach { assertContentEquals(arrayOf(100.0, 130.0, 160.0), it) }
            assertContentEquals(doubleArrayOf(20.0, 50.0, 80.0), state.diagnosticResult!!.loadBins)
        }

    @Test
    fun `another number of breakpoints is refused`() = assertRefused(map(arrayOf(20.0, 40.0)))

    @Test
    fun `a load axis that cannot be read is refused`() = assertRefused(map(emptyArray(), columns = 3))

    @Test
    fun `a load axis that does not rise is refused`() = assertRefused(map(arrayOf(20.0, 20.0, 20.0)))
}
