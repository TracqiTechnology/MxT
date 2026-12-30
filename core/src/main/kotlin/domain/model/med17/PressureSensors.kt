package domain.model.med17

import data.parser.csv.WithheldCsvMap
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import kotlin.math.abs

enum class PressureSensorInterface(val factorUnit: String) {
    Analog("hPa/V"),
    Sent("hPa/count"),
}

/** The two sensors, in the order the page shows them. */
enum class PressureSensorPosition(val title: String) {
    Manifold("Manifold"),
    BeforeThrottle("Before the throttle"),
}

enum class PressureSensorConstant(val label: String) {
    Factor("Factor"),
    Offset("Offset"),
    SensorType("Sensor type"),
    UpperVoltage("Upper voltage limit"),
    LowerVoltage("Lower voltage limit"),
}

data class PressureSensorKey(val position: PressureSensorPosition, val constant: PressureSensorConstant)

/**
 * One field of a sensor's card. [symbols] is every constant of the definition the typed value goes to: DAZA keeps the
 * manifold sensor's factor and offset twice.
 */
data class PressureSensorField(
    val key: PressureSensorKey,
    val symbols: List<String>,
    /** The file's value, the first constant's. */
    val value: Double,
    /** The two constants of a pair hold different values. */
    val differs: Boolean,
)

/** The top the constants give, and the stored limit above which the ECU takes no reading (PVDMX / PSRMX). */
data class PressureSensorReading(val top: Double?, val limit: Double?) {
    val highest: Double? get() = top?.let { minOf(it, limit ?: it) }?.takeIf { it.isFinite() && it > 0 }
    val limitBelowTop: Boolean get() = top != null && limit != null && limit < top
}

