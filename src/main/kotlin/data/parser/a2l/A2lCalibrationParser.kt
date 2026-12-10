package data.parser.a2l

import data.preferences.a2l.A2lFilePreferences
import data.parser.xdf.TableDefinition
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

/**
 * Singleton that watches [A2lFilePreferences] and publishes a
 * [StateFlow<List<TableDefinition>>] derived from the A2L's CHARACTERISTIC blocks.
 *
 * This makes A2L calibration maps available as a BinParser source alongside
 * XDF, CSV, and KP definitions.  Priority in BinParser: XDF > CSV > KP > A2L.
 *
 * Only VALUE, CURVE, and MAP types are converted; CUBOID and higher are skipped.
 * MED9 data is Big-Endian (PowerPC/MPC562); lsbFirst = false is applied to all axes.
 */
object A2lCalibrationParser {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _tableDefinitions = MutableStateFlow<List<TableDefinition>>(emptyList())
    val tableDefinitions: StateFlow<List<TableDefinition>> = _tableDefinitions.asStateFlow()

    /** [tableDefinitions] with the A2L they were parsed from; see [A2lDefinitions]. */
    private val _definitionsWithSource = MutableStateFlow(A2lDefinitions(null, emptyList()))
    internal val definitionsWithSource: StateFlow<A2lDefinitions> = _definitionsWithSource.asStateFlow()

    /**
     * The tables of the A2L [file] was parsed from, [file] being the one [A2lFilePreferences] held when the parse
     * was started. It is null while nothing has been parsed, and a reader then takes the tables as they are.
     * Otherwise a reader compares it with the selection now: the tables stay until the next parse ends, so they
     * can be the previous A2L's (#258).
     */
    internal data class A2lDefinitions(val file: File?, val definitions: List<TableDefinition>)

    private fun publishDefinitions(file: File, definitions: List<TableDefinition>) {
        // One value holds both, so no reader sees one A2L's tables under another's name.
        _definitionsWithSource.value = A2lDefinitions(file, definitions)
        _tableDefinitions.value = definitions
    }

    /** Non-null when the last A2L parse attempt failed. */
    private val _parseError = MutableStateFlow<String?>(null)
    val parseError: StateFlow<String?> = _parseError.asStateFlow()

    /** Number of CHARACTERISTICs parsed from the last A2L file. */
    private val _characteristicCount = MutableStateFlow(0)
    val characteristicCount: StateFlow<Int> = _characteristicCount.asStateFlow()

    fun init() {
        scope.launch {
            A2lFilePreferences.file.collect { file ->
                if (!file.exists() || !file.isFile) {
                    publishDefinitions(file, emptyList())
                    _characteristicCount.value = 0
                    _parseError.value = null
                    return@collect
                }
                try {
                    _parseError.value = null
                    val result = A2lParser.parse(file)
                    val defs = result.toTableDefinitions()
                    publishDefinitions(file, defs)
                    _characteristicCount.value = result.characteristics.size
                } catch (e: Exception) {
                    e.printStackTrace()
                    _parseError.value = e.message ?: "Unknown error parsing A2L"
                    publishDefinitions(file, emptyList())
                    _characteristicCount.value = 0
                }
            }
        }
    }
}
