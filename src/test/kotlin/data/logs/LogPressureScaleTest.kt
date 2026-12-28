package data.logs

import data.model.EcuPlatform
import data.parser.ecu.EcuFileParser
import domain.model.platform.CalibrationPlatform
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LogPressureScaleTest {
    @Test
    fun `ME7 ambient identifies half normal and double scale and only flags mismatches`() {
        val half = LogPressureScale.fromBaro(listOf(503.0, 504.0, 502.0))
        val normal = LogPressureScale.fromBaro(listOf(660.0, 655.0, 661.0))
        val double = LogPressureScale.fromBaro(listOf(1980.0, 1990.0, 2000.0))
        assertEquals(LogPressureScale.HALF, half)
        assertEquals(LogPressureScale.NORMAL, normal)
        assertEquals(LogPressureScale.DOUBLE, double)
        assertNull(LogPressureScale.fromBaro(listOf(570.0)))
        assertNull(LogPressureScale.fromBaro(emptyList()))
        assertNull(LogPlatformWarning.forLog(null, double))
        assertNull(LogPlatformWarning.forLog(false, normal))
        assertNull(LogPlatformWarning.forLog(true, normal))
        assertEquals("5120 log · Pressures half", LogPlatformWarning.forLog(false, half)?.label)
        assertEquals("Stock .ecu · Pressures half", LogPlatformWarning.forLog(true, half)?.label)
        for (revision in listOf(false, true)) {
            assertEquals("5120 .ecu · Pressures double", LogPlatformWarning.forLog(revision, double)?.label)
        }
    }

    @Test
    fun `ME7 ecu pressure factors classify real stock and 5120 definitions`() {
        val stock = EcuFileParser.parse(File("example/me7/ME7_06A906032TE.ecu"))
        val scaled = EcuFileParser.parse(File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.ecu"))
        assertEquals(CalibrationPlatform.STOCK, LogPlatformWarning.ecuPlatform(EcuPlatform.ME7, stock))
        assertEquals(CalibrationPlatform.ME7_5120, LogPlatformWarning.ecuPlatform(EcuPlatform.ME7, scaled))
        assertNull(LogPlatformWarning.ecuPlatform(EcuPlatform.MED9, scaled))
        assertEquals(LogPlatformWarning.STOCK_ECU, LogPlatformWarning.forLog(true, LogPressureScale.NORMAL, CalibrationPlatform.STOCK))
        assertNull(LogPlatformWarning.forLog(true, LogPressureScale.NORMAL, CalibrationPlatform.ME7_5120))
    }
}
