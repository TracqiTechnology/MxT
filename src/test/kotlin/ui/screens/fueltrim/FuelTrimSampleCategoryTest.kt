package ui.screens.fueltrim

import domain.model.fueltrim.FuelTrimCellDiagnostic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FuelTrimSampleCategoryTest {

    private fun cell(samples: Int, correction: Double, rejected: Boolean) = FuelTrimCellDiagnostic(
        rpmBin = 2000.0, loadBin = 30.0, sampleCount = samples, meanTrimPercent = correction, stdDevPercent = 0.0,
        correctionApplied = correction, rejected = rejected, rejectReason = null,
    )

    @Test
    fun `a cell is corrected, within the threshold, short of samples, or has none`() {
        assertEquals(SampleCategory.CORRECTED, SampleCategory.of(cell(12, 8.0, false)))
        assertEquals(SampleCategory.CORRECTED, SampleCategory.of(cell(12, -8.0, false)))
        assertEquals(SampleCategory.WITHIN, SampleCategory.of(cell(12, 0.0, false)))
        assertEquals(SampleCategory.TOO_FEW, SampleCategory.of(cell(2, 0.0, true)))
        assertNull(SampleCategory.of(cell(0, 0.0, false)))
    }
}
