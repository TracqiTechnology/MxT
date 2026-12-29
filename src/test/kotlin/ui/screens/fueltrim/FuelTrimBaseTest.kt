package ui.screens.fueltrim

import domain.session.FuelTrimBase

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FuelTrimBaseTest {
    @Test
    fun `logs of the draft's parent are the base`() {
        assertEquals(FuelTrimBase.OfRevision(2), FuelTrimBase.resolve(setOf(2), draftNumber = 3, draftParent = 2))
    }

    @Test
    fun `logs of another revision than the draft's parent are refused and the screen says which`() {
        val base = FuelTrimBase.resolve(setOf(0), draftNumber = 3, draftParent = 2)
        assertIs<FuelTrimBase.Refused>(base)
        assertTrue("Rev. 0" in base.reason && "Rev. 3" in base.reason && "Rev. 2" in base.reason, base.reason)
    }

    @Test
    fun `logs spanning two revisions are refused`() {
        val base = FuelTrimBase.resolve(setOf(0, 2), draftNumber = 3, draftParent = 2)
        assertIs<FuelTrimBase.Refused>(base)
        assertTrue("Rev. 0, Rev. 2" in base.reason, base.reason)
    }

    @Test
    fun `without logs the draft's parent is shown, without either nothing is known`() {
        assertEquals(FuelTrimBase.OfRevision(2), FuelTrimBase.resolve(emptySet(), 3, 2))
        assertEquals(FuelTrimBase.Unknown, FuelTrimBase.resolve(emptySet(), null, null))
    }

    @Test
    fun `logs without a draft still name their revision`() {
        assertEquals(FuelTrimBase.OfRevision(1), FuelTrimBase.resolve(setOf(1), null, null))
    }

    @Test
    fun `incompatible logs with no open draft name the next draft's starting revision`() {
        val base = FuelTrimBase.resolve(
            setOf(0), draftNumber = null, draftParent = null,
            sameFuelRevisions = setOf(1), referenceRevision = 1,
        )

        assertIs<FuelTrimBase.Refused>(base)
        assertTrue("were taken on Rev. 0" in base.reason, base.reason)
        assertTrue("would start from Rev. 1" in base.reason, base.reason)
    }

    @Test
    fun `logs of several revisions with the same fueling maps correct the draft's parent`() {
        assertEquals(
            FuelTrimBase.OfRevision(2),
            FuelTrimBase.resolve(setOf(0, 1), draftNumber = 3, draftParent = 2, sameFuelRevisions = setOf(0, 1, 2)),
        )
        assertEquals(
            FuelTrimBase.OfRevision(2),
            FuelTrimBase.resolve(setOf(0), draftNumber = 3, draftParent = 2, sameFuelRevisions = setOf(0, 2)),
        )
    }

    @Test
    fun `without a draft the reference revision is corrected`() {
        assertEquals(
            FuelTrimBase.OfRevision(2),
            FuelTrimBase.resolve(setOf(0, 1), null, null, sameFuelRevisions = setOf(0, 1, 2), referenceRevision = 2),
        )
    }

    @Test
    fun `a log revision or a base outside the same-fuel set is treated as before`() {
        val oneOutside = FuelTrimBase.resolve(setOf(0, 1), 3, 2, sameFuelRevisions = setOf(0, 2))
        assertIs<FuelTrimBase.Refused>(oneOutside)
        val baseOutside = FuelTrimBase.resolve(setOf(0), 3, 2, sameFuelRevisions = setOf(0, 1))
        assertIs<FuelTrimBase.Refused>(baseOutside)
        val emptySet = FuelTrimBase.resolve(setOf(0), 3, 2, sameFuelRevisions = emptySet())
        assertIs<FuelTrimBase.Refused>(emptySet)
    }
}
