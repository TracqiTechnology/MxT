package domain.model.fueltrim

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class FuelTrimCellReasonTest {

    private fun cell(
        n: Int, mean: Double, correction: Double, rejected: Boolean, effective: Double = n.toDouble(),
        reason: String? = null,
    ) = FuelTrimCellDiagnostic(3200.0, 120.0, n, mean, 0.4, correction, rejected, reason, effectiveSampleWeight = effective)

    @Test
    fun `a corrected cell names its sample count and signed mean`() {
        val reason = CellReason.of(cell(18, -5.9, -5.9, rejected = false), FuelTrimSettings())
        assertIs<CellReason.Corrected>(reason)
        assertEquals("Corrected from 18 samples averaging −5.9 % trim.", reason.text)
        assertEquals(
            "Corrected from 1 sample averaging +7.2 % trim.",
            CellReason.of(cell(1, 7.2, 7.2, rejected = false), FuelTrimSettings(minimumSamples = 1)).text
        )
    }

    @Test
    fun `the within sentence names the configured threshold, not 3`() {
        val within = cell(12, 2.7, 0.0, rejected = false, reason = "within threshold (±2.5%)")
        assertEquals(
            "Trims here were within ±3 %, so the cell stays.",
            CellReason.of(within, FuelTrimSettings(trimThresholdPercent = 3.0)).text
        )
        assertEquals(
            "Trims here were within ±2.5 %, so the cell stays.",
            CellReason.of(within, FuelTrimSettings(trimThresholdPercent = 2.5)).text
        )
    }

    @Test
    fun `a mean exactly on the threshold is within, not corrected`() {
        // The analyzer corrects only |mean| > threshold; at |mean| == threshold it leaves correction 0.
        val onThreshold = cell(9, 2.5, 0.0, rejected = false)
        assertIs<CellReason.Within>(CellReason.of(onThreshold, FuelTrimSettings(trimThresholdPercent = 2.5)))
    }

    @Test
    fun `a rejected cell with rows reports samples and effective weight without claiming scatter`() {
        val tooFew = cell(5, -9.0, 0.0, rejected = true, effective = 2.3149, reason = "insufficient effective samples (2.31 < 3)")
        val text = CellReason.of(tooFew, FuelTrimSettings()).text
        assertEquals("Too few consistent samples here to trust a correction (5 samples, effective 2.31)", text)
        assertFalse(text.contains("scatter", ignoreCase = true))
        assertEquals(
            "Too few consistent samples here to trust a correction (1 sample, effective 0.50)",
            CellReason.of(cell(1, 4.0, 0.0, rejected = true, effective = 0.5), FuelTrimSettings()).text
        )
    }

    @Test
    fun `a cell the log never visited says never reached while filtered-out visits name the filter`() {
        val unvisited = FuelTrimCellDiagnostic(750.0, 19.99, 0, 0.0, 0.0, 0.0, true, "no samples", rawSampleCount = 0)
        assertEquals(CellReason.NeverReached, CellReason.of(unvisited, FuelTrimSettings()))
        assertEquals("The log never got here", CellReason.NeverReached.text)

        val coldOnly = FuelTrimCellDiagnostic(
            750.0, 19.99, 0, 0.0, 0.0, 0.0, true, "no samples",
            rawSampleCount = 647,
            filteredBy = mapOf("below 65 °C" to 647),
        )
        assertEquals(
            "647 samples here, all below 65 °C",
            CellReason.of(coldOnly, FuelTrimSettings()).text,
        )

        val mixed = FuelTrimCellDiagnostic(
            3000.0, 30.0, 0, 0.0, 0.0, 0.0, true, "no samples",
            rawSampleCount = 8,
            filteredBy = mapOf("overrun fuel cut" to 3, "below 65 °C" to 5),
        )
        assertEquals(
            "8 samples here, all filtered (5 below 65 °C, 3 overrun fuel cut)",
            CellReason.of(mixed, FuelTrimSettings()).text,
        )
    }
}
