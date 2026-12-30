package domain.model.simulator.plant

import domain.model.pedal.PedalGrid
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.model.kfzw.CamTiming
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.IlimitWarmUpTerms
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.coverage.SimulatedEcu
import domain.model.simulator.coverage.SimulatorDefaults
import domain.model.simulator.coverage.SimulatorInput
import domain.model.simulator.coverage.SourcedMapCatalog
import domain.session.boostRunCutAxisScale
import domain.session.boostRunCutScale
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.mlhfm.MlhfmCurve
import domain.model.simulator.EnvironmentalCorrector
import domain.model.simulator.Me7Simulator
import domain.port.CalibrationMapSlot
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs

/**
 * Immutable snapshot of every calibration map relevant to closed-loop ECU simulation,
 * extracted from a single BIN + definition set (Base revision or Candidate/Draft BIN).
 */
data class EcuCalibrationSnapshot(
    val label: String,
    val platform: EcuPlatform,
    val binFile: File? = null,
    // Torque & load structure
    val kfmiop: Map3d? = null,
    val kfmirl: Map3d? = null,
    val ldrxn: Map3d? = null,
    val ldrxnFallback: Double? = null,
    val kfldhbn: Map3d? = null,
    val kftarx: Map3d? = null,
    /** ME7: how far coolant warms the intake air (KFFWTBR), and what that does to the filling (FWFTBRTA). */
    val kffwtbr: Map3d? = null,
    val fwftbrta: Map3d? = null,
    // MED17 torque, load, and compressor pressure-ratio ceilings
    val klmdmxnmot: Map3d? = null,
    val kfmdrlmxnmot: Map3d? = null,
    val kfrlxtsrn: Map3d? = null,
    val kfvntuxs: Map3d? = null,
    val kfvvtvatu: Map3d? = null,
    val pvdsrxabs: Double? = null,
    val mdnorm: Double? = null,
    /** MED17's driver pedal map for a full-throttle pull ([med17MaxTorquePctAt]). */
    val fullPedalMap: Map3d? = null,
    val ds1BoostTarget: Map3d? = null,
    val kfurl: Map3d? = null,
    val kfurlFallback: Double = SimulatorDefaults.KFURL,
    val kfprg: Map3d? = null,
    val kfprgFallback: Double = SimulatorDefaults.KFPRG_HPA,
    val kfpbrk: Map3d? = null,
    // Boost control
    val kfldrl: Map3d? = null,
    val kfldimx: Map3d? = null,
    val imxAmbOffset: Map3d? = null,
    val imxAmbOffsetName: String = "BstCtl_rIntglLimAmbT_M",
    val kfldrq0: Map3d? = null,
    val kfldrq1: Map3d? = null,
    val kfldrq2: Map3d? = null,
    // ME7.1 1D dynamic / quasi-stationary PID maps
    val ldrq0dy: Map3d? = null,
    val ldrq1dy: Map3d? = null,
    val ldrq1st: Map3d? = null,
    val ldrq0s: Double? = null,
    // Fueling & target lambda
    val mlhfm: Map3d? = null,
    val krkte: Double? = null,
    val krktePfi: Double? = null,
    val krkteGdi: Double? = null,
    val tvub: Map3d? = null,
    val fkkvs: Map3d? = null,
    val kfkhfm: Map3d? = null,
    val pfiSplitWarm: Map3d? = null,
    val rkw: Map3d? = null,
    val rkwTables: Map<String, Map3d> = emptyMap(),
    val kflbts: Map3d? = null,
    val tabgbts: Double? = null,
    val lamfa: Map3d? = null,
    // Ignition
    val kfzw: Map3d? = null,
    val kfzwop: Map3d? = null,
    // Physical metadata
    val displacementLiters: Double = ecu.registry.EcuModules.forPlatform(platform).physics.defaultDisplacementLiters,
    val cylinders: Int = ecu.registry.EcuModules.forPlatform(platform).physics.defaultCylinders,
    /** Active DS1 map-switch slot label when resolved on map-switching platforms (e.g. `"Gasoline 0"`, `"Ethanol 2"`). */
    val ds1MapSwitchLabel: String? = null,
    /** Explicit Setup-assigned `KRKTE_PFI` scalar on default `"Gasoline 0"` when DS1 switch slots also exist. */
    val slotKrktePfi: Double? = null,
    /** Explicit Setup-assigned `KRKTE_GDI` scalar on default `"Gasoline 0"` when DS1 switch slots also exist. */
    val slotKrkteGdi: Double? = null,
    /** True when this ECU family always indexes `KFLDIMX` by relative boost (`plsolr_w`), even >= 800 hPa. */
    val kfldimxIsRelativePressure: Boolean = false,
    /** Boost deviation (hPa) above which the controller runs its dynamic gains. */
    val umdyldr: Double? = null,
    /** ME7 I-term limit offset (%) by rpm and ambient pressure (hPa). */
    val kfldiopu: Map3d? = null,
    /** ME7 I-term limit offset (%) by air mass since start and start temperature. */
    val kfldiwl: Map3d? = null,
    /** How far (%) the I-term may go above and below its steady-state need, by rpm. */
    val lddimxn: Map3d? = null,
    val lddimnn: Map3d? = null,
    /** Upper duty limit (%). */
    val tvldmx: Double? = null,
    /** Boost over the request (hPa) at which the overboost cut acts, by rpm and requested pressure, and its delay (s). */
    val kfdluls: Map3d? = null,
    val tulv1: Double? = null,
    /** Load ceiling and its intake temperature factor under the knock fallback. */
    val ldrxnzk: Map3d? = null,
    val kftarxzk: Map3d? = null,
    /** KFZW and KFZWOP for the switched intake cam. */
    val kfzw2: Map3d? = null,
    val kfzwop2: Map3d? = null,
    /** Warm-up ignition offset: KFZWWLNM (rpm, intake air), KFZWWLRL (x coolant, y load), FZWWLRLN (rpm, load). */
    val kfzwwlnm: Map3d? = null,
    val kfzwwlrl: Map3d? = null,
    val fzwwlrln: Map3d? = null,
    /** The definition each map above was read from; empty on a snapshot built by hand. */
    val sources: Map<SimulatorInput, CoverageSource.FromBin> = emptyMap(),
    /** ME7 outflow factor by pressure ratio (X). */
    val klaf: Map3d? = null,
    /** ME7 throttle opening (%) by RPM (X) and normalized kg/h (Y). */
    val kfwdkmsn: Map3d? = null,
    /** ME7 throttle opening (%) at [pspvdkug], by RPM. */
    val wdkugdn: Map3d? = null,
    /** ME7 fresh-air conversion from % load × RPM to kg/h. */
    val kumsrl: Double? = null,
    /** ME7 transition pressure ratio. Null if unreadable. */
    val pspvdkug: Double? = null,
    /** False when the loaded definitions cannot identify one usable KFPRG for the angle model. */
    val kfprgUsableForThrottle: Boolean = true,
    /** ME7's fault load ceiling (%), by engine speed. */
    val ldorxn: Map3d? = null,
) {
    /** Effective scalar KRKTE used for fuel-scaling ratio comparisons across platforms. */
    val effectiveKrkte: Double?
        get() = ecu.registry.EcuModules.forPlatform(platform).simulator.effectiveKrkte(this)

    /** LDRXNZK, the load ceiling (%) under the knock fallback. */
    fun ldrxnzkAt(rpm: Double): Double? = ldrxnzk?.let { lookup1dByRpm(it, rpm) }?.takeIf { it.isFinite() && it > 0.0 }

    /** KFTARXZK, LDRXNZK's intake temperature factor. */
    fun kftarxzkAt(rpm: Double, iatC: Double): Double? =
        kftarxzk?.let { lookupByRpmAndSecondary(it, rpm, iatC) }?.takeIf { it.isFinite() && it in 0.40..1.25 }

    /** KFDLULS: boost over [requestMbar] at which the overboost diagnosis acts (me7-raw.txt:145943-145950). */
    fun kfdlulsAt(rpm: Double, requestMbar: Double): Double? {
        val map = kfdluls ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        val value = if (map.xAxis.size > 1 && map.yAxis.size > 1) lookupByRpmAndSecondary(map, rpm, requestMbar)
        else lookup1d(map, requestMbar)
        return value?.takeIf { it.isFinite() && it >= 0.0 }
    }

    fun ldorxnAt(rpm: Double): Double? = ldorxn?.let { lookup1dByRpm(it, rpm) }?.takeIf { it.isFinite() && it > 0.0 }

    /** Look up LDRXN target load (%) at [rpm], or null if LDRXN is not present in this snapshot. */
    fun ldrxnAt(rpm: Double): Double? {
        val map = ldrxn
        if (map != null && map.zAxis.isNotEmpty()) {
            return lookup1dByRpm(map, rpm)?.takeIf { it.isFinite() && it > 0.0 }
        }
        return ldrxnFallback?.takeIf { it.isFinite() && it > 0.0 }
    }

    /** Look up KFMIRL maximum requested load (%) at [rpm] (top torque row/column). */
    fun kfmirlMaxLoadAt(rpm: Double): Double? {
        val map = kfmirl ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return if (isRpmOnXAxis(map)) {
            val topTorque = map.yAxis.maxOrNull() ?: return null
            map.lookup(rpm, topTorque).takeIf { it.isFinite() && it > 0.0 }
        } else {
            val topTorque = map.xAxis.maxOrNull() ?: return null
            map.lookup(topTorque, rpm).takeIf { it.isFinite() && it > 0.0 }
        }
    }

    /** Look up KFMIRL requested load (%) for a given desired torque (%) and [rpm]. */
    fun kfmirlAt(rpm: Double, torquePct: Double): Double? {
        val map = kfmirl ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, torquePct).takeIf { it.isFinite() }
    }

    /** Look up KFMIOP optimal torque (%) for a given [rpm] and [loadPct]. */
    fun kfmiopAt(rpm: Double, loadPct: Double): Double? {
        val map = kfmiop ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() }
    }

    /** Maximum load axis breakpoint of KFMIOP (often sets the torque-model ceiling). */
    fun kfmiopMaxLoadAxis(): Double? {
        val map = kfmiop ?: return null
        val loadAxis = if (isRpmOnXAxis(map)) map.yAxis else map.xAxis
        return loadAxis.maxOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    }

    /** Look up ME7 KFLDHBN maximum compressor pressure ratio (p2/p1) at [rpm] and [iatC]. */
    fun kfldhbnAt(rpm: Double, iatC: Double): Double? {
        val map = kfldhbn ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() && it in 1.1..6.0 }
    }

    /** Look up ME7 KFTARX IAT-based LDRXN correction factor at [rpm] and [iatC] (typically ~0.70..1.05). */
    fun kftarxAt(rpm: Double, iatC: Double): Double? {
        val map = kftarx ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() && it in 0.40..1.25 }
    }

    /** Look up DS1 direct boost target map (mbar abs) at [rpm] when present. */
    fun ds1BoostTargetAt(rpm: Double): Double? {
        val map = ds1BoostTarget ?: return null
        if (map.zAxis.isEmpty()) return null
        val v = lookup1dByRpm(map, rpm)?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        return when {
            v in 0.5..5.5 -> v * 1000.0
            v in 900.0..5500.0 -> v
            else -> null
        }
    }

    /** Look up TVUB injector dead time (ms) at battery [voltage] (typically 13.5–14.2V). */
    fun tvubAt(voltage: Double = 14.0): Double? {
        val map = tvub ?: return null
        if (map.zAxis.isEmpty()) return null
        val v = when {
            map.xAxis.size > 1 && map.yAxis.size <= 1 -> interpolate1d(map.xAxis, map.zAxis[0], voltage)
            map.yAxis.size > 1 && map.xAxis.size <= 1 ->
                interpolate1d(map.yAxis, Array(map.zAxis.size) { map.zAxis[it][0] }, voltage)
            else -> map.zAxis.firstOrNull()?.firstOrNull() ?: Double.NaN
        }
        return v.takeIf { it.isFinite() && it in 0.0..5.0 }
    }

    /** Look up MED17 calibrated PFI share fraction (0..1) from `PFI_SPLIT_WARM` at [rpm] and [loadPct]. */
    fun pfiShareAt(rpm: Double, loadPct: Double): Double? {
        val map = pfiSplitWarm ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        val raw = lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() } ?: return null
        return when {
            raw in 0.0..1.0 -> raw
            raw in 1.0..100.0 -> raw / 100.0
            else -> null
        }
    }

    /** Look up ME7.1 1D PID gain (`LDRQ0DY`, `LDRQ1DY`, `LDRQ1ST`, `LDRQ0S`) when 2D `KFLDRQ0/1` aren't present. */
    fun me7Pid1dGain(isDynamic: Boolean, term: Char, rpm: Double): Double? = when (term) {
        'P' -> if (isDynamic) ldrq0dy?.let { lookup1dByRpm(it, rpm) } else ldrq0s
        'I' -> if (isDynamic) ldrq1dy?.let { lookup1dByRpm(it, rpm) } else ldrq1st?.let { lookup1dByRpm(it, rpm) }
        else -> null
    }?.takeIf { it.isFinite() && it >= 0.0 }

    /**
     * Look up MED17 maximum indicated torque ceiling (% of MDNORM) at [rpm] and [gear],
     * taking the stricter of `KLMDMXNMOT` (1D vs RPM) and `KFMDRLMXNMOT` (2D vs gear × RPM), and never more than
     * full pedal asks for: the driver map's cell there over MDNORM, where the file has both.
     */
    fun med17MaxTorquePctAt(rpm: Double, gear: Int): Double? {
        val from1d = klmdmxnmot?.let { lookup1dByRpm(it, rpm) }?.takeIf { it.isFinite() && it in 15.0..120.0 }
        val from2d = kfmdrlmxnmot?.let { lookupByRpmAndSecondary(it, rpm, gear.toDouble()) }
            ?.takeIf { it.isFinite() && it in 15.0..120.0 }
        return listOfNotNull(from1d, from2d, med17FullPedalPctAt(rpm)).minOrNull()
    }

    private fun med17FullPedalPctAt(rpm: Double): Double? {
        val grid = PedalGrid(fullPedalMap ?: return null)
        val normalization = mdnorm?.takeIf { it > 0.0 } ?: return null
        return (grid.at(grid.pedal.last(), rpm) / normalization * 100.0).takeIf { it.isFinite() && it > 0.0 }
    }

    /** Look up MED17 `KFRLXTSRN` max target relative filling (%) at [rpm] and [iatC]. */
    fun kfrlxtsrnAt(rpm: Double, iatC: Double): Double? {
        val map = kfrlxtsrn ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() && it in 40.0..450.0 }
    }

    /** Look up MED17 `KFVNTUXS` turbo-overspeed max compressor pressure ratio at [rpm] and [baroMbar]. */
    fun kfvntuxsAt(rpm: Double, baroMbar: Double): Double? {
        val map = kfvntuxs ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, baroMbar).takeIf { it.isFinite() && it in 1.1..6.0 }
    }

    /** Look up MED17 `KFVVTVATU` compressor-outlet-temp max pressure ratio at [rpm] and [iatC]. */
    fun kfvvtvatuAt(rpm: Double, iatC: Double): Double? {
        val map = kfvvtvatu ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() && it in 1.1..6.0 }
    }

    /**
     * ME7's air temperature factor ftbr from this BIN's KFFWTBR and FWFTBRTA (me7-raw.txt l.54859-54885), or null when
     * the definition has neither and the pressure model has to use its built-in curve.
     */
    fun ftbrAt(rpm: Double, loadPct: Double, iatC: Double, coolantC: Double): Double? =
        if (kffwtbr == null && fwftbrta == null) null
        else EnvironmentalCorrector.computeFtbr(iatC, coolantC, rpm, loadPct, kffwtbr, fwftbrta)

    /** The intake temperature's I-term limit offset (%) at [rpm] and [iatC]: ME7 `LDIATA`, MED17 `BstCtl_rIntglLimAmbT_M`. */
    fun imxAmbOffsetAt(rpm: Double, iatC: Double): Double {
        val map = imxAmbOffset ?: return 0.0
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return 0.0
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() }?.coerceIn(-25.0, 25.0) ?: 0.0
    }

    /** KFLDIOPU, the I-term limit's offset (%) for ambient pressure [baroMbar]. */
    fun imxAltitudeOffsetAt(rpm: Double, baroMbar: Double): Double =
        kfldiopu?.let { lookupByRpmAndSecondary(it, rpm, baroMbar) }?.takeIf { it.isFinite() } ?: SimulatorDefaults.KFLDIOPU_PCT

    /**
     * KFLDIOPU's and KFLDIWL's part of the I-term limit (%). KFLDIWL's warm value cancels KFLDIOPU's at sea level, so a
     * cold engine gets neither, and KFLDIOPU goes without KFLDIWL only where [alone] says its map can.
     */
    fun imxAltitudeWarmUpAt(
        rpm: Double, baroMbar: Double, coolantC: Double, kfldiopuStandaloneAllowed: Boolean
    ): Double = IlimitWarmUpTerms.altitudeWarmUp(
        kfldiopu = kfldiopu,
        kfldiwl = kfldiwl,
        rpm = rpm,
        baroPhysicalHpa = baroMbar,
        coolantC = coolantC,
        kfldiopuStandaloneAllowed = kfldiopuStandaloneAllowed,
        minWarmC = SimulatorDefaults.WARM_COOLANT_MIN_C,
        missingAltitudeDefault = SimulatorDefaults.KFLDIOPU_PCT,
        missingWarmUpDefault = SimulatorDefaults.KFLDIWL_PCT,
        lookupKfldiopu = { baro, r -> kfldiopu?.let { lookupByRpmAndSecondary(it, r, baro) } },
    ).offsetPct

    /** Warm from 70 °C, or from KFLDIWL's highest start temperature (its y axis) where that is lower. */
    fun isWarmCoolant(coolantC: Double): Boolean =
        IlimitWarmUpTerms.isWarmCoolant(coolantC, kfldiwl, SimulatorDefaults.WARM_COOLANT_MIN_C)

    /** KFLDIWL where air mass since start (x) and start temperature (y) are both highest. */
    val kfldiwlWarmValue: Double
        get() = IlimitWarmUpTerms.kfldiwlWarmValue(kfldiwl) ?: SimulatorDefaults.KFLDIWL_PCT

    /** LDDIMXN: how far (%) the I-term may go above its steady-state need. */
    fun imxUpperMarginAt(rpm: Double): Double =
        lddimxn?.let { lookup1dByRpm(it, rpm) }?.takeIf { it.isFinite() && it >= 0.0 } ?: SimulatorDefaults.LDDIMXN_PCT

    /** LDDIMNN: how far (%) the I-term may go below it; null where the BIN's is not read. */
    fun imxLowerMarginAt(rpm: Double): Double? =
        lddimnn?.let { lookup1dByRpm(it, rpm) }?.takeIf { it.isFinite() && it >= 0.0 }

    /**
     * Look up calibrated WOT target lambda from `LAMFA` and (when EGT exceeds `TABGBTS`) `KFLBTS`.
     * Automatically converts AFR-view maps (values > 5.0) to lambda via `/ 14.7`.
     */
    fun targetLambdaAt(rpm: Double, loadPct: Double, estimatedEgtC: Double? = null): Double? {
        fun toLambda(raw: Double?): Double? {
            if (raw == null || !raw.isFinite()) return null
            val lam = if (raw in 8.0..18.0) raw / 14.7 else raw
            return lam.takeIf { it in 0.60..1.05 }
        }
        val btsActive = when {
            kflbts == null -> false
            tabgbts != null && estimatedEgtC != null -> estimatedEgtC >= tabgbts
            tabgbts != null -> loadPct >= 140.0 || tabgbts <= 820.0
            else -> true
        }
        val bts = if (btsActive) toLambda(kflbts?.let { lookupByRpmAndSecondary(it, rpm, loadPct) }) else null
        val lam = toLambda(lamfa?.let { map ->
            val secAxis = if (isRpmOnXAxis(map)) map.yAxis else map.xAxis
            val topPedal = secAxis.maxOrNull() ?: 100.0
            lookupByRpmAndSecondary(map, rpm, topPedal)
        })
        return when {
            bts != null && lam != null -> minOf(bts, lam)
            else -> lam ?: bts
        }
    }

    /** Look up KFLDRL linearized WGDC (%) for PID output [dutyPct] and [rpm]. */
    fun kfldrlAt(rpm: Double, dutyPct: Double): Double? {
        val map = kfldrl ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, dutyPct).takeIf { it.isFinite() }
    }

    /**
     * Look up KFLDIMX I-term ceiling (%) for relative boost setpoint [relPressureMbar] and [rpm].
     * Automatically adapts if the XDF's pressure axis is stored in PSI (< 60), bar (< 6),
     * or absolute mbar (min >= 800) vs relative mbar.
     */
    fun kfldimxAt(rpm: Double, relPressureMbar: Double, absPressureMbar: Double): Double? {
        val map = kfldimx ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        val pressureAxis = if (isRpmOnXAxis(map)) map.yAxis else map.xAxis
        val pMin = pressureAxis.minOrNull() ?: 0.0
        val pMax = pressureAxis.maxOrNull() ?: 0.0
        val query = when {
            pMax in 0.1..6.0 -> (if (!kfldimxIsRelativePressure && pMin >= 0.8) absPressureMbar else relPressureMbar) / 1000.0
            pMax in 6.0..60.0 -> (if (!kfldimxIsRelativePressure && pMin >= 11.0) absPressureMbar else relPressureMbar) * 0.0145038
            !kfldimxIsRelativePressure && pMin >= 800.0 -> absPressureMbar
            else -> relPressureMbar.coerceAtLeast(0.0)
        }
        return lookupByRpmAndSecondary(map, rpm, query).takeIf { it.isFinite() }
    }

    /** Look up PID gain map (KFLDRQ0/1/2) at [rpm] and control deviation [ldeMbar]. */
    fun pidGainAt(map: Map3d?, rpm: Double, ldeMbar: Double): Double? {
        map ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        val secAxis = if (isRpmOnXAxis(map)) map.yAxis else map.xAxis
        val secMin = secAxis.minOrNull() ?: 0.0
        val query = if (secMin < 0.0) ldeMbar else abs(ldeMbar)
        return lookupByRpmAndSecondary(map, rpm, query).takeIf { it.isFinite() }
    }

    /** Look up ignition advance (°BTDC) from KFZW at [rpm] and [loadPct]. */
    fun kfzwAt(rpm: Double, loadPct: Double): Double? {
        val map = kfzw ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() }
    }

    /** Look up optimal MBT ignition advance (°BTDC) from KFZWOP at [rpm] and [loadPct]. */
    fun kfzwopAt(rpm: Double, loadPct: Double): Double? {
        val map = kfzwop ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() }
    }

    /**
     * Resolves [mlhfm] as `(voltages, flows)` for simulator lookup. Uses exact XDF voltage
     * breakpoints via [MlhfmCurve.toColumn] when valid; falls back to the uniform Bosch 0..5V ADC
     * index grid when an XDF omits MLHFM voltage labels (e.g. Volvo `2350WRHJ.xdf`) so closed-loop
     * simulation still compares Base vs Candidate MLHFM curves without crashing.
     */
    private fun mlhfmVoltagesAndFlows(): Pair<Array<Double>, Array<Double>>? {
        val map = mlhfm ?: return null
        val col = runCatching { MlhfmCurve.toColumn(map) }.getOrNull()
        if (col != null && col.yAxis.isNotEmpty() && col.zAxis.isNotEmpty()) {
            return col.yAxis to Array(col.zAxis.size) { col.zAxis[it][0] }
        }
        val flows = when {
            map.zAxis.size == 1 && map.zAxis[0].size > 1 -> map.zAxis[0]
            map.zAxis.size > 1 && map.zAxis.all { it.size == 1 } -> Array(map.zAxis.size) { map.zAxis[it][0] }
            else -> return null
        }
        if (!flows.all { it.isFinite() }) return null
        val n = flows.size
        val uniformVolts = Array(n) { i -> 5.0 * i / (n - 1) }
        return uniformVolts to flows
    }

    /** Look up MLHFM airflow (same unit as stored in MLHFM, e.g. kg/h or g/s) at [voltage]. */
    fun mlhfmAt(voltage: Double): Double? {
        val (volts, flows) = mlhfmVoltagesAndFlows() ?: return null
        return interpolate1d(volts, flows, voltage).takeIf { it.isFinite() }
    }

    /**
     * Inverse MLHFM lookup: given a mass airflow value in MLHFM's native units, find the corresponding voltage.
     */
    fun mlhfmVoltageForFlow(flow: Double): Double? {
        val (volts, flows) = mlhfmVoltagesAndFlows() ?: return null
        return interpolate1d(flows, volts, flow).takeIf { it.isFinite() }
    }

    /** Look up MED17 RKW multiplicative fuel trim factor at [rpm] and [loadPct]. */
    fun rkwAt(rpm: Double, loadPct: Double): Double? {
        val map = rkw ?: rkwTables.values.firstOrNull() ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() && it > 0.0 }
    }

    /** Look up ME7 FKKVS fuel-system correction factor at [rpm] and injection time [tiMs] (ms). */
    fun fkkvsAt(rpm: Double, tiMs: Double): Double? {
        val map = fkkvs ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, tiMs).takeIf { it.isFinite() && it in 0.5..1.5 }
    }

    /** Look up ME7 KFKHFM MAF-sensor correction factor at [rpm] and [loadPct]. */
    fun kfkhfmAt(rpm: Double, loadPct: Double): Double? {
        val map = kfkhfm ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() && it in 0.5..1.5 }
    }

    /** Converts this snapshot into the [Me7Simulator.CalibrationSet] used by PLSOL/RLSOL. */
    fun toMe7CalibrationSet(defaultLdrxn: Double = SimulatorDefaults.STATIC_LDRXN_PCT): Me7Simulator.CalibrationSet =
        Me7Simulator.CalibrationSet(
            kfpbrk = kfpbrk,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            kfmiop = kfmiop,
            kfmirl = kfmirl,
            kfurl = kfurlFallback,
            kfurlMap = kfurl,
            kfprg = kfprgFallback,
            kfprgMap = kfprg,
            ldrxn = ldrxnAt(5000.0) ?: defaultLdrxn
        )

    /**
     * When comparing two `"Gasoline 0"` snapshots where DS1 switch slots were left untouched and
     * uniform (stock clones) in both [this] (`base`) and [candidate] while the user edited their
     * explicit Setup-assigned native `KRKTE_PFI` / `KRKTE_GDI` slots (including chained revisions
     * such as `R0 -> R1 -> R2` via MxT's Fueling / Dual Injection screens), reconciles both
     * snapshots to use those Setup slot scalars. Whenever DS1 switch slots diverge or differ
     * between revisions, the active DS1 switch slots always win.
     */
    fun reconcilePairForComparison(
        candidate: EcuCalibrationSnapshot
    ): Pair<EcuCalibrationSnapshot, EcuCalibrationSnapshot> {
        var b = this
        var c = candidate
        if (b.krktePfi != null && c.krktePfi != null && abs(b.krktePfi - c.krktePfi) < 1e-6 &&
            b.slotKrktePfi != null && c.slotKrktePfi != null &&
            abs(b.slotKrktePfi - c.slotKrktePfi) > 1e-6
        ) {
            b = b.copy(krktePfi = b.slotKrktePfi, krkte = b.krkteGdi ?: b.slotKrktePfi)
            c = c.copy(krktePfi = c.slotKrktePfi, krkte = c.krkteGdi ?: c.slotKrktePfi)
        }
        if (b.krkteGdi != null && c.krkteGdi != null && abs(b.krkteGdi - c.krkteGdi) < 1e-6 &&
            b.slotKrkteGdi != null && c.slotKrkteGdi != null &&
            abs(b.slotKrkteGdi - c.slotKrkteGdi) > 1e-6
        ) {
            b = b.copy(krkteGdi = b.slotKrkteGdi, krkte = b.slotKrkteGdi)
            c = c.copy(krkteGdi = c.slotKrkteGdi, krkte = c.slotKrkteGdi)
        }
        return b to c
    }

    /** Summary of every calibration map that differs between `this` (base) and [candidate] (draft). */
    fun diffAgainst(candidate: EcuCalibrationSnapshot): List<MapChangeSummary> {
        val (baseEff, candEff) = reconcilePairForComparison(candidate)
        return baseEff.diffAgainstRaw(candEff)
    }

    private fun diffAgainstRaw(candidate: EcuCalibrationSnapshot): List<MapChangeSummary> {
        val changes = mutableListOf<MapChangeSummary>()
        fun compareMap(name: String, unit: String, a: Map3d?, b: Map3d?, cellTolerance: Double = 1e-4) {
            if (a == null || b == null) return
            val rows = minOf(a.zAxis.size, b.zAxis.size)
            val cols = minOf(a.zAxis.firstOrNull()?.size ?: 0, b.zAxis.firstOrNull()?.size ?: 0)
            if (rows == 0 || cols == 0) return
            var changedCells = 0
            var totalCells = 0
            var maxSignedDelta = 0.0
            var sumDelta = 0.0
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val va = a.zAxis[r][c]
                    val vb = b.zAxis[r][c]
                    if (!va.isFinite() || !vb.isFinite()) continue
                    totalCells++
                    val d = vb - va
                    if (abs(d) > cellTolerance) {
                        changedCells++
                        sumDelta += d
                        if (abs(d) > abs(maxSignedDelta)) maxSignedDelta = d
                    }
                }
            }
            // Also detect axis breakpoint edits even if Z values were untouched
            val xAxisChanged = a.xAxis.size == b.xAxis.size && a.xAxis.indices.any { abs(b.xAxis[it] - a.xAxis[it]) > 1e-4 }
            val yAxisChanged = a.yAxis.size == b.yAxis.size && a.yAxis.indices.any { abs(b.yAxis[it] - a.yAxis[it]) > 1e-4 }
            if (changedCells > 0 || xAxisChanged || yAxisChanged) {
                val meanDelta = if (changedCells > 0) sumDelta / changedCells else 0.0
                changes += MapChangeSummary(
                    mapName = name,
                    unit = unit,
                    cellsChanged = changedCells,
                    totalCells = totalCells,
                    maxSignedDelta = maxSignedDelta,
                    meanSignedDelta = meanDelta,
                    axesChanged = xAxisChanged || yAxisChanged
                )
            }
        }
        fun compareScalar(name: String, unit: String, a: Double?, b: Double?) {
            if (a == null || b == null || !a.isFinite() || !b.isFinite()) return
            val d = b - a
            if (abs(d) > 1e-6) {
                changes += MapChangeSummary(name, unit, 1, 1, d, d, axesChanged = false)
            }
        }

        compareMap("LDRXN", "%", ldrxn, candidate.ldrxn)
        compareMap("KFLDHBN", "PR", kfldhbn, candidate.kfldhbn)
        compareMap("KFTARX", "", kftarx, candidate.kftarx)
        compareMap("KFFWTBR", "", kffwtbr, candidate.kffwtbr)
        compareMap("FWFTBRTA", "", fwftbrta, candidate.fwftbrta)
        compareMap("KLMDMXNMOT", "%", klmdmxnmot, candidate.klmdmxnmot)
        compareMap("KFMDRLMXNMOT", "%", kfmdrlmxnmot, candidate.kfmdrlmxnmot)
        compareMap("KFRLXTSRN", "%", kfrlxtsrn, candidate.kfrlxtsrn)
        compareMap("KFVNTUXS", "PR", kfvntuxs, candidate.kfvntuxs)
        compareMap("KFVVTVATU", "PR", kfvvtvatu, candidate.kfvvtvatu)
        compareScalar("PVDSRXABS", "hPa", pvdsrxabs, candidate.pvdsrxabs)
        compareScalar("MDNORM", "Nm", mdnorm, candidate.mdnorm)
        compareMap("AccPed_trqEng1_MAP", "Nm", fullPedalMap, candidate.fullPedalMap)
        compareMap("KFMIOP", "%", kfmiop, candidate.kfmiop)
        compareMap("KFMIRL", "%", kfmirl, candidate.kfmirl)
        compareMap("KFLDRL", "%", kfldrl, candidate.kfldrl)
        compareMap("KFLDIMX", "%", kfldimx, candidate.kfldimx)
        compareMap(imxAmbOffsetName, "%", imxAmbOffset, candidate.imxAmbOffset)
        compareMap("KFLDRQ0", "", kfldrq0, candidate.kfldrq0)
        compareMap("KFLDRQ1", "", kfldrq1, candidate.kfldrq1)
        compareMap("KFLDRQ2", "", kfldrq2, candidate.kfldrq2)
        compareMap("LDRQ0DY", "", ldrq0dy, candidate.ldrq0dy)
        compareMap("LDRQ1DY", "", ldrq1dy, candidate.ldrq1dy)
        compareMap("LDRQ1ST", "", ldrq1st, candidate.ldrq1st)
        compareScalar("LDRQ0S", "", ldrq0s, candidate.ldrq0s)
        compareMap("KFURL", "%/hPa", kfurl, candidate.kfurl)
        compareMap("KFPRG", "hPa", kfprg, candidate.kfprg)
        compareMap("KLAF", "", klaf, candidate.klaf, cellTolerance = 1e-8)
        compareMap("KFWDKMSN", "%", kfwdkmsn, candidate.kfwdkmsn)
        compareMap("WDKUGDN", "%", wdkugdn, candidate.wdkugdn)
        compareScalar("KUMSRL", "kg/h per rpm per %", kumsrl, candidate.kumsrl)
        compareScalar("PSPVDKUG", "ratio", pspvdkug, candidate.pspvdkug)
        compareMap("KFPBRK", "", kfpbrk, candidate.kfpbrk)
        compareMap("MLHFM", "", mlhfm, candidate.mlhfm)
        compareScalar("KRKTE", "ms/%", krkte, candidate.krkte)
        compareScalar("KRKTE_PFI", "ms/%", krktePfi, candidate.krktePfi)
        compareScalar("KRKTE_GDI", "ms/%", krkteGdi, candidate.krkteGdi)
        compareMap("TVUB", "ms", tvub, candidate.tvub)
        compareMap("FKKVS", "", fkkvs, candidate.fkkvs)
        compareMap("KFKHFM", "", kfkhfm, candidate.kfkhfm)
        compareMap("PFI_SPLIT_WARM", "", pfiSplitWarm, candidate.pfiSplitWarm)
        compareMap("RKW", "", rkw, candidate.rkw)
        compareMap("KFLBTS", "λ", kflbts, candidate.kflbts)
        compareScalar("TABGBTS", "°C", tabgbts, candidate.tabgbts)
        compareMap("LAMFA", "λ", lamfa, candidate.lamfa)
        compareMap("KFZW", "°", kfzw, candidate.kfzw)
        compareMap("KFZWOP", "°", kfzwop, candidate.kfzwop)
        compareMap("KFZW2", "°", kfzw2, candidate.kfzw2)
        compareMap("KFZWOP2", "°", kfzwop2, candidate.kfzwop2)
        compareMap("KFZWWLNM", "°", kfzwwlnm, candidate.kfzwwlnm)
        compareMap("KFZWWLRL", "°", kfzwwlrl, candidate.kfzwwlrl)
        compareMap("FZWWLRLN", "", fzwwlrln, candidate.fzwwlrln)
        compareScalar("UMDYLDR", "hPa", umdyldr, candidate.umdyldr)
        compareMap("KFLDIOPU", "%", kfldiopu, candidate.kfldiopu)
        compareMap("KFLDIWL", "%", kfldiwl, candidate.kfldiwl)
        compareMap("LDDIMXN", "%", lddimxn, candidate.lddimxn)
        compareMap("LDDIMNN", "%", lddimnn, candidate.lddimnn)
        compareScalar("TVLDMX", "%", tvldmx, candidate.tvldmx)
        compareMap("KFDLULS", "hPa", kfdluls, candidate.kfdluls)
        compareScalar("TULV1", "s", tulv1, candidate.tulv1)
        compareMap("LDORXN", "%", ldorxn, candidate.ldorxn)
        compareMap("LDRXNZK", "%", ldrxnzk, candidate.ldrxnzk)
        compareMap("KFTARXZK", "", kftarxzk, candidate.kftarxzk)
        return changes
    }

    companion object {

        private val profileJson = Json { ignoreUnknownKeys = true }

        /** Loads the primary bundled profile for [platform] so headless runs resolve platform-specific XDF names. */
        fun defaultProfileFor(platform: EcuPlatform): ConfigurationProfile? {
            val resourcePath = ecu.registry.EcuModules.forPlatform(platform).simulator.defaultProfileResourcePath
            val stream = EcuCalibrationSnapshot::class.java.getResourceAsStream(resourcePath) ?: return null
            return runCatching {
                stream.bufferedReader().use { profileJson.decodeFromString(ConfigurationProfile.serializer(), it.readText()) }
            }.getOrNull()
        }

        /**
         * Builds a snapshot by parsing [binFile] with [definitions] and resolving slots from
         * [selectedMaps] (persisted in `car.json`), falling back to [profile] (defaults to the
         * bundled profile for [platform]) and dimension-safe standard Bosch map matching.
         */
        fun fromBin(
            binFile: File,
            definitions: List<TableDefinition>,
            platform: EcuPlatform,
            label: String = binFile.name,
            profile: ConfigurationProfile? = defaultProfileFor(platform),
            displacementLiters: Double = profile?.primaryFueling?.displacement
                ?: ecu.registry.EcuModules.forPlatform(platform).physics.defaultDisplacementLiters,
            cylinders: Int = profile?.primaryFueling?.numCylinders
                ?: ecu.registry.EcuModules.forPlatform(platform).physics.defaultCylinders,
            ds1MapSwitchLabel: String = "Gasoline 0",
            hack5120: Boolean? = null,
            selectedMaps: Map<String, MapAssignment> = emptyMap()
        ): EcuCalibrationSnapshot {
            val mapList = FileInputStream(binFile).use { BinParser.parseToList(it, definitions) }
            return fromMapList(
                mapList = mapList,
                platform = platform,
                label = label,
                binFile = binFile,
                profile = profile,
                displacementLiters = displacementLiters,
                cylinders = cylinders,
                ds1MapSwitchLabel = ds1MapSwitchLabel,
                hack5120 = hack5120,
                selectedMaps = selectedMaps
            )
        }

        /**
         * Builds a snapshot from an already-parsed [mapList] using explicit [selectedMaps]
         * plus [profile] and dimension-safe name fallbacks.
         */
        fun fromMapList(
            mapList: List<Pair<TableDefinition, Map3d>>,
            platform: EcuPlatform,
            label: String,
            binFile: File? = null,
            profile: ConfigurationProfile? = defaultProfileFor(platform),
            displacementLiters: Double = profile?.primaryFueling?.displacement
                ?: ecu.registry.EcuModules.forPlatform(platform).physics.defaultDisplacementLiters,
            cylinders: Int = profile?.primaryFueling?.numCylinders
                ?: ecu.registry.EcuModules.forPlatform(platform).physics.defaultCylinders,
            ds1MapSwitchLabel: String = "Gasoline 0",
            hack5120: Boolean? = null,
            selectedMaps: Map<String, MapAssignment> = emptyMap()
        ): EcuCalibrationSnapshot {
            val ecuModule = ecu.registry.EcuModules.forPlatform(platform)
            val effectiveHack5120 = ecuModule.workflow.capabilities.has5120Hack &&
                (hack5120 ?: (domain.model.me7.Hack5120Mode.detectHintFromBin(mapList) != null))
            fun scaleZ(m: Map3d, factor: Double): Map3d = Map3d(
                m.xAxis.copyOf(),
                m.yAxis.copyOf(),
                Array(m.zAxis.size) { r -> Array(m.zAxis[r].size) { c -> m.zAxis[r][c] * factor } }
            )
            fun scaleX(m: Map3d, factor: Double): Map3d = Map3d(
                Array(m.xAxis.size) { i -> m.xAxis[i] * factor },
                m.yAxis.copyOf(),
                Array(m.zAxis.size) { r -> m.zAxis[r].copyOf() }
            )
            fun isCodewordOrSwitch(d: TableDefinition): Boolean {
                val n = d.tableName.lowercase()
                return n.contains("code word") || n.contains("codeword") || n.startsWith("cw")
            }

            fun isAxisView(d: TableDefinition): Boolean {
                val n = d.tableName.trim().lowercase()
                val desc = d.tableDescription.trim().lowercase()
                return desc == "x axis" || desc == "y axis" ||
                    n.startsWith("axis:") || n.endsWith(" axis") ||
                    n.contains(" addr") || n.contains(" x nmot") || n.contains(" y nmot")
            }

            fun byProfilePair(key: String): Pair<TableDefinition, Map3d>? {
                val ref: MapDefinitionRef = profile?.mapDefinitions?.get(key) ?: return null
                val exact = mapList.firstOrNull { (d, m) ->
                    !isCodewordOrSwitch(d) && !isAxisView(d) &&
                        d.tableName == ref.tableName &&
                        (ref.tableDescription.isEmpty() || d.tableDescription == ref.tableDescription) &&
                        (ref.unit.isEmpty() || d.zAxis.unit == ref.unit) &&
                        m.zAxis.isNotEmpty()
                }
                if (exact != null) return exact
                return mapList.firstOrNull { (d, m) ->
                    !isCodewordOrSwitch(d) && !isAxisView(d) &&
                        d.tableName.equals(ref.tableName, ignoreCase = true) && m.zAxis.isNotEmpty()
                }
            }

            fun byProfile(key: String): Map3d? = byProfilePair(key)?.second

            fun byName2dPair(vararg names: String): Pair<TableDefinition, Map3d>? {
                fun is2d(m: Map3d) = m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
                for (name in names) {
                    val exact = mapList.firstOrNull { (d, m) ->
                        (d.tableName.equals(name, ignoreCase = true) ||
                            d.tableName.endsWith(".$name", ignoreCase = true)) &&
                            is2d(m) && !isCodewordOrSwitch(d) && !isAxisView(d)
                    }
                    if (exact != null) return exact
                }
                for (name in names) {
                    val contains = mapList.firstOrNull { (d, m) ->
                        !isCodewordOrSwitch(d) && !isAxisView(d) && is2d(m) &&
                            (d.tableName.contains(name, ignoreCase = true) ||
                                d.tableDescription.contains(name, ignoreCase = true))
                    }
                    if (contains != null) return contains
                }
                return null
            }

            fun byName2d(vararg names: String): Map3d? = byName2dPair(*names)?.second

            fun byNameAnyPair(vararg names: String): Pair<TableDefinition, Map3d>? {
                for (name in names) {
                    val exact = mapList.firstOrNull { (d, m) ->
                        d.tableName.equals(name, ignoreCase = true) && m.zAxis.isNotEmpty() && !isCodewordOrSwitch(d) && !isAxisView(d)
                    }
                    if (exact != null) return exact
                }
                for (name in names) {
                    val contains = mapList.firstOrNull { (d, m) ->
                        !isCodewordOrSwitch(d) && !isAxisView(d) && m.zAxis.isNotEmpty() &&
                            (d.tableName.contains(name, ignoreCase = true) ||
                                d.tableDescription.contains(name, ignoreCase = true))
                    }
                    if (contains != null) return contains
                }
                return null
            }

            fun byNameAny(vararg names: String): Map3d? = byNameAnyPair(*names)?.second

            fun byScalar(
                vararg names: String,
                preferUnitContains: String? = null,
                excludeContains: String? = null
            ): Map3d? {
                fun isScalar(m: Map3d) = m.zAxis.size == 1 && (m.zAxis.firstOrNull()?.size ?: 0) == 1
                fun isAllowed(d: TableDefinition) = !isCodewordOrSwitch(d) && (
                    excludeContains == null || (
                        !d.tableName.contains(excludeContains, ignoreCase = true) &&
                            !d.tableDescription.contains(excludeContains, ignoreCase = true)
                        )
                    )
                if (preferUnitContains != null) {
                    for (name in names) {
                        val preferred = mapList.firstOrNull { (d, m) ->
                            d.tableName.equals(name, ignoreCase = true) && isScalar(m) && isAllowed(d) &&
                                d.zAxis.unit.contains(preferUnitContains, ignoreCase = true)
                        }?.second
                        if (preferred != null) return preferred
                    }
                }
                for (name in names) {
                    val exact = mapList.firstOrNull { (d, m) ->
                        d.tableName.equals(name, ignoreCase = true) && isScalar(m) && isAllowed(d)
                    }?.second
                    if (exact != null) return exact
                }
                for (name in names) {
                    val contains = mapList.firstOrNull { (d, m) ->
                        isAllowed(d) && isScalar(m) &&
                            (d.tableName.contains(name, ignoreCase = true) ||
                                d.tableDescription.contains(name, ignoreCase = true))
                    }?.second
                    if (contains != null) return contains
                }
                return null
            }

            fun byBoschSymbolPair(
                vararg symbols: String,
                require2d: Boolean = false,
                requireScalar: Boolean = false,
                preferNameContains: String? = null
            ): Pair<TableDefinition, Map3d>? {
                fun dimsOk(m: Map3d): Boolean = when {
                    requireScalar -> m.zAxis.size == 1 && (m.zAxis.firstOrNull()?.size ?: 0) == 1
                    require2d -> m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
                    else -> m.zAxis.isNotEmpty() && (m.zAxis.firstOrNull()?.size ?: 0) >= 1
                }
                fun matchesSymbol(d: TableDefinition, sym: String): Boolean {
                    val tn = d.tableName.trim()
                    val td = d.tableDescription.trim()
                    return tn.equals(sym, ignoreCase = true) ||
                        tn.startsWith("$sym ", ignoreCase = true) ||
                        tn.startsWith("$sym(", ignoreCase = true) ||
                        tn.startsWith("${sym}_", ignoreCase = true) ||
                        tn.contains("($sym)", ignoreCase = true) ||
                        td.equals(sym, ignoreCase = true) ||
                        td.startsWith("$sym ", ignoreCase = true) ||
                        td.startsWith("$sym[", ignoreCase = true)
                }
                for (sym in symbols) {
                    val candidates = mapList.filter { (d, m) ->
                        !isCodewordOrSwitch(d) && !isAxisView(d) && dimsOk(m) && matchesSymbol(d, sym)
                    }
                    if (candidates.isEmpty()) continue
                    if (preferNameContains != null) {
                        candidates.firstOrNull { (d, _) ->
                            d.tableName.contains(preferNameContains, ignoreCase = true)
                        }?.let { return it }
                    }
                    return candidates.first()
                }
                return null
            }

            fun byBoschSymbol(
                vararg symbols: String,
                require2d: Boolean = false,
                requireScalar: Boolean = false,
                preferNameContains: String? = null
            ): Map3d? = byBoschSymbolPair(
                *symbols,
                require2d = require2d,
                requireScalar = requireScalar,
                preferNameContains = preferNameContains
            )?.second

            fun findLdrxn(): Map3d? {
                val candidates = mapList.filter { (d, m) ->
                    if (isCodewordOrSwitch(d) || isAxisView(d) || m.zAxis.isEmpty()) return@filter false
                    val tn = d.tableName.trim()
                    if (tn.contains("LDRXNZK", ignoreCase = true)) return@filter false
                    tn.equals("LDRXN", ignoreCase = true) ||
                        tn.startsWith("LDRXN ", ignoreCase = true) ||
                        tn.startsWith("LDRXN(", ignoreCase = true) ||
                        tn.startsWith("LDRXN_", ignoreCase = true) ||
                        tn.startsWith("[LDRXN]", ignoreCase = true) ||
                        tn.contains("(LDRXN)", ignoreCase = true) ||
                        tn.contains("(LDXRN)", ignoreCase = true)
                }
                if (candidates.isEmpty()) return null
                // Exclude PSI / bar display aliases (many 5120 XDFs define both % load and (PSI) views)
                val nonPressureAliases = candidates.filterNot { (d, _) ->
                    d.tableDescription.contains("psi", ignoreCase = true) ||
                        d.zAxis.unit.contains("psi", ignoreCase = true) ||
                        d.zAxis.unit.equals("bar", ignoreCase = true) ||
                        d.tableDescription.contains("(bar)", ignoreCase = true)
                }.ifEmpty { candidates }
                fun maxZ(m: Map3d) = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
                // Prefer relative-load (%) with largest numeric scale (~120..400% vs ~15..55 PSI)
                val pctUnit = nonPressureAliases.filter { (d, _) -> d.zAxis.unit.contains("%") }
                if (pctUnit.isNotEmpty()) return pctUnit.maxByOrNull { (_, m) -> maxZ(m) }?.second
                return nonPressureAliases.maxByOrNull { (_, m) -> maxZ(m) }?.second
            }

            fun scalar(map: Map3d?): Double? =
                map?.zAxis?.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() && it > 0.0 }

            fun bySlot(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
                MapSlotResolver.resolve(selectedMaps[slot.storageKey], mapList)

            val rawKfmiopPair = bySlot(CalibrationMapSlot.KFMIOP)
                ?: mapList.firstOrNull { (d, m) -> (d.tableName.equals("KFMIOP", true) || d.tableName.equals("KFLMIOP", true)) && m.zAxis.size >= 2 }
                ?: byProfilePair("KFMIOP")
                ?: byName2dPair("KFMIOP", "KFLMIOP", "Opt eng tq")
            val rawKfmiop = rawKfmiopPair?.second
            val kfmiop = rawKfmiop?.let {
                val swap = ecuModule.physics.isKfmiopStoredRpmOnX(rawKfmiopPair?.first)
                ecu.api.KfmiopAxisOrientation.normalize(it, swap)
            }
            val kfmirl = bySlot(CalibrationMapSlot.KFMIRL)?.second ?: byProfile("KFMIRL") ?: byName2d("KFMIRL", "Tgt filling")
            val ldrxn = byProfile("LDRXN") ?: findLdrxn()
            val fallbackKfldhbn = bySlot(CalibrationMapSlot.KFLDHBN)?.second ?: byProfile("KFLDHBN") ?: byBoschSymbol("KFLDHBN", require2d = true)
            val rawKfurlPair = bySlot(CalibrationMapSlot.KFURL)
                ?: mapList.firstOrNull { (d, m) -> d.tableName.equals("KFURL", ignoreCase = true) && m.zAxis.isNotEmpty() }
            val fallbackKfurl = rawKfurlPair?.second ?: byProfile("KFURL") ?: byNameAny("KFURL")
            val rawKfprgPair = bySlot(CalibrationMapSlot.KFPRG)
                ?: mapList.firstOrNull { (d, m) -> d.tableName.equals("KFPRG", ignoreCase = true) && m.zAxis.isNotEmpty() }
            val fallbackKfprg = rawKfprgPair?.second ?: byProfile("KFPRG") ?: byNameAny("KFPRG")
            val kfpbrk = bySlot(CalibrationMapSlot.KFPBRK)?.second ?: byProfile("KFPBRK") ?: byName2d("KFPBRK")
            val fallbackKfldrl = bySlot(CalibrationMapSlot.KFLDRL)?.second ?: byProfile("KFLDRL") ?: byName2d("KFLDRL")
            val fallbackKfldimx = (bySlot(CalibrationMapSlot.KFLDIMX) ?: byProfilePair("KFLDIMX") ?: byName2dPair("KFLDIMX"))?.second
            val fallbackKfldrq0 = bySlot(CalibrationMapSlot.KFLDRQ0)?.second ?: byProfile("KFLDRQ0") ?: byName2d("KFLDRQ0")
            val fallbackKfldrq1 = bySlot(CalibrationMapSlot.KFLDRQ1)?.second ?: byProfile("KFLDRQ1") ?: byName2d("KFLDRQ1")
            val fallbackKfldrq2 = bySlot(CalibrationMapSlot.KFLDRQ2)?.second ?: byProfile("KFLDRQ2") ?: byName2d("KFLDRQ2")
            val mlhfm = bySlot(CalibrationMapSlot.MLHFM)?.second ?: byProfile("MLHFM") ?: byNameAny("MLHFM")
            val krkteMap = bySlot(CalibrationMapSlot.KRKTE)?.second ?: byProfile("KRKTE") ?: byProfile("KRKATE") ?: byScalar("KRKTE", "KRKATE", preferUnitContains = "ms")
            val krktePfiMap = bySlot(CalibrationMapSlot.KRKTE_PFI)?.second ?: byProfile("KRKTE_PFI") ?: byScalar("KRKTE_PFI", "KRKATEPFI", preferUnitContains = "ms")
            val krkteGdiMap = bySlot(CalibrationMapSlot.KRKTE_GDI)?.second ?: byProfile("KRKTE_GDI") ?: byScalar("KRKTE_GDI", "KRKATE", preferUnitContains = "ms", excludeContains = "KRKATEPFI")
            val tvub = bySlot(CalibrationMapSlot.TVUB_PFI)?.second ?: byProfile("TVUB_PFI") ?: byNameAny("TVUB", "TVUBAT")
            val fkkvsPair = byBoschSymbolPair("FKKVS", require2d = true)
            val fkkvs = fkkvsPair?.let { (def, map) -> FkkvsAnalyzer.onEcuTimes(def, map) }
            val kfkhfm = byBoschSymbol("KFKHFM", require2d = true) ?: byName2d("KFKHFM")
            val fallbackLamfa = byBoschSymbol("LAMFA", require2d = true)
            val kfzwop = bySlot(CalibrationMapSlot.KFZWOP)?.second ?: byProfile("KFZWOP") ?: byName2d("KFZWOP", "TrqMod_agOpt_GM", "TrqMod_agOptGDI_GM")

            val context = ecu.api.EcuMapCatalog.SnapshotResolutionContext(
                    mapList = mapList,
                    effectiveHack5120 = effectiveHack5120,
                    ds1MapSwitchLabel = ds1MapSwitchLabel,
                    bySlot = ::bySlot,
                    byProfile = ::byProfile,
                    byProfilePair = ::byProfilePair,
                    byName2d = { names -> byName2d(*names.toTypedArray()) },
                    byName2dPair = { names -> byName2dPair(*names.toTypedArray()) },
                    byNameAnyPair = { names -> byNameAnyPair(*names.toTypedArray()) },
                    byBoschSymbol = { syms, req2d, reqScalar, pref ->
                        byBoschSymbol(*syms.toTypedArray(), require2d = req2d, requireScalar = reqScalar, preferNameContains = pref)
                    },
                    byBoschSymbolPair = { syms, req2d, reqScalar, pref ->
                        byBoschSymbolPair(*syms.toTypedArray(), require2d = req2d, requireScalar = reqScalar, preferNameContains = pref)
                    },
                    scalar = ::scalar,
                    scaleZ = ::scaleZ,
                    scaleX = ::scaleX,
                    isCodewordOrSwitch = ::isCodewordOrSwitch,
                    isAxisView = ::isAxisView,
                    // The Lambda Target page's rule, judged here from the definition and the BIN.
                    ds1SwitchTables = !ecuModule.writeTargetPolicy.supportsMapSwitching || mapList.map { it.first }.let { definitions ->
                        CalibrationPlatformService.definition(platform, definitions) != CalibrationPlatform.STOCK &&
                            CalibrationPlatformService.binary(platform, binFile, definitions) != CalibrationPlatform.STOCK
                    }
                )
            val (extras, catalogSources) = (ecuModule.mapCatalog as? SourcedMapCatalog)?.resolveWithSources(context)
                ?: (ecuModule.mapCatalog.resolveSnapshotExtras(context) to emptyMap())
            val kfldhbn = extras.kfldhbn ?: fallbackKfldhbn
            val kfurl = extras.kfurl ?: fallbackKfurl
            val kfprg = extras.kfprg ?: fallbackKfprg
            val kfldrl = if (extras.kfldrlAuthoritative) extras.kfldrl else (extras.kfldrl ?: fallbackKfldrl)
            val kfldimx = extras.kfldimx ?: fallbackKfldimx
            val kfldrq0 = extras.kfldrq0 ?: fallbackKfldrq0
            val kfldrq1 = extras.kfldrq1 ?: fallbackKfldrq1
            val kfldrq2 = extras.kfldrq2 ?: fallbackKfldrq2
            val lamfa = if (extras.lamfaAuthoritative) extras.lamfa else (extras.lamfa ?: fallbackLamfa)
            val kftarx = extras.kftarx
            val kffwtbr = extras.kffwtbr
            val fwftbrta = extras.fwftbrta
            val klmdmxnmot = extras.klmdmxnmot
            val kfmdrlmxnmot = extras.kfmdrlmxnmot
            val kfrlxtsrn = extras.kfrlxtsrn
            val kfvntuxs = extras.kfvntuxs
            val kfvvtvatu = extras.kfvvtvatu
            val pvdsrxabs = extras.pvdsrxabs
            val mdnorm = extras.mdnorm
            val fullPedalMap = extras.fullPedalMap
            val ds1BoostTarget = extras.ds1BoostTarget
            val imxAmbOffset = extras.imxAmbOffset
            val ldrq0dy = extras.ldrq0dy
            val ldrq1dy = extras.ldrq1dy
            val ldrq1st = extras.ldrq1st
            val ldrq0s = extras.ldrq0s
            val pfiSplitWarm = extras.pfiSplitWarm
            val rkw = extras.rkw
            val kflbts = extras.kflbts
            val tabgbts = extras.tabgbts
            val kfzw = extras.kfzw

            // Only the maps this family's simulated functions read.
            val reads = (ecuModule.simulator as? SimulatedEcu)
                ?.let { it.inputs().toSet() - it.unread() }.orEmpty()
            fun symbolPairFor(input: SimulatorInput, require2d: Boolean = false, requireScalar: Boolean = false) =
                if (input !in reads) null
                else byBoschSymbolPair(input.boschName, require2d = require2d, requireScalar = requireScalar)

            fun scalarOf(pair: Pair<TableDefinition, Map3d>?): Double? =
                pair?.second?.zAxis?.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

            // UMDYLDR is a pressure: a definition holds it at the stock scale (10 hPa a count), at the 5120 hack's
            // (20 hPa), or both at one address.
            val umdyldrPair = if (SimulatorInput.UMDYLDR !in reads) null else {
                val views = mapList.filter { (d, m) ->
                    !isCodewordOrSwitch(d) && !isAxisView(d) && m.zAxis.size == 1 && m.zAxis[0].size == 1 &&
                        d.tableName.trim().substringBefore(' ').equals("UMDYLDR", ignoreCase = true)
                }
                val slope = { view: Pair<TableDefinition, Map3d> -> Hack5120Mode.linearSlope(view.first.zAxis) ?: 0.0 }
                if (effectiveHack5120) views.maxByOrNull(slope) else views.minByOrNull(slope)
            }
            val umdyldr = scalarOf(umdyldrPair)?.let { raw ->
                val slope = Hack5120Mode.linearSlope(umdyldrPair?.first?.zAxis)
                if (effectiveHack5120 && slope != null && abs(slope - 10.0) <= 0.1) raw * 2.0 else raw
            }

            val kfldiopuPair = symbolPairFor(SimulatorInput.KFLDIOPU, require2d = true)
            val kfldiopu = kfldiopuPair?.second?.let { map ->
                val pressureOnX = !isRpmOnXAxis(map)
                val top = (if (pressureOnX) map.xAxis else map.yAxis).maxOrNull() ?: 0.0
                // Ambient pressure: a 5120 view of the axis reads double, a stock view of a halved axis half.
                val factor = when {
                    top > 1200.0 -> 0.5
                    effectiveHack5120 && top < 600.0 -> 2.0
                    else -> 1.0
                }
                when {
                    factor == 1.0 -> map
                    pressureOnX -> scaleX(map, factor)
                    else -> Map3d(map.xAxis.copyOf(), Array(map.yAxis.size) { map.yAxis[it] * factor }, map.zAxis)
                }
            }

            val kfldiwlPair = symbolPairFor(SimulatorInput.KFLDIWL, require2d = true)
            val lddimxnPair = symbolPairFor(SimulatorInput.LDDIMXN)
            val lddimnnPair = symbolPairFor(SimulatorInput.LDDIMNN)
            val tvldmxPair = symbolPairFor(SimulatorInput.TVLDMX, requireScalar = true)

            val runMaps = if (SimulatorInput.KFDLULS !in reads || mapList.isEmpty()) null
            else BoostRunMaps.resolve(mapList, mapList.first(), effectiveHack5120)
            val cut = runMaps?.cut?.takeIf { it.symbol == "KFDLULS" && it.kind != BoostRunMaps.CutKind.UNKNOWN_AXIS }
            val kfdluls = if (cut == null) null else {
                val scale = boostRunCutScale(runMaps, effectiveHack5120)
                val axisScale = boostRunCutAxisScale(runMaps, effectiveHack5120)
                if (!scale.isFinite() || axisScale == null) null else {
                    val scaled = scaleZ(cut.table.second, scale)
                    // The requested-pressure axis is the one that is not engine speed.
                    val pressureOnX = if (cut.kind == BoostRunMaps.CutKind.OVER_REQUEST_BY_REQUEST) scaled.xAxis.size > 1
                    else !isRpmOnXAxis(scaled)
                    if (pressureOnX) scaleX(scaled, axisScale)
                    else Map3d(scaled.xAxis, Array(scaled.yAxis.size) { scaled.yAxis[it] * axisScale }, scaled.zAxis)
                }
            }
            val tulv1Pair = symbolPairFor(SimulatorInput.TULV1, requireScalar = true)

            val ldrxnzkPair = if (SimulatorInput.LDRXNZK !in reads) null
            else Me7ProtectionMaps.resolve(mapList, Me7ProtectionMaps.Me7MapSpec.LDRXNZK, hack5120 = effectiveHack5120)
            val kftarxzkPair = symbolPairFor(SimulatorInput.KFTARXZK, require2d = true)

            fun tableOf(input: SimulatorInput, map: Map3d?): Pair<TableDefinition, Map3d>? =
                if (map == null) null else catalogSources[input] ?: mapList.firstOrNull { it.second === map }
            val kfzw2Pair = if (SimulatorInput.KFZW2 !in reads) null
            else CamTiming.switched(tableOf(SimulatorInput.KFZW, kfzw), mapList)
            val kfzwop2Pair = if (SimulatorInput.KFZWOP2 !in reads) null
            else CamTiming.switched(tableOf(SimulatorInput.KFZWOP, kfzwop), mapList)

            val kfzwwlnmPair = symbolPairFor(SimulatorInput.KFZWWLNM, require2d = true)
            val kfzwwlrlPair = symbolPairFor(SimulatorInput.KFZWWLRL, require2d = true)
            // Held as x = coolant, y = load.
            val kfzwwlrl = kfzwwlrlPair?.let { (def, map) ->
                ecu.api.KfmiopAxisOrientation.normalize(map, def.yAxis?.unit?.contains("C") == true)
            }
            val fzwwlrlnPair = symbolPairFor(SimulatorInput.FZWWLRLN, require2d = true)

            val krkte = if (extras.krkteAuthoritative) extras.krkte else (extras.krkte ?: scalar(krkteMap))
            val krktePfi = if (extras.krkteAuthoritative) extras.krktePfi else (extras.krktePfi ?: scalar(krktePfiMap))
            val krkteGdi = if (extras.krkteAuthoritative) extras.krkteGdi else (extras.krkteGdi ?: scalar(krkteGdiMap))

            val sources = mutableMapOf<SimulatorInput, CoverageSource.FromBin>()
            fun sourced(input: SimulatorInput, pair: Pair<TableDefinition, Map3d>?) {
                val definition = pair?.first ?: return
                sources[input] = CoverageSource.FromBin(
                    definition.tableName,
                    definition.zAxis.address.toLong().takeUnless { definition.kpAddressNote }
                )
            }
            // A constant is a number by the time it gets here: its definition is the one holding that number under its name.
            fun sourcedScalar(input: SimulatorInput, value: Double?) {
                if (value == null) return
                sourced(input, catalogSources[input] ?: mapList.firstOrNull { (d, m) ->
                    d.tableName.startsWith(input.boschName, ignoreCase = true) && scalar(m) == value
                })
            }

            listOf(
                SimulatorInput.LDRXN to ldrxn,
                SimulatorInput.KFTARX to kftarx,
                SimulatorInput.KFMIRL to kfmirl,
                SimulatorInput.KLMDMXNMOT to klmdmxnmot,
                SimulatorInput.KFMDRLMXNMOT to kfmdrlmxnmot,
                SimulatorInput.ACCPED_FULL_PEDAL to fullPedalMap,
                SimulatorInput.KFRLXTSRN to kfrlxtsrn,
                SimulatorInput.KFLDHBN to kfldhbn,
                SimulatorInput.KFVNTUXS to kfvntuxs,
                SimulatorInput.KFVVTVATU to kfvvtvatu,
                SimulatorInput.DS1_BOOST_TARGET to ds1BoostTarget,
                SimulatorInput.KFURL to kfurl,
                SimulatorInput.KFPRG to kfprg,
                SimulatorInput.KLAF to extras.klaf,
                SimulatorInput.KFWDKMSN to extras.kfwdkmsn,
                SimulatorInput.WDKUGDN to extras.wdkugdn,
                SimulatorInput.KFPBRK to kfpbrk,
                SimulatorInput.KFFWTBR to kffwtbr,
                SimulatorInput.FWFTBRTA to fwftbrta,
                SimulatorInput.KFLDRL to kfldrl,
                SimulatorInput.KFLDIMX to kfldimx,
                SimulatorInput.LDIATA to imxAmbOffset,
                SimulatorInput.KFLDRQ0 to (kfldrq0 ?: ldrq0dy),
                SimulatorInput.KFLDRQ1 to (kfldrq1 ?: ldrq1dy),
                SimulatorInput.KFLDRQ2 to kfldrq2,
                SimulatorInput.LDRQ1ST to ldrq1st,
                SimulatorInput.MLHFM to mlhfm,
                SimulatorInput.TVUB to tvub,
                SimulatorInput.KFKHFM to kfkhfm,
                SimulatorInput.RKW to rkw,
                SimulatorInput.PFI_SPLIT to pfiSplitWarm,
                SimulatorInput.LAMFA to lamfa,
                SimulatorInput.KFLBTS to kflbts,
                SimulatorInput.KFZW to kfzw,
                SimulatorInput.KFZWOP to kfzwop
            ).forEach { (input, map) -> sourced(input, tableOf(input, map)) }
            sourced(SimulatorInput.KFMIOP, rawKfmiopPair)
            sourced(SimulatorInput.FKKVS, fkkvsPair)
            sourcedScalar(SimulatorInput.MDNORM, mdnorm)
            sourced(SimulatorInput.KUMSRL, catalogSources[SimulatorInput.KUMSRL])
            sourced(SimulatorInput.PSPVDKUG, catalogSources[SimulatorInput.PSPVDKUG])
            sourced(SimulatorInput.LDORXN, catalogSources[SimulatorInput.LDORXN])
            sourcedScalar(SimulatorInput.PVDSRXABS, pvdsrxabs)
            sourcedScalar(SimulatorInput.LDRQ0S, ldrq0s)
            sourcedScalar(SimulatorInput.TABGBTS, tabgbts)
            sourcedScalar(SimulatorInput.KRKTE, krktePfi ?: krkte ?: krkteGdi)
            sourcedScalar(SimulatorInput.KRKTE_PFI, krktePfi)
            sourcedScalar(SimulatorInput.KRKTE_GDI, krkteGdi)
            if (SimulatorInput.KRKTE !in sources) {
                (sources[SimulatorInput.KRKTE_PFI] ?: sources[SimulatorInput.KRKTE_GDI])?.let { sources[SimulatorInput.KRKTE] = it }
            }
            sourced(SimulatorInput.UMDYLDR, umdyldrPair)
            sourced(SimulatorInput.KFLDIOPU, kfldiopuPair)
            sourced(SimulatorInput.KFLDIWL, kfldiwlPair)
            sourced(SimulatorInput.LDDIMXN, lddimxnPair)
            sourced(SimulatorInput.LDDIMNN, lddimnnPair)
            sourced(SimulatorInput.TVLDMX, tvldmxPair)
            sourced(SimulatorInput.KFDLULS, if (kfdluls == null) null else cut?.table)
            sourced(SimulatorInput.TULV1, tulv1Pair)
            sourced(SimulatorInput.LDRXNZK, ldrxnzkPair)
            sourced(SimulatorInput.KFTARXZK, kftarxzkPair)
            sourced(SimulatorInput.KFZW2, kfzw2Pair)
            sourced(SimulatorInput.KFZWOP2, kfzwop2Pair)
            sourced(SimulatorInput.KFZWWLNM, kfzwwlnmPair)
            sourced(SimulatorInput.KFZWWLRL, kfzwwlrlPair)
            sourced(SimulatorInput.FZWWLRLN, fzwwlrlnPair)

            return EcuCalibrationSnapshot(
                label = label,
                platform = platform,
                binFile = binFile,
                kfmiop = kfmiop,
                kfmirl = kfmirl,
                ldrxn = ldrxn,
                kfldhbn = kfldhbn,
                kftarx = kftarx,
                kffwtbr = kffwtbr,
                fwftbrta = fwftbrta,
                klmdmxnmot = klmdmxnmot,
                kfmdrlmxnmot = kfmdrlmxnmot,
                kfrlxtsrn = kfrlxtsrn,
                kfvntuxs = kfvntuxs,
                kfvvtvatu = kfvvtvatu,
                pvdsrxabs = pvdsrxabs,
                mdnorm = mdnorm,
                fullPedalMap = fullPedalMap,
                ds1BoostTarget = ds1BoostTarget,
                kfurl = kfurl,
                kfprg = kfprg,
                kfpbrk = kfpbrk,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                imxAmbOffset = imxAmbOffset,
                imxAmbOffsetName = extras.imxAmbOffsetName,
                kfldrq0 = kfldrq0,
                kfldrq1 = kfldrq1,
                kfldrq2 = kfldrq2,
                ldrq0dy = ldrq0dy,
                ldrq1dy = ldrq1dy,
                ldrq1st = ldrq1st,
                ldrq0s = ldrq0s,
                mlhfm = mlhfm,
                krkte = krkte,
                krktePfi = krktePfi,
                krkteGdi = krkteGdi,
                tvub = tvub,
                fkkvs = fkkvs,
                kfkhfm = kfkhfm,
                pfiSplitWarm = pfiSplitWarm,
                rkw = rkw,
                kflbts = kflbts,
                tabgbts = tabgbts,
                lamfa = lamfa,
                kfzw = kfzw,
                kfzwop = kfzwop,
                displacementLiters = displacementLiters,
                cylinders = cylinders,
                ds1MapSwitchLabel = ds1MapSwitchLabel.takeIf { ecuModule.writeTargetPolicy.supportsMapSwitching },
                slotKrktePfi = extras.slotKrktePfi,
                slotKrkteGdi = extras.slotKrkteGdi,
                kfldimxIsRelativePressure = extras.kfldimxIsRelativePressure,
                umdyldr = umdyldr,
                kfldiopu = kfldiopu,
                kfldiwl = kfldiwlPair?.second,
                lddimxn = lddimxnPair?.second,
                lddimnn = lddimnnPair?.second,
                tvldmx = scalarOf(tvldmxPair)?.takeIf { it in 1.0..100.0 },
                kfdluls = kfdluls,
                tulv1 = scalarOf(tulv1Pair),
                ldrxnzk = ldrxnzkPair?.second,
                kftarxzk = kftarxzkPair?.second,
                kfzw2 = kfzw2Pair?.second,
                kfzwop2 = kfzwop2Pair?.second,
                kfzwwlnm = kfzwwlnmPair?.second,
                kfzwwlrl = kfzwwlrl,
                fzwwlrln = fzwwlrlnPair?.second,
                sources = sources,
                klaf = extras.klaf,
                kfwdkmsn = extras.kfwdkmsn,
                wdkugdn = extras.wdkugdn,
                kumsrl = extras.kumsrl,
                pspvdkug = extras.pspvdkug,
                kfprgUsableForThrottle = extras.kfprgUsableForThrottle,
                ldorxn = extras.ldorxn,
            )
        }

        /** Heuristic: RPM axis reaches higher numeric values (~5000–7500) than load/torque/pressure/WGDC. */
        fun isRpmOnXAxis(map: Map3d): Boolean {
            if (map.xAxis.size <= 1) return false
            if (map.yAxis.size <= 1) return true
            val xMax = map.xAxis.maxOrNull() ?: 0.0
            val yMax = map.yAxis.maxOrNull() ?: 0.0
            return xMax > yMax
        }

        fun lookupByRpmAndSecondary(map: Map3d, rpm: Double, secondary: Double): Double {
            if (map.xAxis.size <= 1 && map.yAxis.size <= 1) {
                return map.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
            }
            if (map.xAxis.size <= 1) {
                val values = Array(map.zAxis.size) { map.zAxis[it][0] }
                val axis = map.yAxis
                val query = if ((axis.maxOrNull() ?: 0.0) >= 2000.0) rpm else secondary
                return interpolate1d(axis, values, query)
            }
            if (map.yAxis.size <= 1) {
                val values = map.zAxis[0]
                val axis = map.xAxis
                val query = if ((axis.maxOrNull() ?: 0.0) >= 2000.0) rpm else secondary
                return interpolate1d(axis, values, query)
            }
            return if (isRpmOnXAxis(map)) {
                map.lookup(rpm, secondary)
            } else {
                map.lookup(secondary, rpm)
            }
        }

        /** The value at [query] of a curve stored as one row or one column; null for a table that is neither. */
        fun lookup1d(map: Map3d, query: Double): Double? = when {
            map.zAxis.isEmpty() || map.zAxis[0].isEmpty() -> null
            map.xAxis.size > 1 && map.zAxis.size == 1 -> interpolate1d(map.xAxis, map.zAxis[0], query)
            map.yAxis.size > 1 && map.zAxis[0].size == 1 -> interpolate1d(map.yAxis, Array(map.zAxis.size) { map.zAxis[it][0] }, query)
            else -> null
        }

        fun lookup1dByRpm(map: Map3d, rpm: Double): Double? {
            if (map.zAxis.isEmpty()) return null
            return when {
                map.yAxis.size > 1 && map.xAxis.size <= 1 ->
                    interpolate1d(map.yAxis, Array(map.zAxis.size) { map.zAxis[it][0] }, rpm)
                map.xAxis.size > 1 && map.yAxis.size <= 1 ->
                    interpolate1d(map.xAxis, map.zAxis[0], rpm)
                map.xAxis.size <= 1 && map.yAxis.size <= 1 ->
                    map.zAxis[0].firstOrNull()
                else -> lookupByRpmAndSecondary(map, rpm, 0.0)
            }
        }

        fun interpolate1d(axis: Array<Double>, values: Array<Double>, query: Double): Double {
            val n = minOf(axis.size, values.size)
            if (n == 0) return Double.NaN
            if (n == 1) return values[0]
            val ascending = axis[n - 1] >= axis[0]
            if (ascending) {
                if (query <= axis[0]) return values[0]
                if (query >= axis[n - 1]) return values[n - 1]
                for (i in 0 until n - 1) {
                    val x0 = axis[i]
                    val x1 = axis[i + 1]
                    if (query in x0..x1) {
                        val span = x1 - x0
                        return if (span == 0.0) values[i] else values[i] + (values[i + 1] - values[i]) * ((query - x0) / span)
                    }
                }
                return values[n - 1]
            } else {
                if (query >= axis[0]) return values[0]
                if (query <= axis[n - 1]) return values[n - 1]
                for (i in 0 until n - 1) {
                    val x0 = axis[i]
                    val x1 = axis[i + 1]
                    if (query in x1..x0) {
                        val span = x1 - x0
                        return if (span == 0.0) values[i] else values[i] + (values[i + 1] - values[i]) * ((query - x0) / span)
                    }
                }
                return values[n - 1]
            }
        }
    }
}

/** Describes how a single calibration map changed between Base and Candidate BINs. */
data class MapChangeSummary(
    val mapName: String,
    val unit: String,
    val cellsChanged: Int,
    val totalCells: Int,
    val maxSignedDelta: Double,
    val meanSignedDelta: Double,
    val axesChanged: Boolean
)
