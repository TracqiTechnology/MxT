package di

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.CarContext
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.ProjectWorkspaceState
import domain.port.SimulationLogRef
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure in-memory unit tests for Wave 4B-1 ViewModels ([ConfigurationViewModel] and
 * [SimulatorViewModel]) running against isolated Koin car scopes and fake domain ports.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Wave4B1ViewModelTest {

    @Test
    fun `ConfigurationViewModel projects files, profiles, missing map reasons, picker selection, and log headers`(@TempDir tmp: File) = runTest {
        val xdf = File(tmp, "551M.xdf").apply { writeText("<xdf/>") }
        val bin = File(tmp, "551M.bin").apply { writeBytes(ByteArray(16)) }
        val kfzwDef = fakeTableDef(name = "KFZW", unit = "deg", rows = 4, cols = 4)
        val kfzwMap = Map3d(arrayOf(10.0, 20.0, 30.0, 40.0), arrayOf(1000.0, 2000.0, 3000.0, 4000.0), Array(4) { Array(4) { 12.0 } })
        val kfurlA = fakeTableDef(name = "KFURL (A)", unit = "%/hPa", rows = 4, cols = 4, zAddress = 0x1100)
        val kfurlB = fakeTableDef(name = "KFURL (B)", unit = "%/hPa", rows = 4, cols = 4, zAddress = 0x1200)
        val kfurlMap = Map3d(arrayOf(0.0, 10.0, 20.0, 30.0), arrayOf(1000.0, 2000.0, 3000.0, 4000.0), Array(4) { Array(4) { 0.105 } })

        val cal = FakeCalibrationRepository().apply {
            updateState {
                it.copy(
                    tables = listOf(kfzwDef to kfzwMap, kfurlA to kfurlMap, kfurlB to kfurlMap),
                    tableDefinitions = listOf(kfzwDef, kfurlA, kfurlB),
                    binFile = bin,
                    mapSource = bin
                )
            }
        }
        val me7Profile = ConfigurationProfile(name = "ME7 551M", ecuPlatform = EcuPlatform.ME7.name)
        val med17Profile = ConfigurationProfile(name = "MED17 404E", ecuPlatform = EcuPlatform.MED17.name)
        val ws = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = "car-s4",
                openCarFamily = EcuPlatform.ME7,
                openCarVin = "WAUDD68D",
                openCarHack5120 = false,
                xdfFile = xdf,
                binFile = bin,
                defaultProfiles = listOf(me7Profile, med17Profile)
            )
        )
        val kfzwSlotId = ws.setupSlots(EcuPlatform.ME7).first { it.title == "KFZW" }.slotId
        ws.updateState {
            it.copy(
                unresolvedMapRefsBySlotId = mapOf(kfzwSlotId to MapDefinitionRef("Missing KFZW", "desc", "deg")),
                unresolvedKfzwSwitchRefs = listOf(MapDefinitionRef("Missing Switch", "desc", "deg"))
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, workspace = ws))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "cfg-test")
            val vm = scope.get<ConfigurationViewModel> { parametersOf(ctx) }

            // Files, platform-filtered profiles, and unresolved reasons
            assertTrue(vm.uiState.value.filesLoaded)
            assertTrue(vm.uiState.value.showHack5120Card)
            assertEquals("WAUDD68D", vm.uiState.value.vinText)
            assertEquals(listOf("ME7 551M"), vm.uiState.value.defaultsForPlatform.map { it.name })
            val kfzwRowBefore = vm.uiState.value.mapRows.first { it.title == "KFZW" }
            assertFalse(kfzwRowBefore.isConfigured)
            assertNotNull(kfzwRowBefore.missingReason)
            assertNotNull(vm.uiState.value.missingKfzwSwitchReason)

            // Duplicate KFURL tables expose explicit KFURL selector row
            assertEquals(2, vm.uiState.value.kfurlTables.size)
            assertNotNull(vm.uiState.value.kfurlMissingReason)
            vm.openKfurlPicker()
            assertTrue(vm.uiState.value.kfurlPickerOpen)
            vm.selectKfurlMap(kfurlB)
            vm.dismissKfurlPicker()
            assertEquals(kfurlB, cal.findMap(CalibrationMapSlot.KFURL)?.first)
            assertNull(vm.uiState.value.kfurlMissingReason)

            // Picking KFZW clears its missing reason and increments configuredMapCount
            vm.openMapPicker(kfzwSlotId)
            assertEquals("KFZW", vm.uiState.value.activePickerRow?.title)
            vm.selectMapForActivePicker(kfzwDef)
            vm.dismissMapPicker()
            val kfzwRowAfter = vm.uiState.value.mapRows.first { it.title == "KFZW" }
            assertTrue(kfzwRowAfter.isConfigured)
            assertNull(kfzwRowAfter.missingReason)
            assertEquals(1, vm.uiState.value.configuredMapCount)

            // VIN, 5120 toggle, profile apply, and ME7 log header customization
            vm.onVinChanged("waudd68d9ya")
            assertEquals("waudd68d9ya", vm.uiState.value.vinText)
            assertEquals("WAUDD68D9YA", ws.state.value.openCarVin)

            vm.onHack5120Changed(true)
            assertTrue(vm.uiState.value.hack5120Enabled)

            vm.onApplyProfile(me7Profile)
            assertEquals("Applied profile: ME7 551M", vm.uiState.value.profileStatusMessage)

            vm.onLogHeaderChanged(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER, "wnwi_w")
            assertEquals(1, vm.uiState.value.customizedHeaderCount)
            assertEquals("wnwi_w", vm.uiState.value.logHeaders[Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER])

            // Switching platform to MED17 switches to auto-detected DS1 logs and MED17 profiles
            vm.setPlatform(EcuPlatform.MED17)
            assertTrue(vm.uiState.value.usesAutoDetectedLogs)
            assertEquals(listOf("MED17 404E"), vm.uiState.value.defaultsForPlatform.map { it.name })

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `SimulatorViewModel resolves smart Base vs Draft defaults, R0 log fallback, What-If reactivity, and error handling`(@TempDir tmp: File) = runTest {
        val r0Bin = File(tmp, "r0.bin").apply { writeBytes(ByteArray(32)) }
        val r1Bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val draftBin = File(tmp, "r2_draft.bin").apply { writeBytes(ByteArray(32)) }
        val r0Log = File(tmp, "r0_pull.csv").apply { writeText("rpm\n3000\n") }

        val cal = FakeCalibrationRepository().apply {
            updateState {
                it.copy(
                    tables = emptyList(),
                    tableDefinitions = emptyList(),
                    binFile = draftBin,
                    mapSource = draftBin
                )
            }
        }
        val ws = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = "car-rs3",
                openCarFamily = EcuPlatform.MED17,
                openCarProfileName = "MED17 404E",
                binFile = draftBin,
                revisions = listOf(
                    WorkspaceRevisionBin(number = 1, name = "OTS Stage 2", onTheCar = true, file = r1Bin),
                    WorkspaceRevisionBin(number = 0, name = "Stock", onTheCar = false, file = r0Bin)
                ),
                openDraft = WorkspaceOpenDraft(number = 2, parent = 1, binFile = draftBin)
            )
        )
        val simGateway = FakeSimulationGateway()

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    calibration = cal,
                    workspace = ws,
                    simulator = simGateway
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "sim-test")
            val vm = scope.get<SimulatorViewModel> { parametersOf(ctx) }

            // Smart defaults: Candidate = Draft R2, Base = Draft parent R1; DS1 map switching enabled on MED17
            assertTrue(vm.uiState.value.supportsMapSwitching)
            assertEquals("draft-2", vm.uiState.value.selectedCandidateId)
            assertEquals("rev-1", vm.uiState.value.selectedBaseId)
            assertEquals(listOf("draft-2", "rev-1", "rev-0"), vm.uiState.value.binChoices.map { it.id })

            // Must NOT launch a premature 0-log simulation before tool logs are attached
            advanceUntilIdle()
            assertTrue(simGateway.requests.isEmpty(), "Simulator must wait for tool logs before launching first simulation")
            assertNull(vm.uiState.value.comparison)

            // Attach logs only on R0 -> Simulator falls back transparently to R0 when Base is R1
            val r0Ref = SimulationLogRef(id = "log-r0", sha256 = "abc", revision = 0, file = r0Log)
            vm.onToolLogsChanged(
                SimulatorToolLogsInput(
                    reloads = 0,
                    customised = false,
                    selectedLogs = emptyList(),
                    sameEcuLogsByRevision = mapOf(0 to listOf(r0Ref))
                )
            )
            advanceUntilIdle()

            assertFalse(vm.uiState.value.isRunning)
            assertNull(vm.uiState.value.errorMessage)
            assertNotNull(vm.uiState.value.comparison)
            assertEquals(listOf(0), vm.uiState.value.fallbackLogRevisions)
            val firstReq = simGateway.requests.last()
            assertEquals(listOf(r0Ref), firstReq.effectiveLogs)
            assertEquals("rev-1", firstReq.baseChoice?.id)
            assertEquals("draft-2", firstReq.candidateChoice?.id)

            // What-If controls re-run simulation with updated parameters
            val beforeCount = simGateway.requests.size
            vm.onInjRatioTextChanged("1.40")
            vm.selectGear(4)
            vm.selectDs1MapSwitch("Ethanol 0")
            advanceUntilIdle()

            assertTrue(simGateway.requests.size > beforeCount)
            val updatedReq = simGateway.requests.last()
            assertEquals(1.40, updatedReq.injectorFlowRatio, 1e-6)
            assertEquals(4, updatedReq.gear)
            assertEquals("Ethanol 0", updatedReq.ds1MapSwitchLabel)

            // Simulation errors surface cleanly without crashing the ViewModel
            simGateway.nextFailure = IllegalStateException("Simulated plant failure")
            vm.onBaroTextChanged("950")
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isRunning)
            assertEquals("Simulated plant failure", vm.uiState.value.errorMessage)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    /** A change that comes in between working a run out and starting it, as one from another thread can: the later run counts. */
    @Test
    fun `the simulator ends its run when another change comes in while it starts one`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(32)) }
        val cal = FakeCalibrationRepository().apply { updateState { it.copy(binFile = bin, mapSource = bin) } }
        val gateway = FakeSimulationGateway()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)), calibration = cal, simulator = gateway))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "sim-race")
            val vm = scope.get<SimulatorViewModel> { parametersOf(ctx) }
            vm.onToolLogsChanged(SimulatorToolLogsInput(reloads = 0, customised = false, selectedLogs = emptyList(), sameEcuLogsByRevision = emptyMap()))
            advanceUntilIdle()
            assertFalse(vm.uiState.value.isRunning)

            val meanwhile = launch(Dispatchers.Unconfined) { vm.uiState.first { it.isRunning }; vm.onIatTextChanged("35") }
            vm.onBaroTextChanged("950")
            advanceUntilIdle()
            assertTrue(meanwhile.isCompleted)
            assertFalse(vm.uiState.value.isRunning, "nothing is running any more")
            assertEquals(950.0 to 35.0, gateway.requests.last().let { it.baroOverrideMbar to it.iatOverrideC })

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
