package domain.model.simulator.checks

import data.adapter.PlantSimulationGateway
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.bin.BinParser
import domain.math.map.Map3d
import domain.model.pedal.PedalSensorScaling
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.KnockInput
import domain.model.simulator.plant.PlantLogLoader
import domain.model.simulator.plant.Stock551m
import domain.port.SimulationBinChoice
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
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
    fun `a reference that equals a swept temperature or pressure runs each condition once`() {
        val plant = Stock551m.plant
        val reference = ClosedLoopEngineSimulator.defaultConditionsFor(plant)

        val hot = conditionCases(reference.copy(iatC = 45.0, baroMbar = 990.0, gear = 3), gears, plant.summary)
        // 45, 0 and -15 °C by 990, 850 and 1040 mbar by five gears.
        assertEquals(45, hot.size)
        assertEquals(45, hot.toSet().size)

        val hotAndHigh = conditionCases(reference.copy(iatC = 45.0, baroMbar = 850.0, gear = 3), gears, plant.summary)
        // 45, 0 and -15 °C by 850 and 1040 mbar by five gears.
        assertEquals(30, hotAndHigh.size)
        assertEquals(30, hotAndHigh.toSet().size)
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
        val stockBytes = Stock551m.bin.readBytes()
        val loadFactor = 1.5
        fun monitor(bin: ByteArray) = assertNotNull(Me7TorqueMonitorCheck.fromMaps(
            bin.inputStream().use { BinParser.parseToList(it, Stock551m.definitions) }
        ))
        fun scaleLoadCounts(bin: ByteArray, start: Int, count: Int) {
            val data = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN)
            for (index in 0 until count) {
                val address = start + 2 * index
                val scaled = ((data.getShort(address).toInt() and 0xffff) * loadFactor).roundToInt()
                check(scaled in 0..0xffff)
                data.putShort(address, scaled.toShort())
            }
        }
        val reference = ConditionCase(25.0, 1013.0, 3, true)
        val stock = monitor(stockBytes)
        assertTrue(stock.staticPoints().all { it.first < 0.0 })
        assertFalse(stock.staticWorst(reference).fails)

        // KFMIOP's axis is at 0x162E8; KFMIRL's load cells are at 0x14BEE. Stretching only the former
        // leaves both the request for load and the monitor's own load-to-torque map unchanged.
        val axisOnlyBytes = stockBytes.copyOf().also { scaleLoadCounts(it, 0x162E8, 11) }
        val axisOnly = monitor(axisOnlyBytes)
        assertEquals(stock.staticWorst(reference), axisOnly.staticWorst(reference))

        val laggingBytes = axisOnlyBytes.copyOf().also { scaleLoadCounts(it, 0x14BEE, 16 * 12) }
        val lagging = monitor(laggingBytes)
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

        // KFMI_UM's 8-bit load axis (0x14087, 0.75 per count) already reaches 255. Hold the axis and
        // interpolate the stock torque at each row's load divided by 1.5. Round each cell to a stored count.
        fun count(address: Int) = stockBytes[address].toInt() and 0xff
        val loadCounts = List(8) { count(0x14087 + it) }
        val matchedBytes = laggingBytes.copyOf()
        for ((row, load) in loadCounts.withIndex()) {
            val stockLoad = (load / loadFactor).coerceAtLeast(loadCounts.first().toDouble())
            val upper = loadCounts.indexOfFirst { it >= stockLoad }
            val lower = (upper - 1).coerceAtLeast(0)
            val weight = if (lower == upper) 0.0 else (stockLoad - loadCounts[lower]) / (loadCounts[upper] - loadCounts[lower])
            for (column in 0 until 8) {
                val from = count(0x14098 + 8 * lower + column)
                val to = count(0x14098 + 8 * upper + column)
                matchedBytes[0x14098 + 8 * row + column] = (from + (to - from) * weight).roundToInt().toByte()
            }
        }
        val matched = monitor(matchedBytes)
        assertTrue(matched.staticPoints().all { it.first < 0.0 })
        val clear = matched.staticWorst(reference)
        // At 6000 rpm and zero pedal KFMIRL's scaled first cell is 278 × 0.023438 = 6.516% load.
        // Below KFMI_UM's 9.75% first row, its torque is (14 + (17 - 14) × 2000/2520) × 0.390625.
        // The permitted pedal torque and tolerance are (8 + 16) × 0.390625, giving 2.976 points clear.
        assertEquals(6000.0, clear.where.rpm)
        assertEquals(0.0, clear.where.pedalPct)
        assertEquals(-2.976, clear.worstValue, 0.002)
        assertFalse(clear.fails)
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

    @Test
    fun `expected knock check carries heldAsLogged only when lambda or ethanol differs from the logs`() {
        val allLogs = File("example/me7/logs/me7").listFiles { f -> f.isFile && f.extension == "csv" }.orEmpty().sortedBy { it.name }
        val plant = EnginePlantCalibrator.calibrate(PlantLogLoader.loadFiles(allLogs, Stock551m.snapshot.platform), Stock551m.snapshot)
        val defaults = ClosedLoopEngineSimulator.defaultConditionsFor(plant)

        val same = assertNotNull(ConditionSweep.run(plant, Stock551m.snapshot, listOf(3), conditions = defaults))
        assertEquals(emptySet(), same.results.single { it.id == CheckId.KNOCK }.heldAsLogged)

        val leaner = assertNotNull(
            ConditionSweep.run(plant, Stock551m.snapshot, listOf(3), conditions = defaults.copy(hardwareInjectorFlowRatio = 0.85))
        )
        assertEquals(setOf(KnockInput.LAMBDA), leaner.results.single { it.id == CheckId.KNOCK }.heldAsLogged)

        val ethanol = assertNotNull(
            ConditionSweep.run(plant, Stock551m.snapshot, listOf(3), conditions = defaults.copy(ethanolPctOverride = 30.0))
        )
        assertTrue(KnockInput.ETHANOL in ethanol.results.single { it.id == CheckId.KNOCK }.heldAsLogged)
    }

    @Test
    fun `ME7 torque monitor check fits pedal sensor scaling from logs and reports when scaling is missing`() {
        val stockBytes = Stock551m.bin.readBytes()
        fun scaleLoadCounts(bin: ByteArray, start: Int, count: Int) {
            val data = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN)
            for (index in 0 until count) {
                val address = start + 2 * index
                val scaled = ((data.getShort(address).toInt() and 0xffff) * 1.5).roundToInt()
                data.putShort(address, scaled.toShort())
            }
        }
        val laggingBytes = stockBytes.copyOf().also {
            scaleLoadCounts(it, 0x162E8, 11)
            scaleLoadCounts(it, 0x14BEE, 16 * 12)
        }
        val tempDir = Files.createTempDirectory("me7-pedal-scaling-test-").toFile()
        try {
            val laggingBin = File(tempDir, "lagging.bin").apply { writeBytes(laggingBytes) }
            val laggingTables = laggingBytes.inputStream().use { BinParser.parseToList(it, Stock551m.definitions) }
            val choice = SimulationBinChoice("lagging", "Lagging", laggingBin, hack5120 = false)
            val gateway = PlantSimulationGateway()

            fun request(logs: List<SimulationLogRef>, historyLogs: Map<Int, List<SimulationLogRef>> = emptyMap()) =
                SimulationRunRequest(
                    platform = EcuPlatform.ME7, hack5120 = false, hasOpenCar = true, openCarProfileName = null,
                    allProfiles = emptyList(), primaryDisplacementLiters = 2.7, primaryNumCylinders = 6,
                    activeBinFile = laggingBin, activeTables = laggingTables, activeDefinitions = Stock551m.definitions,
                    baseChoice = choice, candidateChoice = choice, baseRevisionNumber = 1,
                    effectiveLogs = logs, useCarHistory = historyLogs.isNotEmpty(), sameEcuLogsByRevision = historyLogs,
                    baroOverrideMbar = null, iatOverrideC = null, injectorFlowRatio = 1.0,
                    targetLoadOverridePct = null, gear = 3, ds1MapSwitchLabel = ""
                )

            // 1. Without pedal sensor logs, fallback matches HEAD's axis-span assumption and reports missing scaling.
            val noLogs = assertNotNull(gateway.runChecks(request(emptyList()), listOf(3)) { true })
            val fallback = noLogs.results.single { it.id == CheckId.TORQUE_MONITOR }
            assertTrue("Pedal sensor scaling" in fallback.missing, "missing: ${fallback.missing}")
            assertEquals(5800.0, fallback.where.rpm)
            assertEquals(75.9036, assertNotNull(fallback.where.pedalPct), 0.001)
            assertEquals(9.725, fallback.worstValue, 0.02)

            // 2. With a real 551M log (wped_w + upwg1_w, ~0.840..3.557 V, voltsAtFull > maxSensor 2.461 V)
            //    passed via car history, scaling is fitted, missing omits it, and 2.070 V maps to ~45.3% pedal
            //    rather than 75.9%, shifting the static worst point off the fallback's 75.9036%.
            val realLog = File("example/me7/logs/me7/log_typical_20200825_141742.csv")
            val realRef = SimulationLogRef("real", "", 0, realLog, kind = LogKind.ME7LOGGER_CSV)
            val withReal = assertNotNull(
                gateway.runChecks(request(emptyList(), mapOf(0 to listOf(realRef))), listOf(3)) { true }
            )
            val realMonitor = withReal.results.single { it.id == CheckId.TORQUE_MONITOR }
            assertFalse("Pedal sensor scaling" in realMonitor.missing, "missing: ${realMonitor.missing}")
            assertTrue(
                kotlin.math.abs(assertNotNull(realMonitor.where.pedalPct) - 75.9036) > 5.0,
                "Expected real scaling (~0.840..3.557 V) to move worst pedal away from axis-span 75.9%: $realMonitor"
            )

            // 3. Synthetic log with voltsAtFull = 2.0 V (< maxSensor = 2.461 V) and voltsAtZero = 0.5 V:
            //    at 100% pedal (2.0 V) KFMPED_UM is capped below its 2.461 V top row, raising violation margin
            //    dramatically over the real 3.557 V log where full pedal saturates KFMPED_UM's top row.
            val lowSpanLog = File(tempDir, "low_span.csv").apply {
                val rows = buildList {
                    add("TimeStamp,wped_w,upwg1_w")
                    var t = 0.0
                    for (pedal in listOf(10.0, 30.0, 50.0, 70.0, 90.0)) {
                        val v = 0.5 + (pedal / 100.0) * 1.5
                        repeat(20) {
                            add("$t,$pedal,$v")
                            t += 0.05
                        }
                    }
                }
                writeText(rows.joinToString("\n"))
            }
            val lowSpanRef = SimulationLogRef("low", "", 0, lowSpanLog, kind = LogKind.ME7LOGGER_CSV)
            val withLowSpan = assertNotNull(
                gateway.runChecks(request(emptyList(), mapOf(0 to listOf(lowSpanRef))), listOf(3)) { true }
            )
            val lowMonitor = withLowSpan.results.single { it.id == CheckId.TORQUE_MONITOR }
            assertFalse("Pedal sensor scaling" in lowMonitor.missing, "missing: ${lowMonitor.missing}")
            assertTrue(lowMonitor.fails, "low-span full pedal should exceed KFMPED_UM at 2.0 V: $lowMonitor")
            assertTrue(
                lowMonitor.worstValue > realMonitor.worstValue + 10.0,
                "Expected voltsAtFull=2.0 V (${lowMonitor.worstValue}) to exceed 3.557 V (${realMonitor.worstValue}) by >10 pts"
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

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
}
