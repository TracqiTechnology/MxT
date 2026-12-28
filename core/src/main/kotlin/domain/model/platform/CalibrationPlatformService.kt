package domain.model.platform

import data.model.EcuPlatform
import data.parser.bin.EquationEvaluator
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.model.CalibrationDefaults as Threshold
import domain.model.me7.Me7ProtectionMaps
import domain.model.med17.Med17Checksum
import domain.model.platform.CalibrationPlatform.CANNOT_TELL
import domain.model.platform.CalibrationPlatform.FITS_BOTH
import domain.model.platform.CalibrationPlatform.ME7_5120
import domain.model.platform.CalibrationPlatform.MED17_DS1
import domain.model.platform.CalibrationPlatform.STOCK
import domain.port.CalibrationMapSlot
import ecu.api.CalibrationStrategy
import ecu.registry.EcuModules
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Whether one definition's DS1 tables are those of a file. */
enum class Ds1Fit { FITS, DOES_NOT_FIT, CANNOT_JUDGE }

/** Independent judgments about a definition's units and the bytes stored in a binary. */
object CalibrationPlatformService {
    fun definition(
        family: EcuPlatform,
        definitions: List<TableDefinition>,
        assignments: Map<String, MapAssignment> = emptyMap(),
    ): CalibrationPlatform = when (family) {
        EcuPlatform.ME7 -> me7Definition(definitions, assignments)
        EcuPlatform.MED17 -> when (EcuModules.forPlatform(family).calibrationStrategies?.recommend(definitions)) {
            CalibrationStrategy.DS1 -> MED17_DS1
            CalibrationStrategy.OEM -> STOCK
            null -> CANNOT_TELL
        }
        EcuPlatform.MED9, EcuPlatform.MOTRONIC -> CANNOT_TELL
    }

    fun binary(
        family: EcuPlatform,
        file: File?,
        definitions: List<TableDefinition>,
        ds1Definitions: List<List<TableDefinition>> = emptyList(),
    ): CalibrationPlatform {
        if (file == null || !file.isFile || file.length() == 0L) return CANNOT_TELL
        return try {
            when (family) {
                EcuPlatform.ME7 -> {
                    val pressure = definitions.filter {
                        me7Symbol(it) != null && !Me7ProtectionMaps.isAxisOrPointerTable(it) &&
                            it.zAxis.sizeBits == 16 && !it.zAxis.isFloat && !it.zAxis.isVirtual
                    }
                    if (pressure.isEmpty()) CANNOT_TELL else {
                        val dslgrad = definitions.filter { it.tableName.trim().equals("DSLGRAD", ignoreCase = true) ||
                            it.tableName.trim().startsWith("[DSLGRAD]", ignoreCase = true) ||
                            it.tableName.trim().startsWith("DSLGRAD ", ignoreCase = true) }
                        me7Binary(file.readBytes(), pressure, dslgrad)
                    }
                }
                EcuPlatform.MED17 -> med17Binary(file, definitions, ds1Definitions)
                EcuPlatform.MED9, EcuPlatform.MOTRONIC -> CANNOT_TELL
            }
        } catch (_: IOException) {
            CANNOT_TELL
        }
    }

    /** The verdict on one definition's switch tables alone, with the counting [binary] uses. */
    fun ds1Fit(bytes: ByteArray, definitions: List<TableDefinition>): Ds1Fit {
        val probes = ds1Probes(definitions)
        if (probes.isEmpty()) return Ds1Fit.CANNOT_JUDGE
        val evaluated = probes.mapNotNull { plausibleSwitchTable(bytes, it) }
        return when {
            evaluated.isEmpty() || failsDs1(evaluated) -> Ds1Fit.DOES_NOT_FIT
            evaluated.count { it } >= Threshold.MED17_DS1_MIN_PROBED_TABLES && passesDs1(evaluated) -> Ds1Fit.FITS
            else -> Ds1Fit.CANNOT_JUDGE
        }
    }

    fun effectiveHack5120(
        binary: CalibrationPlatform,
        revision: Boolean? = null,
        draft: Boolean? = null,
        car: Boolean = false,
    ): Boolean = when (binary) {
        ME7_5120 -> true
        STOCK -> false
        else -> revision ?: draft ?: car
    }

