package replay

import data.contract.Me7LogFileContract.Header
import data.parser.me7log.Me7LogParser
import domain.model.CalibrationDefaults
import domain.model.kfvpdksd.TipIns
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The tip-in rule on every public ME7 log. The counts are from a separate reading of the CSVs by the same rule,
 * made before the rule was coded.
 */
@Tag("replay")
class ThrottleTipInReplayTest {

    private fun parse(files: List<File>) =
        Me7LogParser().parseLogFiles(Me7LogParser.LogType.KFVPDKSD, files) { _, _ -> }

    private fun tipIns(files: List<File>) =
        TipIns.find(parse(files), CalibrationDefaults.THROTTLE_HANDOFF_WINDOW_SECONDS)

    @Test
    fun `the public logs hold 24 tip-ins in four of the seven files that log pssol_w`() {
        val files = File("example/me7/logs/me7").listFiles()!!.filter { it.extension == "csv" }.sortedBy { it.name }
        assertEquals(12, files.size)
        val asked = files.filter { file -> parse(listOf(file))[Header.REQUESTED_PRESSURE_HEADER].orEmpty().any { !it.isNaN() } }
        assertEquals(7, asked.size)
        assertEquals(4, files.count { tipIns(listOf(it)).isNotEmpty() })

        // All twelve as one set, as a revision's logs are read.
        val joined = tipIns(files)
        assertEquals(24, joined.size)
        // By 500 rpm from 1000 up.
        val bySteps = (0 until 8).map { step -> joined.count { it.rpm >= 1000 + step * 500 && it.rpm < 1500 + step * 500 } }
        assertEquals(listOf(2, 5, 8, 5, 3, 0, 1, 0), bySteps)
    }
}
