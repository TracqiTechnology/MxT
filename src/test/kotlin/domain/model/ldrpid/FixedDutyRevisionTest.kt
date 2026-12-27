package domain.model.ldrpid

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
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
