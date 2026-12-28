package ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import data.model.EcuPlatform
import data.project.CarContext
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import ecu.api.EcuModule

/**
 * Scoped [CarContext] provided by [MxTApp] for the currently open car.
 *
 * When a screen is composed standalone (e.g., in an isolated Compose UI unit test without
 * [MxTApp]), [currentCarContext] falls back reactively to Koin's [domain.port.AppProjectRepository].
 */
val LocalCarContext = compositionLocalOf<CarContext?> { null }

/** Returns the active car-scoped [CarContext], preferring [LocalCarContext] over repository fallbacks. */
@Composable
fun currentCarContext(): CarContext {
    LocalCarContext.current?.let { return it }
    val projectRepo = rememberAppProjectRepository()
    val car by projectRepo.openCar.collectAsState()
    val family by projectRepo.openEcuFamily.collectAsState()
    val calibration by rememberCalibrationRepository().state.collectAsState()
    val openedCar = car
    val platform = calibration.platformAnswer?.takeIf { it.carId == openedCar?.id }?.platform
    return remember(openedCar, family, platform) {
        if (openedCar != null && platform != null) {
            CarContext.forCar(openedCar, platform)
        } else {
            val fallbackFamily = family ?: openedCar?.family ?: EcuPlatform.ME7
            CarContext.forPlatform(fallbackFamily).copy(car = openedCar?.takeIf { it.family == fallbackFamily })
        }
    }
}

/** Convenience accessor for the active car's [EcuModule]. */
@Composable
fun currentEcuModule(): EcuModule = currentCarContext().module
