package domain.model.boostrequest

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What full pedal asks for on a stock MED17 file, on synthetic maps, and what that does to the sensor comparison. */
class Ds1FullPedalTest {

    /** Ambient-independent: fupsrls 0.1 %/hPa and pbrints 100 hPa, so a load of 180 % is 1900 mbar. */
    private val conditions = Ds1Conditions(baroMbar = 960.0, fupsrls = 0.10, pbrintsMbar = 100.0)

    /** The driver's map in Nm over pedal (columns) and rpm (rows); MDNORM 400 makes 360 Nm 90 %. */
    private fun pedal(vararg top: Pair<Double, Double>) = Map3d(
        arrayOf(0.0, 100.0), top.map { it.first }.toTypedArray(),
        Array(top.size) { arrayOf(0.0, top[it].second) },
    )

    private val flatPedal = pedal(2000.0 to 360.0, 4000.0 to 360.0, 6000.0 to 360.0)

    /** Load is [perTorque] times the torque asked for. */
    private fun kfmirl(perTorque: Double = 2.0) = Map3d(
        arrayOf(0.0, 100.0), arrayOf(2000.0, 6000.0), Array(2) { arrayOf(0.0, 100.0 * perTorque) },
    )

    private fun file(
        fullPedal: Map3d? = flatPedal,
        limit: Map3d? = null,
        gearLimit: Map3d? = null,
        kfmirl: Map3d? = kfmirl(),
        mdnorm: Double? = 400.0,
    ) = EcuCalibrationSnapshot(
        label = "synthetic", platform = EcuPlatform.MED17, fullPedalMap = fullPedal, mdnorm = mdnorm,
        klmdmxnmot = limit, kfmdrlmxnmot = gearLimit, kfmirl = kfmirl,
    )

    private val torqueLimit = Map3d(arrayOf(2000.0, 4000.0, 6000.0), arrayOf(0.0), arrayOf(arrayOf(95.0, 95.0, 80.0)))

    /** Gear 1 holds 50 %; gear 2 allows 100, 70 and 100 %. */
    private val gearLimit = Map3d(
        arrayOf(2000.0, 4000.0, 6000.0), arrayOf(1.0, 2.0),
        arrayOf(arrayOf(50.0, 50.0, 50.0), arrayOf(100.0, 70.0, 100.0)),
    )

    @Test
    fun `the request is the lowest of pedal and torque limit, in the gear that asks most, as boost`() {
        val request = assertNotNull(Ds1FullPedal.of(file(limit = torqueLimit, gearLimit = gearLimit)))

        // 2000 rpm: pedal 90 %. 4000 rpm: gear 2's 70 %. 6000 rpm: the limit's 80 %.
        assertEquals(1900.0, assertNotNull(request.mbarAt(2000.0, conditions)), 0.5)
        assertEquals(1500.0, assertNotNull(request.mbarAt(4000.0, conditions)), 0.5)
        assertEquals(1700.0, assertNotNull(request.mbarAt(6000.0, conditions)), 0.5)
    }

    @Test
    fun `without pedal map, MDNORM or KFMIRL the request is not known, and without pbrints no boost is`() {
        assertNull(Ds1FullPedal.of(file(fullPedal = null)))
        assertNull(Ds1FullPedal.of(file(mdnorm = null)))
        assertNull(Ds1FullPedal.of(file(kfmirl = null)))
        assertNull(assertNotNull(Ds1FullPedal.of(file())).mbarAt(2000.0, conditions.copy(pbrintsMbar = null)))
    }

    private var address = 0x1000

    /** A stock boost limit asking 1823, 2279 and 2026 mbar at sea level at 2000, 4000 and 6000 rpm. */
    private fun boost(name: String, description: String): Pair<TableDefinition, Map3d> {
        val at = address.also { address += 18 }
        return TableDefinition(
            name, "$description pu_w(hPa) vs nmot_w(1/min) = --",
            null, null, axis(at, "--", "X*0.0001220703125", rows = 3, columns = 3),
        ) to Map3d(
            arrayOf(700.0, 1013.0, 1100.0), arrayOf(2000.0, 4000.0, 6000.0),
            arrayOf(arrayOf(1.8, 1.8, 1.8), arrayOf(2.25, 2.25, 2.25), arrayOf(2.0, 2.0, 2.0)),
        )
    }

    private fun propose(
        fullPedal: Ds1FullPedal?,
        tables: List<Pair<TableDefinition, Map3d>> = listOf(boost("Turbo overspeed", "KFVNTUXS")),
        vararg steps: BoostStep = arrayOf(BoostStep.Fill(2532.5)),
    ) = Ds1LimitCalculator.propose(
        Ds1LimitFile.resolve(tables), 0, Ds1SwitchEdits(steps.toList()), null, false, conditions, writerStorage,
        fullPedal,
    )

    @Test
    fun `on a stock file the sensors see the lower of the limit and what full pedal asks`() {
        // The pedal asks 1900 mbar everywhere, below the limit filled to 2532.5.
        val under = propose(Ds1FullPedal.of(file()))
        assertEquals(1900.0, assertNotNull(under.fullPedalMbar), 0.5)
        assertEquals(2532.5, assertNotNull(under.changedBoostMbar), 0.5)

        // At 3 % load per torque percent it asks 2800, and the limit holds it at 2532.5.
        val over = propose(Ds1FullPedal.of(file(kfmirl = kfmirl(perTorque = 3.0))))
        assertEquals(2532.5, assertNotNull(over.fullPedalMbar), 0.5)
    }

    @Test
    fun `a full-pedal peak between two engine speeds of the limit is seen`() {
        val peaked = pedal(2000.0 to 200.0, 3000.0 to 360.0, 4000.0 to 200.0)

        assertEquals(1900.0, assertNotNull(propose(Ds1FullPedal.of(file(fullPedal = peaked))).fullPedalMbar), 0.5)
    }

    @Test
    fun `a switched file, an unchanged limit and an unknown request give no full-pedal figure`() {
        val request = Ds1FullPedal.of(file())
        val switched = listOf("Gasoline", "Ethanol").map { boost("Turbo overspeed $it 0", "KFVNTUXS $it 0") }

        assertNull(propose(request, switched).fullPedalMbar)
        assertNull(propose(request, steps = arrayOf()).fullPedalMbar)
        assertNull(propose(null).fullPedalMbar)
    }
}
