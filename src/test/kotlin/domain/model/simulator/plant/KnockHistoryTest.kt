package domain.model.simulator.plant

import org.junit.jupiter.api.Test
import kotlin.math.max
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pulls of an engine that takes 10° at 200 % load and 25 °C and loses 1° to knock for every degree over it, on every cylinder. */
class KnockHistoryTest {

    private fun pull(asked: Double, load: Double = 200.0, iat: Double = 25.0): LoggedWotPull {
        val retard = max(0.0, asked - 10.0)
        val rows = (0..90).map { i ->
            EngineLogSample(
                timeSec = i * 0.05, rpm = 2500.0 + 45.0 * i, throttlePct = 100.0, iatC = iat, actualLoadPct = load,
                timingDeg = asked - retard, maxKnockRetardDeg = retard, meanKnockRetardDeg = retard, gear = 3
            )
        }
        return LoggedWotPull(rows, 3, rows.first().rpm, rows.last().rpm, rows.last().timeSec, "p.csv")
    }

    /** This revision asked for 12°, the ones before it for 8 to 16°. */
    private val history = KnockHistory.of(listOf(listOf(pull(12.0), pull(12.0))) + listOf(16.0, 8.0, 14.0, 10.0, 15.0, 11.0).map { listOf(pull(it)) })

    @Test
    fun `a change of timing moves the retard as the car's own pulls did`() {
        fun expected(change: Double) = assertNotNull(history.expectedRetard(5000.0, 200.0, change, 25.0))
        assertEquals(2.0, expected(0.0), 0.7)
        assertEquals(5.0, expected(3.0), 1.0)
        assertEquals(0.0, expected(-3.0), 0.7)
        assertTrue(expected(3.0) > expected(1.0) + 1.0)
    }

    @Test
    fun `where the car has not been there is no expectation`() {
        assertNull(history.expectedRetard(5000.0, 300.0, 0.0, 25.0), "300 % load")
        assertNull(history.expectedRetard(1500.0, 200.0, 0.0, 25.0), "1500 rpm")
        assertNull(KnockHistory.of(listOf(listOf(pull(12.0)))).expectedRetard(5000.0, 200.0, 0.0, 25.0), "one pull")
        val unlogged = pull(12.0).let { p -> p.copy(samples = p.samples.map { it.copy(knockLogged = false, maxKnockRetardDeg = 0.0) }) }
        assertNull(KnockHistory.of(List(9) { listOf(unlogged) }).expectedRetard(5000.0, 200.0, 0.0, 25.0), "logs without knock channels")
    }

    @Test
    fun `the risk of a cell follows the expected retard`() {
        val cells = Array(2) { r -> Array(2) { l -> KnockCellStats(4000.0 + 1000 * r, 150.0 + 50 * l, 0, 0, 0.0, Double.NaN) } }
        val model = KnockEnvelopeModel(doubleArrayOf(4000.0, 5000.0), doubleArrayOf(150.0, 200.0), cells, doubleArrayOf(0.0, 0.0), history)
        fun level(change: Double) = model.assess(5000.0, 200.0, 12.0, 12.0 + change).level
        assertEquals(KnockRiskLevel.LOW, level(0.0), "2° expected")
        assertEquals(KnockRiskLevel.HIGH, level(3.0), "5° expected")
        assertEquals(KnockRiskLevel.LOW, level(-3.0))
        val cell = model.assess(5000.0, 200.0, 12.0, 15.0)
        assertTrue(cell.reason.startsWith("About ") && cell.reason.contains("with +3.0° timing"), cell.reason)
        assertEquals(assertNotNull(history.expectedRetard(5000.0, 200.0, 3.0, 25.0)), cell.expectedRetardDeg)
        assertNull(model.assess(5000.0, 300.0, 12.0, 15.0).expectedRetardDeg)
        assertEquals(KnockRiskLevel.HIGH, model.assess(5000.0, 300.0, 12.0, 15.0).level, "3° more at a load without logs keeps the old rule")
    }
}
