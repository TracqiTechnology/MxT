package domain.model.intaketemp

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import java.io.File
import kotlin.math.exp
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
 * FWFTBRTA 0.9532). The same 1570.3 hPa fill 139.77 % at 0 °C and 145.25 % at -20.25 °C. The tune's peak load is LDRXN's
 * highest value, 145.81 % at 1850 rpm.
 */
class IntakeTempCalibratorTest {
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private fun read(xdf: String) = File("example/me7/xdf/$xdf").inputStream().use { XdfParser.parseToList(it) }.second
        .let { definitions -> bin.inputStream().use { BinParser.parseToList(it, definitions) } }
    private val maps = read("8D0907551M-20190711.xdf")
    private val stock = EcuCalibrationSnapshot.fromMapList(maps, EcuPlatform.ME7, "stock")
    private val tables = IntakeTempTables.resolve(maps, maps.first { it.first.tableName == "KFLDRL" }, bin.readBytes())
    private val temps = listOf(-20.25, 0.0, 20.25, 39.75, 60.0, 80.25, 99.75, 120.0)
    private val rpms = listOf(1000.0, 1500.0, 2000.0, 2500.0, 3000.0, 4000.0, 5000.0, 6000.0)

    private fun analyze(rows: List<IntakeTempRow> = emptyList(), peak: Double? = null, cal: EcuCalibrationSnapshot = stock, t: IntakeTempTables = tables) =
        IntakeTempCalibrator.analyze(cal, t, rows, peak)

    private fun IntakeTempResult.factor(rpm: Double, iat: Double) = kftarx!!.proposed.zAxis[rpms.indexOf(rpm)][temps.indexOf(iat)]
    private fun IntakeTempResult.limit(rpm: Double, iat: Double) = limits[rpms.indexOf(rpm)][temps.indexOf(iat)]

    private fun pull(
        rpm: Double, iat: Double, n: Int = 20, load: Double = 130.0, map: Double = 1560.0, request: Double = 1560.0, duty: Double = 60.0,
        knock: Double = 0.0, ti: Double = Double.NaN, log: String = "a.csv"
    ) = List(n) { i ->
        IntakeTempRow("tune", log, EngineLogSample(
            timeSec = i * 0.05, rpm = rpm, throttlePct = 100.0, iatC = iat, actualLoadPct = load, actualMapMbar = map, requestedMapMbar = request,
            wgdcPct = duty, maxKnockRetardDeg = knock, injectionTimeMs = ti, pedalPct = 100.0
        ))
    }

    @Test
    fun `without logs cold air gets the load the warm request's boost makes, up to the tune's own peak`() {
        val r = analyze()
        assertEquals(20.25, r.referenceC)
        assertEquals(145.808, r.peakLoadPct, 0.01)
        assertEquals(1.0353, r.factor(5000.0, 0.0), 5e-4)
        assertEquals(1.0759, r.factor(5000.0, -20.25), 5e-4)
        assertEquals(1.0810, r.factor(6000.0, -20.25), 5e-4)
        assertEquals(1.0349, r.factor(2500.0, 0.0), 5e-4)
        assertEquals(ColdLimit.SAME_BOOST, r.limit(5000.0, -20.25))
        // 150.51 % at 2500 rpm and 149.45 % at 3000 would be over the peak: 145.808 / 139.995 and / 139.011.
        assertEquals(1.0415, r.factor(2500.0, -20.25), 5e-4)
        assertEquals(1.0489, r.factor(3000.0, -20.25), 5e-4)
        assertEquals(ColdLimit.PEAK_LOAD, r.limit(3000.0, -20.25))
    }

