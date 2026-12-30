package di

import data.adapter.DefaultA2lToolsGateway
import data.adapter.DefaultCalibrationExportGateway
import data.adapter.DefaultRamSnifferGateway
import data.adapter.FileBinWriteGateway
import data.adapter.ParserLogSessionRepository
import data.adapter.PlantSimulationGateway
import data.contract.LogHeaderConfig
import data.preferences.AppUiPreferences
import data.preferences.UiPreferencesStore
import data.project.CarContext
import data.repository.AppProjectController
import data.repository.CarSharedAxisWorkspace
import data.repository.PinnedBinWriteGateway
import data.repository.PinnedCalibrationRepositoryView
import data.repository.StoreCalibrationRepository
import data.repository.StoreCarLogLibraryRepository
import data.repository.StoreCarSettingsRepository
import data.repository.StoreDraftRepository
import data.repository.StoreLogPlotterRepository
import data.repository.StoreLoggerGateway
import data.repository.StoreProjectWorkspaceRepository
import data.repository.createStoreBinWriteGateway
import ecu.registry.EcuModules
import domain.port.A2lToolsGateway
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
import domain.port.CalibrationExportGateway
import domain.port.CalibrationRepository
import domain.port.CarLogLibraryRepository
import domain.port.CarSettingsRepository
import domain.port.DispatcherProvider
import domain.port.DraftRepository
import domain.port.LogPlotterRepository
import domain.port.LogSessionRepository
import domain.port.LoggerGateway
import domain.port.ProjectWorkspaceRepository
import domain.port.RamSnifferGateway
import domain.port.RecordingCoordinator
import domain.port.SharedAxisWorkspace
import domain.port.SimulationGateway
import domain.session.CarCheckService
import domain.session.CarFlowHistory
import domain.session.CarFlowService
import domain.session.FlowLog
import domain.session.FlowLogSelection
import domain.session.FlowLogs
import domain.session.RememberingLogReader
import domain.session.CarSession
import domain.session.MafTypedCells
import domain.session.draftChangesFkkvs
import data.project.draft.DraftCar
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.ScopeDSL
import org.koin.dsl.module
import org.koin.dsl.onClose
import ui.screens.axisrescaler.AxisRescalerViewModel
import ui.screens.maf.MafViewModel
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueling.FuelingViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.intaketemp.IntakeTempViewModel
import ui.screens.intaketemp.Med17IntakeTempViewModel
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfvpdksd.KfvpdksdSessionState
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.lambdatarget.LambdaTargetViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.ldrpid.PidGainsViewModel
import ui.screens.logs.LogTool
import ui.screens.logs.resolveToolLogs
import ui.screens.logger.LoggerConnections
import ui.screens.logger.LoggerDesk
import ui.screens.logger.LoggerViewModel
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.pressuresensors.PressureSensorsViewModel
import ui.screens.drivetrain.SpeedLimitViewModel
import ui.screens.drivetrain.TractionViewModel
import ui.screens.drivetrain.WheelsGearsViewModel
import ui.screens.enginespeed.IdleViewModel
import ui.screens.enginespeed.RevLimitViewModel
import ui.screens.mlhfm.MlhfmViewModel
import ui.screens.fueling.MlhfmWrites
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plsol.PlsolSessionState
import ui.screens.plsol.PlsolViewModel
import ui.screens.simulator.SimulatorViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.torquetiming.pedal.PedalViewModel
import ui.screens.vemodel.VeModelViewModel
import ui.screens.vemodel.VeModelWrites
import ui.screens.wdkugdn.WdkugdnViewModel
import ui.screens.displacement.DisplacementViewModel

/** Marker type for Koin's per-open-car scope (`AppScope -> CarScope`). */
class CarScopeOwner

