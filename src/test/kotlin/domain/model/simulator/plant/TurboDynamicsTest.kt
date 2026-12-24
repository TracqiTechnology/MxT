package domain.model.simulator.plant

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The turbo fit against [TestTurbo], whose boost at any duty, gear and speed is known. */
class TurboDynamicsTest {

    private val car = TestTurbo()

    @Test
    fun `boost at duties and in a gear that no log ran is predicted from the ones that did`() {
        val turbo = assertNotNull(TurboDynamics.fit(listOf(20.0, 50.0, 80.0).map { car.pull(it) }))
        for (duty in listOf(35.0, 65.0)) assertTrue(TestTurbo.missOf(turbo, car.pull(duty)) < 40.0, "$duty %: ${TestTurbo.missOf(turbo, car.pull(duty))}")

        // 2nd gear passes the same speeds in half the time and has hundreds of mbar less at 4000 rpm.
        val second = car.pull(50.0, rpmPerSec = 900.0, gear = 2)
        fun at4000(pull: LoggedWotPull) = pull.samples.first { it.rpm >= 4000.0 }.relativeBoostMbar
        assertTrue(at4000(second) < at4000(car.pull(50.0)) - 300.0)
        assertTrue(TestTurbo.missOf(turbo, second) < 60.0, "2nd gear: ${TestTurbo.missOf(turbo, second)}")
    }

    @Test
    fun `earlier revisions teach what duty does when this one ran a single duty`() {
        val base = listOf(car.pull(40.0))
        val unseen = car.pull(85.0)
        val alone = TestTurbo.missOf(assertNotNull(TurboDynamics.fit(base)), unseen)
        val history = listOf(RevisionPulls(7, listOf(car.pull(15.0), car.pull(65.0))), RevisionPulls(6, listOf(car.pull(80.0))))
        val taught = TestTurbo.missOf(assertNotNull(TurboDynamics.fit(base, history)), unseen)
        assertTrue(taught < 50.0 && taught < alone / 2, "$taught against $alone alone")
    }

    /** A stiffer spring went in: 900 mbar where the earlier revisions had 600. At 40 % that is 900 + 14 x 40 = 1460 mbar. */
    @Test
    fun `a wastegate changed since the last revision shows in this one's logs`() {
        val stiffer = car.copy(spring = 900.0)
        val history = (1..6).map { RevisionPulls(10 - it, listOf(car.pull(20.0), car.pull(70.0))) }
        val turbo = assertNotNull(TurboDynamics.fit(listOf(stiffer.pull(40.0), stiffer.pull(45.0)), history))
        assertEquals(1460.0, turbo.gateBoostMbar(6000.0, 40.0), 60.0)
        assertTrue(TestTurbo.missOf(turbo, stiffer.pull(55.0)) < 100.0, "${TestTurbo.missOf(turbo, stiffer.pull(55.0))}")
    }

    @Test
    fun `more duty never makes less boost, whatever the logs seem to say`() {
        val odd = listOf(car.copy(spring = 1500.0, gain = 0.0).pull(20.0), car.copy(spring = 1000.0, gain = 0.0).pull(80.0))
        val turbo = assertNotNull(TurboDynamics.fit(odd))
        for (rpm in 2000..7000 step 250) assertTrue(turbo.gainMbarPerPct(rpm.toDouble()) >= 2.0 - 1e-9, "$rpm rpm")
    }

    @Test
    fun `colder air at the same duty makes the boost the logs show`() {
        // 12 °C apart, 60 mbar apart at 50 %.
        val warm = car.copy(spring = 600.0)
        val cold = car.copy(spring = 660.0)
        val turbo = assertNotNull(TurboDynamics.fit(listOf(20.0, 50.0, 80.0).flatMap { listOf(warm.pull(it, iat = 25.0), cold.pull(it, iat = 13.0)) }))
        val more = turbo.gateBoostMbar(5500.0, 50.0, 13.0) - turbo.gateBoostMbar(5500.0, 50.0, 25.0)
        assertEquals(60.0, more, 20.0)
    }

