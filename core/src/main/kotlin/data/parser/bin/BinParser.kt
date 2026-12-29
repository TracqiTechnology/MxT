package data.parser.bin

import data.parser.csv.WinOlsCsvDefinitionAdapter
import data.parser.csv.WinOlsCsvMapDefinition
import data.parser.csv.WithheldCsvMap
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpMapDefinition
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Pure stateless BIN binary table decoder and multi-source definition merger.
 * Reactive BIN loading is owned by [data.repository.StoreCalibrationRepository].
 */
object BinParser {
    /** Result of [mergeDefinitionsWithReasons]: merged definitions plus CSV maps withheld for a missing offset or axis width. */
    data class MergedDefinitions(
        val tables: List<TableDefinition>,
        val withheld: List<WithheldCsvMap> = emptyList(),
    )

    /**
     * Merge table definitions from all sources.
     * Priority: XDF > CSV > KP > A2L — each source only fills gaps left by higher-priority sources.
     *
     * The A2L source ([a2lDefs]) provides calibration maps parsed from CHARACTERISTIC blocks.
     * This allows MED9 users to load a binary + A2L without needing an XDF file.
     */
    fun mergeDefinitions(
        xdfDefs: List<TableDefinition>,
        csvDefs: List<WinOlsCsvMapDefinition>,
        kpDefs: List<KpMapDefinition> = emptyList(),
        a2lDefs: List<TableDefinition> = emptyList()
    ): List<TableDefinition> = mergeDefinitionsWithReasons(xdfDefs, csvDefs, kpDefs, a2lDefs).tables

