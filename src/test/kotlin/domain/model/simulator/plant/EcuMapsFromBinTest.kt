package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.coverage.IgnitionRequest
import domain.model.simulator.coverage.SimulatedEcu
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Each map the simulated ECU now takes from the BIN changes what it does the way the ECU would. */
class EcuMapsFromBinTest {

    private val me7 = EcuModules.forPlatform(EcuPlatform.ME7)
    private val ecu = me7.simulator as SimulatedEcu
    private val rpms = arrayOf(1000.0, 7000.0)
    private val plant by lazy { Stock551m.plant }
    private val stock by lazy { Stock551m.snapshot }
    private val pull by lazy { SimulationConditions(startRpm = 2500.0, endRpm = 6000.0) }

    private fun curve(value: Double) = Map3d(arrayOf(0.0), rpms, Array(rpms.size) { arrayOf(value) })

    private fun flat(x: Array<Double>, value: Double) = Map3d(x, rpms, Array(rpms.size) { Array(x.size) { value } })

    private fun run(calibration: EcuCalibrationSnapshot, conditions: SimulationConditions = pull) =
        ClosedLoopEngineSimulator.simulatePull(plant, calibration, conditions, referenceBase = stock)

    // ── Boost controller ────────────────────────────────────────

    @Test
    fun `the controller turns dynamic only past UMDYLDR`() {
        // A turbo that makes 600 mbar with the wastegate shut, so a request above that is one the controller holds.
        val logs = listOf(20.0, 40.0, 60.0).flatMap { TestTurbo().pull(it).samples }
        val modest = EnginePlantCalibrator.calibrate(logs, stock)
        // The request steps up in the middle of the pull, after the boost has once caught up.
        val stepped = Map3d(arrayOf(0.0), arrayOf(1000.0, 4400.0, 4500.0, 7000.0), arrayOf(arrayOf(150.0), arrayOf(150.0), arrayOf(191.0), arrayOf(191.0)))
        fun backToDynamic(umdyldr: Double) =
            ClosedLoopEngineSimulator.simulatePull(modest, stock.copy(ldrxn = stepped, umdyldr = umdyldr), pull, referenceBase = stock)
                .steps.zipWithNext()
                .count { (a, b) -> a.pidMode == PidSimulator.PidMode.QUASI_STATIONARY && b.pidMode == PidSimulator.PidMode.DYNAMIC }

        assertTrue(backToDynamic(1.0) > 0, "the pull has to return to dynamic mode for this to show anything")
        assertEquals(0, backToDynamic(5000.0))
    }

    private fun limited(tvldmx: Double, lddimxn: Double?, lddimnn: Double?) = stock.copy(
        kfldimx = flat(arrayOf(0.0, 4000.0), 40.0),
        kfldiopu = flat(arrayOf(500.0, 1100.0), 5.0),
        imxAmbOffset = null,
        lddimxn = lddimxn?.let(::curve),
        lddimnn = lddimnn?.let(::curve),
        tvldmx = tvldmx
    )

    @Test
    fun `the I-term stops at KFLDIMX plus KFLDIOPU plus LDDIMXN`() {
        val steps = run(limited(95.0, lddimxn = 3.0, lddimnn = null), pull.copy(targetLoadOverridePct = 300.0)).steps
        for (step in steps) assertEquals(48.0, step.kfldimxLimitPct, 1e-9)
        assertEquals(48.0, steps.maxOf { it.lditvPct }, 1e-9)
    }

    @Test
    fun `TVLDMX bounds the I-term limit`() {
        val steps = run(limited(45.0, lddimxn = 3.0, lddimnn = null), pull.copy(targetLoadOverridePct = 300.0)).steps
        assertEquals(45.0, steps.maxOf { it.lditvPct }, 1e-9)
        assertTrue(steps.all { it.wgdcPct <= 100.0 && it.kfldimxLimitPct <= 45.0 })
    }

    @Test
    fun `the I-term does not fall more than LDDIMNN below its need`() {
        val steps = run(limited(95.0, lddimxn = 3.0, lddimnn = 10.0)).steps
        assertTrue(steps.all { it.lditvPct >= 35.0 - 1e-9 }, "lowest ${steps.minOf { it.lditvPct }}")

        val unread = run(limited(95.0, lddimxn = null, lddimnn = null)).steps
        for (step in unread) assertEquals(45.0, step.kfldimxLimitPct, 1e-9)
        assertTrue(unread.first().lditvPct < 35.0)
    }

    // ── Overboost cut ───────────────────────────────────────────

