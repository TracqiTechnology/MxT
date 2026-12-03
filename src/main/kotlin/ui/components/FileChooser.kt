package ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

/**
 * The file picker the tool screens (A2L→ECU, A2L→XDF, RAM sniffer, Logger) use.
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
     * Shows an open dialog that accepts several files; returns them, or an empty list
     * when the user cancelled. A chooser without multi-selection picks one file.
     */
    fun openMultiple(title: String, filter: ((name: String) -> Boolean)? = null): List<File> =
        listOfNotNull(open(title, filter))

    /** Shows a save dialog preset to [suggestedName]; returns the chosen file, or null on cancel. */
    fun save(title: String, suggestedName: String? = null): File?
}

/** The production chooser: the native AWT [FileDialog]. */
object AwtFileChooser : FileChooser {
    override fun open(title: String, filter: ((name: String) -> Boolean)?): File? {
        val dialog = FileDialog(Frame(), title, FileDialog.LOAD)
        if (filter != null) dialog.setFilenameFilter { _, name -> filter(name) }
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

    private fun pick(dialog: FileDialog): File? =
        if (dialog.directory != null && dialog.file != null) File(dialog.directory, dialog.file) else null
}

val LocalFileChooser = staticCompositionLocalOf<FileChooser> { AwtFileChooser }
