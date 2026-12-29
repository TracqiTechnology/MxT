package domain.model.med17

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import kotlin.math.abs

enum class PressureSensorInterface(val factorUnit: String) {
    Analog("hPa/V"),
    Sent("hPa/count"),
}

data class PressureSensorReading(val factor: Double, val offset: Double, val highest: Double?)

@ConsistentCopyVisibility
data class PressureSensorPreset internal constructor(
    val bar: Int,
    val part: String,
    internal val values: Map<String, Double>,
)

@ConsistentCopyVisibility
data class PressureSensorDefinition internal constructor(
    val interfaceType: PressureSensorInterface?,
    internal val scalars: Map<String, SensorScalar>,
    val issue: String?,
) {
    val definitions: List<TableDefinition> get() = scalars.values.map { it.definition }

    val writeCount: Int get() = sensorSymbols(interfaceType).sumOf { it.required.size }

    fun readings(preset: PressureSensorPreset? = null, useStoredLine: Boolean = false): List<PressureSensorReading?> =
        sensorSymbols(interfaceType).map { sensor ->
            val line = preset?.values?.takeUnless { useStoredLine }
            val factor = line?.get(sensor.factor) ?: scalars[sensor.factor]?.value
            val offset = line?.get(sensor.offset) ?: scalars[sensor.offset]?.value
            val limit = line?.get(sensor.limit) ?: scalars[sensor.limit]?.value
            val lastSignal = if (interfaceType == PressureSensorInterface.Sent) LAST_SENT_COUNT
                else scalars[sensor.analogSignalMax]?.value
            if (factor == null || offset == null) null
            else {
                val highest = if (preset != null) {
                    val rated = 1000.0 * preset.bar
                    (if (limit != null) minOf(rated, limit) else rated).takeIf { it.isFinite() && it > 0 }
                } else if (lastSignal != null && limit != null)
                    minOf(limit, factor * lastSignal + offset).takeIf { it.isFinite() && it > 0 }
                else null
                PressureSensorReading(factor, offset, highest)
            }
        }

    fun writes(preset: PressureSensorPreset): List<Pair<TableDefinition, Map3d>>? {
        if (issue != null || !scalars.keys.containsAll(preset.values.keys)) return null
        return preset.values.map { (name, value) ->
            val scalar = scalars.getValue(name)
            val stored = scalar.storedValue(value) ?: return null
            scalar.definition to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(stored)))
        }
    }

    fun matchedPreset(presets: List<PressureSensorPreset>): PressureSensorPreset? =
        presets.singleOrNull { preset ->
            issue == null && preset.values.all { (name, expected) ->
                val scalar = scalars[name] ?: return@all false
                val stored = scalar.storedValue(expected) ?: return@all false
                abs(stored - scalar.decoded) <= scalar.step * 1e-6
            }
        }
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

private const val LAST_SENT_COUNT = 3896.0

private data class SensorSymbols(
    val factor: String,
    val offset: String,
    val limit: String,
    val identity: String? = null,
    val secondFactor: String? = null,
    val secondOffset: String? = null,
    val analogSignalMax: String? = null,
) {
    val transfer: List<String> get() = listOf(factor, offset) + listOfNotNull(identity, secondFactor, secondOffset)
    val required: List<String> get() = transfer + limit
}

private fun sensorSymbols(type: PressureSensorInterface?): List<SensorSymbols> = when (type) {
    PressureSensorInterface.Analog -> listOf(
        SensorSymbols("PThrVlvUs_facCnvnSlopAdc_C", "PThrVlvUs_pADCVltgTrfPresOfs_C", "PVDMX",
            analogSignalMax = "PThrVlvUs_uThresMax_C"),
        SensorSymbols("PIntkVUs_facCnvnSlopAdc_C", "PIntkVUs_pADCVltgTrfPresOfs_C", "PSRMX",
            analogSignalMax = "PIntkVUs_uThresMax_C"),
    )
    PressureSensorInterface.Sent -> listOf(
        SensorSymbols("PThrVlvUs_facCnvnSlopSentB1_C", "PThrVlvUs_pCnvnOffsSentB1_C", "PVDMX",
            identity = "PThrVlvUs_numSentSnsrIdn_C"),
        SensorSymbols("PIntkVUs_facCnvnSlopSentB1_C", "PIntkVUs_pCnvnOffsSentB1_C", "PSRMX",
            identity = "PIntkVUs_numSentSnsrIdn_C", secondFactor = "PIntkVUs_facPSentSnsrCnvn_C",
            secondOffset = "PIntkVUs_ofsPSentSnsrCnvn_C"),
    )
    null -> emptyList()
}

private val identifier = Regex("[A-Za-z_][A-Za-z_0-9]*")

private fun TableDefinition.symbols(): Set<String> =
    identifier.findAll("$tableName $tableDescription").mapTo(mutableSetOf()) { it.value.lowercase() }