    fun effectiveMed17Binary(pair: PlatformPair, legacy: CalibrationStrategy?): CalibrationPlatform =
        if (pair.binary != CANNOT_TELL) pair.binary else when (legacy) {
            CalibrationStrategy.OEM -> STOCK
            CalibrationStrategy.DS1 -> MED17_DS1
            null -> pair.definition
        }

    fun isMed17SwitchDefinition(definition: TableDefinition): Boolean =
        EcuModules.forPlatform(EcuPlatform.MED17).calibrationStrategies?.isSwitchDefinition(definition) == true

    fun me7Symbol(definition: TableDefinition): String? {
        val title = definition.tableName.trim()
        return listOf("KFURL", "KFPRG").firstOrNull { symbol ->
            title.equals(symbol, ignoreCase = true) ||
                title.startsWith("${symbol}_", ignoreCase = true) ||
                title.startsWith("$symbol ", ignoreCase = true) ||
                title.startsWith("[$symbol]", ignoreCase = true) ||
                title.endsWith("($symbol)", ignoreCase = true)
        }
    }

    fun me7View(definition: TableDefinition): CalibrationPlatform {
        val axis = definition.zAxis
        if (axis.sizeBits != 16 || axis.isFloat) return CANNOT_TELL
        val slope = try {
            abs(EquationEvaluator.evaluate(10_000.0, axis.equation, axis.varId) -
                EquationEvaluator.evaluate(0.0, axis.equation, axis.varId)) / 10_000.0
        } catch (_: Exception) {
            return CANNOT_TELL
        }
        return when (me7Symbol(definition)) {
            "KFURL" -> when (slope) {
                in Threshold.ME7_KFURL_STOCK_FACTOR_RANGE -> STOCK
                in Threshold.ME7_KFURL_5120_FACTOR_RANGE -> ME7_5120
                else -> CANNOT_TELL
            }
            "KFPRG" -> when (slope) {
                in Threshold.ME7_KFPRG_STOCK_FACTOR_RANGE -> STOCK
                in Threshold.ME7_KFPRG_5120_FACTOR_RANGE -> ME7_5120
                else -> CANNOT_TELL
            }
            else -> CANNOT_TELL
        }
    }

    fun <T> preferredMe7View(
        symbol: String,
        tables: List<Pair<TableDefinition, T>>,
        hack5120: Boolean,
    ): Pair<TableDefinition, T>? {
        val desired = if (hack5120) ME7_5120 else STOCK
        val byStorage = tables.filter { (definition, _) -> me7Symbol(definition) == symbol }
            .groupBy { (definition, _) -> Triple(definition.zAxis.address, definition.zAxis.rowCount, definition.zAxis.columnCount) }
        for (views in byStorage.values) {
            val byScale = views.groupBy { (definition, _) -> me7View(definition) }
            if (STOCK in byScale && ME7_5120 in byScale) return byScale.getValue(desired).first()
        }
        return null
    }

    private fun me7Definition(definitions: List<TableDefinition>, assignments: Map<String, MapAssignment>): CalibrationPlatform {
        val views = definitions.filter { me7Symbol(it) != null }.groupBy { me7Symbol(it) }
        val scales = views.map { (symbol, candidates) ->
            val slot = if (symbol == "KFURL") CalibrationMapSlot.KFURL else CalibrationMapSlot.KFPRG
            val assigned = assignments[slot.storageKey]?.let { assignment ->
                candidates.filter {
                    it.tableName == assignment.title.orEmpty() && it.tableDescription == assignment.description.orEmpty() &&
                        it.zAxis.unit == assignment.unit.orEmpty()
                }
            }.orEmpty()
            val selected = assigned.ifEmpty { candidates }
            selected.map(::me7View).filter { it != CANNOT_TELL }.toSet()
        }
        return when {
            scales.any { STOCK in it && ME7_5120 in it } -> FITS_BOTH
            else -> scales.flatten().distinct().singleOrNull() ?: CANNOT_TELL
        }
    }

