package domain.model.ldrpid

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.model.pidgains.GainFactors
import domain.session.DynamicPidInputs
import domain.session.PidGainEntry
import domain.session.PidGainRole
import domain.session.calculateDynamicPid
import kotlin.math.round
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pins upper-limit flooring via `domain.math.storedAtOrBelow` against nearest-count storing (#591):
 * 1. Fixed-duty run in KFLDRL
 * 2. Fixed-duty run in KFLDRL's low-lift twin (KFLDRLAVS)
 * 3. Dynamic I-gain where duty sat on the I-limit (both trimmed and smoothed next to rising rows)
 * 4. Dynamic I-gain at the upper end of a load step's allowed change (1.25x)
 */
class StorableFloorTest {

    private fun nearestCountStored(axis: AxisDefinition, value: Double): Double {
        val step = Hack5120Mode.linearSlope(axis) ?: return value
        val count = round(value / step).coerceAtLeast(0.0)
        return count * step
    }

    private fun axis(equation: String, unit: String = "%"): AxisDefinition =
        AxisDefinition(
            id = "z",
            type = 0,
            address = 0,
            indexCount = 1,
            sizeBits = 8,
            rowCount = 1,
            columnCount = 1,
            unit = unit,
            equation = equation,
            varId = "X",
            axisValues = emptyList(),
        )

    private fun tableDef(name: String, equation: String, unit: String = "%"): TableDefinition =
        TableDefinition(
            tableName = name,
            tableDescription = name,
            xAxis = null,
            yAxis = null,
            zAxis = axis(equation, unit),
        )

    private fun entry(
        timeSec: Double,
        rpm: Double,
        requestedMbar: Double,
        actualMbar: Double,
        wgdc: Double,
        effectiveIlimit: Double = Double.NaN,
    ) = OptimizerCalculator.WotLogEntry(
        rpm = rpm,
        requestedLoad = 150.0,
        actualLoad = 150.0,
        requestedMap = requestedMbar,
        actualMap = actualMbar,
        barometricPressure = 1000.0,
        wgdc = wgdc,
        throttleAngle = 100.0,
        intakeAirTemp = 20.0,
        timestampSec = timeSec,
        effectiveIlimitPct = effectiveIlimit,
    )

    @Test
    fun `fixed run duty in KFLDRL and KFLDRLAVS floors below target duty when nearest count would round up`() {
        val drlDef = tableDef("KFLDRL", "0.39 * X")
        val twinDef = tableDef("KFLDRLAVS", "0.36 * X")
        val base = Map3d(arrayOf(0.0, 50.0), arrayOf(2500.0, 4000.0), arrayOf(arrayOf(10.0, 50.0), arrayOf(10.0, 50.0)))
        val maps = BoostRunMaps(
            kfldrl = drlDef to base,
            kfldrlLowLift = twinDef to Map3d(base),
            kfldimxLowLift = null,
            cut = null,
            baseBoost = null,
            baseBoostFactor = null,
            cwmdapp = null,
            tvldmx = null,
        )
        val sweep = FixedDutySweep.State(0, 50, false, listOf(0), mapOf(0 to 0), 5, 10, 10, highestLogged = 0)

        // Confirm both steps would round UP past 10.0 under nearest-count rounding:
        // 10 / 0.39 = 25.641 -> 26 * 0.39 = 10.14; 10 / 0.36 = 27.778 -> 28 * 0.36 = 10.08.
        assertEquals(10.14, nearestCountStored(drlDef.zAxis, 10.0), 1e-9)
        assertEquals(10.08, nearestCountStored(twinDef.zAxis, 10.0), 1e-9)

        val plan = assertIs<FixedDutyRun.RunPlan.Write>(
            FixedDutyRun.plan(
                duty = 10,
                sweep = sweep,
                maps = maps,
                storedValue = ::nearestCountStored,
                validate = { null },
            )
        )
        assertEquals(listOf("KFLDRL", "KFLDRLAVS"), plan.batch.map { it.first.tableName })
        val drlCells = plan.batch[0].second.zAxis.flatMap { it.toList() }
        val twinCells = plan.batch[1].second.zAxis.flatMap { it.toList() }
        assertTrue(drlCells.all { it <= 10.0 + 1e-12 }, "KFLDRL must not exceed 10 %: $drlCells")
        assertTrue(twinCells.all { it <= 10.0 + 1e-12 }, "KFLDRLAVS must not exceed 10 %: $twinCells")
        assertEquals(List(4) { 25 * 0.39 }, drlCells)
        assertEquals(List(4) { 27 * 0.36 }, twinCells)
    }

    @Test
    fun `dynamic I gain where duty sat on the I-limit floors below its trimmed ceiling and never rises from neighbor smoothing`() {
        // step = 0.25, oldVal = 1.50 (count 6).
        // Row 0 (3000 RPM) and Row 2 (5000 RPM): slow load steps below I-limit -> factor 1.25.
        // Row 1 (4000 RPM): duty pinned at I-limit (55% == 55%) with post-step overshoot -> raw factor 0.92.
        // Without the windup smoothing cap, (0.6*0.92 + 0.2*1.25 + 0.2*1.25) = 1.052 > 1.0 would raise row 1 above 1.50.
        // Even capped <= 1.0, row 1 on its own (0.92 * 1.50 = 1.38 = 5.52 counts) would round UP to 6 * 0.25 = 1.50
        // under nearest-count rounding.
        val q1Def = tableDef("LDRQ1DY", "0.25 * X", unit = "%/100hPa")
        assertEquals(1.50, nearestCountStored(q1Def.zAxis, 1.50 * 0.92), 1e-9)

        val twoRowQ1 = Map3d(arrayOf(0.0), arrayOf(2500.0, 4000.0), arrayOf(arrayOf(1.50), arrayOf(1.50)))
        val pinnedOvershootPull = buildList {
            for (i in 0 until 6) {
                add(entry(i * 0.10, 4000.0, requestedMbar = 2200.0, actualMbar = 1900.0, wgdc = 55.0, effectiveIlimit = 55.0))
            }
            for (i in 6 until 10) {
                add(entry(i * 0.10, 4000.0, requestedMbar = 2200.0, actualMbar = 2320.0, wgdc = 50.0, effectiveIlimit = 55.0))
            }
        }
        val optTrim = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pinnedOvershootPull),
                kfldrq0 = null,
                kfldrq1 = twoRowQ1,
                kfldrq2 = null,
                kfldrl = null,
                kfldimx = null,
                platform = EcuPlatform.ME7,
            )
        )
        val rawTrimmed = assertNotNull(optTrim.suggestedKfldrq1).zAxis[1][0]
        assertEquals(1.38, rawTrimmed, 1e-6)
        assertTrue(nearestCountStored(q1Def.zAxis, rawTrimmed) > rawTrimmed, "Test setup must round UP under nearest-count")

        val dynamic = calculateDynamicPid(
            state = DynamicPidInputs(
                entries = listOf(PidGainEntry("LDRQ1DY", PidGainRole.DYNAMIC_I, q1Def to twoRowQ1)),
                normalizedPidMaps = emptyMap(),
                dynamicToReal = mapOf("LDRQ1DY" to 1.0),
                optimization = optTrim,
                sweepInputs = null,
                factorState = GainFactors.State.None,
                edited = emptyMap(),
                declined = emptyMap(),
                holdsOscillationRun = false,
                lastSuggested = emptyMap(),
            ),
            operatingPoints = emptyList(),
            storedValue = ::nearestCountStored,
        )
        val storedTrimmed = assertNotNull(dynamic.dynamicSuggestions["LDRQ1DY"]).zAxis[1][0]
        assertEquals(1.25, storedTrimmed, 1e-9, "Trimmed I-limit cell must floor to 5 * 0.25 = 1.25, not round up to 1.50")

        // Neighbor smoothing case: row 1 sits on the I-limit between two slow load-step rows (+25%).
        val threeRowQ1 = Map3d(
            arrayOf(0.0),
            arrayOf(3000.0, 4000.0, 5000.0),
            arrayOf(arrayOf(1.50), arrayOf(1.50), arrayOf(1.50)),
        )
        val slowLow = buildList {
            for (i in 0 until 6) {
                add(entry(i * 0.10, 3000.0, requestedMbar = 2200.0, actualMbar = 1900.0, wgdc = 45.0, effectiveIlimit = 80.0))
            }
            add(entry(0.60, 3000.0, requestedMbar = 2200.0, actualMbar = 2200.0, wgdc = 45.0, effectiveIlimit = 80.0))
        }
        val slowHigh = buildList {
            for (i in 0 until 6) {
                add(entry(i * 0.10, 5000.0, requestedMbar = 2200.0, actualMbar = 1900.0, wgdc = 45.0, effectiveIlimit = 80.0))
            }
            add(entry(0.60, 5000.0, requestedMbar = 2200.0, actualMbar = 2200.0, wgdc = 45.0, effectiveIlimit = 80.0))
        }
        val optSmoothed = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(slowLow, pinnedOvershootPull, slowHigh),
                kfldrq0 = null,
                kfldrq1 = threeRowQ1,
                kfldrq2 = null,
                kfldrl = null,
                kfldimx = null,
                platform = EcuPlatform.ME7,
            )
        )
        val smoothedMid = assertNotNull(optSmoothed.suggestedKfldrq1).zAxis[1][0]
        assertTrue(smoothedMid <= 1.50 + 1e-12, "I-limit-pinned row must never rise above oldVal (got $smoothedMid)")
    }

    @Test
    fun `dynamic I gain at the upper end of the load step allowed change floors below 1_25x when nearest count would round up`() {
        // step = 0.10, oldVal = 1.50 (count 15). Upper end of load step's allowed change = 1.50 * 1.25 = 1.875 (18.75 counts).
        // Nearest-count rounding would round UP to 19 * 0.10 = 1.90 (> 1.875). Flooring yields 18 * 0.10 = 1.80 <= 1.875.
        val q1Def = tableDef("LDRQ1DY", "0.1 * X", unit = "%/100hPa")
        val q1 = Map3d(arrayOf(0.0), arrayOf(2500.0, 3500.0), arrayOf(arrayOf(1.50), arrayOf(1.50)))
        val upperLimit = 1.50 * 1.25
        assertEquals(1.90, nearestCountStored(q1Def.zAxis, upperLimit), 1e-9)

        val slowStepPull = buildList {
            for (i in 0 until 6) {
                add(entry(i * 0.10, 3500.0, requestedMbar = 2200.0, actualMbar = 1900.0, wgdc = 45.0, effectiveIlimit = 80.0))
            }
            for (i in 6 until 9) {
                add(entry(i * 0.10, 3500.0, requestedMbar = 2200.0, actualMbar = 2200.0, wgdc = 45.0, effectiveIlimit = 80.0))
            }
        }
        val opt = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(slowStepPull),
                kfldrq0 = null,
                kfldrq1 = q1,
                kfldrq2 = null,
                kfldrl = null,
                kfldimx = null,
                platform = EcuPlatform.ME7,
            )
        )
        val rawUpper = assertNotNull(opt.suggestedKfldrq1).zAxis[1][0]
        assertEquals(upperLimit, rawUpper, 1e-6)

        val dynamic = calculateDynamicPid(
            state = DynamicPidInputs(
                entries = listOf(PidGainEntry("LDRQ1DY", PidGainRole.DYNAMIC_I, q1Def to q1)),
                normalizedPidMaps = emptyMap(),
                dynamicToReal = mapOf("LDRQ1DY" to 1.0),
                optimization = opt,
                sweepInputs = null,
                factorState = GainFactors.State.None,
                edited = emptyMap(),
                declined = emptyMap(),
                holdsOscillationRun = false,
                lastSuggested = emptyMap(),
            ),
            operatingPoints = emptyList(),
            storedValue = ::nearestCountStored,
        )
        val storedUpper = assertNotNull(dynamic.dynamicSuggestions["LDRQ1DY"]).zAxis[1][0]
        assertEquals(1.80, storedUpper, 1e-9, "Load-step upper end must floor to 1.80 <= 1.875, not round up to 1.90")
    }

    @Test
    fun `mixed map stores unlimited I cell at nearest count while flooring limited I cell at or below its limit`() {
        // step = 0.25, oldVal = 1.50 across three RPM rows (row 1 untouched so row 0 and row 2 do not smooth together):
        // - Row 0 (3000 RPM): post-step overshoot WITHOUT I-limit saturation (wgdc 45% < 80%, 35 mbar overshoot):
        //   sev = (35-30)/200 = 0.025 -> factor = 1 - (0.08 + 0.12*0.025) = 0.917 -> 1.3755 (5.502 counts -> nearest 1.50).
        // - Row 2 (4500 RPM): duty pinned at I-limit (55% == 55%) with post-step overshoot -> factor 0.92 -> 1.38 (5.52 counts).
        //   Limited to 1.38: nearest 1.50 > 1.38 -> floors to 5 * 0.25 = 1.25.
        val q1Def = tableDef("LDRQ1DY", "0.25 * X", unit = "%/100hPa")
        val q1 = Map3d(arrayOf(0.0), arrayOf(3000.0, 3750.0, 4500.0), arrayOf(arrayOf(1.50), arrayOf(1.50), arrayOf(1.50)))

        val unlimitedOvershootPull = buildList {
            for (i in 0 until 5) {
                add(entry(i * 0.05, 3000.0, requestedMbar = 2200.0, actualMbar = 2000.0, wgdc = 45.0, effectiveIlimit = 80.0))
            }
            for (i in 5 until 8) {
                add(entry(i * 0.05, 3000.0, requestedMbar = 2200.0, actualMbar = 2235.0, wgdc = 45.0, effectiveIlimit = 80.0))
            }
        }
        val limitedOvershootPull = buildList {
            for (i in 0 until 6) {
                add(entry(i * 0.10, 4500.0, requestedMbar = 2200.0, actualMbar = 1900.0, wgdc = 55.0, effectiveIlimit = 55.0))
            }
            for (i in 6 until 10) {
                add(entry(i * 0.10, 4500.0, requestedMbar = 2200.0, actualMbar = 2320.0, wgdc = 50.0, effectiveIlimit = 55.0))
            }
        }
        val opt = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(unlimitedOvershootPull, limitedOvershootPull),
                kfldrq0 = null,
                kfldrq1 = q1,
                kfldrq2 = null,
                kfldrl = null,
                kfldimx = null,
                platform = EcuPlatform.ME7,
            )
        )
        val raw = assertNotNull(opt.suggestedKfldrq1)
        // Both raw suggestions sit just above 5.5 counts (1.375), so nearest-count is 1.50 for both.
        assertEquals(1.3755, raw.zAxis[0][0], 1e-6)
        assertEquals(1.38, raw.zAxis[2][0], 1e-6)
        assertEquals(1.50, nearestCountStored(q1Def.zAxis, raw.zAxis[0][0]), 1e-9)
        assertEquals(1.50, nearestCountStored(q1Def.zAxis, raw.zAxis[2][0]), 1e-9)

        val dynamic = calculateDynamicPid(
            state = DynamicPidInputs(
                entries = listOf(PidGainEntry("LDRQ1DY", PidGainRole.DYNAMIC_I, q1Def to q1)),
                normalizedPidMaps = emptyMap(),
                dynamicToReal = mapOf("LDRQ1DY" to 1.0),
                optimization = opt,
                sweepInputs = null,
                factorState = GainFactors.State.None,
                edited = emptyMap(),
                declined = emptyMap(),
                holdsOscillationRun = false,
                lastSuggested = emptyMap(),
            ),
            operatingPoints = emptyList(),
            storedValue = ::nearestCountStored,
        )
        val stored = assertNotNull(dynamic.dynamicSuggestions["LDRQ1DY"])
        assertEquals(1.50, stored.zAxis[0][0], 1e-9, "Unlimited overshoot cell must store at nearest count (1.50)")
        assertEquals(1.25, stored.zAxis[2][0], 1e-9, "I-limit-pinned cell must floor at or below its limit (1.25)")
    }
}
