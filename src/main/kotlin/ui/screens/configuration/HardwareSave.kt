package ui.screens.configuration

import data.project.CarHardware
import domain.port.CarSettingsRepository

/** Saves a change to the parts on the car; returns what to show when it could not be saved. */
internal fun CarSettingsRepository.saveHardware(change: (CarHardware) -> CarHardware): String? =
    runCatching { updateHardware(change) }.exceptionOrNull()?.let { "Could not save: ${it.message}" }
