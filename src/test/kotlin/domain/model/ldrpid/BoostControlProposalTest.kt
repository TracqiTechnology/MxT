package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import ecu.registry.EcuModules
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The proposal Boost Control shows, per strategy, held against the calculations it is made of. */
class BoostControlProposalTest {

    private val rpm = arrayOf(2000.0, 3000.0)
    private val duty = arrayOf(20.0, 40.0, 60.0, 80.0, 95.0)
    private val load = arrayOf(200.0, 400.0, 600.0, 800.0, 1000.0, 1200.0)

    private val kfldrl = Map3d(duty, rpm, Array(rpm.size) { arrayOf(20.0, 40.0, 60.0, 80.0, 95.0) })

    /** KFLDIMX that differs by rpm: the Bosch PID. */
    private val pidKfldimx = Map3d(load, rpm, Array(rpm.size) { r -> Array(load.size) { c -> 10.0 + c * 10.0 + r * 5.0 } })

    /** The same at every rpm: a feed-forward tune. */
    private val feedForwardKfldimx = Map3d(load, rpm, Array(rpm.size) { Array(load.size) { c -> 10.0 + c * 10.0 } })

    private data class Row(
        val rpm: Double, val duty: Double, val boost: Double, val request: Double, val tans: Double = 20.0
    )

    private fun log(rows: List<Row>, withTans: Boolean = false): Map<Header, List<Double>> = buildMap {
        put(Header.RPM_COLUMN_HEADER, rows.map { it.rpm })
        put(Header.THROTTLE_PLATE_ANGLE_HEADER, rows.map { 90.0 })
        put(Header.WASTEGATE_DUTY_CYCLE_HEADER, rows.map { it.duty })
        put(Header.BAROMETRIC_PRESSURE_HEADER, rows.map { 1000.0 })
        put(Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, rows.map { 1000.0 + it.boost })
        put(Header.REQUESTED_PRESSURE_HEADER, rows.map { 1000.0 + it.request })
        if (withTans) put(Header.INTAKE_TEMPERATURE_HEADER, rows.map { it.tans })
    }

    /** Boost rising with duty at both rpm, on the request at every row. */
    private val rising = rpm.flatMap { at ->
        listOf(20.0 to 300.0, 40.0 to 500.0, 60.0 to 800.0, 80.0 to 1000.0, 95.0 to 1100.0)
            .flatMap { (d, b) -> List(3) { Row(at, d, b, b) } }
    }

    private fun entries(rows: List<Row>) = rows.map {
        OptimizerCalculator.WotLogEntry(
            rpm = it.rpm, requestedLoad = 0.0, actualLoad = 0.0, requestedMap = 1000.0 + it.request,
            actualMap = 1000.0 + it.boost, barometricPressure = 1000.0, wgdc = it.duty, throttleAngle = 90.0
        )
    }

    private fun assertSameMap(expected: Map3d, actual: Map3d) {
        assertEquals(expected.xAxis.toList(), actual.xAxis.toList())
        assertEquals(expected.yAxis.toList(), actual.yAxis.toList())
        assertEquals(expected.zAxis.map { it.toList() }, actual.zAxis.map { it.toList() })
    }

    @Test
    fun `equal springs give equal KFLDRL duties in either pressure scale`() {
        val physical = log(rising)
        val pressureHeaders = setOf(Header.BAROMETRIC_PRESSURE_HEADER, Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, Header.REQUESTED_PRESSURE_HEADER)
        val half = physical.mapValues { (header, values) ->
            if (header in pressureHeaders) values.map { it / 2.0 } else values
        }
        val drl = Map3d(arrayOf(0.0, *duty), rpm, Array(rpm.size) { arrayOf(0.0, *duty) })
        val halfImx = Map3d(Array(load.size) { load[it] / 2.0 }, rpm, pidKfldimx.zAxis)
        fun words(values: Map<Header, List<Double>>, imx: Map3d, springPsi: Double?) =
            BoostControlProposal.propose(values, drl, imx, BoostControlProposal.Options(wastegateSpringPsi = springPsi))
                .kfldrl.zAxis.flatMap { row -> row.map { kotlin.math.round(it / 0.005).toInt() } }

        assertEquals(words(physical, pidKfldimx, null), words(half, halfImx, null), "the untyped spring is as before")
        val physicalSpring = words(physical, pidKfldimx, 3.5)
        assertTrue(physicalSpring != words(physical, pidKfldimx, null), "spring changes the written duty")
        assertEquals(physicalSpring, words(half, halfImx, 3.5), "the same physical spring gives the same written duty")
    }

