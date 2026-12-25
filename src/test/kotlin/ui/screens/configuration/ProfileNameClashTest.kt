package ui.screens.configuration

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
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

/** #331: a car's recorded profile name resolves to the tuner's own profile, not a bundled one of that name. */
@OptIn(ExperimentalTestApi::class)
class ProfileNameClashTest {

    @Test
    fun `the auto-applied profile is the loaded one when a bundled profile has the same name`() {
        val bundled = ConfigurationProfile(name = "MBox", description = "bundled", ecuPlatform = "ME7")
        val mine = ConfigurationProfile(name = "MBox", description = "loaded from my file", ecuPlatform = "ME7")
        val calibration = FakeCalibrationRepository().apply {
            val definition = fakeTableDef("KFMIOP")
            val map = Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(1.0)))
            updateState { it.copy(tables = listOf(definition to map), tableDefinitions = listOf(definition)) }
        }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = "s4",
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
                        LocalCarContext provides CarContext.forPlatform(EcuPlatform.ME7),
                    ) {
                        AutoApplyProfile(navState = NavigationState())
                    }
                }
                waitForIdle()
                assertEquals(listOf("loaded from my file"), workspace.autoAppliedProfiles.map { it.description })
            }
        } finally {
            koin.close()
        }
    }
}
