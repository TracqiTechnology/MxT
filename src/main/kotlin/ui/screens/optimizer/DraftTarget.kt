package ui.screens.optimizer

import data.preferences.bin.BinFilePreferences
import java.io.File

/**
 * Where the Optimizer's "Changes for draft" are written: the file, and the name the screen gives it.
 *
 * MxT has no projects, revisions or drafts yet, so the draft is the BIN the app has open and the name
 * is just "draft" (no revision number is invented). Whoever adds drafts changes [current] only.
 */
data class DraftTarget(val file: File, val name: String) {
    companion object {
        fun current(): DraftTarget = DraftTarget(BinFilePreferences.getStoredFile(), "draft")
    }
}
