package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.adapter.PlantSimulationGateway
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Configured intake cam header takes precedence even when default wnwsrm_w is present in the same CSV. */
class SimulatorCamHeaderPrecedenceTest {

    @Test
    fun `configured cam column overrides wnwsrm_w in dual-column CSV and invalidates gateway sample cache`(@TempDir dir: File) {
        val csv = File(dir, "dual_cam.csv").apply {
            writeText(
                "TimeStamp,nmot,wdkba,pus_w,pvdks_w,rlsol_w,rl_w,wnwsrm_w,wnwi_w\n" +
                    (0 until 100).joinToString("\n") { "${it * 0.05},${2000 + it * 40},100,1013,1800,150,150,0,22" } + "\n"
            )
        }
        val rpms = arrayOf(1000.0, 7000.0)
        val kfurl = Map3d(arrayOf(0.0, 22.0), rpms, Array(rpms.size) { arrayOf(0.100, 0.120) })
        val def = TableDefinition(
            "KFURL", "KFURL",
            AxisDefinition("x", 0, 0, 2, 16, 1, 2, "", "X", "X", emptyList()),
            AxisDefinition("y", 0, 0, 2, 16, 2, 1, "", "X", "X", emptyList()),
            AxisDefinition("z", 0, 0x1000, 4, 16, 2, 2, "", "X", "X", emptyList())
        )
        val request = SimulationRunRequest(
            logHeaders = LogHeaderConfig.DEFAULT,
            platform = EcuPlatform.ME7, hack5120 = false, hasOpenCar = false, openCarProfileName = null, allProfiles = emptyList(),
            primaryDisplacementLiters = 2.7, primaryNumCylinders = 6, activeBinFile = null, activeTables = listOf(def to kfurl),
            activeDefinitions = emptyList(), baseChoice = null, candidateChoice = null, baseRevisionNumber = null,
            effectiveLogs = listOf(SimulationLogRef("log", "sha", 0, csv)), useCarHistory = false, sameEcuLogsByRevision = emptyMap(),
            baroOverrideMbar = null, iatOverrideC = null, injectorFlowRatio = 1.0, targetLoadOverridePct = null, gear = 0,
            ds1MapSwitchLabel = "Gasoline 0"
        )

        val gateway = PlantSimulationGateway()
        val withDefault = gateway.runComparison(request.copy(logHeaders = LogHeaderConfig.fromMaps(mapOf("INTAKE_CAM_ANGLE_HEADER" to "wnwsrm_w"))))
        assertEquals(0.0, assertNotNull(withDefault.plant.airflow.camAngleAt(4000.0)), 1e-9)

        val withOverride = gateway.runComparison(request.copy(logHeaders = LogHeaderConfig.fromMaps(mapOf("INTAKE_CAM_ANGLE_HEADER" to "wnwi_w"))))
        assertEquals(22.0, assertNotNull(withOverride.plant.airflow.camAngleAt(4000.0)), 1e-9)
        // At 22 deg cam row KFURL is 0.120 (+20% VE), lowering required pssol vs 0.100 row on the same load target.
        val pssolDefault = withDefault.candidateResult.steps.first { it.rpm >= 4000.0 }.pssolMbar
        val pssolOverride = withOverride.candidateResult.steps.first { it.rpm >= 4000.0 }.pssolMbar
        kotlin.test.assertTrue(
            pssolOverride < pssolDefault - 100.0,
            "expected lower pssol with KFURL=0.120 than 0.100, got default=$pssolDefault override=$pssolOverride"
        )
    }
}
