package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.session.readBoostIlimitChannelsWithFiles
import ecu.registry.EcuModules
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies Decision 3 end-to-end: controller-domain I-limit term subtraction across all three
 * KFLDIMX proposal paths, KFLDIMX axis reach to the calibration's boost request, and non-blocking
 * warnings/counts when optional maps or channels are missing.
 */
class BoostControlIlimitAndAxisTest {

    private val rpm = arrayOf(2000.0, 3000.0, 4000.0)
    private val duty = arrayOf(20.0, 40.0, 60.0, 80.0, 95.0)
    private val load = arrayOf(200.0, 400.0, 600.0, 800.0, 1000.0, 1200.0)

    private val identityKfldrl = Map3d(duty, rpm, Array(rpm.size) { arrayOf(20.0, 40.0, 60.0, 80.0, 95.0) })
    private val nonLinearKfldrl = Map3d(duty, rpm, Array(rpm.size) { arrayOf(10.0, 25.0, 50.0, 80.0, 95.0) })
    private val pidKfldimx = Map3d(load, rpm, Array(rpm.size) { r -> Array(load.size) { c -> 15.0 + c * 10.0 + r * 4.0 } })

    private data class Row(
        val rpm: Double,
        val duty: Double,
        val boost: Double,
        val request: Double,
        val baro: Double = 1000.0,
        val tans: Double = 20.0,
    )

    private fun buildLog(rows: List<Row>, includeTans: Boolean = true): Map<Header, List<Double>> = buildMap {
        put(Header.RPM_COLUMN_HEADER, rows.map { it.rpm })
        put(Header.THROTTLE_PLATE_ANGLE_HEADER, rows.map { 95.0 })
        put(Header.WASTEGATE_DUTY_CYCLE_HEADER, rows.map { it.duty })
        put(Header.BAROMETRIC_PRESSURE_HEADER, rows.map { it.baro })
        put(Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, rows.map { it.baro + it.boost })
        put(Header.REQUESTED_PRESSURE_HEADER, rows.map { it.baro + it.request })
        if (includeTans) put(Header.INTAKE_TEMPERATURE_HEADER, rows.map { it.tans })
    }

    private fun flatMap(xAxis: Array<Double>, yAxis: Array<Double>, value: Double): Map3d =
        Map3d(xAxis, yAxis, Array(yAxis.size) { Array(xAxis.size) { value } })

    private fun ldiataMap(atMinus10: Double, at20: Double, at60: Double): Map3d = Map3d(
        xAxis = arrayOf(-10.0, 20.0, 60.0),
        yAxis = arrayOf(0.0),
        zAxis = arrayOf(arrayOf(atMinus10, at20, at60)),
    )

    private fun kfldiopuMap(at850: Double, at1000: Double): Map3d = Map3d(
        xAxis = arrayOf(850.0, 1000.0),
        yAxis = rpm,
        zAxis = Array(rpm.size) { arrayOf(at850, at1000) },
    )