    private fun me7Binary(
        bytes: ByteArray,
        pressure: List<TableDefinition>,
        dslgrad: List<TableDefinition>,
    ): CalibrationPlatform {
        val judgments = pressure.map { definition ->
            val axis = definition.zAxis.copy(type = 0)
            val z = readStored(bytes, axis, table = true) ?: return CANNOT_TELL
            val peak = z.maxOrNull() ?: return CANNOT_TELL
            when (me7Symbol(definition)) {
                "KFURL" -> when (peak * Threshold.ME7_KFURL_NATIVE_FACTOR) {
                    in Threshold.ME7_KFURL_PHYSICAL_MAX_RANGE -> STOCK
                    in Threshold.ME7_KFURL_5120_NATIVE_MAX_RANGE -> ME7_5120
                    else -> CANNOT_TELL
                }
                else -> when (peak * Threshold.ME7_KFPRG_NATIVE_FACTOR) {
                    in Threshold.ME7_KFPRG_PHYSICAL_MAX_RANGE -> STOCK
                    in Threshold.ME7_KFPRG_5120_NATIVE_MAX_RANGE -> ME7_5120
                    else -> CANNOT_TELL
                }
            }
        }
        val scale = judgments.distinct().singleOrNull() ?: CANNOT_TELL
        if (scale == STOCK && dslgrad.any {
                val axis = it.zAxis
                axis.sizeBits == 16 && !axis.isFloat &&
                    readStored(bytes, axis, table = true)?.singleOrNull()?.let { raw ->
                        raw * Threshold.ME7_DSLGRAD_NATIVE_FACTOR in Threshold.ME7_DSLGRAD_5120_NATIVE_RANGE
                    } == true
            }) return CANNOT_TELL
        return scale
    }

    private fun med17Binary(
        file: File,
        active: List<TableDefinition>,
        library: List<List<TableDefinition>>,
    ): CalibrationPlatform {
        val candidates = (listOf(active) + library).map { tables ->
            tables.filter(::isMed17SwitchDefinition)
        }.filter { it.isNotEmpty() }
        if (candidates.isEmpty()) {
            return if (file.length() in Threshold.MED17_CAL_SLICE_BYTES && !Med17Checksum.isFullFlashFile(file) &&
                file.inputStream().use { it.read() != -1 }
            ) MED17_DS1 else CANNOT_TELL
        }

        val bytes = file.readBytes()
        var stockEvidence = false
        for (definitions in candidates) {
            when (probeDs1(bytes, definitions)) {
                MED17_DS1 -> return MED17_DS1
                STOCK -> stockEvidence = true
                else -> Unit
            }
        }
        return if (stockEvidence) STOCK else CANNOT_TELL
    }

    private fun probeDs1(bytes: ByteArray, definitions: List<TableDefinition>): CalibrationPlatform {
        val evaluated = ds1Probes(definitions).mapNotNull { plausibleSwitchTable(bytes, it) }
        if (evaluated.size < Threshold.MED17_DS1_MIN_PROBED_TABLES) return CANNOT_TELL
        return when {
            evaluated.count { it } >= Threshold.MED17_DS1_MIN_PROBED_TABLES && passesDs1(evaluated) -> MED17_DS1
            failsDs1(evaluated) -> STOCK
            else -> CANNOT_TELL
        }
    }

    /** The switch tables large enough to tell a map from other bytes, each storage once. */
    private fun ds1Probes(definitions: List<TableDefinition>): List<TableDefinition> = definitions.filter { definition ->
        definition.zAxis.rowCount.toLong() * definition.zAxis.columnCount >= Threshold.MED17_DS1_MIN_TABLE_CELLS &&
            listOfNotNull(definition.xAxis, definition.yAxis).any { it.indexCount >= Threshold.MED17_DS1_MIN_AXIS_POINTS }
    }.distinctBy { Triple(it.zAxis.address, it.xAxis?.address, it.yAxis?.address) }

    private fun passesDs1(evaluated: List<Boolean>): Boolean =
        evaluated.count { it }.toDouble() / evaluated.size >= Threshold.MED17_DS1_PASS_RATIO

