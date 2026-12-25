package ui.screens.vemodel

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private typealias Table = Pair<TableDefinition, Map3d>

/** What VE Model takes from the open file, and what it offers to write, on the 551M's maps. */
@OptIn(ExperimentalCoroutinesApi::class)
class VeModelViewModelTest {

    @Test
    fun `after another BIN is opened the file's line and values are the new file's`(@TempDir tmp: File) = model(tmp) {
        val first = state()
        open(tables.scaled("KFURL", 1.3), File(tmp, "B.bin"))
        val second = state()

        val before = first.kfurlOriginal!!.zAxis[0][4]
        assertEquals(before * 1.3, second.kfurlOriginal!!.zAxis[0][4], 1e-9)
        val ratio = second.loadCurve!!.inFileLine.last().second / first.loadCurve!!.inFileLine.last().second
        assertEquals(1.3, ratio, 0.03, "the line 'in the file' is drawn from the new file's KFURL")
    }

    /** #324: the saved PLSOL KFURL survives Open Bin, so it must never stand in for the file's. */
    @Test
    fun `a file whose KFURL holds nothing gives the reason, no fit and no line`(@TempDir tmp: File) = model(tmp) {
        open(tables.scaled("KFURL", 0.0), File(tmp, "B.bin"))
        val state = state()

        assertEquals("KFURL holds no value in this file", state.kfurlRefusal)
        assertEquals("KFURL holds no value in this file", state.writeBandReason)
        assertNull(state.kfurlCalculated)
        assertNull(state.kfprgCalculated)
        assertNull(state.kfpbrkCalculated)
        assertTrue(state.loadCurve!!.inFileLine.isEmpty() && state.loadCurve!!.fittedLine.isEmpty())
        assertTrue(state.loadCurve!!.measuredPoints.isNotEmpty(), "the samples are still drawn")
        assertTrue(state.writeBatch.isEmpty())
    }

    @Test
    fun `KFURL defined twice puts no line on the chart`(@TempDir tmp: File) = model(tmp, bothKfurl = true) {
        calibration.assignSlot(CalibrationMapSlot.KFURL, null)
        val state = state()

        assertEquals(VeModelViewModel.KFURL_TWICE_REASON, state.writeBandReason)
        assertTrue(state.loadCurve!!.inFileLine.isEmpty() && state.loadCurve!!.fittedLine.isEmpty())
    }

    @Test
    fun `a missing KFPBRK has its own reason`(@TempDir tmp: File) = model(tmp) {
        calibration.assignSlot(CalibrationMapSlot.KFPBRK, null)
        assertEquals("KFPBRK is not in this definition", state().kfpbrkRefusal)
        assertNull(state().kfurlRefusal)

        open(tables.scaled("KFURL", 0.0), File(tmp, "B.bin"))
        calibration.assignSlot(CalibrationMapSlot.KFPBRK, null)
        assertEquals("KFPBRK is not in this definition", state().kfpbrkRefusal)
    }

    /**
     * The file's second cam row stands 299 hPa below its first, and the fit for the first is under 299 hPa, so that
     * row would be below 0. KFPRG is refused and the other maps are still offered.
     */
    @Test
    fun `a KFPRG cam row that would be below 0 hPa keeps KFPRG out of the batch`(@TempDir tmp: File) =
        model(tmp, engineKfprg = 0.0) {
            val camRows = tables.map { (def, map) ->
                if (def.tableName != "KFPRG") def to map else def to Map3d(
                    map.xAxis, map.yAxis,
                    Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { if (r == 0) 300.0 else if (r == 1) 1.0 else 0.0 } }
                )
            }
            open(camRows, File(tmp, "B.bin"))
            val state = state()

