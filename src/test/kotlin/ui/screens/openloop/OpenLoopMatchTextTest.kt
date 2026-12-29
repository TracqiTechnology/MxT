package ui.screens.openloop

import domain.model.openloopfueling.align.LogAlignment
import domain.model.openloopfueling.align.OpenLoopLogMatch
import domain.model.openloopfueling.align.WidebandMatch
import org.junit.jupiter.api.Test
import ui.screens.maf.describe
import kotlin.test.assertEquals

/** The line the MAF page's Logs view shows for each log. */
class OpenLoopMatchTextTest {

    private fun fits(name: String) = WidebandMatch(name, name, LogAlignment.Aligned(0.0, 40.0, 300.0), 0.0)
    private fun refused(name: String) =
        WidebandMatch(name, name, LogAlignment.Refused(LogAlignment.Reason.RPM_DIFFERS, 512.4), null)

    private fun text(pulls: Int, measured: Int, widebands: List<WidebandMatch>, by: List<String> = emptyList(), own: Boolean = false) =
        OpenLoopLogMatch("a", "a.csv", pulls, measured, own, widebands, by).describe()

    @Test
    fun `only the Zeitronix logs that measured a pull are named`() {
        val both = listOf(fits("z1.csv"), fits("z2.csv"))
        assertEquals("a.csv: 4 of 5 open-loop pulls measured by z2.csv", text(5, 4, both, listOf("z2.csv")))
        assertEquals("a.csv: 5 of 5 open-loop pulls measured by z1.csv and z2.csv", text(5, 5, both, listOf("z1.csv", "z2.csv")))
    }

    @Test
    fun `a Zeitronix log that fits but covers no pull is not said to have measured any`() {
        assertEquals("a.csv: 5 open-loop pulls, none of them in z1.csv", text(5, 0, listOf(fits("z1.csv"))))
    }

    @Test
    fun `a log without a match says why and one with its own wideband needs none`() {
        assertEquals("a.csv: 1 open-loop pull, no matching Zeitronix log. z.csv: RPM differs by 512 rpm.", text(1, 0, listOf(refused("z.csv"))))
        assertEquals("a.csv: 2 of 2 open-loop pulls measured by its own wideband", text(2, 2, emptyList(), own = true))
        assertEquals("a.csv: no open-loop pulls", text(0, 0, emptyList()))
    }
}
