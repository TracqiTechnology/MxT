package zoo

import replay.ReplayFixtures
import replay.ReplayHarness
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 8 (fixed in 4c40146, Mar 12): KFLMIOP crashed with "Index -1" because the
 * MED17 profile pointed KFMIOP at a scalar. Session: open 404E with the bundled
 * RS3/TTRS profile; the map the profile names for KFMIOP must be a real 2D
 * torque map on screen.
 */
@Tag("replay")
class Bug08KfmiopProfileScalarTest {
    @Test
    fun `profile KFMIOP resolves to a 2D map with axes`() {
        val tableName = ZooProfile.tableName("KFMIOP")
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val (_, map) = s.shown(tableName)
            assertTrue(map.xAxis.size >= 2 && map.yAxis.size >= 2,
                "Profile KFMIOP '$tableName' shows ${map.yAxis.size}x${map.xAxis.size} axes, not a 2D torque map")
            assertTrue(map.zAxis.size == map.yAxis.size && map.zAxis.all { it.size == map.xAxis.size },
                "Profile KFMIOP '$tableName' z does not match its axes")
        }
    }
}