@ConsistentCopyVisibility
data class PressureSensorDefinition internal constructor(
    val interfaceType: PressureSensorInterface?,
    internal val scalars: Map<String, SensorScalar>,
    /** Constants of the page that cannot be read, each with why. The page still opens and writes the rest. */
    val missing: Map<String, String>,
    /** Why the page cannot open at all; null when at least one constant is there. */
    val issue: String?,
) {
    /** The constants the page writes. The limits are shown and never written. */
    val definitions: List<TableDefinition>
        get() = sensorSymbols(interfaceType).flatMap { it.written }.mapNotNull { scalars[it]?.definition }

    /** Everything a value on the page is read from. */
    val readDefinitions: List<TableDefinition> get() = scalars.values.map { it.definition }

    fun fields(position: PressureSensorPosition): List<PressureSensorField> {
        val sensor = sensor(position) ?: return emptyList()
        return sensor.constants.mapNotNull { (constant, symbols) ->
            val found = symbols.filter { it in scalars }
            if (found.isEmpty()) return@mapNotNull null
            val values = found.map { scalars.getValue(it).value }
            PressureSensorField(PressureSensorKey(position, constant), found, values.first(), values.distinct().size > 1)
        }
    }

    fun definitionOf(symbol: String): TableDefinition? = scalars[symbol]?.definition

    /** Why constants of this sensor, its limit included, cannot be read. */
    fun missingAt(position: PressureSensorPosition): List<String> = sensor(position)
        ?.let { sensor -> (sensor.written + sensor.limit).mapNotNull { missing[it] } }.orEmpty()

    /** The symbol of the sensor's upper pressure limit. */
    fun limitSymbol(position: PressureSensorPosition): String? = sensor(position)?.limit

    fun limit(position: PressureSensorPosition): Double? = limitSymbol(position)?.let { scalars[it]?.value }

    /** [position]'s reading with [typed] in place of the file's constants, each as it would be stored. */
    fun reading(
        position: PressureSensorPosition,
        typed: Map<PressureSensorKey, Double> = emptyMap(),
    ): PressureSensorReading? {
        val sensor = sensor(position) ?: return null
        val fields = fields(position)
        fun effective(constant: PressureSensorConstant): Double? =
            fields.firstOrNull { it.key.constant == constant }?.let { held(it, typed) }
        val factor = effective(PressureSensorConstant.Factor)
        val offset = effective(PressureSensorConstant.Offset)
        val lastSignal = if (interfaceType == PressureSensorInterface.Sent) LAST_SENT_COUNT
            else effective(PressureSensorConstant.UpperVoltage)
        val top = if (factor == null || offset == null || lastSignal == null) null
            else (factor * lastSignal + offset).takeIf { it.isFinite() && it > 0 }
        return PressureSensorReading(top, limit(position))
    }

    /** The value the file would hold for [key] with [typed] written, or null when it cannot be stored. */
    fun stored(key: PressureSensorKey, typed: Map<PressureSensorKey, Double>): Double? =
        fields(key.position).firstOrNull { it.key == key }?.let { held(it, typed) }

    /** Why [typed] cannot be written, or null. Nothing is clamped. */
    fun refusal(typed: Map<PressureSensorKey, Double>): String? {
        for (position in PressureSensorPosition.entries) {
            val fields = fields(position)
            for (field in fields) {
                val value = typed[field.key] ?: continue
                val name = "${position.title} ${field.key.constant.label.lowercase()}"
                val positive = field.key.constant == PressureSensorConstant.Factor ||
                    field.key.constant == PressureSensorConstant.UpperVoltage
                if (positive && value <= 0.0) return "$name above 0"
                if (field.key.constant == PressureSensorConstant.SensorType &&
                    (value != Math.rint(value) || value !in 0.0..MAX_SENSOR_TYPE)
                ) return "$name is a whole number from 0 to ${MAX_SENSOR_TYPE.toInt()}"
                for (symbol in field.symbols) {
                    val stored = scalars.getValue(symbol).storedValue(value)
                    if (stored == null || positive && stored <= 0.0) return "$name cannot be stored"
                }
            }
            val voltages = listOf(PressureSensorConstant.UpperVoltage, PressureSensorConstant.LowerVoltage)
                .map { constant -> fields.firstOrNull { it.key.constant == constant } }
            val (upper, lower) = voltages
            if (upper != null && lower != null && (upper.key in typed || lower.key in typed)) {
                // As the file would hold them: two different typed voltages can share a count.
                val apart = checkNotNull(held(upper, typed)) - checkNotNull(held(lower, typed))
                if (apart <= SAME_VOLTAGE) return "${position.title} upper limit above lower"
            }
        }
        return null
    }

    /** Only the constants [typed] changes in the file, or null while it [refusal]s. */
    fun writes(typed: Map<PressureSensorKey, Double>): List<Pair<TableDefinition, Map3d>>? {
        if (issue != null || refusal(typed) != null) return null
        return PressureSensorPosition.entries.flatMap { position ->
            fields(position).flatMap { field ->
                val value = typed[field.key]
                if (value == null) emptyList() else field.symbols.mapNotNull { symbol ->
                    val scalar = scalars.getValue(symbol)
                    val stored = scalar.storedValue(value) ?: return null
                    if (abs(stored - scalar.decoded) <= scalar.step * 1e-6) null
                    else scalar.definition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(stored)))
                }
            }
        }
    }

    /** [field]'s value as the file would hold it with [typed] written, or null when it cannot be stored. */
    private fun held(field: PressureSensorField, typed: Map<PressureSensorKey, Double>): Double? {
        val value = typed[field.key] ?: return field.value
        val scalar = scalars.getValue(field.symbols.first())
        return scalar.storedValue(value)?.let { it * scalar.multiplier }
    }

    private fun sensor(position: PressureSensorPosition): SensorSymbols? =
        sensorSymbols(interfaceType).singleOrNull { it.position == position }
}

internal data class SensorScalar(
    val definition: TableDefinition,
    val decoded: Double,
    val multiplier: Double,
    val zero: Double,
    val step: Double,
) {
    val value: Double get() = decoded * multiplier

    fun storedValue(value: Double): Double? {
        val axis = definition.zAxis
        val target = value / multiplier
        if (!target.isFinite()) return null
        val min = if (axis.isSigned) -(1L shl (axis.sizeBits - 1)) else 0L
        val max = (1L shl (axis.sizeBits - if (axis.isSigned) 1 else 0)) - 1
        val raw = (target - zero) / step
        if (raw < min - 1e-7 || raw > max + 1e-7) return null
        // Quantize to the nearest count. The gateway still validates and encodes this exact value.
        return runCatching { BinWriter.decodeRaw(axis, Math.round(raw)) }.getOrNull()?.takeIf(Double::isFinite)
    }
}

/**
 * The largest raw value a digital sensor's signal is taken to reach. The MED17.1.62 function text gives only the count
 * above which the ECU calls the signal faulty (PIntkVUs_numFastCh1MaxThd_C, 4088; FR l.37026-37029, l.37385-37389), not
 * the sensor's full scale, and the definitions hold neither. This is the top of the transfer characteristic in the data sheet of the Infineon KP276A1201, tables 5 and 7
 * (https://www.infineon.com/assets/row/public/documents/30/49/infineon-kp276a1201-datasheet-en.pdf), assumed for
 * every SENT sensor.
 */
private const val LAST_SENT_COUNT = 3896.0

/** Volts closer than this are one stored voltage, whichever unit each limit's definition counts in. */
private const val SAME_VOLTAGE = 1e-9

