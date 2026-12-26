package domain.model.me7

import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import java.util.Locale
import kotlin.math.abs

/** Datasheet 2-point linearization preset for a Bosch / motorsport MAP sensor. */
data class MapSensorPreset(
    val name: String,
    val maxPressureBar: Double,
    val v1: Double,
    val p1Hpa: Double,
    val v2: Double,
    val p2Hpa: Double,
    val notes: String
)

/** Computed `DSLGRAD` / `DSLOFS` scaling values for both physical and ECU (stock vs 5120) space. */
data class MapSensorScalingResult(
    val realSlopeHpaPerV: Double,
    val realOffsetHpa: Double,
    val ecuDslgradHpaPerV: Double,
    val ecuDslofsHpa: Double,
    val hack5120: Boolean,
    val pressureAt0VHpa: Double,
    val pressureAt5VHpa: Double,
    val warnings: List<String>
)

/**
 * Bosch ME7 MAP sensor linearization calculator (`DSLGRAD` & `DSLOFS`).
 *
 * Per ME7 Funktionsrahmen (`%DSL` / `pvd_w = DSLGRAD * udsl_w + DSLOFS`):
 * - `DSLGRAD` = `(P2 - P1) / (V2 - V1)` [hPa / V]
 * - `DSLOFS`  = `P1 - DSLGRAD * V1` [hPa]
 *
 * In **5120-hack mode**, ME7 operates internally at half pressure (`1 ECU hPa = 2 physical hPa`)
 * so 4-bar / 5-bar sensors fit within ME7's 16-bit 2560 hPa ceiling:
 * - `ecuDslgrad = realSlope / 2.0`
 * - `ecuDslofs  = realOffset / 2.0`
 */
object MapSensorWizard {

    /**
     * Top-bar preset pills for the ME7 MAP Sensor page.
     *
     * [STOCK] matches the OEM 8D0907551M factory raw words (`34624` / `-420` native, `17312` / `-210` in 5120 mode:
     * `541.000 hPa/V`, `-16.40625 hPa`) so opening a stock BIN shows zero spurious diff. The bar presets use
     * real Bosch datasheet calibration points from [PRESETS].
     */
    enum class MapSensorPill(
        val label: String,
        val tagSuffix: String,
        val v1: Double,
        val p1Hpa: Double,
        val v2: Double,
        val p2Hpa: Double,
        val partNumber: String
    ) {
        STOCK("Stock", "stock", 0.40, 199.99, 4.65, 2499.24, "Bosch 0 261 230 013 (OEM 551M)"),
        BAR_2_5("2.5 bar", "2_5", 0.40, 200.0, 4.65, 2500.0, "Bosch 0 261 230 013"),
        BAR_3_0("3.0 bar", "3_0", 0.40, 200.0, 4.65, 3000.0, "Bosch 0 281 002 401"),
        BAR_4_0("4.0 bar", "4_0", 0.40, 200.0, 4.65, 4000.0, "Bosch 0 281 002 456")
    }

    val PRESETS: List<MapSensorPreset> = listOf(
        MapSensorPreset(
            name = "Stock 2.5 bar (Bosch 0 261 230 013 / 551M)",
            maxPressureBar = 2.5,
            v1 = 0.40,
            p1Hpa = 200.0,
            v2 = 4.65,
            p2Hpa = 2500.0,
            notes = "OEM B5 S4 / 1.8T 2.5 bar sensor (max ~2550 hPa abs / ~22 PSI boost)."
        ),
        MapSensorPreset(
            name = "Bosch 3.0 bar (0 281 002 401 / TDI)",
            maxPressureBar = 3.0,
            v1 = 0.40,
            p1Hpa = 200.0,
            v2 = 4.65,
            p2Hpa = 3000.0,
            notes = "3.0 bar sensor (~29 PSI boost). Exceeds ME7 native 2560 hPa cap — requires 5120 mode above ~22 PSI."
        ),
        MapSensorPreset(
            name = "Bosch 4.0 bar (0 281 002 456 / 03K 906 051)",
            maxPressureBar = 4.0,
            v1 = 0.40,
            p1Hpa = 200.0,
            v2 = 4.65,
            p2Hpa = 4000.0,
            notes = "4.0 bar sensor (~43 PSI boost). Standard sensor for 5120-hack Stage 3+ ME7 builds."
        ),
        MapSensorPreset(
            name = "Bosch 5.0 bar (0 261 230 119 / Motorsport)",
            maxPressureBar = 5.0,
            v1 = 0.50,
            p1Hpa = 500.0,
            v2 = 4.50,
            p2Hpa = 5000.0,
            notes = "5.0 bar motorsport sensor (~58 PSI boost). Requires 5120-hack mode on ME7."
        )
    )