/** Resolve full identifiers from the title or the definition's own description metadata. */
fun resolvePressureSensors(
    tables: List<Pair<TableDefinition, Map3d>>,
    definitions: List<TableDefinition> = tables.map { it.first },
): PressureSensorDefinition {
    val candidates = (tables.map { it.first } + definitions).distinct().associateWith { it.symbols() }
    fun matches(symbol: String) = candidates.filterValues { symbol.lowercase() in it }.keys
    val interfaces = PressureSensorInterface.entries.filter { type ->
        sensorSymbols(type).any { sensor -> sensor.transfer.any { matches(it).isNotEmpty() } }
    }
    val type = interfaces.singleOrNull()
        ?: return PressureSensorDefinition(null, emptyMap(), if (interfaces.isEmpty())
            "Pressure sensor constants are not in this definition"
        else "This definition names both analog and SENT pressure sensor constants")
    val required = sensorSymbols(type).flatMap(SensorSymbols::required)
    val optional = sensorSymbols(type).mapNotNull(SensorSymbols::analogSignalMax)
    val scalars = mutableMapOf<String, SensorScalar>()
    val failed = mutableListOf<String>()
    for (symbol in required + optional) {
        val found = matches(symbol)
        val scalar = found.singleOrNull()?.let { definition ->
            tables.singleOrNull { it.first == definition }?.let { (_, map) ->
                readSensorScalar(symbol, definition, map)
            }
        }
        if (scalar != null) scalars[symbol] = scalar
        else if (symbol in required) failed += when {
            found.isEmpty() -> "$symbol is not in this definition"
            found.size > 1 -> "$symbol is ambiguous"
            else -> "$symbol cannot be read as a pressure sensor constant"
        }
    }
    if (scalars.filterKeys { it in required }.values.map { it.definition }.distinct().size !=
        scalars.keys.count { it in required }) {
        failed += "Multiple pressure sensor constants refer to the same definition"
    }
    return PressureSensorDefinition(type, scalars, failed.takeIf { it.isNotEmpty() }?.joinToString("\n"))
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
        symbol.endsWith("uThresMax_C") -> when {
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

private data class Sheet(val bar: Int, val part: String, val factor: Double, val offset: Double, val identity: Double? = null)

private val analogSheets = listOf(
    // Bosch PST 3 (0 261 230 280): https://www.bosch-motorsport.com/products/sensors/pressure-and-temperature/pressure-sensor-combined-pst-3/
    Sheet(3, "Bosch PST 3 · 0 261 230 280", 1000.0 / 1.518, -96.43 / 1.518),
    // Bosch PST 4 (0 261 230 423): https://www.bosch-motorsport.com/products/sensors/pressure-and-temperature/pressure-sensor-combined-pst-4/
    Sheet(4, "Bosch PST 4 · 0 261 230 423", 1000.0 / 1.143, 71.43 / 1.143),
    // Link MAP5EU (101-0295): https://linkecu.com/products/5-bar-map-sensor-eu-map5eu
    Sheet(5, "Link MAP5EU · 101-0295", 1250.0, -625.0),
)

// Infineon KP276A1201, tables 5 and 7: https://www.infineon.com/assets/row/public/documents/30/49/infineon-kp276a1201-datasheet-en.pdf
private val sentSheet = Sheet(4, "Infineon KP276A1201", 3900.0 / 3703.0, 100.0 - 193.0 * 3900.0 / 3703.0, 7.0)

private fun Sheet.preset(type: PressureSensorInterface): PressureSensorPreset =
    PressureSensorPreset(bar, part, buildMap {
        for (sensor in sensorSymbols(type)) {
            put(sensor.factor, factor)
            put(sensor.offset, offset)
            // PVDMX / PSRMX = rated end + 100 hPa is an engineering choice: the Funktionsrahmen compares the pressure
            // with fixed limits and gives no margin. By the data sheets' accuracy 100 hPa is above every valid reading,
            // and it is below the pressure at the upper electrical limit. At 5 bar the result still fits the 16-bit
            // storage. It can lower a wider factory limit; overshoot above that limit on a real 4 bar car is unchecked.
            put(sensor.limit, bar * 1000.0 + 100.0)
            // MED17.1.62 Funktionsrahmen 37636–37646, 42791–42801: SENT message 03 identity comparison.
            sensor.identity?.let { put(it, requireNotNull(identity)) }
            sensor.secondFactor?.let { put(it, factor) }
            sensor.secondOffset?.let { put(it, offset) }
        }
    })

private fun PressureSensorDefinition.factorySent(): PressureSensorPreset? {
    if (interfaceType != PressureSensorInterface.Sent || issue != null) return null
    val sensors = sensorSymbols(interfaceType)
    val isThreeBar = sensors.all { sensor ->
        abs(LAST_SENT_COUNT * scalars.getValue(sensor.factor).value + scalars.getValue(sensor.offset).value - 3000) <= 30
    }
    if (!isThreeBar) return null
    return PressureSensorPreset(3, "Factory · Rev. 0", sensors.flatMap(SensorSymbols::required).associateWith {
        scalars.getValue(it).value
    })
}

fun pressureSensorPresets(
    definition: PressureSensorDefinition,
    original: PressureSensorDefinition? = null,
): List<PressureSensorPreset> {
    if (definition.issue != null) return emptyList()
    return when (definition.interfaceType) {
        PressureSensorInterface.Analog -> analogSheets.map { it.preset(PressureSensorInterface.Analog) }
        PressureSensorInterface.Sent -> listOfNotNull(original?.factorySent(), sentSheet.preset(PressureSensorInterface.Sent))
        null -> emptyList()
    }.filter { definition.writes(it) != null }
}

/** The ranges available to both Pressure Sensors and Car Setup from the same definition. */
fun pressureSensorRanges(
    tables: List<Pair<TableDefinition, Map3d>>,
    original: List<Pair<TableDefinition, Map3d>>? = null,
): List<Int> = pressureSensorPresets(resolvePressureSensors(tables), original?.let { resolvePressureSensors(it) })
    .map(PressureSensorPreset::bar)

/** Highest absolute pressure in mbar both sensors of the open file can read, or null when the file does not say. */
fun highestSensorReadingMbar(tables: List<Pair<TableDefinition, Map3d>>): Double? {
    val definition = resolvePressureSensors(tables)
    if (definition.issue != null) return null
    val presets = pressureSensorPresets(definition, definition)
    val readings = definition.readings(definition.matchedPreset(presets), useStoredLine = true)
    return readings.map { it?.highest ?: return null }.minOrNull()
}
