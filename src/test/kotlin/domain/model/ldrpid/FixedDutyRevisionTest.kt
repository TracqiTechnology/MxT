package domain.model.ldrpid

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.pidgains.OscillationSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FixedDutyRevisionTest {
    @Test
    fun `consecutive runs restore from the nearest tune even when their cuts differ`() {
        val tune = revision(0, null, arrayOf(10.0, 30.0), 350.0)
        val first = revision(1, 0, arrayOf(0.0, 0.0), 350.0)
        val second = revision(2, 1, arrayOf(10.0, 10.0), 600.0)
        val result = FixedDutyRevision.resolve(second, draft = false, mapOf(0 to tune, 1 to first)::get)
        assertEquals(tune, result.base)
        assertEquals(10, result.heldDuty)
        assertEquals("Rev. 2 holds a 10 % run.", result.caution(2))
    }

    @Test
    fun `flat tunes remain tunes until a cut rises in the ancestry`() {
        val stock = revision(0, null, arrayOf(0.0, 0.0), 350.0)
        val tune = revision(1, 0, arrayOf(20.0, 20.0), 350.0)
        val run = revision(2, 1, arrayOf(30.0, 30.0), 700.0)
        val read = mapOf(0 to stock, 1 to tune)::get
        assertNull(FixedDutyRevision.resolve(tune, false, read).heldDuty)
        val result = FixedDutyRevision.resolve(run, false, read)
        assertEquals(30, result.heldDuty)
        assertEquals(tune, result.base)
    }

    @Test
    fun `a raised cut remains marked when KFLDRL was overwritten`() {
        val stock = revision(0, null, arrayOf(10.0, 30.0), 350.0)
        val run = revision(1, 0, arrayOf(10.0, 10.0), 600.0)
        val edited = revision(2, 1, arrayOf(10.0, 30.0), 600.0)
        val inherited = FixedDutyRevision.resolve(edited, false, mapOf(0 to stock, 1 to run)::get)
        assertNull(inherited.heldDuty)
        assertTrue(inherited.retainedCut)
        assertEquals(stock, inherited.base)
        assertEquals("Rev. 2 still has the 10 % run's overboost cut.", inherited.caution(2))
        val sameDraft = FixedDutyRevision.resolve(edited.copy(parent = 0), true, mapOf(0 to stock)::get)
        assertTrue(sameDraft.retainedCut)
        assertEquals(stock, sameDraft.base)
        val ordinary = FixedDutyRevision.resolve(edited.copy(parent = 0), false, mapOf(0 to stock)::get)
        assertFalse(ordinary.retainedCut)
    }

    @Test
    fun `scaling a varying cut in Limit Maps does not mark the draft as a retained run`() {
        // The stock 551M has 500 and 2000 hPa cells. Scaling the limit by 1.10 raises both.
        val stock = revision(0, null, arrayOf(10.0, 30.0), 500.0, highCut = 2000.0)
        val edited = revision(1, 0, arrayOf(10.0, 30.0), 550.0, highCut = 2200.0)
        val resolution = FixedDutyRevision.resolve(edited, draft = true, mapOf(0 to stock)::get)
        assertNull(resolution.caution(1))
        assertEquals(edited, resolution.base)
    }

    @Test
    fun `a missing parent cannot turn the raised cut into an original`() {
        val run = revision(2, 1, arrayOf(10.0, 10.0), 600.0)
        val result = FixedDutyRevision.resolve(run, true) { null }
        assertNull(result.base)
        assertEquals("Cannot read Rev. 1 to find the sweep's original maps.", result.refusal)
    }

    @Test
    fun `oscillation run is recognised from files only including max limiter base and repeated run`() {
        val me7Spec = OscillationSpec("LDRQ0S", "LDRQ1ST", listOf("UMDYLDR"), 0.05)
        val base = oscRevision(4, 3, steadyP = 2.0, steadyI = 0.4, limiter = 100.0, spec = me7Spec)
        val r3 = oscRevision(3, 0, steadyP = 2.0, steadyI = 0.4, limiter = 100.0, spec = me7Spec)
        val r0 = oscRevision(0, null, steadyP = 2.0, steadyI = 0.4, limiter = 100.0, spec = me7Spec)
        val run5 = oscRevision(5, 4, steadyP = 8.0, steadyI = 0.0, limiter = 2550.0, spec = me7Spec)
        val run6 = oscRevision(6, 5, steadyP = 10.0, steadyI = 0.0, limiter = 2550.0, spec = me7Spec)
        val limiterMax: (TableDefinition) -> Double? = { if (it.tableName == "UMDYLDR") 2550.0 else null }

        val res5 = FixedDutyRevision.resolve(run5, false, mapOf(0 to r0, 3 to r3, 4 to base)::get, limiterMax)
        assertTrue(res5.holdsOscillationRun)
        assertEquals(base, res5.oscillationBase)
        assertEquals("Rev. 5 holds an oscillation run.", res5.caution(5))

        // Repeated run on Rev. 6 with higher gain still resolves base Rev. 4 and reads Kkrit = 10.0 from Rev. 6.
        val res6 = FixedDutyRevision.resolve(run6, false, mapOf(0 to r0, 3 to r3, 4 to base, 5 to run5)::get, limiterMax)
        assertTrue(res6.holdsOscillationRun)
        assertEquals(base, res6.oscillationBase)
        assertEquals(10.0, run6.maps.steadyGains?.criticalGain())

        // Base whose UMDYLDR was ALREADY at maximum is still recognised when steady I drops to 0.
        val baseMaxLim = oscRevision(0, null, steadyP = 2.0, steadyI = 0.4, limiter = 2550.0, spec = me7Spec)
        val runOverMaxLim = oscRevision(1, 0, steadyP = 9.0, steadyI = 0.0, limiter = 2550.0, spec = me7Spec)
        val resMaxLim = FixedDutyRevision.resolve(runOverMaxLim, false, mapOf(0 to baseMaxLim)::get, limiterMax)
        assertTrue(resMaxLim.holdsOscillationRun)
        assertEquals(baseMaxLim, resMaxLim.oscillationBase)

        // Stock file whose steady I is 0 in every revision is NOT an oscillation run.
        val stockZero0 = oscRevision(0, null, steadyP = 2.0, steadyI = 0.0, limiter = 2550.0, spec = me7Spec)
        val stockZero1 = oscRevision(1, 0, steadyP = 4.0, steadyI = 0.0, limiter = 2550.0, spec = me7Spec)
        val resStockZero = FixedDutyRevision.resolve(stockZero1, false, mapOf(0 to stockZero0)::get, limiterMax)
        assertFalse(resStockZero.holdsOscillationRun)
        assertNull(resStockZero.caution(1))

        // Unreadable parent refuses.
        val refused = FixedDutyRevision.resolve(run5, true, { null }, limiterMax)
        assertNull(refused.oscillationBase)
        assertEquals("Cannot read Rev. 4 to find the sweep's original maps.", refused.refusal)
    }

    @Test
    fun `definition without steady gains or limiter keeps fixed-duty result unchanged`() {
        val stock = revision(0, null, arrayOf(10.0, 30.0), 350.0)
        val run = revision(1, 0, arrayOf(10.0, 10.0), 600.0)
        val res = FixedDutyRevision.resolve(run, false, mapOf(0 to stock)::get) { 2550.0 }
        assertEquals(10, res.heldDuty)
        assertFalse(res.holdsOscillationRun)
        assertNull(res.oscillationBase)
        assertEquals("Rev. 1 holds a 10 % run.", res.caution(1))
    }

    private fun oscRevision(
        number: Int,
        parent: Int?,
        steadyP: Double,
        steadyI: Double,
        limiter: Double,
        spec: OscillationSpec
    ): FixedDutyRevision.Snapshot {
        val rpm = arrayOf(3000.0)
        val axis = AxisDefinition("z", 0, 1, 2, 16, 1, 2, "%", "X", "X", emptyList())
        val scalarAxis = AxisDefinition("z", 0, 1, 1, 16, 1, 1, "%/100hPa", "X", "X", emptyList())
        val limAxis = AxisDefinition("z", 0, 1, 1, 8, 1, 1, "hPa", "10*X", "10*X", emptyList())
        val drl = TableDefinition("KFLDRL", "", null, null, axis) to Map3d(arrayOf(0.0, 10.0), rpm, arrayOf(arrayOf(10.0, 30.0)))
        val p = TableDefinition("LDRQ0S", "", null, null, scalarAxis) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(steadyP)))
        val i = TableDefinition("LDRQ1ST", "", null, null, axis) to Map3d(arrayOf(2000.0, 4000.0), arrayOf(0.0), arrayOf(arrayOf(steadyI, steadyI)))
        val lim = TableDefinition("UMDYLDR", "", null, null, limAxis) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(limiter)))
        val maps = BoostRunMaps.resolve(listOf(drl, p, i, lim), drl, hack5120 = false, oscillationSpec = spec)
        return FixedDutyRevision.Snapshot(number, parent, maps)
    }

    private fun revision(
        number: Int, parent: Int?, duty: Array<Double>, cut: Double, highCut: Double = cut
    ): FixedDutyRevision.Snapshot {
        val rpm = arrayOf(3000.0)
        val axis = AxisDefinition("z", 0, 1, 2, 16, 1, 2, "%", "X", "X", emptyList())
        val drl = TableDefinition("KFLDRL", "", null, null, axis) to Map3d(arrayOf(0.0, 10.0), rpm, arrayOf(duty))
        val limit = TableDefinition("KLDLUL", "", null, null, axis) to Map3d(arrayOf(0.0, 100.0), rpm, arrayOf(arrayOf(cut, highCut)))
        val maps = BoostRunMaps.resolve(listOf(drl, limit), drl, hack5120 = false)
        return FixedDutyRevision.Snapshot(number, parent, maps)
    }
}