    private fun failsDs1(evaluated: List<Boolean>): Boolean =
        evaluated.count { !it }.toDouble() / evaluated.size >= Threshold.MED17_DS1_FAIL_RATIO

    /** An unreadable switch table supplies no evidence about the platform. */
    private fun plausibleSwitchTable(bytes: ByteArray, definition: TableDefinition): Boolean? {
        val zAxis = definition.zAxis
        val raw = readStored(bytes, zAxis, table = true) ?: return null
        val axes = listOfNotNull(definition.xAxis, definition.yAxis).filter { it.indexCount > 0 }.map { axis ->
            val stored = if (axis.isVirtual) null else readStored(bytes, axis, table = false) ?: return null
            axis to stored
        }
        val erased = if (zAxis.isSigned) -1.0 else ((1L shl zAxis.sizeBits) - 1).toDouble()
        if (raw.any { !it.isFinite() } || raw.all { it == erased }) return false
        val decoded = decode(zAxis, raw) ?: return false
        if (decoded.any { !it.isFinite() || abs(it) > Threshold.MED17_DS1_MAX_PLAUSIBLE_ABS_VALUE }) return false

        return axes.all { (axis, stored) ->
            if (axis.indexCount < Threshold.MED17_DS1_MIN_AXIS_POINTS) return@all true
            val rawAxis = stored ?: run {
                if (axis.axisValues.size != axis.indexCount) return@all false
                axis.axisValues.sortedBy { it.first }.map { it.second.toDouble() }.toDoubleArray()
            }
            if (rawAxis.any { !it.isFinite() }) return@all false
            val points = decode(axis, rawAxis) ?: return@all false
            points.all { it.isFinite() } && (1 until points.size).all { points[it - 1] < points[it] }
        }
    }

    private fun decode(axis: AxisDefinition, values: DoubleArray): DoubleArray? = try {
        if (axis.equation.isBlank() || axis.equation == axis.varId) values
        else EquationEvaluator.evaluateArray(values, axis.equation, axis.varId)
    } catch (_: Exception) {
        null
    }

    /** Reads the exact stored cells, accounting for row padding and element stride. */
    private fun readStored(bytes: ByteArray, axis: AxisDefinition, table: Boolean): DoubleArray? {
        if (axis.isVirtual || axis.sizeBits !in setOf(8, 16, 32)) return null
        val width = axis.sizeBits / 8
        val step = width.toLong() + axis.minorStrideBits / 8
        if (step < width) return null
        val rows = if (table && !axis.isColumnMajor) maxOf(1, axis.rowCount) else 1
        val columns = when {
            !table -> axis.indexCount.toLong()
            axis.isColumnMajor -> maxOf(1, axis.rowCount).toLong() * maxOf(1, axis.columnCount)
            else -> maxOf(1, axis.columnCount).toLong()
        }
        if (columns <= 0 || columns > bytes.size / width) return null
        val rowStride = if (table && !axis.isColumnMajor && axis.majorStrideBits > 0) {
            axis.majorStrideBits.toLong() / 8
        } else columns * step
        val lastRowBytes = (columns - 1) * step + width
        val available = bytes.size.toLong() - axis.address
        if (axis.address < 0 || rowStride < lastRowBytes || available < lastRowBytes ||
            rows - 1 > (available - lastRowBytes) / rowStride
        ) return null
        val order = if (axis.lsbFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val buffer = ByteBuffer.wrap(bytes).order(order)
        return DoubleArray((rows * columns).toInt()) { index ->
            val offset = (axis.address + (index / columns) * rowStride + (index % columns) * step).toInt()
            when {
                width == 4 && axis.isFloat -> buffer.getFloat(offset).toDouble()
                width == 4 && axis.isSigned -> buffer.getInt(offset).toDouble()
                width == 4 -> Integer.toUnsignedLong(buffer.getInt(offset)).toDouble()
                width == 2 && axis.isSigned -> buffer.getShort(offset).toDouble()
                width == 2 -> java.lang.Short.toUnsignedInt(buffer.getShort(offset)).toDouble()
                axis.isSigned -> buffer.get(offset).toDouble()
                else -> java.lang.Byte.toUnsignedInt(buffer.get(offset)).toDouble()
            }
        }
    }
}
