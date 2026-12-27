package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class FixedDutyMeasurementsTest {
    private val rpm = arrayOf(3000.0, 4000.0, 5000.0)
    private val duty = arrayOf(0.0, 10.0, 20.0, 30.0)
    private val drl = Map3d(duty, rpm, Array(3) { duty.copyOf() })
    private val imx = Map3d(arrayOf(100.0, 400.0, 700.0), rpm, Array(3) { arrayOf(10.0, 20.0, 30.0) })

    @Test
    fun `five and fifteen percent bracket ten without attributing samples to twenty`() {
        val groups = listOf(group(0, 1.2, 350.0), group(5, 5.0, 400.0), group(15, 15.0, 500.0))
        val proposal = BoostControlProposal.propose(pooled(groups), drl, imx, sweepLogs = groups)
        val curve = assertNotNull(proposal.sweepCurve)
        assertEquals(15, curve.sweep().reach)
        assertEquals(350.0, curve.baseline(0)?.boost)
        assertEquals(3, proposal.measured.nonLinearSampleCounts[0][1])
        assertEquals(450 * 0.0145038, proposal.measured.nonLinearOutput.zAxis[0][1], 1e-9)
        assertEquals(0, proposal.measured.nonLinearSampleCounts[0][2])
    }

    @Test
    fun `a fifteen percent revision whose log shows zero duty cannot extend reach`() {
        val groups = listOf(group(0, 1.2, 350.0), group(5, 5.0, 400.0), group(15, 0.0, 500.0))
        val curve = assertNotNull(BoostControlProposal.propose(pooled(groups), drl, imx, sweepLogs = groups).sweepCurve)
        assertEquals(listOf(0, 5), curve.sweep().runs)
        assertEquals(5, curve.sweep().reach)
    }

    @Test
    fun `native breakpoint measurements preserve the existing proposal`() {
        val groups = listOf(group(0, 1.2, 350.0), group(10, 10.0, 400.0), group(20, 20.0, 500.0))
        val legacy = BoostControlProposal.propose(pooled(groups), drl, imx)
        val guided = BoostControlProposal.propose(pooled(groups), drl, imx, sweepLogs = groups)
        assertEquals(legacy.measured.nonLinearOutput, guided.measured.nonLinearOutput)
        assertEquals(legacy.kfldrl, guided.kfldrl)
        assertEquals(legacy.kfldimx, guided.kfldimx)
        assertEquals(
            legacy.measured.nonLinearSampleCounts.map { it.toList() },
            guided.measured.nonLinearSampleCounts.map { it.toList() }
        )
    }

    private fun group(commanded: Int, actual: Double, boost: Double) = FixedDutyMeasurements.LogGroup(
        FixedDutyMeasurements.LogProvenance.HeldRun(commanded),
        mapOf(
            Header.RPM_COLUMN_HEADER to rpm.flatMap { List(3) { _ -> it } },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(9) { 95.0 },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to List(9) { actual },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(9) { 1000.0 + boost },
            Header.BAROMETRIC_PRESSURE_HEADER to List(9) { 1000.0 }
        )
    )

    private fun pooled(groups: List<FixedDutyMeasurements.LogGroup>) = groups.first().values.keys.associateWith { key ->
        groups.flatMap { it.values.getValue(key) }
    }
}
