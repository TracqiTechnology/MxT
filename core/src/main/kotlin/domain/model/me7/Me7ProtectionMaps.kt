package domain.model.me7

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** Audit comparing a rescaled ME7 `KFMIOP` map against the full-pedal torque `KFMIZUFIL` allows. */
data class TorqueMonitorAudit(
    val totalCells: Int,
    val exceededCellCount: Int,
    val maxExceedancePct: Double,
    val proposedKfmizufil: Map3d,
    val warning: String?
)

/** Helper for ME7 5120-hack pressure scaling & auto-detection. */
object Hack5120Mode {

    /** Converts physical pressure (mbar) to ECU internal pressure (mbar). */
    fun toEcuPressureMbar(physicalMbar: Double, hack5120: Boolean): Double =
        if (hack5120) physicalMbar * 0.5 else physicalMbar

    /** Converts ECU internal pressure (mbar) to physical pressure (mbar). */
    fun toPhysicalPressureMbar(ecuMbar: Double, hack5120: Boolean): Double =
        if (hack5120) ecuMbar * 2.0 else ecuMbar

    /** Linear per-count slope (`|f(1) - f(0)|`) for an axis, or null if non-linear/unavailable. */
    fun linearSlope(axis: AxisDefinition?): Double? = axis?.let { ax ->
        runCatching {
            val s = abs(BinWriter.decodeRaw(ax, 1) - BinWriter.decodeRaw(ax, 0))
            if (s.isFinite() && s > 0.0) s else null
        }.getOrNull()
    }

    /** Whether [def] shows a 16-bit KFURL at half the ECU's 0.3 / 65536 a count, as a 5120 hPa sensor makes it. */
    fun is5120ScaledKfurl(def: TableDefinition): Boolean =
        def.zAxis.sizeBits == 16 && (linearSlope(def.zAxis) ?: 0.0) in 1.5e-6..3.4e-6

    /** Whether [def] shows a 16-bit KFPRG at twice the ECU's 2560 / 65536 hPa a count, as a 5120 hPa sensor makes it. */
    fun is5120ScaledKfprg(def: TableDefinition): Boolean =
        def.zAxis.sizeBits == 16 && (linearSlope(def.zAxis) ?: 0.0) in 0.060..0.120

    /** Whether the selected view doubles the pressure scale of the resolved stock BIN. */
    fun isStockSensorBehind5120View(kfurl: Pair<TableDefinition, Map3d>, hack5120: Boolean): Boolean =
        !hack5120 && CalibrationPlatformService.me7View(kfurl.first) == CalibrationPlatform.ME7_5120

