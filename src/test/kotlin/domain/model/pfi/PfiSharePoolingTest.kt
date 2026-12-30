package domain.model.pfi

import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.switches.Med17FuelBank
import domain.session.buildPfiShareWriteBatch
import domain.session.planPfiShareWriteBatch
import ecu.registry.EcuModules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pooling, cross-switch DI constant conversion, switch-subset isolation, and stock-definition
 * preservation for MED17 PFI Share (`buildPfiShareWriteBatch`).
 */
class PfiSharePoolingTest {

    private val policy = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy
    private val alreadyCompensated = InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
    private val loadBins = doubleArrayOf(100.0, 160.0)
    private val rpmAxis = arrayOf(4000.0, 5000.0)
    private val loadAxis = arrayOf(100.0, 160.0)

    private fun scalarDef(name: String, addr: Int) = TableDefinition(
        tableName = name,
        tableDescription = name,
        xAxis = AxisDefinition("x", 0, 0, 1, 16, 1, 1, "", "X", "X", emptyList()),
        yAxis = AxisDefinition("y", 0, 0, 1, 16, 1, 1, "", "X", "X", emptyList()),
        zAxis = AxisDefinition("z", 0, addr, 1, 16, 1, 1, "ms/%", "X / 96000", "X", emptyList()),
    )

    private fun tableDef(name: String, desc: String, addr: Int) = TableDefinition(
        tableName = name,
        tableDescription = desc,
        xAxis = AxisDefinition("x", 0, addr - 0x20, 2, 16, 1, 2, "%", "X", "X", emptyList()),
        yAxis = AxisDefinition("y", 0, addr - 0x10, 2, 16, 2, 1, "rpm", "X", "X", emptyList()),
        zAxis = AxisDefinition("z", 0, addr, 4, 8, 2, 2, "%", "X", "X", emptyList()),
    )

    private fun blendCurveDef(addr: Int) = TableDefinition(
        tableName = "Fuel Blend Curve",
        tableDescription = "DS1 Flex Fuel Blend Curve",
        xAxis = AxisDefinition("x", 0, addr - 0x10, 2, 16, 1, 2, "%", "X", "X", emptyList()),
        yAxis = null,
        zAxis = AxisDefinition("z", 0, addr, 2, 16, 1, 2, "%", "X", "X", emptyList()),
    )

