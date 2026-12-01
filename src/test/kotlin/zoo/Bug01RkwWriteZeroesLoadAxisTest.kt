package zoo

import replay.ReplayFixtures
import replay.ReplayHarness
import replay.ReplayOracles
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 1 (fixed in 77a6e7e, Jul 13): writing rk_w zeroed the load (X) axis and
 * left a bogus z map. Session: open 404E, write rk_w HO1 back unchanged, then
 * edit it 20 times. The after-BIN must be byte-identical for the unchanged write,
 * and every edit must land exactly with no spill.
 */
@Tag("replay")
class Bug01RkwWriteZeroesLoadAxisTest {
    private val rkw = "Rel fuel mass fac inj type corr HO1"

    @Test
    fun `writing rk_w HO1 leaves its axes and the rest of the BIN intact`() {
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val (def, original) = s.shown(rkw)
            val start = s.bytes()

            s.write(def, original)
            val identity = ReplayOracles.changedOffsets(start, s.bytes())
            assertTrue(identity.isEmpty(), "Unchanged rk_w write changed ${identity.size} bytes (first at 0x${identity.firstOrNull()?.toString(16)})")

            val edited = ReplayOracles.rotateZ(original)
            repeat(20) { i ->
                val typed = if (i % 2 == 0) edited else original
                s.write(def, typed)
                val problems = ReplayOracles.typedEqualsShown("rep $i", typed, s.shown(def))
                assertTrue(problems.isEmpty(), problems.joinToString("\n"))
                val changed = ReplayOracles.changedOffsets(start, s.bytes())
                assertTrue(changed.size <= ReplayOracles.maxBytesFor(def, withAxes = false),
                    "rep $i: ${changed.size} bytes changed for a z-only edit")
            }
            assertTrue(ReplayOracles.changedOffsets(start, s.bytes()).isEmpty(), "After writing the original back the BIN differs from stock")
        }
    }
}
