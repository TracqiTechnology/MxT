package data.parser.csv

import data.parser.winols.WinOlsScale
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/** A CSV map withheld from the merged definitions: a temperature offset or the width of an axis is not known. */
data class WithheldCsvMap(val name: String, val reason: String)

/** Result of converting WinOLS CSV rows into [TableDefinition]s. */
data class CsvConversion(
    val tables: List<TableDefinition>,
    val withheld: List<WithheldCsvMap>,
)

/**
 * Converts [WinOlsCsvMapDefinition] objects (from WinOLS CSV exports) into
 * [TableDefinition] objects that BinParser can use directly.
 *
 * This bridge allows calibration workflows to function with a WinOLS CSV
 * export alone — no XDF file required.
 */
object WinOlsCsvDefinitionAdapter {

    private const val REASON_VALUE_OFFSET = "no CSV temperature offset"
    private const val REASON_AXIS_OFFSET = "no CSV temperature axis offset"
    private const val REASON_AXIS_WIDTH = "no CSV axis width"

    private val TEMPERATURE_UNITS = setOf("grad c", "°c", "degc", "deg c", "celsius")

    private data class ZEncoding(val signed: Boolean, val offset: Double)

    /**
     * Convert a list of CSV map definitions to XDF-compatible [TableDefinition]s,
     * withholding any temperature map or temperature-axis map whose offset cannot be resolved.
     * Entries with no valid address (`address <= 0`) are excluded.
     */
    fun toTableDefinitions(csvDefs: List<WinOlsCsvMapDefinition>): List<TableDefinition> =
        convert(csvDefs).tables

    /**
     * Convert [csvDefs] to [TableDefinition]s, consulting [axisFrom] for any temperature axis
     * whose offset the CSV export does not carry, and for the width of any axis: a definition that
     * lists the same axis knows it. Maps with an unresolved temperature offset or axis width are
     * withheld and reported in [CsvConversion.withheld].
     */
    fun convert(
        csvDefs: List<WinOlsCsvMapDefinition>,
        axisFrom: (address: Int, sizeBits: Int, count: Int) -> AxisDefinition? = { _, _, _ -> null },
    ): CsvConversion {
        val tables = mutableListOf<TableDefinition>()
        val withheld = mutableListOf<WithheldCsvMap>()
        val withheldNames = mutableSetOf<String>()

        fun withhold(name: String, reason: String) {
            if (withheldNames.add(name.lowercase(Locale.ROOT))) {
                withheld += WithheldCsvMap(name, reason)
            }
        }

        for (csv in csvDefs) {
            if (!csv.hasAddress) continue

            val zEncoding = deriveZEncoding(csv)
            if (zEncoding == null && isTemperatureUnit(csv.units)) {
                withhold(csv.id, REASON_VALUE_OFFSET)
                continue
            }

            fun widthOf(address: Int, count: Int, own: Int?): Int? =
                listOf(8, 16).filter { axisFrom(address, it, count) != null }.singleOrNull() ?: own

            val xBits = if (csv.hasXAxis) widthOf(csv.xAddress, csv.columns, csv.xSizeBits) else csv.sizeBits
            val yBits = if (csv.hasYAxis) widthOf(csv.yAddress, csv.rows, csv.ySizeBits) else csv.sizeBits
            if (xBits == null || yBits == null) {
                // No definition lists the axis, so a temperature axis lacks its offset as well: say that, as before.
                val temperature = xBits == null && isTemperatureUnit(csv.xUnits) || yBits == null && isTemperatureUnit(csv.yUnits)
                withhold(csv.id, if (temperature) REASON_AXIS_OFFSET else REASON_AXIS_WIDTH)
                continue
            }

            val xAxis = if (csv.hasXAxis) {
                val built = buildXAxis(csv, xBits)
                if (isTemperatureUnit(csv.xUnits)) {
                    val hit = axisFrom(csv.xAddress, xBits, csv.columns)
                    if (hit == null) {
                        withhold(csv.id, REASON_AXIS_OFFSET)
                        continue
                    }
                    built.copy(equation = hit.equation, unit = hit.unit, type = hit.type)
                } else built
            } else null

            val yAxis = if (csv.hasYAxis) {
                val built = buildYAxis(csv, yBits)
                if (isTemperatureUnit(csv.yUnits)) {
                    val hit = axisFrom(csv.yAddress, yBits, csv.rows)
                    if (hit == null) {
                        withhold(csv.id, REASON_AXIS_OFFSET)
                        continue
                    }
                    built.copy(equation = hit.equation, unit = hit.unit, type = hit.type)
                } else built
            } else null

            val zAxis = buildZAxis(csv, zEncoding)
            tables += TableDefinition(
                tableName = csv.id,
                tableDescription = csv.description,
                xAxis = xAxis,
                yAxis = yAxis,
                zAxis = zAxis,
            )
        }
        return CsvConversion(tables, withheld)
    }

    /**
     * Convert a single [WinOlsCsvMapDefinition] to a [TableDefinition].
     */
    fun toTableDefinition(csv: WinOlsCsvMapDefinition): TableDefinition {
        val zAxis = buildZAxis(csv, deriveZEncoding(csv))
        val xAxis = if (csv.hasXAxis) buildXAxis(csv, csv.xSizeBits ?: csv.sizeBits) else null
        val yAxis = if (csv.hasYAxis) buildYAxis(csv, csv.ySizeBits ?: csv.sizeBits) else null

        return TableDefinition(
            tableName = csv.id,
            tableDescription = csv.description,
            xAxis = xAxis,
            yAxis = yAxis,
            zAxis = zAxis
        )
    }

