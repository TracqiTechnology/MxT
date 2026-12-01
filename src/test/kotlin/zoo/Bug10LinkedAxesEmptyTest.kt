package zoo

import replay.ReplayFixtures
import replay.ReplayHarness
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 10 (fixed in bc14538, Mar 11): 84 % of 404E maps showed empty axes
 * (linked axes not resolved). Session: open his 404E XDF + BIN. Oracle: a 2D map
 * on screen has both of its axes (at most 10 % may lack one).
 */
@Tag("replay")
class Bug10LinkedAxesEmptyTest {
    @Test
    fun `2D maps show their axes`() {
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val twoD = s.shown.filter { (_, m) -> m.zAxis.size > 1 && (m.zAxis.firstOrNull()?.size ?: 0) > 1 }
            assertTrue(twoD.size > 100, "Only ${twoD.size} 2D maps loaded")
            // The field report: most MED17 maps showed no axes at all (their axes are
            // separate XDF tables linked by id).
            val bad = twoD.filter { (_, m) -> m.xAxis.isEmpty() || m.yAxis.isEmpty() }
            val share = bad.size.toDouble() / twoD.size
            assertTrue(share <= 0.10,
                "%.0f %% of %d 2D maps show an empty axis, e.g. %s".format(
                    share * 100, twoD.size, bad.take(5).map { it.first.tableName }))
        }
    }
}
