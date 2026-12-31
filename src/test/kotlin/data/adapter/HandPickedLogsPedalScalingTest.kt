package data.adapter

import data.contract.LogHeaderConfig
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.bin.BinParser
import domain.math.map.Map3d
import domain.model.simulator.checks.CheckId
import domain.model.simulator.checks.Me7TorqueMonitorCheck
import domain.model.simulator.plant.Stock551m
import domain.model.simulator.plant.TestTurbo
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HandPickedLogsPedalScalingTest {

    @Test
    fun `hand-picked full-throttle log uses pedal sensor scaling from another log of the car without changing the simulated pull`(
        @TempDir dir: File
    ) {
        val turbo = TestTurbo()
        val pickedPullFile = TestTurbo.me7Csv(File(dir, "picked_wot.csv"), turbo.pull(duty = 40.0).samples)
        val pickedLog = SimulationLogRef("picked", "sha-picked", 1, pickedPullFile, kind = LogKind.ME7LOGGER_CSV)

        // Another log of the same ECU (Rev. 0) holds steady part-pedal wped_w + upwg1_w on the line
        // upwg1_w = 1.0 + 0.01 * wped_w (20 % -> 1.2 V, 80 % -> 1.8 V => 0 % = 1.0 V, 100 % = 2.0 V),
        // plus a different WOT pull (duty = 80 %) that must NOT enter the simulated pull when useCarHistory = false.
        val otherLogFile = File(dir, "other_rev_with_pedal.csv").apply {
            val wotRows = turbo.pull(duty = 80.0).samples
            val lines = buildList {
                add("TimeStamp,nmot,wped_w,wdkba,pus_w,tans,tmot,rlsol_w,rl_w,pssol_w,pvdks_w,ps_w,ldtvm,zwout,gangi,dwkrz_1,dwkrz_2,lamsbg_w,upwg1_w")
                var t = 0.0
                for (pedal in listOf(20.0, 80.0)) {
                    val volts = 1.0 + 0.01 * pedal
                    repeat(20) {
                        add(
                            String.format(
                                Locale.ROOT,
                                "%.3f,2500.0,%.1f,%.1f,1000.0,25.0,90.0,60.0,60.0,1000.0,1000.0,1000.0,0.0,20.0,3.0,0.0,0.0,1.0,%.4f",
                                t, pedal, pedal, volts
                            )
                        )
                        t += 0.05
                    }
                }
                for (r in wotRows) {
                    add(
                        String.format(
                            Locale.ROOT,
                            "%.3f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,0.0,%.4f,2.0000",
                            t + r.timeSec, r.rpm, r.pedalPct, r.throttlePct, r.baroMbar, r.iatC, r.coolantC,
                            r.requestedLoadPct, r.actualLoadPct, r.requestedMapMbar, r.actualMapMbar, r.manifoldMbar,
                            r.wgdcPct, r.timingDeg, r.gear.toDouble(), -r.maxKnockRetardDeg, r.targetLambda
                        )
                    )
                }
            }
            writeText(lines.joinToString("\n"))
        }
        val otherLog = SimulationLogRef("other", "sha-other", 0, otherLogFile, kind = LogKind.ME7LOGGER_CSV)

        val rpm = arrayOf(1000.0, 7500.0)
        val sensorVolts = arrayOf(1.0, 2.0, 3.0)
        val load = arrayOf(0.0, 170.0, 190.0, 250.0)
        val pedalPct = arrayOf(0.0, 50.0, 100.0)
        val baseDef = Stock551m.definitions.first { it.tableName == "KFMI_UM" }
        fun table(name: String, y: Array<Double>, vararg values: Double) =
            baseDef.copy(tableName = name) to Map3d(rpm, y, Array(values.size) { arrayOf(values[it], values[it]) })

        // Replace only the monitor maps on top of Stock551m so the simulated pull stays real 551M while the
        // monitor margin is exact by hand:
        // - KFMI_UM = 0 % up to 170 % load, 90 % at WOT load (>= 190 %)
        // - KFMPED_UM = 60 % at 1.0..2.0 V, 90 % at 3.0 V; KFMDZOF_UM = 0 %
        // - With the car's scaling (100 % pedal = 2.0 V), full pedal permits 60 % vs 90 % indicated => +30.0 pts.
        // - Without scaling, the fallback spans 1.0..3.0 V so 100 % pedal reads 3.0 V (90 % permitted => 0.0 pts)
        //   and reports "Pedal sensor scaling" as missing.
        val replaced = setOf("KFMI_UM", "KFMPED_UM", "KFMDZOF_UM", "KFPED", "KFPED_0_A", "KFPED_0", "KFZW_UM", "KLETAZW_UM", "MVER_T_UM")
        val stockTables = Stock551m.bin.inputStream().use { BinParser.parseToList(it, Stock551m.definitions) }
        val tables = stockTables.filterNot { it.first.tableName.trim().uppercase(Locale.ROOT) in replaced } + listOf(
            table("KFMI_UM", load, 0.0, 0.0, 90.0, 90.0),
            table("KFMPED_UM", sensorVolts, 60.0, 60.0, 90.0),
            table("KFMDZOF_UM", pedalPct, 0.0, 0.0, 0.0),
            table("KFPED", pedalPct, 0.0, 0.0, 100.0),
            table("KFZW_UM", load, 20.0, 20.0, 20.0, 20.0),
            baseDef.copy(tableName = "KLETAZW_UM") to Map3d(arrayOf(0.0, 40.0), arrayOf(0.0), arrayOf(arrayOf(1.0, 1.0))),
            baseDef.copy(tableName = "MVER_T_UM", zAxis = baseDef.zAxis.copy(unit = "s")) to
                Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.0)))
        )

        fun request(sameEcuLogs: Map<Int, List<SimulationLogRef>>) = SimulationRunRequest(
            logHeaders = LogHeaderConfig.DEFAULT,
            platform = EcuPlatform.ME7,
            hack5120 = false,
            hasOpenCar = true,
            openCarProfileName = null,
            allProfiles = emptyList(),
            primaryDisplacementLiters = 2.7,
            primaryNumCylinders = 6,
            activeBinFile = null,
            activeTables = tables,
            activeDefinitions = Stock551m.definitions,
            baseChoice = null,
            candidateChoice = null,
            baseRevisionNumber = 1,
            effectiveLogs = listOf(pickedLog),
            useCarHistory = false,
            sameEcuLogsByRevision = sameEcuLogs,
            baroOverrideMbar = null,
            iatOverrideC = null,
            injectorFlowRatio = 1.0,
            targetLoadOverridePct = null,
            gear = 3,
            ds1MapSwitchLabel = ""
        )

        val gateway = PlantSimulationGateway()
        val withOtherLog = request(mapOf(0 to listOf(otherLog), 1 to listOf(pickedLog)))
        val withoutOtherLog = request(emptyMap())

        // 1. With hand-picked WOT log and another log holding wped_w + upwg1_w, the torque monitor check
        //    finds the car's pedal scaling (1.0 V..2.0 V) and produces the hand-derived +30.0 pt violation.
        val checksWithOther = assertNotNull(gateway.runChecks(withOtherLog, listOf(3)) { true })
        val monitorWithOther = checksWithOther.results.single { it.id == CheckId.TORQUE_MONITOR }
        assertFalse(Me7TorqueMonitorCheck.MISSING_PEDAL_SCALING in monitorWithOther.missing, "missing: ${monitorWithOther.missing}")
        assertTrue(monitorWithOther.fails, "expected +30.0 pt torque monitor violation: $monitorWithOther")
        assertEquals(30.0, monitorWithOther.worstValue, 1e-6)
        assertEquals(100.0, assertNotNull(monitorWithOther.where.pedalPct), 1e-6)

        // 2. Without other logs (e.g. agent run), pedal scaling is still reported missing.
        val checksWithoutOther = assertNotNull(gateway.runChecks(withoutOtherLog, listOf(3)) { true })
        val monitorWithoutOther = checksWithoutOther.results.single { it.id == CheckId.TORQUE_MONITOR }
        assertTrue(Me7TorqueMonitorCheck.MISSING_PEDAL_SCALING in monitorWithoutOther.missing, "missing: ${monitorWithoutOther.missing}")

        // 3. The simulated pull is identical with and without that other log (useCarHistory = false still isolates the pull fit).
        val pullWithOther = gateway.runComparison(withOtherLog)
        val pullWithoutOther = gateway.runComparison(withoutOtherLog)
        assertEquals(pullWithoutOther.baseResult.steps, pullWithOther.baseResult.steps)
        assertEquals(pullWithoutOther.candidateResult.steps, pullWithOther.candidateResult.steps)
        assertEquals(pullWithoutOther.baseResult, pullWithOther.baseResult)
        assertEquals(pullWithoutOther.candidateResult, pullWithOther.candidateResult)
        assertFalse(pullWithOther.plant.summary.notes.any { it.startsWith("Turbo fitted on") })
    }
}
