package domain.model.pfi

import data.contract.Med17LogFileContract.Header
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.rows.BlendCurve
import domain.model.med17.switches.Med17FuelBank
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Computes RPM-dependent PFI share curves for MED17 dual-injection systems.
 *
 * MED17 2.5T (RS3 / TTRS) uses `InjSys_facPrtnPfi` (0 = pure GDI, 1 = pure PFI)
 * to control the port-vs-direct fuel split.  Real-world behaviour ramps PFI share
 * up towards torque peak, holds steady through the mid-range, then sharply declines
 * towards redline where GDI alone can support the required fuel mass.
 *
 * ## Typical default shape (RS3 2.5T)
 * ```
 *   RPM   1000  2000  3000  4000  4500  5000  5500  6000  6500  7000
 *   PFI%    30    40    50    58    60    60    60    55    35    20
 * ```
 */
object PfiShareCalculator {

    /** Default RPM axis covering idle → redline for the 2.5T 5-cylinder. */
    val DEFAULT_RPM_AXIS = doubleArrayOf(
        1000.0, 2000.0, 3000.0, 4000.0, 4500.0,
        5000.0, 5500.0, 6000.0, 6500.0, 7000.0
    )

    /** Default PFI share (%) matching [DEFAULT_RPM_AXIS]. */
    val DEFAULT_PFI_SHARE = doubleArrayOf(
        30.0, 40.0, 50.0, 58.0, 60.0,
        60.0, 60.0, 55.0, 35.0, 20.0
    )

    /**
     * Build an RPM-dependent PFI share curve.
     *
     * If [targetPfiShare] is `null` the [DEFAULT_PFI_SHARE] is linearly interpolated
     * onto [rpmAxis].  Otherwise [rpmAxis] and [targetPfiShare] must be the same length
     * and are returned directly after validation.
     *
     * @param rpmAxis         RPM breakpoints (must be sorted ascending, at least 1 element)
     * @param targetPfiShare  Desired PFI share (0–100 %) at each RPM point, or null for defaults
     * @return [PfiShareResult] with the computed curve
     */
    fun calculateRpmDependentShare(
        rpmAxis: DoubleArray = DEFAULT_RPM_AXIS,
        targetPfiShare: DoubleArray? = null
    ): PfiShareResult {
        require(rpmAxis.isNotEmpty()) { "RPM axis must not be empty" }
        require(isStrictlyIncreasingFinite(rpmAxis)) {
            "RPM axis must contain finite, strictly increasing values"
        }

        val share = if (targetPfiShare != null) {
            require(targetPfiShare.size == rpmAxis.size) {
                "targetPfiShare (${targetPfiShare.size}) must match rpmAxis (${rpmAxis.size})"
            }
            require(targetPfiShare.all { it.isFinite() && it in 0.0..100.0 }) {
                "targetPfiShare must contain finite values between 0 and 100%"
            }
            targetPfiShare.copyOf()
        } else {
            // Interpolate default curve onto the requested RPM axis
            DoubleArray(rpmAxis.size) { i ->
                interpolateClamped(rpmAxis[i], DEFAULT_RPM_AXIS, DEFAULT_PFI_SHARE)
            }
        }

        return PfiShareResult(rpmAxis.copyOf(), share)
    }
    // ── RPM Sweep Timing Table ──────────────────────────────────────────

    /** Threshold (fraction of DI max on-time) above which DI is flagged near-limit. */
    internal const val DI_NEAR_LIMIT_FRACTION = 0.80

    /** Threshold (fraction of available injection window) above which PFI is flagged near-limit. */
    internal const val PFI_NEAR_LIMIT_FRACTION = 0.85

