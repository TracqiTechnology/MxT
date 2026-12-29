package di

import data.model.EcuPlatform
import data.preferences.InMemoryUiPreferencesStore
import data.project.CarContext
import data.project.ProjectStore
import data.repository.AppProjectController
import domain.model.optimizer.SignalChain
import domain.port.A2lToolsGateway
import domain.port.AppProjectRepository
import domain.port.CarLogLibraryRepository
import domain.port.DraftRepository
import domain.port.RamSnifferGateway
import domain.port.RecordingCoordinator
import domain.session.CarFlowService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import ui.screens.closedloop.ClosedLoopViewModel
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueling.FuelingViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.range.RangeViewModel
import ui.screens.intaketemp.IntakeTempViewModel
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.logger.LoggerViewModel
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.mlhfm.MlhfmViewModel
import ui.screens.openloop.OpenLoopViewModel
import ui.screens.signalchain.SignalChainViewModel
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plsol.PlsolViewModel
import ui.screens.pressuresensors.PressureSensorsViewModel
import ui.screens.simulator.SimulatorViewModel
import ui.screens.vemodel.VeModelViewModel
import ui.screens.wdkugdn.WdkugdnViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * Architectural & lifecycle contract tests for the Koin DI composition root and layered
 * Clean Architecture vertical slices.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KoinArchitectureAndCarScopeTest {

    @Test
    fun `production Koin module resolves AppScope, isolated CarScopes, and all migrated ViewModels`() {
        val tmpDir = kotlin.io.path.createTempDirectory("mxt-prod-koin").toFile()
        try {
            val controller = AppProjectController(ProjectStore(tmpDir))
            val koinApp = MxTKoin.createApplication(
                listOf(mxTStoreAppModule(controller = controller, uiPreferences = InMemoryUiPreferencesStore()))
            )
            try {
                val koin = koinApp.koin
                val me7Ctx = CarContext.forPlatform(EcuPlatform.ME7)
                val med17Ctx = CarContext.forPlatform(EcuPlatform.MED17)

                val (me7Scope, me7Session) = MxTKoin.openCarScope(koin, me7Ctx, keyPrefix = "test-me7")
                val (med17Scope, med17Session) = MxTKoin.openCarScope(koin, med17Ctx, keyPrefix = "test-med17")

                assertNotSame(me7Session, med17Session)
                assertNotSame(me7Session.logs, med17Session.logs)
                val me7Flow = me7Scope.get<CarFlowService>()
                val med17Flow = med17Scope.get<CarFlowService>()
                assertNotSame(me7Flow, med17Flow)
                assertEquals(me7Flow, me7Scope.get<CarFlowService>())
                assertFalse(me7Flow.state.value.settled)
                assertFalse(med17Flow.state.value.settled)
                assertEquals(EcuPlatform.ME7, me7Session.ecuModule.platform)
                assertEquals(EcuPlatform.MED17, med17Session.ecuModule.platform)

                val clVm = me7Scope.get<ClosedLoopViewModel> { parametersOf(me7Ctx) }
                val olVm = me7Scope.get<OpenLoopViewModel> { parametersOf(me7Ctx) }
                val kfmiopVm = me7Scope.get<KfmiopViewModel> { parametersOf(me7Ctx) }
                val kfzwopVm = me7Scope.get<KfzwopViewModel> { parametersOf(me7Ctx) }
                val mlhfmVm = me7Scope.get<MlhfmViewModel> { parametersOf(me7Ctx) }
                val plsolVm = me7Scope.get<PlsolViewModel> { parametersOf(me7Ctx) }
                val kfvpdksdVm = me7Scope.get<KfvpdksdViewModel> { parametersOf(me7Ctx) }
                val kfzwVm = me7Scope.get<KfzwViewModel> { parametersOf(me7Ctx) }
                val krkteVm = me7Scope.get<KrkteViewModel> { parametersOf(me7Ctx) }
                val fuelingVm = me7Scope.get<FuelingViewModel> { parametersOf(me7Ctx) }
                val me7ProtVm = me7Scope.get<Me7ProtectionViewModel> { parametersOf(me7Ctx) }
                val wdkugdnVm = me7Scope.get<WdkugdnViewModel> { parametersOf(me7Ctx) }
                val veModelVm = me7Scope.get<VeModelViewModel> { parametersOf(me7Ctx) }
                val ldrpidVm = me7Scope.get<LdrpidViewModel> { parametersOf(me7Ctx) }
                val intakeTempVm = me7Scope.get<IntakeTempViewModel> { parametersOf(me7Ctx) }
                val cfgVm = me7Scope.get<ConfigurationViewModel> { parametersOf(me7Ctx) }
                val simVm = me7Scope.get<SimulatorViewModel> { parametersOf(me7Ctx) }
                val chainVm = me7Scope.get<SignalChainViewModel> { parametersOf(me7Ctx) }
                val plotterVm = me7Scope.get<LogPlotterViewModel> { parametersOf(me7Ctx) }
                val loggerVm = me7Scope.get<LoggerViewModel> { parametersOf(me7Ctx) }
                val ftVm = med17Scope.get<FuelTrimViewModel> { parametersOf(med17Ctx) }
                val rangeVm = med17Scope.get<RangeViewModel> { parametersOf(med17Ctx) }
                val med17PlsolVm = med17Scope.get<PlsolViewModel> { parametersOf(med17Ctx) }
                val med17KfzwVm = med17Scope.get<KfzwViewModel> { parametersOf(med17Ctx) }
                val med17KrkteVm = med17Scope.get<KrkteViewModel> { parametersOf(med17Ctx) }
                val med17LdrpidVm = med17Scope.get<LdrpidViewModel> { parametersOf(med17Ctx) }
                val med17CfgVm = med17Scope.get<ConfigurationViewModel> { parametersOf(med17Ctx) }
                val med17SimVm = med17Scope.get<SimulatorViewModel> { parametersOf(med17Ctx) }
                val med17ChainVm = med17Scope.get<SignalChainViewModel> { parametersOf(med17Ctx) }
                val med17PlotterVm = med17Scope.get<LogPlotterViewModel> { parametersOf(med17Ctx) }
                val med17LoggerVm = med17Scope.get<LoggerViewModel> { parametersOf(med17Ctx) }
                val dualInjVm = med17Scope.get<DualInjectionViewModel> { parametersOf(med17Ctx) }

                assertTrue(clVm.uiState.value.hasMlhfmCapability)
                assertTrue(olVm.uiState.value.hasMlhfmCapability)
                assertEquals("KFMIOP", kfmiopVm.uiState.value.mapLabel)
                assertEquals("KFMIRL", kfmiopVm.uiState.value.kfmirl.label)
                assertFalse(kfzwopVm.uiState.value.hasDualInjectionVariants)
                assertEquals("No Definition Selected", mlhfmVm.uiState.value.statusText)
                assertFalse(plsolVm.uiState.value.usesAdaptiveVe)
                assertTrue(med17PlsolVm.uiState.value.usesAdaptiveVe)
                assertEquals("KFVPDKSD", kfvpdksdVm.uiState.value.mapLabel)
                assertFalse(kfzwVm.uiState.value.isDs1MapSwitch)
                assertTrue(med17KfzwVm.uiState.value.isDs1MapSwitch)
                assertEquals("KRKTE", krkteVm.uiState.value.label)
                assertTrue(med17KrkteVm.uiState.value.supportsDualFuelFlex)
                assertEquals(listOf("KRKTE"), fuelingVm.uiState.value.tabTitles)
                assertTrue(me7ProtVm.uiState.value.protectionEditor.specs.isNotEmpty())
                assertEquals("wnwsrm_w", wdkugdnVm.uiState.value.camColumn)
                assertEquals(null, ldrpidVm.uiState.value.writeBlockReason)
                assertFalse(intakeTempVm.uiState.value.binLoaded)
                assertEquals(null, med17LdrpidVm.uiState.value.writeBlockReason)
                assertFalse(cfgVm.uiState.value.usesAutoDetectedLogs)
                assertTrue(med17CfgVm.uiState.value.usesAutoDetectedLogs)
                assertFalse(simVm.uiState.value.supportsMapSwitching)
                assertTrue(med17SimVm.uiState.value.supportsMapSwitching)
                assertEquals(listOf("ignition-load", "lambda-target-load"), rangeVm.uiState.value.rows.map { it.id })
                assertEquals(null, chainVm.uiState.value.structure?.adaptedNote)
                assertEquals(SignalChain.MED17_ADAPTED_NOTE, med17ChainVm.uiState.value.structure?.adaptedNote)
                assertTrue(plotterVm.uiState.value.etRanges.isNotEmpty())
                assertTrue(med17PlotterVm.uiState.value.etRanges.isNotEmpty())
                assertEquals(data.logger.LoggerMode.ME7LOGGER_EXE, loggerVm.uiState.value.loggerMode)
                assertEquals(data.logger.LoggerMode.NATIVE_UDS, med17LoggerVm.uiState.value.loggerMode)
                assertTrue(dualInjVm.uiState.value.split.pfiResult.rpmAxis.isNotEmpty())
                assertEquals(EcuPlatform.MED17, med17Session.context.family)

                clVm.close()
                olVm.close()
                kfmiopVm.close()
                kfzwopVm.close()
                mlhfmVm.close()
                plsolVm.close()
                kfvpdksdVm.close()
                kfzwVm.close()
                krkteVm.close()
                fuelingVm.close()
                me7ProtVm.close()
                wdkugdnVm.close()
                veModelVm.close()
                ldrpidVm.close()
                intakeTempVm.close()
                cfgVm.close()
                simVm.close()
                chainVm.close()
                plotterVm.close()
                loggerVm.close()
                ftVm.close()
                rangeVm.close()
                med17PlsolVm.close()
                med17KfzwVm.close()
                med17KrkteVm.close()
                med17LdrpidVm.close()
                med17CfgVm.close()
                med17SimVm.close()
                med17ChainVm.close()
                med17PlotterVm.close()
                med17LoggerVm.close()
                dualInjVm.close()
                me7Scope.close()
                med17Scope.close()
            } finally {
                koinApp.close()
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `closing CarScope cancels outgoing CarSession and in-flight jobs without affecting incoming car`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher)))
        )
        try {
            val koin = koinApp.koin
            val (scopeA, sessionA) = MxTKoin.openCarScope(koin, CarContext.forPlatform(EcuPlatform.ME7), "car-A")
            val (scopeB, sessionB) = MxTKoin.openCarScope(koin, CarContext.forPlatform(EcuPlatform.MED17), "car-B")

            val blocker = CompletableDeferred<Unit>()
            var completedAfterCancel = false
            val jobA = sessionA.scope.launch {
                blocker.await()
                completedAfterCancel = true
            }
            assertTrue(sessionA.scope.isActive)
            assertTrue(sessionB.scope.isActive)

            scopeA.close()
            advanceUntilIdle()

            assertFalse(sessionA.scope.isActive, "Closed CarScope must cancel CarSession.scope")
            assertTrue(jobA.isCancelled, "In-flight coroutine inside outgoing CarSession must be cancelled")
            assertTrue(sessionB.scope.isActive, "Incoming car's CarSession must remain active")

            blocker.complete(Unit)
            advanceUntilIdle()
            assertFalse(completedAfterCancel, "Cancelled outgoing car job must never execute post-close callback")

            scopeB.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `core and ecu subprojects contain zero Koin DI imports`() {
        val roots = listOf(
            File("core/src/main/kotlin"),
            File("ecu-me7/src/main/kotlin"),
            File("ecu-med17/src/main/kotlin"),
            File("ecu-med9/src/main/kotlin"),
            File("ecu-motronic/src/main/kotlin")
        )
        val forbidden = Regex("""^\s*import\s+org\.koin\.""", RegexOption.MULTILINE)
        val violations = roots
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .mapNotNull { file ->
                forbidden.find(file.readText())?.let { "${file.path}: ${it.value.trim()}" }
            }
        assertTrue(violations.isEmpty(), ":core and :ecu-* must stay pure constructor-injected (no Koin):\n${violations.joinToString("\n")}")
    }

    @Test
    fun `pure store-backed Koin module resolves all app ports, isolated CarScopes, and all 24 ViewModels`() {
        val tmpDir = kotlin.io.path.createTempDirectory("mxt-store-koin").toFile()
        try {
            val controller = AppProjectController(ProjectStore(tmpDir))
            val koinApp = MxTKoin.createApplication(
                listOf(
                    mxTStoreAppModule(
                        controller = controller,
                        uiPreferences = InMemoryUiPreferencesStore(),
                    )
                )
            )
            try {
                val koin = koinApp.koin
                assertTrue(koin.get<AppProjectRepository>() === controller)
                koin.get<DraftRepository>()
                koin.get<CarLogLibraryRepository>()
                koin.get<RecordingCoordinator>()
                koin.get<A2lToolsGateway>()
                koin.get<RamSnifferGateway>()

                val me7Ctx = CarContext.forPlatform(EcuPlatform.ME7)
                val med17Ctx = CarContext.forPlatform(EcuPlatform.MED17)
                val (me7Scope, me7Session) = MxTKoin.openCarScope(koin, me7Ctx, keyPrefix = "store-me7")
                val (med17Scope, med17Session) = MxTKoin.openCarScope(koin, med17Ctx, keyPrefix = "store-med17")

                assertNotSame(me7Session, med17Session)
                assertNotSame(me7Session.sharedAxes, med17Session.sharedAxes, "Each CarScope gets an isolated CarSharedAxisWorkspace")

                val me7Vms = listOf(
                    me7Scope.get<ClosedLoopViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<OpenLoopViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<KfmiopViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<KfzwopViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<MlhfmViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<PlsolViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<KfvpdksdViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<KfzwViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<KrkteViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<FuelingViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<Me7ProtectionViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<WdkugdnViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<VeModelViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<LdrpidViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<IntakeTempViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<ConfigurationViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<SimulatorViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<SignalChainViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<LogPlotterViewModel> { parametersOf(me7Ctx) },
                    me7Scope.get<LoggerViewModel> { parametersOf(me7Ctx) },
                )
                val med17Vms = listOf(
                    med17Scope.get<FuelTrimViewModel> { parametersOf(med17Ctx) },
                    med17Scope.get<RangeViewModel> { parametersOf(med17Ctx) },
                    med17Scope.get<DualInjectionViewModel> { parametersOf(med17Ctx) },
                    med17Scope.get<PressureSensorsViewModel> { parametersOf(med17Ctx) },
                )
                (me7Vms + med17Vms).forEach { it.close() }
                val me7Axes = me7Session.sharedAxes as data.repository.CarSharedAxisWorkspace
                val med17Axes = med17Session.sharedAxes as data.repository.CarSharedAxisWorkspace
                val binGw = koin.get<domain.port.BinWriteGateway>() as data.adapter.FileBinWriteGateway
                assertEquals(2, binGw.writeCommitListenerCount(), "Each active CarScope registers one shared-axis write listener")

                me7Scope.close()
                assertTrue(me7Axes.isClosed, "Closing me7Scope must close CarSharedAxisWorkspace")
                assertEquals(1, binGw.writeCommitListenerCount(), "Closing me7Scope must detach its write listener")
                assertFalse(med17Axes.isClosed, "Closing me7Scope must not close med17Scope's workspace")

                med17Scope.close()
                assertTrue(med17Axes.isClosed, "Closing med17Scope must close CarSharedAxisWorkspace")
                assertEquals(0, binGw.writeCommitListenerCount(), "Closing all CarScopes must leave zero dangling write listeners")

                // M18: Closing a raw CarScopeOwner scope (without openCarScope's extra ScopeCallback) must still fire Koin onClose.
                val rawScope = koin.createScope<CarScopeOwner>("raw-scope-close-check")
                val rawAxes = rawScope.get<domain.port.SharedAxisWorkspace> { parametersOf(me7Ctx) } as data.repository.CarSharedAxisWorkspace
                assertEquals(1, binGw.writeCommitListenerCount())
                rawScope.close()
                assertTrue(rawAxes.isClosed, "Koin onClose on SharedAxisWorkspace must close CarSharedAxisWorkspace")
                assertEquals(0, binGw.writeCommitListenerCount(), "Koin onClose must detach write commit listener")
            } finally {
                koinApp.close()
            }
            assertTrue(controller.isClosed, "Closing KoinApplication must run AppProjectController.close()")

            // M16: Closing KoinApplication without ever resolving AppProjectController must STILL close it (createdAtStart = true).
            val untouchedController = AppProjectController(ProjectStore(File(tmpDir, "untouched")))
            val untouchedApp = MxTKoin.createApplication(
                listOf(mxTStoreAppModule(controller = untouchedController, uiPreferences = InMemoryUiPreferencesStore()))
            )
            untouchedApp.close()
            assertTrue(untouchedController.isClosed, "createdAtStart = true must ensure AppProjectController.close() fires even if never resolved")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `entire repository has zero legacy singleton files or imports and UI talks only through domain ports`() {
        // 1. UI files and Main.kt must talk exclusively through Koin-injected domain ports.
        val uiFiles = File("src/main/kotlin/ui")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList() + listOf(
                File("src/main/kotlin/Main.kt"),
            )

        val uiForbidden = Regex(
            """^\s*import\s+(data\.parser\.bin\.BinParser|data\.parser\.xdf\.XdfParser|data\.parser\.a2l\.A2lParser|data\.parser\.a2l\.A2lCalibrationParser|data\.parser\.kp\.KpHintParser|data\.parser\.csv\.WinOlsCsvParser|data\.parser\.me7log\.ClosedLoopLogParser|data\.parser\.me7log\.OpenLoopLogParser|data\.parser\.me7log\.KfvpdksdLogParser|data\.parser\.me7log\.WdkugdnLogParser|data\.parser\.me7log\.AlphaNLogParser|data\.parser\.afrlog\.AfrLogParser|data\.parser\.med17log\.Med17LogParser|data\.parser\.ecu\.EcuFileParser|data\.parser\.ecu\.CfgFileParser|data\.preferences\.(?!AppUiPreferences|PickerIds|UiPreferencesStore|InMemoryUiPreferencesStore)|data\.profile\.ProfileManager|data\.writer\.BinWriter|data\.writer\.EcuWriter|data\.writer\.ReportExporter|data\.writer\.XdfPatchWriter|data\.generator\.A2lToXdfGenerator|data\.sniffer\.RamSnifferEngine|data\.project\.CurrentProject|data\.project\.draft\.Drafts|data\.logs\.ProjectAccess|domain\.model\.ldrpid\.LdrpidOptimizerBridge|data\.logger\.protocol\.SerialPortEnumerator|data\.logger\.protocol\.JSerialCommProvider|data\.logger\.kwp2000\.Kwp2000NativeLogger|data\.logger\.uds\.PcanTransport|data\.logger\.uds\.SlcanTransport|data\.logger\.uds\.UdsNativeLogger|data\.logger\.Me7LoggerProcess|data\.logger\.CsvExporter|data\.repository\.StoreLoggerGateway|org\.koin\.)""",
            RegexOption.MULTILINE
        )
        val uiForbiddenFqn = Regex(
            """\bdata\.logger\.uds\.PcanTransport\b|\bdata\.logger\.protocol\.JSerialCommProvider\b|\bdata\.repository\.StoreLoggerGateway\b|\bdata\.writer\.(ReportExporter|XdfPatchWriter)\b"""
        )
        val uiViolations = mutableListOf<String>()
        for (file in uiFiles) {
            assertTrue(file.isFile, "Expected UI/Main file ${file.path}")
            val text = file.readText()
            for (match in uiForbidden.findAll(text)) {
                uiViolations += "${file.path}: ${match.value.trim()}"
            }
            for (match in uiForbiddenFqn.findAll(text)) {
                uiViolations += "${file.path}: FQN ${match.value.trim()}"
            }
        }
        assertTrue(
            uiViolations.isEmpty(),
            "All UI files and Main.kt must talk exclusively through Koin-injected domain ports:\n${uiViolations.joinToString("\n")}"
        )

        // 1b. domain/port must not depend on concrete parsers, writers, generators, sniffer engine, or RevisionLogStore.
        val domainPortForbidden = Regex(
            """^\s*import\s+(data\.parser\.a2l\.A2lParser|data\.writer\.EcuWriter|data\.generator\.A2lToXdfGenerator|data\.sniffer\.RamSnifferEngine|data\.logs\.RevisionLogStore)""",
            RegexOption.MULTILINE
        )
        val domainPortViolations = File("core/src/main/kotlin/domain/port")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                domainPortForbidden.findAll(file.readText()).map { "${file.path}: ${it.value.trim()}" }.toList()
            }
            .toList()
        assertTrue(
            domainPortViolations.isEmpty(),
            "domain/port interfaces must stay decoupled from concrete data-layer implementations:\n${domainPortViolations.joinToString("\n")}"
        )

        // 2. Only AppUiPreferences.kt may exist under core/src/main/kotlin/data/preferences.
        val prefFiles = File("core/src/main/kotlin/data/preferences")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.path.replace('\\', '/') }
            .sorted()
            .toList()
        assertEquals(
            listOf("core/src/main/kotlin/data/preferences/AppUiPreferences.kt"),
            prefFiles,
            "Only AppUiPreferences.kt may exist under core/src/main/kotlin/data/preferences"
        )

        // 3. Only AppUiPreferences.kt and LegacyPreferencesMigration.kt may import java.util.prefs in production code.
        val prodRoots = listOf(
            File("core/src/main/kotlin"),
            File("ecu-me7/src/main/kotlin"),
            File("ecu-med17/src/main/kotlin"),
            File("ecu-med9/src/main/kotlin"),
            File("ecu-motronic/src/main/kotlin"),
            File("src/main/kotlin"),
        )
        val allowedPrefsUsers = setOf(
            "core/src/main/kotlin/data/preferences/AppUiPreferences.kt",
            "core/src/main/kotlin/data/project/LegacyPreferencesMigration.kt",
            "core/src/main/kotlin/data/repository/AppProjectController.kt",
        )
        val javaPrefsRegex = Regex("""^\s*import\s+java\.util\.prefs\.""", RegexOption.MULTILINE)
        val javaPrefsViolations = prodRoots
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .filterNot { it.path.replace('\\', '/') in allowedPrefsUsers }
            .mapNotNull { file -> javaPrefsRegex.find(file.readText())?.let { "${file.path}: ${it.value.trim()}" } }
        assertTrue(
            javaPrefsViolations.isEmpty(),
            "Only AppUiPreferences and LegacyPreferencesMigration may touch java.util.prefs:\n${javaPrefsViolations.joinToString("\n")}"
        )
        val controllerText = File("core/src/main/kotlin/data/repository/AppProjectController.kt").readText()
        assertFalse(
            Regex("""Preferences\.user|\.node\(|\.put\(""").containsMatchIn(controllerText),
            "AppProjectController may only forward a Preferences root handle to LegacyPreferencesMigration"
        )

        // 4. Zero legacy singleton imports across ALL production AND test code.
        val allRoots = prodRoots + listOf(File("src/test/kotlin"))
        val legacyImportForbidden = Regex(
            """^\s*import\s+(data\.preferences\.(?!AppUiPreferences|PickerIds|UiPreferencesStore|InMemoryUiPreferencesStore)|data\.profile\.ProfileManager|data\.project\.CurrentProject|data\.project\.PrefsBridge|data\.project\.draft\.Drafts|data\.project\.draft\.StoreDraftProjects|data\.logs\.ProjectAccess|domain\.model\.ldrpid\.LdrpidOptimizerBridge|data\.parser\.a2l\.A2lCalibrationParser|data\.adapter\.Legacy|data\.adapter\.PreferencesCarSettingsRepository|support\.GlobalTestStateSnapshot|support\.LogHeaderStateGuard)""",
            RegexOption.MULTILINE
        )
        val legacyViolations = allRoots
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .flatMap { file ->
                legacyImportForbidden.findAll(file.readText()).map { "${file.path}: ${it.value.trim()}" }.toList()
            }
        assertTrue(
            legacyViolations.isEmpty(),
            "Zero legacy singletons or adapters may be imported anywhere in the repo:\n${legacyViolations.joinToString("\n")}"
        )

        // 5. Log contract enum headers are immutable, dead global log parsers stay deleted,
        // RecordingCoordinator never uses runBlocking, and DraftService never hardcodes Dispatchers.
        assertFalse(
            File("core/src/main/kotlin/data/contract/Me7LogFileContract.kt").readText().contains("var header"),
            "Me7LogFileContract.Header.header must remain immutable"
        )
        assertFalse(
            File("core/src/main/kotlin/data/contract/Med17LogFileContract.kt").readText().contains("var header"),
            "Med17LogFileContract.Header.header must remain immutable"
        )
        for (deleted in listOf(
            "core/src/main/kotlin/data/parser/me7log/ClosedLoopLogParser.kt",
            "core/src/main/kotlin/data/parser/me7log/OpenLoopLogParser.kt",
            "core/src/main/kotlin/data/parser/me7log/KfvpdksdLogParser.kt",
            "src/main/kotlin/ScreenshotHarness.kt",
        )) {
            assertFalse(File(deleted).exists(), "Retired/non-production file must not exist under src/main: $deleted")
        }
        val coordinatorCodeLines = File("core/src/main/kotlin/domain/port/RecordingCoordinator.kt")
            .readLines()
            .filterNot { val t = it.trim(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
        assertFalse(
            coordinatorCodeLines.any { it.contains("runBlocking") },
            "RecordingCoordinator must never call runBlocking (blocks Swing EDT on quit)"
        )
        val draftServiceCodeLines = File("core/src/main/kotlin/data/project/draft/DraftService.kt")
            .readLines()
            .filterNot { val t = it.trim(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
        assertFalse(
            draftServiceCodeLines.any { it.contains("Dispatchers.Default") || it.contains("Dispatchers.IO") },
            "DraftService must use injected DispatcherProvider rather than hardcoded Dispatchers"
        )
    }
}
