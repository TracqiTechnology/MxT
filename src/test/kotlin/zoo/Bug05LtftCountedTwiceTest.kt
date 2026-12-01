package zoo

import data.contract.Med17LogFileContract
import data.parser.med17log.Med17LogParser
import replay.ReplayFixtures
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 5 (fixed in fca7463, Mar 12): LTFT counted twice when the log has
 * longft1_w but no fra_w. Session: his 2026-03-22 log (no fra_w). Oracle: one
 * CSV row yields at most one sample per signal, so no parsed series may be
 * longer than the RPM series.
 */
@Tag("replay")
class Bug05LtftCountedTwiceTest {
    @Test
    fun `each log row is counted once per signal`() {
        val file = ReplayFixtures.med17Log("2026-03-22_18.13.11_log.csv")
        ReplayFixtures.require(file)
        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, file)
        val rows = parsed[Med17LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty().size
        assertTrue(rows > 0, "No fuel trim rows parsed")
        val doubled = parsed.filter { it.value.size > rows }.map { "${it.key.name}=${it.value.size}" }
        assertTrue(doubled.isEmpty(), "Signals with more samples than the $rows log rows: $doubled")
    }
}
