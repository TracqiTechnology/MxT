package zoo

import data.contract.Med17LogFileContract
import data.parser.med17log.Med17LogParser
import replay.ReplayFixtures
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 25 (fixed in 835ac8f, Apr 1): the optimizer said "0 WOT data points" on his
 * logs. Session: his 2026-03-22 log (logs rlmds_w, not rlsol_w). Oracle: rows
 * with throttle >= 80 % counted straight from the CSV.
 */
@Tag("replay")
class Bug25OptimizerNoWotTest {
    @Test
    fun `optimizer sees the WOT rows in his log`() {
        val file = ReplayFixtures.med17Log("2026-03-22_18.13.11_log.csv")
        ReplayFixtures.require(file)
        val (header, rows) = ZooCsv.read(file)
        val iThrottle = ZooCsv.column(header, "wdkba")!!
        val wotRows = rows.count { (it.getOrNull(iThrottle)?.toDoubleOrNull() ?: 0.0) >= 80.0 }
        assertTrue(wotRows > 20, "Fixture sanity: expected WOT rows in the log")

        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.OPTIMIZER, file)
        val samples = parsed[Med17LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty().size
        assertTrue(samples > 0, "Optimizer parsed 0 samples from a log with $wotRows WOT rows")
    }
}
