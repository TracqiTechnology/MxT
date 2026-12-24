package domain.model.airflow

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract.Header
import domain.model.openloopfueling.align.AlignedLogs
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Air = fuel x AFR. At 4000 rpm two revolutions take 30 ms, so 12 ms of injection with 2 ms of dead time keep the
 * injectors open a third of the time. Six of 500 cc/min with 0.8 g/cc flow 2400 g/min = 40 g/s: 13.333 g/s of fuel.
 */
class AirflowEstimationManagerTest {

    private val fuel = 40.0 / 3.0

    /** 30 s at 20 Hz with one pull from 10 to 15 s. */
    private fun me7(): Map<Header, List<Double>> {
        val t = List(600) { it / 20.0 }
        val pull = 10.0..15.0
        return mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to t,
            Header.RPM_COLUMN_HEADER to t.map { 4000.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to t.map { if (it in pull) 95.0 else 10.0 },
            Header.MAF_VOLTAGE_HEADER to t.map { 3.0 },
            Header.MAF_GRAMS_PER_SECOND_HEADER to t.map { 150.0 },
            Header.REQUESTED_LAMBDA_HEADER to t.map { 0.8 },
            Header.STFT_COLUMN_HEADER to t.map { 1.0 },
            Header.LTFT_COLUMN_HEADER to t.map { 1.0 },
            Header.FUEL_INJECTOR_ON_TIME_HEADER to t.map { 12.0 },
            Header.LAMBDA_CONTROL_ACTIVE_HEADER to t.map { if (it in pull) 0.0 else 1.0 },
        )
    }

    /** The same drive, its clock [offset] s ahead. */
    private fun wideband(offset: Double, afr: (Double) -> Double): Map<String, List<Double>> {
        val t = List(1200) { it / 40.0 }
        return mapOf(
            AfrLogFileContract.TIMESTAMP to t.map { it + offset },
            AfrLogFileContract.RPM_HEADER to t.map { 4000.0 },
            AfrLogFileContract.TPS_HEADER to t.map { if (it in 10.0..15.0) 95.0 else 10.0 },
            AfrLogFileContract.BOOST_HEADER to t.map { 10.0 },
            AfrLogFileContract.AFR_HEADER to t.map(afr),
        )
    }

    private fun estimate(logs: List<AlignedLogs>, transportLagMs: Double = 0.0): AirflowEstimation {
        val manager = AirflowEstimationManager(
            minThrottleAngle = 80.0, minRpm = 2000.0, minPointsMe7 = 20, minPointsAfr = 20, maxAfr = 16.0,
            fuelInjectorCubicCentimetersPerMinute = 500.0, numFuelInjectors = 6.0, gasolineGramsPerCubicCentimeter = 0.8,
            tvubDeadTimeMs = 2.0, transportLagMs = transportLagMs,
        )
        manager.estimate(logs)
        return assertNotNull(manager.airflowEstimation)
    }

    /** The estimate of a pull whose AFR rises by 0.1 a second, sample for sample. */
    private fun assertRising(estimated: List<Double>, firstAfr: Double) {
        assertTrue(estimated.size > 90, "a 5 s pull at 20 Hz, not ${estimated.size} samples")
        estimated.forEachIndexed { i, grams -> assertEquals(fuel * (firstAfr + i * 0.005), grams, 0.05, "sample $i") }
    }

    @Test
    fun `every sample takes the AFR read at its own time`() {
        val found = estimate(listOf(AlignedLogs(me7(), wideband(700.0) { 10.0 + it / 10.0 }, 700.0)))
        assertRising(found.estimatedAirflowGramsPerSecondLogs.single(), firstAfr = 11.0)
        assertTrue(found.measuredAirflowGramsPerSecondLogs.single().all { it == 150.0 })
        assertTrue(found.measuredRpmLogs.single().all { it == 4000.0 })
    }

    @Test
    fun `the transport lag takes the AFR of exhaust gas that arrives later`() {
        val found = estimate(listOf(AlignedLogs(me7(), wideband(0.0) { 10.0 + it / 10.0 }, 0.0)), transportLagMs = 2000.0)
        assertRising(found.estimatedAirflowGramsPerSecondLogs.single(), firstAfr = 11.2)
    }

    @Test
    fun `every matched pair adds its pulls`() {
        val found = estimate(
            listOf(AlignedLogs(me7(), wideband(0.0) { 12.0 }, 0.0), AlignedLogs(me7(), wideband(50.0) { 12.6 }, 50.0))
        )
        assertEquals(listOf(160.0, 168.0), found.estimatedAirflowGramsPerSecondLogs.map { it[10] }.map { Math.round(it * 1e6) / 1e6 })
        assertEquals(2, found.measuredAirflowGramsPerSecondLogs.size)
    }

    @Test
    fun `where the sensor has no reading there is no estimate, not one of zero`() {
        val logs = AlignedLogs(me7(), wideband(0.0) { if (it > 12.01 && it < 13.01) 0.0 else 12.0 }, 0.0)
        val estimated = estimate(listOf(logs)).estimatedAirflowGramsPerSecondLogs.single()
        assertEquals(20, estimated.count { it.isNaN() }, "one second at 20 Hz")
        assertTrue(estimated.filterNot { it.isNaN() }.all { it > 159.9 && it < 160.1 }, "the others are 160 g/s")
    }
}
