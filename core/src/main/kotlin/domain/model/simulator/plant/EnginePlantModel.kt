package domain.model.simulator.plant

import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.coverage.SimulatorDefaults
import data.model.EcuPlatform
import domain.model.mlhfm.MlhfmCurve
import domain.model.pfi.PfiShareCalculator
import domain.model.rlsol.Rlsol
import domain.model.simulator.fuel.PortInjection
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Physical engine, turbocharger, airflow, fueling, dyno, and knock-envelope plant model
 * identified directly from a car's real logs + baseline BIN calibration.
 *
 * Unlike a static lookup, this represents the **physical hardware** of the car (turbo
 * spool/flow, engine volumetric efficiency, true injector/MAF response, drivetrain inertia,
 * and observed knock threshold) so that ANY candidate/draft BIN can be simulated in closed
 * loop against the car's real behavior before flashing.
 */
data class EnginePlantModel(
    val platform: EcuPlatform,
    val baseCalibration: EcuCalibrationSnapshot,
    val turbo: TurboPlantModel,
    val airflow: AirflowPlantModel,
    val fueling: FuelingPlantModel,
    val dyno: DynoPlantModel,
    val knock: KnockEnvelopeModel,
    val summary: PlantCalibrationSummary,
    /** How the intake temperature climbs through a pull; null with too few logged pulls, and it then stays put. */
    val intakeRise: IntakeTemperatureRise? = null
)

/** Summary of calibration data coverage and model fit residuals. */
data class PlantCalibrationSummary(
    val totalSamples: Int,
    val wotSamples: Int,
    val wotPullCount: Int,
    val fuelSamples: Int,
    val knockActiveSamples: Int,
    val boostRmseMbar: Double,
    val loadRmsePct: Double,
    val minLoggedRpm: Double,
    val maxLoggedRpm: Double,
    val maxLoggedBoostMbar: Double,
    val refBaroMbar: Double,
    val refIatC: Double,
    val dominantGear: Int,
    val warnings: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
    /** Median logged ethanol content (%) when present in logs (e.g. DS1 `ethanolpercent`). */
    val refEthanolPct: Double? = null,
    /** Full-throttle rows with a measured lambda. */
    val measuredLambdaSamples: Int = 0,
    val loggedIatRangeC: ClosedFloatingPointRange<Double>? = null,
    val loggedBaroRangeMbar: ClosedFloatingPointRange<Double>? = null,
    val loggedGears: Set<Int> = emptySet()
)

/** The car's turbo: [dynamics] fitted on its full-pedal pulls. */
data class TurboPlantModel(
    val dynamics: TurboDynamics,
    val refBaroMbar: Double,
    val refIatC: Double,
    /** How far [dynamics] misses the pulls it was fitted on, given their duty. Not how well it predicts: see [PlantBacktestValidator]. */
    val boostRmseMbar: Double,
    /** Boost in the first moment of a logged full-pedal pull. */
    val startBoostMbar: Double = 50.0,
    /** True when logged WGDC stays ~0%/constant under boost (external/manual boost controller or spring-only). */
    val isExternalBoostControl: Boolean = false
) {
    /** The duty-to-boost curve measured on the car, by engine speed, with the duties and rows it rests on. */
    val wastegate: List<WastegateRow> get() = dynamics.wastegate

    /** Absolute pressure before the throttle [dtSec] after [absMbar]; [flowShare] as in [TurboDynamics.next]. */
    fun nextAbsPressure(absMbar: Double, rpm: Double, wgdcPct: Double, baroMbar: Double, iatC: Double, dtSec: Double, flowShare: Double = 1.0): Double =
        baroMbar + dynamics.next(absMbar - baroMbar, rpm, wgdcPct, baroMbar, iatC, dtSec, flowShare)
}

/** The speed of the evenly spaced [grid] nearest [rpm], or null more than half a step past its ends. */
internal fun gridIndexOf(grid: DoubleArray, rpm: Double): Int? {
    val nearest = grid.indices.minByOrNull { abs(grid[it] - rpm) } ?: return null
    val halfStep = if (grid.size > 1) (grid[1] - grid[0]) / 2.0 else 0.0
    return nearest.takeIf { abs(grid[it] - rpm) <= halfStep }
}

/**
 * Identified physical engine volumetric efficiency and MAF airflow plant.
 */
