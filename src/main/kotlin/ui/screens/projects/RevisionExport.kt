package ui.screens.projects

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import data.preferences.PickerIds
import data.preferences.UiPreferencesStore
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberUiPreferences
import domain.port.AppProjectRepository
import domain.port.QuickStartRefused
import ui.components.FileChooser
import ui.components.LocalFileChooser
import java.io.File

/**
 * "Export R<n>…": saves a copy of a revision's BIN (or the draft's) where the user picks, starting in the folder
 * the last export went to. The copy is made by the repository (verified, never into the project store); the
 * folder is remembered only after a copy succeeded.
 */
class RevisionExport(
    private val projectRepo: AppProjectRepository,
    private val chooser: FileChooser,
    private val prefs: UiPreferencesStore,
) {
    /** What the last export did, as the screen shows it. */
    var message by mutableStateOf<String?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    fun export(carId: String, carName: String, revision: Int) {
        val remembered = prefs.lastDirectory(PickerIds.EXPORT_BIN).takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
        val target = chooser.save("Export ${revLabel(revision)}", suggestedName(carName, revision), remembered) ?: return
        try {
            projectRepo.exportRevisionBin(carId, revision, target)
            target.absoluteFile.parent?.let { prefs.setLastDirectory(PickerIds.EXPORT_BIN, it) }
            failed = false
            message = "Exported ${revLabel(revision)} to ${target.path}"
        } catch (e: QuickStartRefused) {
            failed = true
            message = e.reason
        } catch (e: Exception) {
            failed = true
            message = "Could not export ${revLabel(revision)}: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    companion object {
        /** `<car name> R<n>.bin`, with the characters a file name cannot hold replaced. */
        fun suggestedName(carName: String, revision: Int): String {
            val safe = carName.map { if (it < ' ' || it in "\\/:*?\"<>|") '_' else it }.joinToString("").trim().trimEnd('.')
            return "${safe.ifBlank { "car" }} R$revision.bin"
        }
    }
}

@Composable
fun rememberRevisionExport(): RevisionExport {
    val repo = rememberAppProjectRepository()
    val chooser = LocalFileChooser.current
    val prefs = rememberUiPreferences()
    return remember(repo, chooser, prefs) { RevisionExport(repo, chooser, prefs) }
}
