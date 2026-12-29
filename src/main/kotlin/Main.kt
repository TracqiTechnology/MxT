import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import data.diagnostics.DiagnosticCollector
import data.model.EcuPlatform
import data.parser.bin.EquationEvaluator
import data.preferences.AppUiPreferences
import data.preferences.UiPreferencesStore
import data.project.Car
import data.project.ProjectStore
import data.repository.AppProjectController
import di.LocalMxTKoin
import di.MxTKoin
import di.SwingDispatcherProvider
import di.mxTStoreAppModule
import domain.port.AppProjectRepository
import domain.port.CalibrationRepository
import domain.port.DispatcherProvider
import domain.port.LoggerGateway
import domain.port.ProjectWorkspaceRepository
import domain.port.RecordingCoordinator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import ui.components.AwtFileChooser
import ui.components.DefinitionMenuFeedback
import ui.components.EulaDialog
import ui.components.LocalDefinitionMenuFeedback
import ui.components.LocalFileChooser
import ui.components.WindowSizing
import ui.navigation.MxTApp
import ui.theme.MxTTheme
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.UIManager
import kotlin.math.abs
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // Headless MCP / CLI entrypoints — exit before any AWT/Swing/Compose/Skiko initialization
    if (args.any { it == "--mcp" }) {
        System.setProperty("java.awt.headless", "true")
        val storeArg = args.firstOrNull { it.startsWith("--store=") }?.substringAfter("=")
        val storeDir = if (!storeArg.isNullOrBlank()) File(storeArg) else ProjectStore.appDataDir()
        agent.MxTMcpServer.runProcessStdio(agent.MxTAgentEngine(storeDir))
        exitProcess(0)
    }
    if (args.any { it == "--cli" }) {
        System.setProperty("java.awt.headless", "true")
        val remaining = args.filterNot { it == "--cli" }.toTypedArray()
        cli.main(remaining)
        exitProcess(0)
    }

    val smokeTest = args.any { it == "--smoke-test" }
    val smokeOut = args.firstOrNull { it.startsWith("--smoke-out=") }?.substringAfter("=")

    Locale.setDefault(Locale.ENGLISH)
    System.setProperty("apple.awt.application.appearance", "NSAppearanceNameDarkAqua")
    if (System.getProperty("os.name", "").lowercase().contains("win")) {
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
    }

    // Boot the pure store-backed project controller + Koin application container.
    val store = ProjectStore.atDefaultLocation()
    val controller = AppProjectController(store, dispatchers = SwingDispatcherProvider)
    val uiPrefs: UiPreferencesStore = AppUiPreferences()
    controller.startup()

    val koinApp = MxTKoin.createApplication(
        modules = listOf(mxTStoreAppModule(controller = controller, uiPreferences = uiPrefs))
    )
    val appKoin = koinApp.koin

    if (smokeTest) {
        val summary = runPackagedSmokeCheck(loggerGateway = appKoin.get())
        koinApp.close()
        if (!smokeOut.isNullOrBlank()) {
            File(smokeOut).apply { parentFile?.mkdirs(); writeText(summary + "\n") }
        }
        println(summary)
        exitProcess(0)
    }

    val projectRepo: AppProjectRepository = appKoin.get()
    val workspaceRepo: ProjectWorkspaceRepository = appKoin.get()
    val calibrationRepo: CalibrationRepository = appKoin.get()
    val recordingCoordinator: RecordingCoordinator = appKoin.get()

    val shutdown = AppShutdownCoordinator(
        dispatchers = SwingDispatcherProvider,
        flushOnExit = { projectRepo.flushOnExit() },
        closeKoin = { koinApp.close() },
    )

    try {
        application(exitProcessOnExit = false) {
            fun closeAndExit() = shutdown.requestUiExit { exitApplication() }

        @Suppress("DEPRECATION")
        val appIcon = painterResource("icons/icon.png")
        var eulaAccepted by remember { mutableStateOf(uiPrefs.eulaAccepted) }

        if (!eulaAccepted) {
            val eulaSize = remember { WindowSizing.initialSize(800, 700) }
            Window(
                onCloseRequest = { closeAndExit() },
                title = "TracQi MxT — License Agreement",
                icon = appIcon,
                state = rememberWindowState(
                    size = eulaSize,
                    position = WindowPosition.Aligned(Alignment.Center),
                ),
            ) {
                MxTTheme {
                    EulaDialog(
                        onAccept = {
                            uiPrefs.eulaAccepted = true
                            eulaAccepted = true
                        },
                        onDecline = { closeAndExit() },
                    )
                }
            }
            return@application
        }

        val wsState by workspaceRepo.state.collectAsState()
        val binFile = wsState.binFile
        val xdfFile = wsState.xdfFile
        val kpFile = wsState.kpFile
        val csvFile = wsState.csvFile
        val customer by projectRepo.openCustomer.collectAsState()
        val car by projectRepo.openCar.collectAsState()
        val carOpen = car != null

        val title = remember(binFile, xdfFile, kpFile, csvFile, customer, car) {
            val open = car
            if (open == null) {
                "TracQi MxT"
            } else {
                val kpSuffix = if (kpFile.exists()) " | WinOLS KP - ${kpFile.name}" else ""
                val csvSuffix = if (csvFile.exists()) " | WinOLS CSV - ${csvFile.name}" else ""
                "TracQi MxT \u2014 ${customer?.name.orEmpty()} \u00B7 ${open.name} (${open.family.shortName})" +
                    " - ${binFile.name} | XDF File - ${xdfFile.name}$kpSuffix$csvSuffix"
            }
        }

        val mainSize = remember { WindowSizing.initialSize(1480, 1080) }
        Window(
            onCloseRequest = {
                // A recording is stopped and saved first, every logger disconnects off-EDT,
                // then store flush + Koin teardown run off-EDT before exitApplication().
                recordingCoordinator.request(RecordingCoordinator.Reason.QUIT) {
                    closeAndExit()
                }
            },
            title = title,
            icon = appIcon,
            state = rememberWindowState(
                size = mainSize,
                position = WindowPosition.Aligned(Alignment.Center),
            )
        ) {
            val windowChooser = remember(window) { AwtFileChooser { window } }
            val definitionMenuFeedback = remember(car?.id) { DefinitionMenuFeedback() }
            val definitionMenu = remember(workspaceRepo, definitionMenuFeedback) {
                DefinitionMenuActions(workspaceRepo, definitionMenuFeedback)
            }
            MenuBar {
                Menu("File") {
                    Item("Open Bin...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Open Bin File", "bin", workspaceRepo.lastBinDirectory())
                        if (file != null) {
                            definitionMenu.openBin(file)
                        }
                    }
                }
                Menu("XDF") {
                    Item("Select XDF...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Select XDF File", "xdf", workspaceRepo.lastXdfDirectory())
                        if (file != null) {
                            definitionMenu.selectXdf(file)
                        }
                    }
                }
                Menu("WinOLS") {
                    Item("Open KP File...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Open WinOLS KP File", "kp", workspaceRepo.lastKpDirectory())
                        if (file != null) {
                            definitionMenu.openKp(file)
                        }
                    }
                    Item("Clear KP File", enabled = definitionMenu.canClearKp(car)) {
                        definitionMenu.clearKp()
                    }
                    Item("Open WinOLS CSV Export...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Open WinOLS CSV Export", "csv", workspaceRepo.lastCsvDirectory())
                        if (file != null) {
                            definitionMenu.openCsv(file)
                        }
                    }
                    Item("Clear CSV Export", enabled = definitionMenu.canClearCsv(car)) {
                        definitionMenu.clearCsv()
                    }
                }
                Menu("Profiles") {
                    Item("Load Profile...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Load Profile", "mxtprofile.json", "")
                        if (file != null) {
                            definitionMenu.loadProfile(file)
                        }
                    }
                    Item("Save Profile...", enabled = definitionMenu.canSaveProfile(car)) {
                        javax.swing.SwingUtilities.invokeLater {
                            val name = javax.swing.JOptionPane.showInputDialog(
                                window,
                                "Profile name:",
                                "Save Profile",
                                javax.swing.JOptionPane.PLAIN_MESSAGE
                            )
                            if (name != null && name.isNotBlank()) {
                                val safeName = name.replace(Regex("[^a-zA-Z0-9_ -]"), "").trim().trimEnd('.').ifBlank { "profile" }
                                val target = windowChooser.save("Save Profile", "$safeName.mxtprofile.json")
                                if (target != null) {
                                    definitionMenu.saveProfile(name, target)
                                }
                            }
                        }
                    }
                }
                Menu("Preferences") {
                    Item("Reset Preferences") {
                        projectRepo.resetActiveWorkspace()
                        uiPrefs.clearLastDirectories()
                    }
                }
                Menu("Help") {
                    Item("Report Issue...") {
                        val calState = calibrationRepo.state.value
                        val wsNow = workspaceRepo.state.value
                        val diagnostics = DiagnosticCollector.collect(
                            platform = projectRepo.openEcuFamily.value,
                            binFile = wsNow.binFile,
                            xdfFile = wsNow.xdfFile,
                            mapCount = DiagnosticCollector.countMaps(calState.xdfDefinitions, calState.tableDefinitions),
                            profileName = projectRepo.openCar.value?.profileName ?: wsNow.defaultProfiles.firstOrNull()?.name,
                        )
                        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
                        clipboard.setContents(StringSelection(diagnostics), null)
                        if (Desktop.isDesktopSupported()) {
                            Desktop.getDesktop().browse(
                                URI("https://github.com/TracqiTechnology/MxT/issues/new?template=bug_report.yml")
                            )
                        }
                    }
                }
            }

            MxTTheme {
                CompositionLocalProvider(
                    LocalMxTKoin provides appKoin,
                    LocalFileChooser provides windowChooser,
                    LocalDefinitionMenuFeedback provides definitionMenuFeedback,
                ) {
                    MxTApp()
                }
            }
        }
        }
    } finally {
        // Compose windows and CarScope DisposableEffects are now fully disposed; flush store and close
        // Koin off the Swing EDT before terminating the JVM.
        shutdown.completeOffMainBlocking()
    }
    exitProcess(0)
}