data class AirflowPlantModel(
    val rpmGrid: DoubleArray,
    /** Empirical ratio `actualLoad / Rlsol(actualPressure, baseCal)` by RPM (or residual VE on MED17). */
    val veScaleByRpm: DoubleArray,
    /** Nominal WOT requested-load envelope from logs (fallback when LDRXN isn't mapped in XDF). */
    val loggedWotRlsolByRpm: DoubleArray,
    val hasLoggedWotRlsol: Boolean,
    val loadRmsePct: Double,
    val displacementLiters: Double,
    /** MED17 native logged `fupsrls_w` (%/hPa) by RPM, when present in DS1 logs. */
    val med17FupsrlsByRpm: DoubleArray? = null,
    /** MED17 native logged `pbrints_w` (hPa) residual-gas pressure by RPM, when present in DS1 logs. */
    val med17PbrintsByRpm: DoubleArray? = null,
    /** Pressure after the wide open throttle over the pressure before it. */
    val openThrottlePressureRatio: Double = DEFAULT_OPEN_THROTTLE_PRESSURE_RATIO,
    /** What the logs show at full throttle by rpm: null where no row carries it. */
    val camAngleByRpm: DoubleArray? = null,
    val camFactorByRpm: DoubleArray? = null,
    /** Share of the rows near each grid speed under the knock fallback; null where no row is. */
    val knockFallbackByRpm: DoubleArray? = null,
    val observedVeByRpm: BooleanArray? = null,
    /** Whether any log has the coolant temperature. */
    val coolantLogged: Boolean = false
) {
    fun wasAirflowLoggedAt(rpm: Double): Boolean =
        gridIndexOf(rpmGrid, rpm)?.let { observedVeByRpm?.getOrNull(it) } == true

    /** The intake cam angle (°KW) the logs show at [rpm], or null. */
    fun camAngleAt(rpm: Double): Double? = camAngleByRpm?.let { interpolateGrid(rpmGrid, it, rpm) }

    /** The cam factor (fnwue) the logs show at [rpm], or null. */
    fun camFactorAt(rpm: Double): Double? = camFactorByRpm?.let { interpolateGrid(rpmGrid, it, rpm) }

    /** True where the logs show the knock fallback at [rpm]. */
    fun knockFallbackAt(rpm: Double): Boolean {
        val shares = knockFallbackByRpm ?: return false
        // The speed's own share, not one interpolated from a neighbour's: the bit is on or off.
        return gridIndexOf(rpmGrid, rpm)?.let { shares[it] >= 0.5 } == true
    }

    /** True where some speed shows it, so that a run can apply LDRXNZK and KFTARXZK at all. */
    val appliesKnockFallback: Boolean get() = rpmGrid.any(::knockFallbackAt)

    /**
     * The pressure before the throttle at which the engine would draw what it draws now: [absPressureMbar], until that
     * would fill it past the requested manifold pressure and the ECU closes the plate to hold [requestedMbar].
     */
    fun breathedPressure(absPressureMbar: Double, requestedMbar: Double): Double =
        min(absPressureMbar, requestedMbar / openThrottlePressureRatio)

    /** Native MED17 VE slope `fupsrls_w` (%/hPa) at [rpm], or null if not logged. */
    fun med17FupsrlsAt(rpm: Double): Double? =
        med17FupsrlsByRpm?.let { interpolateGrid(rpmGrid, it, rpm).takeIf { v -> v.isFinite() && v > 0.01 } }

    /** Native MED17 residual-gas partial pressure `pbrints_w` (hPa) at [rpm], or null if not logged. */
    fun med17PbrintsAt(rpm: Double): Double? =
        med17PbrintsByRpm?.let { interpolateGrid(rpmGrid, it, rpm).takeIf { v -> v.isFinite() && v >= 0.0 } }

    /** Physical engine cylinder load (%) for a given absolute manifold pressure. */
    fun trueLoadPct(
        rpm: Double,
        absPressureMbar: Double,
        baroMbar: Double,
        iatC: Double,
        coolantC: Double,
        baseCal: EcuCalibrationSnapshot
    ): Double {
        val pSafe = absPressureMbar.coerceAtLeast(100.0)
        val ve = interpolateGrid(rpmGrid, veScaleByRpm, rpm).coerceIn(0.50, 1.85)
        // Adaptive VE model (MED17): rl = (ps - pbrints_w) * fupsrls_w (FR BGRLSOL Bild PSRS)
        val fups = med17FupsrlsAt(rpm)
        if (ecu.registry.EcuModules.forPlatform(baseCal.platform).physics.usesAdaptiveVeModel && fups != null) {
            val pbrints = med17PbrintsAt(rpm) ?: 0.0
            val nominalRl = ((pSafe - pbrints).coerceAtLeast(0.0)) * fups
            return (nominalRl * ve).coerceIn(5.0, 500.0)
        }
        val me7Cal = baseCal.toMe7CalibrationSet()
        val camDeg = camAngleAt(rpm)
        val kfurl = me7Cal.kfurlAt(rpm, camDeg)
        val kfprg = me7Cal.kfprgAt(rpm, camDeg)
        val initialRl = Rlsol.rlsol(
            pu = baroMbar,
            ps = pSafe,
            tans = iatC,
            tmot = coolantC,
            kfurl = kfurl,
            plsol = pSafe,
            kfprg = kfprg,
            fpbrkds = me7Cal.kfpbrkAt(100.0, rpm),
            ftbr = baseCal.ftbrAt(rpm, 150.0, iatC, coolantC),
            vpsspls = 1.0
        )
        val nominalRl = Rlsol.rlsol(
            pu = baroMbar,
            ps = pSafe,
            tans = iatC,
            tmot = coolantC,
            kfurl = kfurl,
            plsol = pSafe,
            kfprg = kfprg,
            fpbrkds = me7Cal.kfpbrkAt(initialRl.coerceIn(0.0, 480.0), rpm),
            ftbr = baseCal.ftbrAt(rpm, initialRl, iatC, coolantC),
            vpsspls = 1.0
        )
        return (nominalRl * ve).coerceIn(5.0, 500.0)
    }

    /** Approximate true mass airflow in kg/h from physical cylinder load and RPM. */
    fun trueAirflowKgH(rpm: Double, trueLoadPct: Double): Double {
        // 100% Bosch relative load = theoretical dry air filling at 1013 mbar, 273 K (~1.2929 g/L)
        // 4-stroke cycle = 1 intake volume per 2 revolutions: m_dot(g/s) = (rl/100) * V_L * 1.2929 * (RPM/120)
        val gs = (trueLoadPct / 100.0) * displacementLiters * 1.2929 * (rpm / 120.0)
        return (gs * 3.6).coerceAtLeast(0.0)
    }

    /** Baseline WOT requested load envelope at [rpm]. */
    fun baselineWotLoadAt(rpm: Double): Double =
        interpolateGrid(rpmGrid, loggedWotRlsolByRpm, rpm)

    companion object {
        /** Median ps_w / pvdks_w with the throttle open, in some 330 ME7 full-pedal logs. */
        const val DEFAULT_OPEN_THROTTLE_PRESSURE_RATIO = 0.955
    }
}

