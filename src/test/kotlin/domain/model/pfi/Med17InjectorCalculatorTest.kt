package domain.model.pfi

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Independent Funktionsrahmen-derived unit tests for [Med17InjectorCalculator].
 *
 * Expected values are derived by hand from the MED17 %RKTE / %RKTI formula:
 *   KRKTE = (rho0_air * V_cyl) / (100 * (1/60000) * L_st * Q_rated * rho_fuel) * sqrt(P_rated / P_ref)
 * with EA855 EVO 2.5T (2.480 L / 5 = 0.496 dm³/cyl), rho0_air = 1.2929 g/dm³,
 * E0 (rho = 0.755 g/cm³, L_st = 14.7), E100 (rho = 0.789 g/cm³, L_st = 9.0).
 */
class Med17InjectorCalculatorTest {

    @Test
    fun `stock DAZA PFI 145 cc at 3 bar matches Funktionsrahmen E0 and E100 constants`() {
        val result = Med17InjectorCalculator.calculate(
            Med17InjectorInput(
                ratedFlowCcPerMin = 145.0,
                ratedPressureBar = 3.0,
                ecuReferencePressureBar = 3.0,
            ),
        )

        assertEquals(0.496, result.cylinderDisplacementDm3, 1e-9)
        assertEquals(1.0, result.pressureScaleFactor, 1e-9)
        assertEquals(145.0, result.effectiveFlowAtRefCcPerMin, 1e-9)
        // Hand derivation: (1.2929 * 0.496) / (100 * 1.6667e-5 * 14.7 * 145 * 0.755) = 0.2390875
        assertEquals(0.239088, result.krkteE0MsPerPct, 1e-5)
        // Hand derivation: (1.2929 * 0.496) / (100 * 1.6667e-5 * 9.0 * 145 * 0.789) = 0.3736815
        assertEquals(0.373682, result.krkteE100MsPerPct, 1e-5)
        // Physics ratio invariant: E100 / E0 == (0.755 * 14.7) / (0.789 * 9.0) = 1.5629489
        assertEquals(1.562949, result.krkteE100MsPerPct / result.krkteE0MsPerPct, 1e-5)
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun `upgraded 440 cc PFI at 3 bar matches InjectionW7 oracle`() {
        val result = Med17InjectorCalculator.calculate(
            Med17InjectorInput(
                ratedFlowCcPerMin = 440.0,
                ratedPressureBar = 3.0,
                ecuReferencePressureBar = 3.0,
            ),
        )

        // Hand derivation: 0.2390875 * (145 / 440) = 0.0787902 ms/%
        assertEquals(0.078790, result.krkteE0MsPerPct, 1e-5)
        // Hand derivation: 0.3736815 * (145 / 440) = 0.1231450 ms/%
        assertEquals(0.123145, result.krkteE100MsPerPct, 1e-5)
    }

    @Test
    fun `980 cc PFI rated at 4 bar normalized to 3 bar ECU reference applies Bernoulli sqrt(4 over 3)`() {
        val result = Med17InjectorCalculator.calculate(
            Med17InjectorInput(
                ratedFlowCcPerMin = 980.0,
                ratedPressureBar = 4.0,
                ecuReferencePressureBar = 3.0,
            ),
        )

        val expectedScale = sqrt(4.0 / 3.0) // 1.154700538
        assertEquals(expectedScale, result.pressureScaleFactor, 1e-6)
        // Base at 980 cc/min = 0.0353751 -> * 1.154700538 = 0.0408476 ms/%
        assertEquals(0.040848, result.krkteE0MsPerPct, 1e-5)
        // Base E100 at 980 cc/min = 0.0552896 -> * 1.154700538 = 0.0638429 ms/%
        assertEquals(0.063843, result.krkteE100MsPerPct, 1e-5)
        // Effective flow at 3 bar is 980 * sqrt(3/4) = 848.705 cc/min
        assertEquals(848.705, result.effectiveFlowAtRefCcPerMin, 1e-2)
    }

    @Test
    fun `direct injector flows are referred to the 100 bar the ECU's KRKATE is calibrated at`() {
        // The ECU's rail-pressure correction is neutral at 100 bar, so KRKATE_GDI is the constant at 100 bar.
        assertEquals(100.0, Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR)
        fun direct(flow: Double, rated: Double = 100.0) = Med17InjectorCalculator.calculate(
            Med17InjectorInput(
                ratedFlowCcPerMin = flow,
                ratedPressureBar = rated,
                ecuReferencePressureBar = Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR,
            ),
        )
        // E0: 0.6412784 / (0.01849787 * Q); E100: 0.6412784 / (0.01183524 * Q)
        val daza = direct(1077.0)
        assertEquals(0.032189, daza.krkteE0MsPerPct, 1e-5)
        assertEquals(0.050310, daza.krkteE100MsPerPct, 1e-5)
        val dnwa = direct(1333.0)
        assertEquals(0.026007, dnwa.krkteE0MsPerPct, 1e-5)
        assertEquals(0.040648, dnwa.krkteE100MsPerPct, 1e-5)
        val large = direct(1700.0)
        assertEquals(1.0, large.pressureScaleFactor, 1e-9)
        assertEquals(0.020393, large.krkteE0MsPerPct, 1e-5)
        assertEquals(0.031873, large.krkteE100MsPerPct, 1e-5)
        // Rated at 240 bar it flows less at 100 bar: constant * sqrt(240 / 100) = 1.5491933
        val ratedHigh = direct(1700.0, rated = 240.0)
        assertEquals(sqrt(240.0 / 100.0), ratedHigh.pressureScaleFactor, 1e-6)
        assertEquals(0.031593, ratedHigh.krkteE0MsPerPct, 1e-5)
        assertEquals(0.049377, ratedHigh.krkteE100MsPerPct, 1e-5)
    }

    @Test
    fun `invalid inputs throw IllegalArgumentException and Locale FRANCE produces identical results`() {
        assertFailsWith<IllegalArgumentException> {
            Med17InjectorCalculator.calculate(Med17InjectorInput(ratedFlowCcPerMin = 0.0, ratedPressureBar = 3.0))
        }
        assertFailsWith<IllegalArgumentException> {
            Med17InjectorCalculator.calculate(Med17InjectorInput(ratedFlowCcPerMin = -100.0, ratedPressureBar = 3.0))
        }
        assertFailsWith<IllegalArgumentException> {
            Med17InjectorCalculator.calculate(Med17InjectorInput(ratedFlowCcPerMin = Double.NaN, ratedPressureBar = 3.0))
        }
        assertFailsWith<IllegalArgumentException> {
            Med17InjectorCalculator.calculate(Med17InjectorInput(ratedFlowCcPerMin = 440.0, ratedPressureBar = 0.0))
        }
        assertFailsWith<IllegalArgumentException> {
            Med17InjectorCalculator.calculate(Med17InjectorInput(ratedFlowCcPerMin = 440.0, ratedPressureBar = 3.0, ecuReferencePressureBar = Double.POSITIVE_INFINITY))
        }

        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            val us = Med17InjectorCalculator.calculate(Med17InjectorInput(ratedFlowCcPerMin = 980.0, ratedPressureBar = 4.0, ecuReferencePressureBar = 3.0))
            Locale.setDefault(Locale.FRANCE)
            val fr = Med17InjectorCalculator.calculate(Med17InjectorInput(ratedFlowCcPerMin = 980.0, ratedPressureBar = 4.0, ecuReferencePressureBar = 3.0))
            assertEquals(us.krkteE0MsPerPct, fr.krkteE0MsPerPct)
            assertEquals(us.krkteE100MsPerPct, fr.krkteE100MsPerPct)
            assertEquals(us.pressureScaleFactor, fr.pressureScaleFactor)
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `computePortTvub resamples datasheet pairs onto native BIN voltage axis`() {
        val target = Map3d(
            arrayOf(8.0, 10.0, 12.0, 14.0, 16.0),
            arrayOf(0.0),
            arrayOf(arrayOf(2.0, 1.5, 1.1, 0.85, 0.7)),
        )
        val resampled = Med17InjectorCalculator.computePortTvub(
            deadTimeAt14vMs = 0.88,
            voltageTableMs = mapOf(10.0 to 1.45, 12.0 to 1.12, 14.0 to 0.88, 16.0 to 0.74),
            targetMap = target,
        )

        assertTrue(resampled.xAxis.contentEquals(target.xAxis))
        assertEquals(1.45, resampled.zAxis[0][0], 1e-6) // clamped at 8V -> 10V point
        assertEquals(1.45, resampled.zAxis[0][1], 1e-6)
        assertEquals(1.12, resampled.zAxis[0][2], 1e-6)
        assertEquals(0.88, resampled.zAxis[0][3], 1e-6)
        assertEquals(0.74, resampled.zAxis[0][4], 1e-6)
    }

    @Test
    fun `defaultTargetDiOnTimeMs selects 6 ms for DAZA and 5 ms for DNWA`() {
        assertEquals(6.0, Med17InjectorCalculator.defaultTargetDiOnTimeMs(binFileName = "MED17_404E_STOCK.bin"))
        assertEquals(5.0, Med17InjectorCalculator.defaultTargetDiOnTimeMs(binFileName = "MED17_404H_DNWA.bin"))
        assertEquals(5.0, Med17InjectorCalculator.defaultTargetDiOnTimeMs(directInjectorFlowCcMin = 1333.0))
        assertEquals(6.0, Med17InjectorCalculator.defaultTargetDiOnTimeMs(directInjectorFlowCcMin = 1077.0))
        assertEquals(5.0, Med17InjectorCalculator.defaultTargetDiOnTimeMs(gdiKrkateMsPerPct = 0.0260))
        assertTrue(abs(Med17InjectorCalculator.defaultTargetDiOnTimeMs(gdiKrkateMsPerPct = 0.0322) - 6.0) < 1e-9)
    }

    /** The stock tables of [family]; a project names its BIN R1.bin, so the name says nothing. */
    private fun stockTables(family: String, bin: String) = BinParser.parseToList(
        PrivateTestData.file("example/med17/$family/$bin").inputStream(),
        XdfParser.parseToList(PrivateTestData.file("example/med17/$family/${family}_normal.xdf").inputStream()).second,
    )

    @Test
    @RequiresPrivateTestData
    fun `a 404E definition keeps the 6 ms limit with a bigger direct injector`() {
        val limit = Med17InjectorCalculator.defaultTargetDiOnTimeMs(
            binFileName = "R1.bin",
            tables = stockTables("404E", "MED17_1_62_STOCK.bin"),
            directInjectorFlowCcMin = 1700.0,
            gdiKrkateMsPerPct = 0.0204,
        )
        assertEquals(6.0, limit)
    }

    @Test
    @RequiresPrivateTestData
    fun `a 404H definition gives the 5 ms limit whatever the direct injector`() {
        val limit = Med17InjectorCalculator.defaultTargetDiOnTimeMs(
            binFileName = "R1.bin",
            tables = stockTables("404H", "MED17_1_62_STOCK.bin"),
            directInjectorFlowCcMin = 1077.0,
            gdiKrkateMsPerPct = 0.0322,
        )
        assertEquals(5.0, limit)
    }
}