    /** A pull that starts far above its request, so there is an overshoot to diagnose. */
    private val overboosted by lazy { pull.copy(initialPressureMbar = 2900.0) }

    private fun withCut(mbar: Double?, debounceSec: Double = 0.0) = stock.copy(
        kfdluls = mbar?.let { flat(arrayOf(0.0, 3000.0), it) },
        tulv1 = debounceSec
    )

    @Test
    fun `overshoot past KFDLULS marks the steps and the speed the cut starts at`() {
        val over = run(withCut(100.0), overboosted)
        assertTrue(-over.steps.first().ldeMbar > 100.0, "the pull has to start over the cut for this to show anything")
        assertEquals(over.steps.map { -it.ldeMbar > 100.0 }, over.steps.map { it.overboostCut })
        assertEquals(2500.0, assertNotNull(over.metrics.overboostCutRpm), 1e-9)

        val compared = ClosedLoopEngineSimulator.compareBins(plant, withCut(5000.0), withCut(100.0), overboosted)
        assertTrue(compared.highlights.any { "KFDLULS" in it && "2500" in it }, "${compared.highlights}")
        assertNull(compared.baseResult.metrics.overboostCutRpm)
    }

    @Test
    fun `the cut waits TULV1`() {
        // 20 ms plant steps: 0.1 s of overshoot has passed on the sixth step.
        val cut = run(withCut(100.0, debounceSec = 0.1), overboosted).steps.map { it.overboostCut }
        assertEquals(listOf(false, false, false, false, false, true), cut.take(6))
    }

    @Test
    fun `without KFDLULS no cut is marked and the list says so`() {
        val none = run(withCut(null), overboosted)
        assertTrue(none.steps.none { it.overboostCut })
        assertNull(none.metrics.overboostCutRpm)
        val entry = ClosedLoopEngineSimulator.compareBins(plant, stock, withCut(null)).candidateCoverage
            .entries.single { it.name == "KFDLULS" }
        assertTrue(entry.source is CoverageSource.NotModelled, "${entry.source}")
    }

    // ── KFURL and KFPRG at the cam angle ────────────────────────

    private fun pressuresAt(rpm: Double, camByRpm: DoubleArray?): EcuCalibrationSnapshot.() -> Double? = {
        val logged = plant.copy(airflow = plant.airflow.copy(camAngleByRpm = camByRpm))
        me7.simulator.computeTargetPressures(
            rpm, 150.0, 1800.0, 1013.0, 25.0, 90.0, this, toMe7CalibrationSet(), logged, pull
        ).ecuKfurl
    }

    @Test
    fun `KFURL is read at the cam angle logged at each engine speed`() {
        val kfurl = Map3d(arrayOf(0.0, 22.0), rpms, Array(rpms.size) { arrayOf(0.100, 0.120) })
        val calibration = stock.copy(kfurl = kfurl)
        val cam = DoubleArray(plant.airflow.rpmGrid.size) { if (plant.airflow.rpmGrid[it] >= 4000.0) 22.0 else 0.0 }

        assertEquals(0.120, assertNotNull(pressuresAt(5000.0, cam)(calibration)), 1e-9)
        assertEquals(0.100, assertNotNull(pressuresAt(3000.0, cam)(calibration)), 1e-9)
        assertEquals(0.100, assertNotNull(pressuresAt(5000.0, null)(calibration)), 1e-9)

        val entry = ClosedLoopEngineSimulator
            .compareBins(plant.copy(airflow = plant.airflow.copy(camAngleByRpm = null)), calibration, calibration)
            .baseCoverage.entries.single { it.name == "cam angle (log)" }
        assertTrue(entry.source is CoverageSource.Defaulted, "${entry.source}")
    }

    @Test
    fun `MED17 reads KFURL at the logged cam angle too`() {
        val calibration = EcuCalibrationSnapshot(
            label = "MED17 cam rows", platform = EcuPlatform.MED17,
            kfurl = Map3d(arrayOf(0.0, 22.0), rpms, Array(rpms.size) { arrayOf(0.100, 0.120) })
        )
        val grid = plant.airflow.rpmGrid
        val switched = plant.copy(
            airflow = plant.airflow.copy(
                veScaleByRpm = DoubleArray(grid.size) { 1.0 }, med17FupsrlsByRpm = null,
                camAngleByRpm = DoubleArray(grid.size) { 22.0 }
            )
        )
        val kfurl = EcuModules.forPlatform(EcuPlatform.MED17).simulator.computeTargetPressures(
            5000.0, 150.0, 1800.0, 1013.0, 25.0, 90.0, calibration, calibration.toMe7CalibrationSet(), switched, pull
        ).ecuKfurl

        assertEquals(0.120, assertNotNull(kfurl), 1e-9)
    }