/**
 * Identified fueling & lambda baseline error surface so edits to MLHFM, KRKTE, TVUB, or RKW
 * predict closed-loop STFT (%) and open-loop WOT lambda accurately.
 */
data class FuelingPlantModel(
    val rpmGrid: DoubleArray,
    val loadGrid: DoubleArray,
    /** Observed multiplicative fuel correction needed on the base BIN (`1.0` = spot-on, `1.08` = +8% lean). */
    val baseTrimFactorGrid: Array<DoubleArray>,
    /** Observed target lambda (`lamsbg_w`) grid. */
    val targetLambdaGrid: Array<DoubleArray>,
    /** Overall median trim factor fallback. */
    val globalMedianTrimFactor: Double,
    val fuelSampleCount: Int,
    /** True when the ECU runs closed-loop wideband control at WOT (MED17 or wideband ME7.5). */
    val hasWidebandClosedLoopWot: Boolean = false,
    /** Observed or default MED17 PFI fuel share (0..1) on [rpmGrid]. */
    val pfiShareByRpm: DoubleArray? = null,
    /** Median logged battery voltage (V) for TVUB dead-time evaluation. */
    val refBatteryVolts: Double = 14.0,
    /** Baseline logged ethanol content (%) used for What-If flex-fuel stoichiometry scaling. */
    val refEthanolPct: Double = 10.0,
    /** The logged exhaust temperature (°C) over the two grids; null when no log has one. */
    val exhaustTempGrid: Array<DoubleArray>? = null,
    val observedFuelCells: Array<BooleanArray>? = null
) {
    fun wasFuelingLoggedAt(rpm: Double, loadPct: Double): Boolean {
        val row = gridIndexOf(rpmGrid, rpm) ?: return false
        val col = loadGrid.indices.minByOrNull { abs(loadGrid[it] - loadPct) } ?: return false
        if (loadPct < loadGrid.first() || loadPct > loadGrid.last()) return false
        return observedFuelCells?.getOrNull(row)?.getOrNull(col) == true
    }

    /** The exhaust temperature (°C) at `(rpm, loadPct)`: the car's logged one, or the estimate where no log has it. */
    fun exhaustTemperatureAt(rpm: Double, loadPct: Double): Double =
        exhaustTempGrid?.let { lookup2d(rpmGrid, loadGrid, it, rpm, loadPct) }
            ?: SimulatorDefaults.estimatedExhaustTempC(rpm, loadPct)

    /** Baseline fuel trim factor (`> 1.0` means base tune ran lean and needed ECU to add fuel). */
    fun baseTrimFactorAt(rpm: Double, loadPct: Double): Double =
        lookup2d(rpmGrid, loadGrid, baseTrimFactorGrid, rpm, loadPct).coerceIn(0.65, 1.45)

    /** Target lambda (`lamsbg_w`) at operating point `(rpm, loadPct)`. */
    fun targetLambdaAt(rpm: Double, loadPct: Double): Double =
        lookup2d(rpmGrid, loadGrid, targetLambdaGrid, rpm, loadPct).coerceIn(0.68, 1.05)

    /** Physical PFI share fraction (0..1) for MED17 dual-injection weighting. */
    fun pfiShareAt(rpm: Double, loadPct: Double, candidate: EcuCalibrationSnapshot): Double {
        candidate.pfiShareAt(rpm, loadPct)?.let { return it.coerceIn(0.0, 1.0) }
        pfiShareByRpm?.let { return interpolateGrid(rpmGrid, it, rpm).coerceIn(0.0, 1.0) }
        return (PfiShareCalculator.interpolateClamped(
            rpm,
            PfiShareCalculator.DEFAULT_RPM_AXIS,
            PfiShareCalculator.DEFAULT_PFI_SHARE
        ) / 100.0).coerceIn(0.0, 1.0)
    }

    /** How much more air [candidate]'s KFKHFM makes of the MAF's reading than [base]'s; 1 where either has none. */
    fun kfkhfmRatio(base: EcuCalibrationSnapshot, candidate: EcuCalibrationSnapshot, rpm: Double, loadPct: Double): Double {
        val before = base.kfkhfmAt(rpm, loadPct)
        val after = candidate.kfkhfmAt(rpm, loadPct)
        return if (before != null && after != null && before > 0.1 && after > 0.1) after / before else 1.0
    }

    /**
     * Computes MLHFM airflow-reading ratio `candFlow / baseFlow` at the MAF voltage corresponding
     * to [trueAirflowKgH] on [base], subtracting detected MLOFS zero-flow offset when present.
     */
    fun mlhfmAirflowRatio(
        base: EcuCalibrationSnapshot,
        candidate: EcuCalibrationSnapshot,
        trueAirflowKgH: Double
    ): Double {
        if (base.mlhfm == null || candidate.mlhfm == null) return 1.0
        val baseMaxFlow = base.mlhfm.zAxis.maxOfOrNull { row -> row.maxOrNull() ?: 0.0 } ?: 0.0
        val isGs = baseMaxFlow in 1.0..500.0
        val mlofsBase = MlhfmCurve.detectMlofsKgH(base.mlhfm).let { if (isGs) it / 3.6 else it }
        val mlofsCand = MlhfmCurve.detectMlofsKgH(candidate.mlhfm).let { if (isGs) it / 3.6 else it }
        val nativeFlow = (if (isGs) trueAirflowKgH / 3.6 else trueAirflowKgH) + mlofsBase
        val voltage = base.mlhfmVoltageForFlow(nativeFlow) ?: return 1.0
        val fBase = ((base.mlhfmAt(voltage) ?: return 1.0) - mlofsBase).coerceAtLeast(0.0)
        val fCand = ((candidate.mlhfmAt(voltage) ?: return 1.0) - mlofsCand).coerceAtLeast(0.0)
        return if (fBase > 1e-3 && fCand > 1e-3) (fCand / fBase).coerceIn(0.4, 2.5) else 1.0
    }

    /**
     * Computes how much more (or less) fuel [candidate] commands compared to [base] at `(rpm, load, airflow)`
     * taking into account KRKTE (plus MED17 PFI+GDI split weighting), TVUB dead-time delta, MLHFM (ME7),
     * RKW (MED17), and any physical injector swap ratio.
     *
     * Value > 1.0 means the candidate injects MORE fuel -> richer -> lower lambda & lower STFT.
     */
    fun commandedFuelRatio(
        base: EcuCalibrationSnapshot,
        candidate: EcuCalibrationSnapshot,
        rpm: Double,
        loadPct: Double,
        trueAirflowKgH: Double,
        hardwareInjectorFlowRatio: Double = 1.0,
        targetLambda: Double = 0.85,
        batteryVolts: Double = refBatteryVolts,
        ethanolPctOverride: Double? = null
    ): Double {
        var ratio = 1.0

        // 1) KRKTE scalar ratio — weighted PFI + GDI on dual-injection platforms when both scalars exist
        val hasMed17Dual = ecu.registry.EcuModules.forPlatform(base.platform).workflow.capabilities.hasDualInjection &&
            base.krktePfi != null && candidate.krktePfi != null &&
            base.krkteGdi != null && candidate.krkteGdi != null &&
            base.krktePfi > 1e-6 && base.krkteGdi > 1e-6
        val refKrkteForTe: Double?
        val candKrkteForTe: Double?
        if (hasMed17Dual) {
            val pfiShare = pfiShareAt(rpm, loadPct, candidate)
            val pfiRatio = candidate.krktePfi!! / base.krktePfi!!
            val gdiRatio = candidate.krkteGdi!! / base.krkteGdi!!
            ratio *= (pfiShare * pfiRatio + (1.0 - pfiShare) * gdiRatio)
            refKrkteForTe = base.krktePfi
            candKrkteForTe = candidate.krktePfi
        } else {
            val baseKrkte = base.effectiveKrkte
            val candKrkte = candidate.effectiveKrkte
            if (baseKrkte != null && candKrkte != null && baseKrkte > 1e-6 && candKrkte > 1e-6) {
                ratio *= (candKrkte / baseKrkte)
            }
            refKrkteForTe = baseKrkte
            candKrkteForTe = candKrkte
        }

        // 2) TVUB dead-time change: ti_delivered = te + (TVUB_cand - TVUB_base)
        val tvubBase = base.tvubAt(batteryVolts)
        val tvubCand = candidate.tvubAt(batteryVolts)
        val teBaseMs = if (refKrkteForTe != null && refKrkteForTe > 1e-6) {
            (loadPct * refKrkteForTe / targetLambda.coerceIn(0.65, 1.1)).coerceAtLeast(0.5)
        } else null
        val teCandMs = if (candKrkteForTe != null && candKrkteForTe > 1e-6) {
            (loadPct * candKrkteForTe / targetLambda.coerceIn(0.65, 1.1)).coerceAtLeast(0.5)
        } else teBaseMs
        if (tvubBase != null && tvubCand != null && abs(tvubCand - tvubBase) > 1e-4 && teBaseMs != null) {
            val pfiWeight = if (hasMed17Dual) pfiShareAt(rpm, loadPct, candidate) else 1.0
            val pfiTvubRatio = ((teBaseMs + (tvubCand - tvubBase)) / teBaseMs).coerceIn(0.5, 2.0)
            ratio *= (pfiWeight * pfiTvubRatio + (1.0 - pfiWeight))
        }

        // 3) MLHFM curve ratio (MAF-based ECUs: same physical airflow hits the same MAF voltage V)
        ratio *= mlhfmAirflowRatio(base, candidate, trueAirflowKgH)

        // 3b) Single-injection ME7 FKKVS (RPM × effective injection time ms) and KFKHFM (RPM × load %) multiplicative fueling maps
        if (!hasMed17Dual) {
            val fkkvsBase = teBaseMs?.let { PortInjection.fkkvsAt(base, rpm, it) }
            val fkkvsCand = teCandMs?.let { PortInjection.fkkvsAt(candidate, rpm, it) }
            if (fkkvsBase != null && fkkvsCand != null && fkkvsBase > 0.1 && fkkvsCand > 0.1) {
                ratio *= (fkkvsCand / fkkvsBase)
            }
        }
        ratio *= kfkhfmRatio(base, candidate, rpm, loadPct)

        // 4) MED17 RKW multiplicative trim map ratio
        val rkwBase = base.rkwAt(rpm, loadPct)
        val rkwCand = candidate.rkwAt(rpm, loadPct)
        if (rkwBase != null && rkwCand != null && rkwBase > 0.1 && rkwCand > 0.1) {
            ratio *= (rkwCand / rkwBase)
        }

        // 5) Physical hardware injector swap (e.g., 750cc / 550cc = 1.364× more fuel per ms pulse)
        if (hardwareInjectorFlowRatio.isFinite() && hardwareInjectorFlowRatio > 0.1) {
            ratio *= hardwareInjectorFlowRatio
        }

        // 6) What-If ethanol content change (stoichiometric AFR shifts linearly 14.7 at E0 -> 9.0 at E100):
        // raising ethanol without scaling KRKATE reduces delivered equivalence fuel (runs leaner).
        if (ethanolPctOverride != null && ethanolPctOverride.isFinite()) {
            val baseStoich = ethanolStoichAfr(refEthanolPct)
            val candStoich = ethanolStoichAfr(ethanolPctOverride)
            if (baseStoich > 1.0 && candStoich > 1.0) {
                ratio *= (candStoich / baseStoich)
            }
        }

        return ratio.coerceIn(0.25, 4.0)
    }

    companion object {
        /** Stoichiometric air-fuel ratio for gasoline/ethanol blends (`14.7` at E0 to `9.0` at E100). */
        fun ethanolStoichAfr(ethanolPct: Double): Double {
            val frac = ethanolPct.coerceIn(0.0, 100.0) / 100.0
            return 14.7 - (14.7 - 9.0) * frac
        }
    }
}