    /** Calculate `DSLGRAD` and `DSLOFS` from two datasheet calibration points `(v1, p1Hpa)` and `(v2, p2Hpa)`. */
    fun calculate(
        v1: Double,
        p1Hpa: Double,
        v2: Double,
        p2Hpa: Double,
        hack5120: Boolean = false
    ): MapSensorScalingResult {
        require(v1.isFinite() && v2.isFinite() && v2 > v1) {
            "V2 must be finite and strictly greater than V1"
        }
        require(p1Hpa.isFinite() && p2Hpa.isFinite() && p2Hpa > p1Hpa && p1Hpa >= 0.0) {
            "P2 must be finite and strictly greater than P1 (with P1 >= 0)"
        }

        val realSlope = (p2Hpa - p1Hpa) / (v2 - v1)
        val realOffset = p1Hpa - realSlope * v1
        val scale = if (hack5120) 0.5 else 1.0
        val ecuSlope = realSlope * scale
        val ecuOffset = realOffset * scale
        val p0 = realOffset
        val p5 = realSlope * 5.0 + realOffset

        val warnings = mutableListOf<String>()
        if (p5 > 2560.0 && !hack5120) {
            warnings += String.format(
                Locale.ROOT,
                "Sensor reads up to %.0f hPa at 5.0V — ME7 native boost ceiling is 2560 hPa. Enable 5120-Hack Mode to halve DSLGRAD/DSLOFS into ECU space.",
                p5
            )
        }
        if (ecuSlope > 1024.0) {
            warnings += String.format(
                Locale.ROOT,
                "DSLGRAD (%.2f hPa/V) exceeds standard 16-bit range (1024 hPa/V at 0.015625 scale) — verify 5120 mode and XDF scaling.",
                ecuSlope
            )
        }

        return MapSensorScalingResult(
            realSlopeHpaPerV = realSlope,
            realOffsetHpa = realOffset,
            ecuDslgradHpaPerV = ecuSlope,
            ecuDslofsHpa = ecuOffset,
            hack5120 = hack5120,
            pressureAt0VHpa = p0,
            pressureAt5VHpa = p5,
            warnings = warnings
        )
    }

    /**
     * Returns the linear per-count Z-axis slope (`|f(1) - f(0)|`) of [def], or null if non-linear.
     */
    fun linearZSlope(def: TableDefinition): Double? = runCatching {
        val s = abs(BinWriter.decodeRaw(def.zAxis, 1) - BinWriter.decodeRaw(def.zAxis, 0))
        if (s.isFinite() && s > 0.0) s else null
    }.getOrNull()

    /** True when a `DSLGRAD` XDF definition uses 2x 5120 display scaling (~0.03125 vs native 0.015625). */
    fun is5120ScaledDslgrad(def: TableDefinition): Boolean =
        (linearZSlope(def) ?: 0.0) > 0.023

    /** True when a `DSLOFS` XDF definition uses 2x 5120 display scaling (~0.078125 vs native 0.039063). */
    fun is5120ScaledDslofs(def: TableDefinition): Boolean =
        (linearZSlope(def) ?: 0.0) > 0.058

    /** The BIN's `DSLGRAD` in the ECU's own hPa/V, whichever scale the definition shows it in. */
    fun ecuDslgrad(slope: Pair<TableDefinition, Map3d>): Double =
        slope.second.zAxis[0][0] * (if (is5120ScaledDslgrad(slope.first)) 0.5 else 1.0)

    /** The BIN's `DSLOFS` in the ECU's own hPa, whichever scale the definition shows it in. */
    fun ecuDslofs(offset: Pair<TableDefinition, Map3d>): Double =
        offset.second.zAxis[0][0] * (if (is5120ScaledDslofs(offset.first)) 0.5 else 1.0)