    /**
     * Compute a table of DI/PFI injection on-times across the RPM range at a fixed load.
     *
     * For each RPM step the PFI share is looked up from [pfiShareCurve] and
     * multiplied by [loadPercent] and the respective KRKTE values to yield
     * port and direct injector on-times.
     *
     * @param rpmStart       First RPM in the sweep (default 1000)
     * @param rpmEnd         Last RPM in the sweep (default 7000)
     * @param rpmStep        RPM increment between rows (default 500)
     * @param loadPercent    Fixed engine load for the sweep (default 100 %)
     * @param pfiShareCurve  1D RPM→PFI% curve to look up PFI share
     * @param portKrkte      KRKTE for port injectors (ms/%)
     * @param directKrkte    KRKTE for GDI injectors (ms/%)
     * @param diMaxOnTimeMs  Max DI on-time before HPFP limit (default 6.0 ms)
     * @param portFuelPressureBar  PFI fuel rail pressure in bar gauge (default 4.0 for 2.5T)
     * @param boostPressureBar     Boost pressure in bar gauge (default 0.0 = atmospheric).
     *                             When > 0, PFI flow is corrected for reduced ΔP:
     *                             `correction = √((P_fuel - P_boost) / P_fuel)`.
     *                             Per MED17 FR (FRLFSDP): injector flow ∝ √ΔP.
     * @return ordered list of [RpmSweepRow], one per RPM step
     */
    fun calculateRpmSweep(
        rpmStart: Double = 1000.0,
        rpmEnd: Double = 7000.0,
        rpmStep: Double = 500.0,
        loadPercent: Double = 100.0,
        pfiShareCurve: PfiShareResult,
        portKrkte: Double,
        directKrkte: Double,
        diMaxOnTimeMs: Double = 6.0,
        portFuelPressureBar: Double = 4.0,
        boostPressureBar: Double = 0.0,
        pressureContext: InjectionPressureContext? = null,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null
    ): List<RpmSweepRow> {
        require(rpmStart.isFinite() && rpmStart > 0.0) { "rpmStart must be finite and positive" }
        require(rpmEnd.isFinite() && rpmEnd >= rpmStart) {
            "rpmEnd must be finite and greater than or equal to rpmStart"
        }
        require(rpmStep.isFinite() && rpmStep > 0.0) { "rpmStep must be finite and positive" }
        require(loadPercent.isFinite() && loadPercent >= 0.0) {
            "loadPercent must be finite and non-negative"
        }
        require(portKrkte.isFinite() && portKrkte > 0) { "portKrkte must be finite and positive" }
        require(directKrkte.isFinite() && directKrkte > 0) {
            "directKrkte must be finite and positive"
        }
        require(diMaxOnTimeMs.isFinite() && diMaxOnTimeMs > 0.0) {
            "diMaxOnTimeMs must be finite and positive"
        }
        require(targetLambda.isFinite() && targetLambda > 0.0) {
            "targetLambda must be finite and positive"
        }
        require(portDeadTimeMs.isFinite() && portDeadTimeMs >= 0.0) {
            "portDeadTimeMs must be finite and non-negative"
        }
        require(diWindowCrankDeg == null || (diWindowCrankDeg.isFinite() && diWindowCrankDeg > 0.0)) {
            "diWindowCrankDeg must be finite and positive"
        }
        require(pfiShareCurve.rpmAxis.isNotEmpty() &&
            isStrictlyIncreasingFinite(pfiShareCurve.rpmAxis)) {
            "PFI share curve RPM axis must contain finite, strictly increasing values"
        }
        require(pfiShareCurve.pfiSharePercent.size == pfiShareCurve.rpmAxis.size &&
            pfiShareCurve.pfiSharePercent.all { it.isFinite() && it in 0.0..100.0 }) {
            "PFI share curve must contain one finite 0–100% value per RPM breakpoint"
        }

        // FRLFSDP correction: PFI flow ∝ √(ΔP_actual / ΔP_reference)
        // ΔP_reference = portFuelPressureBar (at atmospheric, boost = 0)
        // ΔP_actual = portFuelPressureBar - boostPressureBar
        val context = pressureContext ?: InjectionPressureContext(
            referencePfiDifferentialBar = portFuelPressureBar,
            operatingPfiRailGaugeBar = portFuelPressureBar,
            operatingManifoldGaugeBar = boostPressureBar,
            referenceGdiRailBarAbsolute = Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR,
            operatingGdiRailBarAbsolute = 240.0
        )
        val effectivePortKrkte = context.effectivePortKrkte(portKrkte)
        val effectiveDirectKrkte = context.effectiveDirectKrkte(directKrkte)
        val enrichmentFactor = 1.0 / targetLambda

        val rows = mutableListOf<RpmSweepRow>()
        var rpm = rpmStart
        while (rpm <= rpmEnd + rpmStep * 0.01) {
            val pfiPercent = interpolateClamped(
                rpm, pfiShareCurve.rpmAxis, pfiShareCurve.pfiSharePercent
            ).coerceIn(0.0, 100.0)
            val pfiShare = pfiPercent / 100.0

            // te = (rk / targetLambda) * KRKTE * share; add PFI TVUB dead time when port share > 0
            val pfiEffective = loadPercent * enrichmentFactor * pfiShare * effectivePortKrkte
            val portOnTime = if (pfiShare > 0.0) pfiEffective + portDeadTimeMs else 0.0
            val directOnTime = loadPercent * enrichmentFactor * (1.0 - pfiShare) * effectiveDirectKrkte
            val totalFuel = portOnTime + directOnTime

            val availableWindow = if (rpm > 0) 120_000.0 / rpm else Double.MAX_VALUE
            val rpmDiLimit = if (diWindowCrankDeg != null && rpm > 0) {
                minOf(diMaxOnTimeMs, (diWindowCrankDeg / (6.0 * rpm)) * 1000.0)
            } else diMaxOnTimeMs

            val status = when {
                directOnTime > rpmDiLimit -> InjectorStatus.DI_OVER_LIMIT
                directOnTime > rpmDiLimit * DI_NEAR_LIMIT_FRACTION -> InjectorStatus.DI_NEAR_LIMIT
                portOnTime > availableWindow * PFI_NEAR_LIMIT_FRACTION -> InjectorStatus.PFI_NEAR_LIMIT
                else -> InjectorStatus.OK
            }

            rows.add(
                RpmSweepRow(
                    rpm = rpm,
                    pfiSharePercent = pfiPercent,
                    portOnTimeMs = portOnTime,
                    directOnTimeMs = directOnTime,
                    totalFuelMs = totalFuel,
                    status = status
                )
            )
            rpm += rpmStep
        }
        return rows
    }

