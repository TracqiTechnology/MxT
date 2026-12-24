package di

import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.Revision
import ui.screens.plotter.PlotMode
import domain.port.ProjectWorkspaceState
import domain.port.SimulationLogRef
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.intaketemp.IntakeTempViewModel
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plsol.PlsolViewModel
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/** A car with a stock R0, a 5120 R1 and a draft: every tool reads each BIN and each log in its own mode. */
class Hack5120PerRevisionViewModelTest {

    private fun file(dir: File, name: String) = File(dir, name).apply { writeText(name) }

    private fun workspaceState(dir: File, open: File, draftIs5120: Boolean = false) = ProjectWorkspaceState(
        openCarId = "s4", openCarFamily = EcuPlatform.ME7, openCarHack5120 = draftIs5120, binFile = open,
        revisions = listOf(
            WorkspaceRevisionBin(1, "Converted", onTheCar = false, file = file(dir, "R1.bin"), hack5120 = true),
            WorkspaceRevisionBin(0, "Stock", onTheCar = false, file = file(dir, "R0.bin"), hack5120 = false),
        ),
        openDraft = WorkspaceOpenDraft(2, parent = 1, binFile = file(dir, "draft.bin"), hack5120 = draftIs5120),
    )

    private fun TestScope.inScope(
        workspace: FakeProjectWorkspaceRepository, calibration: FakeCalibrationRepository = FakeCalibrationRepository(),
        simulator: FakeSimulationGateway = FakeSimulationGateway(), plotter: FakeLogPlotterRepository = FakeLogPlotterRepository(),
        logs: FakeLogSessionRepository = FakeLogSessionRepository(), context: CarContext = CarContext.forPlatform(EcuPlatform.ME7),
        test: Scope.(CarContext) -> Unit,
    ) {
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(StandardTestDispatcher(testScheduler)), calibration, workspace = workspace,
                    simulator = simulator, plotter = plotter, logsFactory = { logs },
                )
            )
        )
        try {
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "per-revision")
            scope.test(context)
            scope.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `the simulator is given each BIN's and each log's own mode, and runs again when one changes`(@TempDir dir: File) = runTest {
        val draft = File(dir, "draft.bin")
        val workspace = FakeProjectWorkspaceRepository(workspaceState(dir, draft))
        val gateway = FakeSimulationGateway()
        val calibration = FakeCalibrationRepository().apply { updateState { it.copy(binFile = draft, mapSource = draft) } }
        inScope(workspace, calibration, gateway) { context ->
            val vm = get<SimulatorViewModel> { parametersOf(context) }
            fun log(revision: Int) = SimulationLogRef("log-$revision", "sha-$revision", revision, file(dir, "r$revision.csv"))
            vm.onToolLogsChanged(SimulatorToolLogsInput(0, customised = true, listOf(log(0), log(1)), mapOf(0 to listOf(log(0)), 1 to listOf(log(1)))))
            advanceUntilIdle()
            val run = gateway.requests.last()
            assertEquals("rev-1" to true, run.baseChoice!!.let { it.id to it.hack5120 })
            assertEquals("draft-2" to false, run.candidateChoice!!.let { it.id to it.hack5120 })
            assertEquals(listOf(false, true), run.effectiveLogs.map { it.hack5120 })
            assertEquals(mapOf(0 to listOf(false), 1 to listOf(true)), run.sameEcuLogsByRevision.mapValues { (_, logs) -> logs.map { it.hack5120 } })

            vm.onToolLogsChanged(SimulatorToolLogsInput(0, customised = true, listOf(log(0)), mapOf(0 to listOf(log(0)))))
            advanceUntilIdle()
            workspace.updateState { s -> s.copy(revisions = s.revisions.map { it.copy(hack5120 = false) }) }
            advanceUntilIdle()
            assertEquals(false, gateway.requests.last().baseChoice!!.hack5120)
            vm.close()
        }
    }

    @Test
    fun `the plotter reads each log in the mode of its revision, on its own and in a set`(@TempDir dir: File) = runTest {
        fun revision(n: Int, hack5120: Boolean) = Revision(n, "r$n", null, "R$n.bin", "r$n.bin", createdAt = "2026-12-01T00:00:00Z", hack5120 = hack5120)
        fun car(id: String, open: Boolean, vararg revisions: Revision) =
            Car(id, "shop", id, EcuPlatform.ME7, createdAt = "2026-12-01T00:00:00Z", revisions = revisions.toList(), hack5120 = open)
        fun log(car: String, n: Int, name: String) = StoredLog(
            car, n, file(dir, name), LogOrigin.IMPORTED, name, "2026-12-01T00:00:00Z", "sha-$name", LogFacts(kind = LogKind.ME7LOGGER_CSV)
        )
        val s4 = car("s4", open = true, revision(0, false), revision(1, true))
        val other = car("other", open = false, revision(0, true), revision(1, false))
        val plotter = FakeLogPlotterRepository().apply {
            cars += listOf(s4, other)
            carLogs["s4"] = mutableMapOf(-1 to listOf(log("s4", -1, "none.csv")), 0 to listOf(log("s4", 0, "r0.csv")), 1 to listOf(log("s4", 1, "r1.csv")))
            carLogs["other"] = mutableMapOf(0 to listOf(log("other", 0, "o0.csv")), 1 to listOf(log("other", 1, "o1.csv")))
        }
        inScope(FakeProjectWorkspaceRepository(), plotter = plotter, context = CarContext.forCar(s4)) { context ->
            val vm = get<LogPlotterViewModel> { parametersOf(context) }
            vm.bindCar(s4)
            vm.selectAllLogs()
            advanceUntilIdle()
            val own = mapOf("none.csv" to true, "r0.csv" to false, "r1.csv" to true)
            assertEquals(own, plotter.readAs5120.toMap(), "a log of no revision follows the open BIN")

            plotter.readAs5120.clear()
            val r0On = s4.copy(revisions = s4.revisions.map { it.copy(hack5120 = true) })
            vm.bindCar(r0On)
            advanceUntilIdle()
            assertEquals(true, plotter.readAs5120["r0.csv"], "read again when its revision's mode changes")
            vm.bindCar(s4)
            // Of the single logs only R1's stays, so what reads R0's from here on is the set.
            vm.clearAllLogs()
            vm.toggleLog(vm.uiState.value.allCarLogs.single { it.file.name == "r1.csv" }.id)
            advanceUntilIdle()

            plotter.readAs5120.clear()
            vm.selectPlotMode(PlotMode.AGGREGATE_SETS)
            vm.updateCohort(vm.uiState.value.cohorts.first().copy(revisions = setOf(0, 1), otherCarIds = setOf("other")))
            advanceUntilIdle()
            assertEquals(own - "none.csv" + mapOf("o0.csv" to true, "o1.csv" to false), plotter.readAs5120.toMap())

            plotter.readAs5120.clear()
            vm.bindCar(r0On)
            advanceUntilIdle()
            assertEquals(true, plotter.readAs5120["r0.csv"], "and so is the set")
            vm.close()
        }
    }

    @Test
    fun `PLSOL and intake temperature read a log in the mode of its revision`(@TempDir dir: File) = runTest {
        val (r0, r1) = file(dir, "r0.csv") to file(dir, "r1.csv")
        val workspace = FakeProjectWorkspaceRepository(workspaceState(dir, File(dir, "draft.bin"), draftIs5120 = true)).apply { logs5120 += mapOf(r0 to false, r1 to true) }
        val logs = FakeLogSessionRepository()
        val bin = file(dir, "open.bin")
        val table = fakeTableDef(name = "KFURL", unit = "%/hPa", rows = 2, cols = 2)
        val calibration = FakeCalibrationRepository().apply {
            updateState {
                it.copy(
                    tables = listOf(table to domain.math.map.Map3d(arrayOf(0.0, 1.0), arrayOf(0.0, 1.0), Array(2) { Array(2) { 0.1 } })),
                    tableDefinitions = listOf(table), binFile = bin, mapSource = bin,
                )
            }
        }
        inScope(workspace, calibration, logs = logs) { context ->
            val plsol = get<PlsolViewModel> { parametersOf(context) }
            plsol.loadLogFiles(listOf(r0, r1), "Rev. 0 and Rev. 1")
            advanceUntilIdle()
            assertEquals(mapOf(r0 to false, r1 to true), logs.plsolReadAs5120)
            plsol.close()

            val intake = get<IntakeTempViewModel> { parametersOf(context) }
            intake.onToolLogsChanged(listOf(r0, r1))
            advanceUntilIdle()
            assertEquals(mapOf(r0 to false, r1 to true), logs.intakeTempReadAs5120)
            intake.close()
        }
    }

    @Test
    fun `Setup names the BIN the setting is for`(@TempDir dir: File) = runTest {
        val state = workspaceState(dir, File(dir, "draft.bin"))
        val workspace = FakeProjectWorkspaceRepository(state)
        inScope(workspace) { context ->
            val vm = get<ConfigurationViewModel> { parametersOf(context) }
            fun shown(open: File): String? {
                workspace.setState(state.copy(binFile = open))
                advanceUntilIdle()
                return vm.uiState.value.hack5120Bin
            }
            advanceUntilIdle()
            assertEquals("draft Rev. 2", vm.uiState.value.hack5120Bin)
            assertEquals("Rev. 1", shown(File(dir, "R1.bin")))
            assertEquals("mine.bin", shown(file(dir, "mine.bin")))
            workspace.openedAs = 0
            assertEquals("Rev. 0 (stock.bin)", shown(file(dir, "stock.bin")), "the user's own file, which R0 is a copy of")
            workspace.openedAs = null
            assertEquals(null, shown(File("")))
            vm.close()
        }
    }

    /** KFURL at twice a stock BIN's 0.106 %/hPa: the BIN stores half the pressure. */
    @Test
    fun `a BIN that looks converted only prompts`(@TempDir dir: File) = runTest {
        val kfurl = fakeTableDef(name = "KFURL", unit = "%/hPa", rows = 2, cols = 2)
        val open = file(dir, "R0.bin")
        val calibration = FakeCalibrationRepository().apply {
            updateState {
                it.copy(
                    tables = listOf(kfurl to domain.math.map.Map3d(arrayOf(0.0, 1.0), arrayOf(0.0, 1.0), Array(2) { Array(2) { 0.212 } })),
                    tableDefinitions = listOf(kfurl), binFile = open, mapSource = open,
                )
            }
        }
        val workspace = FakeProjectWorkspaceRepository(workspaceState(dir, open))
        inScope(workspace, calibration) { context ->
            val vm = get<ConfigurationViewModel> { parametersOf(context) }
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.hack5120Hint)
            assertFalse(vm.uiState.value.hack5120Enabled)
            assertFalse(workspace.state.value.openCarHack5120)
            vm.close()
        }
    }
}
