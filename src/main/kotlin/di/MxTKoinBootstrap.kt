package di

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import data.project.CarContext
import domain.port.A2lToolsGateway
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
import domain.port.CalibrationRepository
import domain.port.CarLogLibraryRepository
import domain.port.DispatcherProvider
import domain.port.DraftRepository
import domain.port.ProjectWorkspaceRepository
import domain.port.RamSnifferGateway
import domain.port.RecordingCoordinator
import domain.session.CarSession
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import org.koin.core.scope.ScopeCallback
import org.koin.dsl.koinApplication
import ui.navigation.LocalCarContext
import ui.navigation.currentCarContext
import ui.screens.pressuresensors.PressureSensorsViewModel
import ui.screens.drivetrain.SpeedLimitViewModel
import ui.screens.drivetrain.TractionViewModel
import ui.screens.drivetrain.WheelsGearsViewModel
import ui.screens.enginespeed.IdleViewModel
import ui.screens.enginespeed.RevLimitViewModel
import ui.screens.axisrescaler.AxisRescalerViewModel
import ui.screens.closedloop.ClosedLoopViewModel
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueling.FuelingViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.intaketemp.IntakeTempViewModel
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.lambdatarget.LambdaTargetViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.ldrpid.PidGainsViewModel
import ui.screens.logger.LoggerViewModel
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.mlhfm.MlhfmViewModel
import ui.screens.openloop.OpenLoopViewModel
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plsol.PlsolViewModel
import ui.screens.range.RangeViewModel
import ui.screens.signalchain.SignalChainViewModel
import ui.screens.simulator.SimulatorViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.vemodel.VeModelViewModel
import ui.screens.wdkugdn.WdkugdnViewModel
import ui.screens.displacement.DisplacementViewModel
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated Koin container factory + Compose scope bridge.
 *
 * Avoids Koin's global static `GlobalContext` so parallel tests can construct completely
 * isolated DI graphs with in-memory fake modules without cross-test contamination.
 */
object MxTKoin {

    private val scopeCounter = AtomicLong(0L)

    /** Create an isolated [KoinApplication] from the supplied Koin [modules]. */
    fun createApplication(
        modules: List<Module>,
        allowOverride: Boolean = true
    ): KoinApplication = koinApplication {
        allowOverride(allowOverride)
        modules(modules)
    }

    /** Create and wire a Koin [CarScopeOwner] scope whose [CarSession] closes with the scope. */
    fun openCarScope(koin: Koin, carContext: CarContext, keyPrefix: String = "car"): Pair<Scope, CarSession> {
        val scopeId = "$keyPrefix-${scopeCounter.incrementAndGet()}"
        val scope = koin.createScope<CarScopeOwner>(scopeId)
        val session = scope.get<CarSession> { parametersOf(carContext) }
        scope.registerCallback(object : ScopeCallback {
            override fun onScopeClose(scope: Scope) {
                session.close()
                (session.logs as? Closeable)?.close()
                (session.sharedAxes as? Closeable)?.close()
                (session.binWriter as? data.repository.PinnedBinWriteGateway)?.close()
                (session.calibration as? data.repository.PinnedCalibrationRepositoryView)?.close()
                (session.settings as? data.repository.StoreCarSettingsRepository)?.takeIf { it.isCarPinned }?.close()
                (session.workspace as? data.repository.StoreProjectWorkspaceRepository)?.takeIf { it.isCarPinned }?.close()
            }
        })
        return scope to session
    }
}

/** Provides the active [Koin] container down the Compose tree; fails fast if unprovided. */
val LocalMxTKoin = compositionLocalOf<Koin> {
    error("LocalMxTKoin not provided — wrap composition in MxTApp or TestCarFixture.ProvideKoin")
}

/** Provides the active car's Koin [Scope] when inside an open car, or `null` outside. */
val LocalCarScope = compositionLocalOf<Scope?> { null }

/** Provides the active car's [CarSession] when inside an open car, or `null` outside. */
val LocalCarSession = compositionLocalOf<CarSession?> { null }