/** A SENT sensor identifier is 12 bits. */
private const val MAX_SENSOR_TYPE = 4095.0

private data class SensorSymbols(
    val position: PressureSensorPosition,
    val constants: Map<PressureSensorConstant, List<String>>,
    val limit: String,
) {
    val written: List<String> get() = constants.values.flatten()
}

// SENT: the pressure is raw * factor / 10 + offset (MED17.1.62 Funktionsrahmen 36816, 41811); the definitions' own
// scaling of the factor already holds that divisor. MED17.1.62 Funktionsrahmen 37636–37646, 42791–42801: the sensor
// type is compared with what the sensor reports about itself.
private fun sensorSymbols(type: PressureSensorInterface?): List<SensorSymbols> = when (type) {
    PressureSensorInterface.Analog -> listOf(
        analog(PressureSensorPosition.Manifold, "PIntkVUs", "PSRMX"),
        analog(PressureSensorPosition.BeforeThrottle, "PThrVlvUs", "PVDMX"),
    )
    PressureSensorInterface.Sent -> listOf(
        SensorSymbols(PressureSensorPosition.Manifold, mapOf(
            PressureSensorConstant.Factor to listOf("PIntkVUs_facCnvnSlopSentB1_C", "PIntkVUs_facPSentSnsrCnvn_C"),
            PressureSensorConstant.Offset to listOf("PIntkVUs_pCnvnOffsSentB1_C", "PIntkVUs_ofsPSentSnsrCnvn_C"),
            PressureSensorConstant.SensorType to listOf("PIntkVUs_numSentSnsrIdn_C"),
        ), "PSRMX"),
        SensorSymbols(PressureSensorPosition.BeforeThrottle, mapOf(
            PressureSensorConstant.Factor to listOf("PThrVlvUs_facCnvnSlopSentB1_C"),
            PressureSensorConstant.Offset to listOf("PThrVlvUs_pCnvnOffsSentB1_C"),
            PressureSensorConstant.SensorType to listOf("PThrVlvUs_numSentSnsrIdn_C"),
        ), "PVDMX"),
    )
    null -> emptyList()
}

private fun analog(position: PressureSensorPosition, prefix: String, limit: String) = SensorSymbols(position, mapOf(
    PressureSensorConstant.Factor to listOf("${prefix}_facCnvnSlopAdc_C"),
    PressureSensorConstant.Offset to listOf("${prefix}_pADCVltgTrfPresOfs_C"),
    PressureSensorConstant.UpperVoltage to listOf("${prefix}_uThresMax_C"),
    PressureSensorConstant.LowerVoltage to listOf("${prefix}_uThresMin_C"),
), limit)

private val identifier = Regex("[A-Za-z_][A-Za-z_0-9]*")

private fun TableDefinition.symbols(): Set<String> =
    identifier.findAll("$tableName $tableDescription").mapTo(mutableSetOf()) { it.value.lowercase() }

/** Resolve full identifiers from the title or the definition's own description metadata. */
fun resolvePressureSensors(
    tables: List<Pair<TableDefinition, Map3d>>,
    definitions: List<TableDefinition> = tables.map { it.first },
    withheld: List<WithheldCsvMap> = emptyList(),
): PressureSensorDefinition {
    val candidates = (tables.map { it.first } + definitions).distinct().associateWith { it.symbols() }
    fun matches(symbol: String) = candidates.filterValues { symbol.lowercase() in it }.keys
    // A voltage limit alone does not say which kind of sensor it is, so the conversion constants decide.
    fun named(type: PressureSensorInterface, constants: Set<PressureSensorConstant>) = sensorSymbols(type).any { sensor ->
        sensor.constants.filterKeys { it in constants }.values.flatten().any { matches(it).isNotEmpty() }
    }
    val conversion = setOf(PressureSensorConstant.Factor, PressureSensorConstant.Offset, PressureSensorConstant.SensorType)
    val interfaces = PressureSensorInterface.entries.filter { named(it, conversion) }.ifEmpty {
        PressureSensorInterface.entries.filter { named(it, PressureSensorConstant.entries.toSet()) }
    }
    val type = interfaces.singleOrNull()
        ?: return PressureSensorDefinition(null, emptyMap(), emptyMap(), if (interfaces.isEmpty())
            "Pressure sensor constants are not in this definition"
        else "This definition names both analog and SENT pressure sensor constants")
    val written = sensorSymbols(type).flatMap { it.written }
    val scalars = mutableMapOf<String, SensorScalar>()
    val missing = linkedMapOf<String, String>()
    fun absent(symbol: String) = withheld.firstOrNull { it.name.equals(symbol, ignoreCase = true) }
        ?.let { "$symbol: ${it.reason}" } ?: "$symbol is not in this definition"
    for (symbol in written + sensorSymbols(type).map { it.limit }) {
        val found = matches(symbol)
        val scalar = found.singleOrNull()?.let { definition ->
            tables.singleOrNull { it.first == definition }?.let { (_, map) ->
                readSensorScalar(symbol, definition, map)
            }
        }
        if (scalar != null) scalars[symbol] = scalar
        // A definition without a limit has nothing to show or warn about; the page writes neither.
        else if (symbol in written || found.isNotEmpty()) missing[symbol] = when {
            found.isEmpty() -> absent(symbol)
            found.size > 1 -> "$symbol is ambiguous"
            else -> "$symbol cannot be read as a pressure sensor constant"
        }
    }
    scalars.entries.groupBy { it.value.definition }.values.filter { it.size > 1 }.flatten().map { it.key }.forEach {
        scalars.remove(it)
        missing[it] = "$it names the same definition as another pressure sensor constant"
    }
    val issue = missing.values.joinToString("\n").takeIf { written.none { it in scalars } }
    return PressureSensorDefinition(type, scalars, missing, issue)
}

