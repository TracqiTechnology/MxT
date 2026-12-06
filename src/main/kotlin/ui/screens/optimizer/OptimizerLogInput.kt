package ui.screens.optimizer

import data.preferences.optimizer.OptimizerPreferences
import ui.components.FileChooser
import java.io.File

/**
 * The one place the Optimizer asks where its logs come from: a log file or a log directory the user
 * picks. Whoever adds the revision's logs replaces these two calls with the selected logs and takes
 * the screen's file dialogs out; nothing else on the screen reads log input.
 */
internal class OptimizerLogInput(private val chooser: FileChooser) {

    fun pickFile(): File? = chooser.open("Select ME7 Log File") { it.endsWith(".csv", ignoreCase = true) }

    fun pickDirectory(): File? = chooser.openDirectory(
        "Select Log Directory",
        initialDirectory = OptimizerPreferences.lastDirectory.takeIf { it.isNotEmpty() }?.let(::File)
    )
}
