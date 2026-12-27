package domain.model.pidgains

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.pidgains.GainFactors.OperatingPoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GainFactorsTest {

    private val gears = arrayOf(-1.0, 0.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0)
    private val fhoAxis = arrayOf(0.7, 0.85, 1.0)
    private val rpms = arrayOf(2000.0, 4000.0, 6000.0)

    private val med17Spec = GainFactorSpec(
        pGear = "KLLDRQ0GANG", pAltitude = "KFLDRQ0H",
        iGear = "KLLDRQ1GANG", iAltitude = "KFLDRQ1H",
        dGear = "KLLDRQ2GANG", dAltitude = "KFLDRQ2H"
    )

    private fun def(name: String) = TableDefinition(
        tableName = name,
        tableDescription = name,
        xAxis = null,
        yAxis = null,
        zAxis = AxisDefinition("z", 0, 0x1000, 1, 16, 1, 1, "-", "X", "X", emptyList())
    )

    private fun gearMap(values: Map<Int, Double>, default: Double = 1.0) =
        Map3d(gears, arrayOf(0.0), arrayOf(Array(gears.size) { i -> values[gears[i].toInt()] ?: default }))

    private fun altMap(constant: Double) =
        Map3d(fhoAxis, rpms, Array(rpms.size) { Array(fhoAxis.size) { constant } })

    @Test
    fun `steady gains with all factors 1 match base formulas`() {
        val res = assertNotNull(
            GainFactors.steadyFromOscillation(
                criticalGain = 10.0,
                periodSec = 0.5,
                sampleTimeSec = 0.05,
                factorState = GainFactors.State.None
            )
        )
        assertEquals(4.0, res.steadyP, 1e-9)
        assertEquals(0.5, assertNotNull(res.steadyI), 1e-9)
    }

    @Test
    fun `steady gains with F0 1_55 and F1 1_1 match hand derivation`() {
        val tables = listOf(
            def("LDRPID KLLDRQ0GANG ") to gearMap(mapOf(2 to 1.55, 3 to 1.55)),
            def("LDRPID KFLDRQ0H ") to altMap(1.0),
            def("LDRPID KLLDRQ1GANG ") to gearMap(mapOf(2 to 1.1, 3 to 1.1)),
            def("LDRPID KFLDRQ1H ") to altMap(1.0),
            def("LDRPID KLLDRQ2GANG ") to gearMap(mapOf(2 to 1.0, 3 to 1.0)),
            def("LDRPID KFLDRQ2H ") to altMap(1.0)
        )
        val state = assertIs<GainFactors.State.Available>(GainFactors.resolve(med17Spec, tables))
        val points = listOf(
            OperatingPoint(3800.0, gear = 3.0, ambientHpa = 1013.0),
            OperatingPoint(4200.0, gear = 3.0, ambientHpa = 1013.0)
        )
        val res = assertNotNull(
            GainFactors.steadyFromOscillation(10.0, 0.5, 0.05, state, points)
        )
        // LDRQ0ST = 0.4 * 10 = 4.0
        // LDRQ1ST = 0.5 * 10 * (1.55 / 1.1) * 0.05 / 0.5 = 0.70454545...
        assertEquals(4.0, res.steadyP, 1e-9)
        assertEquals(0.7045454545454546, assertNotNull(res.steadyI), 1e-6)
    }

    @Test
    fun `multi-gear dynamic P uses largest F0 and D cap uses smallest F0 over F2`() {
        val resolved = GainFactors.Resolved(
            pGear = gearMap(mapOf(2 to 1.2, 3 to 1.6)),
            pAltitude = altMap(1.0),
            iGear = gearMap(mapOf(2 to 1.0, 3 to 1.0)),
            iAltitude = altMap(1.0),
            // Gear 2: F0/F2 = 1.2 / 1.0 = 1.2; Gear 3: F0/F2 = 1.6 / 2.0 = 0.8 (smallest!)
            dGear = gearMap(mapOf(2 to 1.0, 3 to 2.0)),
            dAltitude = altMap(1.0)
        )
        val state = GainFactors.State.Available(resolved)
        val points = listOf(
            OperatingPoint(4000.0, gear = 2.0, ambientHpa = 1013.0),
            OperatingPoint(4000.0, gear = 3.0, ambientHpa = 1013.0)
        )
        assertTrue(GainFactors.canApplyDynamicFr(state, points))
        assertEquals(1.6, assertNotNull(GainFactors.maxF0(state, points, 4000.0)), 1e-9)
        assertEquals(0.8, assertNotNull(GainFactors.minF0OverF2(state, points, 4000.0)), 1e-9)
    }

    @Test
    fun `missing gear, missing ambient, gear change, or missing factor map refuse to assume 1`() {
        val fullTables = listOf(
            def("KLLDRQ0GANG") to gearMap(mapOf(3 to 1.55)),
            def("KFLDRQ0H") to altMap(1.0),
            def("KLLDRQ1GANG") to gearMap(mapOf(3 to 1.1)),
            def("KFLDRQ1H") to altMap(1.0),
            def("KLLDRQ2GANG") to gearMap(mapOf(3 to 1.0)),
            def("KFLDRQ2H") to altMap(1.0)
        )
        val available = assertIs<GainFactors.State.Available>(GainFactors.resolve(med17Spec, fullTables))

        // Missing gear in oscillation log -> steadyP only, steadyI = null
        val noGear = listOf(OperatingPoint(4000.0, gear = null, ambientHpa = 1013.0))
        val steadyNoGear = assertNotNull(GainFactors.steadyFromOscillation(10.0, 0.5, 0.05, available, noGear))
        assertEquals(4.0, steadyNoGear.steadyP, 1e-9)
        assertNull(steadyNoGear.steadyI)
        assertFalse(GainFactors.canApplyDynamicFr(available, noGear))

        // Missing ambient pressure -> steadyP only, steadyI = null
        val noAmbient = listOf(OperatingPoint(4000.0, gear = 3.0, ambientHpa = null))
        val steadyNoAmbient = assertNotNull(GainFactors.steadyFromOscillation(10.0, 0.5, 0.05, available, noAmbient))
        assertEquals(4.0, steadyNoAmbient.steadyP, 1e-9)
        assertNull(steadyNoAmbient.steadyI)
        assertFalse(GainFactors.canApplyDynamicFr(available, noAmbient))

        // Gear change inside oscillation -> steadyP only, steadyI = null
        val gearShift = listOf(
            OperatingPoint(3800.0, gear = 2.0, ambientHpa = 1013.0),
            OperatingPoint(4200.0, gear = 3.0, ambientHpa = 1013.0)
        )
        val steadyShift = assertNotNull(GainFactors.steadyFromOscillation(10.0, 0.5, 0.05, available, gearShift))
        assertEquals(4.0, steadyShift.steadyP, 1e-9)
        assertNull(steadyShift.steadyI)

        // Missing factor map (404L has no KLLDRQ1GANG) -> State.Missing, steadyI = null, dynamic FR disabled
        val missingQ1Gang = assertIs<GainFactors.State.Missing>(
            GainFactors.resolve(med17Spec, fullTables.filterNot { it.first.tableName == "KLLDRQ1GANG" })
        )
        assertEquals(listOf("KLLDRQ1GANG"), missingQ1Gang.symbols)
        val steadyMissingMap = assertNotNull(GainFactors.steadyFromOscillation(10.0, 0.5, 0.05, missingQ1Gang,
            listOf(OperatingPoint(4000.0, gear = 3.0, ambientHpa = 1013.0))))
        assertEquals(4.0, steadyMissingMap.steadyP, 1e-9)
        assertNull(steadyMissingMap.steadyI)
        assertFalse(GainFactors.canApplyDynamicFr(missingQ1Gang, listOf(OperatingPoint(4000.0, 3.0, 1013.0))))
    }
}
