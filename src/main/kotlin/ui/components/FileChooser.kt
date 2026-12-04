package ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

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
     * Shows a dialog that picks a directory, starting in [initialDirectory]; returns it, or
     * null when the user cancelled. A chooser without a directory mode uses [open].
     */
    fun openDirectory(title: String, initialDirectory: File? = null): File? = open(title)
}

/** The production chooser: the native AWT [FileDialog]. */
object AwtFileChooser : FileChooser {
    override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = open(title, filter, null)

    override fun open(title: String, filter: ((name: String) -> Boolean)?, initialDirectory: File?): File? {
        val dialog = FileDialog(Frame(), title, FileDialog.LOAD)
        if (filter != null) dialog.setFilenameFilter { _, name -> filter(name) }
        if (initialDirectory != null) dialog.directory = initialDirectory.path
        dialog.isVisible = true
        return pick(dialog)
    }

    override fun openMultiple(title: String, filter: ((name: String) -> Boolean)?): List<File> {
        val dialog = FileDialog(Frame(), title, FileDialog.LOAD)
        if (filter != null) dialog.setFilenameFilter { _, name -> filter(name) }
        dialog.isMultipleMode = true
        dialog.isVisible = true
        return if (dialog.directory != null) dialog.files.orEmpty().toList() else emptyList()
    }

    override fun save(title: String, suggestedName: String?): File? {
        val dialog = FileDialog(Frame(), title, FileDialog.SAVE)
        if (suggestedName != null) dialog.file = suggestedName
        dialog.isVisible = true
        return pick(dialog)
    }

    override fun openDirectory(title: String, initialDirectory: File?): File? {
        val dialog = FileDialog(Frame(), title, FileDialog.LOAD)
        System.setProperty("apple.awt.fileDialogForDirectories", "true")
        if (initialDirectory != null) dialog.directory = initialDirectory.path
        dialog.isVisible = true
        System.setProperty("apple.awt.fileDialogForDirectories", "false")
        val dir = dialog.directory ?: return null
        val file = dialog.file ?: return File(dir)
        return File(dir, file).takeIf { it.isDirectory } ?: File(dir)
    }

    private fun pick(dialog: FileDialog): File? =
        if (dialog.directory != null && dialog.file != null) File(dialog.directory, dialog.file) else null
}

val LocalFileChooser = staticCompositionLocalOf<FileChooser> { AwtFileChooser }
