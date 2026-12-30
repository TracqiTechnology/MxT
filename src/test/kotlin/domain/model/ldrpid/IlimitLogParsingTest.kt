package domain.model.ldrpid

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import domain.session.readBoostIlimitChannels
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies row-aligned, NaN-preserving parsing of optional I-limit channels (`tmot`, `ubsq`/`wub`,
 * `ldimxr_w`, `ldimxrk_w`, `ldimx_w`) for both MED17 DS1 and ME7Logger logs.
 * Sparse ECU limit channels must never be carried forward across rows.
 */
class IlimitLogParsingTest {

    private val directory = Files.createTempDirectory("mxt-ilimit-parse-").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun `MED17 parser reads sparse I-limit channels row-aligned without carrying values forward`() {
        val csv = File(directory, "ds1_sparse.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(ldtvm_w) (%),Pre-throttle(pvdg1_w) (hPa),Req(pvds_w) (hPa),Coolant(tmot) (C),Batt(ubsq) (V),I-limit ref(ldimxr_w) (%),I-limit corr(ldimxrk_w) (%),I-limit(ldimx_w) (%)
                0.0,3200,98,1000,55,1900,1950,90,13.8,61.0,62.5,64.0
                0.1,3400,98,1000,58,1980,2000,90,13.8,,,
                0.2,3600,98,1000,60,2050,2050,,13.7,63.0,,66.0
                """.trimIndent() + "\n"
            )
        }
        val parser = Med17LogParser()
        val parsed = parser.parseLogFile(Med17LogParser.LogType.LDRPID, csv)
        val ch = parser.ilimitChannels

        assertEquals(3, parsed.getValue(data.contract.Med17LogFileContract.Header.RPM_COLUMN_HEADER).size)
        assertEquals(listOf(90.0, 90.0), ch.coolantC.take(2))
        assertTrue(ch.coolantC[2].isNaN())
        assertEquals(listOf(13.8, 13.8, 13.7), ch.batteryVoltage)
        assertEquals(61.0, ch.iLimitRef[0])
        assertTrue(ch.iLimitRef[1].isNaN(), "Sparse ldimxr_w must NOT be carried forward")
        assertEquals(63.0, ch.iLimitRef[2])
        assertEquals(62.5, ch.iLimitCorr[0])
        assertTrue(ch.iLimitCorr[1].isNaN(), "Sparse ldimxrk_w must NOT be carried forward")
        assertTrue(ch.iLimitCorr[2].isNaN(), "Sparse ldimxrk_w must NOT be carried forward")
        assertEquals(64.0, ch.iLimit[0])
        assertTrue(ch.iLimit[1].isNaN(), "Sparse ldimx_w must NOT be carried forward")
        assertEquals(66.0, ch.iLimit[2])
    }

    @Test
    fun `MED17 log without optional I-limit columns parses identically with NaN channels`() {
        val csv = File(directory, "ds1_plain.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(ldtvm_w) (%),Pre-throttle(pvdg1_w) (hPa)
                0.0,3200,98,1000,55,1900
                0.1,3400,98,1000,58,1980
                """.trimIndent() + "\n"
            )
        }
        val ch = readBoostIlimitChannels(EcuPlatform.MED17, listOf(csv), LogHeaderConfig())
        assertEquals(2, ch.coolantC.size)
        assertTrue(ch.coolantC.all { it.isNaN() })
        assertTrue(ch.batteryVoltage.all { it.isNaN() })
        assertTrue(ch.iLimitRef.all { it.isNaN() })
        assertTrue(ch.iLimitCorr.all { it.isNaN() })
        assertTrue(ch.iLimit.all { it.isNaN() })
    }

    @Test
    fun `ME7 parser reads optional tmot, wub, and sparse ldimx channels row-aligned across multiple files`() {
        val withCols = File(directory, "me7_full.csv").apply {
            writeText(
                """
                TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,gangi,tmot,wub,ldimxr_w,ldimxrk_w,ldimx_w
                0.0,3000,99,990,52,1800,3,88,13.9,55.0,56.5,58.0
                0.1,3300,99,990,56,1950,3,88,13.9,,,
                """.trimIndent() + "\n"
            )
        }
        val withoutCols = File(directory, "me7_plain.csv").apply {
            writeText(
                """
                TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,gangi
                0.2,3600,99,990,60,2100,3
                """.trimIndent() + "\n"
            )
        }

        val parser = Me7LogParser()
        val parsed = parser.parseLogFile(Me7LogParser.LogType.LDRPID, withCols)
        assertEquals(2, parsed.getValue(data.contract.Me7LogFileContract.Header.RPM_COLUMN_HEADER).size)

        val combined = readBoostIlimitChannels(EcuPlatform.ME7, listOf(withCols, withoutCols), LogHeaderConfig())
        assertEquals(3, combined.coolantC.size)
        assertEquals(88.0, combined.coolantC[0])
        assertEquals(88.0, combined.coolantC[1])
        assertTrue(combined.coolantC[2].isNaN())
        assertEquals(13.9, combined.batteryVoltage[0])
        assertTrue(combined.batteryVoltage[2].isNaN())
        assertEquals(55.0, combined.iLimitRef[0])
        assertTrue(combined.iLimitRef[1].isNaN(), "Sparse ME7 ldimxr_w must NOT be carried forward")
        assertTrue(combined.iLimitRef[2].isNaN())
        assertEquals(56.5, combined.iLimitCorr[0])
        assertTrue(combined.iLimitCorr[1].isNaN())
        assertEquals(58.0, combined.iLimit[0])
        assertTrue(combined.iLimit[1].isNaN())
    }

    @Test
    fun `MED17 and ME7 parsers read optional plgru_w keeping blank cells as NaN`() {
        val med17Csv = File(directory, "ds1_plgru.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(ldtvm_w) (%),Pre-throttle(pvdg1_w) (hPa),Req(pvds_w) (hPa),Base boost(plgru_w) (hPa)
                0.0,3200,98,1000,55,1900,1950,1420
                0.1,3400,98,1000,58,1980,2000,
                0.2,3600,98,1000,60,2050,2050,1480
                """.trimIndent() + "\n"
            )
        }
        val med17Parser = Med17LogParser()
        med17Parser.parseLogFile(Med17LogParser.LogType.LDRPID, med17Csv)
        val med17Base = med17Parser.ilimitChannels.baseBoostPressure
        assertEquals(3, med17Base.size)
        assertEquals(1420.0, med17Base[0])
        assertTrue(med17Base[1].isNaN(), "Blank MED17 plgru_w cell must stay NaN")
        assertEquals(1480.0, med17Base[2])

        val me7Csv = File(directory, "me7_plgru.csv").apply {
            writeText(
                """
                TIME,nmot,wdkba,pus_w,ldtvm,pvdks_w,gangi,plgru_w
                0.0,3000,99,990,52,1800,3,1350
                0.1,3300,99,990,56,1950,3,
                """.trimIndent() + "\n"
            )
        }
        val me7Parser = Me7LogParser()
        me7Parser.parseLogFile(Me7LogParser.LogType.LDRPID, me7Csv)
        val me7Base = me7Parser.ilimitChannels.baseBoostPressure
        assertEquals(2, me7Base.size)
        assertEquals(1350.0, me7Base[0])
        assertTrue(me7Base[1].isNaN(), "Blank ME7 plgru_w cell must stay NaN")
    }
}
