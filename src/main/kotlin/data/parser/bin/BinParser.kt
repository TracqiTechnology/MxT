package data.parser.bin

import data.parser.a2l.A2lCalibrationParser
import data.parser.csv.WinOlsCsvDefinitionAdapter
import data.parser.csv.WinOlsCsvMapDefinition
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.kp.KpMapDefinition
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.a2l.A2lFilePreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.csv.WinOlsCsvFilePreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.xdf.XdfFilePreferences
import data.writer.BinWriter
import domain.math.map.Map3d
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

object BinParser {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val parseMutex = Mutex()

    private val _mapList = MutableStateFlow<List<Pair<TableDefinition, Map3d>>>(emptyList())
    val mapList: StateFlow<List<Pair<TableDefinition, Map3d>>> = _mapList.asStateFlow()

    private val _readCommit = MutableStateFlow(0L)

    /** The [BinWriter.commitCount] that [mapList] was read at; lower while a re-read of the BIN is pending. */
    val readCommit: StateFlow<Long> = _readCommit.asStateFlow()

    private val _mapSource = MutableStateFlow<File?>(null)

    /** The BIN [mapList] was read from; null when it holds no file's maps. */
    val mapSource: StateFlow<File?> = _mapSource.asStateFlow()

    private val _xdfSource = MutableStateFlow<File?>(null)

    /**
     * The XDF whose tables [mapList] was decoded with; null when it holds no list, or one decoded without an XDF's
     * tables (no XDF parsed, or tables that did not come from a file).
     */
    internal val xdfSource: StateFlow<File?> = _xdfSource.asStateFlow()

    private val _parseError = MutableStateFlow<String?>(null)

    /**
     * Why the selected BIN could not be read with the selected definitions (any exception of the parse, not only an
     * IOException), or null. Cleared by the next selection and by the next read that publishes (#202).
     */
    val parseError: StateFlow<String?> = _parseError.asStateFlow()

    /** Guards [mapList], [mapSource], [xdfSource] and [parseError], so that only the selected files' maps are ever published. */
    private val publishLock = Any()

    /** The definition files a list was decoded with; a null file means that source had not been parsed from a file. */
    private data class DefinitionSources(val xdf: File?, val csv: File?, val kp: File?, val a2l: File?) {
        /** True unless a source that did come from a file is no longer the one selected. */
        fun selected(): Boolean =
            (xdf == null || xdf == XdfFilePreferences.file.value) &&
                (csv == null || csv == WinOlsCsvFilePreferences.file.value) &&
                (kp == null || kp == KpFilePreferences.file.value) &&
                (a2l == null || a2l == A2lFilePreferences.file.value)
    }

    /** What the BIN selection and the definition files were when [mapList] (or [parseError]) was produced. */
    private data class Basis(val selection: BinFilePreferences.Selection, val sources: DefinitionSources) {
        fun current(): Boolean = selection == BinFilePreferences.selection.value && sources.selected()
    }

    private var publishedBasis: Basis? = null
    private var failedBasis: Basis? = null

    /** The BIN the combine collector last took up; tests (RealWiringTestBase) read it to see the parser has adopted a file. */
    private var binaryFile = File("")
    private val collectorJobs = mutableListOf<Job>()

    fun init() {
        // Unconfined and apart from the parse below: another BIN (or none), or another definition file, chosen takes
        // the previous files' maps off the screens before setFile returns, however long a read in progress takes and
        // even if the new file cannot be read (#196, #200). The BIN is a selection: the same path chosen again is one too.
        collectorJobs += scope.launch(Dispatchers.Unconfined) {
            BinFilePreferences.selection.collect { dropMapsOfOtherFiles() }
        }
        collectorJobs += scope.launch(Dispatchers.Unconfined) {
            XdfFilePreferences.file.collect { dropMapsOfOtherFiles() }
        }
        collectorJobs += scope.launch(Dispatchers.Unconfined) {
            WinOlsCsvFilePreferences.file.collect { dropMapsOfOtherFiles() }
        }
        collectorJobs += scope.launch(Dispatchers.Unconfined) {
            KpFilePreferences.file.collect { dropMapsOfOtherFiles() }
        }
        collectorJobs += scope.launch(Dispatchers.Unconfined) {
            A2lFilePreferences.file.collect { dropMapsOfOtherFiles() }
        }
        collectorJobs += scope.launch {
            combine(
                BinFilePreferences.selection,
                XdfParser.definitionsWithSource,
                WinOlsCsvParser.definitionsWithSource,
                KpHintParser.definitionsWithSource,
                A2lCalibrationParser.definitionsWithSource
            ) { selection, xdf, csv, kp, a2l ->
                arrayOf(selection, xdf, csv, kp, a2l)
            }.collect { args ->
                val selection = args[0] as BinFilePreferences.Selection
                val xdf     = args[1] as XdfParser.XdfDefinitions
                val csv     = args[2] as WinOlsCsvParser.WinOlsCsvDefinitions
                val kp      = args[3] as KpHintParser.KpDefinitions
                val a2l     = args[4] as A2lCalibrationParser.A2lDefinitions
                val sources = DefinitionSources(xdf.file, csv.file, kp.file, a2l.file)
                val file = selection.file
                binaryFile = file
                // A parse that throws must not end this collector: nothing would read a BIN or definition again (#202).
                try {
                    val merged = mergeDefinitions(xdf.definitions, csv.definitions, kp.definitions, a2l.definitions)
                    if (file.exists() && file.isFile) reread(selection, merged, sources)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                    publishFailure(Basis(selection, sources), e)
                }
            }
        }
        collectorJobs += scope.launch {
            BinWriter.writeEvents.collect {
                val selection = BinFilePreferences.selection.value
                val file = selection.file
                if (file.exists() && file.isFile) {
                    val xdf = XdfParser.definitionsWithSource.value
                    val csv = WinOlsCsvParser.definitionsWithSource.value
                    val kp = KpHintParser.definitionsWithSource.value
                    val a2l = A2lCalibrationParser.definitionsWithSource.value
                    val sources = DefinitionSources(xdf.file, csv.file, kp.file, a2l.file)
                    try {
                        val merged = mergeDefinitions(xdf.definitions, csv.definitions, kp.definitions, a2l.definitions)
                        reread(selection, merged, sources)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.printStackTrace()
                        publishFailure(Basis(selection, sources), e)
                    }
                }
            }
        }
    }

