package domain.model.optimizer

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OptimizerFeedForwardKfldrlTest {

    private fun dutyAxis() = arrayOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 95.0)
    private fun rpmAxis() = arrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0)
    private fun pressureAxis() = arrayOf(1750.0, 2050.0, 2200.0, 2350.0, 2550.0, 2700.0, 2900.0, 3200.0)

    /** Uniform KFLDIMX (NefMoto topic 12352 repurposed feed-forward pre-control: identical across RPM). */
    private fun uniformKfldimx(): Map3d {
        val row = arrayOf(10.0, 36.2, 44.68, 54.31, 58.82, 67.85, 76.89, 90.51)
        return Map3d(pressureAxis(), rpmAxis(), Array(rpmAxis().size) { row.copyOf() })
    }

    /** Stock-style RPM-varying KFLDIMX (Bosch FR linearized PID). */
    private fun rpmVaryingKfldimx(): Map3d {
        val z = arrayOf(
            arrayOf(0.0, 5.0, 15.0, 25.0, 40.0, 60.0, 80.0, 95.0),
            arrayOf(0.0, 0.0, 5.0, 14.0, 31.0, 47.0, 63.5, 78.0),
            arrayOf(0.0, 0.0, 0.0, 15.5, 31.0, 46.5, 62.8, 75.0),
            arrayOf(0.0, 0.0, 5.5, 22.5, 39.0, 56.0, 73.0, 85.0),
            arrayOf(0.0, 5.8, 12.4, 32.0, 52.0, 72.0, 88.0, 92.0)
        )
        return Map3d(pressureAxis(), rpmAxis(), z)
    }

    private fun zeroKfldrl(): Map3d =
        Map3d(dutyAxis(), rpmAxis(), Array(rpmAxis().size) { Array(dutyAxis().size) { 0.0 } })

    private fun baselineKfldrl(): Map3d =
        Map3d(dutyAxis(), rpmAxis(), Array(rpmAxis().size) { Array(dutyAxis().size) { c -> if (c == 0) 0.0 else dutyAxis()[c] } })

    private fun buildLogMap(entries: List<OptimizerCalculator.WotLogEntry>): Map<Me7LogFileContract.Header, List<Double>> =
        mapOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to entries.map { it.rpm },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to entries.map { it.requestedLoad },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to entries.map { it.actualLoad },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to entries.map { it.requestedMap },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to entries.map { it.actualMap },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to entries.map { it.barometricPressure },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to entries.map { it.wgdc },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to entries.map { it.throttleAngle },
            Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER to entries.map { it.relativeRequestedMbar }
        )

    /** A two-column table the spring anchors at 0 %, and a KFLDIMX whose duty is the request's hundredth part. */
    private fun anchored() = Map3d(arrayOf(0.0, 40.0), arrayOf(4000.0), arrayOf(arrayOf(0.0, 30.0)))
    private fun dutyIsHundredthOfRequest() =
        Map3d(arrayOf(0.0, 10000.0), arrayOf(4000.0), arrayOf(arrayOf(0.0, 100.0)))

    private fun held(rpm: Double, ldtvr: Double, duty: Double, rows: Int = 1) = List(rows) {
        OptimizerCalculator.WotLogEntry(
            rpm = rpm, requestedLoad = 200.0, actualLoad = 200.0, requestedMap = 2000.0, actualMap = 2000.0,
            barometricPressure = 1000.0, wgdc = duty, throttleAngle = 100.0, loggedRelativeRequest = ldtvr * 100.0
        )
    }

    /** KFLDRL as the ECU reads it: linear between the breakpoints of both axes. */
    private fun read(map: Map3d, rpm: Double, duty: Double): Double {
        fun along(axis: Array<Double>, v: Double): Pair<Int, Double> {
            val high = axis.indexOfFirst { it > v }
            if (high == 0) return 0 to 0.0
            if (high < 0) return axis.lastIndex to 0.0
            return high - 1 to (v - axis[high - 1]) / (axis[high] - axis[high - 1])
        }
        val (r, rt) = along(map.yAxis, rpm)
        val (c, ct) = along(map.xAxis, duty)
        fun row(i: Int) = map.zAxis[i][c] + if (ct > 0) ct * (map.zAxis[i][c + 1] - map.zAxis[i][c]) else 0.0
        return row(r) + if (rt > 0) rt * (row(r + 1) - row(r)) else 0.0
    }

    @Test
    fun `a duty held halfway between two columns is read back from the solved cell`() {
        for ((need, cell) in listOf(40.0 to 80.0, 50.0 to 100.0)) {
            val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(held(4000.0, 20.0, need), anchored(), dutyIsHundredthOfRequest())
            assertNull(delta.refusal)
            assertEquals(0.0, delta.suggested.zAxis[0][0], 1e-9)
            assertEquals(cell, delta.suggested.zAxis[0][1], 1e-4)
            assertEquals(need, read(delta.suggested, 4000.0, 20.0), 1e-4)
        }
    }

    @Test
    fun `a demand over 100 percent duty is refused whole and names the speed, the cell and the duty`() {
        val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(held(4000.0, 20.0, 51.0), anchored(), dutyIsHundredthOfRequest())

        assertEquals(
            "No feed-forward KFLDRL: the logs need more than 100 % duty at 4000 rpm (40 % duty needs 102.0 %).",
            delta.refusal
        )
        assertEquals(30.0, delta.suggested.zAxis[0][1], 1e-9)
        val result = OptimizerCalculator.analyze(
            values = buildLogMap(held(4000.0, 20.0, 51.0)), kfldrlMap = anchored(), kfldimxMap = dutyIsHundredthOfRequest(),
            kfpbrkMap = null, boostControlMode = OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
        )
        assertNull(result.suggestedKfldrl)
        assertNull(result.suggestedMaps.kfldrl)
        assertTrue(result.warnings.any { delta.refusal!! in it })
    }

    @Test
    fun `speeds between two rows are solved in both rows and rows without logs keep the file's values`() {
        val kfldrl = Map3d(
            arrayOf(0.0, 40.0, 80.0), arrayOf(3000.0, 4000.0, 5000.0),
            arrayOf(arrayOf(0.0, 40.0, 80.0), arrayOf(0.0, 40.0, 80.0), arrayOf(0.0, 90.0, 20.0))
        )
        val imx = Map3d(arrayOf(0.0, 10000.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(0.0, 100.0), arrayOf(0.0, 100.0)))
        val entries = held(3250.0, 30.0, 42.0, 20) + held(3750.0, 60.0, 66.0, 20)

        val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(entries, kfldrl, imx)

        assertNull(delta.refusal)
        assertEquals(42.0, read(delta.suggested, 3250.0, 30.0), 0.001)
        assertEquals(66.0, read(delta.suggested, 3750.0, 60.0), 0.001)
        // No log reaches 5000 rpm: its row stays, falling tail and all
        assertEquals(listOf(0.0, 90.0, 20.0), delta.suggested.zAxis[2].toList())
        for (row in delta.suggested.zAxis.take(2)) assertEquals(row.toList().sorted(), row.toList())
    }

    @Test
    fun `equal breakpoints hold one value and a table no log reaches is the file's`() {
        val kfldrl = Map3d(
            arrayOf(0.0, 40.0, 40.0, 80.0), arrayOf(4000.0), arrayOf(arrayOf(0.0, 40.0, 40.0, 80.0))
        )
        val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(held(4000.0, 40.0, 55.0, 3), kfldrl, dutyIsHundredthOfRequest())
        assertEquals(listOf(0.0, 55.0, 55.0, 80.0), delta.suggested.zAxis[0].toList().map { Math.round(it * 1000) / 1000.0 })
        assertEquals(listOf(0, 3, 3, 0), delta.sampleCounts[0].toList())

        val unreached = OptimizerCalculator.suggestKfldrlFeedForwardDelta(held(4000.0, 0.0, 55.0), kfldrl, dutyIsHundredthOfRequest())
        assertEquals(kfldrl.zAxis[0].toList(), unreached.suggested.zAxis[0].toList())
        assertEquals(0, unreached.sampleCounts[0].sum())
        assertNull(unreached.refusal)
    }

    @Test
    fun `detectBoostControlMode identifies uniform KFLDIMX as Feed-Forward and RPM-varying as Bosch PID`() {
        assertEquals(
            OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL,
            OptimizerCalculator.detectBoostControlMode(uniformKfldimx(), baselineKfldrl())
        )
        assertEquals(
            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
            OptimizerCalculator.detectBoostControlMode(rpmVaryingKfldimx(), baselineKfldrl())
        )
        // All-zero KFLDIMX is not a valid boost->duty coordinate map
        val flatZero = Map3d(pressureAxis(), rpmAxis(), Array(rpmAxis().size) { Array(pressureAxis().size) { 0.0 } })
        assertEquals(
            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
            OptimizerCalculator.detectBoostControlMode(flatZero, baselineKfldrl())
        )
        assertEquals(
            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
            OptimizerCalculator.detectBoostControlMode(null, baselineKfldrl())
        )
    }

    @Test
    fun `auto mode on uniform KFLDIMX tunes KFLDRL via KFLDIMX mapping and preserves KFLDIMX`() {
        // At 5000 RPM (row 3), plsolr_w = 2350 hPa -> KFLDIMX = 54.31% -> KFLDRL duty col 50% (index 5), NOT raw PSI (~34 PSI -> col 30%)!
        val entries = List(15) {
            OptimizerCalculator.WotLogEntry(
                rpm = 5000.0,
                requestedLoad = 260.0,
                actualLoad = 258.0,
                requestedMap = 3350.0,
                actualMap = 3345.0,
                barometricPressure = 1000.0,
                wgdc = 42.5,
                throttleAngle = 100.0,
                loggedRelativeRequest = 2350.0
            )
        }

        val result = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = baselineKfldrl(),
            kfldimxMap = uniformKfldimx(),
            kfpbrkMap = null
        )

        assertEquals(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, result.detectedBoostControlMode)
        assertEquals(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, result.boostControlMode)
        assertNull(result.kfldrlRefusal, "Feed-Forward mode must not refuse KFLDRL")
        assertNotNull(result.suggestedMaps.kfldrl, "Feed-Forward mode must suggest KFLDRL")
        assertNull(result.suggestedMaps.kfldimx, "Feed-Forward mode must keep uniform KFLDIMX intact")
        assertEquals(OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE, result.kfldimxNote)

        val suggestedZ = result.suggestedKfldrl!!.zAxis
        // At 5000 RPM the ECU reads 54.31 % between the 50 % and 60 % columns: that reading gives the held 42.5 %
        assertEquals(42.5, suggestedZ[3][5] + 0.431 * (suggestedZ[3][6] - suggestedZ[3][5]), 0.001)
        // Column 3 (30% ldtvr_w — where raw 34 PSI used to land wrongly!) must remain untouched at 30.0%
        assertEquals(30.0, suggestedZ[3][3], 1e-6)
        assertEquals(0, result.suggestedMaps.kfldrl!!.sampleCounts[3][3])
        assertEquals(15, result.suggestedMaps.kfldrl!!.sampleCounts[3][5])
        assertEquals(15, result.suggestedMaps.kfldrl!!.sampleCounts[3][6])
    }

    /**
     * The turbo held its requested boost of 2550 hPa at 4000 rpm with 42 % duty. KFLDIMX turns that request into 58.82 %, the 60 %
     * column. The table had 60 % there and 50 % at 50 %: with only the 60 % column lowered, the duty would go from 50 to
     * 42 % as the controller asks for more. No log reached the 50 % column; it follows. 40 % is below 42 % and stays.
     */
    @Test
    fun `a cell the logs lower takes the unmeasured cells to its left along, so the duty never falls as more is asked for`() {
        val entries = List(20) {
            OptimizerCalculator.WotLogEntry(
                rpm = 4000.0, requestedLoad = 180.0, actualLoad = 180.0, requestedMap = 3550.0, actualMap = 3550.0,
                barometricPressure = 1000.0, wgdc = 42.0, throttleAngle = 95.0, loggedRelativeRequest = 2550.0
            )
        }
        val row = OptimizerCalculator.suggestKfldrlFeedForwardDelta(entries, baselineKfldrl(), uniformKfldimx()).suggested.zAxis[2]
            .map { Math.round(it * 1e6) / 1e6 }
        assertEquals(listOf(0.0, 10.0, 20.0, 30.0, 40.0, 42.0, 42.0, 70.0, 80.0, 95.0), row)
    }

    @Test
    fun `zeroed KFLDRL with boost shortfall steps WGDC up safely without wiping uniform KFLDIMX to zero`() {
        // Mirrors R323: KFLDRL all zeros, uniform KFLDIMX, 0% WGDC logged, ~350 mbar shortfall at 5000 RPM
        val entries = List(15) {
            OptimizerCalculator.WotLogEntry(
                rpm = 5000.0,
                requestedLoad = 320.0,
                actualLoad = 310.0,
                requestedMap = 3950.0,
                actualMap = 3600.0,
                barometricPressure = 1000.0,
                wgdc = 0.0,
                throttleAngle = 100.0,
                loggedRelativeRequest = 2950.0 // KFLDIMX(2950) ~= 79.2% -> col 8 (80%)
            )
        }

        val result = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = zeroKfldrl(),
            kfldimxMap = uniformKfldimx(),
            kfpbrkMap = null
        )

        assertNull(result.kfldrlRefusal)
        assertNotNull(result.suggestedKfldrl)
        assertNull(result.suggestedKfldimx, "Must NOT overwrite KFLDIMX with 0%")
        // 350 mbar * 0.04 %/mbar = +14.0% safe incremental step, read at 79.16 % between the 70 % and 80 % columns
        val row = result.suggestedKfldrl!!.zAxis[3]
        assertEquals(14.0, row[7] + 0.916 * (row[8] - row[7]), 0.01)
        // The duty does not fall towards 95 %
        assertEquals(row[8], row[9], 1e-6)
        // Column 0 stays anchored at 0%
        assertEquals(0.0, result.suggestedKfldrl!!.zAxis[3][0], 1e-6)
    }

    @Test
    fun `bosch PID mode guards against wiping KFLDIMX to zero when WGDC stayed at zero`() {
        val entries = List(15) {
            OptimizerCalculator.WotLogEntry(
                rpm = 5000.0,
                requestedLoad = 300.0,
                actualLoad = 300.0,
                requestedMap = 3600.0,
                actualMap = 3600.0,
                barometricPressure = 1000.0,
                wgdc = 0.0,
                throttleAngle = 100.0,
                loggedRelativeRequest = 2600.0
            )
        }

        val result = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = zeroKfldrl(),
            kfldimxMap = rpmVaryingKfldimx(),
            kfpbrkMap = null,
            boostControlMode = OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
        )

        assertEquals(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID, result.boostControlMode)
        assertNull(result.suggestedKfldimx, "0% WGDC must not zero out KFLDIMX")
        assertEquals(OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE, result.kfldimxNote)
    }

    @Test
    fun `explicit Feed-Forward override enables KFLDRL optimization even on RPM-varying KFLDIMX`() {
        // At 4000 RPM (row 2), plsolr_w = 2700 hPa -> rpmVaryingKfldimx = 46.5% -> col 5 (50%)
        // Overboost by 200 mbar at 60% WGDC -> 60 - 200*0.04 = 52%
        val entries = List(12) {
            OptimizerCalculator.WotLogEntry(
                rpm = 4000.0,
                requestedLoad = 220.0,
                actualLoad = 235.0,
                requestedMap = 3700.0,
                actualMap = 3900.0,
                barometricPressure = 1000.0,
                wgdc = 60.0,
                throttleAngle = 100.0,
                loggedRelativeRequest = 2700.0
            )
        }

        val autoRes = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = baselineKfldrl(),
            kfldimxMap = rpmVaryingKfldimx(),
            kfpbrkMap = null,
            boostControlMode = OptimizerCalculator.BoostControlMode.AUTO
        )
        assertEquals(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID, autoRes.boostControlMode)
        assertNotNull(autoRes.kfldrlRefusal)

        val ffRes = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = baselineKfldrl(),
            kfldimxMap = rpmVaryingKfldimx(),
            kfpbrkMap = null,
            boostControlMode = OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
        )
        assertEquals(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, ffRes.boostControlMode)
        assertNull(ffRes.kfldrlRefusal)
        assertNotNull(ffRes.suggestedKfldrl)
        // 46.5 % lies between the 40 % and 50 % columns, 65 % of the way up
        val read = ffRes.suggestedKfldrl!!.zAxis[2].let { it[4] + 0.65 * (it[5] - it[4]) }
        assertEquals(52.0, read, 0.001)
        assertTrue(ffRes.suggestedMaps.kfldrl!!.cellsModified >= 1)
    }

    /** KFLDRL, at most 95 %, that produced the duty of [pulls]: the file's table is the car's own. */
    private fun carsOwn(steep: Boolean) = Map3d(
        dutyAxis(), arrayOf(1500.0, 2000.0, 2500.0, 3000.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0),
        Array(11) { r -> Array(dutyAxis().size) { c ->
            val x = dutyAxis()[c]
            if (c == 0) 0.0 else if (steep) minOf(95.0, 25.0 + x * 0.75) else minOf(95.0, x * (0.8 + 0.03 * r))
        } }
    )

    /** Three pulls on request whose controller duty swings between [span] and whose logged duty carries [noise] (one sigma, %). */
    private fun pulls(truth: Map3d, span: ClosedFloatingPointRange<Double>, noise: Double, seed: Int): List<OptimizerCalculator.WotLogEntry> {
        val random = java.util.Random(seed.toLong())
        return (0 until 3).flatMap { pull -> (0 until 60).flatMap { i ->
            val rpm = 2200.0 + i * 70.0 + pull * 11
            val ldtvr = span.start + (span.endInclusive - span.start) * (0.5 + 0.5 * kotlin.math.sin(i / 9.0 + pull))
            held(rpm, ldtvr, (read(truth, rpm, ldtvr) + random.nextGaussian() * noise).coerceIn(0.0, 100.0))
        } }
    }

    /**
     * Noise alone neither refuses the table nor throws a cell. A cell is held to the file's value with the weight
     * sigma^2 / 5^2 rows, so its own scatter is at most 5 / 2 % however few rows read it: 10 % is four sigma.
     * At the logged rows the error of a least-squares fit of p cells to n rows is about sigma * sqrt(p / n).
     */
    @Test
    fun `noisy duty on a car whose own KFLDRL made it is neither refused nor thrown far from that table`() {
        val imx = Map3d(arrayOf(0.0, 10000.0), arrayOf(1500.0, 6500.0), arrayOf(arrayOf(0.0, 100.0), arrayOf(0.0, 100.0)))
        for (steep in listOf(false, true)) for (noise in listOf(2.0, 4.0)) for (span in listOf(30.0..60.0, 15.0..80.0, 52.0..57.0)) {
            val truth = carsOwn(steep)
            for (seed in 0 until 10) {
                val rows = pulls(truth, span, noise, seed)
                val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(rows, truth, imx)
                val where = "steep=$steep noise=$noise span=$span seed=$seed"
                assertNull(delta.refusal, where)
                for (r in truth.yAxis.indices) for (c in truth.xAxis.indices) {
                    assertTrue(kotlin.math.abs(delta.suggested.zAxis[r][c] - truth.zAxis[r][c]) <= 10.0, "$where: cell $r,$c is ${delta.suggested.zAxis[r][c]}, the car's is ${truth.zAxis[r][c]}")
                    if (c > 0) assertTrue(delta.suggested.zAxis[r][c] >= delta.suggested.zAxis[r][c - 1] - 1e-9, "$where: row $r falls")
                }
                val cells = delta.sampleCounts.sumOf { row -> row.count { it > 0 } }
                val error = kotlin.math.sqrt(rows.sumOf { (read(delta.suggested, it.rpm, it.loggedRelativeRequest!! / 100.0) - read(truth, it.rpm, it.loggedRelativeRequest!! / 100.0)).let { e -> e * e } } / rows.size)
                assertTrue(error <= 2 * noise * kotlin.math.sqrt(cells.toDouble() / rows.size), "$where: the rows read $error % off the car's table ($cells cells)")
            }
        }
    }

    @Test
    fun `clean duty from a table the file does not have is read back exactly`() {
        val imx = Map3d(arrayOf(0.0, 10000.0), arrayOf(1500.0, 6500.0), arrayOf(arrayOf(0.0, 100.0), arrayOf(0.0, 100.0)))
        val truth = carsOwn(steep = true)
        val file = Map3d(truth.xAxis, truth.yAxis, Array(truth.yAxis.size) { r -> Array(truth.xAxis.size) { c -> (truth.zAxis[r][c] - 12.0).coerceAtLeast(0.0) } })
        val rows = pulls(truth, 15.0..80.0, 0.0, 0)
        val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(rows, file, imx)
        assertNull(delta.refusal)
        assertNull(delta.note)
        for (row in rows) assertEquals(row.wgdc, read(delta.suggested, row.rpm, row.loggedRelativeRequest!! / 100.0), 0.5)
    }

    /** 30 % duty and boost 1000 hPa short: the step of 25 % asks the cell at 40 % for 110 %, which it cannot hold. */
    @Test
    fun `a step off the request the table cannot reach leaves the cells and names the speed`() {
        val short = held(4000.0, 20.0, 30.0, 5).map { it.copy(requestedMap = 2100.0, actualMap = 1100.0) }
        val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(short, anchored(), dutyIsHundredthOfRequest())

        assertNull(delta.refusal)
        assertEquals("KFLDRL cells kept where the step towards the request cannot be stored: 4000 rpm.", delta.note)
        assertEquals(30.0, delta.suggested.zAxis[0][1], 1e-9)
        assertEquals(0, delta.sampleCounts[0].sum())
    }

    private fun twoSpeeds(at4000: Array<Double>, at5000: Array<Double>) = Map3d(arrayOf(0.0, 20.0, 40.0), arrayOf(4000.0, 5000.0), arrayOf(at4000, at5000))

    /** Spool-up at 4100 rpm: 92 % duty and still 150 hPa short, so 0.04 x 150 = 6 % more is wanted, 98 %. */
    private fun spoolUp(rows: Int) = held(4100.0, 20.0, 92.0, rows).map { it.copy(requestedMap = 3000.0, actualMap = 2850.0) }

    /**
     * Seven rows off their request read 4000 rpm by 0.9 and 5000 rpm by 0.1: 6.3 rows and 0.7 of one. With 4000 rpm at
     * 100 % the reading still lacks (98 - 0.9 x 100) / 0.1 = 80 % at 5000 rpm, 40 more than the file has there. Such rows
     * only give a direction, so what less than one of them reads moves 15 % at most: 40 + 15 = 55. The 40 %
     * column, which nothing reads and 55 does not push, keeps the file's 60.
     */
    @Test
    fun `a cell that less than one row reads, none of them on its request, stays within 15 percent of the file's`() {
        val file = twoSpeeds(arrayOf(0.0, 40.0, 60.0), arrayOf(0.0, 40.0, 60.0))
        val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(spoolUp(7), file, dutyIsHundredthOfRequest())

        assertNull(delta.refusal)
        assertEquals(listOf(0.0, 100.0, 100.0), delta.suggested.zAxis[0].map { Math.round(it * 1e4) / 1e4 })
        assertEquals(listOf(0.0, 55.0, 60.0), delta.suggested.zAxis[1].map { Math.round(it * 1e4) / 1e4 })
    }

    /** The same cell with 50 % in the file, beside a column that twenty rows held at 30 %: the duty may not fall, so it goes below 50 - 15 = 35, to 30. */
    @Test
    fun `the order of duties goes before the 15 percent a thin cell may move`() {
        val file = twoSpeeds(arrayOf(0.0, 40.0, 60.0), arrayOf(0.0, 50.0, 60.0))
        val rows = spoolUp(7) + held(5000.0, 40.0, 30.0, 20)
        val row = OptimizerCalculator.suggestKfldrlFeedForwardDelta(rows, file, dutyIsHundredthOfRequest()).suggested.zAxis[1]

        assertEquals(row[2], row[1], 1e-6)
        assertEquals(30.0, row[2], 1.0)
    }

    /** More duty asked for never gives less: 60 % at 40 % and 30 % at 80 % cannot both be read. */
    @Test
    fun `logs that contradict each other are fitted and the speed named, not refused`() {
        val table = Map3d(arrayOf(0.0, 40.0, 80.0), arrayOf(4000.0), arrayOf(arrayOf(0.0, 40.0, 80.0)))
        val rows = held(4000.0, 40.0, 60.0, 8) + held(4000.0, 80.0, 30.0, 8)
        val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(rows, table, dutyIsHundredthOfRequest())

        assertNull(delta.refusal)
        assertEquals(45.0, delta.suggested.zAxis[0][1], 0.01)
        assertEquals(45.0, delta.suggested.zAxis[0][2], 0.01)
        assertEquals("KFLDRL misses the logged duty by more than the logs scatter at 4000 rpm.", delta.note)
    }

    /** The public 551M with two of its own logs: its spool-up readings are off the request, so none can refuse the table. */
    @Test
    fun `the 551M's own logs give a feed-forward KFLDRL`() {
        val defs = java.io.File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { data.parser.xdf.XdfParser.parseToList(it).second }
        val tables = java.io.File("example/me7/bin/8D0907551M-0002.bin").inputStream().use { data.parser.bin.BinParser.parseToList(it, defs) }
        val me7 = ecu.registry.EcuModules.forPlatform(data.model.EcuPlatform.ME7)
        val drl = me7.mapCatalog.resolveCanonicalMap("KFLDRL", tables, false)!!
        val imx = me7.mapCatalog.resolveCanonicalMap("KFLDIMX", tables, false)!!
        val logs = listOf("20180722_131032", "20200922_105012").map { java.io.File("example/me7/logs/me7/log_typical_$it.csv") }
        for (files in logs.map(::listOf) + listOf(logs)) {
            val values = me7.logs.parseLdrpidLogs(
                files = files, label = "551M", emptyMessage = null,
                kfldimxXSlope = domain.model.ldrpid.BoostControlProposal.loadAxisSlope(imx), carIs5120 = false
            ).me7FormatValues
            val proposal = domain.model.ldrpid.BoostControlProposal.propose(
                values, drl.second, imx.second,
                domain.model.ldrpid.BoostControlProposal.Options(mode = OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, correctTo20C = false)
            )
            assertTrue(proposal.proposesKfldrl, "${files.map { it.name }}: ${proposal.kfldrlNote}")
            assertTrue(proposal.kfldrlNote?.startsWith("No feed-forward") != true, "${files.map { it.name }}: ${proposal.kfldrlNote}")
        }
    }
}