private fun ScopeDSL.registerCarViewModels() {
    // A written MLHFM waits for its reread with the open car, not with the page that wrote it.
    scoped { (_: CarContext) -> MlhfmWrites() }
    factory { (carContext: CarContext) ->
        MafViewModel(session = get { parametersOf(carContext) }, writes = get { parametersOf(carContext) }, typed = get())
    }
    scoped { (carContext: CarContext) ->
        LambdaTargetViewModel(session = get { parametersOf(carContext) })
    } onClose { it?.close() }
    factory { (carContext: CarContext) ->
        FuelTrimViewModel(session = get { parametersOf(carContext) })
    }
    scoped { (carContext: CarContext) ->
        AxisRescalerViewModel(session = get { parametersOf(carContext) })
    } onClose { it?.close() }
    factory { (carContext: CarContext) ->
        KfmiopViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        KfzwopViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        MlhfmViewModel(session = get { parametersOf(carContext) })
    }
    scoped { PlsolSessionState() }
    factory { (carContext: CarContext) ->
        PlsolViewModel(
            session = get { parametersOf(carContext) },
            sessionState = get()
        )
    }
    scoped { KfvpdksdSessionState() }
    factory { (carContext: CarContext) ->
        KfvpdksdViewModel(session = get { parametersOf(carContext) }, sessionState = get())
    }
    factory { (carContext: CarContext) ->
        KfzwViewModel(session = get { parametersOf(carContext) })
    }
    // Scoped, not a factory: what the tuner typed on Torque & Timing lives as long as the car is open.
    scoped { (carContext: CarContext) ->
        val session = get<CarSession> { parametersOf(carContext) }
        TorqueTimingViewModel(
            session = session,
            kfmiop = KfmiopViewModel(session = session),
            kfzwop = KfzwopViewModel(session = session),
            kfzw = KfzwViewModel(session = session),
            ownsChildren = true,
        )
    } onClose { it?.close() }
    // Scoped like Torque & Timing, whose tab it is.
    scoped { (carContext: CarContext) ->
        PedalViewModel(session = get { parametersOf(carContext) }, projects = get(), logs = get())
    } onClose { it?.close() }
    factory { (carContext: CarContext) ->
        KrkteViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        FuelingViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        DualInjectionViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        Me7ProtectionViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        PressureSensorsViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        RevLimitViewModel(session = get { parametersOf(carContext) }, projects = get())
    }
    factory { (carContext: CarContext) ->
        IdleViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        SpeedLimitViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        WheelsGearsViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        TractionViewModel(session = get { parametersOf(carContext) }, projects = get())
    }
    // What VE Model has written stays with the open car: leaving the page must not offer it again.
    scoped { (_: CarContext) -> VeModelWrites() }
    // Scoped like Torque & Timing: typed cells stay with the open car.
    scoped { (carContext: CarContext) ->
        VeModelViewModel(session = get { parametersOf(carContext) }, writes = get { parametersOf(carContext) })
    } onClose { it?.close() }
    factory { (carContext: CarContext) ->
        WdkugdnViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        DisplacementViewModel(session = get { parametersOf(carContext) })
    }
    scoped { (carContext: CarContext) ->
        LdrpidViewModel(session = get { parametersOf(carContext) }, projects = get())
    } onClose { it?.close() }
    factory { (carContext: CarContext) ->
        PidGainsViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        IntakeTempViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        Med17IntakeTempViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        ConfigurationViewModel(session = get { parametersOf(carContext) })
    }
    factory { (carContext: CarContext) ->
        SimulatorViewModel(session = get { parametersOf(carContext) }, cars = get<AppProjectRepository>().cars)
    }
    factory { (carContext: CarContext) ->
        LogPlotterViewModel(
            session = get { parametersOf(carContext) },
            resolvedScales = get<CarLogLibraryRepository>()::resolvedRevisionHack5120,
        )
    }
    factory { (carContext: CarContext) ->
        LoggerViewModel(
            session = get { parametersOf(carContext) },
            recordingCoordinator = get(),
            desk = get { parametersOf(carContext) },
        )
    }
    scoped { (carContext: CarContext) ->
        LoggerDesk(
            session = get { parametersOf(carContext) },
            sniffer = get(), a2lTools = get(), projects = get(), connections = get(), logLibrary = get(),
        )
    } onClose { it?.close() }
}

/**
 * Pure store-backed Koin DI module for MxT's layered architecture.
 *
 * Binds 100% pure [AppProjectController] / `Store*` repositories with ZERO legacy preference
 * singletons, ZERO `CurrentProject`/`Drafts`/`ProfileManager`, and ZERO `PrefsBridge`.
 * Used by `Main.kt` and all store-backed tests.
 */
