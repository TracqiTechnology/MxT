package replay

import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import org.koin.core.parameter.parametersOf
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SimulatorProfileReplayTest : ReplayTestBase() {
    @Test
    fun `Simulate uses the applied user profile when its name matches a bundled profile`() {
        val tune = loadTune(
            EcuPlatform.ME7,
            ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf"),
            ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin"),
            "/profiles/MBox.mxtprofile.json",
            xdfReady = { definitions -> definitions.any { it.tableName == "KFMIRL" } },
            mapsReady = { maps -> maps.any { it.first.tableName == "KFMIRL" } },
        )
        val fixture = tune.fixture
        val context = CarContext.forCar(assertNotNull(fixture.openCar))
        val bundled = fixture.controller.defaultProfiles.value.single { it.name == context.profileName }
        val userProfile = bundled.copy(primaryFueling = bundled.primaryFueling.copy(displacement = 3.1))
        fixture.workspace.addUserProfile(userProfile)
        assertEquals(null, fixture.workspace.applyProfileToCar(userProfile))
        awaitFlow(fixture.workspace.state, "user profile on the open car") { userProfile in it.userProfiles }

        val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
        try {
            scope.get<SimulatorViewModel> { parametersOf(context) }.use { page ->
                page.onToolLogsChanged(SimulatorToolLogsInput(1, true, emptyList(), emptyMap()))
                val state = awaitFlow(page.uiState, "Simulate comparison") { it.comparison != null || it.errorMessage != null }
                val comparison = assertNotNull(state.comparison, state.errorMessage)
                assertEquals(3.1, comparison.plant.baseCalibration.displacementLiters, 1e-9)
            }
        } finally {
            scope.close()
        }
    }
}
