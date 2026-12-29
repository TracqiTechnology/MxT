package domain.model.fueltrim

import data.contract.Med17LogFileContract.Header as H
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Regression probe for Issue #252 combined with excluding the switches not selected:
 * rows recorded on another DS1 map switch must be excluded before pre-filter `rawSampleCount`
 * and `filteredBy` accounting so cells unvisited on the target switch report `"The log never got here"`.
 */
class FuelTrimMapSwitchPreFilterProbeTest {

    private val rpmBins = doubleArrayOf(1000.0, 2000.0, 3000.0, 5000.0)
    private val loadBins = doubleArrayOf(20.0, 30.0, 40.0, 120.0)

    @Test
    fun `rows from excluded map switches do not pollute pre-filter cell visit reasons`() {
        // First 10 rows: map switch 0 at (3000 rpm, 40 % load), cold (45 C) -> outside the selected set.
        // Next 6 rows:   map switch 1 at (2000 rpm, 30 % load), cold (52 C) -> visited on switch 1, filtered by < 65 C.
        val logData = mapOf(
            H.TIME_STAMP_COLUMN_HEADER to List(16) { it * 0.1 },
            H.MAP_SWITCH_HEADER to List(10) { 0.0 } + List(6) { 1.0 },
            H.RPM_COLUMN_HEADER to List(10) { 3000.0 } + List(6) { 2000.0 },
            H.ENGINE_LOAD_HEADER to List(10) { 40.0 } + List(6) { 30.0 },
            H.STFT_COLUMN_HEADER to List(16) { 1.06 },
            H.LTFT_COLUMN_HEADER to List(16) { 1.00 },
            H.ENGINE_TEMPERATURE_HEADER to List(10) { 45.0 } + List(6) { 52.0 },
        )

        val settings = FuelTrimSettings()
        val weights = FuelTrimRowWeights.from(logData, null)
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = logData,
            rpmBins = rpmBins,
            loadBins = loadBins,
            settings = settings,
            rowWeight = { if (weights[it].onSwitches(setOf(1))) 1.0 else 0.0 },
        )

        val onlyVisitedOnSwitch0 = result.diagnostics[2][2] // (3000 rpm, 40 % load)
        assertEquals(0, onlyVisitedOnSwitch0.sampleCount)
        assertEquals(0, onlyVisitedOnSwitch0.rawSampleCount)
        assertEquals("The log never got here", CellReason.of(onlyVisitedOnSwitch0, settings).text)

        val coldVisitedOnSwitch1 = result.diagnostics[1][1] // (2000 rpm, 30 % load)
        assertEquals(0, coldVisitedOnSwitch1.sampleCount)
        assertEquals(6, coldVisitedOnSwitch1.rawSampleCount)
        assertEquals("6 samples here, all below 65 °C", CellReason.of(coldVisitedOnSwitch1, settings).text)
    }
}
