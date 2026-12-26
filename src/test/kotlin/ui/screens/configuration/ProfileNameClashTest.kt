package ui.screens.configuration

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarContext
import di.FakeCalibrationRepository
import di.FakeProjectWorkspaceRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.ProjectWorkspaceState
import kotlinx.coroutines.test.StandardTestDispatcher
import ui.navigation.LocalCarContext
import ui.navigation.NavigationState
import kotlin.test.Test
import kotlin.test.assertEquals

/** #331: where a bundled profile and the tuner's own share a name, the car's record says which to auto-apply. */
@OptIn(ExperimentalTestApi::class)
class ProfileNameClashTest {

    private val bundled = ConfigurationProfile(name = "MBox", description = "bundled", ecuPlatform = "ME7")
    private val mine = ConfigurationProfile(name = "MBox", description = "loaded from my file", ecuPlatform = "ME7")

    @Test
    fun `a car given the tuner's profile auto-applies it, not the bundled one of its name`() =
        assertEquals("loaded from my file", autoApplied(source = Car.USER_PROFILE))

    @Test
    fun `a car given the bundled profile auto-applies it, not the tuner's one of its name`() =
        assertEquals("bundled", autoApplied(source = Car.BUNDLED_PROFILE))

    @Test
    fun `a car saved with only a profile name auto-applies the bundled one`() =
        assertEquals("bundled", autoApplied(source = null))

    private fun autoApplied(source: String?): String {
        val car = Car(
            id = "s4", customerId = "c", name = "2001 Audi S4", family = EcuPlatform.ME7,
            profileName = "MBox", profileSource = source, createdAt = "2026-01-01T00:00:00Z",
        )
        val calibration = FakeCalibrationRepository().apply {
            val definition = fakeTableDef("KFMIOP")
            val map = Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(1.0)))
            updateState { it.copy(tables = listOf(definition to map), tableDefinitions = listOf(definition)) }
        }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = car.id,
                openCarFamily = EcuPlatform.ME7,
                openCarProfileName = "MBox",
                defaultProfiles = listOf(bundled),
                userProfiles = listOf(mine),
            )
        )
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher()),
                    calibration = calibration,
                    workspace = workspace,
                )
            )
        )
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalMxTKoin provides koin.koin,
                        LocalCarContext provides CarContext.forCar(car),
                    ) {
                        AutoApplyProfile(navState = NavigationState())
                    }
                }
                waitForIdle()
            }
            return workspace.autoAppliedProfiles.single().description
        } finally {
            koin.close()
        }
    }
}