    @Test
    fun `linearization subtracts KFLDIOPU without double-correcting LDIATA when at 20C is on, and keeps KFLDRL and kept rows untouched`() {
        // Measure only RPM rows 2000 and 3000; leave 4000 unmeasured so it stays KEPT_NO_DATA.
        val rows = listOf(2000.0, 3000.0).flatMap { r ->
            listOf(20.0 to 300.0, 40.0 to 500.0, 60.0 to 700.0, 80.0 to 900.0, 95.0 to 1050.0)
                .flatMap { (d, b) -> List(3) { Row(r, d, b, b, baro = 850.0, tans = -10.0) } }
        }
        val values = buildLog(rows)
        val ilimitMaps = IlimitMaps(
            kfldiopu = kfldiopuMap(at850 = -4.0, at1000 = 0.0),
            ldiata = ldiataMap(atMinus10 = 5.0, at20 = 0.0, at60 = -3.0),
        )

        val baselineAt20C = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = values,
                kfldrl = identityKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID, correctTo20C = true),
            )
        )
        val withTermsAt20C = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = values,
                kfldrl = identityKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID, correctTo20C = true),
                ilimitMaps = ilimitMaps,
            )
        )
        val baselineRaw = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = values,
                kfldrl = identityKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID, correctTo20C = false),
            )
        )
        val withTermsRaw = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = values,
                kfldrl = identityKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID, correctTo20C = false),
                ilimitMaps = ilimitMaps,
            )
        )

        // KFLDRL is untouched by I-limit terms.
        for (r in identityKfldrl.zAxis.indices) {
            for (c in identityKfldrl.zAxis[r].indices) {
                assertEquals(baselineAt20C.kfldrl.zAxis[r][c], withTermsAt20C.kfldrl.zAxis[r][c], 1e-9)
            }
        }

        // At 20 °C: LDIATA evaluated at 20 °C (0 %), KFLDIOPU at 850 hPa (-4 %) -> total = -4 % -> KFLDIMX on the line = base + 4.
        // Col 0 (200 hPa) is below the lowest logged boost so it keeps the file value (capped at line start) without I-limit offset.
        for (r in 0..1) {
            assertFalse(withTermsAt20C.measured.rowOutcomes[r].isKept)
            assertEquals(baselineAt20C.kfldimx.zAxis[r][0], withTermsAt20C.kfldimx.zAxis[r][0], 1e-6, "at-20C below-line col 0 row $r")
            for (c in 1 until withTermsAt20C.kfldimx.xAxis.size) {
                val expected = (baselineAt20C.kfldimx.zAxis[r][c] + 4.0).coerceIn(0.0, 100.0)
                assertEquals(expected, withTermsAt20C.kfldimx.zAxis[r][c], 1e-6, "at-20C row $r col $c")
            }
        }
        // Row 2 (4000 rpm) is KEPT_NO_DATA -> stays identical to baseline (not shifted by I-limit offset).
        assertTrue(withTermsAt20C.measured.rowOutcomes[2].isKept)
        for (c in withTermsAt20C.kfldimx.xAxis.indices) {
            assertEquals(baselineAt20C.kfldimx.zAxis[2][c], withTermsAt20C.kfldimx.zAxis[2][c], 1e-9, "kept row col $c")
        }

        // Without 20 °C correction: KFLDIOPU (-4 %) + LDIATA(-10 °C) (+5 %) = +1 % -> KFLDIMX on the line = base - 1.
        // Col 0 (200 hPa < 300 hPa) stays at the file value (15% / 19%) without subtracting the offset.
        for (r in 0..1) {
            assertEquals(baselineRaw.kfldimx.zAxis[r][0], withTermsRaw.kfldimx.zAxis[r][0], 1e-6, "raw below-line col 0 row $r")
            for (c in 1 until withTermsRaw.kfldimx.xAxis.size) {
                val expected = (baselineRaw.kfldimx.zAxis[r][c] - 1.0).coerceIn(0.0, 100.0)
                assertEquals(expected, withTermsRaw.kfldimx.zAxis[r][c], 1e-6, "raw row $r col $c")
            }
        }

        // repropose preserves the per-RPM offset on the line when a measured cell is edited, while below-line col 0 stays untouched.
        val edited = Map3d(withTermsAt20C.measured.nonLinearOutput)
        edited.zAxis[0][2] += 0.5
        val reproposed = BoostControlProposal.repropose(
            previous = withTermsAt20C,
            edited = edited,
            kfldrl = identityKfldrl,
            kfldimx = pidKfldimx,
            options = BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID, correctTo20C = true),
        )
        val baselineReproposed = BoostControlProposal.repropose(
            previous = baselineAt20C,
            edited = edited,
            kfldrl = identityKfldrl,
            kfldimx = pidKfldimx,
            options = BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID, correctTo20C = true),
        )
        assertEquals(baselineReproposed.kfldimx.zAxis[0][0], reproposed.kfldimx.zAxis[0][0], 1e-6, "repropose below-line col 0")
        for (c in 1 until reproposed.kfldimx.xAxis.size) {
            val expected = (baselineReproposed.kfldimx.zAxis[0][c] + 4.0).coerceIn(0.0, 100.0)
            assertEquals(expected, reproposed.kfldimx.zAxis[0][c], 1e-6, "repropose row 0 col $c")
        }
    }

    @Test
    fun `steady-duty and inverted paths keep cold on-target rows and subtract full controller-domain terms`() {
        // Cold intake air (-10 °C), on-target steady pull at 3000 rpm, 800 hPa relative, 80 % logged actuator duty.
        // With nonLinearKfldrl (x: [20, 40, 60, 80, 95] -> z: [10, 25, 50, 80, 95]),
        // 50 % actuator duty inverts to exactly 60 % controller duty!
        val rows = List(12) {
            Row(rpm = 3000.0, duty = 50.0, boost = 800.0, request = 800.0, baro = 950.0, tans = -10.0)
        }
        val values = buildLog(rows)
        val maps = IlimitMaps(
            kfldiopu = flatMap(arrayOf(850.0, 1000.0), rpm, -10.0),
            ldiata = ldiataMap(atMinus10 = 6.0, at20 = 0.0, at60 = -2.0),
            kfldiwl = flatMap(arrayOf(10.0, 50.0), arrayOf(20.0, 80.0), 12.0), // paired with KFLDIOPU: net +2.0 %
            kfldibs = flatMap(arrayOf(12.0, 14.0), rpm, 3.0),
        )
        // Expected static terms = LDIATA(-10)=+6 + KFLDIOPU(-10) + KFLDIWL_warm(+12) + KFLDIBS(+3) = +11.0 %.
        // Adaptation = ldimxrk_w - ldimxr_w = +2.0 % -> total = +13.0 %.
        val channels = IlimitChannels(
            coolantC = List(rows.size) { 90.0 },
            batteryVoltage = List(rows.size) { 13.8 },
            iLimitRef = List(rows.size) { 60.0 }, // ignored for staticTerms because runFileKfldimxByRow is empty
            iLimitCorr = List(rows.size) { 62.0 },
        )

        val steady = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = values,
                kfldrl = nonLinearKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 0.0,
                ),
                ilimitMaps = maps,
                ilimitChannels = channels,
            )
        )
        val inverted = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = values,
                kfldrl = nonLinearKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    invertThroughKfldrl = true,
                    overheadPercent = 0.0,
                ),
                ilimitMaps = maps,
                ilimitChannels = channels,
            )
        )

        assertTrue(steady.proposesKfldimx, "cold on-target rows must be kept")
        assertTrue(inverted.proposesKfldimx, "cold on-target rows must be kept")
        assertEquals(0, steady.rowsWithoutWarmCoolant)
        assertEquals(0, steady.rowsWithoutBatteryVoltage)

        // Row 1 = 3000 rpm, Col 3 = 800 hPa
        // Steady (invert off): invertKfldrl(50.0) = 60.0, subtract 13.0 -> 47.0, forward through KFLDRL:
        // KFLDRL segment [40->25, 60->50]: 25 + (47 - 40) / 20 * 25 = 33.75 %
        assertEquals(33.75, steady.kfldimx.zAxis[1][3], 1e-6, "steady-duty KFLDIMX subtracts terms in controller domain and maps back through KFLDRL")
        // Inverted: invertKfldrl(50.0) = 60.0, then 60.0 - 13.0 = 47.0 %
        assertEquals(47.0, inverted.kfldimx.zAxis[1][3], 1e-6, "inverted KFLDIMX inverts through KFLDRL then subtracts terms")
    }

    @Test
    fun `steady-duty without invert matches direct subtraction across ends and signs on identity KFLDRL`() {
        // Identity KFLDRL has breakpoints [20, 40, 60, 80, 95].
        // Exercise: above last breakpoint (98 - 5 = 93), below first breakpoint (22 - 5 = 17),
        // negative terms (50 - (-5) = 55; 92 - (-5) = 97), and zero terms (98 -> 98; 12 -> 12).
        data class Case(val duty: Double, val terms: Double, val expected: Double, val label: String)
        val cases = listOf(
            Case(duty = 98.0, terms = 5.0, expected = 93.0, label = "above last breakpoint"),
            Case(duty = 22.0, terms = 5.0, expected = 17.0, label = "result below first breakpoint"),
            Case(duty = 50.0, terms = -5.0, expected = 55.0, label = "negative terms inside range"),
            Case(duty = 92.0, terms = -5.0, expected = 97.0, label = "negative terms above last breakpoint"),
            Case(duty = 98.0, terms = 0.0, expected = 98.0, label = "zero terms above last breakpoint"),
            Case(duty = 12.0, terms = 0.0, expected = 12.0, label = "zero terms below first breakpoint"),
        )
        for (c in cases) {
            val rows = List(12) {
                Row(rpm = 3000.0, duty = c.duty, boost = 800.0, request = 800.0, baro = 1000.0, tans = 20.0)
            }
            val maps = if (c.terms == 0.0) IlimitMaps.EMPTY else IlimitMaps(
                ldiata = ldiataMap(atMinus10 = c.terms, at20 = c.terms, at60 = c.terms)
            )
            val result = BoostControlProposal.propose(
                BoostControlProposal.Inputs(
                    values = buildLog(rows),
                    kfldrl = identityKfldrl,
                    kfldimx = pidKfldimx,
                    options = BoostControlProposal.Options(
                        mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                        kfldimxFromSteadyDuty = true,
                        overheadPercent = 0.0,
                    ),
                    ilimitMaps = maps,
                )
            )
            assertTrue(result.proposesKfldimx, "case ${c.label} must propose KFLDIMX")
            assertEquals(c.expected, result.kfldimx.zAxis[1][3], 1e-6, "identity KFLDRL ${c.label}")
        }
    }

    @Test
    fun `steady-duty without invert scales controller terms by local KFLDRL slope and falls back when KFLDRL is degenerate`() {
        // Slope = 2.0 on [40, 60] (z: [30, 70]): logged 60% inverts to 55%, minus 5% terms = 50%,
        // forward through KFLDRL gives 50% (a 10% actuator shift, not 5%).
        val slope2Kfldrl = Map3d(duty, rpm, Array(rpm.size) { arrayOf(10.0, 30.0, 70.0, 90.0, 95.0) })
        val degenerateKfldrl = Map3d(arrayOf(50.0), rpm, Array(rpm.size) { arrayOf(50.0) })
        val rows = List(12) {
            Row(rpm = 3000.0, duty = 60.0, boost = 800.0, request = 800.0, baro = 1000.0, tans = 20.0)
        }
        val maps = IlimitMaps(ldiata = ldiataMap(atMinus10 = 5.0, at20 = 5.0, at60 = 5.0))

        val scaled = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = buildLog(rows),
                kfldrl = slope2Kfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 8.0,
                ),
                ilimitMaps = maps,
            )
        )
        assertEquals(50.0 * 1.08, scaled.kfldimx.zAxis[1][3], 1e-6, "slope-2 KFLDRL turns 5% controller term into 10% actuator shift")

        val fallback = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = buildLog(rows),
                kfldrl = degenerateKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 8.0,
                ),
                ilimitMaps = maps,
            )
        )
        assertEquals((60.0 - 5.0) * 1.08, fallback.kfldimx.zAxis[1][3], 1e-6, "degenerate KFLDRL falls back to direct subtraction")
    }

    @Test
    fun `steady duty keeps the limit when ECU terms use up nonzero logged duty`() {
        val row = Row(rpm = 3000.0, duty = 4.0, boost = 800.0, request = 800.0, baro = 1000.0, tans = 20.0)
        val maps = IlimitMaps(ldiata = ldiataMap(atMinus10 = 5.0, at20 = 5.0, at60 = 5.0))
        val fullIdentity = Map3d(arrayOf(0.0, 100.0), rpm, Array(rpm.size) { arrayOf(0.0, 100.0) })
        for (invert in listOf(false, true)) {
            fun proposal(rows: List<Row>) = BoostControlProposal.propose(
                BoostControlProposal.Inputs(
                    values = buildLog(rows),
                    kfldrl = fullIdentity,
                    kfldimx = pidKfldimx,
                    options = BoostControlProposal.Options(
                        mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                        kfldimxFromSteadyDuty = true,
                        invertThroughKfldrl = invert,
                        overheadPercent = 0.0,
                    ),
                    ilimitMaps = maps,
                )
            )
            val rejected = proposal(List(12) { row })
            assertEquals(null, rejected.kfldimxNote, "logged 4% is not a zero-duty log, invert=$invert")
            assertEquals(49.0, rejected.kfldimx.zAxis[1][3], 1e-6, "file limit, invert=$invert")
            assertEquals(0, rejected.kfldimxSampleCounts[1][3])
            assertFalse(rejected.proposesKfldimx, "no supported cells, invert=$invert")

            val mixed = proposal(List(11) { row } + row.copy(duty = 17.0))
            assertEquals(12.0, mixed.kfldimx.zAxis[1][3], 1e-6, "positive maximum, invert=$invert")
            assertEquals(12, mixed.kfldimxSampleCounts[1][3])
            assertTrue(mixed.proposesKfldimx)
        }
    }

    @Test
    fun `logged ldimxr_w uses the revision KFLDIMX that ran the log and never carries sparse rows forward`() {
        // 12 on-target rows at 3000 rpm, 800 hPa, 70 % duty.
        // Revision BIN KFLDIMX at (3000, 800) = 50 %; open draft KFLDIMX at (3000, 800) = 49 % (different!).
        // First 6 rows log ldimxr_w = 60 % (static = 60 - 50 = +10 %) and ldimxrk_w = 62 % (adapt = +2 % -> total = +12 %).
        // Last 6 rows have NaN for ldimxr_w/ldimxrk_w -> must fall back to maps (LDIATA = +4 %, adapt = 0 % -> total = +4 %).
        val rows = List(12) {
            Row(rpm = 3000.0, duty = 70.0, boost = 800.0, request = 800.0, baro = 1000.0, tans = -10.0)
        }
        val runFileImx = flatMap(load, rpm, 50.0)
        val openDraftImx = Map3d(load, rpm, Array(rpm.size) { r -> Array(load.size) { c -> 10.0 + c * 5.0 + r * 3.0 } })
        val maps = IlimitMaps(ldiata = ldiataMap(atMinus10 = 4.0, at20 = 0.0, at60 = 0.0))
        val channels = IlimitChannels(
            iLimitRef = List(6) { 60.0 } + List(6) { Double.NaN },
            iLimitCorr = List(6) { 62.0 } + List(6) { Double.NaN },
        )

        val steady = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = buildLog(rows),
                kfldrl = identityKfldrl,
                kfldimx = openDraftImx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 0.0,
                ),
                ilimitMaps = maps,
                ilimitChannels = channels,
                runFileKfldimxByRow = List(rows.size) { runFileImx },
            )
        )
        // Steady takes max observed adjusted duty in the cell:
        // First 6 rows -> 70 - 12 = 58 %; Last 6 rows (sparse NaN NOT carried forward!) -> 70 - 4 = 66 %.
        // Max = 66 % (proves sparse NaN rows were NOT carried forward from row 5's +12 % offset!).
        assertEquals(66.0, steady.kfldimx.zAxis[1][3], 1e-6)

        // When all 12 rows have ldimxr_w = 60, ldimxrk_w = 62 -> uses runFileImx (50 %), NOT openDraftImx: 70 - 12 = 58 %.
        val allLogged = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = buildLog(rows),
                kfldrl = identityKfldrl,
                kfldimx = openDraftImx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 0.0,
                ),
                ilimitMaps = maps,
                ilimitChannels = IlimitChannels(
                    iLimitRef = List(12) { 60.0 },
                    iLimitCorr = List(12) { 62.0 },
                ),
                runFileKfldimxByRow = List(rows.size) { runFileImx },
            )
        )
        assertEquals(58.0, allLogged.kfldimx.zAxis[1][3], 1e-6)
    }

    @Test
    fun `missing channels, missing maps, and CWLDIMX warn and count without blocking`() {
        val rows = List(12) {
            Row(rpm = 3000.0, duty = 60.0, boost = 800.0, request = 800.0, baro = 950.0, tans = 20.0)
        }
        val maps = IlimitMaps(
            kfldiopu = flatMap(arrayOf(850.0, 1000.0), rpm, -10.0),
            kfldiwl = flatMap(arrayOf(10.0, 50.0), arrayOf(20.0, 80.0), 12.0),
            kfldibs = flatMap(arrayOf(12.0, 14.0), rpm, 3.0),
            cwldimx = 1.0,
            missingMaps = listOf("LDIATA not found"),
        )
        // Cold coolant (45 °C) and missing battery voltage on 5 of the 12 rows.
        val channels = IlimitChannels(
            coolantC = List(7) { 90.0 } + List(5) { 45.0 },
            batteryVoltage = List(7) { 13.5 } + List(5) { Double.NaN },
        )
        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = buildLog(rows),
                kfldrl = identityKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 0.0,
                ),
                ilimitMaps = maps,
                ilimitChannels = channels,
            )
        )
        assertTrue(proposal.proposesKfldimx, "missing optional channels or CWLDIMX must never block")
        assertEquals(5, proposal.rowsWithoutWarmCoolant)
        assertEquals(5, proposal.rowsWithoutBatteryVoltage)
        assertTrue(proposal.ilimitWarnings.any { "LDIATA" in it })
        assertTrue(proposal.ilimitWarnings.any { "CWLDIMX" in it })
    }

    @Test
    fun `KFLDIMX pressure axis reaches the file boost request and stays inside maxEncodableX`() {
        val rows = listOf(2000.0, 3000.0).flatMap { r ->
            listOf(20.0 to 300.0, 40.0 to 500.0, 60.0 to 700.0, 80.0 to 900.0)
                .flatMap { (d, b) -> List(3) { Row(r, d, b, b) } }
        }
        val values = buildLog(rows)
        val stockImx = Map3d(arrayOf(200.0, 400.0, 600.0, 800.0, 1000.0), rpm, Array(rpm.size) { Array(5) { 50.0 } })

        // File requests 1550 hPa -> axis reaches 1600 hPa even with allowExpandPastNative = false.
        val expanded = LdrpidCalculator.calculateWithCounts(
            values = values,
            kfldrlMap = identityKfldrl,
            kfldimxMap = stockImx,
            allowExpandPastNative = false,
            maxEncodableX = 2500.0,
            maxRequestMbar = 1550.0,
        )
        assertEquals(1600.0, expanded.kfldimx.xAxis.last(), 1e-6)

        // File requests 3000 hPa, but axis can only store up to 2200 hPa -> capped at 2200 hPa.
        val capped = LdrpidCalculator.calculateWithCounts(
            values = values,
            kfldrlMap = identityKfldrl,
            kfldimxMap = stockImx,
            allowExpandPastNative = false,
            maxEncodableX = 2200.0,
            maxRequestMbar = 3000.0,
        )
        assertEquals(2200.0, capped.kfldimx.xAxis.last(), 1e-6)

        // Without maxRequestMbar -> stays capped at stock native max (1000 hPa).
        val unrequested = LdrpidCalculator.calculateWithCounts(
            values = values,
            kfldrlMap = identityKfldrl,
            kfldimxMap = stockImx,
            allowExpandPastNative = false,
            maxEncodableX = 2500.0,
            maxRequestMbar = null,
        )
        assertTrue(unrequested.kfldimx.xAxis.last() <= 1000.0 + 1e-6)
    }

    @Test
    fun `FileBoostRequest computes ME7 LDRXN capped by KFLDHBN and MED17 KFVNTUXS capped by PVDSRXABS`() {
        val ldrxnDef = TableDefinition(
            tableName = "LDRXN",
            tableDescription = "Maximum specified load",
            xAxis = AxisDefinition(id = "x", type = 0, address = 1, indexCount = 3, sizeBits = 16, rowCount = 1, columnCount = 3, unit = "RPM", equation = "X", varId = "X", axisValues = emptyList()),
            yAxis = null,
            zAxis = AxisDefinition(id = "z", type = 0, address = 10, indexCount = 3, sizeBits = 16, rowCount = 1, columnCount = 3, unit = "%", equation = "X", varId = "X", axisValues = emptyList()),
        )
        val ldrxnMap = Map3d(arrayOf(2000.0, 4000.0, 6000.0), arrayOf(0.0), arrayOf(arrayOf(160.0, 220.0, 200.0)))
        val kfldhbnDef = TableDefinition(
            tableName = "KFLDHBN",
            tableDescription = "Maximum pressure ratio",
            xAxis = AxisDefinition(id = "x", type = 0, address = 20, indexCount = 2, sizeBits = 8, rowCount = 1, columnCount = 2, unit = "RPM", equation = "X", varId = "X", axisValues = emptyList()),
            yAxis = AxisDefinition(id = "y", type = 0, address = 30, indexCount = 2, sizeBits = 8, rowCount = 2, columnCount = 1, unit = "C", equation = "X", varId = "X", axisValues = emptyList()),
            zAxis = AxisDefinition(id = "z", type = 0, address = 40, indexCount = 4, sizeBits = 8, rowCount = 2, columnCount = 2, unit = "-", equation = "X", varId = "X", axisValues = emptyList()),
        )
        val kfldhbnMap = Map3d(arrayOf(2000.0, 6000.0), arrayOf(0.0, 40.0), arrayOf(arrayOf(2.2, 2.2), arrayOf(2.2, 2.2)))

        val uncappedMe7 = FileBoostRequest.maxRelativeMbar(EcuPlatform.ME7, listOf(ldrxnDef to ldrxnMap))
        val cappedMe7 = FileBoostRequest.maxRelativeMbar(EcuPlatform.ME7, listOf(ldrxnDef to ldrxnMap, kfldhbnDef to kfldhbnMap))
        assertNotNull(uncappedMe7)
        assertNotNull(cappedMe7)
        assertTrue(uncappedMe7 > cappedMe7, "KFLDHBN ceiling must cap LDRXN boost request")
        assertEquals(1.2 * 1013.25, cappedMe7, 1.0)

        val kfvntuxsDef = TableDefinition(
            tableName = "Turbo limit Gasoline 1",
            tableDescription = "KFVNTUXS Gasoline 1",
            xAxis = AxisDefinition(id = "x", type = 0, address = 100, indexCount = 2, sizeBits = 16, rowCount = 1, columnCount = 2, unit = "RPM", equation = "X", varId = "X", axisValues = emptyList()),
            yAxis = AxisDefinition(id = "y", type = 0, address = 110, indexCount = 2, sizeBits = 16, rowCount = 2, columnCount = 1, unit = "hPa", equation = "X", varId = "X", axisValues = emptyList()),
            zAxis = AxisDefinition(id = "z", type = 0, address = 120, indexCount = 4, sizeBits = 16, rowCount = 2, columnCount = 2, unit = "-", equation = "X", varId = "X", axisValues = emptyList()),
        )
        val kfvntuxsMap = Map3d(arrayOf(2500.0, 6000.0), arrayOf(800.0, 1050.0), arrayOf(arrayOf(3.0, 3.0), arrayOf(3.0, 3.0)))
        val pvdsrxabsDef = TableDefinition(
            tableName = "Absolute boost ceiling",
            tableDescription = "PVDSRXABS",
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(id = "z", type = 0, address = 150, indexCount = 1, sizeBits = 16, rowCount = 1, columnCount = 1, unit = "hPa", equation = "X", varId = "X", axisValues = emptyList()),
        )
        val pvdsrxabsMap = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2600.0)))

        val med17Max = FileBoostRequest.maxRelativeMbar(
            EcuPlatform.MED17,
            listOf(kfvntuxsDef to kfvntuxsMap, pvdsrxabsDef to pvdsrxabsMap),
        )
        assertNotNull(med17Max)
        assertEquals(2600.0 - 1013.25, med17Max, 1e-6)
    }

    @Test
    fun `real 551M calibration resolves IlimitMaps and FileBoostRequest and produces finite KFLDIMX`() {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val logFile = File("example/me7/logs/me7/log_typical_20200825_141742.csv")
        val defs = XdfParser.parseToList(xdf.inputStream()).second
        val tables = BinParser.parseToList(bin.inputStream(), defs)

        val ilimitMaps = IlimitMaps.resolve(tables)
        assertNotNull(ilimitMaps.kfldiopu, "551M XDF holds KFLDIOPU")
        assertNotNull(ilimitMaps.ldiata, "551M XDF holds LDIATA")
        assertTrue(ilimitMaps.kfldiopuStandaloneAllowed, "ME7 KFLDIOPU is near zero at sea level")

        val maxReq = FileBoostRequest.maxRelativeMbar(EcuPlatform.ME7, tables)
        assertNotNull(maxReq)
        assertTrue(maxReq in 400.0..1200.0, "stock 551M relative boost request should be realistic, got $maxReq")

        val kfldrl = tables.first { it.first.tableName == "KFLDRL" }.second
        val kfldimx = tables.first { it.first.tableName == "KFLDIMX" }.second
        val parsed = EcuModules.forPlatform(EcuPlatform.ME7).logs.parseLdrpidLogs(
            files = listOf(logFile),
            label = logFile.name,
            emptyMessage = null,
            kfldimxXSlope = null,
            carIs5120 = false,
            onProgress = { _, _ -> },
        )
        val ilimitRead = readBoostIlimitChannelsWithFiles(EcuPlatform.ME7, listOf(logFile))
        val parsedRows = parsed.me7FormatValues[Header.TIME_STAMP_COLUMN_HEADER]?.size ?: 0
        assertEquals(parsedRows, ilimitRead.rowsPerFile.sumOf { it.second }, "per-file row count matches parsed log")

        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = parsed.me7FormatValues,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                ilimitMaps = ilimitMaps,
                ilimitChannels = ilimitRead.channels,
                maxFileRequestMbar = maxReq,
            )
        )
        assertTrue(proposal.kfldimx.zAxis.all { row -> row.all { it.isFinite() } })
    }

    @Test
    @RequiresPrivateTestData
    fun `real MED17 calibration aligns IlimitChannels and computes finite KFLDIMX without blocking`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-4-alpha.bin")
        val logFile = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")

        val defs = XdfParser.parseToList(xdf.inputStream()).second
        val tables = BinParser.parseToList(bin.inputStream(), defs)
        val ilimitMaps = IlimitMaps.resolve(tables)
        assertNotNull(ilimitMaps.kfldiopu, "404E XDF holds KFLDIOPU")
        assertNotNull(ilimitMaps.ldiata, "404E XDF holds LDIATA")
        assertNotNull(ilimitMaps.kfldiwl, "404E XDF holds KFLDIWL")
        assertNotNull(ilimitMaps.kfldibs, "404E XDF holds KFLDIBS")

        val kfldrl = assertNotNull(
            tables.firstOrNull { (d, _) ->
                d.tableDescription.trim().startsWith("KFLDRL ", ignoreCase = true) ||
                    d.tableName.equals("KFLDRL", ignoreCase = true)
            }
        ).second
        val kfldimx = assertNotNull(
            tables.firstOrNull { (d, _) ->
                d.tableDescription.trim().startsWith("KFLDIMX ", ignoreCase = true) ||
                    d.tableName.equals("KFLDIMX", ignoreCase = true)
            }
        ).second
        val parsed = EcuModules.forPlatform(EcuPlatform.MED17).logs.parseLdrpidLogs(
            files = listOf(logFile),
            label = logFile.name,
            emptyMessage = null,
            kfldimxXSlope = null,
            carIs5120 = false,
            onProgress = { _, _ -> },
        )
        val ilimitRead = readBoostIlimitChannelsWithFiles(EcuPlatform.MED17, listOf(logFile))
        val parsedRows = parsed.me7FormatValues[Header.TIME_STAMP_COLUMN_HEADER]?.size ?: 0
        assertEquals(parsedRows, ilimitRead.rowsPerFile.sumOf { it.second })
        assertTrue(ilimitRead.channels.iLimitRef.any { it.isFinite() }, "MED17 log carries logged I-limit reference")
        assertTrue(ilimitRead.channels.iLimitCorr.any { it.isFinite() }, "MED17 log carries logged I-limit corrected reference")

        val maxReq = FileBoostRequest.maxRelativeMbar(EcuPlatform.MED17, tables)
        assertNotNull(maxReq)
        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = parsed.me7FormatValues,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                ilimitMaps = ilimitMaps,
                ilimitChannels = ilimitRead.channels,
                runFileKfldimxByRow = List(parsedRows) { kfldimx },
                maxFileRequestMbar = maxReq,
            )
        )
        assertTrue(proposal.kfldimx.zAxis.all { row -> row.all { it.isFinite() } })
    }

    @Test
    fun `a leading ramp gives the same KFLDIMX as deleting its six rows`() {
        assertLeadingRampKeepsHold(List(41) { 1050.0 })
    }

    @Test
    fun `a leading ramp leaves every held row when the request jitters one count`() {
        assertLeadingRampKeepsHold(List(41) { if (it % 2 == 0) 1050.0 else 1070.0 })
    }

    @Test
    fun `a leading ramp leaves every held row when the request drifts slowly`() {
        assertLeadingRampKeepsHold(List(41) { 1050.0 + it })
    }

    private fun assertLeadingRampKeepsHold(requests: List<Double>) {
        val ramp = List(6) { i ->
            val pressure = 750.0 + i * 50.0
            Row(3000.0, 90.0, pressure, pressure)
        }
        val hold = requests.map { Row(3000.0, 60.0, it, it) }
        fun propose(from: Int) = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = buildLog((ramp + hold).drop(from)) + mapOf(
                    Header.TIME_STAMP_COLUMN_HEADER to (from until 47).map { it * 0.05 },
                    Header.SELECTED_GEAR_HEADER to List(47 - from) { 3.0 },
                ),
                kfldrl = identityKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 0.0,
                ),
            ),
        )

        val withRamp = propose(0)
        val holdOnly = propose(6)
        assertEquals(49.0, withRamp.kfldimx.zAxis[1][3], "800 hPa keeps the file value")
        assertEquals(0, withRamp.kfldimxSampleCounts[1][3])
        assertEquals(60.0, withRamp.kfldimx.zAxis[1][4], "1000 hPa uses only held duty")
        assertEquals(41, withRamp.kfldimxSampleCounts[1][4])
        assertEquals(holdOnly.kfldimx.zAxis.map { it.toList() }, withRamp.kfldimx.zAxis.map { it.toList() })
        assertEquals(holdOnly.kfldimxSampleCounts.map { it.toList() }, withRamp.kfldimxSampleCounts.map { it.toList() })
    }

    @Test
    fun `steady duty rejects a crossing and retains the holds on either side of a lift`() {
        val values = buildLog(
            List(10) { Row(2000.0, 50.0, 800.0, 800.0) } +
                listOf(
                    Row(2000.0, 0.0, 0.0, 0.0),
                    Row(3000.0, 88.0, 930.0, 930.0),
                    Row(3000.0, 88.0, 1000.0, 1000.0),
                    Row(3000.0, 88.0, 1100.0, 1100.0),
                    Row(3000.0, 0.0, 0.0, 0.0),
                    Row(3000.0, 60.0, 1000.0, 1000.0),
                    Row(3000.0, 60.0, 1000.0, 1000.0),
                ),
        ) + mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(17) { it * 0.05 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(17) { if (it == 10 || it == 14) 15.0 else 95.0 },
            Header.SELECTED_GEAR_HEADER to List(17) { 3.0 },
        )
        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = values,
                kfldrl = identityKfldrl,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 0.0,
                ),
            )
        )

        assertEquals(10, proposal.kfldimxSampleCounts[0][3])
        assertEquals(50.0, proposal.kfldimx.zAxis[0][3])
        assertEquals(2, proposal.kfldimxSampleCounts[1][4])
        assertEquals(60.0, proposal.kfldimx.zAxis[1][4])
    }

    @Test
    fun `steady duty preserves a repeated dip across two pulls separated only by a throttle lift`() {
        val fullIdentity = Map3d(arrayOf(0.0, 100.0), rpm, Array(rpm.size) { arrayOf(0.0, 100.0) })
        val rpms = listOf(
            2000.0, 2000.0, 2000.0, 2000.0,
            3000.0, 3000.0,
            2900.0,
            3000.0, 3000.0,
            4000.0, 4000.0, 4000.0, 4000.0,
        )
        val throttles = listOf(
            95.0, 95.0, 95.0, 95.0,
            95.0, 95.0,
            15.0,
            95.0, 95.0,
            95.0, 95.0, 95.0, 95.0,
        )
        val duties = listOf(
            80.0, 80.0, 80.0, 80.0,
            25.0, 25.0,
            0.0,
            25.0, 25.0,
            78.0, 78.0, 78.0, 78.0,
        )
        val actualAbs = listOf(
            1800.0, 1800.0, 1800.0, 1800.0,
            1800.0, 1800.0,
            1000.0,
            1800.0, 1800.0,
            1800.0, 1800.0, 1800.0, 1800.0,
        )
        val reqAbs = listOf(
            1800.0, 1800.0, 1800.0, 1800.0,
            1800.0, 1800.0,
            0.0,
            1800.0, 1800.0,
            1800.0, 1800.0, 1800.0, 1800.0,
        )
        val values = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(rpms.size) { it * 0.1 },
            Header.RPM_COLUMN_HEADER to rpms,
            Header.THROTTLE_PLATE_ANGLE_HEADER to throttles,
            Header.WASTEGATE_DUTY_CYCLE_HEADER to duties,
            Header.BAROMETRIC_PRESSURE_HEADER to List(rpms.size) { 1000.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to actualAbs,
            Header.REQUESTED_PRESSURE_HEADER to reqAbs,
            Header.SELECTED_GEAR_HEADER to List(rpms.size) { 3.0 },
        )

        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = values,
                kfldrl = fullIdentity,
                kfldimx = pidKfldimx,
                options = BoostControlProposal.Options(
                    mode = BoostControlMode.BOSCH_LINEARIZED_PID,
                    kfldimxFromSteadyDuty = true,
                    overheadPercent = 0.0,
                ),
            )
        )

        assertEquals(25.0, proposal.kfldimx.zAxis[1][3], 1e-6)
        assertEquals(4, proposal.kfldimxSampleCounts[1][3])
    }
}