    // ── Reverse PFI Share Calculator ────────────────────────────────────

    /**
     * Reverse-calculate the PFI share needed to keep DI on-time at or below
     * [targetDiOnTimeMs] across an RPM × load grid.
     *
     * For each cell the baseline total fuel is `load × directKrkte` (100% DI).
     * The required DI portion is `min(targetDiOnTimeMs, totalFuel)`.
     * PFI share = `1.0 − requiredDI / totalFuel`, clamped to [0, 100] %.
     *
     * @param targetDiOnTimeMs Desired maximum DI on-time (ms)
     * @param rpmBins          RPM axis for the output grid
     * @param loadBins         Load axis for the output grid
     * @param portKrkte        KRKTE for port injectors (ms/%)
     * @param directKrkte      KRKTE for GDI injectors (ms/%)
     * @param diMaxOnTimeMs    HPFP hard limit for DI on-time (default 6.0 ms)
     * @param portFuelPressureBar  PFI fuel rail pressure in bar gauge (default 4.0)
     * @param boostPressureBar     Boost pressure in bar gauge (default 0.0).
     *                             Applied via FRLFSDP correction to PFI flow.
     * @return [ReversePfiResult] with suggested PFI shares and constraint flags
     */
    fun reverseCalculate(
        targetDiOnTimeMs: Double,
        rpmBins: DoubleArray,
        loadBins: DoubleArray,
        portKrkte: Double,
        directKrkte: Double,
        diMaxOnTimeMs: Double = 6.0,
        portFuelPressureBar: Double = 4.0,
        boostPressureBar: Double = 0.0,
        pressureContext: InjectionPressureContext? = null,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null
    ): ReversePfiResult {
        require(targetDiOnTimeMs.isFinite() && targetDiOnTimeMs > 0) {
            "targetDiOnTimeMs must be finite and positive"
        }
        require(portKrkte.isFinite() && portKrkte > 0) { "portKrkte must be finite and positive" }
        require(directKrkte.isFinite() && directKrkte > 0) {
            "directKrkte must be finite and positive"
        }
        require(diMaxOnTimeMs.isFinite() && diMaxOnTimeMs > 0.0) {
            "diMaxOnTimeMs must be finite and positive"
        }
        require(targetLambda.isFinite() && targetLambda > 0.0) {
            "targetLambda must be finite and positive"
        }
        require(portDeadTimeMs.isFinite() && portDeadTimeMs >= 0.0) {
            "portDeadTimeMs must be finite and non-negative"
        }
        require(diWindowCrankDeg == null || (diWindowCrankDeg.isFinite() && diWindowCrankDeg > 0.0)) {
            "diWindowCrankDeg must be finite and positive"
        }
        require(rpmBins.isNotEmpty() && isStrictlyIncreasingFinite(rpmBins) &&
            rpmBins.all { it > 0.0 }) {
            "RPM bins must contain positive, finite, strictly increasing values"
        }
        require(loadBins.isNotEmpty() && isStrictlyIncreasingFinite(loadBins) &&
            loadBins.all { it >= 0.0 }) {
            "Load bins must contain non-negative, finite, strictly increasing values"
        }

        val context = pressureContext ?: InjectionPressureContext(
            referencePfiDifferentialBar = portFuelPressureBar,
            operatingPfiRailGaugeBar = portFuelPressureBar,
            operatingManifoldGaugeBar = boostPressureBar,
            referenceGdiRailBarAbsolute = Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR,
            operatingGdiRailBarAbsolute = 240.0
        )
        val effectivePortKrkte = context.effectivePortKrkte(portKrkte)
        val effectiveDirectKrkte = context.effectiveDirectKrkte(directKrkte)
        val enrichmentFactor = 1.0 / targetLambda

        val shares = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val flags = Array(rpmBins.size) { Array(loadBins.size) { InjectorStatus.OK } }

        for (r in rpmBins.indices) {
            val rpm = rpmBins[r]
            val rpmDiLimit = if (diWindowCrankDeg != null && rpm > 0) {
                minOf(diMaxOnTimeMs, (diWindowCrankDeg / (6.0 * rpm)) * 1000.0)
            } else diMaxOnTimeMs
            val effectiveTargetDi = minOf(targetDiOnTimeMs, rpmDiLimit)

            for (l in loadBins.indices) {
                val load = loadBins[l]

                val totalFuel = load * enrichmentFactor * effectiveDirectKrkte
                if (totalFuel <= 0.0) {
                    shares[r][l] = 0.0
                    flags[r][l] = InjectorStatus.OK
                    continue
                }

                val requiredDi = min(effectiveTargetDi, totalFuel)
                val pfiShareFraction = (1.0 - requiredDi / totalFuel).coerceIn(0.0, 1.0)
                shares[r][l] = (pfiShareFraction * 100.0)

                val actualDiOnTime = load * enrichmentFactor * (1.0 - pfiShareFraction) * effectiveDirectKrkte
                val pfiOnTime = if (pfiShareFraction > 0.0) {
                    load * enrichmentFactor * pfiShareFraction * effectivePortKrkte + portDeadTimeMs
                } else 0.0
                val availableWindow = if (rpm > 0) 120_000.0 / rpm else Double.MAX_VALUE

                flags[r][l] = when {
                    actualDiOnTime > rpmDiLimit -> InjectorStatus.DI_OVER_LIMIT
                    actualDiOnTime > rpmDiLimit * DI_NEAR_LIMIT_FRACTION -> InjectorStatus.DI_NEAR_LIMIT
                    pfiOnTime > availableWindow * PFI_NEAR_LIMIT_FRACTION -> InjectorStatus.PFI_NEAR_LIMIT
                    else -> InjectorStatus.OK
                }
            }
        }

        return ReversePfiResult(
            rpmAxis = rpmBins.copyOf(),
            loadAxis = loadBins.copyOf(),
            suggestedPfiShare = shares,
            constraintFlags = flags
        )
    }