    @Test
    fun `rows without duty or pressure are passed over, and without a pull there is no fit`() {
        val holes = car.pull(50.0).let { p -> p.copy(samples = p.samples.mapIndexed { i, s -> if (i % 7 == 3) s.copy(wgdcPct = Double.NaN) else if (i % 11 == 5) s.copy(actualMapMbar = Double.NaN) else s }) }
        val turbo = assertNotNull(TurboDynamics.fit(listOf(holes, car.pull(20.0), car.pull(80.0))))
        assertTrue(TestTurbo.missOf(turbo, car.pull(50.0)) < 40.0)
        assertNull(TurboDynamics.fit(emptyList()))
        assertNull(TurboDynamics.fit(listOf(holes.copy(samples = holes.samples.map { it.copy(wgdcPct = Double.NaN) }))))
    }

    /** The pull the wastegate settled is the pull a coarser log shows too. */
    @Test
    fun `a slow log's steps do not change the boost`() {
        val turbo = TurboDynamics.DEFAULT
        fun after(step: Double, from: Double, duty: Double) =
            generateSequence(from to 0) { (b, n) -> turbo.next(b, 4500.0, duty, 1000.0, 25.0, step) to n + 1 }.first { it.second * step >= 1.0 - 1e-9 }.first
        assertEquals(after(0.02, 200.0, 60.0), after(0.25, 200.0, 60.0), 15.0, "spooling up")
        assertEquals(after(0.02, 1500.0, 0.0), after(0.25, 1500.0, 0.0), 15.0, "coming down to an open wastegate")
    }

    /** 60 pulls are read at most: one of its own, 30 of revision 9 and 29 of revision 8. */
    @Test
    fun `the note names the revisions that were read, not all there are`() {
        val thirty = List(30) { car.pull(40.0) }
        val history = listOf(RevisionPulls(9, thirty), RevisionPulls(8, thirty), RevisionPulls(7, thirty))
        assertEquals(listOf(9, 8), TurboDynamics.taughtBy(listOf(car.pull(50.0)), history).map { it.revision })
        assertEquals((20 downTo 10).toList(), TurboDynamics.taughtBy(emptyList(), (20 downTo 1).map { RevisionPulls(it, thirty.take(1)) }).map { it.revision })
    }

    /** 70 pulls logged without duty would fill the 60 that are read. */
    @Test
    fun `pulls that show nothing of the turbo take no room from older ones that do`() {
        val blind = car.pull(50.0).let { p -> p.copy(samples = p.samples.map { it.copy(wgdcPct = Double.NaN) }) }
        val history = listOf(RevisionPulls(9, List(70) { blind }), RevisionPulls(8, listOf(20.0, 50.0, 80.0).map { car.pull(it) }))
        assertEquals(listOf(8), TurboDynamics.taughtBy(List(70) { blind }, history).map { it.revision })
        val turbo = assertNotNull(TurboDynamics.fit(List(70) { blind }, history))
        assertTrue(TestTurbo.missOf(turbo, car.pull(65.0)) < 40.0)
    }

    /** At a low pressure ratio a turbine's power goes with the cube of the flow: 0.8 x 0.8 x 0.8 = 0.512. */
    @Test
    fun `a turbo that gets four fifths of the exhaust spools at half the pace`() {
        val turbo = TurboDynamics.DEFAULT
        fun gained(flowShare: Double) = turbo.next(0.0, 4250.0, 95.0, 1000.0, 25.0, 0.05, flowShare)
        assertTrue(gained(1.0) > 10.0, "${gained(1.0)}")
        assertEquals(0.512, gained(0.8) / gained(1.0), 0.02)
    }

    /** A stock car's wastegate opens at some 0.3 bar and a stock turbo makes 0.8 bar at half duty; not what an upgraded one holds. */
    @Test
    fun `without pulls the turbo is a stock one`() {
        for (rpm in listOf(3000.0, 4500.0, 6000.0)) {
            assertEquals(300.0, TurboDynamics.DEFAULT.gateBoostMbar(rpm, 0.0), 100.0, "0 % at $rpm")
            assertEquals(800.0, TurboDynamics.DEFAULT.gateBoostMbar(rpm, 50.0), 150.0, "50 % at $rpm")
        }
    }
}