    @Test
    fun `tracking tolerance counts physical mbar from both stock and half-scale samples`() {
        val values = mapOf(
            Header.RPM_COLUMN_HEADER to listOf(2000.0, 2000.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(90.0, 90.0),
            Header.BAROMETRIC_PRESSURE_HEADER to listOf(500.0, 500.0),
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(820.0, 840.0),
            Header.REQUESTED_PRESSURE_HEADER to listOf(800.0, 800.0),
        )
        val row = LdrpidCalculator.analyzeLogDiagnostics(values, arrayOf(2000.0)).single()
        assertEquals(60.0, row.averageAbsolutePressureErrorMbar)
        assertEquals(80.0, row.maximumOvershootMbar)
        // The old comparison used 20 and 40 against 50 mbar (100%). At real pressure only 40 is within 50.
        assertEquals(50.0, row.percentWithinTolerance)
    }

    @Test
    fun `on the Bosch PID both maps are the linearization of the measured boost`() {
        val values = log(rising)

        val proposal = BoostControlProposal.propose(values, kfldrl, pidKfldimx)

        val expected = LdrpidCalculator.calculateWithCounts(values, kfldrl, pidKfldimx)
        assertEquals(BoostControlMode.BOSCH_LINEARIZED_PID, proposal.strategy)
        assertSameMap(expected.kfldrl, proposal.kfldrl)
        assertSameMap(expected.kfldimx, proposal.kfldimx)
        assertTrue(proposal.proposesKfldrl && proposal.proposesKfldimx)
    }

    @Test
    fun `on a feed-forward tune KFLDRL is the Optimizer's and KFLDIMX stays`() {
        val proposal = BoostControlProposal.propose(log(rising), kfldrl, feedForwardKfldimx)

        val expected = OptimizerCalculator.suggestKfldrlFeedForwardDelta(entries(rising), kfldrl, feedForwardKfldimx)
        assertEquals(BoostControlMode.FEED_FORWARD_PRECONTROL, proposal.strategy)
        assertSameMap(expected.suggested, proposal.kfldrl)
        assertSameMap(feedForwardKfldimx, proposal.kfldimx)
        assertTrue(proposal.proposesKfldrl)
        assertFalse(proposal.proposesKfldimx)
        assertEquals(OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE, proposal.kfldimxNote)
    }

    @Test
    fun `feed-forward KFLDRL fits boost corrected to 20 C`() {
        val cold = rising.map { it.copy(tans = -10.0) }
        val at20 = rising.map { it.copy(boost = it.boost / kotlin.math.sqrt(293.15 / 263.15)) }
        fun propose(rows: List<Row>, correct: Boolean) = BoostControlProposal.propose(
            log(rows, withTans = true), kfldrl, feedForwardKfldimx,
            BoostControlProposal.Options(correctTo20C = correct),
        )

        val expected = propose(at20, correct = false)
        val raw = propose(cold, correct = false)
        assertTrue(expected.kfldrl.zAxis.map { it.toList() } != raw.kfldrl.zAxis.map { it.toList() })
        val corrected = propose(cold, correct = true)
        assertSameMap(expected.kfldrl, corrected.kfldrl)
        assertSameMap(feedForwardKfldimx, corrected.kfldimx)
    }

    @Test
    fun `inverted through KFLDRL keeps it and solves KFLDIMX as the Optimizer does`() {
        // A KFLDRL that does change the duty, so taking the steady duty back through it shows.
        val bent = Map3d(duty, rpm, Array(rpm.size) { arrayOf(10.0, 30.0, 50.0, 70.0, 95.0) })

        val proposal = BoostControlProposal.propose(
            log(rising), bent, pidKfldimx, BoostControlProposal.Options(invertThroughKfldrl = true)
        )

        val expected = OptimizerCalculator.suggestKfldimxDelta(
            entries(rising), null, pidKfldimx, 8.0, currentKfldrl = bent, invertThroughKfldrl = true
        )
        assertSameMap(bent, proposal.kfldrl)
        // 80 % held 1000 mbar on its request; KFLDRL makes 80 % out of 80 + 15 * 10 / 25 = 86 %, and 8 % goes on top.
        assertEquals(92.88, proposal.kfldimx.zAxis[0][4], 1e-9)
        assertSameMap(expected.suggested, proposal.kfldimx)
        assertFalse(proposal.proposesKfldrl)
        assertEquals(OptimizerCalculator.KFLDRL_DUTY_AXIS_REFUSAL, proposal.kfldrlNote)
    }

    @Test
    fun `inverted with no duty at all there is nothing to write`() {
        val flat = rising.map { it.copy(duty = 0.0) }

        val proposal = BoostControlProposal.propose(
            log(flat), kfldrl, pidKfldimx, BoostControlProposal.Options(invertThroughKfldrl = true)
        )

        assertTrue(proposal.nothingToWrite)
        assertEquals(OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE, proposal.kfldimxNote)
    }

    private val fromSteadyDuty = BoostControlProposal.Options(kfldimxFromSteadyDuty = true)

    @Test
    fun `from the steady duty KFLDIMX is the Optimizer's even where the rows could be linearized`() {
        val proposal = BoostControlProposal.propose(log(rising), kfldrl, pidKfldimx, fromSteadyDuty)

        val expected = OptimizerCalculator.suggestKfldimxDelta(entries(rising), null, pidKfldimx, 8.0)
        assertSameMap(expected.suggested, proposal.kfldimx)
        assertSameMap(kfldrl, proposal.kfldrl)
        assertTrue(proposal.proposesKfldimx)
        assertFalse(proposal.proposesKfldrl)
        // 80 % held 1000 mbar, on its request: that duty and the 8 % over it.
        assertEquals(86.4, proposal.kfldimx.zAxis[0][4], 1e-9)
    }

    @Test
    fun `rows that cannot be linearized give nothing, and the steady duty when that is asked for`() {
        // One duty per rpm: no curve to linearize.
        val oneDuty = rpm.flatMap { at -> List(12) { Row(at, 60.0, 800.0, 800.0) } }

        val plain = BoostControlProposal.propose(log(oneDuty), kfldrl, pidKfldimx)
        val steady = BoostControlProposal.propose(log(oneDuty), kfldrl, pidKfldimx, fromSteadyDuty)

        assertTrue(plain.nothingToWrite)
        assertTrue(steady.proposesKfldimx)
        assertFalse(steady.proposesKfldrl)
        assertEquals(64.8, steady.kfldimx.zAxis[0][3], 1e-9)
    }

    @Test
    fun `an edited measured table leaves the steady duty proposal as it was`() {
        val proposal = BoostControlProposal.propose(log(rising), kfldrl, pidKfldimx, fromSteadyDuty)
        val measured = proposal.measured.nonLinearOutput
        val edited = Map3d(
            measured.xAxis, measured.yAxis,
            Array(measured.zAxis.size) { r -> Array(measured.zAxis[r].size) { c -> measured.zAxis[r][c] + c } }
        )

        val again = BoostControlProposal.repropose(proposal, edited, kfldrl, pidKfldimx, fromSteadyDuty)

        assertSameMap(proposal.kfldimx, again.kfldimx)
        assertSameMap(kfldrl, again.kfldrl)
        assertFalse(again.proposesKfldrl)
    }

    @Test
    fun `from the steady duty with no duty at all there is nothing to write`() {
        val flat = rising.map { it.copy(duty = 0.0) }

        val proposal = BoostControlProposal.propose(log(flat), kfldrl, pidKfldimx, fromSteadyDuty)

        assertTrue(proposal.nothingToWrite)
        assertEquals(OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE, proposal.kfldimxNote)
    }

    @Test
    fun `the steady duty option changes nothing beside the inversion or on a feed-forward tune`() {
        val values = log(rising)
        val inverted = BoostControlProposal.Options(invertThroughKfldrl = true)

        val alone = BoostControlProposal.propose(values, kfldrl, pidKfldimx, inverted)
        val both = BoostControlProposal.propose(
            values, kfldrl, pidKfldimx, inverted.copy(kfldimxFromSteadyDuty = true)
        )
        val feedForward = BoostControlProposal.propose(values, kfldrl, feedForwardKfldimx)
        val feedForwardAsked = BoostControlProposal.propose(values, kfldrl, feedForwardKfldimx, fromSteadyDuty)

        assertSameMap(alone.kfldimx, both.kfldimx)
        assertEquals(alone.kfldrlNote, both.kfldrlNote)
        assertSameMap(feedForward.kfldrl, feedForwardAsked.kfldrl)
        assertSameMap(feedForward.kfldimx, feedForwardAsked.kfldimx)
        assertTrue(feedForwardAsked.proposesKfldrl)
    }

    @Test
    fun `cold air is pooled at 20 degrees and as logged when that is turned off`() {
        val cold = log(rising.map { it.copy(tans = -10.0) }, withTans = true)

        val corrected = BoostControlProposal.propose(cold, kfldrl, pidKfldimx)
        val asLogged = BoostControlProposal.propose(
            cold, kfldrl, pidKfldimx, BoostControlProposal.Options(correctTo20C = false)
        )

        val row = corrected.measured.nonLinearOutput.zAxis[0]
        val recorded = asLogged.measured.nonLinearOutput.zAxis[0]
        assertTrue(corrected.correctedTo20C)
        assertFalse(asLogged.correctedTo20C)
        assertEquals(recorded[2] / kotlin.math.sqrt(293.15 / 263.15), row[2], 1e-6)
        // Tracking figures are what the car did, so the correction leaves them alone.
        assertEquals(asLogged.measured.logDiagnostics, corrected.measured.logDiagnostics)
    }

    @Test
    fun `steady duty and KFLDRL inversion keep on-target cold-air pulls as logged while measured boost corrects to 20 degrees`() {
        // At -10 °C, 1100 mbar over ambient shifts by ~58 mbar (> 50 mbar tracking tolerance) if corrected alone;
        // steady-duty KFLDIMX must compare actual and requested as logged so on-target cold pulls still count (#525).
        // The ECU's additive I-limit terms now come out of the duty first before fitting KFLDIMX.
        val cold = log(rising.map { it.copy(tans = -10.0) }, withTans = true)
        for (opts in listOf(fromSteadyDuty, BoostControlProposal.Options(invertThroughKfldrl = true))) {
            val corrected = BoostControlProposal.propose(cold, kfldrl, pidKfldimx, opts.copy(correctTo20C = true))
            val asLogged = BoostControlProposal.propose(cold, kfldrl, pidKfldimx, opts.copy(correctTo20C = false))

            assertTrue(corrected.proposesKfldimx)
            assertSameMap(asLogged.kfldimx, corrected.kfldimx)
            assertTrue(corrected.kfldimxSampleCounts.any { row -> row.last() > 0 }, "high-boost cold rows must still track")
            assertTrue(corrected.correctedTo20C)
            assertEquals(
                asLogged.measured.nonLinearOutput.zAxis[0][2] / kotlin.math.sqrt(293.15 / 263.15),
                corrected.measured.nonLinearOutput.zAxis[0][2],
                1e-6,
            )
        }
    }

    /** A map at an engine speed and an x value, linear between its breakpoints and held at its ends. */
    private fun read(map: Map3d, rpm: Double, x: Double): Double {
        fun along(axis: Array<Double>, v: Double): Pair<Int, Double> {
            val high = axis.indexOfFirst { it > v }
            if (high == 0) return 0 to 0.0
            if (high < 0) return axis.lastIndex to 0.0
            return high - 1 to (v - axis[high - 1]) / (axis[high] - axis[high - 1])
        }
        val (r, rt) = along(map.yAxis, rpm)
        val (c, ct) = along(map.xAxis, x)
        fun row(i: Int) = map.zAxis[i][c] + if (ct > 0) ct * (map.zAxis[i][c + 1] - map.zAxis[i][c]) else 0.0
        return row(r) + if (rt > 0) rt * (row(r + 1) - row(r)) else 0.0
    }

    /**
     * A 5120 car counts its pressures in halves: 30, 50 and 0.04 %/hPa of real pressure are 15, 25 and 0.08 of its own.
     * The public 551M 5120 BIN's own maps, with rows on their request (10 of its units short, 20 hPa) holding 40 % and
     * rows 40 units short (80 hPa) holding 90 %: only the first say what duty holds that boost.
     */
    @Test
    fun `a 5120 car's rows are judged in its own pressure units`() {
        val defs = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it).second }
        val tables = File("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin").inputStream().use { BinParser.parseToList(it, defs) }
        val catalog = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog
        val kfldrl = catalog.resolveCanonicalMap("KFLDRL", tables, false)!!.second
        val kfldimx = catalog.resolveCanonicalMap("KFLDIMX", tables, false)!!.second
        val rpm = kfldimx.yAxis[kfldimx.yAxis.size / 2]
        val request = kfldimx.xAxis[kfldimx.xAxis.size / 2]
        val ambient = 500.0
        fun rows(short: Double, duty: Double) = List(12) { mapOf(
            Header.RPM_COLUMN_HEADER to rpm, Header.THROTTLE_PLATE_ANGLE_HEADER to 100.0,
            Header.BAROMETRIC_PRESSURE_HEADER to ambient, Header.REQUESTED_PRESSURE_HEADER to ambient + request,
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to ambient + request - short,
            Header.WASTEGATE_DUTY_CYCLE_HEADER to duty, Header.RELATIVE_REQUESTED_PRESSURE_HEADER to request
        ) }
        val log = rows(10.0, 40.0) + rows(40.0, 90.0)
        val values = log.first().keys.associateWith { header -> log.map { it.getValue(header) } }

