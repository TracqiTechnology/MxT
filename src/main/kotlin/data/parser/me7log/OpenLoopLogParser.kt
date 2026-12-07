package data.parser.me7log

import data.contract.Me7LogFileContract
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

object OpenLoopLogParser {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _logs = MutableSharedFlow<Map<Me7LogFileContract.Header, List<Double>>>(extraBufferCapacity = 1)
    val logs: SharedFlow<Map<Me7LogFileContract.Header, List<Double>>> = _logs.asSharedFlow()

    /**
     * Parses [file] in the background. A file that yields no log row emits an empty map on [logs], so no
     * earlier log stands in for it, and [onFailure] gets the reason to show.
     */
    fun loadFile(file: File, onFailure: (String) -> Unit = {}) {
        scope.launch {
            try {
                val parser = Me7LogParser()
                val logMap = parser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, file)
                if (logMap[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                    _logs.emit(emptyMap())
                    onFailure(noDataReason(file, parser.filesWithoutColumns[file.name]))
                } else {
                    _logs.emit(logMap)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                _logs.emit(emptyMap())
                onFailure("No usable log data in ${file.name}: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Forgets the log read so far: nothing is chosen any more, so no earlier log stands in for it. */
    fun clear() {
        scope.launch { _logs.emit(emptyMap()) }
    }

    private fun noDataReason(file: File, missing: List<Me7LogFileContract.Header>?): String =
        if (missing == null) {
            "No usable log data in ${file.name}: no data row can be read."
        } else {
            "No usable log data in ${file.name}: it lacks ${missing.joinToString { it.header }}. " +
                "Column names are set in Configuration → Log Headers."
        }
}