    fun calculateInjectionOnTime(
        rpm: Double,
        loadPercent: Double,
        pfiSharePercent: Double,
        portKrkte: Double,
        directKrkte: Double,
        pressureContext: InjectionPressureContext = InjectionPressureContext(),
        diMaxOnTimeMs: Double = 6.0,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null
    ): InjectionOnTimeResult {
        require(rpm.isFinite() && rpm > 0.0) { "RPM must be finite and positive" }
        require(loadPercent.isFinite() && loadPercent >= 0.0) {
            "Load must be finite and non-negative"
        }
        require(pfiSharePercent.isFinite() && pfiSharePercent in 0.0..100.0) {
            "PFI share must be finite and between 0 and 100%"
        }
        require(portKrkte.isFinite() && portKrkte > 0.0) {
            "portKrkte must be finite and positive"
        }
        require(directKrkte.isFinite() && directKrkte > 0.0) {
            "directKrkte must be finite and positive"
        }
        require(diMaxOnTimeMs.isFinite() && diMaxOnTimeMs > 0.0) {
            "diMaxOnTimeMs must be finite and positive"
        }
        require(targetLambda.isFinite() && targetLambda > 0.0) {
            "targetLambda must be finite and positive"
        }
        require(portDeadTimeMs.isFinite() && portDeadTimeMs >= 0.0) {
            "portDeadTimeMs must be finite and non-negative"
        }
        require(diWindowCrankDeg == null || (diWindowCrankDeg.isFinite() && diWindowCrankDeg > 0.0)) {
            "diWindowCrankDeg must be finite and positive"
        }

        val effectivePort = pressureContext.effectivePortKrkte(portKrkte)
        val effectiveDirect = pressureContext.effectiveDirectKrkte(directKrkte)
        val share = pfiSharePercent / 100.0
        val enrichmentFactor = 1.0 / targetLambda
        val portOnTime = if (share > 0.0) {
            loadPercent * enrichmentFactor * share * effectivePort + portDeadTimeMs
        } else 0.0
        val directOnTime = loadPercent * enrichmentFactor * (1.0 - share) * effectiveDirect
        val availableWindow = 120_000.0 / rpm
        val rpmDiLimit = if (diWindowCrankDeg != null) {
            minOf(diMaxOnTimeMs, (diWindowCrankDeg / (6.0 * rpm)) * 1000.0)
        } else diMaxOnTimeMs
        val status = when {
            directOnTime > rpmDiLimit -> InjectorStatus.DI_OVER_LIMIT
            directOnTime > rpmDiLimit * DI_NEAR_LIMIT_FRACTION -> InjectorStatus.DI_NEAR_LIMIT
            portOnTime > availableWindow * PFI_NEAR_LIMIT_FRACTION -> InjectorStatus.PFI_NEAR_LIMIT
            else -> InjectorStatus.OK
        }
        return InjectionOnTimeResult(
            pfiSharePercent = pfiSharePercent,
            portOnTimeMs = portOnTime,
            directOnTimeMs = directOnTime,
            availableWindowMs = availableWindow,
            effectivePortKrkte = effectivePort,
            effectiveDirectKrkte = effectiveDirect,
            status = status
        )
    }

