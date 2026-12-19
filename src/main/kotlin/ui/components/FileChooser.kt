package ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/**
 * The file picker the Configuration screen's file cards and the tool screens (A2L→ECU, A2L→XDF,
 * RAM sniffer, Logger, and the log-directory buttons on KFVPDKSD and WDKUGDN's Alpha-N tab) use.
 *
 * A screen asks for a file here and runs its OK handler on the result — nothing else
 * changes. The default [AwtFileChooser] is the native [FileDialog]; a Compose UI test
 * cannot drive a native dialog, so it provides a fake through [LocalFileChooser] that
 * returns the path a user would have picked.
 */
interface FileChooser {
    /** Shows an open dialog; returns the picked file, or null when the user cancelled. */
    fun open(title: String, filter: ((name: String) -> Boolean)? = null): File?

    /**
     * Shows an open dialog starting in [initialDirectory]. A chooser that cannot preset a
     * directory ignores it.
     */
    fun open(title: String, filter: ((name: String) -> Boolean)?, initialDirectory: File?): File? =
        open(title, filter)

    /**
     * Shows an open dialog that accepts several files; returns them, or an empty list
     * when the user cancelled. A chooser without multi-selection picks one file.
     */
    fun openMultiple(title: String, filter: ((name: String) -> Boolean)? = null): List<File> =
        listOfNotNull(open(title, filter))

    /** Shows a save dialog preset to [suggestedName]; returns the chosen file, or null on cancel. */
    fun save(title: String, suggestedName: String? = null): File?

    /**
     * Shows a save dialog starting in [initialDirectory]. A chooser that cannot preset a directory
     * ignores it.
     */
    fun save(title: String, suggestedName: String?, initialDirectory: File?): File? = save(title, suggestedName)

    /**
     * Shows a dialog that picks a directory, starting in [initialDirectory]; returns it, or
     * null when the user cancelled. A chooser without a directory mode uses [open].
     */
    fun openDirectory(title: String, initialDirectory: File? = null): File? = open(title)
}

/**
 * The production chooser backed by native AWT [FileDialog] (and [JFileChooser] for directories on
 * non-macOS platforms where `apple.awt.fileDialogForDirectories` has no effect).
 *
 * Pass [ownerProvider] returning the active Compose [Frame] so dialogs stay modal in front of the
 * main window on Windows and never allocate undisposed dummy `Frame()` peers.
 */
