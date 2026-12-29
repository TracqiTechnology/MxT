package replay

import data.contract.Me7LogFileContract.Header
import data.parser.me7log.Me7LogParser
import domain.model.CalibrationDefaults
import domain.model.kfvpdksd.TipIns
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The tip-in rule on the private ME7 log pool: counts only, from a separate reading of the CSVs by the same rule. */
@Tag("internal-fixture")
class ThrottleTipInPoolTest {

    @Test
    fun `the pool holds 817 tip-ins in 220 of its files`() {
        val root = assertNotNull(System.getProperty("mxt.internal.fixtures"), "run through internalFixtureTest")
        val directory = File(root, "mxt-fixtures/me7-datalogs/example/me7/logs/me7")
        assertTrue(directory.isDirectory, "the ME7 log pool is missing under the fixture root")
        val files = directory.walk().filter { it.extension == "csv" }.sortedBy { it.path }.toList()
        assertEquals(417, files.size)

        var asked = 0
        var withTipIn = 0
        var tipIns = 0
        for (file in files) {
            val log = Me7LogParser().parseLogFiles(Me7LogParser.LogType.KFVPDKSD, listOf(file)) { _, _ -> }
            if (log[Header.REQUESTED_PRESSURE_HEADER].orEmpty().any { !it.isNaN() }) asked++
            val found = TipIns.find(log, CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_SECONDS).size
            if (found > 0) withTipIn++
            tipIns += found
        }
        assertEquals(listOf(310, 220, 817), listOf(asked, withTipIn, tipIns))
    }
}
