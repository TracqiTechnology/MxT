package domain.model.simulator.replay

import data.adapter.PlantSimulationGateway
import data.contract.Me7LogFileContract
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.function.Executable
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The simulator's errors over whole drives, held against the ceilings in `simulator/accuracy-v1.properties`, so that a
 * change that makes a figure worse fails. Each drive is predicted from the drives recorded before it.
 *
 * No log is known to have run a particular BIN, so every drive of a group is taken to have run one reference BIN. The
 * figures are therefore a fixed-reference regression, not the accuracy of a revision history, and are only comparable
 * with themselves. The ceilings are changed by hand, never by this test.
 */
class SimulatorCorpusAccuracyTest {

    @RequiresPrivateTestData
    @Test
    fun `the MED17 drives are predicted no worse than before`() {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        check("med17", EcuPlatform.MED17, bin, xdf, File(bin.parentFile.parentFile, "logs"), LogKind.DS1_CSV)
    }

    @Test
    fun `the 551M drives are predicted no worse than before`() = check(
        "me7", EcuPlatform.ME7, File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"), File("example/me7/xdf/8D0907551M-20190711.xdf"),
        File("example/me7/logs/me7"), LogKind.ME7LOGGER_CSV
    )

    private fun check(group: String, platform: EcuPlatform, bin: File, xdf: File, logs: File, kind: LogKind) {
        // Loggers name a file after when it started, so names in order are drives in order.
        val drives = logs.walkTopDown().filter { it.isFile && it.extension == "csv" }.sortedBy { it.name }
            .map { it to sha256(it) }.distinctBy { it.second }.toList()
            .mapIndexed { n, (file, digest) -> n to listOf(SimulationLogRef("drive-$n", digest, n, file, kind = kind)) }.toMap()
        val choice = SimulationBinChoice("reference", "reference", bin, hack5120 = false)
        val report = PlantSimulationGateway().replayReport(
            SimulationRunRequest(
                platform = platform, hack5120 = false, hasOpenCar = true, openCarProfileName = null, allProfiles = emptyList(),
                primaryDisplacementLiters = 0.0, primaryNumCylinders = 0, activeBinFile = null, activeTables = emptyList(),
                activeDefinitions = xdf.inputStream().use { XdfParser.parseToList(it) }.second,
                baseChoice = null, candidateChoice = null, baseRevisionNumber = drives.keys.max(), effectiveLogs = emptyList(),
                useCarHistory = true, sameEcuLogsByRevision = drives, baroOverrideMbar = null, iatOverrideC = null,
                injectorFlowRatio = 1.0, targetLoadOverridePct = null, gear = 3, ds1MapSwitchLabel = "Gasoline 0",
                revisionBins = drives.keys.associateWith { choice }
            ),
            Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.defaultHeader
        )
        val found = buildMap {
            report.closedLoop?.let {
                put("closed.boost_mbar", it.boostErrorMbar)
                put("closed.load_pct", it.loadErrorPct)
                it.wgdcErrorPct?.let { e -> put("closed.wastegateDuty_pts", e) }
                it.stftErrorPct?.let { e -> put("closed.stft_pts", e) }
                it.lambdaError?.let { e -> put("closed.lambda_lambda", e) }
                it.ignitionErrorDeg?.let { e -> put("closed.ignition_deg", e) }
                it.pullTimeErrorSec?.let { e -> put("closed.pullTime_s", e) }
            }
            report.ecu.forEach { put("ecu.${it.key}", it.value) }
            report.engine.forEach { put("engine.${it.key}", it.value) }
        }

        val stored = Properties().apply {
            SimulatorCorpusAccuracyTest::class.java.getResourceAsStream("/simulator/accuracy-v1.properties")!!.use { load(it) }
        }
        val ceilings = stored.stringPropertyNames().filter { it.startsWith("$group.") }
            .associate { it.removePrefix("$group.") to stored.getProperty(it).toDouble() }
        val measured = found.entries.sortedBy { it.key }.joinToString("\n") { "$group.${it.key}=${it.value}" }
        println(measured)

        assertTrue(listOf("closed.", "ecu.", "engine.").all { half -> ceilings.keys.any { it.startsWith(half) } }, "$group has a half with no ceiling")
        assertAll(
            listOf(Executable { assertTrue(found.keys == ceilings.keys, "$group covers ${found.keys.sorted()}, stored ${ceilings.keys.sorted()}") }) +
                ceilings.map { (key, ceiling) ->
                    Executable {
                        val error = found[key] ?: Double.NaN
                        assertTrue(error <= ceiling, "$group.$key is $error, over $ceiling")
                    }
                }
        )
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}