    /**
     * Inspects loaded ME7 maps and returns a non-null hint if the BIN looks like a 5120-hack calibration
     * (e.g. `KFURL` doubled to ~0.18–0.25 %/hPa, `DSLGRAD` halved in native ECU units, or halved
     * `KFDLULS`/`KFLDRQ2` boost-deviation axes).
     */
    fun detectHintFromBin(mapList: List<Pair<TableDefinition, Map3d>>): String? {
        if (mapList.isEmpty()) return null
        // Prefer native-slope KFURL (~4.58e-6) over 5120-display alias (~3e-6) when dual views exist
        // so opening a 5120 BIN with a dual XDF reliably detects doubled raw KFURL counts.
        val kfurl = mapList
            .filter { (d, m) ->
                val tn = d.tableName.trim()
                val maxZ = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
                val slope = linearSlope(d.zAxis)
                val isExact = tn.equals("KFURL", ignoreCase = true)
                val isPrefix = isExact ||
                    tn.startsWith("KFURL_", ignoreCase = true) ||
                    tn.startsWith("KFURL ", ignoreCase = true) ||
                    tn.startsWith("[KFURL]", ignoreCase = true)
                val slopeValid = (slope != null && slope < 1e-4) || (isExact && (slope == null || slope == 1.0))
                m.zAxis.isNotEmpty() &&
                    !Me7ProtectionMaps.isAxisOrPointerTable(d) &&
                    maxZ in 0.02..0.45 &&
                    isPrefix &&
                    slopeValid
            }
            .maxByOrNull { (d, _) -> linearSlope(d.zAxis) ?: 0.0 }
        val maxKfurl = kfurl?.second?.zAxis?.flatMap { it.asList() }?.filter { it.isFinite() }?.maxOrNull()
        val kfurlSlope = linearSlope(kfurl?.first?.zAxis)
        // Only treat KFURL as authoritative when not already using a halved 5120-display XDF equation (slope > 3.4e-6):
        // doubled 0.17..0.45 confirms 5120 immediately; stock 0.02..0.17 vetoes only the weak KFDLULS/KFLDRQ2
        // axis-max heuristics below (never an explicit halved DSLGRAD from a staged 5120 MAP conversion).
        val nativeKfurlAuthoritative = maxKfurl != null && (kfurlSlope == null || kfurlSlope > 3.4e-6)
        if (nativeKfurlAuthoritative && maxKfurl!! in 0.17..0.45) {
            return String.format(
                Locale.ROOT,
                "5120-hack indicators detected in BIN: KFURL peaks at %.4f %%/hPa (~2× standard 0.106).",
                maxKfurl
            )
        }
        val (dslgradPair, _) = MapSensorWizard.resolveDslDefinitions(mapList)
        val rawDslgrad = dslgradPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
        if (dslgradPair != null && rawDslgrad != null && rawDslgrad.isFinite() && rawDslgrad > 0.0) {
            // Normalize 2x 5120-scaled XDF (0.03125 * X) back to native 1x ECU hPa/V so stock 2.5bar (270),
            // 3bar (329), and 4bar (447) 5120 BINs are all recognized without false-triggering on stock 541 hPa/V.
            val nativeDslgrad = if (MapSensorWizard.is5120ScaledDslgrad(dslgradPair.first)) rawDslgrad * 0.5 else rawDslgrad
            if (nativeDslgrad in 200.0..485.0) {
                return String.format(
                    Locale.ROOT,
                    "5120-hack hint: native DSLGRAD is %.1f hPa/V (consistent with a halved 5120-mode MAP sensor slope).",
                    nativeDslgrad
                )
            }
        }
        if (nativeKfurlAuthoritative && maxKfurl!! in 0.02..0.17) return null
        // Real 5120 BINs also halve KFDLULS / KFLDRQ2 pressure axes (e.g. KFDLULS max 2000 -> 1000 hPa,
        // KFLDRQ2 max 700 -> 350 hPa) even when prefixed/transposed or viewed through a 5120-scaled XDF.
        val kfdlulsMaxP = Me7ProtectionMaps.resolve(mapList, Me7ProtectionMaps.Me7MapSpec.KFDLULS)?.second?.let { m ->
            val xM = m.xAxis.maxOrNull() ?: 0.0
            val yM = m.yAxis.maxOrNull() ?: 0.0
            when {
                m.xAxis.size >= 4 && xM in 700.0..1150.0 -> xM
                m.yAxis.size >= 4 && xM > 2200.0 && yM in 700.0..1150.0 -> yM
                else -> null
            }
        }
        val kfldrq2MaxP = Me7ProtectionMaps.resolve(mapList, Me7ProtectionMaps.Me7MapSpec.KFLDRQ2)?.second?.let { m ->
            val xM = m.xAxis.maxOrNull() ?: 0.0
            val yM = m.yAxis.maxOrNull() ?: 0.0
            when {
                m.xAxis.size >= 4 && xM in 250.0..420.0 -> xM
                m.yAxis.size >= 4 && xM > 1000.0 && yM in 250.0..420.0 -> yM
                else -> null
            }
        }
        if (kfdlulsMaxP != null || kfldrq2MaxP != null) {
            return "5120-hack indicators detected in BIN: halved boost-deviation pressure axes (KFDLULS / KFLDRQ2)."
        }
        return null
    }

    private fun baroMedian(samples: List<Double>): Double? {
        val finite = samples.filter { it.isFinite() && it > 0.0 }.sorted()
        return finite.getOrNull(finite.size / 2)
    }

    /** True for half scale, false for normal ambient pressure, null when the samples do not establish either. */
    fun halfScaleFromBaro(samples: List<Double>): Boolean? {
        val median = baroMedian(samples) ?: return null
        return when (median) {
            in CalibrationDefaults.ME7_HALF_SCALE_LOG_BARO_RANGE -> true
            in CalibrationDefaults.ME7_NORMAL_LOG_BARO_RANGE -> false
            else -> null
        }
    }