private fun readSensorScalar(symbol: String, definition: TableDefinition, map: Map3d): SensorScalar? {
    val axis = definition.zAxis
    if (definition.kpAddressNote || definition.xAxis != null || definition.yAxis != null ||
        axis.isVirtual || axis.address < 0 || axis.sizeBits !in setOf(8, 16, 32) || axis.isFloat ||
        axis.rowCount !in 0..1 || axis.columnCount !in 0..1 || axis.indexCount !in 0..1 ||
        axis.minorStrideBits < 0 || map.xAxis.isNotEmpty() || map.yAxis.isNotEmpty()) return null
    val decoded = map.zAxis.singleOrNull()?.singleOrNull()?.takeIf(Double::isFinite) ?: return null
    val multiplier = engineeringMultiplier(symbol, axis) ?: return null
    if ((symbol.contains("_fac") || symbol.endsWith("ThresMax_C") || symbol in setOf("PVDMX", "PSRMX")) && decoded <= 0.0) return null
    if (symbol.endsWith("numSentSnsrIdn_C") && (decoded !in 0.0..4095.0 || decoded != Math.rint(decoded))) return null
    return runCatching {
        BinWriter.buildInverseEquation(axis.equation, axis.varId)
        val zero = BinWriter.decodeRaw(axis, 0)
        val step = BinWriter.decodeRaw(axis, 1) - zero
        val midpoint = 1L shl (axis.sizeBits - 2)
        val expected = zero + midpoint * step
        val actual = BinWriter.decodeRaw(axis, midpoint)
        if (!zero.isFinite() || !step.isFinite() || step <= 0 ||
            !actual.isFinite() || abs(actual - expected) > abs(expected) * 1e-8) null
        else SensorScalar(definition, decoded, multiplier, zero, step)
    }.getOrNull()
}

// The specific symbols establish the engineering quantity. Some definitions omit the unit label.
private fun engineeringMultiplier(symbol: String, axis: AxisDefinition): Double? {
    val unit = axis.unit.lowercase().replace(" ", "")
    val unspecified = unit in setOf("", "-", "--", "none")
    return when {
        symbol.endsWith("uThresMax_C") || symbol.endsWith("uThresMin_C") -> when {
            unit == "mv" -> 0.001
            unit == "v" || unspecified -> 1.0
            else -> null
        }
        symbol.endsWith("numSentSnsrIdn_C") ->
            if (unspecified || unit in setOf("1", "count", "counts", "lsb")) 1.0 else null
        symbol.endsWith("facCnvnSlopAdc_C") ->
            if (unspecified || unit in setOf("hpa/v", "mbar/v")) 1.0 else null
        symbol.contains("_fac") ->
            if (unspecified || unit in setOf("hpa/count", "hpa/lsb", "mbar/count", "hpa")) 1.0 else null
        unit == "kpa" -> 10.0
        unspecified || unit in setOf("hpa", "mbar") -> 1.0
        else -> null
    }
}

/**
 * Highest absolute pressure in mbar both sensors of the open file can read: each sensor's constants' top, or its stored
 * limit where that is lower. Null when the file does not say for both.
 */
fun highestSensorReadingMbar(tables: List<Pair<TableDefinition, Map3d>>): Double? {
    val definition = resolvePressureSensors(tables)
    if (definition.issue != null) return null
    return PressureSensorPosition.entries.minOf { definition.reading(it)?.highest ?: return null }
}