            assertTrue("below 0 hPa" in state.kfprgRefusal.orEmpty(), "refusal: ${state.kfprgRefusal}")
            assertNull(state.kfprgCalculated)
            val names = state.writeBatch.map { it.first }
            assertTrue("KFURL" in names && "KFPRG" !in names, "batch: $names")
        }

    // ── harness ───────────────────────────────────────────────────────────

    private class Model(
        val vm: VeModelViewModel,
        val calibration: FakeCalibrationRepository,
        val tables: List<Table>,
        private val dispatcher: kotlinx.coroutines.test.TestDispatcher
    ) {
        fun state(): VeModelUiState {
            dispatcher.scheduler.advanceUntilIdle()
            return vm.uiState.value
        }

        /** Opens [file] holding [newTables], with the car's setup naming the same maps in them. */
        fun open(newTables: List<Table>, file: File) {
            calibration.state.value.binFile!!.copyTo(file)
            assignMaps(calibration, newTables)
            calibration.updateState { it.copy(tables = newTables, binFile = file, mapSource = file) }
        }
    }

    private fun List<Table>.scaled(name: String, factor: Double): List<Table> = map { (def, map) ->
        if (def.tableName != name) def to map else def to Map3d(
            map.xAxis, map.yAxis, Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { map.zAxis[r][it] * factor } }
        )
    }

    private fun model(tmp: File, engineKfprg: Double = 70.0, bothKfurl: Boolean = false, test: Model.() -> Unit) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(tmp, "A.bin"))
        val defs = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it) }.second
        // The file lists KFURL and KFPRG twice: the plain ones are what a stock sensor's car has set up.
        val used = defs.filter {
            it.tableName in setOf("KFURL", "KFPRG", "KFPBRK") && "1/2 value" !in it.tableDescription &&
                ("2x value" !in it.tableDescription || bothKfurl)
        }
        val tables = bin.inputStream().use { BinParser.parseToList(it, used) }
        val calibration = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = used, binFile = bin, mapSource = bin)
        )
        assignMaps(calibration, tables)

        val logs = FakeLogSessionRepository().apply { nextAlphaNLogs = pull(engineKfprg) }
        val dispatcher = StandardTestDispatcher()
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(dispatcher), calibration, FakeBinWriteGateway(), FakeCarSettingsRepository(),
                    logsFactory = { logs }
                )
            )
        )
        val car = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, car, "vemodel-vm")
        val vm = scope.get<VeModelViewModel> { parametersOf(car) }
        try {
            vm.onToolLogsChanged("sig", listOf(File(tmp, "pull.csv")), "1 log", hasLogs = true)
            val model = Model(vm, calibration, tables, dispatcher)
            assertNotNull(model.state().loadCurve, "the logs are read")
            model.test()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    /** 120 full-throttle samples of an engine with KFURL 0.105 and [kfprg], from 1000 to 6000 rpm and 1000 to 2000 hPa. */
    private fun pull(kfprg: Double): Map<Header, List<Double>> {
        val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334
        val rows = 0 until 120
        val pressures = rows.map { 1000.0 + 1000.0 * (it * 7 % 120) / 119 }
        return mapOf(
            Header.RPM_COLUMN_HEADER to rows.map { 1000.0 + 5000.0 * it / 119 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to rows.map { 90.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to pressures,
            Header.BAROMETRIC_PRESSURE_HEADER to rows.map { 1013.0 },
            Header.ENGINE_LOAD_HEADER to pressures.map { (it * 1.016 - kfprg) * 0.105 * ftbr },
            Header.INTAKE_TEMPERATURE_HEADER to rows.map { 20.0 },
        )
    }

    private companion object {
        fun assignMaps(calibration: FakeCalibrationRepository, tables: List<Pair<TableDefinition, Map3d>>) {
            for (slot in listOf(CalibrationMapSlot.KFURL, CalibrationMapSlot.KFPRG, CalibrationMapSlot.KFPBRK)) {
                calibration.assignSlot(slot, tables.first { it.first.tableName == slot.name })
            }
        }
    }
}
