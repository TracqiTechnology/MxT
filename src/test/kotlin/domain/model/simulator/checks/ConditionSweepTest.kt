package domain.model.simulator.checks

import data.parser.bin.BinParser
import domain.math.map.Map3d
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.Stock551m
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConditionSweepTest {
    private val gears = listOf(2, 3, 4, 5, 6)

    @Test
    fun `the sweep opens 60 cases ranked from the reference and marks unlogged conditions`() {
        val plant = Stock551m.plant
        val reference = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
        val summary = plant.summary.copy(loggedIatRangeC = 3.0..34.0, loggedBaroRangeMbar = 975.0..1020.0, loggedGears = setOf(3, 4))
        val cases = conditionCases(reference.copy(iatC = 21.0, baroMbar = 990.0, gear = 3), gears, summary)

        assertEquals(60, cases.size)
        assertEquals(60, cases.toSet().size)
        assertEquals(setOf(21.0, 0.0, -15.0, 45.0), cases.map { it.iatC }.toSet())
        assertEquals(setOf(990.0, 850.0, 1040.0), cases.map { it.baroMbar }.toSet())
        assertEquals(ConditionCase(21.0, 990.0, 3, false), cases.first())
        assertEquals(listOf(21.0, 0.0, 45.0, -15.0), cases.filter { it.baroMbar == 990.0 && it.gear == 3 }.map { it.iatC })
        assertEquals(listOf(990.0, 1040.0, 850.0), cases.filter { it.iatC == 21.0 && it.gear == 3 }.map { it.baroMbar })
        assertEquals(setOf(3, 4), cases.filterNot { it.beyondLogs }.map { it.gear }.toSet())
        assertEquals(2, cases.count { !it.beyondLogs })
    }

    @Test
    fun `lowering KFLDIMX makes the I-term check fail and reports where`() {
        val plant = Stock551m.plant
        val stock = Stock551m.snapshot
        val limit = assertNotNull(stock.kfldimx)
        val low = Map3d(limit.xAxis, limit.yAxis, Array(limit.yAxis.size) { Array(limit.xAxis.size) { 10.0 } })
        val base = assertNotNull(ConditionSweep.run(plant, stock, gears))
        val identical = assertNotNull(ConditionSweep.run(plant, stock.copy(label = "Draft"), gears))
        assertEquals(base, identical)

        val tuned = assertNotNull(ConditionSweep.run(
            plant, stock.copy(kfldimx = low), gears,
            conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(targetLoadOverridePct = 230.0)
        ))
        val iTerm = tuned.results.single { it.id == CheckId.I_TERM }
        assertTrue(iTerm.fails, "$iTerm (external wastegate: ${plant.turbo.isExternalBoostControl})")
        assertTrue(iTerm.worstValue > 35.0)
        assertTrue(iTerm.worst.gear in gears)
        assertTrue(iTerm.worst in conditionCases(ClosedLoopEngineSimulator.defaultConditionsFor(plant), gears, plant.summary))
    }

    @Test
    fun `cancelling between cases discards the sweep`() {
        var polls = 0
        assertNull(ConditionSweep.run(Stock551m.plant, Stock551m.snapshot, gears) { ++polls < 3 })
        assertEquals(3, polls)
    }

    @Test
    fun `lagging monitor load axis allows a part pedal violation and a matched axis clears it`() {
        val tables = Stock551m.bin.inputStream().use { BinParser.parseToList(it, Stock551m.definitions) }
        fun stretch(vararg names: String) = tables.map { (definition, map) ->
            definition to when (definition.tableName.takeIf { it in names }) {
                "KFMIOP" -> Map3d(map.xAxis.map { it * 1.5 }.toTypedArray(), map.yAxis, map.zAxis)
                "KFMIRL" -> Map3d(map.xAxis, map.yAxis, map.zAxis.map { row -> row.map { it * 1.5 }.toTypedArray() }.toTypedArray())
                "KFMI_UM" -> Map3d(map.xAxis, map.yAxis.map { it * 1.5 }.toTypedArray(), map.zAxis)
                else -> map
            }
        }
        val reference = ConditionCase(25.0, 1013.0, 3, true)
        val stock = assertNotNull(Me7TorqueMonitorCheck.fromMaps(tables))
        assertTrue(stock.staticPoints().all { it.first < 0.0 })
        assertFalse(stock.staticWorst(reference).fails)

        // KFMIOP's axis is at 0x162E8; KFMIRL's load cells are at 0x14BEE. Stretching only the former
        // leaves both the request for load and the monitor's own load-to-torque map unchanged.
        val axisOnly = assertNotNull(Me7TorqueMonitorCheck.fromMaps(stretch("KFMIOP")))
        assertEquals(stock.staticWorst(reference), axisOnly.staticWorst(reference))

        val lagging = assertNotNull(Me7TorqueMonitorCheck.fromMaps(stretch("KFMIOP", "KFMIRL")))
        val worst = lagging.staticWorst(reference)
        // Public 551M: 5800 rpm, KFMPED_UM pedal knot (106-43)/(126-43) = 63/83 of span.
        // KFPED_0_A interpolates to 42.383% request; KFMIRL asks for 76.899% load (115.349% after stretch).
        // KFMI_UM is 62.459% at that load, with 104 × .390625 = 40.625% permitted and
        // 31 × .390625 = 12.109375 points of offset. Difference is 9.725 points.
        assertEquals(5800.0, worst.where.rpm)
        assertEquals(75.9036, assertNotNull(worst.where.pedalPct), 0.001)
        assertEquals(9.725, worst.worstValue, 0.02)
        assertTrue(worst.fails)
        assertTrue(lagging.staticPoints().filter { it.second.pedalPct == 100.0 }.all { it.first < 0.0 })

        val matched = assertNotNull(Me7TorqueMonitorCheck.fromMaps(stretch("KFMIOP", "KFMIRL", "KFMI_UM")))
        assertTrue(matched.staticPoints().all { it.first < 0.0 })
        assertFalse(matched.staticWorst(reference).fails)
    }

    @Test
    fun `a full-pedal pull must exceed the weighted torque limit for the bin response time`() {
        val rpm = arrayOf(1000.0, 7500.0)
        val scale = arrayOf(0.0, 100.0)
        val load = arrayOf(0.0, 90.0, 120.0, 250.0)
        val fixtureDefinition = Stock551m.definitions.first { it.tableName == "KFMI_UM" }
        fun table(name: String, y: Array<Double>, vararg values: Double) =
            fixtureDefinition.copy(tableName = name) to Map3d(rpm, y, Array(values.size) { arrayOf(values[it], values[it]) })
        fun check(weight: Double, delay: Double): CheckResult {
            val eta = Map3d(arrayOf(0.0, 40.0), arrayOf(0.0), arrayOf(arrayOf(weight, weight)))
            val delayMap = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(delay)))
            val monitor = assertNotNull(Me7TorqueMonitorCheck.fromMaps(listOf(
                table("KFMI_UM", load, 50.0, 50.0, 90.0, 90.0),
                table("KFMPED_UM", scale, 70.0, 70.0),
                table("KFMDZOF_UM", scale, 0.0, 0.0),
                table("KFPED", scale, 0.0, 100.0),
                table("KFMIRL", scale, 85.0, 85.0),
                table("KFZW_UM", load, 20.0, 20.0, 20.0, 20.0),
                fixtureDefinition.copy(tableName = "KLETAZW_UM") to eta,
                fixtureDefinition.copy(tableName = "MVER_T_UM", zAxis = fixtureDefinition.zAxis.copy(unit = "s")) to delayMap
            )))
            val checks = assertNotNull(ConditionSweep.run(Stock551m.plant, Stock551m.snapshot, listOf(3), monitor = monitor))
            return checks.results.single { it.id == CheckId.TORQUE_MONITOR }
        }
        val over = check(weight = 1.0, delay = 0.0)
        assertTrue(over.fails)
        assertEquals(20.0, over.worstValue, 1e-9)
        assertEquals(100.0, over.where.pedalPct)
        assertFalse(check(weight = 0.7, delay = 0.0).fails)
        assertFalse(check(weight = 1.0, delay = 25.0).fails)
    }
}
