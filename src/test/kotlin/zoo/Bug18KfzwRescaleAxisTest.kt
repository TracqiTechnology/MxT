package zoo

import domain.model.kfzw.Kfzw
import replay.ReplayFixtures
import replay.ReplayHarness
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 18 (fixed in 00c56cf, Jul 27): the KFZW comparison used a different X axis
 * from the one the user set. Session: open 404E, take KFZW, extend its load axis
 * by one breakpoint (as when raising load) and rescale. The output must have one
 * column per breakpoint of the new axis.
 */
@Tag("replay")
class Bug18KfzwRescaleAxisTest {
    @Test
    fun `rescaled KFZW has one column per new load breakpoint`() {
        ReplayHarness.open(ReplayFixtures.MED17_404E_XDF, ReplayFixtures.MED17_404E_BIN).use { s ->
            val kfzw = s.shown(ZooProfile.tableName("KFZW"))
            val old = kfzw.second
            val newX = old.xAxis + arrayOf(old.xAxis.last() + (old.xAxis.last() - old.xAxis[old.xAxis.size - 2]))
            val out = runCatching { Kfzw.generateKfzw(old.xAxis, old.zAxis, newX) }
            assertTrue(out.isSuccess, "Rescale crashed: ${out.exceptionOrNull()}")
            val bad = out.getOrThrow().withIndex().filter { it.value.size != newX.size }
            assertTrue(bad.isEmpty(), "'${kfzw.first.tableName}': ${bad.size} rows have ${bad.firstOrNull()?.value?.size} columns for a ${newX.size}-point axis")
        }
    }
}