    /**
     * Physical sensor transfer line `(slopeHpaPerV, offsetHpa)` for the open BIN's `DSLGRAD`/`DSLOFS`.
     *
     * In 5120 mode, the ECU stores half-pressure slope and offset in its own units, so physical pressure is `2×`
     * the ECU values.
     */
    fun physicalCurveFromBin(
        gradPair: Pair<TableDefinition, Map3d>,
        ofsPair: Pair<TableDefinition, Map3d>,
        hack5120: Boolean
    ): Pair<Double, Double> {
        val factor = if (hack5120) 2.0 else 1.0
        return (ecuDslgrad(gradPair) * factor) to (ecuDslofs(ofsPair) * factor)
    }

    /**
     * Returns the [MapSensorPill] whose ECU `DSLGRAD`/`DSLOFS` matches the open BIN within ~1 raw 16-bit count
     * (native resolution: `0.015625` hPa/V for `DSLGRAD`, `0.0390625` hPa for `DSLOFS`), or `null` if the BIN
     * holds a custom sensor (e.g., 5.0 bar or hand-tuned datasheet values).
     */
    fun matchingPill(
        gradPair: Pair<TableDefinition, Map3d>,
        ofsPair: Pair<TableDefinition, Map3d>,
        hack5120: Boolean
    ): MapSensorPill? {
        val curGrad = ecuDslgrad(gradPair)
        val curOfs = ecuDslofs(ofsPair)
        val gradTol = 0.015625 * 1.5
        val ofsTol = 0.0390625 * 1.5
        return MapSensorPill.entries.firstOrNull { pill ->
            val calc = calculate(pill.v1, pill.p1Hpa, pill.v2, pill.p2Hpa, hack5120)
            abs(calc.ecuDslgradHpaPerV - curGrad) <= gradTol &&
                abs(calc.ecuDslofsHpa - curOfs) <= ofsTol
        }
    }

    /**
     * Computes the exact engineering values to write through [gradDef] and [ofsDef] so the
     * raw 16-bit BIN words always match [result]'s ECU target. A 2x 5120-scaled view (the only one in
     * `5120-nyet.xdf`, and the one of two the merge keeps from the 2017 551M XDFs) shows twice what the
     * ECU reads, on a stock BIN too, so it takes twice the ECU value.
     */
    fun writeValuesForDefinitions(
        result: MapSensorScalingResult,
        gradDef: TableDefinition,
        ofsDef: TableDefinition
    ): Pair<Double, Double> {
        val gradWriteVal = result.ecuDslgradHpaPerV * (if (is5120ScaledDslgrad(gradDef)) 2.0 else 1.0)
        val ofsWriteVal = result.ecuDslofsHpa * (if (is5120ScaledDslofs(ofsDef)) 2.0 else 1.0)
        return gradWriteVal to ofsWriteVal
    }

    /**
     * Resolve the standard (non-`1/2`) `DSLGRAD` and `DSLOFS` scalar definitions from [mapList].
     *
     * Preferring the native 1x definition (`0.015625` / `0.039063`) when present avoids
     * ambiguity; when an XDF only contains 2x 5120-scaled definitions, pair with
     * [writeValuesForDefinitions] so raw ECU bytes are never double-halved.
     */
    fun resolveDslDefinitions(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Pair<Pair<TableDefinition, Map3d>?, Pair<TableDefinition, Map3d>?> {
        fun pickStandard(symbol: String): Pair<TableDefinition, Map3d>? {
            val matches = mapList.filter { (d, m) ->
                d.tableName.equals(symbol, ignoreCase = true) &&
                    m.zAxis.size == 1 && (m.zAxis.firstOrNull()?.size ?: 0) == 1
            }
            if (matches.isEmpty()) return null
            // Prefer the definition with the smallest per-count linear scale (native 1x: 0.015625 for
            // DSLGRAD, 0.039063 for DSLOFS) over any 2x 5120 display alias (0.03125 / 0.078126), even
            // when the XDF omits "1/2" from the description text.
            val nonHalf = matches.filterNot { (d, _) ->
                d.tableDescription.contains("1/2") || d.tableName.contains("5120")
            }.ifEmpty { matches }
            return nonHalf.minByOrNull { (d, _) -> linearZSlope(d) ?: Double.POSITIVE_INFINITY }
                ?: matches.first()
        }
        return pickStandard("DSLGRAD") to pickStandard("DSLOFS")
    }
}
