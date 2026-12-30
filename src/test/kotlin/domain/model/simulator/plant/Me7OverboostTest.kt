package domain.model.simulator.plant

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.coverage.CoverageSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Me7OverboostTest {
    private val rpms = arrayOf(2000.0, 4000.0, 7000.0)

    private fun curve(vararg values: Double) = Map3d(rpms.copyOf(), arrayOf(0.0), arrayOf(values.toTypedArray()))

    private fun constant(value: Double) = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(value)))

    private fun cutThreshold(mbar: Double) =
        Map3d(arrayOf(1000.0, 3000.0), arrayOf(0.0), arrayOf(arrayOf(mbar, mbar)))

    private fun table(name: String, map: Map3d, address: Int, unit: String = "", eq: String = "X"): Pair<TableDefinition, Map3d> {
        val x = AxisDefinition("x", 0, 0, map.xAxis.size, 16, 1, map.xAxis.size, "", "X", "X", emptyList())
        val y = AxisDefinition("y", 0, 0, map.yAxis.size, 16, map.yAxis.size, 1, "", "X", "X", emptyList())
        val z = AxisDefinition("z", 0, address, map.xAxis.size * map.yAxis.size, 16, map.yAxis.size, map.xAxis.size, unit, eq, eq, emptyList())
        return TableDefinition(name, "", x, y, z) to map
    }

    private val protection = listOf(
        table("LDORXN", curve(110.0, 130.0, 100.0), 0x1100, "%"),
        table("TULV1", constant(0.125), 0x1200, "s"),
    )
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
    ): EcuCalibrationSnapshot = EcuCalibrationSnapshot.fromMapList(
        tables, platform, "fixture", profile = null, hack5120 = false,
    ).copy(
        ldrxn = tune.ldrxn, kfurl = tune.kfurl, kfpbrk = tune.kfpbrk, kffwtbr = tune.kffwtbr,
        fwftbrta = tune.fwftbrta, kfdluls = cutThreshold(50.0),
    )

    private val pull = SimulationConditions(
        startRpm = 3000.0, endRpm = 6000.0, initialPressureMbar = 2900.0, baroMbar = 1013.0, iatC = 0.0,
    )

    @Test
    fun sustainedOverboost() {
        val candidate = snapshot(protection)
        val base = candidate.copy(kfdluls = cutThreshold(5000.0))
        val result = ClosedLoopEngineSimulator.compareBins(plant, base, candidate, pull)
        val limited = result.candidateResult.steps
        val free = result.baseResult.steps
        val mark = limited.indexOfFirst { it.overboostCut }
        assertEquals(7, mark, "0.125 s has elapsed first at the 0.14 s step")
        assertEquals(free.take(mark + 1), limited.take(mark + 1).map { it.copy(overboostCut = false) })
        assertTrue(limited[mark + 1].rlsolPct in 120.0..125.0, "the next step uses the LDORXN curve")
        assertFalse(limited[mark + 1].torqueCapped)
        assertTrue(limited[mark + 1].rlTruePct < free[mark + 1].rlTruePct)

        fun at(steps: List<SimulatedStep>, value: (SimulatedStep) -> Double): Double {
            val rpm = 3600.0
            val (before, after) = steps.zipWithNext().first { (a, b) -> a.rpm < rpm && b.rpm >= rpm }
            val share = (rpm - before.rpm) / (after.rpm - before.rpm)
            return value(before) + share * (value(after) - value(before))
        }
        assertTrue(at(limited) { it.rlTruePct } < at(free) { it.rlTruePct }, "true load at matched rpm")
        assertTrue(at(limited) { it.pvdksMbar } < at(free) { it.pvdksMbar }, "actual boost at matched rpm")
        assertTrue(free.none { it.overboostCut })
        val repeated = ClosedLoopEngineSimulator.compareBins(plant, candidate, base, pull)
        assertEquals(limited, repeated.baseResult.steps)
        assertEquals(free, repeated.candidateResult.steps)
        assertEquals(CoverageSource.FromBin("LDORXN", 0x1100L),
            result.candidateCoverage.entries.single { it.name == "LDORXN" }.source)
        val revisedCurve = table("LDORXN", curve(100.0, 120.0, 90.0), 0x1100, "%")
        assertTrue(ClosedLoopEngineSimulator.compareBins(plant, base, snapshot(listOf(revisedCurve, protection[1])), pull)
            .mapChanges.any { it.mapName == "LDORXN" })
    }

    private fun loggedPull(
        times: List<Double>,
        pressure: Double = 2900.0,
        request: Double = 2000.0,
        missingPressure: Boolean = false,
    ): LoggedWotPull {
        val rows = times.mapIndexed { i, time ->
            logs.first().copy(
                timeSec = time, rpm = 3000.0 + 100.0 * i, actualMapMbar = pressure, iatC = 0.0,
                requestedMapMbar = 2000.0,
                observed = RawObservations(
                    prePressureMbar = if (missingPressure) Double.NaN else pressure,
                    boostRequestMbar = request,
                    manifoldRequestMbar = 2000.0,
                ),
            )
        }
        return LoggedWotPull(rows, 3, rows.first().rpm, rows.last().rpm, times.last(), "fixture.csv")
    }

    private fun replay(calibration: EcuCalibrationSnapshot, logged: LoggedWotPull): List<SimulatedStep> =
        ClosedLoopEngineSimulator.replayPullOverLoggedRpm(plant, calibration, logged, calibration).steps

    private fun thresholds(vararg values: Double): Map3d {
        val grid = Array(values.size) { 3000.0 + 100.0 * it }
        return Map3d(grid, arrayOf(1000.0, 3000.0), Array(2) { values.toTypedArray() })
    }

    @Test
    fun irregularTimerAndLatch() {
        val times = listOf(0.0, 0.03125, 0.078125, 0.125, 0.203125, 0.25, 0.3125, 0.375)
        val candidate = snapshot(protection).copy(kfdluls = thresholds(50.0, 50.0, 50.0, 50.0, 5000.0, 5000.0, 5000.0, 5000.0))
        // The log runs 100 hPa over its own request while the simulator initially runs below its higher request.
        val logged = loggedPull(times, pressure = 1800.0, request = 1700.0)
        val cut = replay(candidate, logged)
        assertTrue(cut.take(3).all { it.ldeMbar > 0.0 })
        assertEquals(listOf(3), cut.indices.filter { cut[it].overboostCut }, "exact delay, then deviation clears")
        assertEquals(194.0, cut[2].rlsolPct, 1e-9)
        assertEquals(123.0, cut[3].rlsolPct, 1e-9, "cut starts on the recorded diagnosis row")
        assertEquals(124.0, cut[4].rlsolPct, 1e-9)
        assertEquals(127.0, cut.last().rlsolPct, 1e-9, "the cap stays latched and is read at the current rpm")

        val highCap = protection.drop(1) + table("LDORXN", curve(300.0, 300.0, 300.0), 0x1100, "%")
        val unchanged = replay(snapshot(highCap).copy(kfdluls = candidate.kfdluls), logged)
        assertEquals(cut[3].timeSec, unchanged.first { it.overboostCut }.timeSec)
        assertTrue(unchanged.all { it.rlsolPct == 194.0 && !it.torqueCapped }, "LDORXN cannot raise demand")
    }

    @Test
    fun theCapCannotExtendItsOwnDiagnosis() {
        val candidate = snapshot(protection)
        fun simulate(cal: EcuCalibrationSnapshot, conditions: SimulationConditions = pull) =
            ClosedLoopEngineSimulator.simulatePull(plant, cal, conditions, cal).steps
        val free = simulate(candidate.copy(kfdluls = cutThreshold(5000.0)))
        val (mark, next) = free[7] to free[8]
        val clearLimit = (-next.ldeMbar + 100.0).coerceAtLeast(50.0)
        val fault = Map3d(
            arrayOf(free.first().rpm, mark.rpm, next.rpm, 7000.0), arrayOf(1000.0, 3000.0),
            Array(2) { arrayOf(50.0, 50.0, clearLimit, 5000.0) },
        )
        val capped = simulate(candidate.copy(kfdluls = fault), pull.copy(endRpm = next.rpm + 1.0))
        assertTrue(capped[8].rlsolPct < free[8].rlsolPct)
        assertTrue(-capped[8].ldeMbar > clearLimit, "the capped controller sees enough deviation to retrigger")
        assertEquals(listOf(7), capped.indices.filter { capped[it].overboostCut })
    }

    @Test
    fun aReplayUsesItsOwnPressureRequest() {
        val times = List(9) { it * 0.05 }
        val candidate = snapshot(protection)
        val logged = loggedPull(times, request = 2900.0)
        val free = replay(candidate.copy(kfdluls = cutThreshold(5000.0)), logged)
        assertTrue(free.take(6).all { -it.ldeMbar > 50.0 }, "the model overruns its own request")
        val replayed = replay(candidate, logged)
        assertTrue(replayed.none { it.overboostCut }, "the recorded pressure stays below the recorded threshold")
        assertEquals(free, replayed)
    }

    @Test
    fun aReplayCannotInferMissingPressureSignals() {
        val times = List(9) { it * 0.05 }
        val candidate = snapshot(protection)
        val missingSignals = listOf(
            loggedPull(times, request = Double.NaN), loggedPull(times, missingPressure = true),
        )
        for (logged in missingSignals) {
            val free = replay(candidate.copy(kfdluls = cutThreshold(5000.0)), logged)
            assertTrue(free.take(6).all { -it.ldeMbar > 50.0 })
            val replayed = replay(candidate, logged)
            assertTrue(replayed.none { it.overboostCut }, "no exact recorded request or pre-throttle pressure")
            assertEquals(free, replayed)
        }
    }

    @Test
    fun dynamicBacktestUsesTheLoggedFaultSpeed() {
        val times = List(9) { it * 0.05 }
        val candidate = snapshot(protection)
        val cleanLog = loggedPull(times, request = 2900.0)
        val faultLog = loggedPull(times, request = 2000.0)
        fun duration(cal: EcuCalibrationSnapshot, recorded: LoggedWotPull) =
            PlantBacktestValidator.evaluateOnPull(plant, recorded, cal).predictedDurationSec
        val free = duration(candidate.copy(kfdluls = cutThreshold(5000.0)), cleanLog)
        assertEquals(free, duration(candidate, cleanLog), 1e-9)
        assertTrue(duration(candidate, faultLog) > free, "the time prediction slows only after a recorded cut")
    }

    @Test
    fun shortExcursion() {
        val times = listOf(0.0, 0.0625, 0.109375, 0.1875, 0.25, 0.296875, 0.34375)
        val candidate = snapshot(protection).copy(kfdluls = thresholds(50.0, 50.0, 5000.0, 50.0, 50.0, 5000.0, 5000.0))
        val logged = loggedPull(times)
        val free = replay(candidate.copy(kfdluls = cutThreshold(5000.0)), logged)
        assertTrue(-free[1].ldeMbar > 50.0 && -free[4].ldeMbar > 50.0)
        assertEquals(free, replay(candidate, logged), "two short excursions separated by one clear step")
    }

    @Test
    fun markOnlyWithMissingMapOrTimer() {
        val missingCurve = snapshot(protection.drop(1))
        val missingTimer = snapshot(protection.take(1))
        for (cal in listOf(missingCurve, missingTimer)) {
            val withMark = ClosedLoopEngineSimulator.compareBins(plant, cal.copy(kfdluls = cutThreshold(5000.0)), cal, pull)
            assertNotNull(withMark.candidateResult.metrics.overboostCutRpm)
            assertEquals(withMark.baseResult.steps, withMark.candidateResult.steps.map { it.copy(overboostCut = false) })
            val source = withMark.candidateCoverage.entries.single { it.name == "LDORXN" }.source
            if (cal === missingCurve) assertEquals(CoverageSource.NotModelled("overboost mark only"), source)
            else assertEquals(CoverageSource.FromBin("LDORXN", 0x1100L, "not applied, no TULV1"), source)
        }
    }

    @Test
    fun otherFamilies() {
        for (family in listOf(EcuPlatform.MED9, EcuPlatform.MED17, EcuPlatform.MOTRONIC)) {
            val cal = snapshot(protection).copy(platform = family)
            val plain = snapshot(protection.drop(1)).copy(platform = family)
            val result = ClosedLoopEngineSimulator.compareBins(plant, plain, cal, pull)
            assertEquals(result.baseResult.steps, result.candidateResult.steps, family.name)
            assertEquals(result.baseCoverage, result.candidateCoverage, family.name)
        }
    }
}
