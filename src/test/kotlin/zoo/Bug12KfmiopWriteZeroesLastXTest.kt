package zoo

import domain.math.map.Map3d
import replay.ReplayFixtures
import replay.ReplayHarness
import replay.ReplayOracles
import kotlin.math.abs
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 12 (fixed in 00c56cf, Jul 27): writing KFMIOP zeroed the last X value and
 * broke Z. Session: open 404E, edit the profile's KFMIOP (last load breakpoint
 * and the data) and write it, then check what the screen shows.
 *
 * Not in the zoo matrix: this edit already round-trips at 00c56cf^, so it is not
 * the edit from the field report. It stays as a replay invariant; catching the
 * original needs his KFMIOP session recorded.
 */
@Tag("replay")
class Bug12KfmiopWriteZeroesLastXTest {
    @Test
    fun `KFMIOP write keeps the last load breakpoint and the data`() {
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val (def, original) = s.shown(ZooProfile.tableName("KFMIOP"))
            val x = original.xAxis
            val step = x[x.size - 1] - x[x.size - 2]
            val newX = x.copyOf().also { it[it.size - 1] = x[x.size - 1] + step / 2 }
            val typed = Map3d(newX, original.yAxis, ReplayOracles.rotateZ(original).zAxis)
            val before = s.bytes()
            s.write(def, typed)
            val shown = s.shown(def)
            val problems = ReplayOracles.typedEqualsShown(def.tableName, typed, shown) { abs(step) * 0.05 + abs(it) * 1e-6 }
            assertTrue(problems.isEmpty(), problems.joinToString("\n"))
            val changed = ReplayOracles.changedOffsets(before, s.bytes())
            assertTrue(changed.size <= ReplayOracles.maxBytesFor(def, withAxes = true), "${changed.size} bytes changed writing KFMIOP")
        }
    }
}