        val steady = BoostControlProposal.propose(
            values, kfldrl, kfldimx,
            BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID, kfldimxFromSteadyDuty = true, correctTo20C = false)
        )
        val r = kfldimx.yAxis.indexOf(rpm)
        val c = kfldimx.xAxis.indexOf(request)
        assertEquals(40.0 * 1.08, steady.kfldimx.zAxis[r][c], 1e-6, "the steady duty of the rows on their request alone")

        val feedForward = BoostControlProposal.propose(
            values, kfldrl, kfldimx,
            BoostControlProposal.Options(mode = BoostControlMode.FEED_FORWARD_PRECONTROL, correctTo20C = false)
        )
        // Rows on their request prove 40 %; the others, 20 units short, only ask for a step, and do not count beside them.
        val duty = read(kfldimx, rpm, request)
        assertEquals(40.0, read(feedForward.kfldrl, rpm, duty), 0.5)

        // 20 units short is 40 hPa: off the request, so the step is 40 x 0.04 % on top of the duty held.
        val short = rows(20.0, 40.0)
        val stepped = BoostControlProposal.propose(
            short.first().keys.associateWith { header -> short.map { it.getValue(header) } }, kfldrl, kfldimx,
            BoostControlProposal.Options(mode = BoostControlMode.FEED_FORWARD_PRECONTROL, correctTo20C = false)
        )
        assertEquals(41.6, read(stepped.kfldrl, rpm, duty), 0.5)
    }

    @Test
    fun `minThrottleAngle governs measured boost, derived rpm axis, log diagnostics, and fixed-duty sweep`() {
        fun sweepGroup(commanded: Int, actualDuty: Double, boost: Double) = FixedDutyMeasurements.LogGroup(
            FixedDutyMeasurements.LogProvenance.HeldRun(commanded),
            mapOf(
                Header.RPM_COLUMN_HEADER to listOf(2000.0, 3000.0, 4000.0).flatMap { r -> List(4) { r } },
                Header.THROTTLE_PLATE_ANGLE_HEADER to List(12) { 70.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to List(12) { actualDuty },
                Header.BAROMETRIC_PRESSURE_HEADER to List(12) { 1000.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(12) { 1000.0 + boost },
                Header.REQUESTED_PRESSURE_HEADER to List(12) { 1000.0 + boost },
            )
        )
        val groups = listOf(
            sweepGroup(0, 1.0, 350.0),
            sweepGroup(20, 20.0, 500.0),
            sweepGroup(40, 40.0, 750.0),
        )
        val pooled = groups.first().values.keys.associateWith { key -> groups.flatMap { it.values.getValue(key) } }
        val degenerateDrl = Map3d(arrayOf(0.0, 20.0, 40.0), arrayOf(9000.0), arrayOf(arrayOf(0.0, 20.0, 40.0)))
        val imx = Map3d(load, arrayOf(2000.0, 3000.0, 4000.0), Array(3) { r -> Array(load.size) { c -> 10.0 + c * 10.0 + r * 5.0 } })

        val at60 = BoostControlProposal.propose(
            pooled, degenerateDrl, imx,
            BoostControlProposal.Options(minThrottleAngle = 60.0, correctTo20C = false),
            sweepLogs = groups,
        )
        val at80 = BoostControlProposal.propose(
            pooled, degenerateDrl, imx,
            BoostControlProposal.Options(minThrottleAngle = 80.0, correctTo20C = false),
            sweepLogs = groups,
        )

        assertTrue(at60.measured.nonLinearOutput.yAxis.size >= 2, "RPM axis should derive from 70 deg rows at 60 deg floor")
        assertTrue(at60.measured.nonLinearSampleCounts.sumOf { it.sum() } > 0, "Measured boost should fill from 70 deg rows")
        assertTrue(at60.measured.logDiagnostics.sumOf { it.sampleCount } > 0, "Diagnostics should count 70 deg rows")
        assertEquals(listOf(0, 20, 40), at60.sweepCurve?.sweep()?.runs, "Sweep runs should qualify at 60 deg")

        assertEquals(0, at80.measured.nonLinearSampleCounts.sumOf { it.sum() }, "80 deg floor must exclude 70 deg rows")
        assertEquals(0, at80.measured.logDiagnostics.sumOf { it.sampleCount }, "Diagnostics must exclude 70 deg rows at 80 deg")
        assertTrue(at80.sweepCurve?.sweep()?.runs.orEmpty().isEmpty(), "Sweep runs must exclude 70 deg rows at 80 deg")
    }

    @Test
    fun `steady-duty and inverted KFLDIMX use Setup toleranceMbar instead of fixed 50 mbar`() {
        // Every row sits 40 hPa short of request: inside 50 mbar, outside 30 mbar.
        val offBy40 = rpm.flatMap { at ->
            List(12) { Row(at, duty = 60.0, boost = 760.0, request = 800.0) }
        }
        val values = log(offBy40)

        for (base in listOf(fromSteadyDuty, BoostControlProposal.Options(invertThroughKfldrl = true))) {
            val at50 = BoostControlProposal.propose(values, kfldrl, pidKfldimx, base.copy(toleranceMbar = 50.0))
            val at30 = BoostControlProposal.propose(values, kfldrl, pidKfldimx, base.copy(toleranceMbar = 30.0))

            assertTrue(at50.proposesKfldimx, "40 hPa error should fit at 50 mbar tolerance ($base)")
            assertEquals(60.0 * 1.08, at50.kfldimx.zAxis[0][3], 1e-6)
            assertFalse(at30.proposesKfldimx, "40 hPa error should be excluded at 30 mbar tolerance ($base)")
            assertEquals(0, at30.kfldimxSampleCounts.sumOf { it.sum() })
            assertSameMap(pidKfldimx, at30.kfldimx)
        }
    }
}
