package replay

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.project.CarContext
import data.writer.SharedAxisWriteRefusedException
import di.FakeCalibrationExportGateway
import di.FakeLogPlotterRepository
import di.FakeLogSessionRepository
import di.FakeLoggerGateway
import di.FakeSharedAxisWorkspace
import di.FakeSimulationGateway
import di.SwingDispatcherProvider
import domain.math.map.Map3d
import domain.session.CarSession
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Maps whose load axis MxT had to find in the file ([Kfzw16BitOnly]), in the app. */
class FoundAxisReplayTest : ReplayTestBase() {

    private val folder = Files.createTempDirectory("mxt-found-axis").toFile()

    @AfterTest
    fun removeFolder() {
        folder.deleteRecursively()
    }

    private fun stockWithout8BitKfzw(): LoadedTune = loadTune(
        EcuPlatform.ME7, Kfzw16BitOnly.copyTo(File(folder, "16bit.xdf")), ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin"),
        "/profiles/MBox.mxtprofile.json", xdfReady = { it.isNotEmpty() }, mapsReady = { it.isNotEmpty() }
    )

    @Test
    fun `a load axis edit of one ignition map asks to take every map on that axis along`() {
        val tune = stockWithout8BitKfzw()
        val (definition, kfzw) = tune.findMap("KFZW")!!
        assertEquals(0x100FF, definition.xAxis!!.address, "premise: MxT found KFZW's loads")
        val before = tune.binFile.readBytes()
        val refusal = assertFailsWith<SharedAxisWriteRefusedException> {
            val edited = Map3d(kfzw.xAxis.copyOf().also { it[11] = 180.0 }, kfzw.yAxis, kfzw.zAxis)
            tune.fixture.binWriter.writeBatchToFile(tune.binFile, listOf(definition to edited))
        }
        assertEquals(setOf("KFZW2", "KFZWMS", "KFDZK", "KFSWKFZK"), refusal.missing.map { it.tableName }.toSet())
        assertContentEquals(before, tune.binFile.readBytes())
    }
    /** The BIN with the 16-bit code patch has the loads at 0x10032 (416 768 1152 ... x 0.0234 %), and its code reads them there. */
    @Test
    fun `the simulator reads another file's ignition on that file's own loads`() {
        val tune = stockWithout8BitKfzw()
        val simulator = FakeSimulationGateway()
        val session = CarSession(
            context = CarContext.forCar(tune.fixture.openCar!!), calibration = tune.fixture.calibration, binWriter = tune.fixture.binWriter,
            settings = tune.fixture.settings, logs = FakeLogSessionRepository(), sharedAxes = FakeSharedAxisWorkspace(),
            workspace = tune.fixture.workspace, simulator = simulator, plotter = FakeLogPlotterRepository(),
            loggerGateway = FakeLoggerGateway(), exporter = FakeCalibrationExportGateway(), dispatchers = SwingDispatcherProvider
        )
        val page = SimulatorViewModel(session)
        try {
            page.onToolLogsChanged(SimulatorToolLogsInput(reloads = 1, customised = true, selectedLogs = emptyList(), sameEcuLogsByRevision = emptyMap()))
            val deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS
            while (simulator.requests.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            val patched = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
            val read = BinParser.parseToList(patched.inputStream(), simulator.requests.last().activeDefinitions)
            for (map in listOf("KFZW", "KFZW2")) {
                assertEquals(setOf(0x10032), read.filter { it.first.tableName == map }.map { it.first.xAxis!!.address }.toSet(), map)
            }
        } finally {
            page.close()
            session.close()
        }
    }
}
