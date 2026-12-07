package data.parser.me7log

import data.contract.Me7LogFileContract
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

data class LogLoadProgress(val loaded: Int, val total: Int)

object ClosedLoopLogParser {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _logs = MutableSharedFlow<Map<Me7LogFileContract.Header, List<Double>>>(extraBufferCapacity = 1)
    val logs: SharedFlow<Map<Me7LogFileContract.Header, List<Double>>> = _logs.asSharedFlow()

    private val _progress = MutableStateFlow<LogLoadProgress?>(null)
    val progress: StateFlow<LogLoadProgress?> = _progress.asStateFlow()

    /**
     * Parses [directory] in the background. A directory that yields no log row emits an empty map on [logs],
     * so no earlier logs stand in for it, and [onFailure] gets the reason to show.
     */
    fun loadDirectory(directory: File, onFailure: (String) -> Unit = {}) {
        if (directory.isDirectory) loadFiles(directory.listFiles()?.toList().orEmpty(), directory.path, onFailure, "the directory")
    }

    /** As [loadDirectory] for exactly [files] (a revision's chosen logs); [source] names them in a failure message. */
    fun loadFiles(files: List<File>, source: String, onFailure: (String) -> Unit = {}, holder: String = "it") {
        scope.launch {
            try {
                _progress.value = LogLoadProgress(0, 0)
                val parser = Me7LogParser()
                val logMap = parser.parseLogFiles(Me7LogParser.LogType.CLOSED_LOOP, files) { loaded, total ->
                    _progress.value = LogLoadProgress(loaded, total)
                }
                if (logMap[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                    _logs.emit(emptyMap())
                    onFailure(noDataReason(source, holder, files.isEmpty(), parser.filesWithoutColumns))
                } else {
                    _logs.emit(logMap)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                _logs.emit(emptyMap())
                onFailure("No usable log data in $source: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                _progress.value = null
            }
        }
    }

    private fun noDataReason(source: String, holder: String, noFiles: Boolean, lacking: Map<String, List<Me7LogFileContract.Header>>): String {
        if (noFiles) {
            return "No usable log data in $source: $holder holds no files."
        }
        if (lacking.isEmpty()) {
            return "No usable log data in $source: no file there has a data row that can be read."
        }
        val detail = lacking.entries.take(3).joinToString(" ") { (file, missing) ->
            "$file lacks ${missing.joinToString { it.header }}."
        } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
        return "No usable log data in $source. $detail Column names are set in Configuration → Log Headers."
    }
}
