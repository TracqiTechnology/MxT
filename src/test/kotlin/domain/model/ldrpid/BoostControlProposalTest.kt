package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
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
}
