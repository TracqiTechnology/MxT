package domain.model.wdkugdn

import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #161: WDKUGDN from the Funktionsrahmen (me7-raw.txt l.52965, l.52943, l.52995-53010, l.130380-130418).
 * Expected values come from derive_wdkugdn_161.py run on the stock 0002 bytes, not from MxT:
 *   python3 -I src/test/resources/wdkugdn/derive_wdkugdn_161.py example/me7/bin/8D0907551M-0002.bin
 * The stock 0002 holds 3308 ... 32899 (50.20 % at 6000 rpm); the old choked-flow model gave 53.73 %.
 */
class WdkugdnCalculationTest {
    private val r1 = listOf(7.7013, 13.7059, 17.9747, 24.1313, 30.1041, 34.2090, 38.1710, 41.5556, 44.7986, 48.1077, 58.3288, 64.0334)
    private val r2 = listOf(7.7632, 13.7891, 18.1759, 24.2729, 30.2493, 34.4174, 38.3514, 41.7158, 45.0129, 48.3459, 58.8077, 64.5672)
    private val r3 = r1.take(9) + listOf(46.904, 54.3458, 63.5076)
    private val r4 = listOf(7.3615, 13.2492, 17.3318, 23.3578, 29.9006, 34.1265, 37.6121, 41.4327, 44.1296, 46.904, 54.3458, 63.5076)
    private val r5 = r1.take(9) + listOf(47.5021, 58.3288, 64.0334)

    private fun calculate(klaf: Double, cam: List<Double?> = List(12) { null }, inputs: Wdkugdn.Inputs = Stock0002.inputs(klaf)): List<Double> {
        val done = assertIs<Wdkugdn.Calculation.Done>(Wdkugdn.calculate(inputs, cam))
        return done.map.zAxis[0].toList()
    }

    private fun assertValues(expected: List<Double>, actual: List<Double>) {
        assertEquals(12, actual.size)
        expected.indices.forEach { assertEquals(expected[it], actual[it], 0.005, "breakpoint $it (${Stock0002.rpm[it].toInt()} rpm)") }
    }

    @Test
    fun `no logs and the isentropic KLAF give the Funktionsrahmen's WDKUGDN, not the choked-flow model's`() {
        val shown = calculate(Klaf.isentropic(0.95))
        assertValues(r1, shown)
        // 6000 rpm: the old model gave 53.73 %, the stock BIN holds 50.20 %; the FR through the 2019 XDF's scales gives 64.03 %.
        assertEquals(64.03, shown[11], 0.005)
    }

    @Test
    fun `KLAF from a definition changes the whole row`() = assertValues(r2, calculate(Stock0002.klafAt095))

    @Test
    fun `cam angle is read at the breakpoint's own angle and the rest uses the first cam row`() {
        assertValues(r3, calculate(Klaf.isentropic(0.95), List(9) { null } + listOf(20.0, 20.0, 20.0)))
        assertValues(r4, calculate(Klaf.isentropic(0.95), List(12) { 20.0 }))
        assertValues(r5, calculate(Klaf.isentropic(0.95), List(9) { null } + listOf(10.0, null, null)))
    }

    @Test
    fun `240 and 520 rpm sit left of KFURL's first rpm column and use that column`() {
        // 680 rpm is KFURL's first column: 240 and 520 rpm read it (clamped), so the cam angle moves them the way it moves 760.
        val low = calculate(Klaf.isentropic(0.95))
        assertEquals(7.70, low[0], 0.005)
        assertEquals(13.71, low[1], 0.005)
    }

    @Test
    fun `the result does not depend on what WDKUGDN holds now`() {
        val stock = Stock0002.inputs(Klaf.isentropic(0.95))
        val zeroed = Wdkugdn.Inputs(
            Map3d(stock.wdkugdn.xAxis, stock.wdkugdn.yAxis, arrayOf(Array(12) { 0.0 })),
            stock.kfwdkmsn, stock.kfurl, stock.kfprg, stock.kumsrl, stock.klaf
        )
        val first = calculate(stock.klaf, inputs = stock)
        assertEquals(first, calculate(stock.klaf, inputs = zeroed))
        val written = Wdkugdn.Inputs(
            Map3d(stock.wdkugdn.xAxis, stock.wdkugdn.yAxis, arrayOf(first.toTypedArray())),
            stock.kfwdkmsn, stock.kfurl, stock.kfprg, stock.kumsrl, stock.klaf
        )
        assertEquals(first, calculate(stock.klaf, inputs = written), "a second calculation over the written result")
    }

    @Test
    fun `a KFWDKMSN kg per hour axis that does not increase is refused`() {
        val stock = Stock0002.inputs(0.45)
        val bad = Map3d(stock.kfwdkmsn).also { it.yAxis[5] = it.yAxis[4] }
        val result = Wdkugdn.calculate(Wdkugdn.Inputs(stock.wdkugdn, bad, stock.kfurl, stock.kfprg, stock.kumsrl, stock.klaf), List(12) { null })
        assertTrue(assertIs<Wdkugdn.Calculation.Refused>(result).reason.contains("KFWDKMSN"))
    }

    @Test
    fun `KUMSRL that is zero, negative or not a number is refused`() {
        val stock = Stock0002.inputs(0.45)
        for (bad in listOf(0.0, -0.001, Double.NaN, Double.POSITIVE_INFINITY)) {
            val result = Wdkugdn.calculate(
                Wdkugdn.Inputs(stock.wdkugdn, stock.kfwdkmsn, stock.kfurl, stock.kfprg, bad, stock.klaf), List(12) { null }
            )
            assertTrue(assertIs<Wdkugdn.Calculation.Refused>(result).reason.contains("KUMSRL"), "KUMSRL $bad")
        }
    }

    @Test
    fun `KLAF outside 0 to 1 is refused`() {
        val stock = Stock0002.inputs(0.45)
        for (bad in listOf(0.0, 1.2, Double.NaN)) {
            val result = Wdkugdn.calculate(
                Wdkugdn.Inputs(stock.wdkugdn, stock.kfwdkmsn, stock.kfurl, stock.kfprg, stock.kumsrl, bad), List(12) { null }
            )
            assertIs<Wdkugdn.Calculation.Refused>(result, "KLAF $bad")
        }
    }

    @Test
    fun `the isentropic curve is 1 below the critical ratio and falls to 0 at 1`() {
        val table = mapOf(0.5 to 1.0, 0.528 to 1.0, 0.6 to 0.98859, 0.9 to 0.61715, 0.95 to 0.44929, 0.99 to 0.20543)
        for ((ratio, expected) in table) assertEquals(expected, Klaf.isentropic(ratio), 5e-5, "pspvdk $ratio")
        assertEquals(0.0, Klaf.isentropic(1.0), 1e-9)
    }
}
