package domain.model.simulator.plant

import data.adapter.PlantSimulationGateway
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.coverage.IgnitionRequest
import domain.model.simulator.coverage.LoggedInputs
import domain.model.simulator.coverage.SimulatedFigure
import domain.model.simulator.coverage.SimulatedEcu
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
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

    /** UMDYLDR switches on boost under the request; the simulator's own floor under the I gain acts on boost over it. */
    @Test
    fun `UMDYLDR does not change how an overshoot is unwound`() {
        // Boost passes this request at about 3700 rpm and goes on rising.
        fun over(umdyldr: Double) = run(stock.copy(ldrxn = curve(150.0), umdyldr = umdyldr)).steps.filter { it.ldeMbar < 0.0 }
        val low = over(100.0)

        val between = low.filter { it.ldeMbar < -100.0 && it.ldeMbar > -200.0 }
        assertTrue(between.first().lditvPct - between.last().lditvPct > 10.0, "the pull has to unwind the I-term between the two thresholds")
        assertEquals(low.map { it.lditvPct }, over(200.0).map { it.lditvPct })
    }

    private fun limited(tvldmx: Double, lddimxn: Double?, lddimnn: Double?) = stock.copy(
        kfldimx = flat(arrayOf(0.0, 4000.0), 40.0),
        kfldiopu = flat(arrayOf(500.0, 1100.0), 5.0),
        kfldiwl = flat(arrayOf(0.0, 10.0), 0.0),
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

    // ── The I-term limit's terms ────────────────────────────────

    /** The stock car's plant with the intake temperature held, so every step has the same limit. */
    private val steady by lazy {
        plant.copy(intakeRise = null, fueling = plant.fueling.copy(refBatteryVolts = 14.0))
    }

    private val kfldimx by lazy { table("KFLDIMX", flat(arrayOf(0.0, 4000.0), 40.0)) }
    private val lddimxn by lazy { table("LDDIMXN", curve(3.0)) }

    /** -6 % at the run's 25 °C charge air. */
    private val ldiata by lazy {
        table("LDIATA", Map3d(arrayOf(0.0, 20.0, 30.0, 80.0), arrayOf(0.0), arrayOf(arrayOf(0.0, -6.0, -6.0, -12.0))))
    }
    private val outsideAir by lazy { table("BstCtl_rIntglLimAmbT_M", flat(arrayOf(-20.0, 80.0), 9.0)) }

    private fun altitude(map: Map3d = flat(arrayOf(500.0, 1100.0), 50.0)) = table("KFLDIOPU", map)

    /** Over air mass since start (x) and start temperature (y); the warm engine's value is where both are highest. */
    private fun warmUp(warm: Double, hottestStart: Double = 90.0) = table(
        "KFLDIWL", Map3d(arrayOf(0.0, 10.0), arrayOf(0.0, hottestStart), arrayOf(arrayOf(0.0, -10.0), arrayOf(-20.0, warm)))
    )

    /** Over battery voltage in mV (x) and engine speed (y). */
    private val battery by lazy {
        table("KFLDIBS", Map3d(arrayOf(8000.0, 14000.0, 16000.0), rpms, Array(rpms.size) { arrayOf(9.0, 2.0, -3.0) }))
    }

    /** As MED17's definitions have it: a title saying "Code word", with the symbol in the description. */
    private fun codeword(value: Double): Pair<TableDefinition, Map3d> {
        val scalar = table("x", Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(value))))
        return scalar.first.copy(
            tableName = "Code word for application procedure KFLDIMX / KFLDIOPU", tableDescription = "CWLDIMX "
        ) to scalar.second
    }

    private val med17Terms by lazy { listOf(kfldimx, ldiata, altitude(), warmUp(-50.0), battery, lddimxn) }

    private fun snapshot(platform: EcuPlatform, tables: List<Pair<TableDefinition, Map3d>>) =
        EcuCalibrationSnapshot.fromMapList(tables, platform, label = "$platform limit terms")

    /** The one I-term limit every step of a pull has. */
    private fun limitOf(
        calibration: EcuCalibrationSnapshot, conditions: SimulationConditions = pull, engine: EnginePlantModel = steady
    ): Double {
        val limits = ClosedLoopEngineSimulator.simulatePull(engine, calibration, conditions, referenceBase = stock)
            .steps.map { Math.round(it.kfldimxLimitPct * 1e6) / 1e6 }.distinct()
        return limits.single()
    }

    private fun entries(calibration: EcuCalibrationSnapshot, logs: LoggedInputs = LoggedInputs()) =
        (EcuModules.forPlatform(calibration.platform).simulator as SimulatedEcu).coverage(calibration, logs)
            .entries.associateBy { it.name }

    private fun note(calibration: EcuCalibrationSnapshot, name: String) =
        (entries(calibration).getValue(name).source as CoverageSource.FromBin).note

    @Test
    fun `MED17 adds LDIATA, KFLDIOPU, KFLDIWL and KFLDIBS to KFLDIMX and reads no outside-air table`() {
        val calibration = snapshot(EcuPlatform.MED17, med17Terms + outsideAir)

        // 40 - 6 + 50 - 50 + 2, and 3 above it.
        assertEquals(39.0, limitOf(calibration))
        val listed = entries(calibration)
        for (name in listOf("LDIATA", "KFLDIOPU", "KFLDIWL", "KFLDIBS")) {
            assertNull((listed.getValue(name).source as CoverageSource.FromBin).note, name)
        }
        assertTrue("BstCtl_rIntglLimAmbT_M" !in listed)
    }

    @Test
    fun `KFLDIBS is read the same with engine speed on either axis`() {
        val volts = arrayOf(8000.0, 14000.0, 16000.0)
        val turned = table("KFLDIBS", Map3d(rpms, volts, arrayOf(arrayOf(9.0, 9.0), arrayOf(2.0, 2.0), arrayOf(-3.0, -3.0))))
        fun limitAt(kfldibs: Pair<TableDefinition, Map3d>, refVolts: Double) = limitOf(
            snapshot(EcuPlatform.MED17, listOf(kfldimx, ldiata, altitude(), warmUp(-50.0), kfldibs, lddimxn)),
            engine = steady.copy(fueling = steady.fueling.copy(refBatteryVolts = refVolts))
        )

        for (kfldibs in listOf(battery, turned)) {
            assertEquals(39.0, limitAt(kfldibs, 14.0), "${kfldibs.second.xAxis.toList()}")
            assertEquals(46.0, limitAt(kfldibs, 8.0), "${kfldibs.second.xAxis.toList()}")
        }
    }

    @Test
    fun `MED17 adds neither of KFLDIOPU and KFLDIWL where it has only one, and says which it left out`() {
        val noWarmUp = snapshot(EcuPlatform.MED17, listOf(kfldimx, ldiata, altitude(), battery, lddimxn))
        val noAltitude = snapshot(EcuPlatform.MED17, listOf(kfldimx, ldiata, warmUp(-50.0), battery, lddimxn))

        assertEquals(39.0, limitOf(noWarmUp))
        assertEquals("not applied, no KFLDIWL", note(noWarmUp, "KFLDIOPU"))
        assertTrue(entries(noWarmUp).getValue("KFLDIWL").source is CoverageSource.Defaulted)
        assertEquals(39.0, limitOf(noAltitude))
        assertEquals("not applied, no KFLDIOPU", note(noAltitude, "KFLDIWL"))
    }

    @Test
    fun `ME7 takes KFLDIOPU alone only where it is near zero at its highest pressure at every speed`() {
        // Over ambient pressure 500 and 1100 hPa; at 800 the two count the same.
        fun alone(slowTop: Double, fastTop: Double) = snapshot(
            EcuPlatform.ME7,
            listOf(kfldimx, altitude(Map3d(arrayOf(500.0, 1100.0), rpms, arrayOf(arrayOf(8.0, slowTop), arrayOf(8.0, fastTop)))), lddimxn)
        )
        val high = pull.copy(baroMbar = 800.0)

        assertEquals(47.0, limitOf(alone(0.0, 0.0), high))
        assertNull(note(alone(0.0, 0.0), "KFLDIOPU"))
        assertEquals(47.2, limitOf(alone(0.4, 0.4), high))
        assertEquals(43.0, limitOf(alone(0.6, 0.6), high))
        assertEquals(43.0, limitOf(alone(0.0, 2.0), high))
        assertEquals("not applied, no KFLDIWL", note(alone(0.0, 2.0), "KFLDIOPU"))
    }

    @Test
    fun `KFLDIOPU and KFLDIWL go in only with a warm engine`() {
        fun calibration(hottestStart: Double) =
            snapshot(EcuPlatform.ME7, listOf(kfldimx, altitude(flat(arrayOf(500.0, 1100.0), 8.0)), warmUp(-5.0, hottestStart), lddimxn))
        fun limitAt(coolant: Double, hottestStart: Double = 90.0) = limitOf(calibration(hottestStart), pull.copy(coolantC = coolant))

        assertEquals(46.0, limitAt(70.0))
        assertEquals(43.0, limitAt(69.0))
        // A map that ends below 70 °C is warm from its own highest start temperature.
        assertEquals(46.0, limitAt(60.0, hottestStart = 60.0))
        assertEquals(43.0, limitAt(55.0, hottestStart = 60.0))
    }

    @Test
    fun `CWLDIMX changes what the coverage list says and not the limit`() {
        val ambient = snapshot(EcuPlatform.MED17, med17Terms + codeword(0.0))
        val baseBoost = snapshot(EcuPlatform.MED17, med17Terms + codeword(1.0))
        val absent = snapshot(EcuPlatform.MED17, med17Terms)

        for (calibration in listOf(ambient, baseBoost, absent)) assertEquals(39.0, limitOf(calibration))
        assertNull(note(ambient, "CWLDIMX"))
        assertEquals("no base boost, KFLDIMX read from ambient", note(baseBoost, "CWLDIMX"))
        assertEquals(CoverageSource.Defaulted("0"), entries(absent).getValue("CWLDIMX").source)
    }

    @Test
    fun `the list names the warm engine and the 14 V assumed where no log has the coolant temperature or battery voltage`() {
        val calibration = snapshot(EcuPlatform.MED17, med17Terms)
        val assumed = entries(calibration)
        assertEquals(CoverageSource.Defaulted("warm engine"), assumed.getValue("coolant temperature (log)").source)
        assertEquals(CoverageSource.Defaulted("14.0 V"), assumed.getValue("battery voltage (log)").source)

        val logged = entries(calibration, LoggedInputs(coolant = true, batteryVolts = true))
        assertTrue("coolant temperature (log)" !in logged && "battery voltage (log)" !in logged)
        // With the pair left out and no KFLDIBS, neither signal is behind anything.
        val neither = entries(snapshot(EcuPlatform.MED17, listOf(kfldimx, altitude())))
        assertTrue("coolant temperature (log)" !in neither && "battery voltage (log)" !in neither)
    }

    @Test
    fun `a replayed pull takes the logged coolant temperature and battery voltage`() {
        val calibration = snapshot(EcuPlatform.MED17, listOf(kfldimx, ldiata, altitude(), warmUp(-40.0), battery, lddimxn))
        fun limit(coolant: Double, volts: Double): Double {
            val logged = TestTurbo().pull(50.0) { it.copy(coolantC = coolant, batteryVolts = volts, iatC = 25.0) }
            return ClosedLoopEngineSimulator.replayPullOverLoggedRpm(steady, calibration, logged, referenceBase = stock)
                .steps.map { Math.round(it.kfldimxLimitPct * 1e6) / 1e6 }.distinct().single()
        }

        assertEquals(49.0, limit(90.0, 14.0))
        // Cold: 40 - 6 + 2 + 3.
        assertEquals(39.0, limit(40.0, 14.0))
        assertEquals(56.0, limit(90.0, 8.0))
    }

    @Test
    fun `the coolant temperature and battery voltage count as logged when the log has their columns`(@TempDir dir: File) {
        val calibration = snapshot(EcuPlatform.MED17, med17Terms)
        fun assumed(name: String, header: String, values: String): List<String> {
            val csv = File(dir, name).apply {
                writeText(
                    "TimeStamp,nmot,wdkba,pus_w,pvdks_w,rlsol_w,rl_w$header\n" +
                        (0 until 100).joinToString("\n") { "${it * 0.05},${2000 + it * 40},100,1013,1800,150,150$values" } + "\n"
                )
            }
            val fitted = EnginePlantCalibrator.calibrate(PlantLogLoader.loadFiles(listOf(csv), EcuPlatform.ME7), stock)
            return ClosedLoopEngineSimulator.compareBins(fitted, calibration, calibration).baseCoverage.entries
                .map { it.name }.filter { it == "coolant temperature (log)" || it == "battery voltage (log)" }
        }

        assertEquals(emptyList(), assumed("both.csv", ",tmot,ub", ",90,13.8"))
        assertEquals(listOf("coolant temperature (log)", "battery voltage (log)"), assumed("neither.csv", "", ""))
    }

    @Test
    fun `MED9 and Motronic limit the I-term as before, whatever warm-up and battery maps the definition has`() {
        fun calibration(platform: EcuPlatform, imx: Double = 40.0) = snapshot(
            platform,
            listOf(table("KFLDIMX", flat(arrayOf(0.0, 4000.0), imx)), ldiata, altitude(), warmUp(-40.0), battery, lddimxn)
        )
        val external = steady.copy(turbo = steady.turbo.copy(isExternalBoostControl = true))

        // MED9 adds KFLDIOPU and LDDIMXN; Motronic reads neither. Neither reads LDIATA.
        assertEquals(93.0, limitOf(calibration(EcuPlatform.MED9)))
        assertEquals(40.0, limitOf(calibration(EcuPlatform.MOTRONIC)))
        for (platform in listOf(EcuPlatform.MED9, EcuPlatform.MOTRONIC)) {
            assertEquals(40.0, limitOf(calibration(platform), engine = external), platform.name)
            assertEquals(0.0, limitOf(calibration(platform, imx = 0.0), engine = external), platform.name)
        }
    }

    @Test
    fun `an external boost controller's limit takes the same terms on MED17`() {
        val external = steady.copy(turbo = steady.turbo.copy(isExternalBoostControl = true))
        fun calibration(imx: Double) = snapshot(
            EcuPlatform.MED17,
            listOf(table("KFLDIMX", flat(arrayOf(0.0, 4000.0), imx)), ldiata, altitude(), warmUp(-50.0), battery, lddimxn)
        )

        // 40 - 6 + 50 - 50 + 2; no I-term, so no LDDIMXN above it.
        assertEquals(36.0, limitOf(calibration(40.0), engine = external))
        assertEquals(0.0, limitOf(calibration(0.0), engine = external))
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
    fun `zero KFDLULS still marks sustained boost above the request`() {
        val steps = run(withCut(0.0, debounceSec = 0.1), overboosted).steps.take(6)
        assertTrue(steps.all { it.ldeMbar < 0.0 }, "the fixture must sustain overshoot throughout TULV1")
        assertEquals(listOf(false, false, false, false, false, true), steps.map { it.overboostCut })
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

    /** A log at full throttle: [rows] of (rpm, B_kfzk), or of rpm alone where the log has no such column. */
    private fun log(dir: File, name: String, rows: List<Pair<Double, Int?>>): File {
        val bit = rows.first().second != null
        return File(dir, name).apply {
            writeText(
                "TimeStamp,nmot,wdkba,pus_w,pvdks_w,rlsol_w,rl_w" + (if (bit) ",B_kfzk" else "") + "\n" +
                    rows.mapIndexed { i, (rpm, on) -> "${i * 0.05},$rpm,100,1013,1800,150,150" + (on?.let { ",$it" } ?: "") }
                        .joinToString("\n") + "\n"
            )
        }
    }

    private fun requestAfter(files: List<File>): (Double) -> Double {
        val calibration = stock.copy(ldrxn = curve(150.0), ldrxnzk = curve(120.0), kftarx = null, kftarxzk = null)
        val fitted = EnginePlantCalibrator.calibrate(PlantLogLoader.loadFiles(files, EcuPlatform.ME7), calibration)
        return { rpm -> me7.simulator.computeTargetLoadCeiling(rpm, 25.0, calibration, calibration, fitted, pull).uncappedTarget }
    }

    @Test
    fun `a speed logged with the knock fallback off keeps LDRXN, and so does a speed no log reaches`(@TempDir dir: File) {
        val rows = listOf(3750.0 to 1, 4000.0 to 0, 4250.0 to 1).flatMap { (rpm, on) -> List(5) { rpm to on } }
        val request = requestAfter(listOf(log(dir, "fallback.csv", rows)))

        assertEquals(120.0, request(3750.0), 1e-9)
        assertEquals(150.0, request(4000.0), 1e-9)
        assertEquals(120.0, request(4250.0), 1e-9)
        assertEquals(150.0, request(3000.0), 1e-9)
        assertEquals(150.0, request(5000.0), 1e-9)
    }

    @Test
    fun `the coverage list calls LDRXNZK and KFTARXZK applied only where half the rows at a speed show the fallback`(@TempDir dir: File) {
        val calibration = stock.copy(ldrxn = curve(150.0), ldrxnzk = curve(120.0), kftarxzk = assertNotNull(stock.kftarx))
        fun notes(name: String, bitRowsOfFiveBySpeed: List<Pair<Double, Int>>): List<String?> {
            val rows = bitRowsOfFiveBySpeed.flatMap { (rpm, on) -> List(5) { rpm to if (it < on) 1 else 0 } }
            val fitted = EnginePlantCalibrator.calibrate(
                PlantLogLoader.loadFiles(listOf(log(dir, name, rows)), EcuPlatform.ME7), calibration
            )
            val entries = ClosedLoopEngineSimulator.compareBins(fitted, calibration, calibration).baseCoverage.entries
            return listOf("LDRXNZK", "KFTARXZK").map { map ->
                (entries.single { it.name == map }.source as CoverageSource.FromBin).note
            }
        }

        assertEquals(
            listOf<String?>("read, not applied", "read, not applied"),
            notes("minority.csv", listOf(3750.0 to 2, 4000.0 to 1, 4250.0 to 2))
        )
        assertEquals(listOf<String?>(null, null), notes("majority.csv", listOf(3750.0 to 2, 4000.0 to 3, 4250.0 to 2)))
    }

    @Test
    fun `a log without B_kfzk says nothing about the knock fallback`(@TempDir dir: File) {
        val request = requestAfter(
            listOf(log(dir, "bit.csv", List(5) { 3000.0 to 1 }), log(dir, "no-bit.csv", List(20) { 3000.0 to null }))
        )

        assertEquals(120.0, request(3000.0), 1e-9)
    }

    // ── Cam angle column ────────────────────────────────────────

    @Test
    fun `the simulation reads the cam angle from the column Setup names`(@TempDir dir: File) {
        val csv = File(dir, "cam.csv").apply {
            writeText(
                "TimeStamp,nmot,wdkba,pus_w,pvdks_w,rlsol_w,rl_w,cam_kw\n" +
                    (0 until 100).joinToString("\n") { "${it * 0.05},${2000 + it * 40},100,1013,1800,150,150,22" } + "\n"
            )
        }
        val kfurl = Map3d(arrayOf(0.0, 22.0), rpms, Array(rpms.size) { arrayOf(0.100, 0.120) })
        val tables = listOf(table("KFURL", kfurl))

        val gateway = PlantSimulationGateway()
        val named = gateway.runComparison(request(tables, csv), "cam_kw")
        assertEquals(22.0, assertNotNull(named.plant.airflow.camAngleAt(4000.0), "no cam angle read"), 1e-9)
        assertTrue(named.candidateCoverage.entries.none { it.name == "cam angle (log)" })
        // The same gateway reads the logs again under another name.
        assertNull(gateway.runComparison(request(tables, csv), "wnwsrm_w").plant.airflow.camAngleAt(4000.0))
    }

    private fun table(name: String, map: Map3d, address: Int = 0x1000): Pair<TableDefinition, Map3d> =
        TableDefinition(
            name, name,
            AxisDefinition("x", 0, 0, map.xAxis.size, 16, 1, map.xAxis.size, "", "X", "X", emptyList()),
            AxisDefinition("y", 0, 0, map.yAxis.size, 16, map.yAxis.size, 1, "", "X", "X", emptyList()),
            AxisDefinition("z", 0, address, map.xAxis.size * map.yAxis.size, 16, map.yAxis.size, map.xAxis.size, "", "X", "X", emptyList())
        ) to map

    private fun request(tables: List<Pair<TableDefinition, Map3d>>, log: File) = SimulationRunRequest(
        platform = EcuPlatform.ME7, hack5120 = false, hasOpenCar = false, openCarProfileName = null, allProfiles = emptyList(),
        primaryDisplacementLiters = 2.7, primaryNumCylinders = 6, activeBinFile = null, activeTables = tables,
        activeDefinitions = emptyList(), baseChoice = null, candidateChoice = null, baseRevisionNumber = null,
        effectiveLogs = listOf(SimulationLogRef("log", "sha", 0, log)), useCarHistory = false, sameEcuLogsByRevision = emptyMap(),
        baroOverrideMbar = null, iatOverrideC = null, injectorFlowRatio = 1.0, targetLoadOverridePct = null, gear = 0,
        ds1MapSwitchLabel = "Gasoline 0"
    )

    // ── What stands in ──────────────────────────────────────────

    @Test
    fun `with no KFLDIMX the list gives the ceiling the I-term really stops at`() {
        val calibration = limited(45.0, lddimxn = null, lddimnn = null).copy(kfldimx = null, kfldiopu = null, kfldiwl = null)
        val result = ClosedLoopEngineSimulator.compareBins(plant, calibration, calibration, pull.copy(targetLoadOverridePct = 300.0))

        assertEquals(45.0, result.candidateResult.steps.maxOf { it.kfldimxLimitPct }, 1e-9)
        val entry = result.candidateCoverage.entries.single { it.name == "KFLDIMX" }
        assertEquals("45.0 % (TVLDMX)", (entry.source as CoverageSource.Defaulted).value)
    }

    @Test
    fun `the floor under the I-term on overshoot is in the list, and marks the boost figures`() {
        fun coverage(platform: EcuPlatform) =
            (EcuModules.forPlatform(platform).simulator as SimulatedEcu).coverage(stock, LoggedInputs())

        for (platform in listOf(EcuPlatform.ME7, EcuPlatform.MOTRONIC)) {
            val entry = coverage(platform).entries.single { it.name == "I-term unwind on overshoot" }
            assertEquals(
                CoverageSource.Defaulted("at least 0.5 × dynamic I past 6.0 % of setpoint, at least 50.0 mbar"),
                entry.source, platform.name
            )
            assertTrue(SimulatedFigure.BOOST in entry.figures)
        }
        // MED9's one-mode controller has none.
        assertTrue(coverage(EcuPlatform.MED9).entries.none { it.name == "I-term unwind on overshoot" })
    }

    // ── Dual injection ──────────────────────────────────────────

    @Test
    fun `a dual-injection BIN lists both injector constants with their definitions`() {
        fun scalar(name: String, value: Double, address: Int) =
            table(name, Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(value))), address)
        val both = EcuCalibrationSnapshot.fromMapList(
            listOf(scalar("KRKATEPFI", 0.11, 0x2000), scalar("KRKATE", 0.07, 0x3000)), EcuPlatform.MED17, label = "dual"
        )
        val entries = (EcuModules.forPlatform(EcuPlatform.MED17).simulator as SimulatedEcu)
            .coverage(both, LoggedInputs()).entries.filter { it.name.startsWith("KRKTE") }

        assertEquals(
            listOf("KRKTE_PFI" to CoverageSource.FromBin("KRKATEPFI", 0x2000), "KRKTE_GDI" to CoverageSource.FromBin("KRKATE", 0x3000)),
            entries.map { it.name to it.source }
        )
    }

    // ── MED9 ────────────────────────────────────────────────────

    @Test
    fun `MED9 takes its I-term limits from the BIN`() {
        val med9 = EcuModules.forPlatform(EcuPlatform.MED9)
        fun scalar(name: String, value: Double) = table(name, Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(value))))
        val snapshot = EcuCalibrationSnapshot.fromMapList(
            listOf(
                table("KFLDIMX", flat(arrayOf(0.0, 4000.0), 40.0)), table("KFLDIOPU", flat(arrayOf(500.0, 1100.0), 5.0)),
                table("LDDIMXN", curve(3.0)), table("LDDIMNN", curve(10.0)), scalar("TVLDMX", 45.0), scalar("UMDYLDR", 200.0)
            ),
            EcuPlatform.MED9, label = "MED9 limits"
        )
        val result = ClosedLoopEngineSimulator.compareBins(plant, snapshot, snapshot, pull.copy(targetLoadOverridePct = 300.0))

        // 40 + 5 + 3, under a ceiling of 45.
        assertEquals(45.0, result.candidateResult.steps.maxOf { it.kfldimxLimitPct }, 1e-9)
        assertTrue(result.candidateResult.steps.all { it.wgdcPct <= 45.0 })
        val sources = result.candidateCoverage.entries.associate { it.name to it.source }
        for (name in listOf("KFLDIOPU", "LDDIMXN", "LDDIMNN", "TVLDMX")) assertTrue(sources[name] is CoverageSource.FromBin, "$name ${sources[name]}")
        // The MED9 controller simulated has one mode: there is no threshold or stationary gain to take.
        assertEquals(med9.platform, snapshot.platform)
        for (name in listOf("UMDYLDR", "LDRQ0S", "LDRQ1ST")) {
            assertEquals(CoverageSource.NotModelled("one-mode controller"), sources[name], name)
        }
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