    @Test
    fun `the engine model is fitted and run at the same cam row as the ECU`() {
        // Cam at 22 degrees: KFPRG 300 mbar and KFURL 0.1, so the ECU's load is (ps - 300) x 0.1; 170 % at 2000 mbar.
        fun rows(atRest: Double, switched: Double) =
            Map3d(arrayOf(0.0, 22.0), rpms, Array(rpms.size) { arrayOf(atRest, switched) })
        val calibration = EcuCalibrationSnapshot(
            label = "two cam rows", platform = EcuPlatform.ME7, kfurl = rows(0.1, 0.1), kfprg = rows(0.0, 300.0)
        )
        val samples = (0 until 200).map { i ->
            EngineLogSample(
                timeSec = i * 0.05, rpm = 2000.0 + i * 20.0, throttlePct = 100.0, pedalPct = 100.0, baroMbar = 1013.0,
                requestedLoadPct = 170.0, actualLoadPct = 170.0, requestedMapMbar = 2000.0, actualMapMbar = 2000.0,
                wgdcPct = 50.0, gear = 3, camAngleDeg = 22.0, sourceFile = "cam.csv"
            )
        }
        val fitted = EnginePlantCalibrator.calibrate(samples, calibration)

        // Away from the fitted pressure: (1200 - 300) x 0.1.
        assertEquals(90.0, fitted.airflow.trueLoadPct(4000.0, 1200.0, 1013.0, 25.0, 90.0, calibration), 0.5)
    }

    // ── Knock fallback ──────────────────────────────────────────

    @Test
    fun `LDRXNZK limits the request only where the logs show the knock fallback`() {
        val calibration = stock.copy(ldrxn = curve(150.0), ldrxnzk = curve(120.0), kftarx = null, kftarxzk = null)
        fun requestWith(fallback: DoubleArray?) = me7.simulator.computeTargetLoadCeiling(
            4000.0, 25.0, calibration, calibration,
            plant.copy(airflow = plant.airflow.copy(knockFallbackByRpm = fallback)), pull
        ).uncappedTarget

        val always = DoubleArray(plant.airflow.rpmGrid.size) { 1.0 }
        assertEquals(120.0, requestWith(always), 1e-9)
        assertEquals(150.0, requestWith(null), 1e-9)

        val entry = ClosedLoopEngineSimulator.compareBins(plant, calibration, calibration).baseCoverage
            .entries.single { it.name == "LDRXNZK" }
        assertEquals("read, not applied", (entry.source as CoverageSource.FromBin).note)
    }

    // ── Ignition ────────────────────────────────────────────────

    private val twoCamMaps by lazy {
        stock.copy(
            kfzw = flat(arrayOf(10.0, 250.0), 10.0),
            kfzw2 = flat(arrayOf(10.0, 250.0), 14.0),
            kfzwwlnm = null, kfzwwlrl = null, fzwwlrln = null
        )
    }

    @Test
    fun `ME7 blends KFZW to KFZW2 by the cam factor`() {
        fun angleAt(factor: Double) =
            ecu.ignition(IgnitionRequest(4000.0, 150.0, factor, 25.0, 90.0, twoCamMaps)).beforeKnockDeg
        assertEquals(10.0, angleAt(0.0), 1e-9)
        assertEquals(12.0, angleAt(0.5), 1e-9)
        assertEquals(14.0, angleAt(1.0), 1e-9)
    }

    @Test
    fun `the simulated pull takes its angle from the cam state logged at each engine speed`() {
        val grid = plant.airflow.rpmGrid
        val switching = plant.copy(airflow = plant.airflow.copy(camFactorByRpm = DoubleArray(grid.size) { if (grid[it] >= 4000.0) 1.0 else 0.0 }))
        val steps = ClosedLoopEngineSimulator.simulatePull(switching, twoCamMaps, pull, referenceBase = twoCamMaps).steps
        val below = steps.filter { it.rpm < 3700.0 }
        val above = steps.filter { it.rpm > 4300.0 }
        assertTrue(below.isNotEmpty() && above.isNotEmpty())
        for (step in below) assertEquals(10.0, step.timingDeg, 1e-9, "${step.rpm}")
        for (step in above) assertEquals(14.0, step.timingDeg, 1e-9, "${step.rpm}")
    }
}