/**
 * Identified virtual dyno and in-gear acceleration dynamics.
 */
data class DynoPlantModel(
    val rpmGrid: DoubleArray,
    /** Wheel/engine torque per % load (`Nm / % load`) calibrated from logs or displacement. */
    val torqueNmPerLoadPct: DoubleArray,
    /** Effective rotational inertia in the calibrated pull gear (`Nm / (RPM/s)`). */
    val effectiveInertiaNmPerRpmSec: Double,
    /** Quadratic aero/rolling drag torque at the crank (`dragBaseNm + dragQuadCoeff * (RPM/1000)^2`). */
    val dragBaseNm: Double,
    val dragQuadCoeff: Double,
    val calibratedGear: Int,
    val calibratedFromLoggedTorque: Boolean,
    val calibratedFromLoggedPulls: Boolean,
    val platform: EcuPlatform = EcuPlatform.ME7,
    /** The car's own dyno setup, whose gearbox the other gears run on; null is the platform's. */
    val vehicle: VehicleDynoProfile? = null
) {
    /**
     * Predicts brake torque (Nm) from cylinder load and ignition timing relative to MBT (`KFZWOP`).
     * Uses Bosch's `ETAZWBM` smooth spark efficiency curve (see [ignitionEfficiency]).
     */
    fun predictTorqueNm(
        rpm: Double,
        actualLoadPct: Double,
        timingDeg: Double?,
        optimalTimingDeg: Double?,
        baseTimingDeg: Double?
    ): Double {
        val baseTq = interpolateGrid(rpmGrid, torqueNmPerLoadPct, rpm) * actualLoadPct.coerceAtLeast(0.0)
        if (timingDeg == null || !timingDeg.isFinite()) return baseTq
        val refOpt = optimalTimingDeg?.takeIf { it.isFinite() }
            ?: baseTimingDeg?.takeIf { it.isFinite() }?.plus(6.0)
            ?: (timingDeg + 6.0)
        val etaCand = ignitionEfficiency(timingDeg, refOpt)
        val etaBase = if (baseTimingDeg != null && baseTimingDeg.isFinite()) {
            ignitionEfficiency(baseTimingDeg, refOpt)
        } else {
            etaCand
        }
        val ignScale = (etaCand / etaBase).coerceIn(0.60, 1.35)
        return (baseTq * ignScale).coerceAtLeast(0.0)
    }

    /** Predicts `d(RPM)/dt` (RPM/s) during a WOT pull in [gear]. */
    fun predictRpmAccel(rpm: Double, torqueNm: Double, gear: Int = calibratedGear): Double {
        val rpmK = rpm / 1000.0
        val ratioScale = gearRatioScale(platform, calibratedGear, gear, vehicle)
        // Reflected aero drag torque at crank scales as (r_ref / r_gear)^3 (v^2 * 1/r), rolling as (r_ref / r_gear)
        val dragNm = dragBaseNm * ratioScale + dragQuadCoeff * rpmK * rpmK * ratioScale.pow(3)
        val netTorque = (torqueNm - dragNm).coerceAtLeast(15.0)
        // Reflected vehicle inertia at crank scales with (r_ref / r_gear)^2
        val gearScale = ratioScale.pow(2).coerceIn(0.20, 4.0)
        val effInertia = (effectiveInertiaNmPerRpmSec * gearScale).coerceIn(0.15, 3.5)
        return (netTorque / effInertia).coerceIn(120.0, 3500.0)
    }

    companion object {
        /** Converts torque (Nm) and engine speed (RPM) to mechanical horsepower (HP). */
        fun torqueToHp(torqueNm: Double, rpm: Double): Double =
            (torqueNm * rpm) / 7120.9

        /**
         * Bosch `ETAZWBM`-faithful smooth spark-advance efficiency relative to MBT (`KFZWOP`).
         * Retains smooth sensitivity across real turbo WOT retard ranges (20–40° below MBT) instead
         * of flatlining at a 21.3° floor, while losing work symmetrically past MBT.
         */
        fun ignitionEfficiency(actualDeg: Double, optimalDeg: Double): Double {
            val delta = abs(optimalDeg - actualDeg)
            return kotlin.math.exp(-0.00044 * delta * delta).coerceIn(0.25, 1.0)
        }

        /** `r_ref / r_target` of [vehicle]'s gearbox, or of the platform module's default ratios without one. */
        fun gearRatioScale(platform: EcuPlatform, refGear: Int, targetGear: Int, vehicle: VehicleDynoProfile? = null): Double {
            if (refGear <= 0 || targetGear <= 0 || refGear == targetGear) return 1.0
            val own = vehicle?.totalRatioForGear(refGear)?.let { ref -> vehicle.totalRatioForGear(targetGear)?.let { ref / it } }
            if (own != null) return own.coerceIn(0.35, 2.8)
            val ratios = ecu.registry.EcuModules.forPlatform(platform).simulator.defaultGearRatios()
            val rRef = ratios.getOrElse(refGear) { ratios[0] }
            val rTgt = ratios.getOrElse(targetGear) { ratios[0] }
            return (rRef / rTgt).coerceIn(0.35, 2.8)
        }
    }
}