class AwtFileChooser(
    private val ownerProvider: () -> Frame? = { null },
) : FileChooser {

    override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = open(title, filter, null)

    override fun open(title: String, filter: ((name: String) -> Boolean)?, initialDirectory: File?): File? {
        val dialog = FileDialog(ownerProvider(), title, FileDialog.LOAD)
        try {
            applyFilter(dialog, filter)
            if (initialDirectory != null) dialog.directory = initialDirectory.path
            dialog.isVisible = true
            return pick(dialog)
        } finally {
            dialog.dispose()
        }
    }

    override fun openMultiple(title: String, filter: ((name: String) -> Boolean)?): List<File> {
        val dialog = FileDialog(ownerProvider(), title, FileDialog.LOAD)
        try {
            applyFilter(dialog, filter)
            dialog.isMultipleMode = true
            dialog.isVisible = true
            return if (dialog.directory != null) {
                dialog.files.orEmpty().filter { isValidPickedName(it.name) }
            } else {
                emptyList()
            }
        } finally {
            dialog.dispose()
        }
    }

    override fun save(title: String, suggestedName: String?): File? = save(title, suggestedName, null)

    override fun save(title: String, suggestedName: String?, initialDirectory: File?): File? {
        val dialog = FileDialog(ownerProvider(), title, FileDialog.SAVE)
        try {
            if (initialDirectory != null) dialog.directory = initialDirectory.path
            if (suggestedName != null) dialog.file = suggestedName
            dialog.isVisible = true
            return pick(dialog)
        } finally {
            dialog.dispose()
        }
    }

    override fun openDirectory(title: String, initialDirectory: File?): File? {
        if (isMac) {
            val prev = System.getProperty("apple.awt.fileDialogForDirectories")
            val dialog = FileDialog(ownerProvider(), title, FileDialog.LOAD)
            try {
                System.setProperty("apple.awt.fileDialogForDirectories", "true")
                if (initialDirectory != null) dialog.directory = initialDirectory.path
                dialog.isVisible = true
                val dir = dialog.directory ?: return null
                val file = dialog.file ?: return File(dir)
                return File(dir, file).takeIf { it.isDirectory } ?: File(dir)
            } finally {
                if (prev == null) {
                    System.clearProperty("apple.awt.fileDialogForDirectories")
                } else {
                    System.setProperty("apple.awt.fileDialogForDirectories", prev)
                }
                dialog.dispose()
            }
        }

        // On Windows and Linux, AWT FileDialog cannot select a directory directly (the macOS
        // apple.awt.fileDialogForDirectories property is ignored). Use Swing's DIRECTORIES_ONLY
        // chooser, which uses the native system Look & Feel configured at startup on Windows.
        var picked: File? = null
        val show = Runnable {
            val chooser = JFileChooser(initialDirectory).apply {
                dialogTitle = title
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                isAcceptAllFileFilterUsed = false
            }
            if (chooser.showOpenDialog(ownerProvider()) == JFileChooser.APPROVE_OPTION) {
                picked = chooser.selectedFile
            }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            show.run()
        } else {
            SwingUtilities.invokeAndWait(show)
        }
        return picked
    }

    private fun applyFilter(dialog: FileDialog, filter: ((String) -> Boolean)?) {
        if (filter == null) return
        dialog.setFilenameFilter { _, name -> filter(name) }
        // Windows AWT FileDialog ignores FilenameFilter completely; setting a Win32 wildcard mask
        // on dialog.file (e.g. "*.bin" or "*.xdf;*.kp;*.a2l") activates native filtering in
        // GetOpenFileName while still letting tuners type *.* for unusual extensions like .ori.
        if (isWindows) {
            inferWindowsWildcardFilter(filter)?.let { dialog.file = it }
        }
    }

    private fun pick(dialog: FileDialog): File? {
        val dir = dialog.directory ?: return null
        val file = dialog.file ?: return null
        if (!isValidPickedName(file)) return null
        return File(dir, file)
    }

    companion object {
        private val osName: String get() = System.getProperty("os.name", "").lowercase()
        private val isWindows: Boolean get() = osName.contains("win")
        private val isMac: Boolean get() = osName.contains("mac")

        private val PROBE_EXTENSIONS = listOf(
            "mxtprofile.json",
            "bin",
            "ori",
            "hex",
            "xdf",
            "kp",
            "a2l",
            "csv",
            "ecu",
            "cfg",
            "dam",
            "log",
            "json",
            "html",
            "exe",
            "txt",
        )

        /**
         * Infers a Win32 semicolon-separated wildcard pattern (e.g. `"*.bin"`, `"*.xdf;*.kp;*.a2l"`)
         * from a filename predicate so Windows `FileDialog` actually filters files. Returns `null`
         * if the predicate is null, permissive (accepts unrelated extensions), or matches none of
         * the known extensions.
         */
        internal fun inferWindowsWildcardFilter(filter: ((String) -> Boolean)?): String? {
            if (filter == null) return null
            if (runCatching { filter("__mxt_probe_unmatched__.zzz") }.getOrDefault(true)) return null
            val matched = PROBE_EXTENSIONS.filter { ext ->
                runCatching { filter("probe.$ext") }.getOrDefault(false)
            }
            if (matched.isEmpty()) return null
            val deduped = if ("json" in matched) matched.filterNot { it == "mxtprofile.json" } else matched
            return deduped.joinToString(";") { "*.$it" }
        }

        /** Rejects blank names or raw wildcard masks returned without an actual file selection. */
        internal fun isValidPickedName(fileName: String?): Boolean =
            !fileName.isNullOrBlank() && '*' !in fileName && '?' !in fileName
    }
}

val LocalFileChooser = staticCompositionLocalOf<FileChooser> { AwtFileChooser() }