    private fun scalarMap(v: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(v)))

    private fun shareMap(z00: Double = 0.0, z01: Double = 0.0, z10: Double = 0.0, z11: Double = 0.0) = Map3d(
        xAxis = loadAxis.copyOf(),
        yAxis = rpmAxis.copyOf(),
        zAxis = arrayOf(arrayOf(z00, z01), arrayOf(z10, z11)),
    )

    private fun ds1Tables(
        switches: List<Int> = listOf(1, 2, 4),
        gdiGasBySwitch: Map<Int, Double> = switches.associateWith { 0.032 },
        gdiEthBySwitch: Map<Int, Double> = switches.associateWith { 0.048 },
        pfiGasBySwitch: Map<Int, Double> = switches.associateWith { 0.24 },
        pfiEthBySwitch: Map<Int, Double> = switches.associateWith { 0.36 },
        avgInitBySwitch: Map<Int, Map3d> = emptyMap(),
    ): List<Pair<TableDefinition, Map3d>> {
        val tables = mutableListOf<Pair<TableDefinition, Map3d>>()
        var addr = 0x1000
        tables += blendCurveDef(addr) to Map3d(arrayOf(0.0, 100.0), emptyArray(), arrayOf(arrayOf(0.0, 100.0)))
        addr += 0x100
        for (sw in switches) {
            tables += scalarDef("KRKATEPFI Gasoline $sw", addr) to scalarMap(pfiGasBySwitch.getValue(sw))
            addr += 0x20
            tables += scalarDef("KRKATEPFI Ethanol $sw", addr) to scalarMap(pfiEthBySwitch.getValue(sw))
            addr += 0x20
            tables += scalarDef("KRKATE Gasoline $sw", addr) to scalarMap(gdiGasBySwitch.getValue(sw))
            addr += 0x20
            tables += scalarDef("KRKATE Ethanol $sw", addr) to scalarMap(gdiEthBySwitch.getValue(sw))
            addr += 0x20
            tables += tableDef("PFI share normal op HOM warm Gasoline $sw", "DS1 warm gas $sw", addr) to shareMap()
            addr += 0x100
            tables += tableDef("PFI share normal op HOM warm Ethanol $sw", "DS1 warm eth $sw", addr) to shareMap()
            addr += 0x100
            tables += tableDef("PFI share normal op HOM avg temp Gasoline $sw", "DS1 avg gas $sw", addr) to
                (avgInitBySwitch[sw] ?: shareMap())
            addr += 0x100
            tables += tableDef("PFI share normal op HOM avg temp Ethanol $sw", "DS1 avg eth $sw", addr) to
                (avgInitBySwitch[sw] ?: shareMap())
            addr += 0x100
        }
        return tables
    }

    private fun twoSwitchLog(
        ethanolPct: Double = 0.0,
        sw1Load: Double = 100.0,
        sw1DiMs: Double = 8.0,
        sw4Load: Double = 160.0,
        sw4DiMs: Double = 12.0,
    ): Map<Header, List<Double>> = mapOf(
        Header.RPM_COLUMN_HEADER to listOf(4000.0, 4000.0),
        Header.ENGINE_LOAD_HEADER to listOf(sw1Load, sw4Load),
        Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0, 0.0),
        Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(sw1DiMs, sw4DiMs),
        Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0),
        Header.MAP_SWITCH_HEADER to listOf(1.0, 4.0),
        Header.ETHANOL_CONTENT_HEADER to listOf(ethanolPct, ethanolPct),
        Header.FUEL_BLEND_HEADER to listOf(ethanolPct, ethanolPct),
    )

    @Test
    fun `pure logged content gives measured cells and DI corrections to its own bank`() {
        val tables = ds1Tables(switches = listOf(1))
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)

        fun solve(content: Double) = planPfiShareWriteBatch(
            catalog = catalog, tables = tables, policy = policy, targetSwitches = listOf(1),
            logData = twoSwitchLog(ethanolPct = content) - Header.FUEL_BLEND_HEADER,
            useLoggedDi = true, targetDi = 6.0, loadBins = loadBins,
            fallbackPortKrkte = 0.24, fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated, lambda = 1.0, deadTime = 0.0, diWindowDeg = null,
        )

        val gasoline = solve(0.0)
        val ethanol = solve(100.0)
        val gas = Med17FuelBank.GASOLINE
        val eth = Med17FuelBank.ETHANOL
        assertEquals(1, gasoline.solveFor(1, gas)!!.logDriven!!.measuredCells)
        assertEquals(0, gasoline.solveFor(1, eth)!!.logDriven!!.measuredCells)
        assertEquals(0, ethanol.solveFor(1, gas)!!.logDriven!!.measuredCells)
        assertEquals(1, ethanol.solveFor(1, eth)!!.logDriven!!.measuredCells)
        for ((plan, bank) in listOf(gasoline to gas, ethanol to eth)) {
            // At 4000 rpm and 100% load, the logged 8 ms in its own bank needs 1 - 6 / 8 = 25% port share.
            assertEquals(25.0, plan.solveFor(1, bank)!!.reverse.suggestedPfiShare[6][0], 1e-9)
        }

        val mixed = solve(40.0)
        assertEquals(1, mixed.solveFor(1, gas)!!.logDriven!!.measuredCells)
        assertEquals(1, mixed.solveFor(1, eth)!!.logDriven!!.measuredCells)
    }

    @Test
    fun `rows on switch 1 and switch 4 pool into every written gasoline warm table`() {
        val tables = ds1Tables(switches = listOf(1, 2, 4))
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)
        val log = twoSwitchLog(ethanolPct = 0.0)

        val batch = buildPfiShareWriteBatch(
            catalog = catalog,
            tables = tables,
            policy = policy,
            targetSwitches = listOf(1, 2, 4),
            logData = log,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        ).associate { it.first.tableName to it.second }

        // Target 6.0 ms, logged share 0:
        // 8.0 ms -> 1 - 6.0/8.0 = 0.25 (25 %); 12.0 ms -> 1 - 6.0/12.0 = 0.50 (50 %)
        for (sw in listOf(1, 2, 4)) {
            val map = batch.getValue("PFI share normal op HOM warm Gasoline $sw")
            assertEquals(0.25, map.zAxis[0][0], 0.005, "switch $sw @ 100% load")
            assertEquals(0.50, map.zAxis[0][1], 0.005, "switch $sw @ 160% load")
        }
    }

    @Test
    fun `50 percent blend rows scale into gasoline and ethanol tables on every switch`() {
        val tables = ds1Tables(switches = listOf(1, 2, 4))
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)
        val log = twoSwitchLog(ethanolPct = 50.0)

        val batch = buildPfiShareWriteBatch(
            catalog = catalog,
            tables = tables,
            policy = policy,
            targetSwitches = listOf(1, 2, 4),
            logData = log,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        ).associate { it.first.tableName to it.second }

        // E50 with gdiGas=0.032, gdiEth=0.048 -> blended=0.040.
        // 8.0 ms: gas = 8.0 * 0.032 / 0.040 = 6.4 ms -> 0.0625 (6.25 %); eth = 8.0 * 0.048 / 0.040 = 9.6 ms -> 0.375 (37.5 %).
        for (sw in listOf(1, 2, 4)) {
            val gas = batch.getValue("PFI share normal op HOM warm Gasoline $sw")
            val eth = batch.getValue("PFI share normal op HOM warm Ethanol $sw")
            assertEquals(0.0625, gas.zAxis[0][0], 0.005, "gas switch $sw @ 100% load")
            assertEquals(0.375, eth.zAxis[0][0], 0.005, "eth switch $sw @ 100% load")
        }
    }

    @Test
    fun `row from switch 1 converts by direct constant ratio for switch 4 while switchless row stays unscaled`() {
        val tables = ds1Tables(
            switches = listOf(1, 4),
            gdiGasBySwitch = mapOf(1 to 0.032, 4 to 0.040),
            gdiEthBySwitch = mapOf(1 to 0.048, 4 to 0.060),
        )
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)

        val sw1Log = mapOf(
            Header.RPM_COLUMN_HEADER to listOf(4000.0),
            Header.ENGINE_LOAD_HEADER to listOf(100.0),
            Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0),
            Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(8.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0),
            Header.MAP_SWITCH_HEADER to listOf(1.0),
            Header.ETHANOL_CONTENT_HEADER to listOf(0.0),
        )
        val batchSw1 = buildPfiShareWriteBatch(
            catalog = catalog,
            tables = tables,
            policy = policy,
            targetSwitches = listOf(1, 4),
            logData = sw1Log,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        ).associate { it.first.tableName to it.second }

        // Switch 1: 8.0 ms -> 0.25 (25 %)
        // Switch 4: 8.0 * (0.040 / 0.032) = 10.0 ms -> 1 - 6.0/10.0 = 0.40 (40 %)
        assertEquals(0.25, batchSw1.getValue("PFI share normal op HOM warm Gasoline 1").zAxis[0][0], 0.005)
        assertEquals(0.40, batchSw1.getValue("PFI share normal op HOM warm Gasoline 4").zAxis[0][0], 0.005)

        // Same row without a map switch: uses solved table's own switch -> 25 % in both
        val switchlessLog = sw1Log - Header.MAP_SWITCH_HEADER
        val batchSwitchless = buildPfiShareWriteBatch(
            catalog = catalog,
            tables = tables,
            policy = policy,
            targetSwitches = listOf(1, 4),
            logData = switchlessLog,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        ).associate { it.first.tableName to it.second }

        assertEquals(0.25, batchSwitchless.getValue("PFI share normal op HOM warm Gasoline 1").zAxis[0][0], 0.005)
        assertEquals(0.25, batchSwitchless.getValue("PFI share normal op HOM warm Gasoline 4").zAxis[0][0], 0.005)
    }

    @Test
    fun `picked subset ignores unpicked switches for batch, load bins, and keeps switchless rows`() {
        val tables = ds1Tables(switches = listOf(1, 2, 4))
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)

        // Row 0: switch 1 @ 100% load, 8.0 ms
        // Row 1: switchless (NaN) @ 160% load, 12.0 ms (must still count!)
        // Row 2: switch 4 (unpicked) @ 260% load (>210%), 15.0 ms, E80 (must be ignored!)
        val fullLog = mapOf(
            Header.RPM_COLUMN_HEADER to listOf(4000.0, 4000.0, 4000.0),
            Header.ENGINE_LOAD_HEADER to listOf(100.0, 160.0, 260.0),
            Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0, 0.0, 0.0),
            Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(8.0, 12.0, 15.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 99.0),
            Header.MAP_SWITCH_HEADER to listOf(1.0, Double.NaN, 4.0),
            Header.ETHANOL_CONTENT_HEADER to listOf(0.0, 0.0, 80.0),
            Header.SOURCE_FILE_INDEX_HEADER to listOf(0.0, 1.0, 2.0),
        )
        val filteredLog = fullLog.mapValues { (_, col) -> col.take(2) }

        val fullBatch = buildPfiShareWriteBatch(
            catalog = catalog,
            tables = tables,
            policy = policy,
            targetSwitches = listOf(1, 2),
            logData = fullLog,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        )
        val filteredBatch = buildPfiShareWriteBatch(
            catalog = catalog,
            tables = tables,
            policy = policy,
            targetSwitches = listOf(1, 2),
            logData = filteredLog,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        )

        assertEquals(
            setOf(
                "PFI share normal op HOM warm Gasoline 1",
                "PFI share normal op HOM avg temp Gasoline 1",
                "PFI share normal op HOM warm Ethanol 1",
                "PFI share normal op HOM avg temp Ethanol 1",
                "PFI share normal op HOM warm Gasoline 2",
                "PFI share normal op HOM avg temp Gasoline 2",
                "PFI share normal op HOM warm Ethanol 2",
                "PFI share normal op HOM avg temp Ethanol 2",
            ),
            fullBatch.map { it.first.tableName }.toSet(),
        )
        assertEquals(filteredBatch.size, fullBatch.size)
        for (i in fullBatch.indices) {
            assertEquals(filteredBatch[i].first.tableName, fullBatch[i].first.tableName)
            val a = fullBatch[i].second.zAxis
            val b = filteredBatch[i].second.zAxis
            for (r in a.indices) {
                for (c in a[r].indices) {
                    assertEquals(b[r][c], a[r][c], 1e-9, "cell ($r,$c) of ${fullBatch[i].first.tableName}")
                }
            }
        }
        for (sw in listOf(1, 2)) {
            val gas = fullBatch.first { it.first.tableName == "PFI share normal op HOM warm Gasoline $sw" }.second
            assertEquals(0.25, gas.zAxis[0][0], 0.005, "switch $sw pools switch 1 row @ 100% load")
            assertEquals(0.50, gas.zAxis[0][1], 0.005, "switch $sw pools switchless row @ 160% load")
        }
    }

    @Test
    fun `average-temperature table on unlogged switch keeps higher cells and raises lower cells`() {
        val tables = ds1Tables(
            switches = listOf(1, 2, 4),
            avgInitBySwitch = mapOf(2 to shareMap(z00 = 0.40, z01 = 0.10, z10 = 0.40, z11 = 0.10)),
        )
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)
        val log = twoSwitchLog(ethanolPct = 0.0)

        val batch = buildPfiShareWriteBatch(
            catalog = catalog,
            tables = tables,
            policy = policy,
            targetSwitches = listOf(1, 2, 4),
            logData = log,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        ).associate { it.first.tableName to it.second }

        val avgGas2 = batch.getValue("PFI share normal op HOM avg temp Gasoline 2")
        assertEquals(0.40, avgGas2.zAxis[0][0], 0.005, "existing 0.40 > pooled 0.25 must stay 0.40")
        assertEquals(0.50, avgGas2.zAxis[0][1], 0.005, "existing 0.10 < pooled 0.50 must rise to 0.50")
    }

    @Test
    fun `a row of unknown blend converts by the constants of the table's own fuel`() {
        val tables = ds1Tables(
            switches = listOf(1, 4),
            gdiGasBySwitch = mapOf(1 to 0.032, 4 to 0.040),
            gdiEthBySwitch = mapOf(1 to 0.048, 4 to 0.072),
        )
        val log = mapOf(
            Header.RPM_COLUMN_HEADER to listOf(4000.0),
            Header.ENGINE_LOAD_HEADER to listOf(100.0),
            Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0),
            Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(8.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0),
            Header.MAP_SWITCH_HEADER to listOf(1.0),
        )

        val batch = buildPfiShareWriteBatch(
            catalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables),
            tables = tables,
            policy = policy,
            targetSwitches = listOf(1, 4),
            logData = log,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        ).associate { it.first.tableName to it.second }

        // Gasoline 4: 8.0 * 0.040 / 0.032 = 10.0 ms -> 1 - 6.0 / 10.0 = 40 %.
        // Ethanol 4: 8.0 * 0.072 / 0.048 = 12.0 ms -> 1 - 6.0 / 12.0 = 50 %. Switch 1 keeps the logged 8.0 ms, 25 %.
        assertEquals(0.40, batch.getValue("PFI share normal op HOM warm Gasoline 4").zAxis[0][0], 0.005)
        assertEquals(0.50, batch.getValue("PFI share normal op HOM warm Ethanol 4").zAxis[0][0], 0.005)
        assertEquals(0.25, batch.getValue("PFI share normal op HOM warm Gasoline 1").zAxis[0][0], 0.005)
        assertEquals(0.25, batch.getValue("PFI share normal op HOM warm Ethanol 1").zAxis[0][0], 0.005)
    }

    @Test
    fun `stock definition native warm and average-temperature writes stay unchanged with map-switch column`() {
        val nativeWarm = tableDef("PFI share normal op HOM warm", "InjSys_facPrtnPfiGdiHomNrmWrm_GM", 0x1000) to shareMap()
        val nativeAvg = tableDef("PFI share normal op HOM avg temp", "InjSys_facPrtnPfiGdiHomNrmMid_GM", 0x1200) to
            shareMap(z00 = 0.40, z01 = 0.10, z10 = 0.40, z11 = 0.10)
        val tables = listOf(nativeWarm, nativeAvg)
        val catalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)
        val log = twoSwitchLog(ethanolPct = 0.0)

        val batch = buildPfiShareWriteBatch(
            catalog = catalog,
            tables = tables,
            policy = policy,
            targetSwitches = emptyList(),
            logData = log,
            useLoggedDi = true,
            targetDi = 6.0,
            loadBins = loadBins,
            fallbackPortKrkte = 0.24,
            fallbackDirectKrkte = 0.032,
            pressure = alreadyCompensated,
            lambda = 1.0,
            deadTime = 0.0,
            diWindowDeg = null,
        ).associate { it.first.tableName to it.second }

        val warm = batch.getValue("PFI share normal op HOM warm")
        val avg = batch.getValue("PFI share normal op HOM avg temp")
        assertEquals(0.25, warm.zAxis[0][0], 0.005)
        assertEquals(0.50, warm.zAxis[0][1], 0.005)
        assertEquals(0.40, avg.zAxis[0][0], 0.005)
        assertEquals(0.50, avg.zAxis[0][1], 0.005)
    }
}