/** Qualitative knock risk classification for an operating point or KFZW cell. */
enum class KnockRiskLevel { LOW, MODERATE, HIGH }

/** Logged knock-retard evidence in one `(RPM, Load)` cell. */
data class KnockCellStats(
    val rpm: Double,
    val loadPct: Double,
    val sampleCount: Int,
    val knockActiveCount: Int,
    val maxKnockRetardDeg: Double,
    val medianLoggedTimingDeg: Double
)

/** Risk assessment for a specific operating point under a Draft BIN's ignition table. */
data class KnockRiskAssessment(
    val rpm: Double,
    val loadPct: Double,
    val baseTimingDeg: Double,
    val draftTimingDeg: Double,
    val timingDeltaDeg: Double,
    val loggedMaxKrDeg: Double,
    val loggedSampleCount: Int,
    val level: KnockRiskLevel,
    val reason: String,
    /** Largest retard to expect there, from the car's pulls; null when too few went near. */
    val expectedRetardDeg: Double? = null,
    val beyondLogs: Boolean = false,
    val heldAsLogged: Set<KnockInput> = emptySet()
)

/**
 * Empirical knock-retard & timing envelope built from the car's historical logs.
 */
data class KnockEnvelopeModel(
    val rpmGrid: DoubleArray,
    val loadGrid: DoubleArray,
    val cells: Array<Array<KnockCellStats>>,
    val maxLoggedLoadByRpm: DoubleArray,
    val history: KnockHistory = KnockHistory.of(emptyList()),
    val refIatC: Double = 25.0
) {
    /**
     * Knock risk of a candidate ignition angle at `(rpm, loadPct)`: the retard the car's pulls lead to expect there. Where
     * too few pulls went near, and at a load or a timing none of them had, what the base revision's own cell and the size
     * of the change say.
     */
    fun assess(
        rpm: Double,
        loadPct: Double,
        baseTimingDeg: Double,
        draftTimingDeg: Double,
        iatC: Double = refIatC,
        lambdaChange: Double = Double.NaN,
        ethanolPct: Double = Double.NaN,
        refEthanolPct: Double = Double.NaN
    ): KnockRiskAssessment {
        val rIdx = nearestIndex(rpmGrid, rpm)
        val lIdx = nearestIndex(loadGrid, loadPct)
        val cell = cells[rIdx][lIdx]
        val delta = draftTimingDeg - baseTimingDeg
        val maxLoggedLoad = interpolateGrid(rpmGrid, maxLoggedLoadByRpm, rpm)
        val exceedsLoggedLoad = maxLoggedLoad > 20.0 && loadPct > maxLoggedLoad + 15.0

        val byCell = when {
            delta > 0.5 && cell.maxKnockRetardDeg >= 1.5 ->
                KnockRiskLevel.HIGH to "Advances +${fmt1(delta)}° in a cell that already logged ${fmt1(cell.maxKnockRetardDeg)}° KR"
            delta > 2.5 && loadPct >= 120.0 ->
                KnockRiskLevel.HIGH to "Large +${fmt1(delta)}° timing advance at high load (${fmt0(loadPct)}%) with no knock-free precedent"
            delta > 0.5 && exceedsLoggedLoad && loadPct >= 110.0 ->
                KnockRiskLevel.HIGH to "Advances +${fmt1(delta)}° while pushing ${fmt0(loadPct - maxLoggedLoad)}% above max logged load"
            delta > 0.5 && cell.maxKnockRetardDeg >= 0.5 ->
                KnockRiskLevel.MODERATE to "Advances +${fmt1(delta)}° in a cell with mild logged KR (${fmt1(cell.maxKnockRetardDeg)}°)"
            delta > 1.25 && loadPct >= 100.0 ->
                KnockRiskLevel.MODERATE to "Advances +${fmt1(delta)}° under boost (${fmt0(loadPct)}% load) — monitor knock channels"
            exceedsLoggedLoad && loadPct >= 120.0 && delta >= -0.25 ->
                KnockRiskLevel.MODERATE to "Load (${fmt0(loadPct)}%) exceeds max logged load (${fmt0(maxLoggedLoad)}%) without retarding timing"
            delta < -0.5 && cell.maxKnockRetardDeg >= 1.0 ->
                KnockRiskLevel.LOW to "Retards ${fmt1(abs(delta))}° in previously knock-active cell (${fmt1(cell.maxKnockRetardDeg)}° KR) — adds margin"
            else ->
                KnockRiskLevel.LOW to "Within logged knock-safe envelope"
        }
        val expected = history.expectedRetard(rpm, loadPct, delta, iatC, lambdaChange, ethanolPct, refEthanolPct)
        val byHistory = expected?.let {
            val rated = history.ratingRetard(rpm, loadPct, delta, iatC) ?: it.retardDeg
            fun levelFor(retardDeg: Double): KnockRiskLevel = when {
                retardDeg >= HIGH_RETARD_DEG -> KnockRiskLevel.HIGH
                retardDeg >= MODERATE_RETARD_DEG -> if (delta > 0.5) KnockRiskLevel.HIGH else KnockRiskLevel.MODERATE
                else -> KnockRiskLevel.LOW
            }
            val expectedLevel = levelFor(it.retardDeg)
            val ratedLevel = levelFor(rated)
            val level = maxOf(expectedLevel, ratedLevel)
            val reason = if (ratedLevel > expectedLevel) {
                "Little knock margin in this car's pulls near this speed and load"
            } else {
                val change = if (abs(delta) > 0.5) " with ${if (delta > 0) "+" else "−"}${fmt1(abs(delta))}° timing" else ""
                "About ${fmt1(it.retardDeg)}° retard expected$change, from this car's pulls near this speed and load"
            }
            level to reason
        }
        // Pulls without knock do not vouch for a load or a timing that none of them ran.
        val (level, reason) = if (byHistory == null || (expected.untried && byCell.first > byHistory.first)) byCell else byHistory

        return KnockRiskAssessment(
            rpm = rpm,
            loadPct = loadPct,
            baseTimingDeg = baseTimingDeg,
            draftTimingDeg = draftTimingDeg,
            timingDeltaDeg = delta,
            loggedMaxKrDeg = cell.maxKnockRetardDeg,
            loggedSampleCount = cell.sampleCount,
            level = level,
            reason = reason,
            expectedRetardDeg = expected?.retardDeg,
            beyondLogs = expected == null || expected.untried,
            heldAsLogged = expected?.heldAsLogged.orEmpty()
        )
    }

    /** Scans the entire KFZW table and returns all cells with MODERATE or HIGH knock risk (sorted worst first). */
    fun auditKfzwTable(
        base: EcuCalibrationSnapshot,
        candidate: EcuCalibrationSnapshot,
        iatC: Double = refIatC,
        ethanolPct: Double = Double.NaN,
        refEthanolPct: Double = Double.NaN,
        lambdaChangeAtRpm: (Double) -> Double = { Double.NaN }
    ): List<KnockRiskAssessment> {
        val kfzwBase = base.kfzw ?: return emptyList()
        val kfzwCand = candidate.kfzw ?: return emptyList()
        if (kfzwBase.zAxis.isEmpty() || kfzwCand.zAxis.isEmpty()) return emptyList()

        val flagged = mutableListOf<KnockRiskAssessment>()
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfzwCand)
        val rpms = if (rpmOnX) kfzwCand.xAxis else kfzwCand.yAxis
        val loads = if (rpmOnX) kfzwCand.yAxis else kfzwCand.xAxis
        for (rpm in rpms) {
            if (!rpm.isFinite() || rpm < 1800.0) continue
            val lamChange = lambdaChangeAtRpm(rpm)
            for (load in loads) {
                if (!load.isFinite() || load < 50.0) continue
                val baseZw = base.kfzwAt(rpm, load) ?: continue
                val candZw = candidate.kfzwAt(rpm, load) ?: continue
                val assessment = assess(
                    rpm, load, baseZw, candZw, iatC,
                    lambdaChange = lamChange, ethanolPct = ethanolPct, refEthanolPct = refEthanolPct
                )
                if (assessment.level != KnockRiskLevel.LOW) {
                    flagged += assessment
                }
            }
        }
        return flagged.sortedWith(
            compareByDescending<KnockRiskAssessment> { it.level.ordinal }
                .thenByDescending { it.expectedRetardDeg ?: it.loggedMaxKrDeg }
                .thenByDescending { it.timingDeltaDeg }
        )
    }

    private fun fmt1(v: Double): String = String.format(java.util.Locale.ROOT, "%.1f", v)
    private fun fmt0(v: Double): String = String.format(java.util.Locale.ROOT, "%.0f", v)

    private companion object {
        const val HIGH_RETARD_DEG = 4.5
        const val MODERATE_RETARD_DEG = 3.0
    }
}