fun mxTStoreAppModule(
    controller: AppProjectController,
    uiPreferences: UiPreferencesStore = AppUiPreferences(),
    dispatchers: DispatcherProvider = SwingDispatcherProvider,
    a2lTools: A2lToolsGateway = DefaultA2lToolsGateway(),
    ramSniffer: RamSnifferGateway = DefaultRamSnifferGateway(),
    exporter: CalibrationExportGateway = DefaultCalibrationExportGateway(),
): Module = module {
    single<DispatcherProvider> { dispatchers }
    single<UiPreferencesStore> { uiPreferences }
    single<AppProjectController>(createdAtStart = true) { controller } onClose { it?.close() }
    single<AppProjectRepository> { get<AppProjectController>() }
    single<DraftRepository> {
        val ctrl = get<AppProjectController>()
        StoreDraftRepository(
            ctrl.draftService, ctrl.logStore, binWriteGatewayProvider = { get<BinWriteGateway>() },
            pagesFor = { carId ->
                ctrl.cars.value.firstOrNull { it.id == carId }
                    ?.let { EcuModules.forPlatform(it.family).workflow.settingsPages }.orEmpty()
            },
        )
    }
    single<CarLogLibraryRepository> {
        StoreCarLogLibraryRepository(
            controller = get<AppProjectController>(),
            dispatchers = get(),
            calibrationState = { get<StoreCalibrationRepository>().state },
        )
    } onClose {
        (it as? StoreCarLogLibraryRepository)?.close()
    }
    single { LoggerConnections() }
    single<RecordingCoordinator> {
        RecordingCoordinator(projects = get(), logs = get(), dispatchers = get())
    } onClose { it?.close() }
    single<A2lToolsGateway> { a2lTools }
    single<RamSnifferGateway> { ramSniffer }
    single<CalibrationExportGateway> { exporter }
    single<BinWriteGateway> {
        createStoreBinWriteGateway(
            draftService = get<AppProjectController>().draftService,
            activeCar = { controller.openCar.value },
            activeCarDirectory = { controller.openCar.value?.id?.let(controller::carDir) },
            knownDefinitionsProvider = {
                val st = get<StoreCalibrationRepository>().state.value
                st.definitionsInBin + st.excludedDefinitions
            },
            isReadingFirstDraft = { draft ->
                val state = get<StoreCalibrationRepository>().state.value
                state.firstDraftWrite?.draft == draft && state.mapSource != state.binFile
            },
            axisFamilies = { get<StoreCalibrationRepository>().state.value.axisFamilies },
        )
    }
    single {
        StoreCalibrationRepository(
            controller = get<AppProjectController>(),
            binWriteGateway = get(),
            dispatchers = get(),
        )
    } onClose { it?.close() }
    single<CalibrationRepository> { get<StoreCalibrationRepository>() }
    single<CarSettingsRepository> {
        StoreCarSettingsRepository(get<AppProjectController>(), calibrationState = get<CalibrationRepository>().state)
    } onClose {
        (it as? StoreCarSettingsRepository)?.close()
    }
    single<ProjectWorkspaceRepository> {
        StoreProjectWorkspaceRepository(
            controller = get<AppProjectController>(),
            calibration = get<StoreCalibrationRepository>(),
            drafts = get(),
            uiPrefs = get(),
            dispatchers = get(),
        )
    } onClose { (it as? StoreProjectWorkspaceRepository)?.close() }
    single<SimulationGateway> { PlantSimulationGateway() }
    single<LogPlotterRepository> {
        StoreLogPlotterRepository(project = get(), logLibrary = get())
    } onClose { (it as? StoreLogPlotterRepository)?.close() }
    single<LoggerGateway> { StoreLoggerGateway(project = get(), logLibrary = get()) }

    single { CarFlowHistory() }

    scope<CarScopeOwner> {
        scoped<CalibrationRepository> { (carContext: CarContext) ->
            val rootCal = getKoin().get<CalibrationRepository>()
            val carId = carContext.carId
            if (rootCal is StoreCalibrationRepository && carId != null) {
                PinnedCalibrationRepositoryView(rootCal, get(), carId)
            } else {
                rootCal
            }
        } onClose { (it as? PinnedCalibrationRepositoryView)?.close() }
        scoped<CarSettingsRepository> { (carContext: CarContext) ->
            val rootSettings = getKoin().get<CarSettingsRepository>()
            val carId = carContext.carId
            if (rootSettings is StoreCarSettingsRepository && carId != null) {
                StoreCarSettingsRepository(
                    get<AppProjectController>(),
                    pinnedCarId = carId,
                    calibrationState = get<CalibrationRepository> { parametersOf(carContext) }.state,
                )
            } else {
                rootSettings
            }
        } onClose { (it as? StoreCarSettingsRepository)?.takeIf { r -> r.isCarPinned }?.close() }
        scoped<ProjectWorkspaceRepository> { (carContext: CarContext) ->
            val rootWorkspace = getKoin().get<ProjectWorkspaceRepository>()
            val carId = carContext.carId
            if (rootWorkspace is StoreProjectWorkspaceRepository && carId != null) {
                StoreProjectWorkspaceRepository(
                    controller = get<AppProjectController>(),
                    calibration = get { parametersOf(carContext) },
                    drafts = get(),
                    uiPrefs = get(),
                    pinnedCarId = carId,
                    dispatchers = get(),
                )
            } else {
                rootWorkspace
            }
        } onClose { (it as? StoreProjectWorkspaceRepository)?.takeIf { r -> r.isCarPinned }?.close() }
        scoped<BinWriteGateway> { (carContext: CarContext) ->
            val rootWriter = getKoin().get<BinWriteGateway>()
            val carId = carContext.carId
            if (rootWriter is FileBinWriteGateway && carId != null) {
                PinnedBinWriteGateway(rootWriter, get(), carId)
            } else {
                rootWriter
            }
        } onClose { (it as? PinnedBinWriteGateway)?.close() }
        scoped<SharedAxisWorkspace> { (carContext: CarContext) ->
            CarSharedAxisWorkspace(
                calibration = get { parametersOf(carContext) },
                binWriteGateway = get { parametersOf(carContext) },
                platform = carContext.family,
            )
        } onClose { (it as? CarSharedAxisWorkspace)?.close() }
        scoped<LogSessionRepository> { (carContext: CarContext) ->
            val workspace = get<ProjectWorkspaceRepository> { parametersOf(carContext) }
            carLogReader(get(), workspace)
        } onClose { (it as? ParserLogSessionRepository)?.close() }
        scoped { (carContext: CarContext) ->
            CarSession(
                context = carContext,
                calibration = get { parametersOf(carContext) },
                binWriter = get { parametersOf(carContext) },
                settings = get { parametersOf(carContext) },
                logs = get { parametersOf(carContext) },
                sharedAxes = get { parametersOf(carContext) },
                workspace = get { parametersOf(carContext) },
                simulator = get(),
                plotter = get(),
                loggerGateway = get(),
                exporter = get(),
                dispatchers = get()
            )
        }
        // What was typed on the MAF page and written, for its page and its status dot.
        scoped { MafTypedCells() }
        scoped { CarCheckService(get(), get(), get()) }
        scoped {
            val session = get<CarSession>()
            val library = get<CarLogLibraryRepository>()
            val reader = carLogReader(session.dispatchers, session.workspace)
            val projects = get<AppProjectRepository>()
            val drafts = get<DraftRepository>()
            val service = CarFlowService(
                session = session,
                projects = projects,
                drafts = drafts,
                logLibrary = library,
                mafTyped = get(),
                carCheck = get(),
                logSelection = FlowLogSelection { car, key ->
                    val tool = LogTool.entries.firstOrNull { it.key == key }
                    val selection = tool?.let {
                        val draftCar = DraftCar(car.id, projects.carDir(car.id))
                        val draftChanged = it == LogTool.MAF &&
                            draftChangesFkkvs(drafts, draftCar, session.calibration.state.value.definitionsInBin)
                        resolveToolLogs(car, it, library, draftFuelDiffers = draftChanged)
                    }
                    FlowLogs(
                        logs = selection?.logs.orEmpty().map { FlowLog(it.id, it.revision, it.file) },
                        referenceRevision = selection?.referenceRevision,
                        sameFuelRevisions = selection?.sameFuelRevisions.orEmpty(),
                        pending = selection != null &&
                            (selection.readingFiles || selection.pendingRevisions > 0 || selection.pidOptimizerPending),
                        availableRevisions = selection?.available.orEmpty().filterValues { it.isNotEmpty() }.keys,
                        matchingCorrectionParent = selection?.matchingCorrectionParent,
                        pidOptimizerBlocked = selection?.pidOptimizerBlock != null,
                        customised = selection?.customised == true,
                    )
                },
                scanLogs = RememberingLogReader(reader, session.workspace),
            )
            session.scope.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { reader.close() }
            service
        }
        registerCarViewModels()
    }
}

private fun carLogReader(dispatchers: DispatcherProvider, workspace: ProjectWorkspaceRepository) =
    ParserLogSessionRepository(
        dispatchers = dispatchers,
        headersProvider = {
            val ws = workspace.state.value
            LogHeaderConfig(me7 = ws.logHeaders, med17 = ws.med17LogHeaders)
        },
        revisionHack5120 = workspace::hack5120Of,
    )

/** The app's [UiPreferencesStore] (last-used folders), for screens that remember one. */
@androidx.compose.runtime.Composable
fun rememberUiPreferences(): UiPreferencesStore {
    val koin = LocalMxTKoin.current
    return androidx.compose.runtime.remember(koin) { koin.get() }
}
