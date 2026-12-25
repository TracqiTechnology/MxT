package domain.model.fueltrim

import data.contract.Med17LogFileContract.Header as H
import data.parser.med17log.Med17LogParser
import support.PrivateTestData
import support.RequiresPrivateTestData
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Red-before-green tests for Issue #252:
 *
 * Distinguish cells that the log never visited ("The log never got here") from cells whose visits
 * were all dropped by learning-condition filters (e.g. "647 samples here, all below 65 °C", or
 * mixed per-filter counts).
 */
class FuelTrimPreFilterReasonTest {

    private val rpmBins = doubleArrayOf(750.0, 2000.0, 3000.0, 6500.0)
    private val loadBins = doubleArrayOf(20.0, 30.0, 40.0, 180.0)

    @Test
    fun `unvisited cell reports never reached while cold-filtered cell names sample count and temperature filter`() {
        val n = 12
        val logData = mapOf(
            H.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.1 },
            H.RPM_COLUMN_HEADER to List(n) { 2000.0 },
            H.ENGINE_LOAD_HEADER to List(n) { 40.0 },
            H.STFT_COLUMN_HEADER to List(n) { 1.05 },
            H.LTFT_COLUMN_HEADER to List(n) { 1.00 },
            H.ENGINE_TEMPERATURE_HEADER to List(n) { 48.0 },
        )

        val settings = FuelTrimSettings()
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = logData,
            rpmBins = rpmBins,
            loadBins = loadBins,
            settings = settings,
        )

        val coldCell = result.diagnostics[1][2] // (2000 rpm, 40 % load)
        assertEquals(0, coldCell.sampleCount)
        assertEquals("12 samples here, all below 65 °C", CellReason.of(coldCell, settings).text)

        val unvisitedCell = result.diagnostics[3][3] // (6500 rpm, 180 % load)
        assertEquals(0, unvisitedCell.sampleCount)
        assertEquals("The log never got here", CellReason.of(unvisitedCell, settings).text)
    }

    @Test
    fun `cell rejected by multiple filters lists each filter count in descending order`() {
        val logData = mapOf(
            H.TIME_STAMP_COLUMN_HEADER to List(8) { it * 0.1 },
            H.RPM_COLUMN_HEADER to List(8) { 3000.0 },
            H.ENGINE_LOAD_HEADER to List(8) { 30.0 },
            H.STFT_COLUMN_HEADER to List(8) { 1.04 },
            H.LTFT_COLUMN_HEADER to List(8) { 1.00 },
            H.ENGINE_TEMPERATURE_HEADER to listOf(50.0, 50.0, 50.0, 50.0, 50.0, 90.0, 90.0, 90.0),
            H.FUEL_CUT_HEADER to listOf(0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0),
        )

        val settings = FuelTrimSettings()
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = logData,
            rpmBins = rpmBins,
            loadBins = loadBins,
            settings = settings,
        )

        val mixedCell = result.diagnostics[2][1] // (3000 rpm, 30 % load)
        assertEquals(0, mixedCell.sampleCount)
        assertEquals(
            "8 samples here, all filtered (5 below 65 °C, 3 overrun fuel cut)",
            CellReason.of(mixedCell, settings).text,
        )
    }

    @RequiresPrivateTestData
    @Test
    fun `real DS1 cold log cell 0_3 reports 647 samples all below 65 C`() {
        val logFile = PrivateTestData.resource("logs/2023-05-19_21.08.33_log.csv")
        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, logFile)
        val settings = FuelTrimSettings()
        // 404E rk_w axes (hand-derived from 404E_normal.xdf xxd in FuelTrimW3):
        val rkwRpm = doubleArrayOf(
            750.0, 1000.0, 1250.0, 1500.0, 1750.0, 2000.0, 2400.0, 2800.0,
            3200.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0,
        )
        val rkwLoad = doubleArrayOf(
            13.01, 16.01, 18.00, 19.99, 25.01, 30.00, 40.01, 49.99,
            60.0, 75.0, 90.0, 105.0, 120.0, 139.99, 160.01, 189.0,
        )
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = parsed,
            rpmBins = rkwRpm,
            loadBins = rkwLoad,
            settings = settings,
        )

        // Cell (0, 3) = (750 rpm, 19.99 % load): 647 rows share bilinear weight into it, all tmot <= 65 °C.
        val coldIdleCell = result.diagnostics[0][3]
        assertEquals(0, coldIdleCell.sampleCount)
        assertEquals("647 samples here, all below 65 °C", CellReason.of(coldIdleCell, settings).text)

        // Cell (15, 15) = (6500 rpm, 189 % load): cold idle log never reached high RPM / high load.
        val unvisited = result.diagnostics[15][15]
        assertEquals(0, unvisited.sampleCount)
        assertEquals("The log never got here", CellReason.of(unvisited, settings).text)
    }
}