    /**
     * Reads and publishes the BIN. A read that fails leaves [readCommit] behind. [sources] are the definition files
     * that [definitions] were parsed from (a null file: not known).
     */
    private suspend fun reread(selection: BinFilePreferences.Selection, definitions: List<TableDefinition>, sources: DefinitionSources) =
        parseMutex.withLock {
            // Taken before the read: a write committed during the parse is not in it.
            val commit = BinWriter.commitCount.value
            val maps = parseToList(readImage(selection.file), definitions)
            if (publish(selection, sources, maps)) _readCommit.value = commit
        }

    /**
     * Publishes [maps], unless another BIN was chosen (or the same one again) while the file was being read, or they
     * were decoded with the tables of a definition file other than the selected one ([sources]; the selected file's
     * parse has not ended yet and its tables follow). Publishing them would show the BIN with the other file's
     * addresses and equations.
     */
    private fun publish(selection: BinFilePreferences.Selection, sources: DefinitionSources, maps: List<Pair<TableDefinition, Map3d>>): Boolean =
        synchronized(publishLock) {
            val basis = Basis(selection, sources)
            if (!basis.current()) return false
            // A source never names a file other than the list's: cleared first, set after the list.
            _xdfSource.value = null
            if (_mapSource.value != selection.file) _mapSource.value = null
            _mapList.value = maps
            _xdfSource.value = sources.xdf
            _mapSource.value = selection.file
            publishedBasis = basis
            _parseError.value = null
            failedBasis = null
            true
        }

    private fun publishFailure(basis: Basis, e: Exception) = synchronized(publishLock) {
        if (!basis.current()) return@synchronized
        _parseError.value = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        failedBasis = basis
    }

    /** Takes the maps (and the error) of files that are no longer the selected ones off the screens. */
    private fun dropMapsOfOtherFiles() = synchronized(publishLock) {
        val source = _mapSource.value
        val basis = publishedBasis
        if (source != null && (source != BinFilePreferences.file.value || (basis != null && !basis.current()))) {
            _mapSource.value = null
            _xdfSource.value = null
            _mapList.value = emptyList()
            publishedBasis = null
        }
        if (failedBasis?.current() == false) {
            _parseError.value = null
            failedBasis = null
        }
    }

    /**
     * The whole BIN, read in one go so the file is not held open for the seconds a
     * parse takes: on Windows an open handle blocks the writer's rename (#146).
     */
    private fun readImage(file: File): InputStream = ByteArrayInputStream(Files.readAllBytes(file.toPath()))

    /**
     * Merge table definitions from all sources.
     * Priority: XDF > CSV > KP > A2L — each source only fills gaps left by higher-priority sources.
     *
     * The A2L source ([a2lDefs]) provides calibration maps parsed from CHARACTERISTIC blocks.
     * This allows MED9 users to load a binary + A2L without needing an XDF file.
     */
    internal fun mergeDefinitions(
        xdfDefs: List<TableDefinition>,
        csvDefs: List<WinOlsCsvMapDefinition>,
        kpDefs: List<KpMapDefinition> = emptyList(),
        a2lDefs: List<TableDefinition> = emptyList()
    ): List<TableDefinition> {
        val csvTableDefs = if (csvDefs.isNotEmpty()) WinOlsCsvDefinitionAdapter.toTableDefinitions(csvDefs) else emptyList()
        val kpTableDefs  = if (kpDefs.isNotEmpty()) KpDefinitionAdapter.toTableDefinitions(kpDefs) else emptyList()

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
            val triplesThisSource = mutableSetOf<Triple<String, String, String>>()
            for (def in defs) {
                val nameKey = def.tableName.lowercase()
                if (nameKey in names) continue
                val tripleKey = Triple(
                    nameKey,
                    def.tableDescription.lowercase(),
                    def.zAxis.unit.lowercase()
                )
                if (!triplesThisSource.add(tripleKey)) continue
                namesThisSource.add(nameKey)
                result.add(def)
            }
            names.addAll(namesThisSource)
        }

