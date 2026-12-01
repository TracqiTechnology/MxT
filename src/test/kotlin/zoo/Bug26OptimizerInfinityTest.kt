package zoo

import data.parser.med17log.Med17LogAdapter
import data.parser.med17log.Med17LogParser
import domain.model.optimizer.OptimizerCalculator
import replay.ReplayFixtures
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 26 (fixed in 9c19430, May 3): the optimizer reported "+Infinity mbar"
 * deviation. Session: each of his logs through the optimizer. Oracle: nothing
 * the optimizer reports is infinite.
 *
 * Not in the zoo matrix: it stays green before the fix too, because the trigger
 * (idle samples flagged WOT with 0 mbar manifold pressure) is in none of the logs
 * in the repo. It still runs on every branch as a replay invariant.
 */
@Tag("replay")
class Bug26OptimizerInfinityTest {
    @Test
    fun `optimizer output on his logs is finite`() {
        val problems = mutableListOf<String>()
        for (name in ReplayFixtures.MED17_LOGS) {
            val file = ReplayFixtures.med17Log(name)
            ReplayFixtures.require(file)
            val med17 = Med17LogParser().parseLogFile(Med17LogParser.LogType.OPTIMIZER, file)
            val values = Med17LogAdapter.toMe7OptimizerFormat(med17)
            val result = OptimizerCalculator.analyze(values, null, null, null)
            val text = result.toString()
            if (text.contains("Infinity")) problems += "$name: ${Regex("[^,(]{0,60}Infinity[^,)]{0,30}").find(text)?.value}"
        }
        assertTrue(problems.isEmpty(), "Infinite optimizer output: $problems")
    }
}
