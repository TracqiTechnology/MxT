package domain.model.logplotter

import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import ui.components.decimateMinMax
import ui.components.interpolateTraceAtX
import java.io.File
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogPlotterAndVirtualDynoTest {

    @Test
    fun `tire size parser handles metric, inch, mm, and rejects garbage`() {
        // 225/45R17 = 17*25.4 + 2*225*0.45 = 431.8 + 202.5 = 634.3 mm
        assertEquals(634.3, VehicleDynoProfile.parseTireDiameterMm("225/45R17")!!, 0.05)
        // 235/35R19 = 19*25.4 + 2*235*0.35 = 482.6 + 164.5 = 647.1 mm
        assertEquals(647.1, VehicleDynoProfile.parseTireDiameterMm("235/35R19")!!, 0.05)
        assertEquals(647.1, VehicleDynoProfile.parseTireDiameterMm("235/35-19")!!, 0.05)
        assertEquals(635.0, VehicleDynoProfile.parseTireDiameterMm("25.0 in")!!, 0.05)
        assertEquals(640.0, VehicleDynoProfile.parseTireDiameterMm("640 mm")!!, 0.05)
        assertNull(VehicleDynoProfile.parseTireDiameterMm("not-a-tire"))
        assertNull(VehicleDynoProfile.parseTireDiameterMm(""))
    }

    @Test
    fun `localQuadraticSmoothAndDerivative recovers exact derivative on uneven jittery timestamps`() {
        // y(t) = 3.5*t^2 + 12.0*t + 5.0  =>  dy/dt = 7.0*t + 12.0
        val n = 40
        val t = DoubleArray(n)
        var acc = 0.0
        for (i in 0 until n) {
            t[i] = acc
            // Deliberately uneven intervals (0.04s .. 0.09s) mimicking ME7Logger jitter
            acc += 0.04 + ((i * 7) % 5) * 0.012
        }
        val y = DoubleArray(n) { i -> 3.5 * t[i] * t[i] + 12.0 * t[i] + 5.0 }

        val (smooth, deriv) = VirtualDynoCalculator.localQuadraticSmoothAndDerivative(t, y, halfWindow = 3)
        for (i in 3 until n - 3) {
            val expectedY = 3.5 * t[i] * t[i] + 12.0 * t[i] + 5.0
            val expectedD = 7.0 * t[i] + 12.0
            assertEquals(expectedY, smooth[i], 1e-6, "Smoothed value drifted at idx=$i")
            assertEquals(expectedD, deriv[i], 1e-5, "Derivative drifted at idx=$i")
        }
    }

    @Test
    fun `VirtualDyno recovers exact analytical 400 WHP and crosses HP and lb-ft at 5252 RPM`(@TempDir tempDir: Path) {
        val profile = VehicleDynoProfile.B5_S4.copy(
            ambientTempC = 25.0,
            baroMbar = 1000.0,
            useLoggedAtmosphere = false,
            correctionStandard = DynoCorrectionStandard.UNCORRECTED,
            speedSource = DynoSpeedSource.RPM_AND_GEARING,
            smoothingLevel = 2,
            roadGradePct = 0.0,
        )
        val gear = 3
        val ratio = profile.totalRatioForGear(gear)!!
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val totalMass = profile.totalMassKg
        val effMass = totalMass * profile.rotatingInertiaFactor
        val airDensity = (profile.baroMbar * 100.0) / (287.058 * (profile.ambientTempC + 273.15))
        val aeroK = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollF = profile.rollingResistanceCrr * totalMass * 9.80665

        // Integrate constant 400.0 WHP road-load ODE forward at 20 Hz from 2500 RPM to 7000 RPM
        val targetWhp = 400.0
        val targetWatts = targetWhp * 745.699872
        val dt = 0.05
        var v = (2500.0 / (60.0 * ratio)) * circM
        val csv = File(tempDir.toFile(), "analytical_400whp.csv")
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,pus_w,gangi,zwout,dwkrz_1,lamsoni_w,lamsbg_w,mshfm_w")
        sb.appendLine("sec,rpm,%,mbar,mbar,mbar,gear,deg,deg,lambda,lambda,g/s")
        var t = 0.0
        for (step in 0 until 220) {
            val rpm = (v / circM) * 60.0 * ratio
            if (rpm > 7000.0) break
            sb.appendLine(
                String.format(
                    java.util.Locale.ROOT,
                    "%.3f,%.1f,99.6,2450.0,2450.0,1000.0,3,14.0,0.0,0.82,0.82,360.0",
                    t, rpm
                )
            )
            // RK4 step for exact ODE velocity progression
            fun accel(vel: Double): Double {
                val fWheel = targetWatts / vel.coerceAtLeast(1.0)
                return (fWheel - aeroK * vel * vel - rollF) / effMass
            }
            val k1 = accel(v)
            val k2 = accel(v + 0.5 * dt * k1)
            val k3 = accel(v + 0.5 * dt * k2)
            val k4 = accel(v + dt * k3)
            v += (dt / 6.0) * (k1 + 2.0 * k2 + 2.0 * k3 + k4)
            t += dt
        }
        csv.writeText(sb.toString())

        val table = UniversalLogLoader.load(csv, id = "analytical", label = "400 WHP ODE")
        val pulls = VirtualDynoCalculator.segmentAndAnalyzePulls(table, profile)
        assertEquals(1, pulls.size, "Expected 1 WOT pull")
        val pull = pulls.single()

        // Interior samples must match 400.0 WHP within 1.5%
        val dyno = pull.dyno
        val interiorWhp = (4 until dyno.whp.size - 4).map { dyno.whp[it] }
        val medianWhp = interiorWhp.sorted()[interiorWhp.size / 2]
        assertTrue(abs(medianWhp - targetWhp) < 4.0, "Expected ~400 WHP, got $medianWhp")
        assertTrue(abs(dyno.peakWhp - targetWhp) < 6.0, "Expected peak ~400 WHP, got ${dyno.peakWhp}")

        // Verify exact 5252 RPM crossing: WHP == WTQ (lb-ft) at 5252 RPM!
        val hpAt5252 = VirtualDynoCalculator.interpolateAt(dyno.rpm, dyno.whp, 5252.0)!!
        val tqAt5252 = VirtualDynoCalculator.interpolateAt(dyno.rpm, dyno.wtqLbFt, 5252.0)!!
        assertEquals(hpAt5252, tqAt5252, 0.25, "WHP and WTQ (lb-ft) must cross at 5252 RPM")

        // Verify FATS (4200 -> 6500 RPM) and 3k-6k RPM timers are finite and reasonable
        assertNotNull(pull.metrics.fatsSec)
        assertTrue(pull.metrics.fatsSec!! in 1.5..6.0, "Unexpected FATS time: ${pull.metrics.fatsSec}")
        assertNotNull(pull.metrics.rpm3kTo6kSec)
    }

    @Test
    fun `atmospheric correction factors behave physically for SAE J1349, STD J607, and Uncorrected`() {
        assertEquals(1.0, VirtualDynoCalculator.atmosphericCorrectionFactor(DynoCorrectionStandard.UNCORRECTED, 830.0, 40.0))
        val stdDaySae = VirtualDynoCalculator.atmosphericCorrectionFactor(DynoCorrectionStandard.SAE_J1349, 1000.0, 25.0)
        assertTrue(stdDaySae in 0.98..1.02, "SAE J1349 near standard day should be ~1.00, got $stdDaySae")
        val hotAltitudeSae = VirtualDynoCalculator.atmosphericCorrectionFactor(DynoCorrectionStandard.SAE_J1349, 840.0, 35.0)
        assertTrue(hotAltitudeSae > 1.15, "Hot high altitude should correct upward (>1.15), got $hotAltitudeSae")
        val coldSeaLevelStd = VirtualDynoCalculator.atmosphericCorrectionFactor(DynoCorrectionStandard.STD_J607, 1030.0, 0.0)
        assertTrue(coldSeaLevelStd < 0.99, "Cold high pressure should correct downward (<0.99), got $coldSeaLevelStd")
    }

    @Test
    fun `segments multiple pulls across gears, filters by gear, compares deltas, and exports CSV`(@TempDir tempDir: Path) {
        val profile = VehicleDynoProfile.B5_S4.copy(
            correctionStandard = DynoCorrectionStandard.UNCORRECTED,
            smoothingLevel = 2,
        )
        fun writePullCsv(name: String, whpTarget: Double, gear: Int, includeSecondGearPull: Boolean): File {
            val f = File(tempDir.toFile(), name)
            val sb = StringBuilder()
            sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,pus_w,gangi,zwout,dwkrz_1,lamsoni_w")
            sb.appendLine("sec,rpm,%,mbar,mbar,gear,deg,deg,lambda")
            var t = 0.0
            fun emitPull(g: Int, targetHp: Double) {
                val ratio = profile.totalRatioForGear(g)!!
                val circM = PI * (profile.tireDiameterMm / 1000.0)
                val effMass = profile.totalMassKg * profile.rotatingInertiaFactor
                val watts = targetHp * 745.699872
                var v = (2600.0 / (60.0 * ratio)) * circM
                for (step in 0 until 120) {
                    val rpm = (v / circM) * 60.0 * ratio
                    if (rpm > 6800.0) break
                    sb.appendLine(String.format(java.util.Locale.ROOT, "%.3f,%.1f,99.5,2400.0,1000.0,%d,13.5,-1.5,0.81", t, rpm, g))
                    val a = (watts / v.coerceAtLeast(1.0)) / effMass
                    v += a * 0.05
                    t += 0.05
                }
                // Lift-off cooldown gap
                repeat(10) {
                    sb.appendLine(String.format(java.util.Locale.ROOT, "%.3f,3000.0,8.0,600.0,1000.0,%d,22.0,0.0,1.00", t, g))
                    t += 0.05
                }
            }
            if (includeSecondGearPull) emitPull(2, whpTarget)
            emitPull(gear, whpTarget)
            f.writeText(sb.toString())
            return f
        }

        val baseFile = writePullCsv("r1_base.csv", 350.0, gear = 3, includeSecondGearPull = true)
        val tunedFile = writePullCsv("r2_tuned.csv", 420.0, gear = 3, includeSecondGearPull = false)

        val baseTable = UniversalLogLoader.load(baseFile, id = "R1/base", label = "Rev. 1 · base", revision = 1)
        val tunedTable = UniversalLogLoader.load(tunedFile, id = "R2/tuned", label = "Rev. 2 · tuned", revision = 2)

        // Base file has 2 pulls (G2 + G3); gear filter = 3 keeps only G3
        val allBasePulls = VirtualDynoCalculator.segmentAndAnalyzePulls(baseTable, profile)
        assertEquals(2, allBasePulls.size)
        val g3BasePulls = VirtualDynoCalculator.segmentAndAnalyzePulls(baseTable, profile, PullFilterConfig(gearFilter = 3))
        assertEquals(1, g3BasePulls.size)
        assertEquals(3, g3BasePulls.single().gear)

        val g3TunedPulls = VirtualDynoCalculator.segmentAndAnalyzePulls(tunedTable, profile, PullFilterConfig(gearFilter = 3))
        assertEquals(1, g3TunedPulls.size)

        val delta = VirtualDynoCalculator.comparePulls(g3BasePulls.single(), g3TunedPulls.single())!!
        assertTrue(delta.peakWhpDelta > 45.0, "Tuned pull should show strong positive WHP gain, got ${delta.peakWhpDelta}")
        assertTrue(delta.fatsDeltaSec != null && delta.fatsDeltaSec!! < -0.2, "Tuned pull should have faster FATS, got ${delta.fatsDeltaSec}")

        // CSV summary export
        val csvOut = VirtualDynoCalculator.formatPullsSummaryCsv(listOf(g3BasePulls.single(), g3TunedPulls.single()), PlotterUnits.IMPERIAL)
        assertTrue(csvOut.contains("Peak_WHP"))
        assertTrue(csvOut.contains("Rev. 1 · P1 (G3)"))
        assertTrue(csvOut.contains("Rev. 2 · P1 (G3)"))
    }

    @Test
    fun `UniversalLogLoader loads real ME7Logger fixture and European semicolon decimal-comma CSV`(@TempDir tempDir: Path) {
        val realMe7 = File("example/me7/logs/me7/log_typical_20190105_094614.csv")
        assertTrue(realMe7.isFile, "Expected bundled ME7 fixture log")
        val table = UniversalLogLoader.load(realMe7, id = "R0/typical", label = "Rev. 0 · typical", revision = 0)
        assertTrue(table.rowCount > 1000, "Expected >1000 rows in real ME7 log, got ${table.rowCount}")
        assertNotNull(table.canonical(CanonicalSignal.RPM))
        assertNotNull(table.canonical(CanonicalSignal.THROTTLE_PCT))
        assertNotNull(table.channel(DerivedChannelIds.REL_BOOST_PSI))
        assertNotNull(table.channel(DerivedChannelIds.MAX_KNOCK_DEG))
        assertNotNull(table.channel(DerivedChannelIds.AIRFLOW_HP))

        val pulls = VirtualDynoCalculator.segmentAndAnalyzePulls(table, VehicleDynoProfile.B5_S4)
        assertTrue(pulls.isNotEmpty(), "Expected real WOT pull(s) detected in bundled ME7 log")
        assertTrue(pulls.any { it.dyno.peakWhp in 150.0..950.0 }, "Expected realistic WHP range, got ${pulls.map { it.dyno.peakWhp }}")

        // European semicolon + decimal-comma CSV (e.g. Swedish Excel / ME7 export)
        val euroCsv = File(tempDir.toFile(), "euro_log.csv")
        euroCsv.writeText(
            "TimeStamp;nmot;wdkba;pvdks_w;pus_w;tans\r\n" +
                "sec;rpm;%;mbar;mbar;°C\r\n" +
                "0,00;2500,5;99,2;2150,4;1000,0;32,5\r\n" +
                "0,10;2750,0;99,6;2250,8;1000,0;33,0\r\n",
            Charsets.ISO_8859_1,
        )
        val euroTable = UniversalLogLoader.load(euroCsv, id = "euro", label = "euro")
        assertEquals(2, euroTable.rowCount)
        assertEquals(2500.5, euroTable.canonical(CanonicalSignal.RPM)!!.values[0], 1e-6)
        assertEquals(32.5, euroTable.channel(DerivedChannelIds.IAT_C)!!.values[0], 1e-6)
    }

    @Test
    fun `decimateMinMax preserves sharp spike and interpolateTraceAtX interpolates accurately`() {
        val pts = (0 until 20_000).map { i ->
            val y = if (i == 12_345) 999.0 else if (i == 7_777) -42.0 else 10.0
            i.toDouble() to y
        }
        val decimated = decimateMinMax(pts, maxBuckets = 400)
        assertTrue(decimated.size <= 802)
        assertEquals(999.0, decimated.maxOf { it.second }, 1e-9, "Decimation must preserve peak spike")
        assertEquals(-42.0, decimated.minOf { it.second }, 1e-9, "Decimation must preserve trough")

        val line = listOf(1000.0 to 100.0, 2000.0 to 200.0, 3000.0 to 400.0)
        assertEquals(150.0, interpolateTraceAtX(line, 1500.0)!!, 1e-6)
        assertEquals(300.0, interpolateTraceAtX(line, 2500.0)!!, 1e-6)
    }

    @Test
    fun `individual gear ratios and final drive ratios compute exact overall ratios including dual-FD DQ500`() {
        val s4 = VehicleDynoProfile.B5_S4
        assertEquals(1.231 * 4.111, s4.totalRatioForGear(3)!!, 1e-6)
        assertEquals(4.111, s4.finalDriveForGear(3), 1e-6)

        val tallFd = s4.copy(finalDriveRatio = 3.889)
        assertEquals(1.231 * 3.889, tallFd.totalRatioForGear(3)!!, 1e-6)

        val customG3 = s4.copy(gearRatios = s4.gearRatios + (3 to 1.320))
        assertEquals(1.320 * 4.111, customG3.totalRatioForGear(3)!!, 1e-6)

        // RS3 8V DQ500 dual final drive: FD1=4.769 for gears 1,4,5; FD2=3.444 for gears 2,3,6,7
        val rs3 = VehicleDynoProfile.RS3_8V
        assertEquals(4.769, rs3.finalDriveForGear(1), 1e-6)
        assertEquals(4.769, rs3.finalDriveForGear(4), 1e-6)
        assertEquals(3.444, rs3.finalDriveForGear(2), 1e-6)
        assertEquals(3.444, rs3.finalDriveForGear(3), 1e-6)
        assertEquals(rs3.gearRatios[3]!! * 3.444, rs3.totalRatioForGear(3)!!, 1e-6)
        assertEquals(rs3.gearRatios[4]!! * 4.769, rs3.totalRatioForGear(4)!!, 1e-6)
    }

    @Test
    fun `SAE J1349 gating applies only when log carries baro data unless manual fallback is enabled`(@TempDir tempDir: Path) {
        val baseProfile = VehicleDynoProfile.B5_S4.copy(
            correctionStandard = DynoCorrectionStandard.SAE_J1349,
            requireLoggedDataForSae = true,
            useLoggedAtmosphere = true,
            speedSource = DynoSpeedSource.RPM_AND_GEARING,
            smoothingLevel = 2,
            drivetrainLossPct = 20.0,
        )

        val withBaroCsv = writeAnalyticalPullCsv(
            dir = tempDir.toFile(),
            fileName = "altitude_with_baro.csv",
            profile = baseProfile,
            targetWhp = 400.0,
            baroMbar = 835.0,
            ambientTempC = 32.0,
            includeAtmosphereColumns = true,
        )
        val noBaroCsv = writeAnalyticalPullCsv(
            dir = tempDir.toFile(),
            fileName = "missing_baro.csv",
            profile = baseProfile,
            targetWhp = 400.0,
            baroMbar = baseProfile.baroMbar,
            ambientTempC = baseProfile.ambientTempC,
            includeAtmosphereColumns = false,
        )

        val withBaroTable = UniversalLogLoader.load(withBaroCsv, id = "with_baro", label = "Altitude Baro")
        val withBaroPull = VirtualDynoCalculator.segmentAndAnalyzePulls(withBaroTable, baseProfile).single()
        assertEquals(SaeDataAvailability.LOGGED_BARO_AND_AMBIENT, withBaroPull.dyno.saeAvailability)
        assertTrue(withBaroPull.dyno.correctionApplied, "SAE should apply when log has valid baro + ambient")
        assertTrue(withBaroPull.dyno.correctionFactor > 1.18, "Expected altitude SAE CF > 1.18, got ${withBaroPull.dyno.correctionFactor}")
        assertTrue(withBaroPull.dyno.peakWhp > 460.0, "Expected SAE-corrected WHP > 460, got ${withBaroPull.dyno.peakWhp}")

        // Verify Wheel <-> Crank conversion with 20% drivetrain loss (crank = wheel / 0.80)
        assertEquals(withBaroPull.dyno.peakWhp / 0.80, withBaroPull.dyno.peakCrankHp, 0.2)
        assertEquals(withBaroPull.dyno.peakWtqLbFt / 0.80, withBaroPull.dyno.peakCrankTqLbFt, 0.2)

        // When log lacks baro & requireLoggedDataForSae = true, SAE must NOT be applied
        val noBaroTable = UniversalLogLoader.load(noBaroCsv, id = "no_baro", label = "No Baro")
        val gatedPull = VirtualDynoCalculator.segmentAndAnalyzePulls(noBaroTable, baseProfile).single()
        assertEquals(SaeDataAvailability.MISSING_LOG_DATA, gatedPull.dyno.saeAvailability)
        assertFalse(gatedPull.dyno.correctionApplied, "SAE must be skipped when baro is absent and gating is enabled")
        assertEquals(1.0, gatedPull.dyno.correctionFactor, 1e-6)
        assertTrue(abs(gatedPull.dyno.peakWhp - 400.0) < 8.0, "Uncorrected fallback should remain ~400 WHP, got ${gatedPull.dyno.peakWhp}")

        // When user explicitly disables gating (manual fallback), SAE applies using profile baro/ambient
        val manualProfile = baseProfile.copy(requireLoggedDataForSae = false, baroMbar = 850.0, ambientTempC = 30.0)
        val manualPull = VirtualDynoCalculator.segmentAndAnalyzePulls(noBaroTable, manualProfile).single()
        assertTrue(manualPull.dyno.correctionApplied, "Manual SAE fallback should apply when gating is disabled")
        assertTrue(manualPull.dyno.correctionFactor > 1.15, "Manual fallback CF should be > 1.15, got ${manualPull.dyno.correctionFactor}")
    }

    @Test
    fun `arbitrary custom ET speed and RPM ranges work in single gear and across a WOT gear shift`(@TempDir tempDir: Path) {
        val profile = VehicleDynoProfile.B5_S4.copy(
            correctionStandard = DynoCorrectionStandard.UNCORRECTED,
            speedSource = DynoSpeedSource.LOGGED_SPEED,
            smoothingLevel = 2,
        )
        val customRanges = listOf(
            EtRangeSpec.FATS,
            EtRangeSpec.MPH_60_90,
            EtRangeSpec.MPH_60_130,
            EtRangeSpec.create(EtRangeKind.SPEED_MPH, 50.0, 110.0),
            EtRangeSpec.create(EtRangeKind.SPEED_KMH, 80.0, 160.0),
            EtRangeSpec.create(EtRangeKind.RPM, 3500.0, 6500.0),
        )

        // Build a continuous 3rd -> brief shift -> 4th gear WOT acceleration log covering 40 -> 138 mph!
        val shiftCsv = File(tempDir.toFile(), "multi_gear_60_130.csv")
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,pus_w,gangi,vfil_w")
        sb.appendLine("sec,rpm,%,mbar,mbar,mbar,gear,km/h")
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val r3 = profile.totalRatioForGear(3)!!
        val r4 = profile.totalRatioForGear(4)!!
        var t = 0.0
        var vKmh = 72.0 // ~45 mph
        // 3rd gear acceleration: 72 -> 162 km/h (~101 mph) at constant 18 km/h/s
        while (vKmh <= 162.0) {
            val vMs = vKmh / 3.6
            val rpm = (vMs / circM) * 60.0 * r3
            sb.appendLine(String.format(java.util.Locale.ROOT, "%.3f,%.1f,99.5,2450.0,2450.0,1000.0,3,%.2f", t, rpm, vKmh))
            vKmh += 18.0 * 0.05
            t += 0.05
        }
        // Brief 0.25s gear shift lift (throttle drops, speed stays flat)
        repeat(5) {
            val vMs = vKmh / 3.6
            val rpm = (vMs / circM) * 60.0 * r4
            sb.appendLine(String.format(java.util.Locale.ROOT, "%.3f,%.1f,12.0,900.0,900.0,1000.0,4,%.2f", t, rpm, vKmh))
            t += 0.05
        }
        // 4th gear acceleration: 162 -> 225 km/h (~140 mph) at 12 km/h/s
        while (vKmh <= 225.0) {
            val vMs = vKmh / 3.6
            val rpm = (vMs / circM) * 60.0 * r4
            sb.appendLine(String.format(java.util.Locale.ROOT, "%.3f,%.1f,99.5,2450.0,2450.0,1000.0,4,%.2f", t, rpm, vKmh))
            vKmh += 12.0 * 0.05
            t += 0.05
        }
        shiftCsv.writeText(sb.toString())

        val table = UniversalLogLoader.load(shiftCsv, id = "shift", label = "Multi-gear")
        val pulls = VirtualDynoCalculator.segmentAndAnalyzePulls(table, profile, PullFilterConfig(), customRanges)
        assertTrue(pulls.isNotEmpty(), "Expected segmented pulls from multi-gear log")
        val g3Pull = pulls.first { it.gear == 3 }

        // 60 -> 90 mph = 30 mph = 48.2803 km/h at 18 km/h/s => exact ET = 2.682 s
        val et60to90 = g3Pull.metrics.customEtsSec[EtRangeSpec.MPH_60_90.id]
        assertNotNull(et60to90, "Expected 60–90 mph ET to be calculated")
        assertEquals(48.2803 / 18.0, et60to90, 0.08, "60–90 mph ET mismatch")

        // 80 -> 160 km/h = 80 km/h at 18 km/h/s => exact ET = 4.444 s
        val et80to160 = g3Pull.metrics.customEtsSec["speed_kmh_80_160"]
        assertNotNull(et80to160, "Expected 80–160 km/h ET to be calculated")
        assertEquals(80.0 / 18.0, et80to160, 0.08, "80–160 km/h ET mismatch")

        // 60 -> 130 mph spans 3rd gear + 0.25s shift + 4th gear via multi-gear VSS continuation!
        val et60to130 = g3Pull.metrics.customEtsSec[EtRangeSpec.MPH_60_130.id]
        assertNotNull(et60to130, "Expected 60–130 mph ET to continue seamlessly across 3->4 shift")
        assertTrue(et60to130 in 6.5..9.0, "Expected realistic multi-gear 60–130 mph ET (~7.8s), got $et60to130")

        // 50 -> 110 mph also spans the shift
        val et50to110 = g3Pull.metrics.customEtsSec["speed_mph_50_110"]
        assertNotNull(et50to110, "Expected custom 50–110 mph ET across shift")
        assertTrue(et50to110 > et60to90 && et50to110 < et60to130)

        // Custom RPM range 3500-6500 RPM
        assertNotNull(g3Pull.metrics.customEtsSec["rpm_3500_6500"], "Expected 3500–6500 RPM ET")
    }

    @Test
    fun `AggregateSetAnalyzer compares multi-log 2_7T vs 2_8T folders with mean bands, custom ETs, Welch p-value, and SAE toggle`(@TempDir tempDir: Path) {
        val dir27t = File(tempDir.toFile(), "2_7t_logs").apply { mkdirs() }
        val dir28t = File(tempDir.toFile(), "2_8t_logs").apply { mkdirs() }
        // Hidden file and logs.json must be ignored by folder scanner
        File(dir27t, ".DS_Store.csv").writeText("ignored")
        File(dir27t, "logs.json").writeText("{}")

        val baseProfile = VehicleDynoProfile.B5_S4.copy(
            correctionStandard = DynoCorrectionStandard.UNCORRECTED,
            requireLoggedDataForSae = true,
            useLoggedAtmosphere = true,
            speedSource = DynoSpeedSource.RPM_AND_GEARING,
            smoothingLevel = 2,
            drivetrainLossPct = 20.0,
        )

        // 6 logs for 2.7T (~410..430 WHP @ sea level 1010 mbar, 20°C)
        val hp27t = listOf(410.0, 415.0, 420.0, 422.0, 425.0, 428.0)
        hp27t.forEachIndexed { i, hp ->
            writeAnalyticalPullCsv(dir27t, "log_27t_$i.csv", baseProfile, hp, baroMbar = 1010.0, ambientTempC = 20.0, includeAtmosphereColumns = true)
        }

        // 6 logs for 2.8T (~480..505 WHP @ high altitude 845 mbar, 30°C — already faster uncorrected, even higher with SAE!)
        val hp28t = listOf(480.0, 486.0, 490.0, 494.0, 498.0, 504.0)
        hp28t.forEachIndexed { i, hp ->
            writeAnalyticalPullCsv(dir28t, "log_28t_$i.csv", baseProfile, hp, baroMbar = 845.0, ambientTempC = 30.0, includeAtmosphereColumns = true)
        }

        val scanned27t = AggregateSetAnalyzer.scanLogFilesInFolder(dir27t)
        val scanned28t = AggregateSetAnalyzer.scanLogFilesInFolder(dir28t)
        assertEquals(6, scanned27t.size, "Scanner should find all 6 2.7T logs and skip hidden/logs.json")
        assertEquals(6, scanned28t.size)

        val tables27t = scanned27t.map { UniversalLogLoader.load(it, it.name, it.name) }
        val tables28t = scanned28t.map { UniversalLogLoader.load(it, it.name, it.name) }
        val etRanges = listOf(EtRangeSpec.FATS, EtRangeSpec.MPH_60_90)

        // 1. Uncorrected comparison
        val agg27tUnc = AggregateSetAnalyzer.aggregateCohort("27t", "2.7T Engine", 0, tables27t, baseProfile, PullFilterConfig(), etRanges)
        val agg28tUnc = AggregateSetAnalyzer.aggregateCohort("28t", "2.8T Engine", 1, tables28t, baseProfile, PullFilterConfig(), etRanges)

        assertEquals(6, agg27tUnc.logCount)
        assertEquals(6, agg27tUnc.pullCount)
        assertEquals(0, agg27tUnc.saeAppliedCount)
        assertTrue(agg27tUnc.rpmBins.size > 30, "Expected dense 50-RPM binned mean curve")
        val unc27PeakWhp = assertNotNull(agg27tUnc.peakWhp)
        val unc28PeakWhp = assertNotNull(agg28tUnc.peakWhp)
        assertTrue(unc27PeakWhp.mean in 412.0..428.0, "Unexpected 2.7T mean WHP: ${unc27PeakWhp.mean}")
        assertTrue(unc28PeakWhp.mean in 482.0..504.0, "Unexpected 2.8T mean WHP: ${unc28PeakWhp.mean}")
        assertTrue(unc27PeakWhp.stdDev > 2.0, "Expected non-zero pull-to-pull stdDev across 6 logs")

        val deltaUnc = AggregateSetAnalyzer.compareCohorts(agg27tUnc, agg28tUnc, etRanges)
        assertTrue(deltaUnc.peakWhpMeanDelta!! > 60.0, "Expected >60 WHP mean gain, got ${deltaUnc.peakWhpMeanDelta}")
        assertTrue(deltaUnc.whpWelchPValue!! < 0.001, "Expected highly significant Welch p < 0.001, got ${deltaUnc.whpWelchPValue}")
        val etDelta = deltaUnc.etDeltas[EtRangeSpec.MPH_60_90.id]
        assertNotNull(etDelta, "Expected 60–90 mph ET comparison")
        assertTrue(etDelta.deltaSec < -0.25, "2.8T must be faster 60–90 mph (negative delta), got ${etDelta.deltaSec}")
        assertTrue(etDelta.welchPValue!! < 0.001, "Expected significant 60–90 mph ET p < 0.001, got ${etDelta.welchPValue}")

        // 2. Live toggle to SAE J1349 (2.8T logged at 845 mbar altitude jumps significantly vs sea-level 2.7T)
        val saeProfile = baseProfile.copy(correctionStandard = DynoCorrectionStandard.SAE_J1349)
        val agg27tSae = AggregateSetAnalyzer.aggregateCohort("27t", "2.7T Engine", 0, tables27t, saeProfile, PullFilterConfig(), etRanges)
        val agg28tSae = AggregateSetAnalyzer.aggregateCohort("28t", "2.8T Engine", 1, tables28t, saeProfile, PullFilterConfig(), etRanges)

        assertEquals(6, agg27tSae.saeAppliedCount)
        assertEquals(6, agg28tSae.saeAppliedCount)
        assertTrue(agg28tSae.peakWhp!!.mean > unc28PeakWhp.mean + 70.0, "SAE J1349 at 845 mbar / 30°C must lift 2.8T mean WHP substantially")
        assertTrue(abs(agg27tSae.peakWhp!!.mean - unc27PeakWhp.mean) < 20.0, "Sea-level 2.7T SAE correction should stay close to uncorrected")

        // 3. Aggregate CSV export
        val aggCsv = AggregateSetAnalyzer.formatAggregateCsv(listOf(agg27tSae, agg28tSae), etRanges, PlotterUnits.IMPERIAL)
        assertTrue(aggCsv.contains("2.7T Engine"))
        assertTrue(aggCsv.contains("2.8T Engine"))
        assertTrue(aggCsv.contains("Mean_WHP"))
        assertTrue(aggCsv.contains("Mean_Crank_HP"))
        assertTrue(aggCsv.contains("ET_60_90_mph_Mean_s"))
    }

    @Test
    fun `UniversalLogLoader does not double-scale 5120-hack logs already scaled to physical mbar by ecu definition`(@TempDir tempDir: Path) {
        // Case 1: .ecu already scaled 5120 pressures to physical mbar (pus_w ≈ 1001, pvdks_w ≈ 3655, plsol ≈ 3640)
        val preScaledCsv = File(tempDir.toFile(), "5120_prescaled_ecu.csv").apply {
            writeText(
                """
                TimeStamp,nmot,wdkba,pus_w,pvdks_w,plsol
                sec,rpm,%,mbar,mbar,mbar
                0.00,4500,99.6,1001.0,3655.0,3640.0
                0.05,4600,99.6,1001.0,3655.0,3640.0
                """.trimIndent() + "\n"
            )
        }
        val preScaled = UniversalLogLoader.load(preScaledCsv, hack5120 = true)
        val actMbar1 = preScaled.channel(DerivedChannelIds.REL_BOOST_MBAR)!!.values[0]
        val reqMbar1 = preScaled.channel(DerivedChannelIds.REQ_BOOST_MBAR)!!.values[0]
        val actPsi1 = preScaled.channel(DerivedChannelIds.REL_BOOST_PSI)!!.values[0]
        assertEquals(2654.0, actMbar1, 1.0, "Pre-scaled 5120 log must NOT be doubled (got $actMbar1 mbar)")
        assertEquals(2639.0, reqMbar1, 1.0, "Pre-scaled 5120 requested boost must NOT be doubled")
        assertEquals(2654.0 * VehicleDynoProfile.MBAR_TO_PSI, actPsi1, 0.1)

        // Case 2: Raw halved 5120 log (pus_w ≈ 500.5, pvdks_w ≈ 1827.5, plsol ≈ 1820.0) — works with hack5120=true AND false
        val halvedCsv = File(tempDir.toFile(), "5120_halved_raw.csv").apply {
            writeText(
                """
                TimeStamp,nmot,wdkba,pus_w,pvdks_w,plsol
                sec,rpm,%,mbar,mbar,mbar
                0.00,4500,99.6,500.5,1827.5,1820.0
                0.05,4600,99.6,500.5,1827.5,1820.0
                """.trimIndent() + "\n"
            )
        }
        for (flag in listOf(true, false)) {
            val halved = UniversalLogLoader.load(halvedCsv, hack5120 = flag)
            val actMbar2 = halved.channel(DerivedChannelIds.REL_BOOST_MBAR)!!.values[0]
            val reqMbar2 = halved.channel(DerivedChannelIds.REQ_BOOST_MBAR)!!.values[0]
            assertEquals(2654.0, actMbar2, 1.0, "Raw halved 5120 log (hack5120=$flag) should scale ×2")
            assertEquals(2639.0, reqMbar2, 1.0, "Raw halved 5120 req boost (hack5120=$flag) should scale ×2")
        }

        // Case 3: No pus_w column with hack5120=true — halved pvdks_w<=2560 scales ×2, physical pvdks_w>2560 stays ×1
        val noBaroPhysicalCsv = File(tempDir.toFile(), "5120_nobaro_phys.csv").apply {
            writeText(
                """
                TimeStamp,nmot,wdkba,pvdks_w,plsol
                sec,rpm,%,mbar,mbar
                0.00,4500,99.6,3655.0,3640.0
                """.trimIndent() + "\n"
            )
        }
        val noBaroPhys = UniversalLogLoader.load(noBaroPhysicalCsv, hack5120 = true)
        assertEquals(3655.0 - 1013.25, noBaroPhys.channel(DerivedChannelIds.REL_BOOST_MBAR)!!.values[0], 1.0)

        val noBaroHalvedCsv = File(tempDir.toFile(), "5120_nobaro_halved.csv").apply {
            writeText(
                """
                TimeStamp,nmot,wdkba,pvdks_w,plsol
                sec,rpm,%,mbar,mbar
                0.00,4500,99.6,1827.5,1820.0
                """.trimIndent() + "\n"
            )
        }
        val noBaroHalved = UniversalLogLoader.load(noBaroHalvedCsv, hack5120 = true)
        assertEquals(3655.0 - 1013.25, noBaroHalved.channel(DerivedChannelIds.REL_BOOST_MBAR)!!.values[0], 1.0)
    }

    @Test
    fun `LogChannelCatalog exposes ALL logged parameters categorized and ranked without truncation on ME7 logs`() {
        val me7File = File("example/me7/logs/me7/log_typical_20190105_094614.csv")
        assertTrue(me7File.isFile, "Missing ME7 log fixture")

        // 1. ME7Logger (70 raw cols): EVERY raw numeric column must appear in catalog with sensible categories
        val me7Table = UniversalLogLoader.load(me7File, "me7", "ME7")
        val me7RawIds = me7Table.channels.filterNot { it.isDerived }.map { it.id }.toSet()
        val me7Catalog = LogChannelCatalog.buildCatalog(listOf(me7Table), PlotterUnits.IMPERIAL, includeDyno = true)
        val me7CatIds = me7Catalog.map { it.id }.toSet()
        assertTrue(me7RawIds.all { it in me7CatIds }, "Every raw ME7 logged column must be in catalog")
        assertTrue(DerivedChannelIds.DYNO_WHP in me7CatIds, "Virtual Dyno WHP must be selectable")

        val byId = me7Catalog.associateBy { it.id }
        assertEquals(LogChannelCategory.BOOST_PRESSURE, byId["pvdks_w"]?.category)
        assertEquals(LogChannelCategory.BOOST_PRESSURE, byId["ldtvm"]?.category)
        assertEquals(LogChannelCategory.LOAD_AIRFLOW, byId["mshfm_w"]?.category)
        assertEquals(LogChannelCategory.LOAD_AIRFLOW, byId["rl_w"]?.category)
        assertEquals(LogChannelCategory.FUELING_LAMBDA, byId["ti_b1"]?.category)
        assertEquals(LogChannelCategory.FUELING_LAMBDA, byId["fr_w"]?.category)
        assertEquals(LogChannelCategory.IGNITION_KNOCK, byId["zwout"]?.category)
        assertEquals(LogChannelCategory.IGNITION_KNOCK, byId["dwkrz_1"]?.category)
        assertEquals(LogChannelCategory.IGNITION_KNOCK, byId["rkrn_w_1"]?.category)
        assertEquals(LogChannelCategory.TEMPERATURES, byId["tans"]?.category)
        assertEquals(LogChannelCategory.TEMPERATURES, byId["tmot"]?.category)
        assertEquals(LogChannelCategory.TORQUE, byId["mifa_w"]?.category)
        assertEquals(LogChannelCategory.THROTTLE_CAMS, byId["wdkba"]?.category)
        assertEquals(LogChannelCategory.ENGINE_SPEED, byId["nmot"]?.category)
        assertEquals(LogChannelCategory.FLAGS_DIAG, byId["wub"]?.category)

        // Ranked search puts exact symbol match #1 and matches aliases/categories
        val nmotHits = LogChannelCatalog.search(me7Catalog, "nmot")
        assertEquals("nmot", nmotHits.first().id)
        val knockHits = LogChannelCatalog.search(me7Catalog, "dwkrz")
        assertEquals(6, knockHits.size, "Expected all 6 knock retard cylinders dwkrz_1..6")
        val catFiltered = LogChannelCatalog.search(me7Catalog, "", LogChannelCategory.TEMPERATURES)
        assertTrue(catFiltered.isNotEmpty() && catFiltered.all { it.category == LogChannelCategory.TEMPERATURES })

        // 2. Arbitrary channel RPM aggregation works on ANY raw ME7 channel (e.g. mshfm_w, ldtvm)
        val pulls = VirtualDynoCalculator.segmentAndAnalyzePulls(me7Table, VehicleDynoProfile.B5_S4)
        assertTrue(pulls.isNotEmpty())
        val mafBins = AggregateSetAnalyzer.aggregateChannelByRpm(pulls, mapOf(me7Table.id to me7Table), "mshfm_w")
        assertTrue(mafBins.size > 10, "Expected RPM-binned mshfm_w aggregate curve, got ${mafBins.size} bins")
        assertTrue(mafBins.last().mean > mafBins.first().mean, "MAF g/s should rise with RPM during WOT pull")
    }

    @Test
    fun `LogChannelCatalog exposes all 205-column MED17 log parameters without truncation`() {
        val med17File = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv")
        assertTrue(med17File.isFile, "Missing MED17 DS1 log fixture")
        // MED17 DS1 (205 cols): NO 80-channel truncation — every numeric column (including late columns like Oil_p, VehV_vWhlRrR) must be reachable!
        val med17Table = UniversalLogLoader.load(med17File, "med17", "MED17")
        val med17RawIds = med17Table.channels.filterNot { it.isDerived }.map { it.id }.toSet()
        assertTrue(med17RawIds.size > 150, "Expected >150 numeric columns in MED17 DS1 fixture, got ${med17RawIds.size}")
        val med17Catalog = LogChannelCatalog.buildCatalog(listOf(med17Table), PlotterUnits.METRIC, includeDyno = true)
        val med17CatIds = med17Catalog.map { it.id }.toSet()
        assertTrue(med17RawIds.all { it in med17CatIds }, "Every raw MED17 logged column (>150 cols) must be in catalog without truncation")
        assertTrue(
            LogChannelCatalog.search(med17Catalog, "VehV_vWhlRrR").isNotEmpty(),
            "Last wheel speed channel in 205-column MED17 log must be searchable"
        )
        assertTrue(
            LogChannelCatalog.search(med17Catalog, "tvldste_w").any { it.category == LogChannelCategory.BOOST_PRESSURE },
            "MED17 WGDC tvldste_w must classify under BOOST_PRESSURE"
        )
    }

    @Test
    fun `LogChannelCatalog detects cylinder families, groups pane legend keys, routes Auto-by-unit targets, extracts sparklines, and ranks substring hits`() {
        val me7File = File("example/me7/logs/me7/log_typical_20190105_094614.csv")
        assertTrue(me7File.isFile, "Missing ME7 log fixture")
        val me7Table = UniversalLogLoader.load(me7File, "me7", "ME7")
        val catalog = LogChannelCatalog.buildCatalog(listOf(me7Table), PlotterUnits.IMPERIAL, includeDyno = true)
        val byId = catalog.associateBy { it.id }

        // 1. Cylinder families (>= 3 indexed siblings) detected on dwkrz_1..6 and rkrn_w_1..6
        for (cyl in 1..6) {
            assertEquals("dwkrz", byId["dwkrz_$cyl"]?.family, "dwkrz_$cyl must belong to family dwkrz")
            assertEquals("rkrn_w", byId["rkrn_w_$cyl"]?.family, "rkrn_w_$cyl must belong to family rkrn_w")
        }
        assertEquals(null, byId["zwout"]?.family, "Non-indexed single channel zwout must not have a family")

        // 2. groupPaneKeys collapses >= 3 family siblings into a single key (dwkrz_1–6) while keeping singles intact
        val grouped = LogChannelCatalog.groupPaneKeys(
            listOf("zwout", "dwkrz_1", "dwkrz_2", "dwkrz_3", "dwkrz_4", "dwkrz_5", "dwkrz_6"),
            byId,
        )
        assertEquals(2, grouped.size, "Expected zwout + collapsed dwkrz_1–6 key, got $grouped")
        assertEquals("zwout", grouped[0].label)
        assertEquals("dwkrz_1–6", grouped[1].label)
        assertEquals(6, grouped[1].channelIds.size)

        // Fewer than 3 family members stay individual
        val twoOnly = LogChannelCatalog.groupPaneKeys(listOf("dwkrz_1", "dwkrz_2"), byId)
        assertEquals(2, twoOnly.size, "Only 2 siblings should remain uncollapsed")

        // 3. autoTargetAxis matches existing unit axis first, then empty right axis, then new pane
        val presets = LogChannelCatalog.presetPaneConfigs(PlotterPreset.DYNO, listOf(me7Table), PlotterUnits.IMPERIAL, showCrank = false)
        assertEquals(3, presets.size, "Default Imperial Dyno view should have 3 synchronized panes")
        assertEquals(listOf(DerivedChannelIds.DYNO_ACCEL_G), presets[0].rightChannelIds, "Default Imperial Dyno P1 right should plot Acceleration (g)")
        val wgdcTarget = LogChannelCatalog.autoTargetAxis(byId["wdkba"]!!, presets, byId) // % matches P2 right (ldtvm %)
        assertEquals(ChannelTargetAxis.PaneAxis(1, true), wgdcTarget, "Throttle (%) should auto-route to P2 right (% axis)")

        val degTarget = LogChannelCatalog.autoTargetAxis(byId["wkrmdy_w"]!!, presets, byId) // °KW matches P3 left (zwout °KW)
        assertEquals(ChannelTargetAxis.PaneAxis(2, false), degTarget, "wkrmdy_w (°KW) should auto-route to P3 left (°KW axis)")

        val gsTarget = LogChannelCatalog.autoTargetAxis(byId["mshfm_w"]!!, presets, byId) // g/s has no matching unit & all 3 right axes are occupied -> NewPane
        assertEquals(ChannelTargetAxis.NewPane, gsTarget, "mshfm_w (g/s) should route to a new pane when all 3 right axes are occupied")

        val metricCatalog = LogChannelCatalog.buildCatalog(listOf(me7Table), PlotterUnits.METRIC, includeDyno = true).associateBy { it.id }
        val metricPresets = LogChannelCatalog.presetPaneConfigs(PlotterPreset.DYNO, listOf(me7Table), PlotterUnits.METRIC, showCrank = false)
        assertEquals(4, metricPresets.size, "Default Metric Dyno view should give Acceleration its own 2nd pane")
        val metricGsTarget = LogChannelCatalog.autoTargetAxis(metricCatalog["mshfm_w"]!!, metricPresets, metricCatalog) // Metric P2 right (beside Accel) is empty!
        assertEquals(ChannelTargetAxis.PaneAxis(1, true), metricGsTarget, "mshfm_w (g/s) should land on first empty right axis (Metric P2 right)")

        // 4. Ranked substring search computes exact match highlight offsets
        val ranked = LogChannelCatalog.searchRanked(catalog, "dwkr")
        assertTrue(ranked.isNotEmpty())
        assertEquals(0, ranked.first().symbolMatchStart, "Prefix match 'dwkr' should start at offset 0")
        assertEquals(4, ranked.first().matchLength)

        // 5. Sparkline extraction returns normalized 0..1 bins for non-flat logged waveform
        val spark = LogChannelCatalog.computeSparkline("pvdks_w", pull = null, table = me7Table, sampleCount = 24)
        assertNotNull(spark)
        assertEquals(24, spark.size)
        assertTrue(spark.all { it in 0f..1f }, "Sparkline bins must normalize into [0, 1]")
        assertTrue((spark.maxOrNull()!! - spark.minOrNull()!!) > 0.5f, "Boost waveform sparkline must span range")
    }

    private fun writeAnalyticalPullCsv(
        dir: File,
        fileName: String,
        profile: VehicleDynoProfile,
        targetWhp: Double,
        baroMbar: Double,
        ambientTempC: Double,
        includeAtmosphereColumns: Boolean,
        gear: Int = 3,
    ): File {
        val ratio = profile.totalRatioForGear(gear)!!
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val totalMass = profile.totalMassKg
        val effMass = totalMass * profile.rotatingInertiaFactor
        val airDensity = (baroMbar * 100.0) / (287.058 * (ambientTempC + 273.15))
        val aeroK = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollF = profile.rollingResistanceCrr * totalMass * 9.80665
        val targetWatts = targetWhp * 745.699872
        val dt = 0.05
        var v = (2500.0 / (60.0 * ratio)) * circM

        val csv = File(dir, fileName)
        val sb = StringBuilder()
        if (includeAtmosphereColumns) {
            sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,pus_w,tumg_w,gangi,vfil_w,zwout,dwkrz_1,lamsoni_w")
            sb.appendLine("sec,rpm,%,mbar,mbar,mbar,C,gear,km/h,deg,deg,lambda")
        } else {
            sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,gangi,vfil_w,zwout,dwkrz_1,lamsoni_w")
            sb.appendLine("sec,rpm,%,mbar,mbar,gear,km/h,deg,deg,lambda")
        }
        var t = 0.0
        for (step in 0 until 240) {
            val rpm = (v / circM) * 60.0 * ratio
            if (rpm > 7100.0) break
            val kmh = v * 3.6
            if (includeAtmosphereColumns) {
                sb.appendLine(
                    String.format(
                        java.util.Locale.ROOT,
                        "%.3f,%.1f,99.6,2450.0,2450.0,%.1f,%.1f,%d,%.2f,14.0,0.0,0.82",
                        t, rpm, baroMbar, ambientTempC, gear, kmh
                    )
                )
            } else {
                sb.appendLine(
                    String.format(
                        java.util.Locale.ROOT,
                        "%.3f,%.1f,99.6,2450.0,2450.0,%d,%.2f,14.0,0.0,0.82",
                        t, rpm, gear, kmh
                    )
                )
            }
            fun accel(vel: Double): Double {
                val fWheel = targetWatts / vel.coerceAtLeast(1.0)
                return (fWheel - aeroK * vel * vel - rollF) / effMass
            }
            val k1 = accel(v)
            val k2 = accel(v + 0.5 * dt * k1)
            val k3 = accel(v + 0.5 * dt * k2)
            val k4 = accel(v + dt * k3)
            v += (dt / 6.0) * (k1 + 2.0 * k2 + 2.0 * k3 + k4)
            t += dt
        }
        csv.writeText(sb.toString())
        return csv
    }

    @Test
    fun `sparse asynchronous DS1 100Hz logs with 10Hz wdkba, wheel speed, and integer-ms Time(s) detect WOT pulls and VSS accel`(@TempDir tempDir: Path) {
        // 1. Sparse DS1 CSV: 100 Hz nmot_w (every 10ms), 10 Hz Throttle(wdkba) and Whl spd FL(VehV_vWhlFrtL) (blank on 9 of 10 rows).
        //    Constant 0.55 g wheel-speed acceleration over 4.0s (400 rows).
        val targetG = 0.55
        val targetAccelMs2 = targetG * 9.80665
        val sparseDs1 = File(tempDir.toFile(), "ds1_sparse_100hz.csv")
        val sbSparse = StringBuilder()
        sbSparse.appendLine("DS1 firmware:1651-g2247e173b,WUAZZZ8V8J1901696,VAG MED17_1_62 8V0907404H__0005,Modified")
        sbSparse.appendLine("Time(s),Eng spd(nmot_w)(1/min),Throttle(wdkba)(%DK),Manifold abs press(psrg_w)(hPa),Whl spd FL(VehV_vWhlFrtL)(km/h),Gear(gangi)(-)")
        var vMs = 15.0
        for (i in 0 until 400) {
            val t = 100.0 + i * 0.01
            val rpm = 2600.0 + i * 11.0
            val isSync = i % 10 == 0
            val wdk = if (isSync) "99.6" else ""
            val map = if (isSync) "2650.0" else ""
            val whl = if (isSync) String.format(java.util.Locale.ROOT, "%.2f", vMs * 3.6) else ""
            val gear = if (isSync) "3" else ""
            sbSparse.appendLine(String.format(java.util.Locale.ROOT, "%.3f,%.1f,%s,%s,%s,%s", t, rpm, wdk, map, whl, gear))
            vMs += targetAccelMs2 * 0.01
        }
        sparseDs1.writeText(sbSparse.toString())

        val sparseTable = UniversalLogLoader.load(sparseDs1, id = "ds1-sparse", label = sparseDs1.name)
        assertTrue(sparseTable.canonical(CanonicalSignal.SPEED_KMH) != null, "DS1 VehV_vWhlFrtL must resolve as SPEED_KMH")
        val sparsePulls = VirtualDynoCalculator.segmentAndAnalyzePulls(
            sparseTable,
            VehicleDynoProfile.RS3_8V.copy(smoothingLevel = 1),
        )
        assertEquals(1, sparsePulls.size, "Sparse 100Hz/10Hz DS1 pull must not shatter into 0 pulls: $sparsePulls")
        val sparsePull = sparsePulls.single()
        assertTrue(sparsePull.durationSec in 3.5..4.5, "Expected ~4.0s pull duration, got ${sparsePull.durationSec}")
        val midG = sparsePull.dyno.accelG.slice(40 until sparsePull.dyno.accelG.size - 40).average()
        assertEquals(targetG, midG, 0.03, "Sparse 10Hz DS1 wheel speed must yield ~0.55 g acceleration, got $midG g")

        // 2. DS1 CSV whose Time(s) column actually logs integer milliseconds (10ms steps: 3453, 3463, 3473...)
        val msDs1 = File(tempDir.toFile(), "ds1_integer_ms.csv")
        val sbMs = StringBuilder()
        sbMs.appendLine("DS1 firmware:1720,WUAZZZ8V8J1901696,VAG MED17_1_62 8V0907404H__0005,Modified")
        sbMs.appendLine("Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%DK),Manifold abs press(psrg_w) (hPa),Whl spd FL(VehV_vWhlFrtL) (km/h)")
        var vMs2 = 20.0
        for (i in 0 until 300) {
            val tMs = 3453 + i * 10
            val rpm = 3000.0 + i * 14.0
            sbMs.appendLine(String.format(java.util.Locale.ROOT, "%d,%.1f,99.6,2800.0,%.2f", tMs, rpm, vMs2 * 3.6))
            vMs2 += targetAccelMs2 * 0.01
        }
        msDs1.writeText(sbMs.toString())

        val msTable = UniversalLogLoader.load(msDs1, id = "ds1-ms", label = msDs1.name)
        assertEquals(2.99, msTable.timeSec.last() - msTable.timeSec.first(), 0.05, "Integer-ms Time(s) must normalize to seconds")
        val msPulls = VirtualDynoCalculator.segmentAndAnalyzePulls(msTable, VehicleDynoProfile.RS3_8V)
        assertEquals(1, msPulls.size, "Integer-ms DS1 log must detect 1 WOT pull after ms->s normalization")
        assertTrue(msPulls.single().durationSec in 2.5..3.5, "Expected ~3.0s pull duration, got ${msPulls.single().durationSec}")
    }
}