// ── Shared fast interpolation helpers ────────────────────────────────────

fun interpolateGrid(grid: DoubleArray, values: DoubleArray, query: Double): Double {
    val n = min(grid.size, values.size)
    if (n == 0) return 0.0
    if (n == 1 || query <= grid[0]) return values[0]
    if (query >= grid[n - 1]) return values[n - 1]
    for (i in 0 until n - 1) {
        if (query in grid[i]..grid[i + 1]) {
            val span = grid[i + 1] - grid[i]
            return if (span <= 0.0) values[i] else values[i] + (values[i + 1] - values[i]) * ((query - grid[i]) / span)
        }
    }
    return values[n - 1]
}

fun lookup2d(
    rpmGrid: DoubleArray,
    loadGrid: DoubleArray,
    values: Array<DoubleArray>,
    rpm: Double,
    load: Double
): Double {
    if (rpmGrid.isEmpty() || loadGrid.isEmpty() || values.isEmpty()) return 1.0
    val rClamped = rpm.coerceIn(rpmGrid.first(), rpmGrid.last())
    val lClamped = load.coerceIn(loadGrid.first(), loadGrid.last())
    var r0 = 0
    for (i in 0 until rpmGrid.size - 1) {
        if (rClamped >= rpmGrid[i]) r0 = i
    }
    val r1 = min(r0 + 1, rpmGrid.size - 1)
    var l0 = 0
    for (j in 0 until loadGrid.size - 1) {
        if (lClamped >= loadGrid[j]) l0 = j
    }
    val l1 = min(l0 + 1, loadGrid.size - 1)
    val rf = if (r1 == r0 || rpmGrid[r1] == rpmGrid[r0]) 0.0 else (rClamped - rpmGrid[r0]) / (rpmGrid[r1] - rpmGrid[r0])
    val lf = if (l1 == l0 || loadGrid[l1] == loadGrid[l0]) 0.0 else (lClamped - loadGrid[l0]) / (loadGrid[l1] - loadGrid[l0])
    val v00 = values[r0][l0]
    val v01 = values[r0][l1]
    val v10 = values[r1][l0]
    val v11 = values[r1][l1]
    val v0 = v00 + (v01 - v00) * lf
    val v1 = v10 + (v11 - v10) * lf
    return v0 + (v1 - v0) * rf
}

fun nearestIndex(grid: DoubleArray, query: Double): Int {
    if (grid.isEmpty()) return 0
    var best = 0
    var bestDist = abs(grid[0] - query)
    for (i in 1 until grid.size) {
        val d = abs(grid[i] - query)
        if (d < bestDist) {
            bestDist = d
            best = i
        }
    }
    return best
}

fun gaussianWeight(delta: Double, sigma: Double): Double {
    val z = delta / sigma
    return exp(-0.5 * z * z)
}
