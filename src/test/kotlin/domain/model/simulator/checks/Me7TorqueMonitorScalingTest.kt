package domain.model.simulator.checks

import domain.math.map.Map3d
import domain.model.pedal.PedalSensorScaling
import domain.model.simulator.plant.Stock551m
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Me7TorqueMonitorScalingTest {

    @Test
    fun `ME7 torque monitor scaling maps static and full-pedal limits at voltsAtFull and falls back on invalid scaling`() {
        val rpm = arrayOf(1000.0, 7500.0)
        val pedalPct = arrayOf(0.0, 50.0, 100.0)
        val sensorVolts = arrayOf(1.0, 2.0, 3.0)
        val load = arrayOf(0.0, 90.0, 120.0, 250.0)
        val def = Stock551m.definitions.first { it.tableName == "KFMI_UM" }
        fun table(name: String, y: Array<Double>, vararg values: Double) =
            def.copy(tableName = name) to Map3d(rpm, y, Array(values.size) { arrayOf(values[it], values[it]) })

        // KFMPED_UM permits 20% at 1.0V, 60% at 2.0V, 90% at 3.0V.
        // KFPED requests 0% at 0% pedal, 50% at 50% pedal, 100% at 100% pedal; KFMIRL maps 1:1 to load; KFMI_UM 1:1 to torque.
        val tables = listOf(
            table("KFMI_UM", load, 0.0, 90.0, 120.0, 250.0),
            table("KFMPED_UM", sensorVolts, 20.0, 60.0, 90.0),
            table("KFMDZOF_UM", pedalPct, 0.0, 0.0, 0.0),
            table("KFPED", pedalPct, 0.0, 50.0, 100.0),
            table("KFMIRL", pedalPct, 0.0, 50.0, 100.0),
            table("KFZW_UM", load, 20.0, 20.0, 20.0, 20.0),
            def.copy(tableName = "KLETAZW_UM") to Map3d(arrayOf(0.0, 40.0), arrayOf(0.0), arrayOf(arrayOf(1.0, 1.0))),
            def.copy(tableName = "MVER_T_UM", zAxis = def.zAxis.copy(unit = "s")) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.0)))
        )
        val ref = ConditionCase(25.0, 1013.0, 3, false)

        // 1. voltsAtFull = 2.0 V (< maxSensor = 3.0 V): full pedal (100%) asks 100% torque against 60% permitted -> +40 margin.
        val shortSensor = assertNotNull(Me7TorqueMonitorCheck.fromMaps(tables, PedalSensorScaling(1.0, 2.0)))
        val shortStatic = shortSensor.staticWorst(ref)
        assertTrue(shortStatic.fails)
        assertEquals(40.0, shortStatic.worstValue, 1e-9)
        assertEquals(100.0, shortStatic.where.pedalPct)
        assertFalse(Me7TorqueMonitorCheck.MISSING_PEDAL_SCALING in shortStatic.missing)
        // Dynamic full-pedal pull also evaluates KFMPED_UM at voltsAtFull = 2.0 V (60% permitted), not maxSensor = 3.0 V (90%).
        val shortDyn = assertNotNull(ConditionSweep.run(Stock551m.plant, Stock551m.snapshot, listOf(3), monitor = shortSensor))
            .results.single { it.id == CheckId.TORQUE_MONITOR }
        assertTrue(shortDyn.fails)
        assertTrue(shortDyn.worstValue >= 40.0, "expected >= 40 pts margin at voltsAtFull=2.0 V, got ${shortDyn.worstValue}")

        // 2. voltsAtFull = 4.0 V (> maxSensor = 3.0 V): at u = 3.0 V (66.67% pedal) request is 66.67% vs 90% permitted (-23.33),
        //    while at u = 4.0 V (100% pedal) KFMPED_UM clamps at 3.0 V (90% permitted) vs 100% request -> +10 margin at 100% pedal.
        val longSensor = assertNotNull(Me7TorqueMonitorCheck.fromMaps(tables, PedalSensorScaling(1.0, 4.0)))
        val longStatic = longSensor.staticWorst(ref)
        assertTrue(longStatic.fails)
        assertEquals(10.0, longStatic.worstValue, 1e-9)
        assertEquals(100.0, longStatic.where.pedalPct)
        assertFalse(Me7TorqueMonitorCheck.MISSING_PEDAL_SCALING in longStatic.missing)

        // 3. Invalid scaling (voltsAtFull <= voltsAtZero) falls back to axis span and reports missing scaling.
        val invalid = assertNotNull(Me7TorqueMonitorCheck.fromMaps(tables, PedalSensorScaling(2.0, 2.0)))
        val invalidStatic = invalid.staticWorst(ref)
        assertTrue(Me7TorqueMonitorCheck.MISSING_PEDAL_SCALING in invalidStatic.missing)
        assertEquals(10.0, invalidStatic.worstValue, 1e-9)
    }

    @Test
    fun `dynamic full-pedal pull is held to KFMPED_UM at voltsAtFull rather than maxSensor`() {
        val rpm = arrayOf(1000.0, 7500.0)
        val pedalPct = arrayOf(0.0, 50.0, 100.0)
        val sensorVolts = arrayOf(1.0, 2.0, 3.0)
        val load = arrayOf(0.0, 40.0, 80.0, 250.0)
        val def = Stock551m.definitions.first { it.tableName == "KFMI_UM" }
        fun table(name: String, y: Array<Double>, vararg values: Double) =
            def.copy(tableName = name) to Map3d(rpm, y, Array(values.size) { arrayOf(values[it], values[it]) })

        // Zero KFPED keeps static margin negative (-20 pts) so the dynamic WOT pull check is never masked by staticWorst.
        // At WOT load (>40%), KFMI_UM outputs 90% indicated torque; KFMPED_UM permits 60% at 2.0 V and 90% at 3.0 V.
        val tables = listOf(
            table("KFMI_UM", load, 0.0, 90.0, 90.0, 90.0),
            table("KFMPED_UM", sensorVolts, 20.0, 60.0, 90.0),
            table("KFMDZOF_UM", pedalPct, 0.0, 0.0, 0.0),
            table("KFPED", pedalPct, 0.0, 0.0, 0.0),
            table("KFMIRL", pedalPct, 0.0, 0.0, 0.0),
            table("KFZW_UM", load, 20.0, 20.0, 20.0, 20.0),
            def.copy(tableName = "KLETAZW_UM") to Map3d(arrayOf(0.0, 40.0), arrayOf(0.0), arrayOf(arrayOf(1.0, 1.0))),
            def.copy(tableName = "MVER_T_UM", zAxis = def.zAxis.copy(unit = "s")) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.0)))
        )
        val ref = ConditionCase(25.0, 1013.0, 3, false)

        // Fitted voltsAtFull = 2.0 V (< maxSensor = 3.0 V): dynamic margin is 90 - 60 = +30 pts (vs 0 pts at maxSensor = 3.0 V).
        val fitted = assertNotNull(Me7TorqueMonitorCheck.fromMaps(tables, PedalSensorScaling(1.0, 2.0)))
        val fittedStatic = fitted.staticWorst(ref)
        assertFalse(fittedStatic.fails, "static check must stay clear so it cannot mask worstIn")
        assertEquals(-20.0, fittedStatic.worstValue, 1e-9)

        val fittedDyn = assertNotNull(ConditionSweep.run(Stock551m.plant, Stock551m.snapshot, listOf(3), monitor = fitted))
            .results.single { it.id == CheckId.TORQUE_MONITOR }
        assertTrue(fittedDyn.fails)
        assertEquals(30.0, fittedDyn.worstValue, 1e-9)
        assertEquals(100.0, fittedDyn.where.pedalPct)

        // When voltsAtFull = 4.0 V (> maxSensor = 3.0 V), KFMPED_UM clamps at 3.0 V (90% permitted) -> 90 - 90 = 0 pts (clear).
        val clamped = assertNotNull(Me7TorqueMonitorCheck.fromMaps(tables, PedalSensorScaling(1.0, 4.0)))
        val clampedDyn = assertNotNull(ConditionSweep.run(Stock551m.plant, Stock551m.snapshot, listOf(3), monitor = clamped))
            .results.single { it.id == CheckId.TORQUE_MONITOR }
        assertFalse(clampedDyn.fails)
        assertEquals(0.0, clampedDyn.worstValue, 1e-9)
    }
}
