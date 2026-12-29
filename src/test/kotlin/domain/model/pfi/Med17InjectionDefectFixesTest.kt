package domain.model.pfi

import data.contract.Med17LogFileContract.Header
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.session.resolveInjectorWriteBatch
import ecu.api.MapWriteTargetPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import kotlin.math.sqrt

/**
 * Reproduction tests for #414 (100 bar GDI / 3 bar PFI reference pressure),
 * #438 (warm PFI Share solved both ways), and DS1 20-slot injector writes (never native).
 */
class Med17InjectionDefectFixesTest {

    @Test
    fun `issue 414 default pressure context evaluates 404E KRKATE at 100 bar reference and 240 bar operating`() {
        // Hand derivation (MED17.1.62 Funktionsrahmen: KLTIKRPR = 1.0 at 100 bar):
        // Stock 404E KRKATE = 3087 / 96000 = 0.03215625 ms/%
        // At 300 % load, lambda 0.85, 240 bar operating rail, 0 % PFI share:
        //   effectiveDirectKrkte = 0.03215625 * sqrt(100 / 240) = 0.02075676 ms/%
        //   directOnTime = 300 * (1 / 0.85) * 0.02075676 = 7.3259 ms
        //   (Buggy 240 bar reference gave 11.3493 ms, 1.5492x too long.)
        val stockKrkate = 3087.0 / 96000.0
        val stockPfiKrkate = 22886.0 / 96000.0

        val context = InjectionPressureContext()
        assertEquals(100.0, context.referenceGdiRailBarAbsolute, 1e-6)
        assertEquals(3.0, context.referencePfiDifferentialBar, 1e-6)
        assertEquals(240.0, context.operatingGdiRailBarAbsolute, 1e-6)
        assertEquals(4.0, context.operatingPfiRailGaugeBar, 1e-6)

        val expectedDiMs = 300.0 * (1.0 / 0.85) * stockKrkate * sqrt(100.0 / 240.0)
        val onTime = PfiShareCalculator.calculateInjectionOnTime(
            rpm = 6000.0,
            loadPercent = 300.0,
            pfiSharePercent = 0.0,
            portKrkte = stockPfiKrkate,
            directKrkte = stockKrkate,
            pressureContext = context,
            targetLambda = 0.85,
        )
        assertEquals(expectedDiMs, onTime.directOnTimeMs, 0.01)

        // With 6.0 ms target DI on-time:
        //   required PFI share = 1 - 6.0 / 7.3259 = 18.099 %
        //   (Buggy 240 bar reference gave 47.13 %.)
        val expectedPfiPct = (1.0 - 6.0 / expectedDiMs) * 100.0
        val reverse = PfiShareCalculator.reverseCalculate(
            targetDiOnTimeMs = 6.0,
            rpmBins = doubleArrayOf(6000.0),
            loadBins = doubleArrayOf(300.0),
            portKrkte = stockPfiKrkate,
            directKrkte = stockKrkate,
            pressureContext = context,
            targetLambda = 0.85,
        )
        assertEquals(expectedPfiPct, reverse.suggestedPfiShare[0][0], 0.1)
    }

    @Test
    fun `issue 438 warm PFI share solves to on-time limit both ways and lowers excessive logged share`() {
        // Logged at 6000 rpm, 200 % load: logged DI on-time = 3.0 ms with 50 % PFI share
        // => totalDiEquiv = 3.0 / (1 - 0.50) = 6.0 ms.
        // Target DI on-time = 6.0 ms => required DI fraction = 1.0 => solved warm PFI share = 0.0 %.
        val log = mapOf(
            Header.RPM_COLUMN_HEADER to listOf(6000.0, 6000.0, 6000.0),
            Header.ENGINE_LOAD_HEADER to listOf(200.0, 200.0, 200.0),
            Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.50, 0.50, 0.50),
            Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(3.0, 3.0, 3.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 99.0),
        )
        val result = PfiShareCalculator.autoTunePfiFromLog(
            logData = log,
            targetDiOnTimeMs = 6.0,
            rpmBins = doubleArrayOf(6000.0),
            loadBins = doubleArrayOf(200.0),
            portKrkte = 0.238396,
            directKrkte = 0.032156,
        )
        assertEquals(0.0, result.reverseResult.suggestedPfiShare[0][0], 0.05)
    }

    @Test
    fun `DS1 injector write targets all 20 switch slots and never the native scalar`() {
        fun scalarDef(name: String, addr: Int) = TableDefinition(
            tableName = name,
            tableDescription = name,
            xAxis = AxisDefinition("x", 0, 0, 1, 16, 1, 1, "", "X", "X", emptyList()),
            yAxis = AxisDefinition("y", 0, 0, 1, 16, 1, 1, "", "X", "X", emptyList()),
            zAxis = AxisDefinition("z", 0, addr, 1, 16, 1, 1, "ms/%", "X / 96000", "X", emptyList()),
        )
        val dummyMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.032)))
        val native = scalarDef("KRKATE (native)", 0x51A7A) to dummyMap
        val gasSlots = (0..9).map { sw ->
            MapWriteTargetPolicy.SwitchSlot(scalarDef("KRKATE Gasoline $sw", 0x60000 + sw * 2), dummyMap, "Gasoline", sw)
        }
        val ethSlots = (0..9).map { sw ->
            MapWriteTargetPolicy.SwitchSlot(scalarDef("KRKATE Ethanol $sw", 0x60100 + sw * 2), dummyMap, "Ethanol", sw)
        }
        val catalog = MapWriteTargetPolicy.SwitchCatalog(
            family = MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI,
            nativeTables = listOf(native),
            gasolineSlots = gasSlots,
            ethanolSlots = ethSlots,
        )
        val calcResult = Med17InjectorResult(
            cylinderDisplacementDm3 = 0.496,
            pressureScaleFactor = 1.0,
            effectiveFlowAtRefCcPerMin = 1077.0,
            krkteE0MsPerPct = 0.034061,
            krkteE100MsPerPct = 0.050310,
            warnings = emptyList(),
        )
        val batch = resolveInjectorWriteBatch(
            catalog = catalog,
            nativeMap = native,
            selectedSwitch = 0,
            allSwitches = true,
            result = calcResult,
        )
        assertEquals(20, batch.size)
        assertFalse(batch.any { it.first.zAxis.address == 0x51A7A }, "DS1 injector write must never touch native KRKATE")
    }
}
