package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.parser.me7log.Me7LogParser
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Me7OptimizerPlgruParserTest {

    @Test
    fun `OPTIMIZER log preserves plgru_w row by row and keeps unreadable cells aligned as NaN`(@TempDir dir: File) {
        val log = File(dir, "me7-optimizer-plgru.csv").apply {
            writeText(
                """
                TimeStamp,TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,pssol_w,rlsol_w,rl_w,plgru_w
                0.00,0.00,2800,100.0,62.5,995.0,1650.0,2100.0,175.0,150.0,1320.5
                0.10,0.10,3200,100.0,68.0,994.0,1820.0,2200.0,185.0,168.0,---
                0.20,0.20,3600,100.0,74.5,993.0,2050.0,2250.0,190.0,182.0,1385.0
                0.30,0.30,4000,100.0,78.0,992.0,2210.0,2250.0,192.0,190.0,1410.25
                """.trimIndent() + "\n"
            )
        }

        val parser = Me7LogParser()
        val parsed = parser.parseLogFile(Me7LogParser.LogType.OPTIMIZER, log)
        val rpms = parsed.getValue(Header.RPM_COLUMN_HEADER)
        val baseBoost = parser.ilimitChannels.baseBoostPressure

        assertEquals(listOf(2800.0, 3200.0, 3600.0, 4000.0), rpms)
        assertEquals(rpms.size, baseBoost.size, "ilimitChannels.baseBoostPressure must stay row-aligned with OPTIMIZER rows")
        assertEquals(1320.5, baseBoost[0], 1e-6)
        assertTrue(baseBoost[1].isNaN(), "unreadable plgru_w cell must parse as NaN, got ${baseBoost[1]}")
        assertEquals(1385.0, baseBoost[2], 1e-6)
        assertEquals(1410.25, baseBoost[3], 1e-6)
    }
}
