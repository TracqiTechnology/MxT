package data.preferences.bin

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.prefs.Preferences
import data.preferences.SharedAxisPreferences

object BinFilePreferences {
    private const val FILE_PATH_KEY = "file_path_key"
    private val prefs = Preferences.userRoot().node(BinFilePreferences::class.java.name)

    private val _file = MutableStateFlow(getStoredFile())
    val file: StateFlow<File> = _file.asStateFlow()

    /**
     * The BIN chosen, numbered by the choice. [file] drops a value equal to the current one, so choosing the same
     * path again (after the file was changed outside MxT) would read as no change; every choice is a new
     * [Selection], and a reader that re-reads the file on each one reads it again (#203).
     */
    data class Selection(val file: File, val generation: Long)

    private val generations = AtomicLong()
    private val _selection = MutableStateFlow(Selection(_file.value, generations.incrementAndGet()))
    val selection: StateFlow<Selection> = _selection.asStateFlow()

    fun clear() {
        runCatching { prefs.clear(); prefs.flush() }
        select(File(""))
        SharedAxisPreferences.clear()
    }

    fun getStoredFile(): File = File(prefs.get(FILE_PATH_KEY, ""))

    fun setFile(file: File) {
        prefs.put(FILE_PATH_KEY, file.absolutePath)
        prefs.flush()
        select(file)
        SharedAxisPreferences.clear()
    }

    /** [file] first, then [selection]: a reader woken by the selection already sees the file it names. */
    private fun select(file: File) {
        _file.value = file
        _selection.value = Selection(file, generations.incrementAndGet())
    }
}
