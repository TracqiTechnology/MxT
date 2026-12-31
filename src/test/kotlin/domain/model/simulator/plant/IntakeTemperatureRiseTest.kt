package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import domain.model.simulator.coverage.CoverageSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The intake temperature climbs through a what-if pull as it did in the car's logged pulls. */
class IntakeTemperatureRiseTest {

    private val pulls by lazy { PlantLogLoader.segmentWotPulls(Stock551m.samples) }

    /** [pull]'s logged intake temperature [sec] seconds after its first row. */
    private fun loggedAt(pull: LoggedWotPull, sec: Double): Double {
        val rows = pull.samples.map { it.timeSec - pull.samples.first().timeSec to it.iatC }
        val after = rows.indexOfFirst { it.first >= sec }
        if (after <= 0) return if (after == 0) rows.first().second else rows.last().second
        val (t0, a) = rows[after - 1]
        val (t1, b) = rows[after]
        return a + (b - a) * (sec - t0) / (t1 - t0)
    }

    @Test
    fun `a what-if pull from a logged pull's first temperature follows that pull within the fit's error`() {
        val reported = assertNotNull(IntakeTemperatureRise.fit(pulls)).errorC
        var told = 0.0
        var flat = 0.0
        for (pull in pulls) {
            val others = Stock551m.plant.copy(intakeRise = assertNotNull(IntakeTemperatureRise.fit(pulls - pull)))
            val start = pull.samples.first().iatC
            val conditions = ClosedLoopEngineSimulator.defaultConditionsFor(others).copy(iatC = start, gear = pull.gear.coerceIn(2, 5))
            val steps = ClosedLoopEngineSimulator.simulatePull(others, Stock551m.snapshot, conditions).steps
            val during = steps.filter { it.timeSec <= pull.durationSec }
            val miss = during.map { abs(it.iatC - loggedAt(pull, it.timeSec)) }.average()

            // The fit's error is taken over the log's rows and this over the run's steps.
            assertTrue(miss <= reported + 0.25, "${pull.sourceFile}: $miss over $reported")
            told += miss
            flat += during.map { abs(start - loggedAt(pull, it.timeSec)) }.average()
        }
        assertTrue(told < flat, "the rise misses by ${told / pulls.size} °C, a constant temperature by ${flat / pulls.size}")
    }

    @Test
    fun `with too few logged pulls the temperature stays put and the list says so`() {
        assertNull(IntakeTemperatureRise.fit(pulls.take(IntakeTemperatureRise.MIN_PULLS - 1)))
        val without = Stock551m.plant.copy(intakeRise = null)
        val result = ClosedLoopEngineSimulator.compareBins(without, Stock551m.snapshot, Stock551m.snapshot)

        assertEquals(setOf(result.baseResult.conditions.iatC), result.baseResult.steps.map { it.iatC }.toSet())
        val entry = result.baseCoverage.entries.single { it.name == "intake temperature rise" }
        assertEquals(CoverageSource.NotModelled("constant through the pull"), entry.source)
        assertTrue(ClosedLoopEngineSimulator.compareBins(Stock551m.plant, Stock551m.snapshot, Stock551m.snapshot)
            .baseCoverage.entries.none { it.name == "intake temperature rise" })
    }

    /** Six pulls whose air warms 2 °C a second: 25 °C at the start gives 31 °C after three seconds. */
    @Test
    fun `the rise is what the logged pulls show`() {
        val warming = listOf(20.0, 30.0, 40.0, 50.0, 60.0, 70.0).map { duty ->
            TestTurbo().pull(duty) { it.copy(iatC = 15.0 + 2.0 * it.timeSec) }
        }
        val plant = EnginePlantCalibrator.calibrate(warming.flatMap { it.samples }, Stock551m.snapshot)
        val conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(iatC = 25.0)
        val steps = ClosedLoopEngineSimulator.simulatePull(plant, Stock551m.snapshot, conditions).steps

        assertEquals(31.0, steps.first { it.timeSec >= 3.0 - 1e-9 }.iatC, 0.05)
        assertEquals(31.0, ClosedLoopEngineSimulator.simulatePull(plant, Stock551m.snapshot, conditions).toMe7LogMap()
            .getValue(data.contract.Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER)[150], 0.05)
    }

    /**
     * DS1 logs as MED17 cars write them. [iat] is the temperature at a time into the pull, or null for none on that row;
     * [before] is a part-throttle row ahead of the pull, by seconds, with its own reading.
     */
    private fun ds1(dir: File, name: String, iat: ((Double) -> Double)?, before: Pair<Double, Double>? = null): File {
        val header = "Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),Load rel(rl_w)(%),Pres pre throt(pvdg1_w)(hPa)," +
            "Baro(pu_w)(hPa),LDR duty cycle(ldtvm_w)(%),Intake air temp(tans)(C)"
        val rows = mutableListOf("DS1 firmware:test,WUAZZZTEST0000004,VAG MED17_1_62,Modified,Last flash:test.bin", header)
        before?.let { (sec, reading) -> rows += "%.3f,2000,10,30,1000,1000,0,%.2f".format(Locale.ROOT, 100.0 - sec, reading) }
        for (i in 0..80) {
            val t = i * 0.05
            val reading = iat?.let { "%.2f".format(Locale.ROOT, it(t)) } ?: ""
            rows += "%.3f,%.1f,100,150,%.1f,1000,50,%s".format(Locale.ROOT, 100.0 + t, 2500.0 + 600.0 * t, 1800.0 + 100.0 * t, reading)
        }
        return File(dir, name).apply { writeText(rows.joinToString("\n")) }
    }

    private fun med17Pulls(files: List<File>) = PlantLogLoader.segmentWotPulls(PlantLogLoader.loadFiles(files, EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT))

    @Test
    fun `DS1 pulls without an intake temperature, or with a stale one, take no part in the fit`(@TempDir dir: File) {
        val without = (1..3).map { ds1(dir, "none-$it.csv", null) } +
            // Read once, 40 s before the pull: too old to say anything about it.
            ds1(dir, "stale.csv", null, before = 40.0 to 30.0)
        val pulls = med17Pulls(without)
        assertEquals(4, pulls.size)
        assertNull(IntakeTemperatureRise.fit(pulls))

        val calibration = EcuCalibrationSnapshot(label = "med17", platform = EcuPlatform.MED17, displacementLiters = 2.5, cylinders = 5)
        val plant = EnginePlantCalibrator.calibrate(pulls.flatMap { it.samples }, calibration)
        val result = ClosedLoopEngineSimulator.compareBins(plant, calibration, calibration)
        assertEquals(setOf(result.baseResult.conditions.iatC), result.baseResult.steps.map { it.iatC }.toSet())
        val entry = result.baseCoverage.entries.single { it.name == "intake temperature rise" }
        assertEquals(CoverageSource.NotModelled("constant through the pull"), entry.source)
    }

    @Test
    fun `DS1 pulls without an intake temperature do not water down the rise the others show`(@TempDir dir: File) {
        val warming = (1..4).map { n -> ds1(dir, "warm-$n.csv", { 20.0 + n + 1.0 * it }) }
        val without = (1..5).map { ds1(dir, "none-$it.csv", null) }

        // 1 °C a second, so 3 °C three seconds in.
        assertEquals(3.0, assertNotNull(IntakeTemperatureRise.fit(med17Pulls(warming + without))).at(3.0), 0.05)
    }
}
