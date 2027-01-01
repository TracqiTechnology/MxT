package domain.model.intaketemp

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.writer.BinWriter
import data.parser.xdf.XdfParser
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Expected loads are worked out from the stock 8D0907551M-0002 file by hand (its bytes and the 2019 XDF's equations, with
 * BGSRM's formula from the Funktionsrahmen), not with MxT's readers or its pressure model:
 *
 * LDRXN asks for 135.00 % at 5000 rpm, which needs 1570.3 hPa at 20.25 °C (KFURL 0.101, KFPRG 50, KFFWTBR 0.039,
 * FWFTBRTA 0.9532). The same 1570.3 hPa fill 139.77 % at 0 °C and 145.25 % at -20.25 °C. At 3000 rpm the file takes KFTARX
 * 0.9454 of LDRXN's 139.01 % at 20.25 °C, 131.42 % and 1578.9 hPa, which fill 136.01 % and 141.29 %. The tune's peak load
 * is LDRXN's highest value, 145.81 % at 1850 rpm.
 */
class IntakeTempCalibratorTest {
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private fun read(xdf: String) = File("example/me7/xdf/$xdf").inputStream().use { XdfParser.parseToList(it) }.second
        .let { definitions -> bin.inputStream().use { BinParser.parseToList(it, definitions) } }
    private val maps = read("8D0907551M-20190711.xdf")
    private val stock = EcuCalibrationSnapshot.fromMapList(maps, EcuPlatform.ME7, "stock")
    private val tables = IntakeTempTables.resolve(maps, maps.first { it.first.tableName == "KFZW" }, bin.readBytes())
    private val temps = listOf(-20.25, 0.0, 20.25, 39.75, 60.0, 80.25, 99.75, 120.0)
    private val rpms = listOf(1000.0, 1500.0, 2000.0, 2500.0, 3000.0, 4000.0, 5000.0, 6000.0)

    private fun analyze(
        rows: List<IntakeTempRow> = emptyList(), peak: Double? = null, cal: EcuCalibrationSnapshot = stock, t: IntakeTempTables = tables,
        edits: Map<LoadCell, Double> = emptyMap()
    ) = IntakeTempCalibrator.analyze(cal, t, rows, peak, edits = edits)

    private fun IntakeTempResult.factor(rpm: Double, iat: Double) = kftarx!!.proposed.zAxis[rpms.indexOf(rpm)][temps.indexOf(iat)]
    private fun IntakeTempResult.limit(rpm: Double, iat: Double) = limits[rpms.indexOf(rpm)][temps.indexOf(iat)]

    private fun pull(
        rpm: Double, iat: Double, n: Int = 20, load: Double = 130.0, map: Double = 1560.0, request: Double = 1560.0, duty: Double = 60.0,
        knock: Double = 0.0, ti: Double = Double.NaN
    ) = ColdLogs.rows(listOf(ColdLogs.pull(rpm, iat, n, load, map, request, duty, knock, ti)))

    @Test
    fun `without logs cold air gets the load that mild air's boost makes, up to the tune's own peak`() {
        val r = analyze()
        assertEquals(20.25, r.referenceC)
        assertEquals(145.808, r.peakLoadPct, 0.01)
        assertEquals(1.0353, r.factor(5000.0, 0.0), 5e-4)
        assertEquals(1.0759, r.factor(5000.0, -20.25), 5e-4)
        assertEquals(1.0810, r.factor(6000.0, -20.25), 5e-4)
        assertEquals(1.0399, r.factor(2500.0, -20.25), 5e-4)
        assertEquals(0.9784, r.factor(3000.0, 0.0), 5e-4)
        assertEquals(1.0164, r.factor(3000.0, -20.25), 5e-4)
        assertEquals(ColdLimit.SAME_BOOST, r.limit(3000.0, -20.25))
        assertEquals(1.0149, r.factor(2000.0, 0.0), 5e-4)
        // 150.64 % at 2000 rpm would be over the peak: 145.808 / 143.511.
        assertEquals(1.0160, r.factor(2000.0, -20.25), 5e-4)
        assertEquals(ColdLimit.PEAK_LOAD, r.limit(2000.0, -20.25))
    }

    @Test
    fun `mild and warm air and engine speeds below boost keep the file's own factors`() {
        val r = analyze()
        val kftarx = r.kftarx!!
        for (row in rpms.indices) for (col in temps.indices) {
            if (rpms[row] >= 2000.0 && temps[col] < 20.25) continue
            assertEquals(kftarx.current.zAxis[row][col], kftarx.proposed.zAxis[row][col], "${rpms[row]} rpm, ${temps[col]} °C")
            assertEquals(ColdLimit.UNCHANGED, r.limits[row][col])
        }
        assertEquals(0.9454, r.factor(3000.0, 20.25), 1e-4)
        assertEquals(0.8906, r.factor(5000.0, 99.75), 1e-4)
        assertEquals(1.2969, r.factor(1000.0, -20.25), 1e-4)
    }

    @Test
    fun `the page's requests are what the ECU asks for now and would ask for`() {
        val q = analyze().requests.single { it.rpm == 5000.0 }
        assertEquals(135.0, q.referenceLoadPct, 0.01)
        assertEquals(1570.3, q.referencePressure, 0.5)
        assertEquals(127.6, q.coldLoadPct, 0.05)
        assertEquals(1387.7, q.coldPressure, 0.5)
        assertEquals(145.25, q.proposedColdLoadPct, 0.05)
        assertEquals(1570.3, q.proposedColdPressure, 0.5)
        val cut = analyze().requests.single { it.rpm == 3000.0 }
        assertEquals(131.417, cut.referenceLoadPct, 0.02)
        assertEquals(1578.9, cut.referencePressure, 0.5)
        assertEquals(125.14, cut.coldLoadPct, 0.02)
        assertEquals(1411.0, cut.coldPressure, 0.5)
        assertEquals(141.285, cut.proposedColdLoadPct, 0.05)
    }

    @Test
    fun `the peak load is the tuner's to set, and never cuts into the tune itself`() {
        val open = analyze(peak = 160.0)
        assertEquals(1.0497, open.factor(2000.0, -20.25), 5e-4)
        assertEquals(ColdLimit.SAME_BOOST, open.limit(2000.0, -20.25))
        val low = analyze(peak = 137.0)
        assertEquals(137.0 / 139.011, low.factor(3000.0, -20.25), 1e-4)
        assertEquals(137.0 / 135.003, low.factor(5000.0, -20.25), 1e-4)
        // 2000 rpm has 141.27 % at 20.25 °C already, and cold air gets no less.
        assertEquals(low.factor(2000.0, 20.25), low.factor(2000.0, -20.25), 1e-9)
        assertTrue(low.notes.any { "137 %" in it && "at 2000 rpm" in it && "lower LDRXN" in it }, "${low.notes}")
        assertFalse(analyze().notes.any { "lower LDRXN" in it })
    }

    @Test
    fun `cold knock keeps the load at LDRXN where it was logged, and only there`() {
        val r = analyze(pull(4000.0, 2.0, knock = 3.75))
        assertEquals(1.0, r.factor(4000.0, -20.25), 1e-9)
        assertEquals(1.0, r.factor(4000.0, 0.0), 1e-9)
        assertEquals(ColdLimit.KNOCK, r.limit(4000.0, 0.0))
        assertEquals(1.0759, r.factor(5000.0, -20.25), 5e-4)
        assertEquals(ColdLimit.SAME_BOOST, analyze(pull(4000.0, 2.0, knock = 2.25)).limit(4000.0, 0.0))
        assertEquals(ColdLimit.SAME_BOOST, analyze(pull(4000.0, 25.0, knock = 6.0)).limit(4000.0, 0.0), "knock in warm air says nothing about cold air")
    }

    @Test
    fun `a tenth of the cold samples with knock holds the load, a stray one does not`() {
        fun limit(knocking: Int, of: Int) = analyze(pull(4000.0, 2.0, n = of - knocking) + pull(4000.0, 2.0, n = knocking, knock = 6.0)).limit(4000.0, 0.0)
        assertEquals(ColdLimit.SAME_BOOST, limit(1, 40))
        assertEquals(ColdLimit.SAME_BOOST, limit(3, 40))
        assertEquals(ColdLimit.KNOCK, limit(4, 40))
        assertEquals(ColdLimit.KNOCK, limit(3, 3), "a short pull that knocks is no less of a warning")
    }

    @Test
    fun `the notes name every engine speed whose knock in cold air nothing shows`() {
        val r = analyze(pull(4000.0, 2.0) + pull(5000.0, 2.0) + pull(6000.0, 2.0, n = 5) + pull(3000.0, 25.0))
        val note = r.notes.single { "not checked" in it }
        assertTrue("45 full-pedal samples below 15 °C" in note && "at 2000, 2500, 3000, 6000 rpm" in note, note)
        val all = analyze(rpms.drop(2).flatMap { pull(it, 2.0) })
        assertTrue(all.notes.none { "not checked" in it }, "${all.notes}")
    }

    /** The channels a tuner logs are his choice: a log without dwkrz shows no knock, and one without tans no temperature. */
    @Test
    fun `a log file's missing channels are not read as no knock and mild air`(@TempDir tmp: File) {
        val cold = ColdLogs.pull(4000.0, 2.0)
        fun of(vararg files: File) = analyze(IntakeTempLogs.load(files.toList(), EcuPlatform.ME7, { false }, LogHeaderConfig.DEFAULT))
        val logged = of(ColdLogs.csv(File(tmp, "a/knock.csv"), cold))
        assertTrue(logged.notes.any { "20 full-pedal samples" in it && "2000, 2500, 3000, 5000, 6000 rpm" in it }, "${logged.notes}")
        val blind = of(ColdLogs.csv(File(tmp, "b/blind.csv"), cold, "dwkrz"))
        assertTrue(blind.notes.any { "20 full-pedal samples" in it && "2000, 2500, 3000, 4000, 5000, 6000 rpm" in it }, "${blind.notes}")

        // Logs at 5 °C, and more of them at 30 °C that do not say so.
        val (at5, at30) = ColdLogs.density(-0.001).chunked(10)
        fun fit(vararg withoutWarm: String) = of(*(at5.mapIndexed { i, s -> ColdLogs.csv(File(tmp, "c${withoutWarm.size}/cold$i.csv"), s) } +
            at30.mapIndexed { i, s -> ColdLogs.csv(File(tmp, "c${withoutWarm.size}/warm$i.csv"), s, *withoutWarm) }).toTypedArray()).densityFit
        assertEquals(-0.001, assertNotNull(fit()).perC, 1e-4)
        assertNull(fit("tans"))
    }

    @Test
    fun `logs in two revisions' folders are two tunes, and neither spans the temperature alone`(@TempDir tmp: File) {
        val (at5, at30) = ColdLogs.density(-0.001).chunked(10)
        fun files(warm: String) = at5.mapIndexed { i, s -> ColdLogs.csv(File(tmp, "$warm/R1/cold$i.csv"), s) } + at30.mapIndexed { i, s -> ColdLogs.csv(File(tmp, "$warm/$warm/warm$i.csv"), s) }
        assertNotNull(analyze(IntakeTempLogs.load(files("R1"), EcuPlatform.ME7, { false }, LogHeaderConfig.DEFAULT)).densityFit)
        val apart = analyze(IntakeTempLogs.load(files("R2"), EcuPlatform.ME7, { false }, LogHeaderConfig.DEFAULT))
        assertNull(apart.densityFit)
        assertEquals(0, apart.fwftbrta!!.changedCells)
    }

    /** 5000 rpm gives an injector 24 ms per cycle, so 85 % is 20.4 ms; 19.5 ms at 130 % load leaves room up to 136.0 %. */
    @Test
    fun `the load stops where the injectors would pass 85 percent duty`() {
        val r = analyze(pull(5000.0, 25.0, ti = 19.5))
        assertEquals(136.0 / 135.003, r.factor(5000.0, -20.25), 1e-3)
        assertEquals(ColdLimit.INJECTORS, r.limit(5000.0, -20.25))
        val past = analyze(pull(5000.0, 25.0, ti = 22.0))
        assertEquals(1.0, past.factor(5000.0, -20.25), 1e-9)
        assertTrue(past.notes.any { "past a limit already (injectors) at 5000 rpm" in it }, "${past.notes}")
    }

    /** 2.7 l take in 2.7 x 1.2929 x 41.67 = 145.45 g/s at 5000 rpm and 100 %: 733 kg/h are 203.6 g/s, 139.99 %. */
    @Test
    fun `the load stops at the end of the airflow meter's curve and of KFMIRL`() {
        val meter = Map3d(arrayOf(0.0), arrayOf(0.0, 5.0), arrayOf(arrayOf(0.0), arrayOf(733.0)))
        val r = analyze(cal = stock.copy(mlhfm = meter))
        assertEquals(139.99 / 135.003, r.factor(5000.0, -20.25), 1e-3)
        assertEquals(ColdLimit.AIRFLOW_METER, r.limit(5000.0, -20.25))
        val kfmirl = Map3d(arrayOf(0.0, 100.0), arrayOf(1000.0, 7000.0), arrayOf(arrayOf(0.0, 141.0), arrayOf(0.0, 141.0)))
        val capped = analyze(cal = stock.copy(kfmirl = kfmirl))
        assertEquals(141.0 / 135.003, capped.factor(5000.0, -20.25), 1e-4)
        assertEquals(ColdLimit.LOAD_REQUEST, capped.limit(5000.0, -20.25))
    }

    /** A ratio of 1.5 is 1519.5 hPa at sea level: (1519.5 - 50) / (1570.3 - 50) of the 145.25 % that 1570.3 hPa fill at -20.25 °C. */
    @Test
    fun `the load stops where KFLDHBN ends the compressor's pressure ratio, at each temperature`() {
        val kfldhbn = Map3d(arrayOf(-20.25, 0.0, 20.25), arrayOf(1000.0, 7000.0), arrayOf(arrayOf(1.5, 2.0, 2.0), arrayOf(1.5, 2.0, 2.0)))
        val r = analyze(cal = stock.copy(kfldhbn = kfldhbn))
        assertEquals(140.40 / 135.003, r.factor(5000.0, -20.25), 1e-3)
        assertEquals(ColdLimit.PRESSURE_RATIO, r.limit(5000.0, -20.25))
        assertEquals(ColdLimit.SAME_BOOST, r.limit(5000.0, 0.0))
        val low = analyze(cal = stock.copy(kfldhbn = Map3d(kfldhbn).apply { zAxis.forEach { it[0] = 1.2 } }))
        assertEquals(1.0, low.factor(5000.0, -20.25), 1e-9, "never below mild air's load")
    }

    /**
     * KFLDIMX moves 0.1033 to 0.1307 % per hPa at the six engine speeds' requested boost, so that boost is worth a median
     * 62.8 % of duty; sqrt(293.4 / 252.9) = 1.0771 times the boost at -20.25 °C takes 4.84 % off the -0.64 % at 20.25 °C.
     */
    @Test
    fun `LDIATA takes out the boost the same duty adds in cold air`() {
        val r = analyze()
        val row = r.ldiata!!.proposed.zAxis[0]
        assertEquals(-5.48, row[0], 0.05)
        assertEquals(-2.93, row[1], 0.05)
        assertEquals(listOf(-0.64, 0.0, 0.64, 1.28, 1.92, 2.56), row.drop(2).map { Math.round(it * 100) / 100.0 })
        assertEquals(0, r.fwftbrta!!.changedCells)
    }

    /** 70 % of LDRXN needs less than 300 hPa of boost, where KFLDIMX's rows from 2000 to 6000 rpm hold 0 % up to 300 hPa. */
    @Test
    fun `LDIATA stays, and says why, where the wastegate's spring makes the boost by itself`() {
        val ldrxn = Map3d(stock.ldrxn!!).also { map -> map.zAxis.forEach { row -> row.indices.forEach { row[it] *= 0.7 } } }
        val ldiata = analyze(cal = stock.copy(ldrxn = ldrxn)).ldiata!!
        assertEquals(0, ldiata.changedCells)
        assertEquals("Unchanged: KFLDIMX gives no duty at the boost this file asks for, so there is nothing to take out.", ldiata.note)
    }

    @Test
    fun `LDIATA stays where KFLDIMX holds one duty at any boost, for that reason`() {
        val flat = Map3d(stock.kfldimx!!).also { map -> map.zAxis.forEach { row -> row.indices.forEach { row[it] = 40.0 } } }
        val ldiata = analyze(cal = stock.copy(kfldimx = flat)).ldiata!!
        assertEquals(0, ldiata.changedCells)
        assertEquals("Unchanged: KFLDIMX does not say how much duty a change of boost takes.", ldiata.note)
    }

    /** 0.2 % more boost per °C than density gives, down to the logs' 5 °C: 1.0771 x exp(0.002 x 15.25) takes 6.94 % off. */
    @Test
    fun `LDIATA takes out what the logs show when they show more`() {
        val r = analyze(densityLogs(0.0, boostPerC = -0.002))
        assertEquals(-0.002, assertNotNull(r.boostFit).perC, 1e-4)
        val table = r.ldiata!!
        assertEquals(-7.58, table.proposed.zAxis[0][0], 0.06)
        assertEquals(-4.94, table.proposed.zAxis[0][1], 0.06)
        assertTrue("20 logs" in table.note, table.note)
    }

    private fun densityLogs(perC: Double, warmest: Double = 30.0, scatter: Double = 0.0, logs: Int = 10, boostPerC: Double = 0.0) =
        ColdLogs.rows(ColdLogs.density(perC, warmest, scatter, logs, boostPerC))

    @Test
    fun `logs that fill cold air better than the model correct FWFTBRTA, by 3 percent at most`() {
        val fit = assertNotNull(analyze(densityLogs(-0.001)).densityFit)
        assertEquals(-0.001, fit.perC, 1e-4)
        val fwftbrta = analyze(densityLogs(-0.001)).fwftbrta!!
        val before = fwftbrta.current.zAxis[0].toList()
        val after = fwftbrta.proposed.zAxis[0].toList()
        // The logs end at 5 °C, so the breakpoint below, 0 °C, is the last to follow them: exp(0.001 x 20.25) = 1.0205.
        assertEquals(1.0106, after[5] / before[5], 5e-4)
        assertEquals(1.0205, after[4] / before[4], 5e-4)
        assertEquals(1.0205, after[0] / before[0], 5e-4)
        assertEquals(before.drop(6), after.drop(6), "warm air keeps the file's values")
        // Written, the same logs ask for no more.
        val written = analyze(densityLogs(-0.001), t = tables.copy(fwftbrta = fwftbrta.definition to fwftbrta.proposed))
        assertEquals(0.0, assertNotNull(written.densityFit).perC, 5e-5)
        val much = analyze(densityLogs(-0.004)).fwftbrta!!
        assertEquals(1.03, much.proposed.zAxis[0][0] / much.current.zAxis[0][0], 1e-9)
    }

    /** The Funktionsrahmen's line gives 0.9531 x 653.175 / 693.675 at -20.25 °C, and 3 % above it is 0.9244. */
    @Test
    fun `written again and again FWFTBRTA stops 3 percent off the ECU's standard curve`() {
        var table = tables.fwftbrta!!
        val coldest = List(4) {
            val next = analyze(densityLogs(-0.008), t = tables.copy(fwftbrta = table)).fwftbrta!!
            table = next.definition to next.proposed
            next.proposed.zAxis[0][2]
        }
        assertEquals(0.8906 * 1.03, coldest[0], 1e-4)
        assertEquals(0.9244, coldest[1], 1e-4)
        assertEquals(coldest[1], coldest[3], 1e-12)
    }

    @Test
    fun `the load follows the filling correction that is written beside it`() {
        // At 0 °C the correction, 1.0205, is worth as much load at the same boost.
        assertEquals(1.0353 * 1.0205, analyze(densityLogs(-0.001)).factor(5000.0, 0.0), 1e-3)
    }

    @Test
    fun `logs that span too little or scatter too much leave FWFTBRTA alone`() {
        val narrow = analyze(densityLogs(-0.004, warmest = 15.0))
        assertNull(narrow.densityFit)
        val table = narrow.fwftbrta!!
        assertEquals(0, table.changedCells)
        assertTrue("span 15 °C" in table.note, table.note)
        val scattered = analyze(densityLogs(-0.0005, scatter = 0.05))
        assertFalse(assertNotNull(scattered.densityFit).significant)
        assertEquals(0, scattered.fwftbrta!!.changedCells)
        val few = analyze(densityLogs(-0.001, logs = 2))
        assertEquals(4, assertNotNull(few.densityFit).logs)
        assertEquals(0, few.fwftbrta!!.changedCells)
        assertTrue("4 logs" in few.fwftbrta!!.note && "at least 5" in few.fwftbrta!!.note, few.fwftbrta!!.note)
        assertNull(analyze(densityLogs(-0.004, warmest = 40.0)).densityFit, "a heat-soaked sensor is no mild air")
    }

    private fun written(rows: List<IntakeTempRow> = emptyList(), peak: Double? = null, cal: EcuCalibrationSnapshot = stock, t: IntakeTempTables = tables) =
        IntakeTempCalibrator.analyze(cal, t, rows, peak, stored = { definition, value -> BinWriter.storedValue(definition.zAxis, value) })

    /** LDRXN 191 % everywhere, KFTARX 0.9 in counts of 1/128: the file asks for 171.9 % in mild air. */
    private val coarse = stock.copy(
        ldrxn = Map3d(stock.ldrxn!!).apply { zAxis.forEach { it.fill(191.0) } },
        kftarx = Map3d(stock.kftarx!!).apply { zAxis.forEach { it.fill(0.9) } },
        kfldhbn = null,
    )
    private val coarseTables = tables.copy(
        kftarx = tables.kftarx!!.let { (definition, map) ->
            definition.copy(zAxis = definition.zAxis.copy(equation = "X/128", sizeBits = 8)) to Map3d(map).apply { zAxis.forEach { it.fill(0.9) } }
        }
    )

    @Test
    fun `a KFTARX cell a limit sets is stored at the count below, never above the limit`() {
        // 180 % of 191 % is 120.63 counts.
        val r = written(peak = 180.0, cal = coarse, t = coarseTables)
        assertEquals(ColdLimit.PEAK_LOAD, r.limit(5000.0, -20.25))
        assertEquals(120.0 / 128, r.factor(5000.0, -20.25), 1e-12)
    }

    @Test
    fun `rounding a KFTARX cell to the nearest count never takes it past a limit just above it`() {
        for (step in 0..56) {
            val peak = 172.0 + step * 0.25
            val r = written(peak = peak, cal = coarse, t = coarseTables)
            for (rpm in rpms.filter { it >= 2000.0 }) for (iat in listOf(-20.25, 0.0)) {
                assertTrue(r.factor(rpm, iat) * 191.0 <= peak + 1e-9, "peak $peak: ${r.factor(rpm, iat) * 191.0} % at $rpm rpm, $iat °C")
            }
        }
    }

    @Test
    fun `the stored FWFTBRTA stays within 3 percent of the file's value, either way`() {
        for (perC in listOf(-0.004, 0.004)) {
            val table = written(densityLogs(perC)).fwftbrta!!
            assertTrue(table.changedCells > 0)
            for ((before, after) in table.current.zAxis[0].zip(table.proposed.zAxis[0])) {
                assertTrue(after <= before * 1.03 + 1e-9 && after >= before * 0.97 - 1e-9, "$perC: $before -> $after")
            }
        }
    }

    /** A companion at 0.80 of KFTARX in the coldest column, 0.95 in the next and equal to it elsewhere. */
    private val companion = tables.kftarxzk!!.first to Map3d(tables.kftarx!!.second).apply {
        zAxis.forEach { row -> row[0] *= 0.80; row[1] *= 0.95 }
    }

    private fun IntakeTempResult.companion(rpm: Double, iat: Double) = kftarxzk!!.proposed.zAxis[rpms.indexOf(rpm)][temps.indexOf(iat)]

    @Test
    fun `KFTARXZK follows a changed KFTARX by the share the file holds there, and 0,90 where it holds none below`() {
        val r = analyze(t = tables.copy(kftarxzk = companion))
        // KFTARX goes to 1.0759 at -20.25 °C and 1.0353 at 0 °C (the first test above).
        assertEquals(0.80 * 1.0759, r.companion(5000.0, -20.25), 5e-4)
        assertEquals(0.95 * 1.0353, r.companion(5000.0, 0.0), 5e-4)
        // Unchanged KFTARX leaves the companion as it is, whatever share it holds.
        assertEquals(companion.second.zAxis[6].drop(2), r.kftarxzk!!.proposed.zAxis[6].drop(2))
        // 140 % of LDRXN's 135.003 % at 60 °C raises KFTARX there, where the companion holds no share below it.
        val warm = LoadCell(5000.0, 60.0)
        assertEquals(0.90 * 140.0 / 135.003, analyze(t = tables.copy(kftarxzk = companion), edits = mapOf(warm to 140.0)).companion(5000.0, 60.0), 5e-4)
    }

    @Test
    fun `a lowered KFTARX never raises KFTARXZK, and a typed KFTARXZK cell stays`() {
        val low = tables.kftarxzk!!.first to Map3d(tables.kftarx!!.second).apply { zAxis.forEach { row -> row.indices.forEach { row[it] *= 0.5 } } }
        val r = IntakeTempCalibrator.analyze(
            stock, tables.copy(kftarxzk = low), emptyList(),
            typed = IntakeTempTyped(kftarx = mapOf(LoadCell(5000.0, 60.0) to 0.6), kftarxzk = mapOf(LoadCell(5000.0, 0.0) to 0.7)),
        )
        val file = tables.kftarx!!.second.zAxis[6][4]
        assertEquals(0.6, r.factor(5000.0, 60.0), 1e-6)
        assertEquals(minOf(0.5 * file, 0.5 * 0.6), r.companion(5000.0, 60.0), 1e-9)
        assertEquals(0.7, r.companion(5000.0, 0.0), 1e-9)
    }

    @Test
    fun `KFTARXZK stays open to typing where the definition has no KFTARX`() {
        val only = tables.copy(kftarx = null, kftarxzk = companion)
        val untouched = analyze(cal = stock.copy(kftarx = null), t = only)
        assertNull(untouched.kftarx)
        assertEquals(0, assertNotNull(untouched.kftarxzk).changedCells)

        val cell = LoadCell(5000.0, 0.0)
        val typed = IntakeTempCalibrator.analyze(
            stock.copy(kftarx = null), only, emptyList(), typed = IntakeTempTyped(kftarxzk = mapOf(cell to 0.7)),
        )
        assertEquals(0.7, typed.companion(5000.0, 0.0), 1e-9)
        assertEquals(1, typed.kftarxzk!!.changedCells)
    }

    private val kfzw = maps.first { it.first.tableName == "KFZW" }
    private val offset = tables.kfzwwlnm!!.second

    /** 1.5° at 25 °C and 4.5° at 45 °C, both at 4000 rpm and 150 % load, where FZWWLRLN is 1. */
    private val warmKnock = (pull(4000.0, 25.0, load = 150.0, knock = 1.5) + pull(4000.0, 45.0, load = 150.0, knock = 4.5))

    private fun timing(r: IntakeTempResult) = r.kfzwwlnm!!.let { table ->
        table.proposed.zAxis.indices.map { row -> table.proposed.zAxis[row].indices.map { table.proposed.zAxis[row][it] - table.current.zAxis[row][it] } }
    }

    /** [change] at the warm column nearest 45 °C from 4000 rpm up, and nothing anywhere else. */
    private fun expected(change: Double): List<List<Double>> {
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(offset)
        val air = if (rpmOnX) offset.yAxis else offset.xAxis
        val speeds = if (rpmOnX) offset.xAxis else offset.yAxis
        val column = air.indices.filter { air[it] > 30.0 }.minBy { abs(air[it] - 45.0) }
        val from = speeds.indices.minBy { abs(speeds[it] - 4000.0) }
        return offset.zAxis.indices.map { r ->
            offset.zAxis[r].indices.map { c ->
                val (rpm, iat) = if (rpmOnX) c to r else r to c
                if (iat == column && speeds[rpm] >= speeds[from]) change else 0.0
            }
        }
    }

    @Test
    fun `KFZWWLNM gives up what warm air knocks more, up the engine speeds, and only once`() {
        val r = analyze(warmKnock)
        assertEquals(expected(-3.0), timing(r))
        assertFalse(assertNotNull(r.knock).weightMissing)
        assertEquals(40, r.knock!!.points.size)
        // Written, the same logs, driven on the file before, take nothing more.
        val written = tables.copy(kfzwwlnm = tables.kfzwwlnm!!.first to r.kfzwwlnm!!.proposed)
        val again = IntakeTempCalibrator.analyze(
            stock, written, warmKnock,
            logged = listOf(IntakeTempLogged(kfzw = kfzw.second, tables = maps, knock = warmKnock.map { it.sample })),
        )
        assertEquals(0, again.kfzwwlnm!!.changedCells)
    }

    @Test
    fun `without FZWWLRLN no knock goes to KFZWWLNM, and a typed cell is still taken`() {
        val r = IntakeTempCalibrator.analyze(
            stock, tables.copy(fzwwlrln = null), warmKnock,
        )
        assertEquals(0, r.kfzwwlnm!!.changedCells)
        assertTrue(assertNotNull(r.knock).weightMissing)
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(offset)
        val cell = if (rpmOnX) LoadCell(offset.xAxis[0], offset.yAxis[0]) else LoadCell(offset.yAxis[0], offset.xAxis[0])
        val typed = IntakeTempCalibrator.analyze(stock, tables.copy(fzwwlrln = null), emptyList(), typed = IntakeTempTyped(kfzwwlnm = mapOf(cell to -0.75)))
        assertEquals(-0.75, typed.kfzwwlnm!!.proposed.zAxis[0][0])
    }

    /** LDRXN is 135.003 % at 5000 rpm, and mild air's boost fills 145.25 % there at -20.25 °C. */
    @Test
    fun `a load set by hand is what KFTARX asks for, and is named when it is over the limit`() {
        val cell = LoadCell(5000.0, -20.25)
        val plain = analyze()
        val under = analyze(edits = mapOf(cell to 140.0))
        assertEquals(140.0 / 135.003, under.factor(5000.0, -20.25), 5e-5)
        assertEquals(140.0, under.loads!!.target.zAxis[6][0], 1e-6)
        assertEquals(ColdLimit.SET_BY_HAND, under.limit(5000.0, -20.25))
        assertEquals(emptyList(), under.loads!!.overLimit)
        for (r in rpms.indices) for (c in temps.indices) if (rpms[r] != 5000.0 || temps[c] != -20.25) {
            assertEquals(plain.kftarx!!.proposed.zAxis[r][c], under.kftarx!!.proposed.zAxis[r][c], "${rpms[r]} rpm, ${temps[c]} °C")
        }
        val over = analyze(edits = mapOf(cell to 150.0))
        assertEquals(150.0 / 135.003, over.factor(5000.0, -20.25), 5e-5)
        val named = over.loads!!.overLimit.single()
        assertEquals(cell to ColdLimit.SAME_BOOST, named.cell to named.limit)
        assertEquals(150.0, named.loadPct, 1e-6)
        assertEquals(145.25, named.limitLoadPct, 0.05)
    }

    /** 120 % at 5000 rpm and 20.25 °C needs less boost, which fills 124.278 % at 0 °C and 129.329 % at -20.25 °C. */
    @Test
    fun `colder air follows a mild load set by hand, before it is written and after`() {
        val edits = mapOf(LoadCell(5000.0, 20.25) to 120.0)
        val r = analyze(edits = edits)
        assertEquals(120.0 / 135.003, r.factor(5000.0, 20.25), 5e-5)
        assertEquals(0.9206, r.factor(5000.0, 0.0), 5e-4)
        assertEquals(0.9580, r.factor(5000.0, -20.25), 5e-4)
        assertEquals(1.0, r.factor(5000.0, 39.75), 1e-9)
        assertEquals(120.0, r.requests.single { it.rpm == 5000.0 }.referenceLoadPct, 1e-6)
        val written = tables.copy(kftarx = tables.kftarx!!.first to r.kftarx!!.proposed)
        for (again in listOf(analyze(t = written, edits = edits), analyze(t = written))) assertEquals(0, again.kftarx!!.changedCells)
    }

    @Test
    fun `a warm load set by hand is held against the car's limits, not against cold air's`() {
        val warm = LoadCell(5000.0, 60.0)
        val knocking = pull(5000.0, 5.0, knock = 6.0)
        val r = analyze(knocking, edits = mapOf(warm to 140.0, LoadCell(1500.0, 0.0) to 150.0))
        assertEquals(140.0 / 135.003, r.factor(5000.0, 60.0), 5e-5)
        val named = r.loads!!.overLimit.single()
        assertEquals(LoadCell(1500.0, 0.0) to ColdLimit.PEAK_LOAD, named.cell to named.limit)
        assertEquals(145.808, named.limitLoadPct, 0.01)
    }

    /** 1.2 times 1013 hPa fill 96.54 % at 5000 rpm and 60 °C. */
    @Test
    fun `a warm load set by hand is held against KFLDHBN at its own temperature`() {
        val kfldhbn = Map3d(arrayOf(-20.25, 20.25, 60.0), arrayOf(1000.0, 7000.0), arrayOf(arrayOf(2.0, 2.0, 1.2), arrayOf(2.0, 2.0, 1.2)))
        val named = analyze(cal = stock.copy(kfldhbn = kfldhbn), edits = mapOf(LoadCell(5000.0, 60.0) to 120.0)).loads!!.overLimit.single()
        assertEquals(ColdLimit.PRESSURE_RATIO, named.limit)
        assertEquals(96.54, named.limitLoadPct, 0.05)
    }

    /**
     * The stock file's code at 0x60F8 to 0x6106 looks nmot_w up on the axis with its count at 0x12AB4 and keeps the place in
     * RAM 0x8F36, which 0x70264 to 0x7027A hands to the lookup of KFTARX: 1000, 1500, 2000 … rpm. The words at 0x15FD8 are
     * 400, 600, 800 … rpm, so a "2500 rpm" row from there is the one the ECU uses at 4000. MxT corrects that place itself.
     */
    @Test
    fun `a definition with another KFTARX axis than the ECU's gets no proposal`() {
        val old = maps.map { (d, m) -> if (d.tableName == "KFTARX") d.copy(yAxis = d.yAxis!!.copy(address = 0x15FD8)) to m else d to m }
        val t = IntakeTempTables.resolve(old, old.first { it.first.tableName == "KFLDRL" }, bin.readBytes())
        val r = analyze(pull(4000.0, 2.0), cal = EcuCalibrationSnapshot.fromMapList(old, EcuPlatform.ME7, "old"), t = t)
        assertEquals(emptyList(), r.changed)
        assertNull(r.kftarx)
        assertTrue("0x15FD8" in r.notes.single(), "${r.notes}")
        assertNull(tables.wrongAxis)
    }

    @Test
    fun `the 2017 XDF, which names another place for KFTARX's engine speeds, gets a proposal for the ECU's`() {
        val old = read("8D0907551M-20170411-16bit-kfzw.xdf")
        val r = analyze(cal = EcuCalibrationSnapshot.fromMapList(old, EcuPlatform.ME7, "old"), t = IntakeTempTables.resolve(old, old.first { it.first.tableName == "KFLDRL" }, bin.readBytes()))
        assertEquals(rpms, r.kftarx!!.proposed.yAxis.toList())
        assertTrue(r.kftarx!!.changedCells > 0, r.kftarx!!.note)
    }

    @Test
    fun `a definition without the tables says so and proposes nothing`() {
        val r = analyze(cal = stock.copy(kftarx = null), t = IntakeTempTables())
        assertNull(r.kftarx)
        assertNull(r.ldiata)
        assertTrue(r.notes.any { "no KFTARX" in it })
    }

    @Test
    fun `boost against intake temperature plots only full pedal within 250 rpm of 4000`(@TempDir tmp: File) {
        val log = File(tmp, "rpm-band.csv").apply {
            writeText(
                """
                TimeStamp,nmot,rl_w,tans,pvdks_w,pus_w,wped_w,wdkba
                0.00,3749,130,10,1700,1000,100,100
                0.05,3750,130,12,1750,1000,100,100
                0.10,4000,130,15,1810,1010,100,100
                0.15,4250,130,18,1920,1020,100,100
                0.20,4251,130,21,1950,1000,100,100
                0.25,4000,130,23,1350,1000,50,50
                """.trimIndent()
            )
        }
        val rows = IntakeTempLogs.load(listOf(log), EcuPlatform.ME7, { false }, LogHeaderConfig.DEFAULT)
        val chart = IntakeTempCalibrator.boostVsIatChart(stock, rows)
        assertEquals(listOf(12.0 to 750.0, 15.0 to 800.0, 18.0 to 900.0), chart.loggedPointsMbar)

        val outsideBand = rows.filter { it.sample.rpm == 3749.0 || it.sample.rpm == 4251.0 }
        val curveOnly = IntakeTempCalibrator.boostVsIatChart(stock, outsideBand)
        assertTrue(curveOnly.loggedPointsMbar.isEmpty())
        assertTrue(curveOnly.densityCurveMbar.isNotEmpty())
    }

    @Test
    fun `boostVsIatChart densityCurve follows sqrt of absolute temperature ratio`() {
        // Independent hand calculation at T_ref = 20 C (293.15 K), B_ref = 1000.0 mbar:
        //   T = 20 C -> 1000.000 mbar
        //   T = 50 C (323.15 K) -> 1000.0 * sqrt(293.15 / 323.15) = 952.454 mbar
        //   T =  0 C (273.15 K) -> 1000.0 * sqrt(293.15 / 273.15) = 1035.966 mbar
        val curve = IntakeTempCalibrator.densityCurve(
            referenceBoostMbar = 1000.0,
            referenceC = 20.0,
            temperaturesC = listOf(0.0, 20.0, 50.0),
        ).toMap()

        assertEquals(1035.966, assertNotNull(curve[0.0]), 0.01)
        assertEquals(1000.0, assertNotNull(curve[20.0]), 1e-9)
        assertEquals(952.454, assertNotNull(curve[50.0]), 0.01)

        val chart = IntakeTempCalibrator.boostVsIatChart(
            calibration = stock,
            rows = pull(4000.0, 10.0, n = 5, map = 1900.0),
            referenceC = 20.0,
        )
        assertEquals(5, chart.loggedPointsMbar.size)
        assertTrue(chart.densityCurveMbar.isNotEmpty())
        assertTrue(assertNotNull(chart.referenceBoostMbar) > 0.0)
    }
}
