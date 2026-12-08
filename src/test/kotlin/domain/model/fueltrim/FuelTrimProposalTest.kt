package domain.model.fueltrim

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FuelTrimProposalTest {
    private val base = arrayOf(arrayOf(1.0, 0.8), arrayOf(1.25, 0.5))
    private val corrections = arrayOf(doubleArrayOf(-6.0, 0.0), doubleArrayOf(4.0, -20.0))

    @Test
    fun `a correction scales the base cell by one plus its percent`() {
        val proposed = FuelTrimProposal.proposed(base, corrections)
        assertEquals(0.94, proposed[0][0], 1e-12)   // 1.0 * (1 - 0.06)
        assertEquals(0.8, proposed[0][1], 0.0)      // no correction: the logs' revision's value, not the draft's
        assertEquals(1.3, proposed[1][0], 1e-12)    // 1.25 * 1.04
        assertEquals(0.4, proposed[1][1], 1e-12)    // 0.5 * 0.8
    }

    @Test
    fun `a corrected cell does not depend on what the draft holds, so a second pass is the same`() {
        val first = FuelTrimProposal.proposed(base, corrections)
        // The draft now holds the first pass; the table does not depend on it.
        val second = FuelTrimProposal.proposed(base, corrections)
        assertEquals(first.map { it.toList() }, second.map { it.toList() })
        // Compounding would put the draft's 0.94 through the correction again: 0.94 * 0.94 = 0.8836.
        assertEquals(0.94, second[0][0], 1e-12)
    }

    @Test
    fun `a cell that was corrected by an earlier pass and has no correction now goes back to the base value`() {
        // An earlier pass left 0.94 in the draft at (0,0); with the threshold raised the same logs now correct
        // nothing there. Captain ruling: new = parent for cells with no correction. (The screen-level proof,
        // against a draft that really holds the earlier pass, is FuelTrimGridReplayTest.)
        val none = arrayOf(doubleArrayOf(0.0, 0.0), doubleArrayOf(0.0, 0.0))
        val proposed = FuelTrimProposal.proposed(base, none)
        assertEquals(base.map { it.toList() }, proposed.map { it.toList() })
    }

    @Test
    fun `a kept cell stays at the base value`() {
        val proposed = FuelTrimProposal.proposed(base, corrections, kept = setOf(1 to 1))
        assertEquals(0.5, proposed[1][1], 0.0)
        assertEquals(0.94, proposed[0][0], 1e-12)
    }

    @Test
    fun `the change is in percent from the base, null where nothing changed`() {
        assertEquals(-6.0, FuelTrimProposal.changePercent(1.0, 0.94)!!, 1e-9)
        assertEquals(4.0, FuelTrimProposal.changePercent(1.25, 1.3)!!, 1e-9)
        assertNull(FuelTrimProposal.changePercent(0.8, 0.8))
    }
}