/**
 * Coordinates two-phase desktop shutdown without blocking the Swing EDT or closing Koin while
 * Compose windows remain live:
 * 1. [requestUiExit] deduplicates quit triggers and asks Compose to exit while Koin is still open
 *    so all `DisposableEffect`s and `CarScope`s tear down cleanly on EDT.
 * 2. [completeOffMain] / [completeOffMainBlocking] runs after `application(exitProcessOnExit = false)`
 *    returns, flushing `ProjectStore` and closing Koin on [DispatcherProvider.io].
 */
internal class AppShutdownCoordinator(
    private val dispatchers: DispatcherProvider,
    private val flushOnExit: () -> Unit,
    private val closeKoin: () -> Unit,
) {
    private val uiExitRequested = AtomicBoolean(false)
    private val teardownCompleted = AtomicBoolean(false)

    fun requestUiExit(exitApplication: () -> Unit) {
        if (!uiExitRequested.compareAndSet(false, true)) return
        exitApplication()
    }

    suspend fun completeOffMain() {
        if (!teardownCompleted.compareAndSet(false, true)) return
        withContext(dispatchers.io) {
            runCatching { flushOnExit() }
            runCatching { closeKoin() }
        }
    }

    fun completeOffMainBlocking() {
        runBlocking { completeOffMain() }
    }
}