/**
 * Opens a Koin [CarScopeOwner] scope bound to [scopeKey], provides [LocalCarScope],
 * [LocalCarSession], and [LocalCarContext], and tears down the scope (cancelling all child
 * coroutines and log parsers) when [scopeKey] changes or leaves composition.
 */
@Composable
fun ProvideCarScope(
    carContext: CarContext,
    scopeKey: String,
    content: @Composable () -> Unit
) {
    val koin = LocalMxTKoin.current
    val latestCarContext by rememberUpdatedState(carContext)
    var active by remember(koin, scopeKey) { mutableStateOf<Pair<Scope, CarSession>?>(null) }
    DisposableEffect(koin, scopeKey) {
        val opened = MxTKoin.openCarScope(koin, latestCarContext, keyPrefix = scopeKey)
        active = opened
        onDispose {
            if (active === opened) active = null
            if (!opened.first.closed) opened.first.close()
        }
    }
    val (carScope, carSession) = active ?: return
    CompositionLocalProvider(
        LocalCarScope provides carScope,
        LocalCarSession provides carSession,
        LocalCarContext provides carContext,
        content = content
    )
}

/**
 * Generic helper resolving a car-scoped [Closeable] ViewModel from the active Koin
 * [CarScopeOwner] scope (when inside `MxTApp`) or opening a self-disposing standalone Koin
 * car scope for isolated screen tests.
 */
@Composable
internal inline fun <reified VM : Closeable> rememberCarScopedViewModel(
    standalonePrefix: String,
    /** False for a `scoped` ViewModel, which the car scope closes. */
    closeOnDispose: Boolean = true,
): VM {
    val koin = LocalMxTKoin.current
    val activeScope = LocalCarScope.current
    val carContext = currentCarContext()
    val ownedScope = remember(koin, activeScope, carContext.carId, carContext.family, carContext.hack5120, carContext.module) {
        if (activeScope != null) null
        else MxTKoin.openCarScope(koin, carContext, keyPrefix = standalonePrefix).first
    }
    val effectiveScope = activeScope ?: ownedScope!!
    val viewModel = remember(effectiveScope) {
        effectiveScope.get<VM> { parametersOf(carContext) }
    }
    DisposableEffect(viewModel, ownedScope) {
        onDispose {
            if (closeOnDispose) viewModel.close()
            if (ownedScope != null && !ownedScope.closed) ownedScope.close()
        }
    }
    return viewModel
}

@Composable
fun rememberClosedLoopViewModel(): ClosedLoopViewModel =
    rememberCarScopedViewModel("standalone-cl")

@Composable
fun rememberOpenLoopViewModel(): OpenLoopViewModel =
    rememberCarScopedViewModel("standalone-ol")

@Composable
fun rememberLambdaTargetViewModel(): LambdaTargetViewModel =
    rememberCarScopedViewModel("standalone-lambda-target", closeOnDispose = false)

@Composable
fun rememberFuelTrimViewModel(): FuelTrimViewModel =
    rememberCarScopedViewModel("standalone-ft")

@Composable
fun rememberRangeViewModel(): RangeViewModel =
    rememberCarScopedViewModel("standalone-range")

@Composable
fun rememberAxisRescalerViewModel(): AxisRescalerViewModel =
    rememberCarScopedViewModel("standalone-axisrescaler", closeOnDispose = false)

@Composable
fun rememberKfmiopViewModel(): KfmiopViewModel =
    rememberCarScopedViewModel("standalone-kfmiop")

@Composable
fun rememberKfzwopViewModel(): KfzwopViewModel =
    rememberCarScopedViewModel("standalone-kfzwop")

@Composable
fun rememberMlhfmViewModel(): MlhfmViewModel =
    rememberCarScopedViewModel("standalone-mlhfm")

@Composable
fun rememberPlsolViewModel(): PlsolViewModel =
    rememberCarScopedViewModel("standalone-plsol")

@Composable
internal fun rememberPressureSensorsViewModel(): PressureSensorsViewModel =
    rememberCarScopedViewModel("standalone-pressure-sensors")

@Composable
internal fun rememberRevLimitViewModel(): RevLimitViewModel =
    rememberCarScopedViewModel("standalone-rev-limit")

