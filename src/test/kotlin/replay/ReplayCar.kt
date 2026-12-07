package replay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import data.project.Car
import data.project.CarDefinitions
import data.project.CurrentProject
import data.project.ProjectMigration
import data.project.ProjectStore
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import java.nio.file.Files

/**
 * Opens a car for the real-app sessions, which render [MxTApp] and now need an open car to show
 * Calibration, Tools or Setup. Each call makes a fresh store root, so no session sees another's car.
 *
 * [install] takes the files and settings the session has loaded into the preferences the way it
 * does today and makes them a car through the production path ([ProjectMigration.adoptPreferences]
 * then [CurrentProject.openCar]): the car's family and its write target, the working BIN, are what
 * the session loaded. With [blankFamily] the car starts with no files at all, for sessions that load
 * them through the Setup file cards.
 */
object ReplayCar {
    fun install(blankFamily: EcuPlatform? = null): Car {
        // A session that opened its car through DraftSessions already has one: use it.
        if (blankFamily == null) CurrentProject.car.value?.let { return it }
        val store = ProjectStore(Files.createTempDirectory("mxt-replay-store").toFile())
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val car = if (blankFamily != null) {
            EcuPlatformPreference.platform = blankFamily
            store.createCarWithoutBin(customer.id, "Test car", blankFamily, null, CarDefinitions(), null, null)
        } else {
            ProjectMigration.adoptPreferences(store, customer)
                ?: error("The session loaded no files into the preferences, so there is no car to open")
        }
        CurrentProject.openCustomer(customer.id)
        CurrentProject.openCar(car.id)
        // A car with a BIN gets its draft, as the user's first step before writing; the draft's BIN
        // is the open file from here on.
        if (car.revisions.isNotEmpty()) {
            val draftCar = data.project.draft.DraftCar(car.id, store.carDir(car.id))
            data.project.draft.Drafts.create(draftCar)
            data.project.draft.Drafts.open(draftCar)
            support.DraftR0Guard.register(store.revisionBin(car.id, 0))
        }
        return car
    }
}

/** [MxTApp] over a car opened from what the session has loaded (see [ReplayCar]). */
@Composable
fun MxTAppWithCar(navState: NavigationState, blankFamily: EcuPlatform? = null) {
    // With nothing loaded the app starts at Choose customer, as for a user with no files; the
    // session then opens a car through [openBlankCar].
    remember { if (blankFamily != null || ProjectMigration.hasOldState()) ReplayCar.install(blankFamily) }
    MxTApp(navState)
}

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
/** What the platform switcher was: the user starts a car of [family] with no files, then loads them. */
fun androidx.compose.ui.test.ComposeUiTest.openBlankCar(family: EcuPlatform) {
    ReplayCar.install(family)
    waitForIdle()
}

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
/**
 * The car a session already opened through [DraftSessions] (R0 from its BIN, the draft open), shown with
 * [family] as its platform; the session then loads its definitions through the Setup cards.
 */
fun androidx.compose.ui.test.ComposeUiTest.useOpenCar(family: EcuPlatform) {
    checkNotNull(CurrentProject.car.value) { "No car is open: start the session's car with DraftSessions.startCar" }
    EcuPlatformPreference.platform = family
    waitForIdle()
}