    /** A single DS1 map-switched PFI share table (Warm or Avg Temp, Gasoline or Ethanol, Switch 0..9). */
    data class Ds1PfiShareSlot(
        val definition: TableDefinition,
        val map: Map3d,
        val fuelType: String,
        val mapSwitchIndex: Int,
        val isAvgTemp: Boolean
    )

    /** Catalog of all native and DS1 map-switched PFI share tables discovered in the active XDF/BIN. */
    data class Ds1PfiShareCatalog(
        val nativeWarm: Pair<TableDefinition, Map3d>?,
        val warmGasoline: List<Ds1PfiShareSlot>,
        val warmEthanol: List<Ds1PfiShareSlot>,
        val avgTempGasoline: List<Ds1PfiShareSlot>,
        val avgTempEthanol: List<Ds1PfiShareSlot>,
        val nativeAvgTemp: Pair<TableDefinition, Map3d>? = null
    ) {
        val warmSwitchCount: Int get() = warmGasoline.size + warmEthanol.size
        val avgTempSwitchCount: Int get() = avgTempGasoline.size + avgTempEthanol.size
        val hasDs1Slots: Boolean get() = warmSwitchCount > 0
        val hasAvgTempTables: Boolean get() = avgTempSwitchCount > 0 || nativeAvgTemp != null
    }

    /** Which PFI share tables to write when committing a calculated Reverse/Auto-Tune PFI grid. */
    enum class PfiWriteScope {
        ACTIVE_SWITCH,
        ALL_ETHANOL,
        ALL_GASOLINE,
        ALL_WARM_SWITCHES,
        ALL_WARM_AND_AVG_TEMP,
        NATIVE_ONLY
    }

