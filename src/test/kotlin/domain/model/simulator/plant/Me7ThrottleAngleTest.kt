package domain.model.simulator.plant

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.logplotter.PlotterRun
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.replay.SimulatedLogs
import domain.port.CalibrationMapSlot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Me7ThrottleAngleTest {
    private val rpms = arrayOf(2000.0, 4000.0, 7000.0)

    private fun curve(vararg values: Double) = Map3d(rpms.copyOf(), arrayOf(0.0), arrayOf(values.toTypedArray()))

    private fun constant(value: Double) = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(value)))

    private fun table(name: String, map: Map3d, address: Int, unit: String = "", eq: String = "X"): Pair<TableDefinition, Map3d> {
        val x = AxisDefinition("x", 0, 0, map.xAxis.size, 16, 1, map.xAxis.size, "", "X", "X", emptyList())
        val y = AxisDefinition("y", 0, 0, map.yAxis.size, 16, map.yAxis.size, 1, "", "X", "X", emptyList())
        val z = AxisDefinition("z", 0, address, map.xAxis.size * map.yAxis.size, 16, map.yAxis.size, map.xAxis.size, unit, eq, "X", emptyList())
        return TableDefinition(name, "", x, y, z) to map
    }

    private val tune = EcuCalibrationSnapshot(
        label = "fixture", platform = EcuPlatform.ME7,
        ldrxn = curve(194.0, 194.0, 194.0),
        kfurl = curve(0.1, 0.1, 0.1),
        kfpbrk = constant(1.0),
        kffwtbr = constant(0.0),
        fwftbrta = Map3d(arrayOf(-20.0, 20.0), arrayOf(0.0), arrayOf(arrayOf(1.0, 1.0))),
        displacementLiters = 2.7, cylinders = 6,
    )
    private val logs by lazy { listOf(25.0, 50.0, 75.0).flatMap { TestTurbo().pull(it).samples } }
    private val plant by lazy { EnginePlantCalibrator.calibrate(logs, tune).copy(intakeRise = null) }

    private fun snapshot(
        tables: List<Pair<TableDefinition, Map3d>>,
        platform: EcuPlatform = EcuPlatform.ME7,
        slots: Map<String, MapAssignment> = emptyMap(),
        hack5120: Boolean = false,
    ): EcuCalibrationSnapshot = EcuCalibrationSnapshot.fromMapList(
        tables, platform, "fixture", profile = null, selectedMaps = slots, hack5120 = hack5120,
    ).copy(
        ldrxn = tune.ldrxn, kfurl = tune.kfurl, kfpbrk = tune.kfpbrk, kffwtbr = tune.kffwtbr,
        fwftbrta = tune.fwftbrta,
    )

    private val pull = SimulationConditions(
        startRpm = 3000.0, endRpm = 6000.0, initialPressureMbar = 2900.0, baroMbar = 1013.0, iatC = 0.0,
    )

    private val angleInputs = listOf(
        table("KFPRG", curve(60.0, 60.0, 60.0), 0x2100, "hPa"),
        table("KUMSRL", constant(0.001), 0x2200),
        table("KUMSRL (litres)", constant(2.7), 0x2200, "l"),
        table("KLAF", Map3d(arrayOf(0.0), arrayOf(0.5, 0.75, 0.875, 0.95, 1.0),
            arrayOf(arrayOf(1.0), arrayOf(0.9), arrayOf(0.65), arrayOf(0.5), arrayOf(0.0))), 0x2300),
        table("KFWDKMSN", Map3d(arrayOf(200.0, 400.0), arrayOf(2000.0, 4000.0),
            arrayOf(arrayOf(20.0, 40.0), arrayOf(30.0, 60.0))), 0x2400, "%"),
        table("WDKUGDN", curve(80.0, 84.0, 88.0), 0x2500, "%"),
    )
    private val boundary = table("PSPVDKUG", constant(75.0), 0x2600, "%", "X*0.0030517578125")

    private fun simulated(cal: EcuCalibrationSnapshot, initial: Double) =
        ClosedLoopEngineSimulator.simulatePull(plant, cal, pull.copy(initialPressureMbar = initial), cal)

    @Test
    fun public551mBinSuppliesThrottleMaps() {
        val stock = Stock551m.snapshot
        val result = ClosedLoopEngineSimulator.compareBins(Stock551m.plant, stock, stock, pull)
        val addresses = mapOf(
            "KUMSRL" to 0x10D6CL, "KLAF" to 0x14766L, "KFWDKMSN" to 0x1BEF6L,
            "WDKUGDN" to 0x14B56L, "KFPRG" to 0x1BD2EL,
        )
        for ((name, address) in addresses) {
            val source = result.candidateCoverage.entries.singleOrNull { it.name == name }?.source
            assertEquals(address, (source as? CoverageSource.FromBin)?.address, name)
        }
        val closing = result.candidateResult.steps.filter { it.throttleCloses }
        assertTrue(closing.isNotEmpty())
        assertTrue(closing.all { it.throttlePct in 0.0..<100.0 })
    }

    @Test
    fun plotterShowsBilinearOpeningOnBothSides() {
        val cal = snapshot(angleInputs)
        val revisedMap = table("KFWDKMSN", Map3d(arrayOf(200.0, 400.0), arrayOf(2000.0, 4000.0),
            arrayOf(arrayOf(16.0, 32.0), arrayOf(24.0, 48.0))), 0x2400, "%")
        val candidate = snapshot(angleInputs.filterNot { it.first.tableName == "KFWDKMSN" } + revisedMap)
        val result = ClosedLoopEngineSimulator.compareBins(plant, cal, candidate, pull.copy(initialPressureMbar = 2500.0))
        assertEquals(listOf("KFWDKMSN"), result.mapChanges.map { it.mapName })
        val tables = PlotterRun(
            "fixture", "run",
            PlotterRun.table(PlotterRun.BASE_ID, "Base", 0, EcuPlatform.ME7, result.baseResult),
            PlotterRun.table(PlotterRun.CANDIDATE_ID, "Candidate", 1, EcuPlatform.ME7, result.candidateResult,
                mapOf(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to "plate_pct")),
        ).tables
        for ((i, angle) in listOf("wdkba", "plate_pct").withIndex()) {
            val throttle = tables[i].channels.single { it.name == angle }.values
            val closing = tables[i].channels.single { it.name == "sim_throttleCloses" }.values
            assertTrue(closing.any { it == 1.0 } && closing.any { it == 0.0 })
            for (row in closing.indices) {
                if (closing[row] == 1.0) assertTrue(throttle[row] in 0.0..<100.0, "closing row $row")
                else assertEquals(100.0, throttle[row], 0.0)
            }
            // 194% at 3000 rpm = 582 kg/h. Ratio 0.80 gives KLAF 0.80. Density factor 2500/1013 at 0 C.
            // Normalized 294.783 kg/h. At 3000 rpm the 200 and 400 kg/h cells are 25% and 50% in
            // the base and 20% and 40% in the candidate.
            assertEquals(listOf(36.847875, 29.4783)[i], throttle.first(), 1e-6)
        }
        assertEquals(result.baseResult.steps.size,
            SimulatedLogs.me7(result.baseResult).getValue(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER).size)
        val noUpperCurve = snapshot(angleInputs.filterNot { it.first.tableName == "WDKUGDN" })
        assertEquals(36.847875, simulated(noUpperCurve, 2500.0).steps.first().throttlePct, 1e-6)
        val warm = ClosedLoopEngineSimulator.simulatePull(plant, cal, pull.copy(initialPressureMbar = 2500.0, iatC = 27.0), cal)
        // At 27 C: pssol = 2191.868 hPa, KLAF = 0.6465055 and temperature factor = 0.953939.
        // The same requested mass becomes 382.384 kg/h normalized, for 47.798% opening at 3000 rpm.
        assertEquals(47.797977, warm.steps.first().throttlePct, 1e-6)
        for (map in listOf("KFPRG", "KUMSRL", "KLAF", "KFWDKMSN", "WDKUGDN")) {
            val definition = angleInputs.single { it.first.tableName == map }.first
            assertEquals(CoverageSource.FromBin(map, definition.zAxis.address.toLong()),
                result.candidateCoverage.entries.single { it.name == map }.source)
        }
        assertEquals(CoverageSource.Defaulted("0.95"),
            result.candidateCoverage.entries.single { it.name == "PSPVDKUG" }.source)
    }

    @Test
    fun upperTravelUsesFileBoundaryAndCurve() {
        val cal = snapshot(angleInputs + boundary)
        val conditions = pull.copy(initialPressureMbar = 2000.0 / 0.875)
        val comparison = ClosedLoopEngineSimulator.compareBins(plant, cal, cal, conditions)
        val first = comparison.candidateResult.steps.first()
        assertTrue(first.throttleCloses)
        // 0.875 is halfway from the BIN's 0.75 boundary to 1. WDKUGDN at 3000 RPM is 82%.
        assertEquals(91.0, first.throttlePct, 1e-9)
        assertEquals(CoverageSource.FromBin("PSPVDKUG", 0x2600L),
            comparison.candidateCoverage.entries.single { it.name == "PSPVDKUG" }.source)
    }

    @Test
    fun missingAngleInput() {
        val required = listOf("KFPRG", "KUMSRL", "KLAF", "KFWDKMSN", "WDKUGDN")
        for (name in required) {
            val tables = angleInputs.filterNot { it.first.tableName == name } + boundary
            val run = simulated(snapshot(tables), 2000.0 / 0.875)
            assertTrue(run.steps.first().throttleCloses, name)
            assertTrue(run.steps.first().throttlePct.isNaN(), name)
            assertNull(SimulatedLogs.me7(run)[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER])
            val plotted = PlotterRun.table(PlotterRun.BASE_ID, "Base", 0, EcuPlatform.ME7, run)
            assertTrue(plotted.channels.single { it.name == "wdkba" }.values.first().isNaN(), name)
        }
        for (name in required - "WDKUGDN") {
            val tables = angleInputs.filterNot { it.first.tableName == name }
            val first = simulated(snapshot(tables), 2500.0).steps.first()
            assertTrue(first.throttleCloses && first.throttlePct.isNaN(), name)
        }
    }

    @Test
    fun assignedViewsAndPhysicalPressureScale() {
        val stockKfprg = table("KFPRG", curve(30.0, 30.0, 30.0), 0x2100, "hPa", "0.0390625 * X")
        val decoded5120 = table("KFPRG (5120)", curve(60.0, 60.0, 60.0), 0x2100, "hPa", "0.078125 * X")
        val preferred = table("Assigned throttle", angleInputs.single { it.first.tableName == "KFWDKMSN" }.second, 0x2700, "%")
        val competing = table("KFWDKMSN", Map3d(arrayOf(200.0, 400.0), arrayOf(2000.0, 4000.0),
            arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0))), 0x2800, "%")
        val slots = mapOf(CalibrationMapSlot.KFWDKMSN.storageKey to MapAssignment(preferred.first.tableName, "", "%"))
        val tables = angleInputs.filterNot { it.first.tableName == "KFPRG" } + listOf(stockKfprg, decoded5120, preferred, competing)
        for (views in listOf(tables, tables - decoded5120)) {
            val cal = snapshot(views, slots = slots, hack5120 = true)
            val result = ClosedLoopEngineSimulator.compareBins(plant, cal, cal, pull.copy(initialPressureMbar = 2500.0))
            assertEquals(2000.0, result.candidateResult.steps.first().pssolMbar, 1e-9)
            assertEquals(36.847875, result.candidateResult.steps.first().throttlePct, 1e-6)
            assertEquals(CoverageSource.FromBin(preferred.first.tableName, 0x2700L),
                result.candidateCoverage.entries.single { it.name == "KFWDKMSN" }.source)
        }
        assertTrue(simulated(snapshot(tables, hack5120 = true), 2500.0).steps.first().throttlePct.isNaN())
        val invalidBoundary = table("PSPVDKUG", constant(110.0), 0x2600, "%", "X*0.0030517578125")
        assertTrue(simulated(snapshot(angleInputs + invalidBoundary), 2500.0).steps.first().throttlePct.isNaN())
        assertTrue(simulated(snapshot(angleInputs + boundary + invalidBoundary), 2500.0).steps.first().throttlePct.isNaN())
    }

    @Test
    fun ambiguousKfprgNeedsAnAssignmentForThrottle() {
        val other = table("KFPRG (alternate)", curve(80.0, 80.0, 80.0), 0x2900, "hPa")
        val tables = angleInputs + other
        val unassigned = simulated(snapshot(tables), 2500.0).steps.first()
        assertTrue(unassigned.throttleCloses)
        assertTrue(unassigned.throttlePct.isNaN())

        val slots = mapOf(CalibrationMapSlot.KFPRG.storageKey to MapAssignment("KFPRG", "", "hPa"))
        val assigned = simulated(snapshot(tables, slots = slots), 2500.0).steps.first()
        assertEquals(36.847875, assigned.throttlePct, 1e-6)
    }

    @Test
    fun otherFamilies() {
        for (family in listOf(EcuPlatform.MED9, EcuPlatform.MED17, EcuPlatform.MOTRONIC)) {
            val cal = snapshot(angleInputs + boundary).copy(platform = family)
            val plain = snapshot(angleInputs.take(1)).copy(platform = family)
            val result = ClosedLoopEngineSimulator.compareBins(plant, plain, cal, pull)
            assertEquals(result.baseResult.steps, result.candidateResult.steps, family.name)
            assertEquals(result.baseCoverage, result.candidateCoverage, family.name)
            assertTrue(result.candidateResult.steps.none { it.throttleCloses }, family.name)
        }
    }
}
