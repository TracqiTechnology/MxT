package data.parser.me7log

import data.contract.Me7LogFileContract
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

object KfvpdksdLogParser {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _logs = MutableSharedFlow<Map<Me7LogFileContract.Header, List<Double>>>(extraBufferCapacity = 1)
    val logs: SharedFlow<Map<Me7LogFileContract.Header, List<Double>>> = _logs.asSharedFlow()

    private val requiredColumns = listOf(
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER,
        Me7LogFileContract.Header.RPM_COLUMN_HEADER,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER,
        Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER,
        Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
    )

    /**
     * Parses [directory] in the background. A directory that yields no log row emits nothing on [logs];
     * [onFailure] gets the reason to show instead.
     */
    fun loadDirectory(directory: File, onFailure: (String) -> Unit = {}, progressCallback: Me7LogParser.ProgressCallback) {
        loadFiles(directory.listFiles()?.toList().orEmpty(), directory.path, onFailure, "the directory", progressCallback)
    }

    /** As [loadDirectory] for exactly [files] (a revision's chosen logs); [source] names them in a failure message. */
    fun loadFiles(
        files: List<File>, source: String, onFailure: (String) -> Unit = {}, holder: String = "it",
        progressCallback: Me7LogParser.ProgressCallback,
    ) {
        scope.launch {
            try {
                val parser = Me7LogParser()
                val logMap = parser.parseLogFiles(Me7LogParser.LogType.KFVPDKSD, files, progressCallback)
                if (logMap[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                    onFailure(noDataReason(source, holder, files.isEmpty(), parser.filesWithoutColumns))
                } else {
                    _logs.emit(logMap)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                onFailure("No usable log data in $source: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun noDataReason(source: String, holder: String, noFiles: Boolean, lacking: Map<String, List<Me7LogFileContract.Header>>): String {
        val names = requiredColumns.map { it.header }
        val needs = "KFVPDKSD needs a log with the columns ${names.dropLast(1).joinToString()} and ${names.last()}."
        if (noFiles) {
            return "No usable log data in $source: $holder holds no files. $needs"
        }
        val detail = if (lacking.isEmpty()) {
            "No file there has a data row that can be read."
        } else {
            lacking.entries.take(3).joinToString(" ") { (file, missing) ->
                "$file lacks ${missing.joinToString { it.header }}."
            } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
        }
        return "No usable log data in $source. $needs $detail"
    }
}
