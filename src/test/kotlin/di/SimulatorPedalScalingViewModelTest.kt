package di

import data.adapter.PlantSimulationGateway
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.project.CarContext
import domain.math.map.Map3d
import domain.model.simulator.checks.CheckId
import domain.model.simulator.checks.ConditionChecks
import domain.model.simulator.checks.ConditionChecksGateway
import domain.model.simulator.checks.Me7TorqueMonitorCheck
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.plant.Stock551m
import domain.model.simulator.plant.TestTurbo
import domain.port.ProjectWorkspaceState
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import domain.port.WorkspaceRevisionBin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.simulator.ChecksState
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SimulatorPedalScalingViewModelTest {

    private class CountingGateway(private val delegate: PlantSimulationGateway) : ConditionChecksGateway {
        val comparisons = AtomicInteger(0)
        val checks = AtomicInteger(0)

        override fun runComparison(request: SimulationRunRequest): BinComparisonResult {
            comparisons.incrementAndGet()
            return delegate.runComparison(request)
        }

        override fun heldOutAccuracy(request: SimulationRunRequest): HeldOutAccuracy? =
            delegate.heldOutAccuracy(request)

        override fun runChecks(
            request: SimulationRunRequest,
            gears: List<Int>,
            isActive: () -> Boolean
        ): ConditionChecks? {
            checks.incrementAndGet()
            return delegate.runChecks(request, listOf(3), isActive)
        }
    }

    private fun TestScope.withSimulator(tmp: File, block: (SimulatorViewModel, CountingGateway) -> Unit) {
        val binFile = File(tmp, "r1.bin").apply { Stock551m.bin.copyTo(this, overwrite = true) }
        val rpm = arrayOf(1000.0, 7500.0)
        val sensorVolts = arrayOf(1.0, 2.0, 3.0)
        val load = arrayOf(0.0, 170.0, 190.0, 250.0)
        val pedalPct = arrayOf(0.0, 50.0, 100.0)
        val baseDef = Stock551m.definitions.first { it.tableName == "KFMI_UM" }
        fun table(name: String, y: Array<Double>, vararg values: Double) =
            baseDef.copy(tableName = name) to Map3d(rpm, y, Array(values.size) { arrayOf(values[it], values[it]) })

        val replaced = setOf("KFMI_UM", "KFMPED_UM", "KFMDZOF_UM", "KFZW_UM", "KLETAZW_UM", "MVER_T_UM")
        val stockTables = binFile.inputStream().use { BinParser.parseToList(it, Stock551m.definitions) }
        val tables = stockTables.filterNot { it.first.tableName.trim().uppercase(Locale.ROOT) in replaced } + listOf(
            table("KFMI_UM", load, 0.0, 0.0, 90.0, 90.0),
            table("KFMPED_UM", sensorVolts, 60.0, 60.0, 90.0),
            table("KFMDZOF_UM", pedalPct, 0.0, 0.0, 0.0),
            table("KFZW_UM", load, 20.0, 20.0, 20.0, 20.0),
            baseDef.copy(tableName = "KLETAZW_UM") to Map3d(arrayOf(0.0, 40.0), arrayOf(0.0), arrayOf(arrayOf(1.0, 1.0))),
            baseDef.copy(tableName = "MVER_T_UM", zAxis = baseDef.zAxis.copy(unit = "s")) to
                Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.0)))
        )

        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = "car",
                openCarFamily = EcuPlatform.ME7,
                binFile = binFile,
                revisions = listOf(
                    WorkspaceRevisionBin(number = 1, name = "R1", onTheCar = true, file = binFile, hasOpenDefinition = true)
                )
            )
        )
        val calibration = FakeCalibrationRepository().apply {
            updateState {
                it.copy(
                    binFile = binFile,
                    mapSource = binFile,
                    tableDefinitions = Stock551m.definitions,
                    tables = tables
                )
            }
        }
        val gateway = CountingGateway(PlantSimulationGateway())
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    calibration = calibration,
                    workspace = workspace,
                    simulator = gateway
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "pedal-scaling")
            val vm = scope.get<SimulatorViewModel> { parametersOf(ctx) }
            block(vm, gateway)
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `with hand-picked logs, a newly listed pedal log starts one rerun and supplies pedal scaling, and repeating the same list starts no run`(
        @TempDir tmp: File
    ) = runTest {
        val turbo = TestTurbo()
        val pickedFile = TestTurbo.me7Csv(File(tmp, "picked_wot.csv"), turbo.pull(duty = 40.0).samples)
        val pickedLog = SimulationLogRef("picked", "sha-picked", 1, pickedFile, kind = LogKind.ME7LOGGER_CSV)

        // Steady part-pedal samples on upwg1_w = 1.0 + 0.01 * wped_w (0 % = 1.0 V, 100 % = 2.0 V).
        val pedalFile = File(tmp, "pedal_log.csv").apply {
            val lines = buildList {
                add("TimeStamp,wped_w,upwg1_w")
                var t = 0.0
                for (pedal in listOf(20.0, 80.0)) {
                    val volts = 1.0 + 0.01 * pedal
                    repeat(20) {
                        add(String.format(Locale.ROOT, "%.3f,%.1f,%.4f", t, pedal, volts))
                        t += 0.05
                    }
                }
            }
            writeText(lines.joinToString("\n"))
        }
        val pedalLog = SimulationLogRef("pedal", "sha-pedal", 0, pedalFile, kind = LogKind.ME7LOGGER_CSV)

        withSimulator(tmp) { vm, gateway ->
            // Initial run with one hand-picked WOT log only: pedal scaling is missing.
            vm.onToolLogsChanged(
                SimulatorToolLogsInput(
                    reloads = 0,
                    customised = true,
                    selectedLogs = listOf(pickedLog),
                    sameEcuLogsByRevision = mapOf(1 to listOf(pickedLog))
                )
            )
            advanceUntilIdle()
            assertEquals(1, gateway.comparisons.get())
            assertEquals(1, gateway.checks.get())
            val firstChecks = assertIs<ChecksState.Done>(vm.uiState.value.checks).checks
            val firstMonitor = firstChecks.results.single { it.id == CheckId.TORQUE_MONITOR }
            assertTrue(Me7TorqueMonitorCheck.MISSING_PEDAL_SCALING in firstMonitor.missing)

            // (1) A newly listed log holding wped_w and upwg1_w starts exactly one more run and supplies the scaling.
            val withPedalInput = SimulatorToolLogsInput(
                reloads = 0,
                customised = true,
                selectedLogs = listOf(pickedLog),
                sameEcuLogsByRevision = mapOf(0 to listOf(pedalLog), 1 to listOf(pickedLog))
            )
            vm.onToolLogsChanged(withPedalInput)
            advanceUntilIdle()
            assertEquals(2, gateway.comparisons.get(), "newly listed pedal log must start exactly one more run")
            assertEquals(2, gateway.checks.get(), "newly listed pedal log must rerun checks once")
            val updatedChecks = assertIs<ChecksState.Done>(vm.uiState.value.checks).checks
            val updatedMonitor = updatedChecks.results.single { it.id == CheckId.TORQUE_MONITOR }
            assertFalse(Me7TorqueMonitorCheck.MISSING_PEDAL_SCALING in updatedMonitor.missing)
            assertEquals(30.0, updatedMonitor.worstValue, 1e-6)

            // (2) Sending the same list again starts no run.
            vm.onToolLogsChanged(
                SimulatorToolLogsInput(
                    reloads = 0,
                    customised = true,
                    selectedLogs = listOf(pickedLog),
                    sameEcuLogsByRevision = mapOf(0 to listOf(pedalLog), 1 to listOf(pickedLog))
                )
            )
            advanceUntilIdle()
            assertEquals(2, gateway.comparisons.get(), "repeating the same list must not start another run")
            assertEquals(2, gateway.checks.get(), "repeating the same list must not rerun checks")

            // (3) Adding a wideband log in a revision with no other log starts no run when logs are picked by hand.
            val widebandLog = SimulationLogRef("wb-2", "sha-wb-2", 2, File(tmp, "wb2.csv"), kind = LogKind.WIDEBAND_CSV)
            vm.onToolLogsChanged(
                SimulatorToolLogsInput(
                    reloads = 0,
                    customised = true,
                    selectedLogs = listOf(pickedLog),
                    sameEcuLogsByRevision = mapOf(0 to listOf(pedalLog), 1 to listOf(pickedLog), 2 to listOf(widebandLog))
                )
            )
            advanceUntilIdle()
            assertEquals(2, gateway.comparisons.get(), "a wideband log in another revision must not start a hand-picked run")
            assertEquals(2, gateway.checks.get(), "a wideband log in another revision must not rerun checks")
        }
    }
}