    /** Detects halved `pus_w` from logged barometric pressure samples. */
    fun detectHintFromBaro(baroSamples: List<Double>): String? {
        val med = baroMedian(baroSamples) ?: return null
        return if (med in CalibrationDefaults.ME7_HALF_SCALE_LOG_BARO_RANGE) {
            String.format(
                Locale.ROOT,
                "5120-hack log detected: median pus_w is %.1f hPa (half of ambient baro).",
                med,
            )
        } else null
    }
}

/**
 * ME7 torque-monitor companion check (`KFMIZUFIL` / `KFMIZUOF`) and disambiguated table
 * resolution for ME7 boost, protection, PID, and WOT fueling maps.
 */
object Me7ProtectionMaps {

    /**
     * Checks whether [calculatedKfmiop] exceeds [kfmizufil] anywhere across the operating grid.
     *
     * On Bosch ME7 `KFMIZUFIL` (%MDZUL) is the most torque the ECU requests for a pedal position. Where its full-pedal
     * row is below `KFMIOP`, the ECU holds the request down there. [TorqueMonitor] checks it against the monitor.
     */
    fun checkKfmizufil(
        calculatedKfmiop: Map3d,
        kfmizufil: Map3d,
        marginPct: Double = 2.0,
        encodableMaxPct: Double = 99.6
    ): TorqueMonitorAudit {
        val rows = kfmizufil.zAxis.size
        val cols = kfmizufil.zAxis.firstOrNull()?.size ?: 0
        if (rows == 0 || cols == 0) {
            return TorqueMonitorAudit(0, 0, 0.0, Map3d(kfmizufil), null)
        }

        val zuRpmOnX = (kfmizufil.xAxis.maxOrNull() ?: 0.0) > (kfmizufil.yAxis.maxOrNull() ?: 0.0)
        val iopRpmOnX = (calculatedKfmiop.xAxis.maxOrNull() ?: 0.0) > (calculatedKfmiop.yAxis.maxOrNull() ?: 0.0)
        val zuNonRpmAxis = if (zuRpmOnX) kfmizufil.yAxis else kfmizufil.xAxis
        // On ME7 (%MDZUL), KFMIZUFIL's second axis is accelerator pedal position wped_w (0..60% PED),
        // NOT engine load rl (%). Only the WOT (top pedal) row caps WOT indicated torque; low-pedal
        // rows are intentionally low for stuck-throttle safety and must never be compared to KFMIOP load.
        val isPedalAxis = (zuNonRpmAxis.maxOrNull() ?: 0.0) in 10.0..85.0
        val iopLoadAxis = if (iopRpmOnX) calculatedKfmiop.yAxis else calculatedKfmiop.xAxis

        val outZ = Array(rows) { r -> Array(cols) { c -> kfmizufil.zAxis[r][c] } }
        var exceeded = 0
        var maxExceed = 0.0
        var total = 0

        if (isPedalAxis) {
            val topPedalIdx = if (zuRpmOnX) rows - 1 else cols - 1
            val rpmCount = if (zuRpmOnX) cols else rows
            for (k in 0 until rpmCount) {
                val r = if (zuRpmOnX) topPedalIdx else k
                val c = if (zuRpmOnX) k else topPedalIdx
                val curZu = kfmizufil.zAxis[r][c]
                if (!curZu.isFinite()) continue
                total++
                val rpm = if (zuRpmOnX) kfmizufil.xAxis.getOrElse(c) { 0.0 } else kfmizufil.yAxis.getOrElse(r) { 0.0 }
                val peakIopAtRpm = iopLoadAxis.maxOfOrNull { load ->
                    val v = if (iopRpmOnX) calculatedKfmiop.lookup(rpm, load) else calculatedKfmiop.lookup(load, rpm)
                    if (v.isFinite()) v else Double.NEGATIVE_INFINITY
                } ?: continue
                if (!peakIopAtRpm.isFinite()) continue
                val diff = peakIopAtRpm - curZu
                if (diff > 0.5) {
                    exceeded++
                    if (diff > maxExceed) maxExceed = diff
                    outZ[r][c] = max(curZu, (peakIopAtRpm + marginPct).coerceAtMost(encodableMaxPct))
                }
            }
        } else {
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val curZu = kfmizufil.zAxis[r][c]
                    if (!curZu.isFinite()) continue
                    total++
                    val rpm = if (zuRpmOnX) kfmizufil.xAxis.getOrElse(c) { 0.0 } else kfmizufil.yAxis.getOrElse(r) { 0.0 }
                    val load = if (zuRpmOnX) kfmizufil.yAxis.getOrElse(r) { 0.0 } else kfmizufil.xAxis.getOrElse(c) { 0.0 }
                    val iopVal = if (iopRpmOnX) {
                        calculatedKfmiop.lookup(rpm, load)
                    } else {
                        calculatedKfmiop.lookup(load, rpm)
                    }
                    if (!iopVal.isFinite()) continue
                    val diff = iopVal - curZu
                    if (diff > 0.5) {
                        exceeded++
                        if (diff > maxExceed) maxExceed = diff
                        outZ[r][c] = max(curZu, (iopVal + marginPct).coerceAtMost(encodableMaxPct))
                    }
                }
            }
        }

        val warning = if (exceeded > 0) {
            String.format(
                Locale.ROOT,
                "KFMIOP exceeds the torque KFMIZUFIL allows in %d of %d cell(s) (by up to +%.1f%%): the ECU limits torque there.",
                exceeded, total, maxExceed
            )
        } else null

        val proposed = Map3d(kfmizufil.xAxis.copyOf(), kfmizufil.yAxis.copyOf(), outZ)
        return TorqueMonitorAudit(
            totalCells = total,
            exceededCellCount = exceeded,
            maxExceedancePct = maxExceed,
            proposedKfmizufil = proposed,
            warning = warning
        )
    }

    /** Category of ME7 calibration maps managed by the Protection & Fueling screen. */
    enum class Me7MapSpec(
        val key: String,
        val displayTitle: String,
        val subtitle: String,
        val isFuelingGroup: Boolean = false
    ) {
        LDRXN("LDRXN", "LDRXN", "Max specified load (%) vs RPM — primary boost/load target"),
        LDRXNZK("LDRXNZK", "LDRXNZK", "Max specified load (%) during sustained knock"),
        KFLDHBN("KFLDHBN", "KFLDHBN", "Max compressor pressure ratio (p2/p1) vs RPM × IAT"),
        KFDLULS("KFDLULS", "KFDLULS", "Overboost deviation ceiling (hPa) before limp mode"),
        KFTARX("KFTARX", "KFTARX", "IAT-based LDRXN load derating factor vs RPM × IAT"),
        KFMIZUFIL("KFMIZUFIL", "KFMIZUFIL", "Most torque requested by pedal position (%)"),
        LDRQ0DY("LDRQ0DY", "LDRQ0DY", "ME7.1 Dynamic P-gain vs RPM"),
        LDRQ1DY("LDRQ1DY", "LDRQ1DY", "ME7.1 Dynamic I-gain vs RPM"),
        LDRQ1ST("LDRQ1ST", "LDRQ1ST", "ME7.1 Quasi-stationary I-gain vs RPM"),
        LDRQ0S("LDRQ0S", "LDRQ0S", "ME7.1 Quasi-stationary P-gain scalar"),
        KFLDRQ2("KFLDRQ2", "KFLDRQ2", "ME7.1 D-gain map vs RPM × lde"),
        LAMFA("LAMFA", "LAMFA (λ)", "Driver-requested lambda target vs RPM × pedal", isFuelingGroup = true),
        KFLBTS("KFLBTS", "KFLBTS (λ)", "Component-protection (EGT) lambda target vs RPM × load", isFuelingGroup = true),
        TABGBTS("TABGBTS", "TABGBTS (°C)", "Exhaust-gas temperature threshold activating KFLBTS", isFuelingGroup = true)
    }

    /**
     * Raw limit-table editors hosted in `Tools -> Limit Maps`.
     *
     * Excludes `KFTARX` (calculated on Intake Temp), `KFMIZUFIL` (calculated on Torque Monitor),
     * `LDRXN`, `LDRXNZK` and `KFLDHBN` (written on Boost Request), and `LAMFA` (written on Lambda Target),
     * while keeping them all in [Me7MapSpec] for `:ecu-me7` canonical map resolution.
     */
    val LIMIT_MAP_SPECS: List<Me7MapSpec> = Me7MapSpec.entries - setOf(
        Me7MapSpec.KFTARX, Me7MapSpec.KFMIZUFIL,
        Me7MapSpec.LDRXN, Me7MapSpec.LDRXNZK, Me7MapSpec.KFLDHBN,
        Me7MapSpec.LAMFA
    )

    private val PRESSURE_UNIT_TOKEN_REGEX = Regex("""(?<![a-z])(psi|m?bar)(?![a-z])""", RegexOption.IGNORE_CASE)

    /** True when [d] is a codeword, RAM address pointer, or standalone X/Y axis view rather than a calibration map. */
    fun isAxisOrPointerTable(d: TableDefinition): Boolean {
        val n = d.tableName.trim().lowercase(Locale.ROOT)
        val desc = d.tableDescription.trim().lowercase(Locale.ROOT)
        return n.startsWith("cw") || n.contains("codeword") || n.contains("code word") ||
            n.contains(" addr") ||
            desc == "x axis" || desc == "y axis" ||
            n.startsWith("axis:") ||
            n.endsWith(" axis") ||
            n.contains(" x nmot") || n.contains(" y nmot")
    }

    /** Resolve an ME7 table from [mapList] while disambiguating dual-view aliases (PSI vs %, AFR vs λ, 1/2 vs native). */
    fun resolve(
        mapList: List<Pair<TableDefinition, Map3d>>,
        spec: Me7MapSpec,
        hack5120: Boolean = false
    ): Pair<TableDefinition, Map3d>? {
        fun maxZ(m: Map3d): Double = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0

        fun is2d(m: Map3d): Boolean = m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
        val requires2d = spec in setOf(
            Me7MapSpec.KFLDHBN, Me7MapSpec.KFTARX, Me7MapSpec.KFMIZUFIL,
            Me7MapSpec.KFLDRQ2, Me7MapSpec.LAMFA, Me7MapSpec.KFLBTS
        )

        val candidates = mapList.filter { (d, m) ->
            if (m.zAxis.isEmpty() || isAxisOrPointerTable(d)) return@filter false
            if (requires2d && !is2d(m)) return@filter false
            val tn = d.tableName.trim()
            when (spec) {
                Me7MapSpec.LDRXN -> !tn.contains("LDRXNZK", ignoreCase = true) &&
                    (tn.equals("LDRXN", ignoreCase = true) ||
                        tn.startsWith("LDRXN_", ignoreCase = true) ||
                        tn.startsWith("LDRXN ", ignoreCase = true) ||
                        tn.startsWith("[LDRXN]", ignoreCase = true))
                Me7MapSpec.KFLDHBN -> tn.equals("KFLDHBN", ignoreCase = true) ||
                    tn.startsWith("KFLDHBN_", ignoreCase = true) ||
                    tn.startsWith("KFLDHBN ", ignoreCase = true) ||
                    tn.startsWith("[KFLDHBN]", ignoreCase = true)
                Me7MapSpec.KFLBTS -> tn.equals("KFLBTS", ignoreCase = true) ||
                    tn.startsWith("KFLBTS_", ignoreCase = true) ||
                    tn.startsWith("KFLBTS ", ignoreCase = true) ||
                    tn.startsWith("[KFLBTS]", ignoreCase = true)
                Me7MapSpec.LAMFA -> tn.equals("LAMFA", ignoreCase = true) ||
                    tn.startsWith("LAMFA ", ignoreCase = true) ||
                    tn.startsWith("[LAMFA]", ignoreCase = true) ||
                    (tn.startsWith("LAMFA_", ignoreCase = true) && !tn.startsWith("LAMFA_W", ignoreCase = true))
                else -> tn.equals(spec.key, ignoreCase = true) ||
                    tn.startsWith("${spec.key}_", ignoreCase = true) ||
                    tn.startsWith("${spec.key} ", ignoreCase = true) ||
                    tn.startsWith("[${spec.key}]", ignoreCase = true)
            }
        }
        if (candidates.isEmpty()) return null

        return when (spec) {
            Me7MapSpec.LDRXN, Me7MapSpec.LDRXNZK -> {
                val nonPressure = candidates.filterNot { (d, _) ->
                    d.tableDescription.contains("psi", ignoreCase = true) ||
                        d.zAxis.unit.contains("psi", ignoreCase = true) ||
                        d.zAxis.unit.equals("bar", ignoreCase = true)
                }.ifEmpty { candidates }
                nonPressure.maxByOrNull { (_, m) -> maxZ(m) }
            }
            Me7MapSpec.KFLDHBN -> {
                // Prefer dimensionless compressor pressure ratio views (0.5..8.0) over gauge mbar/bar or PSI views,
                // using word boundaries so "barometric" / "baro" descriptions are never misclassified as gauge bar,
                // and falling back to in-range views (e.g. "bar/bar" ratio) before out-of-range PSI/mbar candidates.
                val inRatioRange = candidates.filter { (_, m) -> maxZ(m) in 0.5..8.0 }
                val ratioViews = inRatioRange.filterNot { (d, _) ->
                    PRESSURE_UNIT_TOKEN_REGEX.containsMatchIn("${d.tableName} ${d.tableDescription} ${d.zAxis.unit}")
                }.ifEmpty { inRatioRange }.ifEmpty { candidates }
                ratioViews.first()
            }
            Me7MapSpec.LAMFA, Me7MapSpec.KFLBTS -> {
                // Prefer lambda (0.5..1.2) over AFR (9..16) view!
                val lambdaViews = candidates.filter { (d, m) ->
                    val max = maxZ(m)
                    !d.tableDescription.contains("afr", ignoreCase = true) &&
                        !d.zAxis.unit.contains("afr", ignoreCase = true) &&
                        max in 0.4..2.0
                }
                lambdaViews.firstOrNull() ?: candidates.minByOrNull { (_, m) -> abs(maxZ(m) - 1.0) }
            }
            Me7MapSpec.KFDLULS -> {
                // Real ECUs define KFDLULS as 2D (e.g., 551M 8×8) OR 1D Kennlinie (e.g., 2350WRHJ 1×8).
                // Prefer 2D when present so a 1D KFDLULS_ERR scalar/vector decoy never shadows 2D KFDLULS,
                // while still resolving genuine 1D KFDLULS tables on single-axis ECUs.
                val kfdlulsCands = candidates.filter { (_, m) -> is2d(m) }.ifEmpty { candidates }
                // In 5120 mode, KFDLULS 5120 display view has larger per-count hPa slope (e.g. 20 vs 10 hPa/count,
                // or "1/2" in description); in stock mode prefer the smaller native slope without "1/2".
                val byDesc = if (hack5120) {
                    kfdlulsCands.filter { (d, _) -> d.tableDescription.contains("1/2") || d.tableName.contains("5120") }
                } else {
                    kfdlulsCands.filterNot { (d, _) -> d.tableDescription.contains("1/2") || d.tableName.contains("5120") }
                }
                if (byDesc.isNotEmpty() && byDesc.size < kfdlulsCands.size) {
                    byDesc.first()
                } else if (kfdlulsCands.size > 1) {
                    if (hack5120) kfdlulsCands.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 }
                    else kfdlulsCands.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
                } else {
                    kfdlulsCands.first()
                }
            }
            Me7MapSpec.KFLDRQ2, Me7MapSpec.LDRQ0DY, Me7MapSpec.LDRQ1DY, Me7MapSpec.LDRQ1ST, Me7MapSpec.LDRQ0S -> {
                // Dual XDFs (e.g. 20190711.xdf, 5120-nyet.xdf) define stock (0.05 * X) and 5120 (0.025 * X)
                // views at the same address. Pick smaller slope (0.025) in 5120 mode and larger (0.05) in stock mode.
                if (candidates.size > 1) {
                    if (hack5120) candidates.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
                    else candidates.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 }
                } else {
                    candidates.first()
                }
            }
            else -> candidates.first()
        }
    }
}