internal class DefinitionMenuActions(
    private val workspace: ProjectWorkspaceRepository,
    private val feedback: DefinitionMenuFeedback,
) {
    fun selectXdf(file: File) = choose("use ${file.name}") { workspace.selectXdfFile(file) }
    fun openKp(file: File) = choose("attach ${file.name}") { workspace.selectKpFile(file) }
    fun openCsv(file: File) = choose("attach ${file.name}") { workspace.selectCsvFile(file) }
    fun clearKp() = choose("clear the KP") { workspace.clearKpFile() }
    fun clearCsv() = choose("clear the CSV") { workspace.clearCsvFile() }

    fun openBin(file: File) = choose("open ${file.name}") {
        // Read first: the car would keep the path of a file that cannot be read.
        file.inputStream().use { it.read() }
        workspace.selectBinFile(file)
    }

    fun loadProfile(file: File) = report("Failed to load profile") {
        val profile = workspace.loadProfileFromFile(file).getOrThrow()
        val car = workspace.state.value
        val otherFamily = EcuPlatform.entries.any { it.name == profile.ecuPlatform && it != car.openCarFamily }
        // Another family's profile is refused, and nothing of it is kept.
        if (otherFamily) return@report workspace.applyProfileToCar(profile)
        val earlier = car.userProfiles.firstOrNull { it.name.trim() == profile.name.trim() }
        // Written before the car changes: a list that cannot be written leaves the car as it was. An earlier
        // profile of the name is written as it is, and replaced only after the car's write. After a failed
        // write there may be no room to put it back.
        workspace.addUserProfile(earlier ?: profile)
        val refusal = workspace.applyProfileToCar(profile)
        if (refusal == null && earlier != null) workspace.addUserProfile(profile)
        refusal
    }

    fun canSaveProfile(car: Car?): Boolean = car != null

    fun saveProfile(name: String, target: File) {
        // The name is asked first, and the car can be closed meanwhile.
        if (!workspace.state.value.hasOpenCar) return
        report("Failed to save profile") {
            workspace.saveProfileToFile(workspace.exportCurrentProfile(name), target).getOrThrow()
            null
        }
    }

    fun canClearKp(car: Car?): Boolean {
        val definitions = car?.definitions ?: return false
        return definitions.kp == null || definitions.copy(kp = null).normalized().hasDefinitionSource
    }

    fun canClearCsv(car: Car?): Boolean {
        val definitions = car?.definitions ?: return false
        return definitions.winOlsCsv == null || definitions.copy(winOlsCsv = null).normalized().hasDefinitionSource
    }

    private inline fun choose(what: String, action: () -> Unit) = report("Could not $what") {
        action()
        null
    }

    /** Reports what [action] refused with, or why it failed after [failed]; null clears an older reason. */
    private inline fun report(failed: String, action: () -> String?) {
        val outcome = try {
            action()
        } catch (e: Exception) {
            "$failed: ${e.message ?: e.javaClass.simpleName}"
        }
        feedback.report(outcome)
    }
}

