package domain.model.simulator.replay

import data.contract.LogHeaderConfig
import data.adapter.PlantSimulationGateway
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.model.simulator.plant.TestTurbo
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A revision is never predicted from a copy of its own drive. */
class RepeatedDriveTest {

    private val car = TestTurbo()
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val definitions = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it) }.second

    private fun log(dir: File, revision: Int, duty: Double): SimulationLogRef {
        val file = TestTurbo.me7Csv(File(dir, "R$revision.csv"), car.pull(duty).samples)
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        return SimulationLogRef("R$revision", digest, revision, file, kind = LogKind.ME7LOGGER_CSV)
    }

    private fun request(logs: Map<Int, List<SimulationLogRef>>) = SimulationRunRequest(
        logHeaders = LogHeaderConfig.DEFAULT,
        platform = EcuPlatform.ME7, hack5120 = false, hasOpenCar = true, openCarProfileName = null, allProfiles = emptyList(),
        primaryDisplacementLiters = 2.7, primaryNumCylinders = 6, activeBinFile = null, activeTables = emptyList(), activeDefinitions = definitions,
        baseChoice = null, candidateChoice = null, baseRevisionNumber = 2, effectiveLogs = logs.getValue(2), useCarHistory = true,
        sameEcuLogsByRevision = logs, baroOverrideMbar = null, iatOverrideC = null, injectorFlowRatio = 1.0, targetLoadOverridePct = null,
        gear = 3, ds1MapSwitchLabel = "Gasoline 0",
        revisionBins = logs.keys.associateWith { SimulationBinChoice("rev-$it", "R$it", bin, hack5120 = false) }
    )

    @Test
    fun `the same drive filed under two revisions checks neither`(@TempDir dir: File) {
        val gateway = PlantSimulationGateway()
        val repeated = mapOf(1 to listOf(log(dir, 1, 40.0)), 2 to listOf(log(dir, 2, 40.0)))
        assertNull(gateway.heldOutAccuracy(request(repeated)))
        val apart = mapOf(1 to listOf(log(dir, 1, 40.0)), 2 to listOf(log(File(dir, "other"), 2, 55.0)))
        assertNotNull(gateway.heldOutAccuracy(request(apart)))
    }
}