    /**
     * Merge definitions by priority (XDF > CSV > KP > A2L) and report any CSV maps that stayed
     * withheld because neither the CSV nor another definition source supplied a temperature offset or the width
     * of an axis.
     */
    fun mergeDefinitionsWithReasons(
        xdfDefs: List<TableDefinition>,
        csvDefs: List<WinOlsCsvMapDefinition>,
        kpDefs: List<KpMapDefinition> = emptyList(),
        a2lDefs: List<TableDefinition> = emptyList()
    ): MergedDefinitions {
        val kpTableDefs  = if (kpDefs.isNotEmpty()) KpDefinitionAdapter.toTableDefinitions(kpDefs) else emptyList()

        // Pool of axes with known offsets from XDF, counted KP records (kpAddressNote == false) and A2L,
        // keyed by (address, sizeBits, indexCount), first in priority order.
        val axisPool = HashMap<Triple<Int, Int, Int>, AxisDefinition>()
        fun collectAxes(defs: List<TableDefinition>) {
            for (def in defs) {
                for (axis in listOfNotNull(def.xAxis, def.yAxis)) {
                    if (axis.address > 0 && !axis.isVirtual) {
                        axisPool.putIfAbsent(Triple(axis.address, axis.sizeBits, axis.indexCount), axis)
                    }
                }
            }
        }
        if (csvDefs.isNotEmpty()) {
            collectAxes(xdfDefs)
            collectAxes(kpTableDefs.filterNot { it.kpAddressNote })
            collectAxes(a2lDefs)
        }

        val csvConversion = if (csvDefs.isNotEmpty()) {
            WinOlsCsvDefinitionAdapter.convert(csvDefs) { address, sizeBits, count ->
                axisPool[Triple(address, sizeBits, count)]
            }
        } else null
        val csvTableDefs = csvConversion?.tables.orEmpty()

        val names = mutableSetOf<String>()
        val result = mutableListOf<TableDefinition>()

        fun addIfNew(defs: List<TableDefinition>) {
            // Dedupe rules:
            //  - across sources (XDF > CSV > KP > A2L): by lowercase table name, so a
            //    lower-priority source only fills gaps (unchanged behaviour);
            //  - within one source: by the (name, description, z-unit) triple, so XDFs
            //    that define several variants under the same title (e.g. the 2019 551M
            //    XDF's 8-bit and 16-bit "KFZW") keep every distinct variant.
            val namesThisSource = mutableSetOf<String>()
            val addrEqByTriple = mutableMapOf<Triple<String, String, String>, Pair<Int, MutableSet<String>>>()
            for (def in defs) {
                val nameKey = def.tableName.lowercase(Locale.ROOT)
                if (nameKey in names) continue
                val tripleKey = Triple(
                    nameKey,
                    def.tableDescription.lowercase(Locale.ROOT),
                    def.zAxis.unit.lowercase(Locale.ROOT)
                )
                val eqKey = def.zAxis.equation.trim().lowercase(Locale.ROOT)
                val existing = addrEqByTriple[tripleKey]
                if (existing == null) {
                    addrEqByTriple[tripleKey] = def.zAxis.address to mutableSetOf(eqKey)
                } else if (existing.first != def.zAxis.address || !existing.second.add(eqKey)) {
                    continue
                }
                namesThisSource.add(nameKey)
                result.add(def)
            }
            names.addAll(namesThisSource)
        }

        addIfNew(xdfDefs)       // highest priority
        addIfNew(csvTableDefs)
        val withheld = csvConversion?.withheld.orEmpty()
        val withheldNames = withheld.mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) }
        // Legacy KP records cannot supply the temperature offset missing from the CSV.
        addIfNew(kpTableDefs.filterNot { it.kpAddressNote && it.tableName.lowercase(Locale.ROOT) in withheldNames })
        addIfNew(a2lDefs)       // lowest priority — fills gaps when no XDF exists

        val remainingWithheld = withheld.filter { it.name.lowercase(Locale.ROOT) !in names }
        for (item in remainingWithheld) {
            System.err.println("NOTE: '${item.name}': ${item.reason}")
        }

        return MergedDefinitions(result, remainingWithheld)
    }

    /**
     * Parses a BIN input stream using the given table definitions and returns
     * the list of (TableDefinition, Map3d) pairs.
     */
    fun parseToList(
        inputStream: InputStream,
        tableDefinitions: List<TableDefinition>
    ): List<Pair<TableDefinition, Map3d>> {
        val result = mutableListOf<Pair<TableDefinition, Map3d>>()
        val bytes: ByteArray
        BufferedInputStream(inputStream).use { bytes = it.readAllBytes() }

        // The ECU's own layout (the count headers stored in front of each axis)
        // wins over a definition that disagrees with it. See InlineLayout.
        val layout = InlineLayout.resolve(bytes, tableDefinitions)
        for (adjustment in layout.adjustments) {
            System.err.println("NOTE: '${adjustment.tableName}': ${adjustment.detail}")
        }

        var skippedCount = 0
        for (tableDefinition in layout.definitions) {
            val xAxis = tableDefinition.xAxis?.let { parseAxis(bytes, it) } ?: emptyArray()
            val yAxis = tableDefinition.yAxis?.let { parseAxis(bytes, it) } ?: emptyArray()
            val zAxis = parseData(bytes, tableDefinition.zAxis)
            result.add(tableDefinition to Map3d(xAxis, yAxis, zAxis))

            // Count maps skipped due to out-of-range addresses
            if (tableDefinition.zAxis.address != 0 && zAxis.isEmpty() && xAxis.isEmpty() && yAxis.isEmpty()) {
                skippedCount++
            }
        }

        if (skippedCount > 0) {
            System.err.println("WARNING: $skippedCount of ${tableDefinitions.size} XDF map definitions reference addresses beyond BIN size (${bytes.size} bytes) — skipped")
        }

        return result
    }

    // ─────────────────────────────────────────────────────────────────────
    // Raw integer/float read — honours sizeBits, endianness and sign
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Read one scalar element from [buf] at the current position.
     * Handles 8 / 16 / 32-bit integers (signed or unsigned) and
     * 32-bit IEEE-754 floats.  Returns the raw numeric value
     * BEFORE the equation is applied.
     */
    private fun readScalar(buf: ByteBuffer, axis: AxisDefinition): Double {
        return when {
            axis.isFloat && axis.sizeBits == 32 -> buf.float.toDouble()
            axis.sizeBits == 32 -> {
                val raw = buf.int
                if (axis.isSigned) raw.toDouble() else Integer.toUnsignedLong(raw).toDouble()
            }
            axis.sizeBits == 16 -> {
                val raw = buf.short
                if (axis.isSigned) raw.toDouble() else java.lang.Short.toUnsignedInt(raw).toDouble()
            }
            else -> {  // 8-bit
                val raw = buf.get()
                if (axis.isSigned) raw.toDouble() else java.lang.Byte.toUnsignedInt(raw).toDouble()
            }
        }
    }

    private fun byteOrderFor(axis: AxisDefinition): ByteOrder =
        if (axis.lsbFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN

    // ─────────────────────────────────────────────────────────────────────
    // Equation evaluation — pure-Kotlin IEEE-754 fast path with cached
    // GraalJS fallback for non-arithmetic formulas (see EquationEvaluator)
    // ─────────────────────────────────────────────────────────────────────

    private fun applyEquation(rawValues: DoubleArray, axis: AxisDefinition): DoubleArray {
        if (axis.equation.isBlank() || axis.equation == axis.varId) return rawValues
        return try {
            EquationEvaluator.evaluateArray(rawValues, axis.equation, axis.varId)
        } catch (e: Exception) {
            e.printStackTrace()
            rawValues
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Axis (1-D array) reader
    // ─────────────────────────────────────────────────────────────────────

    private fun parseAxis(bytes: ByteArray, axis: AxisDefinition): Array<Double> {
        val count = axis.indexCount
        if (count < 0) throw IllegalArgumentException("Axis '${axis.id}' has negative index count: $count")
        if (count == 0) return emptyArray()

        // Virtual axis — data lives in LABELs, not in the binary
        if (axis.isVirtual) {
            if (axis.axisValues.isNotEmpty()) {
                val raw = DoubleArray(count) { i ->
                    if (i < axis.axisValues.size) axis.axisValues[i].second.toDouble() else 0.0
                }
                return applyEquation(raw, axis).toTypedArray()
            }
            return emptyArray()
        }

        val strideBytes = axis.sizeBits / 8
        // minorStrideBits: extra bits between consecutive elements (often used for padding)
        val minorSkipBytes = axis.minorStrideBits / 8
        if (strideBytes <= 0 || minorSkipBytes < 0) return emptyArray()

        val requiredBytes = axis.address.toLong() +
            (count.toLong() - 1L) * (strideBytes + minorSkipBytes) + strideBytes
        if (axis.address < 0 || requiredBytes > bytes.size) {
            return emptyArray()
        }

        val buf = ByteBuffer.wrap(bytes).order(byteOrderFor(axis))
        val raw = DoubleArray(count)

        try {
            buf.position(axis.address)
            for (i in 0 until count) {
                raw[i] = readScalar(buf, axis)
                // Skip inter-element padding between consecutive elements only
                if (minorSkipBytes > 0 && i < count - 1) repeat(minorSkipBytes) { buf.get() }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            return emptyArray()
        }

        return applyEquation(raw, axis).toTypedArray()
    }

    // ─────────────────────────────────────────────────────────────────────
    // Z-data (2-D) reader
    // ─────────────────────────────────────────────────────────────────────

    private fun parseData(bytes: ByteArray, axis: AxisDefinition): Array<Array<Double>> {
        if (axis.address == 0) return emptyArray()

        val rows    = maxOf(axis.rowCount, 1)
        val cols    = maxOf(axis.columnCount, 1)
        val stride  = axis.sizeBits / 8
        val minorSkipBytes = axis.minorStrideBits / 8      // per-element padding
        if (stride <= 0 || minorSkipBytes < 0) return emptyArray()

        val elementStepBytes = stride + minorSkipBytes
        val minRowBytes = elementStepBytes * cols

        // majorStrideBits: bits between the START of consecutive rows (0 = tightly packed)
        // When set, each row occupies (majorStrideBits/8) bytes — meaning there may be
        // padding between the actual data and the next row start.
        val rowSizeBytes  = if (axis.majorStrideBits > 0) axis.majorStrideBits / 8 else minRowBytes
        if (!axis.isColumnMajor && rowSizeBytes < minRowBytes) return emptyArray()
        val rowPadBytes   = rowSizeBytes - minRowBytes     // bytes of padding after each row's data

        val buf = ByteBuffer.wrap(bytes).order(byteOrderFor(axis))

        val totalDataBytes = if (axis.isColumnMajor) {
            val totalElems = rows.toLong() * cols.toLong()
            axis.address.toLong() + (totalElems - 1L) * elementStepBytes + stride
        } else {
            val lastRowBytes = (cols.toLong() - 1L) * elementStepBytes + stride
            axis.address.toLong() + (rows.toLong() - 1L) * rowSizeBytes + lastRowBytes
        }
        if (axis.address < 0 || totalDataBytes > bytes.size) {
            return emptyArray()
        }

        val raw: Array<Array<Double>>
        try {
            buf.position(axis.address)
            if (axis.isColumnMajor) {
                // Read column-major: [col][row] in memory, transpose to [row][col]
                val colMajor = Array(cols) { DoubleArray(rows) }
                val totalElems = rows * cols
                var elemIdx = 0
                for (col in 0 until cols) {
                    for (row in 0 until rows) {
                        colMajor[col][row] = readScalar(buf, axis)
                        elemIdx++
                        if (minorSkipBytes > 0 && elemIdx < totalElems) repeat(minorSkipBytes) { buf.get() }
                    }
                }
                raw = Array(rows) { row -> Array(cols) { col -> colMajor[col][row] } }
            } else {
                // Row-major (standard)
                raw = Array(rows) { r ->
                    val rowData = Array(cols) { c ->
                        val v = readScalar(buf, axis)
                        val isLastElemInTable = (r == rows - 1 && c == cols - 1)
                        if (minorSkipBytes > 0 && !isLastElemInTable) repeat(minorSkipBytes) { buf.get() }
                        v
                    }
                    // Skip row padding between consecutive rows only
                    if (rowPadBytes > 0 && r < rows - 1) repeat(rowPadBytes) { buf.get() }
                    rowData
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            return emptyArray()
        }

        // Apply equation to all cells
        val flatRaw = DoubleArray(rows * cols) { i -> raw[i / cols][i % cols] }
        val flatOut = applyEquation(flatRaw, axis)
        return Array(rows) { r -> Array(cols) { c -> flatOut[r * cols + c] } }
    }
}