private fun openWithExtension(
    chooser: AwtFileChooser,
    title: String,
    extension: String,
    initialDir: String,
): File? = chooser.open(
    title = title,
    filter = { name -> name.endsWith(".$extension", ignoreCase = true) },
    initialDirectory = initialDir.takeIf { it.isNotEmpty() }?.let(::File),
)

/**
 * Verifies the packaged runtime end-to-end without opening a GUI window: bundled JRE modules,
 * GraalVM Truffle JS `--add-opens`, ProjectStore appDataDir resolution, WindowSizing, serial
 * library availability, and Windows wildcard filter inference.
 */
internal fun runPackagedSmokeCheck(loggerGateway: LoggerGateway): String {
    val jsResult = EquationEvaluator.evaluate(16.0, "Math.sqrt(X) * 2.5")
    check(abs(jsResult - 10.0) < 1e-9) { "GraalJS smoke check failed: expected 10.0, got $jsResult" }
    val size = WindowSizing.initialSize(1480, 1080)
    check(size.width.value >= 320f && size.height.value >= 240f) { "WindowSizing smoke check failed: $size" }
    check(loggerGateway.isSerialLibraryAvailable()) { "jSerialComm library unavailable in packaged runtime" }
    val jnaPtr = com.sun.jna.Native.malloc(16L)
    check(jnaPtr != 0L) { "JNA native dispatch library failed to initialize in packaged runtime" }
    com.sun.jna.Native.free(jnaPtr)
    val pcanEnv = loggerGateway.inspectPcanEnvironment()
    val mask = AwtFileChooser.inferWindowsWildcardFilter { it.endsWith(".bin", ignoreCase = true) }
    check(mask == "*.bin") { "Windows filter mask smoke check failed: $mask" }
    val appData = ProjectStore.appDataDir()
    return "MXT_SMOKE_TEST_OK os=${System.getProperty("os.name")} jna=${com.sun.jna.Native.VERSION} pcanDriver=${pcanEnv.driverLoaded} appData=${appData.absolutePath} window=${size.width.value.toInt()}x${size.height.value.toInt()}"
}