@Composable
internal fun rememberIdleViewModel(): IdleViewModel =
    rememberCarScopedViewModel("standalone-idle")

@Composable
internal fun rememberSpeedLimitViewModel(): SpeedLimitViewModel =
    rememberCarScopedViewModel("standalone-speed-limit")

@Composable
internal fun rememberWheelsGearsViewModel(): WheelsGearsViewModel =
    rememberCarScopedViewModel("standalone-wheels-gears")

@Composable
internal fun rememberTractionViewModel(): TractionViewModel =
    rememberCarScopedViewModel("standalone-traction")

@Composable
fun rememberKfvpdksdViewModel(): KfvpdksdViewModel =
    rememberCarScopedViewModel("standalone-kfvpdksd")

@Composable
fun rememberKfzwViewModel(): KfzwViewModel =
    rememberCarScopedViewModel("standalone-kfzw")

@Composable
fun rememberTorqueTimingViewModel(): TorqueTimingViewModel =
    rememberCarScopedViewModel("standalone-torquetiming", closeOnDispose = false)

@Composable
fun rememberKrkteViewModel(): KrkteViewModel =
    rememberCarScopedViewModel("standalone-krkte")

@Composable
fun rememberFuelingViewModel(): FuelingViewModel =
    rememberCarScopedViewModel("standalone-fueling")

@Composable
fun rememberDualInjectionViewModel(): DualInjectionViewModel =
    rememberCarScopedViewModel("standalone-dualinj")

@Composable
fun rememberMe7ProtectionViewModel(): Me7ProtectionViewModel =
    rememberCarScopedViewModel("standalone-me7prot")

@Composable
fun rememberVeModelViewModel(): VeModelViewModel =
    rememberCarScopedViewModel("standalone-vemodel", closeOnDispose = false)

@Composable
fun rememberWdkugdnViewModel(): WdkugdnViewModel =
    rememberCarScopedViewModel("standalone-wdkugdn")

@Composable
internal fun rememberDisplacementViewModel(): DisplacementViewModel =
    rememberCarScopedViewModel("standalone-displacement")

@Composable
fun rememberLdrpidViewModel(): LdrpidViewModel =
    rememberCarScopedViewModel("standalone-ldrpid", closeOnDispose = false)

@Composable
fun rememberPidGainsViewModel(): PidGainsViewModel =
    rememberCarScopedViewModel("standalone-ldrpid-pid")

@Composable
fun rememberIntakeTempViewModel(): IntakeTempViewModel =
    rememberCarScopedViewModel("standalone-iat")

@Composable
fun rememberConfigurationViewModel(): ConfigurationViewModel =
    rememberCarScopedViewModel("standalone-config")

@Composable
fun rememberSimulatorViewModel(): SimulatorViewModel =
    rememberCarScopedViewModel("standalone-sim")

@Composable
fun rememberSignalChainViewModel(): SignalChainViewModel =
    rememberCarScopedViewModel("standalone-chain")

@Composable
fun rememberLogPlotterViewModel(): LogPlotterViewModel =
    rememberCarScopedViewModel("standalone-plotter")

@Composable
fun rememberLoggerViewModel(): LoggerViewModel =
    rememberCarScopedViewModel("standalone-logger")

@Composable
fun rememberProjectWorkspace(): ProjectWorkspaceRepository {
    LocalCarSession.current?.workspace?.let { return it }
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberCalibrationRepository(): CalibrationRepository {
    LocalCarSession.current?.calibration?.let { return it }
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberBinWriteGateway(): BinWriteGateway {
    LocalCarSession.current?.binWriter?.let { return it }
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberAppProjectRepository(): AppProjectRepository {
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberDraftRepository(): DraftRepository {
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberDispatcherProvider(): DispatcherProvider {
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberCarLogLibrary(): CarLogLibraryRepository {
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberRecordingCoordinator(): RecordingCoordinator {
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberA2lToolsGateway(): A2lToolsGateway {
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}

@Composable
fun rememberRamSnifferGateway(): RamSnifferGateway {
    val koin = LocalMxTKoin.current
    return remember(koin) { koin.get() }
}
