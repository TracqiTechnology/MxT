package replay

import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RequiresPrivateTestData
class SimulatorDs1LambdaReplayTest : ReplayTestBase() {
    @Test
    fun `Simulate follows the selected DS1 slot and fuel lambda targets in the BIN`() {
        val tune = loadTune(
            EcuPlatform.MED17,
            PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
            PrivateTestData.file("example/med17/404E/ots/ots-stage-2-980cc.bin"),
            "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { it.isNotEmpty() }, mapsReady = { it.isNotEmpty() }
        )
        val targets = mapOf("Gasoline 2" to 0.81, "Ethanol 2" to 0.75)
        val writes = targets.map { (switch, lambda) ->
            val (definition, values) = assertNotNull(tune.mapList.firstOrNull { (def, map) ->
                def.tableName.contains(switch, ignoreCase = true) &&
                    (def.tableName.startsWith("KFLBTS", true) || def.tableDescription.startsWith("KFLBTS", true)) &&
                    !def.zAxis.unit.contains("AFR", true) && !def.tableName.contains("AFR", true) &&
                    map.xAxis.size > 1 && map.yAxis.size > 1
            }, "Fixture must define the lambda table for $switch")
            definition to Map3d(values.xAxis, values.yAxis, Array(values.yAxis.size) { Array(values.xAxis.size) { lambda } })
        }
        val fixture = tune.fixture
        val priorRead = fixture.calibration.state.value.readCommit
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeBatchToDraft(writes))
        awaitFlow(fixture.calibration.state, "draft lambda tables") { it.readCommit > priorRead }
        val context = CarContext.forCar(assertNotNull(fixture.openCar))
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
        try {
            scope.get<SimulatorViewModel> { parametersOf(context) }.use { page ->
                for ((slot, expected) in targets) {
                    val previous = page.uiState.value.comparison
                    page.selectDs1MapSwitch(slot)
                    page.onToolLogsChanged(SimulatorToolLogsInput(targets.keys.indexOf(slot), true, emptyList(), emptyMap()))
                    val state = awaitFlow(page.uiState, "$slot pull") { !it.isRunning && it.comparison != null && it.comparison !== previous }
                    val comparison = assertNotNull(state.comparison)
                    assertEquals(slot, comparison.plant.baseCalibration.ds1MapSwitchLabel)
                    val steps = comparison.candidateResult.steps.filter { it.rpm >= 4000.0 }
                    assertTrue(steps.isNotEmpty(), "The simulated pull has no post-spool steps")
                    assertTrue(steps.all { abs(it.targetLambda - expected) < 0.01 }, "$slot did not follow its authored lambda target")
                }
            }
        } finally {
            scope.close()
        }
    }
}