    @Test
    fun `warm air and engine speeds below boost keep the file's own factors`() {
        val r = analyze()
        val kftarx = r.kftarx!!
        for (row in rpms.indices) for (col in temps.indices) {
            if (rpms[row] >= 2000.0 && temps[col] <= 20.25) continue
            assertEquals(kftarx.current.zAxis[row][col], kftarx.proposed.zAxis[row][col], "${rpms[row]} rpm, ${temps[col]} °C")
            assertEquals(ColdLimit.UNCHANGED, r.limits[row][col])
        }
        assertEquals(0.8906, r.factor(5000.0, 99.75), 1e-4)
        assertEquals(1.2969, r.factor(1000.0, -20.25), 1e-4)
    }

    @Test
    fun `the page's requests are what the ECU asks for now and would ask for`() {
        val q = analyze().requests.single { it.rpm == 5000.0 }
        assertEquals(135.0, q.fullLoadPct, 0.01)
        assertEquals(1570.3, q.referencePressure, 0.5)
        assertEquals(127.6, q.coldLoadPct, 0.05)
        assertEquals(1387.7, q.coldPressure, 0.5)
        assertEquals(145.25, q.proposedColdLoadPct, 0.05)
        assertEquals(1570.3, q.proposedColdPressure, 0.5)
    }

    @Test
    fun `the peak load is the tuner's to set, and never cuts into the tune itself`() {
        val open = analyze(peak = 160.0)
        assertEquals(1.0751, open.factor(3000.0, -20.25), 5e-4)
        assertEquals(ColdLimit.SAME_BOOST, open.limit(3000.0, -20.25))
        val low = analyze(peak = 137.0)
        assertEquals(1.0, low.factor(3000.0, -20.25), 1e-9)
        assertEquals(137.0 / 135.003, low.factor(5000.0, -20.25), 1e-4)
        assertTrue(low.notes.any { "137 %" in it && "LDRXN" in it }, "${low.notes}")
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

    /** 5000 rpm gives an injector 24 ms per cycle, so 85 % is 20.4 ms; 19.5 ms at 130 % load leaves room up to 136.0 %. */
    @Test
    fun `the load stops where the injectors would pass 85 percent duty`() {
        val r = analyze(pull(5000.0, 25.0, ti = 19.5))
        assertEquals(136.0 / 135.003, r.factor(5000.0, -20.25), 1e-3)
        assertEquals(ColdLimit.INJECTORS, r.limit(5000.0, -20.25))
        assertEquals(1.0, analyze(pull(5000.0, 25.0, ti = 22.0)).factor(5000.0, -20.25), 1e-9)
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
        assertEquals(1.0, low.factor(5000.0, -20.25), 1e-9, "never below LDRXN")
    }

    /**
     * KFLDIMX moves 0.1033 to 0.1307 % per hPa at the six engine speeds' requested boost, so that boost is worth a median
     * 67.0 % of duty; sqrt(293.4 / 252.9) = 1.0771 more boost at -20.25 °C takes 5.17 % off the -0.64 % at 20.25 °C.
     */
    @Test
    fun `LDIATA takes out the boost the same duty adds in cold air`() {
        val r = analyze()
        val row = r.ldiata!!.proposed.zAxis[0]
        assertEquals(-5.81, row[0], 0.05)
        assertEquals(-3.08, row[1], 0.05)
        assertEquals(listOf(-0.64, 0.0, 0.64, 1.28, 1.92, 2.56), row.drop(2).map { Math.round(it * 100) / 100.0 })
        assertEquals(0, r.fwftbrta!!.changedCells)
        assertEquals(0, r.kfldrl!!.changedCells)
    }

    /** Logs of one tune at 5 and 30 °C, ten each, whose load at 1560 hPa differs from the ECU's own by [perC] per °C below 20.25 °C. */
    private fun densityLogs(perC: Double, warmest: Double = 30.0, scatter: Double = 0.0) = listOf(5.0, warmest).flatMap { iat ->
        (0 until 10).flatMap { log ->
            // At 5000 rpm KFPRG is 50 hPa, KFURL 0.101, KFPBRK 1.0 here; KFFWTBR 0.039 warms the air towards 90 °C.
            val air = iat + (90.0 - iat) * 0.039
            val fwftbrta = 0.9219 + (0.9376 - 0.9219) * (iat / 9.75).coerceAtMost(1.0) + if (iat > 9.75) 0.0156 * (iat - 9.75) / 10.125 else 0.0
            val load = (1560.0 - 50.0) * KFURL_5000 * 273.0 / (air + 273.0) * fwftbrta * exp(perC * (minOf(iat, 20.25) - 20.25))
            pull(5000.0, iat, n = 12, load = load * (1 + scatter * if (log % 2 == 0) 1 else -1), map = 1560.0, log = "$iat-$log.csv")
        }
    }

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
    }

