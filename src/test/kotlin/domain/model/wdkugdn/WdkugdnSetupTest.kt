package domain.model.wdkugdn

import domain.math.map.Map3d
import domain.model.optimizer.KfurlSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WdkugdnSetupTest {
    private fun scalar(v: Double) = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(v)))
    private fun kumsrl(v: Double, unit: String = "(kg/h)/(1/min)(%)", name: String = "KUMSRL", description: String = "") =
        Stock0002.definition(name, description, unit) to scalar(v)

    private fun curve(name: String, axis: List<Double>, values: List<Double>) =
        Stock0002.definition(name, "", "") to Map3d(axis.toTypedArray(), arrayOf(0.0), arrayOf(values.toTypedArray()))

    private val axis = List(501) { 0.5 + it * 0.001 }

    @Test
    fun `a KUMSRL in litres is not the constant, the kg per hour one is`() {
        val found = assertIs<WdkugdnInputs.Kumsrl.Found>(
            WdkugdnInputs.kumsrl(listOf(kumsrl(2.67, "l", description = "(l)"), kumsrl(0.001072)))
        )
        assertEquals(0.001072, found.value, 1e-12)
        assertEquals(0.001072 / (1.293e-3 * 0.3), found.litres, 1e-9)
    }

    @Test
    fun `only a litre KUMSRL is no KUMSRL`() {
        val refused = assertIs<WdkugdnInputs.Kumsrl.Refused>(WdkugdnInputs.kumsrl(listOf(kumsrl(2.67, "l"))))
        assertTrue(refused.reason.startsWith("KUMSRL is not defined"), refused.reason)
        assertIs<WdkugdnInputs.Kumsrl.Refused>(WdkugdnInputs.kumsrl(emptyList()))
    }

    @Test
    fun `two KUMSRL in kg per hour are refused, not guessed`() {
        val refused = assertIs<WdkugdnInputs.Kumsrl.Refused>(
            WdkugdnInputs.kumsrl(listOf(kumsrl(0.001072), kumsrl(0.001047, name = "KUMSRL (AR 10D97)")))
        )
        assertTrue(refused.reason.contains("2 times"), refused.reason)
    }

    @Test
    fun `KUMSRL of zero or not a number is refused`() {
        for (bad in listOf(0.0, -1.0, Double.NaN)) assertIs<WdkugdnInputs.Kumsrl.Refused>(WdkugdnInputs.kumsrl(listOf(kumsrl(bad))), "$bad")
    }

    @Test
    fun `KFPRG with a KP's note is KFPRG, KFPRGX is not`() {
        val maps = listOf("KFPRG", "KFPRG (RS4 1C226)", "KFPRGX", "KLAFTE", "KFURL").map { Stock0002.definition(it) to scalar(1.0) }
        assertEquals(listOf("KFPRG", "KFPRG (RS4 1C226)"), WdkugdnInputs.kfprgCandidates(maps).map { it.first.tableName })
    }

    @Test
    fun `KLAF is read at 0_95 by linear interpolation between its points`() {
        // 0.95 lies halfway between the points 0.9 (0.6) and 1.0 (0.3): 0.45.
        val use = assertIs<Klaf.Resolution.Defined>(
            Klaf.resolve(listOf(curve("KLAF", listOf(0.5, 0.9, 1.0), listOf(1.0, 0.6, 0.3))))
        ).use
        assertEquals(0.45, use.value, 1e-9)
        assertTrue(use.source.startsWith("KLAF from KLAF"))
        // The same curve on the ECU's 501-point axis.
        val fine = assertIs<Klaf.Resolution.Defined>(
            Klaf.resolve(listOf(curve("KLAF (note)", axis, axis.map { 1.0 - (it - 0.5) * (0.55 / 0.45) })))
        ).use
        assertEquals(0.45, fine.value, 1e-9)
    }

    @Test
    fun `two KLAF definitions are refused, not guessed`() {
        val one = curve("KLAF", axis, axis.map { 0.5 })
        val two = curve("KLAF (copy)", axis, axis.map { 0.4 })
        assertIs<Klaf.Resolution.Refused>(Klaf.resolve(listOf(one, two)))
        assertNull(WdkugdnSetup.resolve(listOf(one, two), null, null).klafUse)
    }

    @Test
    fun `no KLAF falls back to the isentropic curve and says so`() {
        assertEquals(Klaf.Resolution.Absent, Klaf.resolve(listOf(curve("KLAFTE", axis, axis))))
        val setup = WdkugdnSetup.resolve(emptyList(), null, null)
        assertTrue(setup.klafUse!!.source.contains("isentropic"))
        assertEquals(0.4493, setup.klafUse!!.value, 5e-5)
    }

    @Test
    fun `a KLAF whose axis stops below 0_95 is refused, not replaced by the isentropic curve`() {
        val short = List(401) { 0.5 + it * 0.001 }
        val refused = assertIs<Klaf.Resolution.Refused>(Klaf.resolve(listOf(curve("KLAF", short, short.map { 0.5 }))))
        assertTrue(refused.reason.contains("0.95"), refused.reason)
        val setup = WdkugdnSetup.resolve(listOf(curve("KLAF", short, short.map { 0.5 })), null, null)
        assertNull(setup.klafUse)
        assertTrue(setup.refusals.any { it.contains("0.95") })
    }

    @Test
    fun `a KLAF above 1 or at 0 at 0_95 is refused`() {
        for (v in listOf(0.0, 1.5)) assertIs<Klaf.Resolution.Refused>(Klaf.resolve(listOf(curve("KLAF", axis, axis.map { v }))), "$v")
    }

    @Test
    fun `two KFURL and none assigned is a choice, an assigned one is used`() {
        val a = Stock0002.definition("KFURL", "x", "%/hPa", "0.000005 * X") to scalar(1.0)
        val b = Stock0002.definition("KFURL", "x 2x value", "%/hPa", "0.000003 * X") to scalar(2.0)
        val prg = Stock0002.definition("KFPRG") to scalar(1.0)
        val ambiguous = WdkugdnSetup.resolve(listOf(a, b, prg, kumsrl(0.001072)), null, null)
        assertTrue(ambiguous.kfurlNeedsChoice)
        assertTrue(ambiguous.refusals.isEmpty(), "a choice is missing, nothing is refused")
        assertNull(ambiguous.inputs(Stock0002.wdkugdn(), Stock0002.kfwdkmsn()))
        val chosen = WdkugdnSetup.resolve(listOf(a, b, prg), a, null)
        assertIs<KfurlSelection.Assigned<*>>(chosen.kfurl)
        assertIs<KfurlSelection.Single<*>>(chosen.kfprg)
    }

    @Test
    fun `no KFPRG refuses and names it`() {
        val setup = WdkugdnSetup.resolve(listOf(Stock0002.definition("KFURL") to scalar(1.0)), null, null)
        assertTrue(setup.refusals.any { it.startsWith("KFPRG is not defined") }, setup.refusals.toString())
    }
}