    // ── Offset & signedness derivation ───────────────────────────────────

    private fun isTemperatureUnit(unit: String): Boolean =
        unit.trim().lowercase(Locale.ROOT) in TEMPERATURE_UNITS

    /**
     * Derive `(signed, offset)` for the z axis from columns 14..17 (`Value min/max` and their
     * raw unsigned bit patterns `Value min*1` / `Value max*1`), using the CSV's printed scale.
     * Only 8- and 16-bit rows carry usable raw columns (WinOLS prints `0x0` for 32-bit rows).
     * Returns `null` when the offset cannot be determined.
     */
    private fun deriveZEncoding(csv: WinOlsCsvMapDefinition): ZEncoding? {
        if (csv.sizeBits != 8 && csv.sizeBits != 16) return null
        val rawMin = csv.rawMin ?: return null
        val rawMax = csv.rawMax ?: return null
        val scale = csv.scale
        if (!scale.isFinite() || scale == 0.0 || !csv.valueMin.isFinite() || !csv.valueMax.isFinite()) return null

        val n = 1L shl csv.sizeBits
        val half = 1L shl (csv.sizeBits - 1)
        if (rawMin !in 0 until n || rawMax !in 0 until n) return null

        val tol = abs(scale) / 2.0
        val uMin = rawMin.toDouble()
        val uMax = rawMax.toDouble()
        val sMin = (if (rawMin >= half) rawMin - n else rawMin).toDouble()
        val sMax = (if (rawMax >= half) rawMax - n else rawMax).toDouble()

        val ouMin = csv.valueMin - uMin * scale
        val ouMax = csv.valueMax - uMax * scale
        val osMin = csv.valueMin - sMin * scale
        val osMax = csv.valueMax - sMax * scale

        if (abs(ouMin - ouMax) <= tol) {
            val ou = (ouMin + ouMax) / 2.0
            return when {
                abs(ou) <= tol -> ZEncoding(signed = false, offset = 0.0)
                // Signed values whose raw bits all have the top bit set give ou == -N * scale and os == 0.
                abs(osMin) <= tol && abs(osMax) <= tol -> ZEncoding(signed = true, offset = 0.0)
                else -> ZEncoding(signed = false, offset = round6(ou))
            }
        }
        if (abs(osMin - osMax) <= tol) {
            val os = (osMin + osMax) / 2.0
            val offset = if (abs(os) <= tol) 0.0 else round6(os)
            return ZEncoding(signed = true, offset = offset)
        }
        return null
    }

    private fun round6(value: Double): Double {
        val rounded = round(value * 1_000_000.0) / 1_000_000.0
        return if (rounded == 0.0) 0.0 else rounded
    }

    // ── Axis builders ────────────────────────────────────────────────────

    private fun buildZAxis(csv: WinOlsCsvMapDefinition, encoding: ZEncoding?): AxisDefinition {
        val signed = encoding?.signed ?: (csv.valueMin < 0)
        val offset = encoding?.offset ?: 0.0
        val exactScale = WinOlsScale.exact(csv.id, csv.scale)
        return AxisDefinition(
            id = "z",
            type = if (signed) 0x01 else 0x00, // bit 0 = signed
            address = csv.address,
            indexCount = csv.rows * csv.columns,
            sizeBits = csv.sizeBits,
            rowCount = csv.rows,
            columnCount = csv.columns,
            unit = csv.units,
            equation = scaleAndOffsetToEquation(exactScale, offset),
            varId = "X",
            axisValues = emptyList(),
            lsbFirst = csv.lsbFirst,
            min = csv.valueMin,
            max = csv.valueMax
        )
    }

    private fun buildXAxis(csv: WinOlsCsvMapDefinition, sizeBits: Int): AxisDefinition =
        AxisDefinition(
            id = "x",
            type = 0x00,
            address = csv.xAddress,
            indexCount = csv.columns,
            sizeBits = sizeBits,
            rowCount = 1,
            columnCount = csv.columns,
            unit = csv.xUnits,
            equation = scaleToEquation(WinOlsScale.exact("", csv.xScale)),
            varId = "X",
            axisValues = emptyList(),
            lsbFirst = csv.lsbFirst
        )

    private fun buildYAxis(csv: WinOlsCsvMapDefinition, sizeBits: Int): AxisDefinition =
        AxisDefinition(
            id = "y",
            type = 0x00,
            address = csv.yAddress,
            indexCount = csv.rows,
            sizeBits = sizeBits,
            rowCount = csv.rows,
            columnCount = 1,
            unit = csv.yUnits,
            equation = scaleToEquation(WinOlsScale.exact("", csv.yScale)),
            varId = "X",
            axisValues = emptyList(),
            lsbFirst = csv.lsbFirst
        )

    // ── Helpers ──────────────────────────────────────────────────────────

    /**
     * Convert a numeric scale factor to a GraalJS equation string.
     * `1.0` → `"X"`, `0.75` → `"0.75 * X"`
     */
    fun scaleToEquation(scale: Double): String =
        if (scale == 1.0) "X" else "$scale * X"

    private fun scaleAndOffsetToEquation(scale: Double, offset: Double): String =
        if (offset == 0.0) scaleToEquation(scale) else "$scale * X + $offset"
}