    /** Linear interpolation with clamped extrapolation (same approach as [InjectorScalingSolver]). */
    fun interpolateClamped(x: Double, xs: DoubleArray, ys: DoubleArray): Double {
        require(xs.size == ys.size && xs.isNotEmpty())
        if (x <= xs.first()) return ys.first()
        if (x >= xs.last()) return ys.last()

        var lo = 0
        var hi = xs.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (xs[mid] <= x) lo = mid else hi = mid
        }
        val t = (x - xs[lo]) / (xs[hi] - xs[lo])
        return ys[lo] + t * (ys[hi] - ys[lo])
    }

    internal fun isStrictlyIncreasingFinite(a: DoubleArray): Boolean {
        if (a.any { !it.isFinite() }) return false
        for (i in 1 until a.size) if (a[i] <= a[i - 1]) return false
        return true
    }

    // ── 2D RPM × Load binning ───────────────────────────────────────────

    /** RPM bins for 2D grid: 1000–7000 @ 500 RPM steps. */
    val DEFAULT_2D_RPM_BINS = doubleArrayOf(
        1000.0, 1500.0, 2000.0, 2500.0, 3000.0, 3500.0,
        4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0, 7000.0
    )

    /** Load bins for 2D grid: 20–200 % @ 20 % steps. */
    val DEFAULT_2D_LOAD_BINS = doubleArrayOf(
        20.0, 40.0, 60.0, 80.0, 100.0, 120.0, 140.0, 160.0, 180.0, 200.0
    )

    /** Extended load bins covering big-turbo EA855 EVO builds up to 360 % load. */
    val EXTENDED_2D_LOAD_BINS = doubleArrayOf(
        20.0, 50.0, 80.0, 110.0, 140.0, 170.0, 200.0, 240.0, 280.0, 320.0, 360.0
    )

    // ── Log-driven refinement & auto-tune (delegated to PfiLogRefiner) ──

    fun refineFromLog(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0
    ): PfiShareResult = PfiLogRefiner.refineFromLog(logData, minThrottlePercent)

    fun isFuelCutRow(logData: Map<Header, List<Double>>, index: Int): Boolean =
        PfiLogRefiner.isFuelCutRow(logData, index)

    fun selectLoadBinsForLog(
        logData: Map<Header, List<Double>>,
        rowSwitches: Set<Int>? = null,
    ): DoubleArray = PfiLogRefiner.selectLoadBinsForLog(logData, rowSwitches)

    fun resolveBinKrkateContext(
        maps: List<Pair<TableDefinition, Map3d>>,
        logData: Map<Header, List<Double>>? = null,
        minThrottlePercent: Double = 80.0,
        selectedSwitch: Int? = null,
        rowSwitches: Set<Int>? = null,
        namedPortKrkate: Double? = null,
        namedDirectKrkate: Double? = null,
    ): BinKrkateContext? = PfiLogRefiner.resolveBinKrkateContext(
        maps, logData, minThrottlePercent, selectedSwitch, rowSwitches, namedPortKrkate, namedDirectKrkate,
    )

    fun extractLoggedEthanolPercent(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0,
        targetMapSwitch: Int? = null,
        rowSwitches: Set<Int>? = null,
    ): Double? = PfiLogRefiner.extractLoggedEthanolPercent(logData, minThrottlePercent, targetMapSwitch, rowSwitches)

    fun extractLoggedMapSwitch(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0
    ): Int? = PfiLogRefiner.extractLoggedMapSwitch(logData, minThrottlePercent)

    fun autoTunePfiFromLog(
        logData: Map<Header, List<Double>>,
        targetDiOnTimeMs: Double,
        rpmBins: DoubleArray,
        loadBins: DoubleArray,
        portKrkte: Double,
        directKrkte: Double,
        diMaxOnTimeMs: Double = targetDiOnTimeMs,
        pressureContext: InjectionPressureContext? = null,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null,
        minThrottlePercent: Double = 80.0,
        preserveSafeLoggedShare: Boolean = false,
        targetMapSwitch: Int? = null,
        targetFuelBank: Med17FuelBank? = null,
        fuelBlendCurve: BlendCurve? = null,
        gdiGasKrkate: Double? = null,
        gdiEthKrkate: Double? = null,
        rowSwitches: Set<Int>? = null,
        gdiGasKrkateBySwitch: Map<Int, Double> = emptyMap(),
        gdiEthKrkateBySwitch: Map<Int, Double> = emptyMap(),
    ): LogDrivenPfiTuneResult = PfiLogRefiner.autoTunePfiFromLog(
        logData = logData,
        targetDiOnTimeMs = targetDiOnTimeMs,
        rpmBins = rpmBins,
        loadBins = loadBins,
        portKrkte = portKrkte,
        directKrkte = directKrkte,
        diMaxOnTimeMs = diMaxOnTimeMs,
        pressureContext = pressureContext,
        targetLambda = targetLambda,
        portDeadTimeMs = portDeadTimeMs,
        diWindowCrankDeg = diWindowCrankDeg,
        minThrottlePercent = minThrottlePercent,
        preserveSafeLoggedShare = preserveSafeLoggedShare,
        targetMapSwitch = targetMapSwitch,
        targetFuelBank = targetFuelBank,
        fuelBlendCurve = fuelBlendCurve,
        gdiGasKrkate = gdiGasKrkate,
        gdiEthKrkate = gdiEthKrkate,
        rowSwitches = rowSwitches,
        gdiGasKrkateBySwitch = gdiGasKrkateBySwitch,
        gdiEthKrkateBySwitch = gdiEthKrkateBySwitch,
    )

    // ── DS1 PFI write target planning (delegated to PfiDs1TargetPlanner) ─

    fun enumerateDs1PfiShareTables(maps: List<Pair<TableDefinition, Map3d>>): Ds1PfiShareCatalog =
        PfiDs1TargetPlanner.enumerateDs1PfiShareTables(maps)

    fun resolvePfiWriteTargets(
        catalog: Ds1PfiShareCatalog,
        scope: PfiWriteScope,
        mapSwitch: Int? = null,
        ethanolPercent: Double? = null,
        includeNative: Boolean = false,
        fallbackNative: Pair<TableDefinition, Map3d>? = catalog.nativeWarm
    ): List<Pair<TableDefinition, Map3d>> = PfiDs1TargetPlanner.resolvePfiWriteTargets(
        catalog = catalog,
        scope = scope,
        mapSwitch = mapSwitch,
        ethanolPercent = ethanolPercent,
        includeNative = includeNative,
        fallbackNative = fallbackNative
    )

    fun resampleForPfiSplitMap(
        reverseResult: ReversePfiResult,
        targetMap: Map3d,
        zOnly: Boolean = false
    ): Map3d = PfiDs1TargetPlanner.resampleForPfiSplitMap(reverseResult, targetMap, zOnly)

    fun resampleForAvgTempPfiSplitMap(
        reverseResult: ReversePfiResult,
        targetMap: Map3d,
        zOnly: Boolean = false
    ): Map3d = PfiDs1TargetPlanner.resampleForAvgTempPfiSplitMap(reverseResult, targetMap, zOnly)

    fun raiseOnlyAgainst(
        proposed: Map3d,
        currentBinMap: Map3d,
        zOnly: Boolean = true
    ): Map3d = PfiDs1TargetPlanner.raiseOnlyAgainst(proposed, currentBinMap, zOnly)

    // ── 2D RPM × Load binning (delegated to PfiLogRefiner) ──────────────

    fun refineFromLog2d(
        logData: Map<Header, List<Double>>,
        rpmBins: DoubleArray = DEFAULT_2D_RPM_BINS,
        loadBins: DoubleArray = DEFAULT_2D_LOAD_BINS
    ): PfiShare2dResult = PfiLogRefiner.refineFromLog2d(logData, rpmBins, loadBins)

    fun nearestBinIndex(value: Double, bins: DoubleArray): Int =
        PfiLogRefiner.nearestBinIndex(value, bins)

    fun interpolatedBinWeights(value: Double, bins: DoubleArray): List<Pair<Int, Double>> =
        PfiLogRefiner.interpolatedBinWeights(value, bins)

    fun interpolateEmptyCells(
        grid: Array<DoubleArray>,
        counts: Array<IntArray>,
        fallbackByRpm: DoubleArray = DoubleArray(grid.size) { 50.0 }
    ) = PfiLogRefiner.interpolateEmptyCells(grid, counts, fallbackByRpm)
}