    /** KFLDRL as a tune that keeps the wastegate shut to 4000 rpm, whatever the controller asks for. */
    private val shut = tables.copy(kfldrl = tables.kfldrl!!.let { (definition, map) -> definition to Map3d(map).apply { for (r in 0..9) zAxis[r].fill(95.0) } })

    @Test
    fun `where KFLDRL holds the wastegate shut and cold boost ran over, low demand may open it`() {
        val r = analyze(pull(3000.0, 0.0, map = 2100.0, request = 1700.0, duty = 95.0) + pull(5000.0, 0.0), t = shut)
        val kfldrl = r.kfldrl!!
        val row = 8 // 3000 rpm
        assertTrue(kfldrl.proposed.zAxis[row][0] in 40.0..90.0, "${kfldrl.proposed.zAxis[row].toList()}")
        assertTrue(kfldrl.proposed.zAxis[row].toList().zipWithNext().all { (a, b) -> a <= b })
        assertEquals(List(7) { 95.0 }, kfldrl.proposed.zAxis[row].drop(3), "spool, from 30 % demand on, is as it was")
        assertEquals(kfldrl.current.zAxis[2].toList(), kfldrl.proposed.zAxis[2].toList(), "1500 rpm")
        assertEquals(kfldrl.current.zAxis[12].toList(), kfldrl.proposed.zAxis[12].toList(), "5000 rpm")
        assertTrue(r.notes.any { "LDIATA cannot act" in it }, "${r.notes}")
        assertEquals(0, analyze(pull(3000.0, 0.0, map = 1700.0, request = 1700.0, duty = 95.0), t = shut).kfldrl!!.changedCells)
    }

    /**
     * The stock file's code at 0x60F8 to 0x6106 looks nmot_w up on the axis with its count at 0x12AB4 and keeps the place in
     * RAM 0x8F36, which 0x70264 to 0x7027A hands to the lookup of KFTARX: 1000, 1500, 2000 … rpm. The 2017 XDF puts
     * KFTARX's engine speeds at 0x15FD8, 400, 600, 800 … rpm, so its "2500 rpm" row is the one the ECU uses at 4000.
     */
    @Test
    fun `a definition with another KFTARX axis than the ECU's gets no proposal`() {
        val old = read("8D0907551M-20170411-16bit-kfzw.xdf")
        val t = IntakeTempTables.resolve(old, old.first { it.first.tableName == "KFLDRL" }, bin.readBytes())
        assertEquals(400.0, t.kftarx!!.second.yAxis[0])
        val r = analyze(pull(4000.0, 2.0), cal = EcuCalibrationSnapshot.fromMapList(old, EcuPlatform.ME7, "old"), t = t)
        assertEquals(emptyList(), r.changed)
        assertNull(r.kftarx)
        assertTrue("0x15FD8" in r.notes.single(), "${r.notes}")
        assertNull(tables.wrongAxis)
    }

    @Test
    fun `a definition without the tables says so and proposes nothing`() {
        val r = analyze(cal = stock.copy(kftarx = null), t = IntakeTempTables())
        assertNull(r.kftarx)
        assertNull(r.ldiata)
        assertTrue(r.notes.any { "no KFTARX" in it })
    }

    private companion object {
        /** KFURL's first row between 3800 (0.097) and 5000 rpm (0.101) ends at the latter: `xxd` and 0.0000152588 x X. */
        const val KFURL_5000 = 0.101
    }
}