        addIfNew(xdfDefs)       // highest priority
        addIfNew(csvTableDefs)
        addIfNew(kpTableDefs)
        addIfNew(a2lDefs)       // lowest priority — fills gaps when no XDF exists

        return result
    }

    /**
     * Stops the collectors started by [init] and waits for them to finish — for tests that
     * exercise the production wiring. A re-parse already running cannot be interrupted, so
     * returning before it ends would let it publish to [mapList] after the caller restored
     * its state and replace what the next test installed.
     */
    internal fun stopCollectorsForTesting() {
        runBlocking { collectorJobs.forEach { it.cancelAndJoin() } }
        collectorJobs.clear()
    }

    /** Sets the singleton mapList directly — for UI tests that need to populate state without file I/O. */
    internal fun setMapListForTesting(list: List<Pair<TableDefinition, Map3d>>) {
        synchronized(publishLock) {
            _mapList.value = list
            _mapSource.value = BinFilePreferences.file.value.takeIf { list.isNotEmpty() }
            _xdfSource.value = null
            _parseError.value = null
            publishedBasis = null
            failedBasis = null
        }
        _readCommit.value = BinWriter.commitCount.value
    }

    /**
     * Parses a BIN input stream using the given table definitions and returns
     * the list of (TableDefinition, Map3d) pairs without touching singleton state.
     * Visible to tests.
     */
    internal fun parseToList(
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
        // Virtual axis — data lives in LABELs, not in the binary
        if (axis.isVirtual) {
            if (axis.axisValues.isNotEmpty()) {
                val raw = DoubleArray(axis.indexCount) { i ->
                    if (i < axis.axisValues.size) axis.axisValues[i].second.toDouble() else 0.0
                }
                return applyEquation(raw, axis).toTypedArray()
            }
            return emptyArray()
        }

        val count = axis.indexCount
        if (count == 0) return emptyArray()

        val strideBytes = axis.sizeBits / 8
        // minorStrideBits: extra bits between consecutive elements (often used for padding)
        val minorSkipBytes = axis.minorStrideBits / 8

        val requiredBytes = axis.address.toLong() + count.toLong() * (strideBytes + minorSkipBytes)
        if (axis.address < 0 || requiredBytes > bytes.size) {
            return emptyArray()
        }

        val buf = ByteBuffer.wrap(bytes).order(byteOrderFor(axis))
        val raw = DoubleArray(count)

        try {
            buf.position(axis.address)
            for (i in 0 until count) {
                raw[i] = readScalar(buf, axis)
                // Skip any inter-element padding
                if (minorSkipBytes > 0) repeat(minorSkipBytes) { buf.get() }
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

        // majorStrideBits: bits between the START of consecutive rows (0 = tightly packed)
        // When set, each row occupies (majorStrideBits/8) bytes — meaning there may be
        // padding between the actual data and the next row start.
        val rowSizeBytes  = if (axis.majorStrideBits > 0) axis.majorStrideBits / 8 else stride * cols
        val rowPadBytes   = rowSizeBytes - stride * cols   // bytes of padding after each row's data
        val minorSkipBytes = axis.minorStrideBits / 8      // per-element padding

        val buf = ByteBuffer.wrap(bytes).order(byteOrderFor(axis))

        val totalDataBytes = axis.address.toLong() + rows.toLong() * rowSizeBytes
        if (axis.address < 0 || totalDataBytes > bytes.size) {
            return emptyArray()
        }

        val raw: Array<Array<Double>>
        try {
            buf.position(axis.address)
            if (axis.isColumnMajor) {
                // Read column-major: [col][row] in memory, transpose to [row][col]
                val colMajor = Array(cols) { DoubleArray(rows) }
                for (col in 0 until cols) {
                    for (row in 0 until rows) {
                        colMajor[col][row] = readScalar(buf, axis)
                        if (minorSkipBytes > 0) repeat(minorSkipBytes) { buf.get() }
                    }
                }
                raw = Array(rows) { row -> Array(cols) { col -> colMajor[col][row] } }
            } else {
                // Row-major (standard)
                raw = Array(rows) { _ ->
                    val rowData = Array(cols) { _ ->
                        val v = readScalar(buf, axis)
                        if (minorSkipBytes > 0) repeat(minorSkipBytes) { buf.get() }
                        v
                    }
                    // Skip row padding if majorStrideBits was set
                    if (rowPadBytes > 0) repeat(rowPadBytes) { buf.get() }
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
