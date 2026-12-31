@file:OptIn(ExperimentalComposeUiApi::class)

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import data.contract.Me7LogFileContract
import data.logger.MockLoggerProcess
import data.model.EcuPlatform
import data.parser.xdf.SharedAxisQuery
import data.preferences.InMemoryUiPreferencesStore
import data.profile.ConfigurationProfile
import data.profile.PrimaryFuelingConfig
import data.profile.ProfileCatalog
import data.project.Car
import data.project.CarDefinitions
import data.project.CarHardware
import data.project.CarSetup
import data.project.ProjectMigration
import data.project.ProjectStore
import data.project.draft.DraftCar
import data.repository.AppProjectController
import data.repository.CarSharedAxisWorkspace
import di.CarScopeOwner
import di.LocalMxTKoin
import di.MxTKoin
import di.mxTStoreAppModule
import domain.math.CellEdits
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CarLogLibraryRepository
import domain.port.CarSettingsRepository
import domain.port.DraftRepository
import domain.port.ProjectWorkspaceRepository
import domain.port.RecordingCoordinator
import domain.port.SharedAxisWorkspace
import ecu.api.CalibrationStrategy
import domain.model.me7.MapSensorWizard
import domain.model.me7.mapSensorPointsForRange
import domain.model.me7.withMapSensorRange
import domain.model.mlhfm.HousingScaling
import domain.model.mlhfm.MlhfmCurve
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.EncodedImageFormat
import org.koin.core.KoinApplication
import org.koin.dsl.module
import ui.components.MultiPaneTraceCountKey
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.components.EulaDialog
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.components.MapPickerDialog
import ui.components.OriginalAndCalculated
import ui.components.SharedAxisConfirmationText
import ui.components.WriteStatusLine
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.NavRailItem
import ui.components.tq.NavRailSubItem
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.ScreenGround
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqChip
import ui.components.tq.TqEmptyState
import ui.components.tq.TqNavDefaults
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSearchField
import ui.components.tq.TqSegmented
import ui.components.tq.TqSwitch
import ui.components.tq.TqTab
import ui.components.tq.TqTabStrip
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.CarSection
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.navigation.ToolsTab
import ui.screens.draft.FinishDraftDialog
import ui.theme.MxTTheme
import ui.theme.TqTheme
import java.io.File
import java.lang.management.ManagementFactory
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/** A custom root keeps both documentation and diagnostic images together for an audit run. */
private val customOutput = System.getProperty("screenshots.out")?.let(::File)
private val outputRoot = customOutput ?: File("documentation/images")
private val diagnosticRoot = File(customOutput ?: ProjectStore.appDataDir().parentFile, "screenshot-diagnostics")
private val diagnosticFolders = setOf("narrow", "wide", "components", "logs", "draft", "boost", "injectors", "setup-layout", "simulate-layout")
private val publishedLogScreens = setOf(
    "logs/logger_step_channels_1440x900.png",
    "logs/platform_revision_1440x900.png",
    "logs/pool_date_picker_1440x900.png",
)
private val diagnosticScreens = setOf(
    "configuration_required.png",
    "dialogs/eula.png",
    "dialogs/map_picker.png",
    "dialogs/write_confirmation_plain.png",
    "dialogs/write_status.png",
    "maf_wideband.png",
    "maf_window_1440x900.png",
    "ve_model.png",
    "workflow/me7-simulate-plotter.png",
)

/** `-Pscreenshots.theme=dark|light` (default dark). */
private val darkTheme = (System.getProperty("screenshots.theme") ?: "dark").lowercase() != "light"

/** No capture takes this long: past it, the drawing has hung. The slowest one takes about 16 s on Windows CI. */
private const val HANG_LIMIT_MS = 180_000L

private val lastImageAt = AtomicLong(System.nanoTime())

/** Ends a hung run with the stack of every thread, so that CI shows where it hung and not only that its time ran out. */
private fun startHangWatch(limitMs: Long = HANG_LIMIT_MS) {
    thread(isDaemon = true, name = "screenshots-hang-watch") {
        while (System.nanoTime() - lastImageAt.get() < limitMs * 1_000_000) Thread.sleep(1_000)
        try {
            println("\nNo screenshot for ${limitMs / 1000} s: the capture above has hung.")
            // Three times, because one stack does not show whether a busy thread goes round in a loop.
            repeat(3) { round ->
                println("--- threads, ${round + 1} of 3")
                printThreads()
                Thread.sleep(2_000)
            }
            System.out.flush()
        } finally {
            Runtime.getRuntime().halt(1)
        }
    }
}

private fun printThreads() {
    val threads = ManagementFactory.getThreadMXBean()
    val deadlocked = threads.findDeadlockedThreads()?.toSet().orEmpty()
    threads.dumpAllThreads(true, true).forEach { info ->
        println("${if (info.threadId in deadlocked) "DEADLOCK " else ""}\"${info.threadName}\" ${info.threadState}" +
            info.lockInfo?.let { " waiting for $it held by \"${info.lockOwnerName}\"" }.orEmpty())
        info.stackTrace.forEachIndexed { depth, frame ->
            println("    at $frame")
            info.lockedMonitors.filter { it.lockedStackDepth == depth }.forEach { println("    - locked $it") }
        }
    }
}

/**
 * A screen drawn into memory, by one thread. What other threads give Compose to do waits for the next [render], as in
 * the app's window, where it waits for the event thread. [ImageComposeScene] by itself does it at once on the thread
 * that asks. A view model that publishes its state under a lock then waits for the drawing thread, and the drawing
 * thread may be waiting for that lock.
 */
private class Scene(width: Int, height: Int, density: Density, content: @Composable () -> Unit) {
    private val waiting = ConcurrentLinkedQueue<Runnable>()
    private val dispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            waiting += block
        }
    }
    private val scene = ImageComposeScene(width, height, density, dispatcher, content)

    val semanticsOwners get() = scene.semanticsOwners

    fun render(nanoTime: Long): org.jetbrains.skia.Image {
        doWaiting()
        return scene.render(nanoTime)
    }

    fun sendPointerEvent(type: PointerEventType, position: Offset) = scene.sendPointerEvent(type, position)

    fun close() {
        scene.close()
        doWaiting()
    }

    private fun doWaiting() {
        while (true) (waiting.poll() ?: return).run()
    }
}

private fun writeImage(filename: String, bytes: ByteArray) {
    lastImageAt.set(System.nanoTime())
    val diagnostic = filename in diagnosticScreens ||
        filename.substringBefore('/') in diagnosticFolders && filename !in publishedLogScreens
    val target = File(if (diagnostic) diagnosticRoot else outputRoot, filename)
    target.parentFile.mkdirs()
    target.writeBytes(bytes)
}

fun main() {
    Locale.setDefault(Locale.ENGLISH)
    outputRoot.mkdirs()
    startHangWatch()
    if (System.getenv("MXT_SETUP_CHECK_DOCS_ONLY") == "1") {
        captureSetupCheckDocumentation()
        return
    }
    if (System.getenv("MXT_PLATFORM_DOCS_ONLY") == "1") {
        capturePlatformDocumentation()
        return
    }

    if (System.getenv("MXT_SIMULATE_DOCS_ONLY") == "1") {
        captureSimulatorDocumentation(layoutEvidence = true)
        return
    }

    if (System.getenv("MXT_SCREENSHOTS_INJECTORS") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "injectors-me7"))
        try {
            captureMe7Documentation(onlyInjectors = true)
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        return
    }

    if (System.getenv("MXT_AIR_MODEL_DOCS_ONLY") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "air-model-me7"))
        try {
            captureMe7Documentation(onlyAirModel = true)
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        return
    }

    if (System.getenv("MXT_BOOST_CONTROL_ONLY") == "1") {
        captureBoostControlOnly()
        return
    }

    if (System.getenv("MXT_SCREENSHOTS_THROTTLE") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "throttle-me7"))
        try {
            captureMe7Documentation(onlyThrottle = true)
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        return
    }

    if (System.getenv("MXT_TORQUE_TIMING_DOCS_ONLY") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "torque-timing-me7"))
        try {
            captureMe7Documentation(onlyTorqueTiming = true)
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        initProjectStore(File(ProjectStore.appDataDir(), "torque-timing-med9"))
        try {
            captureOtherPlatform(
                platform = EcuPlatform.MED9,
                dir = "med9",
                carName = "Golf V GTI 2.0 TFSI",
                xdf = File("example/med9/1K090711S.xdf"),
                bin = File("example/med9/MED9_STOCK.bin"),
                profileName = "VW Golf V GTI 2.0 TFSI — MED9.1",
                calibrationSteps = listOf(
                    Triple("kfmiop", CalibrationStepId.TORQUE_TIMING, "KFMIOP"),
                    Triple("kfzw", CalibrationStepId.TORQUE_TIMING, "KFZW"),
                ),
                toolsTabs = emptyList(),
            )
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        return
    }

    if (System.getenv("MXT_SCREENSHOTS_KIT") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "kit-me7"))
        captureMe7Documentation(onlyKit = true)
        harnessController.closeCar()
        harnessKoinApp.close()
        return
    }

    if (System.getenv("MXT_SCREENSHOTS_MED17_TORQUE") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "torque-timing-med17"))
        try {
            captureMed17Documentation(onlyTorqueTiming = true)
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        return
    }

    if (System.getenv("MXT_SCREENSHOTS_FUEL_TRIM") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "fuel-trim-med17"))
        try {
            captureMed17Documentation(onlyFuelTrim = true)
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        return
    }

    if (System.getenv("MXT_LOG_REFRESH_ONLY") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "log-refresh-only"))
        try {
            openCarWithFiles(
                customerName = ProjectMigration.CUSTOMER_NAME,
                carName = "2000 Audi S4 551M",
                family = EcuPlatform.ME7,
                bin = File("example/me7/bin/8D0907551M-0002.bin"),
                xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
            )
            runBlocking { harnessCalibration.state.first { it.tables.isNotEmpty() } }
            val car = checkNotNull(harnessController.openCar.value)
            val revision = checkNotNull(harnessLogs.defaultRevision(car)).number
            projectStore.setOnTheCar(car.id, revision)
            val logs = listOf("log_typical_20190714_085416.csv", "log_typical_20200906_111205.csv")
                .map { File("example/me7/logs/me7/$it") }
            useLogs(logs)
            captureLogRefresh(logs, revision)
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        return
    }

    if (System.getenv("MXT_SCREENSHOTS_MED17") == "1") {
        initProjectStore(File(ProjectStore.appDataDir(), "readme-med17"))
        try {
            captureMed17Documentation()
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
        return
    }

    // --- Brand banner ---
    initProjectStore(File(ProjectStore.appDataDir(), "banner"))
    @Suppress("DEPRECATION")
    captureScreen("banner.png", width = 420, height = 100) {
        val wordmarkRes = if (TqTheme.colors.isDark) "brand/mxt-wordmark.svg" else "brand/mxt-wordmark-light.svg"
        Box(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center
        ) {
            Image(
                painter = painterResource(wordmarkRes),
                contentDescription = "MxT",
                modifier = Modifier.height(52.dp),
            )
        }
    }
    harnessKoinApp.close()

    // --- Quick car from a dropped / chosen BIN (Unfiled, draft R1 open) ---
    initProjectStore(File(ProjectStore.appDataDir(), "readme-quick"))
    captureQuickCar()
    harnessController.closeCar()
    harnessKoinApp.close()

    // --- Unified ME7 documentation screenshots (2000 Audi S4 551M under You) ---
    initProjectStore(File(ProjectStore.appDataDir(), "readme-me7"))
    captureMe7Documentation()
    harnessController.closeCar()
    harnessKoinApp.close()
    captureSimulatorDocumentation(layoutEvidence = true)

    // --- ME7 Drivetrain Wheels & Gears (20170411 definition with NVQUOT1O..6U + real ME7 log) ---
    initProjectStore(File(ProjectStore.appDataDir(), "drivetrain-me7"))
    captureMe7DrivetrainWheelsGears()
    harnessController.closeCar()
    harnessKoinApp.close()

    // --- ME7 test captures (dialogs, gallery, narrow viewports, KFURL duplicate check, logs & draft audits) ---
    initProjectStore(File(ProjectStore.appDataDir(), "test-me7"))
    captureMe7TestSuite()
    harnessController.closeCar()
    harnessKoinApp.close()

    // --- MED9 and Motronic documentation screenshots (public example files, draft R1 open) ---
    initProjectStore(File(ProjectStore.appDataDir(), "docs-med9"))
    captureOtherPlatform(
        platform = EcuPlatform.MED9,
        dir = "med9",
        carName = "Golf V GTI 2.0 TFSI",
        xdf = File("example/med9/1K090711S.xdf"),
        bin = File("example/med9/MED9_STOCK.bin"),
        profileName = "VW Golf V GTI 2.0 TFSI — MED9.1",
        calibrationSteps = listOf(
            Triple("fueling", CalibrationStepId.INJECTORS, null),
            Triple("kfmiop", CalibrationStepId.TORQUE_TIMING, "KFMIOP"),
            Triple("wdkugdn", CalibrationStepId.ALPHA_N, null),
            Triple("kfzw", CalibrationStepId.TORQUE_TIMING, "KFZW"),
            Triple("knock", CalibrationStepId.TORQUE_TIMING, "Knock"),
            Triple("plsol", CalibrationStepId.BOOST_REQUEST, null),
            Triple("kfvpdkld", CalibrationStepId.THROTTLE_HANDOFF, null),
            Triple("ldrpid", CalibrationStepId.BOOST_CONTROL, null),
            Triple("ldrpid_pid_gains", CalibrationStepId.BOOST_CONTROL, "PID gains"),
        ),
        toolsTabs = listOf(ToolsTab.XDF_GENERATOR),
    )
    harnessController.closeCar()
    harnessKoinApp.close()

    initProjectStore(File(ProjectStore.appDataDir(), "docs-motronic"))
    captureOtherPlatform(
        platform = EcuPlatform.MOTRONIC,
        dir = "motronic",
        carName = "1.8T AGU",
        xdf = File("example/motronic/06A906018CG.xdf"),
        bin = File("example/motronic/06A906018CG.bin"),
        profileName = "VW/Audi 1.8T AGU — Motronic 3.8.3",
        // This public definition contains only MLHFM. Setup shows the missing FGAT0 and KFTLWS inputs.
        calibrationSteps = listOf(Triple("maf", CalibrationStepId.MAF, null)),
        toolsTabs = emptyList(),
    )
    harnessController.closeCar()
    harnessKoinApp.close()

    initProjectStore(File(ProjectStore.appDataDir(), "readme-med17"))
    try {
        captureMed17Documentation()
    } finally {
        harnessController.closeCar()
        harnessKoinApp.close()
    }

    println("Documentation captures: $outputRoot")
    println("Diagnostic captures: $diagnosticRoot")
}

/** Quick start: choose the stock 551M BIN from the start screen -> Unfiled car open on Calibration draft R1. */
private fun captureQuickCar() {
    print("Capturing workflow/quick-car.png (Open a BIN -> Unfiled)...")
    val folder = File(ProjectStore.appDataDir(), "quick-folder").also { it.mkdirs() }
    val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(folder, "8D0907551M-0002.bin"), overwrite = true)
    File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(folder, "8D0907551M-20190711.xdf"), overwrite = true)
    val chooser = object : FileChooser {
        override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = bin
        override fun save(title: String, suggestedName: String?): File? = null
    }
    val navState = NavigationState().also { it.navigateToChooseCustomer() }
    val scene = Scene(1480, 1080, density = Density(1f)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) {
                CompositionLocalProvider(LocalFileChooser provides chooser) { MxTApp(navState) }
            }
        }
    }
    val frame = intArrayOf(0)
    repeat(20) { scene.render((frame[0]++) * 16_000_000L) }
    scene.clickTag("quick-open-bin", frame)
    check(waitFor(timeoutMs = 20_000) {
        scene.render((frame[0]++) * 16_000_000L)
        val openCar = harnessController.openCar.value
        val draftOpen = openCar != null && harnessCalibration.state.value.tables.isNotEmpty()
        draftOpen && navState.carSection is CarSection.Calibration
    }) { "Quick car did not open Calibration with parsed tables" }
    renderFor(scene, 800) { frame[0]++ }
    val image = scene.render(800_000_000L + frame[0] * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode workflow/quick-car.png")
    writeImage("workflow/quick-car.png", data.bytes)
    scene.close()
    println(" done")
}

private fun captureSetupCheckDocumentation() {
    data class SetupCar(val family: EcuPlatform, val bin: File, val xdf: File, val image: String)

    val med17 = med17ScreenshotExample()
    val cars = listOf(
        SetupCar(EcuPlatform.ME7, File("binaries/me7/8D0907551M-0002.bin"), File("binaries/me7/8D0907551M-0002.xdf"), "configuration.png"),
        SetupCar(EcuPlatform.MED17, med17.bin, med17.xdf, "med17/configuration_med17.png"),
        SetupCar(EcuPlatform.MED9, File("example/med9/MED9_STOCK.bin"), File("example/med9/1K090711S.xdf"), "med9/configuration_med9.png"),
        SetupCar(EcuPlatform.MOTRONIC, File("example/motronic/06A906018CG.bin"), File("example/motronic/06A906018CG.xdf"), "motronic/configuration_motronic.png"),
    )
    for ((family, bin, xdf, image) in cars) {
        initProjectStore(File(ProjectStore.appDataDir(), "docs-setup-check-${family.name.lowercase()}"))
        try {
            val syntheticMed17 = family == EcuPlatform.MED17
            if (syntheticMed17) {
                openMed17ScreenshotCar(med17)
            } else {
                val name = when (family) {
                    EcuPlatform.ME7 -> "2000 Audi S4 551M"
                    EcuPlatform.MED9 -> "Golf V GTI 2.0 TFSI"
                    EcuPlatform.MOTRONIC -> "1.8T AGU"
                    else -> error("Unexpected screenshot family: $family")
                }
                openCarWithFiles(ProjectMigration.CUSTOMER_NAME, name, family, bin, xdf)
            }
            awaitParsed()
            fun capture(name: String, width: Int, height: Int, focused: Boolean, scrollToMaps: Boolean = false) {
                captureInteractive(
                    filename = name,
                    width = width,
                    height = height,
                    readyTags = setOf("setup-car-name", "config-map-count"),
                    interact = { scene, frame ->
                        check(waitFor(timeoutMs = 30_000) {
                            scene.render((frame[0]++) * 16_000_000L)
                            val nodes = scene.taggedNodes()
                            val count = nodes["config-map-count"]?.nodeTexts().orEmpty()
                            count.any { it.endsWith("read and written back") } ||
                                "config-map-check-unavailable" in nodes
                        }) { "Setup did not show the BIN check result for $family" }
                        if (focused) scene.requestFocus("setup-car-name", frame)
                        if (scrollToMaps) {
                            val plate = scene.taggedNodes().getValue("config-maps-in-definition")
                            val scroll = generateSequence(plate.parent) { it.parent }
                                .firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }
                            check(scroll(0f, (plate.positionInRoot.y - 48f).coerceAtLeast(0f)))
                            renderFor(scene, 600) { frame[0]++ }
                        }
                    },
                ) { MxTApp(NavigationState().also { it.navigateToCar(CarSection.Setup) }) }
            }
            capture(image, width = 1440, height = 1100, focused = false, scrollToMaps = family == EcuPlatform.MED9)
            for ((width, height) in listOf(1100 to 800, 1440 to 960, 2000 to 1100)) {
                capture("setup-layout/${family.name.lowercase()}-${width}x${height}-focus.png", width, height, focused = true)
            }
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }
    }
}

/** Regenerate the guide images affected by file-driven platform selection. */
private fun capturePlatformDocumentation() {
    fun setup() = NavigationState().also { it.navigateToCar(CarSection.Setup) }
    fun awaitSetupFiles() {
        val carId = checkNotNull(harnessController.openCar.value).id
        runBlocking {
            withTimeout(15_000) {
                harnessCalibration.state.first { it.platformAnswer?.carId == carId && it.definitionPlatforms.isNotEmpty() }
            }
        }
    }
    initProjectStore(File(ProjectStore.appDataDir(), "platform-docs-me7"))
    try {
        openCarWithFiles(
            ProjectMigration.CUSTOMER_NAME, "2000 Audi S4 551M", EcuPlatform.ME7,
            File("binaries/me7/8D0907551M-0002.bin"), File("binaries/me7/8D0907551M-0002.xdf"),
            setup = CarSetup(hardware = CarHardware(injectorCcMin = 349.0, mafHousingMm = 73.0, mapSensorRangeMbar = 2500.0)),
        )
        awaitSetupFiles()
        captureScreen("configuration.png", width = 1440, height = 1100) { MxTApp(setup()) }
        captureScreen("narrow/configuration_1100x800.png", width = 1100, height = 800) { MxTApp(setup()) }
        val car = checkNotNull(harnessController.openCar.value)
        harnessController.updateCarSetup(car.id) { current ->
            current.copy(hardware = current.hardware.copy(mapSensorRangeMbar = 3000.0, mapSensor = mapSensorPointsForRange(3000.0)))
        }
        openDraft()
        captureScreen("me7_limits_and_map.png", width = 1440, height = 1100) {
            MxTApp(carNavState().also { it.openStep(CalibrationStepId.MAP_SENSOR) })
        }
    } finally {
        harnessKoinApp.close()
    }

    initProjectStore(File(ProjectStore.appDataDir(), "platform-docs-med17"))
    try {
        val example = med17ScreenshotExample()
        captureMed17NewCar("med17/new_car_med17.png", example)
        openMed17ScreenshotCar(example)
        awaitSetupFiles()
        captureScreen("med17/configuration_med17.png", width = 1440, height = 960) { MxTApp(setup()) }
    } finally {
        harnessController.closeCar()
        harnessKoinApp.close()
    }
}

/**
 * Every ME7 documentation screenshot (README walkthrough + ME7 Calibration Guide + Setup + Tools)
 * uses the single ME7 example car ("2000 Audi S4 551M" under "You"), with draft R1 open for every
 * Calibration capture and R0's logs read wherever a tool uses logs.
 */
private fun captureMe7Documentation(
    onlyKit: Boolean = false,
    onlyInjectors: Boolean = false,
    onlyAirModel: Boolean = false,
    onlyBoostControl: Boolean = false,
    onlyThrottle: Boolean = false,
    onlyTorqueTiming: Boolean = false,
) {
    println("\n--- ME7 Documentation Screenshots ---")
    val carName = "2000 Audi S4 551M"
    val bin = File("example/me7/bin/8D0907551M-0002.bin")
    val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    openCarWithFiles(
        customerName = ProjectMigration.CUSTOMER_NAME,
        carName = carName,
        family = EcuPlatform.ME7,
        bin = bin,
        xdf = xdf,
        partNumber = "8D0907551M",
    )

    if (!onlyKit && !onlyInjectors && !onlyAirModel && !onlyBoostControl && !onlyThrottle && !onlyTorqueTiming) {
        // Start screen: customer list with "You" (1 car · ME7) and "Without a customer"
        captureScreen("workflow/start.png") {
            MxTApp(NavigationState().also { it.navigateToChooseCustomer() })
        }
        captureNewCarDetected("workflow/me7-new-car.png", carName)
    }

    val car = checkNotNull(harnessController.openCar.value)
    harnessController.markRevisionOnTheCar(0)
    awaitWorkflowBin(projectStore.revisionBin(car.id, 0))
    applyProfile("Audi B5 S4 2.7T — MBox")
    // Setup's "On the car": the stock parts.
    harnessController.updateCarSetup(car.id) {
        it.copy(hardware = CarHardware(injectorCcMin = 349.0, mafHousingMm = 73.0, mapSensor = MapSensorWizard.STOCK_FILE_POINTS))
    }
    // The example ME7 logs name the injector time ti_b1; the profile asks for ti_w.
    harnessWorkspace.setLogHeader(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER, "ti_b1")
    val tables = harnessCalibration.state.value.tables.map { it.first }
    for (slot in listOf(
        CalibrationMapSlot.KFMIOP, CalibrationMapSlot.KFMIRL, CalibrationMapSlot.KFZWOP,
        CalibrationMapSlot.KFVPDKSD, CalibrationMapSlot.WDKUGDN, CalibrationMapSlot.KFWDKMSN,
        CalibrationMapSlot.KFLDRL, CalibrationMapSlot.KFLDIMX, CalibrationMapSlot.KFPBRK,
        CalibrationMapSlot.KFPBRKNW,
    )) {
        harnessCalibration.selectMap(slot, tables.first { it.tableName == slot.name })
    }
    harnessCalibration.selectMap(
        CalibrationMapSlot.MLHFM,
        tables.first { it.tableName == "MLHFM" && it.zAxis.unit.equals("kg/h", ignoreCase = true) },
    )
    harnessCalibration.selectMap(
        CalibrationMapSlot.KFZW,
        tables.first { it.tableName == "KFZW" && "16 bit" !in it.tableDescription },
    )
    harnessCalibration.selectMap(
        CalibrationMapSlot.KRKTE,
        tables.first { it.tableName == "KRKTE" && it.zAxis.unit == "ms/%" },
    )
    harnessCalibration.selectMap(
        CalibrationMapSlot.KFURL,
        tables.first { it.tableName == "KFURL" && "2x value" !in it.tableDescription },
    )
    harnessCalibration.selectMap(
        CalibrationMapSlot.KFPRG,
        tables.first { it.tableName == "KFPRG" && "1/2 value" !in it.tableDescription },
    )

    if (onlyTorqueTiming) {
        openDraft()
        captureTorqueTimingTables(layoutEvidence = true)
        return
    }

    val logDir = File("example/me7/logs/me7")
    val workflowLogs = listOf("log_typical_20200922_105012.csv", "log_typical_20180722_131032.csv", "me7logger.csv")
        .map { File(logDir, it) }
    check(harnessLogs.defaultRevision(car)?.number == 0)
    useLogs(workflowLogs)
    check(harnessLogs.list(car.id, 0).size == workflowLogs.size)

    if (onlyThrottle) {
        openDraft()
        captureThrottleHandoffLayouts()
        return
    }

    if (onlyInjectors) {
        openDraft()
        captureInjectorsDocumentation()
        return
    }

    if (onlyAirModel) {
        openDraft()
        captureVeModelAndAlphaN()
        for (width in listOf(1100, 1440, 2000)) {
            captureAirModelFocus("ve_model", CalibrationStepId.VE_MODEL, "vemodel-view-kfurl", width)
            captureAirModelFocus("alpha_n", CalibrationStepId.ALPHA_N, "alphan-view-wdkugdn", width)
            captureDisplacement("narrow/displacement_$width.png", width, focus = true)
        }
        return
    }

    if (onlyBoostControl) {
        openDraft()
        captureMe7BoostControl(includeViewports = System.getenv("MXT_BOOST_CONTROL_VIEWPORTS") == "1")
        return
    }

    if (onlyKit) {
        openDraft()
        captureVeModelAndAlphaN()
        captureIntakeTemp()
        captureKitGallery()
        captureScreenWithLogData(
            filename = "narrow/kit_draft_1100_150.png",
            width = 1100,
            height = 800,
            fontScale = 1.5f,
            readyTags = setOf("draft-context-def"),
        ) { AppBehindDialog(CalibrationStepId.INTAKE_TEMP) }
        return
    }

    // Pre-draft screens on 2000 Audi S4 551M
    captureScreen("workflow/me7-logs.png") {
        MxTApp(NavigationState().also { it.navigateToCar(CarSection.RevisionLogs(0)) })
    }
    captureScreenWithLogData(
        "workflow/me7-plotter.png",
        readyTags = setOf("plotter-kpi-strip", "plotter-pane-canvas-2"),
    ) {
        MxTApp(NavigationState().also { it.navigateToPlotter() })
    }
    captureInteractive(
        filename = "workflow/me7-plotter-channels.png",
        readyTags = setOf("plotter-kpi-strip", "plotter-pane-canvas-2", "plotter-channel-dropdown"),
        interact = { scene, frame ->
            scene.clickTag("plotter-channel-dropdown", frame)
            renderFor(scene, 600) { frame[0]++ }
        },
    ) {
        MxTApp(NavigationState().also { it.navigateToPlotter() })
    }

    // Logger recording into R0 with live values (replays into mock, then removes the recorded file from R0)
    captureWorkflowLogger(car.id, workflowLogs)

    // Setup and Tools screens on 2000 Audi S4 551M
    captureSetup("configuration.png")
    captureLoggerTab("tools/logger_connection.png", "logger-open-connection")
    captureLoggerTab("tools/a2l_generator.png", "logger-edit-signals", "logger-ecu-from-a2l")
    captureLoggerTab("tools/ram_sniffer.png", "logger-edit-signals", "logger-ecu-from-bin")
    captureInteractive(
        filename = "tools/axis_rescaler.png",
        waitMs = 600,
        interact = { scene, frame ->
            scene.clickTag("axis-car-map", frame)
            renderFor(scene, 400) { frame[0]++ }
            // The list is lazy: filtering brings the map up and selects it.
            scene.setEditableFieldByLabel("Filter", "KFLDRL", frame)
            renderFor(scene, 200) { frame[0]++ }
            scene.clickTag("map-picker-set", frame)
            renderFor(scene, 600) { frame[0]++ }
        },
    ) {
        MxTApp(NavigationState().also { it.navigateToTools(ToolsTab.AXIS_RESCALER) })
    }

    // --- Open draft R1: every Calibration capture shows R1 DRAFT and Write ... to R1 ---
    val draft = openDraft()

    captureInjectorsDocumentation()

    // MAF (all with R0's 3 logs): tall enough for the curve, the two cards and KFKHFM.
    fun maf(tab: Int = 0, correctionView: Int = 0, logView: Int = 0, fit: Int? = null) = carNavState().also {
        it.mafTab = tab
        it.mafCorrectionSubTab = correctionView
        it.mafLogSubTab = logView
        it.autoFitDegree = fit
        it.openStep(CalibrationStepId.MAF)
    }
    // The stock curve was made for the stock housing, as a user answers once under MAF housing.
    harnessCalibration.findMapByStorageKey(CalibrationMapSlot.MLHFM.storageKey, harnessCalibration.state.value.tables)
        ?.let { (definition, curve) ->
            harnessKoinApp.koin.get<CarSettingsRepository>()
                .recordMlhfmHousing(HousingScaling.curveKey(definition, MlhfmCurve.toColumn(curve)), 73.0)
        }
    captureScreenWithLogData("workflow/me7-maf.png") {
        AppBehindDialog(CalibrationStepId.MAF)
    }

    // ME7 Lambda Target (LAMFA)
    captureLambdaTarget("me7_lambda_target.png", "me7")
    captureScreenWithLogData("maf.png", 1440, 1900) { MxTApp(maf()) }
    captureScreenWithLogData("narrow/maf_1100x1900.png", 1100, 1900) { MxTApp(maf()) }
    captureScreenWithLogData("wide/maf_2000x1900.png", 2000, 1900) { MxTApp(maf()) }
    captureScreenWithLogData("maf_window_1440x900.png", 1440, 900) { MxTApp(maf()) }
    captureScreenWithLogData("maf_best_fit.png", 1440, 1200) { MxTApp(maf(fit = 6)) }
    captureScreenWithLogData("maf_correction.png") { MxTApp(maf(tab = 1)) }
    captureScreenWithLogData("maf_derivative.png") { MxTApp(maf(tab = 1, correctionView = 1)) }
    for ((button, file) in listOf("cl-configure-filter" to "maf_closed_loop_filter.png", "ol-configure-filter" to "maf_open_loop_filter.png")) {
        captureInteractive(
            filename = file,
            waitMs = 3500,
            interact = { scene, frame ->
                scene.clickTag(button, frame)
                renderFor(scene, 500) { frame[0]++ }
            },
        ) {
            MxTApp(maf())
        }
    }

    // Open loop needs paired ME7 + Zeitronix wideband logs; the workflow logs are restored right after.
    val openLoopLogs = listOf(
        File("example/me7/logs/me7/log_typical_20181230_101420.csv"),
        File("example/me7/logs/ziet/zeitronix.csv"),
    )
    useLogs(openLoopLogs)
    captureScreenWithLogData("maf_wideband.png", 1440, 1200) { MxTApp(maf()) }
    captureScreenWithLogData("maf_correction_open_loop.png") { MxTApp(maf(tab = 1, correctionView = 2)) }
    captureScreenWithLogData("maf_fueling.png", 1440, 1100) { MxTApp(maf(tab = 2)) }
    captureScreenWithLogData("maf_airflow.png", 1440, 1100) { MxTApp(maf(tab = 2, logView = 1)) }
    captureScreenWithLogData("maf_alignment.png", 1440, 1100) { MxTApp(maf(tab = 2, logView = 2)) }
    useLogs(workflowLogs)

    // PLSOL (with R0's logged WOT points on Load tab)
    captureScreenWithLogData("plsol.png") {
        val navState = carNavState()
        navState.plsolTab = 0
        navState.openStep(CalibrationStepId.BOOST_REQUEST)
        MxTApp(navState)
    }
    captureScreenWithLogData("plsol_airflow.png") {
        val navState = carNavState()
        navState.plsolTab = 1
        navState.openStep(CalibrationStepId.BOOST_REQUEST)
        MxTApp(navState)
    }
    captureScreenWithLogData("plsol_power.png") {
        val navState = carNavState()
        navState.plsolTab = 2
        navState.openStep(CalibrationStepId.BOOST_REQUEST)
        MxTApp(navState)
    }

    captureTorqueTimingTables(layoutEvidence = true)
    captureInteractive(
        filename = "kfzw_knock.png",
        waitMs = 3500,
        interact = { scene, frame ->
            scene.clickTag("torque-timing-pill-knock", frame)
            renderFor(scene, 1000) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.TORQUE_TIMING, "KFZW")
    }

    // KFVPDKSD (Boost Chart + KFVPDKSD Table with R0's logs)
    captureScreenWithLogData("kfvpdksd.png") { AppBehindDialog(CalibrationStepId.THROTTLE_HANDOFF) }
    captureInteractive(
        filename = "kfvpdksd_table.png",
        waitMs = 3500,
        interact = { scene, frame ->
            scene.clickTag("kfvpdksd-pill-primary", frame)
            renderFor(scene, 600) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.THROTTLE_HANDOFF)
    }

    captureVeModelAndAlphaN()

    // Boost Control (Linearization, PID gains, Faults — all with R0's logs)
    captureMe7BoostControl(includeViewports = true)

    captureIntakeTemp()

    // MAP Sensor, and Tools -> Limit Maps
    harnessController.updateCarSetup(car.id) { it.copy(hardware = it.hardware.withMapSensorRange(3000.0)) }
    captureScreen("me7_limits_and_map.png") { AppBehindDialog(CalibrationStepId.MAP_SENSOR) }
    harnessController.updateCarSetup(car.id) {
        it.copy(hardware = it.hardware.copy(mapSensorRangeMbar = null, mapSensor = MapSensorWizard.STOCK_FILE_POINTS))
    }
    captureScreen("tools/limit_maps.png") {
        MxTApp(NavigationState().also { it.navigateToTools(ToolsTab.LIMIT_MAPS) })
    }
    // Engine Speed: typed and not written, so that the write band names what would change.
    captureInteractive(
        filename = "me7-settings/rev-limit.png",
        readyTags = setOf("launch-switch", "rev-limit-field"),
        interact = { scene, frame ->
            scene.setTagText("rev-limit-field", "6960", frame)
            scene.clickTag("launch-switch", frame)
            renderFor(scene, 600) { frame[0]++ }
            scene.setTagText("launch-at-field", "4160", frame)
            renderFor(scene, 1500) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.REV_LIMIT)
    }
    captureInteractive(
        filename = "me7-settings/rev-limit-ignition.png",
        readyTags = setOf("cut-by-IGNITION", "rev-limit-field"),
        interact = { scene, frame ->
            scene.setTagText("rev-limit-field", "6800", frame)
            scene.clickTag("cut-by-IGNITION", frame)
            renderFor(scene, 1500) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.REV_LIMIT)
    }
    captureInteractive(
        filename = "me7-settings/idle.png",
        readyTags = setOf("idle-raise-field"),
        interact = { scene, frame ->
            scene.setTagText("idle-raise-field", "50", frame)
            renderFor(scene, 1500) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.IDLE)
    }

    // Drivetrain: Speed Limit and Traction (typed and not written, so the write band names what would change).
    captureInteractive(
        filename = "drivetrain/speed-limit.png",
        readyTags = setOf("speed-limiter-switch", "speed-limit-field"),
        interact = { scene, frame ->
            scene.setTagText("speed-limit-field", "280", frame)
            renderFor(scene, 1500) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.SPEED_LIMIT)
    }
    captureInteractive(
        filename = "drivetrain/traction.png",
        readyTags = setOf("asr-OFF", "msr-switch", "lfb-switch"),
        interact = { scene, frame ->
            scene.clickTag("asr-OFF", frame)
            renderFor(scene, 1500) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.TRACTION)
    }

    // Write a KFMIOP edit into draft R1, then finish it and show the revisions.
    val (definition, stock) = checkNotNull(harnessCalibration.findMap(CalibrationMapSlot.KFMIOP))
    val row = stock.yAxis.size / 2
    val column = stock.xAxis.size / 2
    val edited = Map3d(stock).apply { zAxis[row][column] -= 0.75 }
    val writer = harnessKoinApp.koin.get<BinWriteGateway>()
    fun write(map: Map3d) {
        val result = writer.writeToDraft(definition, map)
        check(result == BinWriteOutcome.Success) { "Could not write the example's R1: $result" }
        runBlocking {
            withTimeout(15_000) { harnessCalibration.state.first { it.readCommit >= writer.commitCount.value } }
        }
    }
    // Torque Monitor, with KFMIOP on a wider sensor's torque scale and KFMI_UM still stock
    write(Map3d(stock).apply { zAxis.forEach { cells -> for (i in cells.indices) cells[i] *= 0.63 } })
    captureInteractive(
        filename = "kfmiop_torque_monitor.png",
        readyTags = setOf("torque-timing-pill-torque_monitor"),
        interact = { scene, frame ->
            scene.clickTag("torque-timing-pill-torque_monitor", frame)
            scene.awaitCondition(frame, "Torque Monitor did not stay selected") { nodes ->
                nodes["torque-timing-pill-torque_monitor"]?.config?.getOrNull(SemanticsProperties.Selected) == true
            }
        },
    ) {
        AppBehindDialog(CalibrationStepId.TORQUE_TIMING, "Torque Monitor")
    }
    write(stock)
    write(edited)
    captureInteractive(
        "workflow/me7-finish.png",
        readyTags = setOf("draft-finish"),
        interact = { scene, frame ->
            scene.clickTag("draft-finish", frame)
            scene.awaitTag("draft-finish-name", frame)
            scene.setTagText("draft-finish-name", "Example calibration", frame)
        },
    ) { AppBehindDialog(CalibrationStepId.TORQUE_TIMING, "KFMIOP") }
    val finished = harnessDrafts.finish(draft, "Example calibration")
    check(finished.number == 1)
    captureScreen("workflow/me7-revisions.png") {
        MxTApp(NavigationState().also { it.navigateToCar(CarSection.Revisions) })
    }
    println("All ME7 documentation screenshots generated.\n")
}

private fun captureSimulatorDocumentation(layoutEvidence: Boolean = false) {
    initProjectStore(File(ProjectStore.appDataDir(), "simulate-me7"))
    try {
        val stock = File("example/me7/bin/8D0907551M-0002.bin")
        openCarWithFiles(
            customerName = ProjectMigration.CUSTOMER_NAME,
            carName = "2000 Audi S4 551M",
            family = EcuPlatform.ME7,
            bin = stock,
            xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
            partNumber = "8D0907551M",
        )
        applyProfile("Audi B5 S4 2.7T — MBox")
        val car = checkNotNull(harnessController.openCar.value)
        val logs = listOf("20180722_131032", "20190105_094614", "20190623_172212", "20200922_105012").map {
            File("example/me7/logs/me7/log_typical_$it.csv")
        }
        harnessController.markRevisionOnTheCar(0)
        useLogs(logs.take(2))
        val revision = projectStore.importRevision(car.id, stock, "551M comparison base", flashedOn = null, onTheCar = true)
        harnessController.openRevision(revision.number)
        awaitWorkflowBin(projectStore.revisionBin(car.id, revision.number))
        useLogs(logs.drop(2))
        openDraft()

        val (definition, limit) = harnessCalibration.state.value.tables.first { it.first.tableName == "KFLDIMX" }
        val draftLimit = Map3d(limit.xAxis, limit.yAxis, Array(limit.yAxis.size) { Array(limit.xAxis.size) { 10.0 } })
        val writer = harnessKoinApp.koin.get<BinWriteGateway>()
        val beforeWrite = harnessCalibration.state.value.readCommit
        check(writer.writeToDraft(definition, draftLimit) == BinWriteOutcome.Success)
        runBlocking { withTimeout(15_000) { harnessCalibration.state.first { it.readCommit > beforeWrite } } }

        val widths = if (layoutEvidence) listOf(1100, 1440, 2000) else listOf(1440)
        for (width in widths) {
            val filename = if (width == 1440) "workflow/me7-simulate.png" else "simulate-layout/me7-${width}.png"
            captureInteractive(
                filename = filename,
                width = width,
                height = 2180,
                readyTags = setOf("sim-target-load-input", "sim-changed-maps", "sim-chart-boost"),
                interact = { scene, frame ->
                    scene.setTagText("sim-target-load-input", "230", frame)
                    fun awaitMeasuredSweep() = check(waitFor(timeoutMs = 60_000) {
                        scene.render((frame[0]++) * 16_000_000L)
                        val nodes = scene.taggedNodes()
                        "sim-check-i_term" in nodes &&
                            nodes["sim-plant-status"]?.children?.any { child ->
                                child.nodeTexts().any { it.contains("Past revisions") }
                            } == true
                    }) { "The sweep and held-out error did not settle for $filename" }
                    awaitMeasuredSweep()
                    scene.clickTag("sim-check-i_term", frame)
                    awaitMeasuredSweep()
                },
            ) { MxTApp(NavigationState().also { it.navigateToSimulate() }) }
        }

        // The same run opened in the Plotter beside the car's own logs, and the button that does it under keyboard focus.
        for (width in widths) {
            val suffix = if (width == 1440) "" else "-$width"
            val nav = NavigationState().also { it.navigateToSimulate() }
            captureInteractive(
                filename = if (width == 1440) "workflow/me7-simulate-plotter.png" else "simulate-layout/me7-plotter$suffix.png",
                width = width,
                height = 1180,
                readyTags = setOf("sim-open-plotter"),
                interact = { scene, frame ->
                    scene.clickTag("sim-open-plotter", frame)
                    check(waitFor(timeoutMs = 60_000) {
                        scene.render((frame[0]++) * 16_000_000L)
                        val nodes = scene.taggedNodes()
                        "plotter-log-row-sim:candidate" in nodes &&
                            (nodes["plotter-chart-container"]?.config?.getOrNull(MultiPaneTraceCountKey) ?: 0) > 0
                    }) { "The run did not reach the Plotter at $width" }
                },
            ) { MxTApp(nav) }
            if (!layoutEvidence) continue
            captureInteractive(
                filename = "simulate-layout/me7-focus-$width.png",
                width = width,
                height = 1000,
                readyTags = setOf("sim-open-plotter", "sim-replay-ecu", "sim-replay-engine"),
                interact = { scene, frame -> scene.requestFocus("sim-open-plotter", frame) },
            ) { MxTApp(NavigationState().also { it.navigateToSimulate() }) }
        }
    } finally {
        harnessController.closeCar()
        harnessKoinApp.close()
    }
}

private fun captureMe7DrivetrainWheelsGears() {
    val bin = File("example/me7/bin/8D0907551M-0002.bin")
    val xdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
    val log = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
    openCarWithFiles(
        customerName = ProjectMigration.CUSTOMER_NAME,
        carName = "2000 Audi S4 551M",
        family = EcuPlatform.ME7,
        bin = bin,
        xdf = xdf,
        partNumber = "8D0907551M",
    )
    val gearsCar = checkNotNull(harnessController.openCar.value)
    harnessController.markRevisionOnTheCar(0)
    awaitWorkflowBin(projectStore.revisionBin(gearsCar.id, 0))
    useLogs(listOf(log))
    openDraft()
    captureInteractive(
        filename = "drivetrain/wheels-gears.png",
        readyTags = setOf("wheels-file-tyre", "wheels-fitted-tyre", "nvquot-y-2"),
        interact = { scene, frame ->
            scene.setTagText("wheels-file-tyre", "225/45 R17", frame)
            scene.setTagText("wheels-fitted-tyre", "245/40 R18", frame)
            renderFor(scene, 1500) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.WHEELS_GEARS)
    }
}

/**
 * The Logger after pressing [tags] in turn. It goes back to the Logger page afterwards, because the car remembers where
 * the Logger was and the later captures start there.
 */
private fun captureLoggerTab(
    filename: String,
    vararg tags: String,
    width: Int = 1480,
    height: Int = 1080,
    ecu: File? = null,
) {
    print("Capturing $filename...")
    val chooser = object : FileChooser {
        override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = ecu
        override fun save(title: String, suggestedName: String?): File? = null
    }
    val scene = Scene(width, height, density = Density(1f)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) {
                val content: @Composable () -> Unit = {
                    MxTApp(NavigationState().also { it.openCarSection(CarSection.Logger) })
                }
                if (ecu == null) content()
                else CompositionLocalProvider(LocalFileChooser provides chooser) { content() }
            }
        }
    }
    val frame = intArrayOf(0)
    fun press(tag: String) {
        renderFor(scene, 600) { frame[0]++ }
        scene.clickTag(tag, frame)
    }
    for (tag in tags) {
        if (tag == "logger-ecu-choose" && "logger-ecu-picker" in scene.taggedNodes()) press("logger-ecu-picker")
        press(tag)
    }
    renderFor(scene, 1200) { frame[0]++ }
    val image = scene.render(800_000_000L + frame[0] * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode $filename")
    writeImage(filename, data.bytes)
    if ("logger-ecu-from-a2l" in tags || "logger-ecu-from-bin" in tags) press("variables-back")
    press("logger-back")
    renderFor(scene, 600) { frame[0]++ }
    scene.close()
    println(" done")
}

/** Ends the recording and waits for its file. The recorder writes it in the background, and a late one would join the next log list. */
private fun endRecording(mock: MockLoggerProcess) {
    runBlocking {
        harnessRecorder.stopAndSaveAll()?.let { error("The recording was not saved: $it") }
        mock.disconnect()
    }
    harnessRecorder.reset()
}

/** Records briefly with MockLoggerProcess into R0 on the open 551M car, then restores R0's exact log list. */
private fun captureWorkflowLogger(carId: String, restoreLogs: List<File>) {
    print("Capturing workflow/me7-logger.png (live recording)...")
    val log = pullsLog(File("example/me7/logs/me7/log_typical_20201016_211141.csv"))
    val mock = MockLoggerProcess(replayDelayMs = 40)
    runBlocking { mock.connectWithFile(log) }
    val scene = Scene(1480, 1080, density = Density(1f)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) {
                CompositionLocalProvider(ui.screens.logger.LocalLoggerManager provides mock) {
                    MxTApp(NavigationState().also { it.openCarSection(CarSection.Logger) })
                }
            }
        }
    }
    val frame = intArrayOf(0)
    repeat(20) { scene.render((frame[0]++) * 16_000_000L) }
    runBlocking { mock.startLogging() }
    renderFor(scene, 1400) { frame[0]++ }
    val image = scene.render(800_000_000L + frame[0] * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode workflow/me7-logger.png")
    writeImage("workflow/me7-logger.png", data.bytes)
    scene.close()
    endRecording(mock)
    // Keep R0 strictly at the 3 workflow logs.
    useLogs(restoreLogs)
    check(harnessLogs.list(carId, 0).size == restoreLogs.size)
    println(" done")
}

/**
 * Test captures allowed by scripts/check_doc_images.py TEST_CAPTURES:
 * configuration_required, a definition with KFURL twice, dialogs, component gallery,
 * narrow viewports, logs/ and draft/ audit captures.
 */
private fun captureMe7TestSuite() {
    println("\n--- ME7 Test Captures ---")
    openCarWithFiles(
        customerName = "Customer B",
        carName = "Test car (no files)",
        family = EcuPlatform.ME7,
        bin = null,
        xdf = null,
    )
    captureScreen("configuration_required.png") {
        MxTApp(carNavState().also { it.openStep(CalibrationStepId.INJECTORS) })
    }
    harnessController.closeCar()

    openCarWithFiles(
        customerName = ProjectMigration.CUSTOMER_NAME,
        carName = "2000 Audi S4 551M",
        family = EcuPlatform.ME7,
        bin = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"),
        xdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"),
        importTune = true,
    )
    harnessWorkspace.setLogHeader(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER, "ti_b1")
    runBlocking { harnessCalibration.state.first { it.tables.isNotEmpty() } }
    for ((slot, kw) in listOf(
        CalibrationMapSlot.KRKTE to "KRKTE",
        CalibrationMapSlot.MLHFM to "MLHFM",
        CalibrationMapSlot.KFMIOP to "KFMIOP",
        CalibrationMapSlot.KFMIRL to "KFMIRL",
        CalibrationMapSlot.KFZWOP to "KFZWOP",
        CalibrationMapSlot.KFZW to "KFZW",
        CalibrationMapSlot.KFVPDKSD to "KFVPDKSD",
        CalibrationMapSlot.WDKUGDN to "WDKUGDN",
        CalibrationMapSlot.KFLDRL to "KFLDRL",
        CalibrationMapSlot.KFLDIMX to "KFLDIMX",
        CalibrationMapSlot.KFPBRK to "KFPBRK",
        CalibrationMapSlot.KFPBRKNW to "KFPBRKNW",
    )) autoSelectMap(slot, kw)

    captureScreen("dialogs/eula.png") { EulaDialog(onAccept = {}, onDecline = {}) }
    captureTestDialogs()
    captureKitGallery()

    captureScreen("narrow/configuration_1100x800.png", width = 1100, height = 800) {
        MxTApp(NavigationState().also { it.navigateToCar(CarSection.Setup) })
    }
    captureScreen("narrow/kfzw_1100x800.png", width = 1100, height = 800) {
        MxTApp(timingState())
    }
    val kfmiopForApplyBar = harnessCalibration.state.value.tables.firstOrNull { it.first.tableName == "KFMIOP" }?.second
    if (kfmiopForApplyBar != null) {
        captureScreenWithLogData(
            filename = "narrow/kfzw_no_draft_apply_1100x800.png",
            width = 1100,
            height = 800,
            loadData = {
                harnessSharedAxis.setKfmiopEditedXAxis(
                    kfmiopForApplyBar.xAxis.copyOf().also { it[it.lastIndex] += 5.0 }
                )
            }
        ) {
            MxTApp(timingState())
        }
        harnessSharedAxis.setKfmiopEditedXAxis(null)
    }

    captureLogsAndLogger()

    captureScreen("draft/kfzw_no_draft.png") {
        MxTApp(timingState())
    }
    val me7Draft = openDraft()
    captureLdrpidPid("draft/ldrpid_pid_551m.png", Ldrpid.me7Logs)
    captureScreen("draft/ldrpid_draft.png") {
        MxTApp(carNavState().also { it.openStep(CalibrationStepId.BOOST_CONTROL) })
    }
    captureScreen("draft/finish_dialog.png") {
        AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
        FinishDraftDialog(me7Draft, onFinished = {}, onDismiss = {})
    }
    harnessDrafts.finish(me7Draft, "Finished after the road test, with every change the customer asked for in place")
    openDraft()
    captureScreen("draft/ldrpid_draft_1280.png", width = 1280) {
        MxTApp(carNavState().also { it.openStep(CalibrationStepId.BOOST_CONTROL) })
    }
    captureScreenWithLogData("narrow/ldrpid-next-run.png", width = 1100, height = 800) {
        MxTApp(carNavState().also { it.openStep(CalibrationStepId.BOOST_CONTROL) })
    }
}

/** Every synthetic MED17 scene uses this car under You. */
private const val MED17_EXAMPLE_NAME = "MED17 example"

private fun med17ScreenshotExample() =
    Med17ScreenshotExample(File(ProjectStore.appDataDir(), "made-up-med17"))

private fun openMed17ScreenshotCar(example: Med17ScreenshotExample) {
    openCarWithFiles(
        customerName = ProjectMigration.CUSTOMER_NAME,
        carName = MED17_EXAMPLE_NAME,
        family = EcuPlatform.MED17,
        bin = example.bin,
        xdf = example.xdf,
        profileName = Car.NO_PROFILE,
        setup = CarSetup(
            calibrationStrategy = CalibrationStrategy.DS1,
            settings = ConfigurationProfile(
                name = MED17_EXAMPLE_NAME,
                ecuPlatform = EcuPlatform.MED17.name,
                primaryFueling = PrimaryFuelingConfig(displacement = 2.15, numCylinders = 4, e0Density = 0.72),
            ),
            hardware = CarHardware(portCcMinAt3Bar = 180.0, directCcMinAt100Bar = 920.0),
        ),
    )
    val definition = runBlocking {
        withTimeout(20_000) {
            harnessCalibration.state.first { state -> state.tables.any { it.first.tableName == "KFMIOP" } }
        }
    }
    val exampleSlots = mapOf(
        CalibrationMapSlot.KRKTE_GDI to "KRKATE",
        CalibrationMapSlot.KRKTE_PFI to "KRKATEPFI",
        CalibrationMapSlot.TVUB_PFI to "TVUB_PFI",
        CalibrationMapSlot.KFMIOP to "KFMIOP",
        CalibrationMapSlot.KFMIRL to "KFMIRL",
        CalibrationMapSlot.KFZWOP to "KFZWOP",
        CalibrationMapSlot.KFZW to "KFZW",
        CalibrationMapSlot.KFLDRL to "KFLDRL",
        CalibrationMapSlot.KFLDIMX to "KFLDIMX",
        CalibrationMapSlot.KFLDIOPU to "KFLDIOPU",
        CalibrationMapSlot.KFLDRQ0 to "KFLDRQ0",
        CalibrationMapSlot.KFLDRQ1 to "KFLDRQ1",
        CalibrationMapSlot.KFLDRQ2 to "KFLDRQ2",
        CalibrationMapSlot.RKW to "InjSys_RelMCorHom1_MAP Gasoline 0",
    )
    for ((slot, name) in exampleSlots) {
        val selected = definition.tables.single { it.first.tableName == name }.first
        harnessCalibration.selectMap(slot, selected)
        check(harnessCalibration.findMap(slot)?.first == selected) { "Example could not assign $name" }
    }
}

private fun captureMed17Documentation(
    onlyFuelTrim: Boolean = false,
    onlyTorqueTiming: Boolean = false,
    onlyBoostControl: Boolean = false,
) {
    println("\n--- MED17 example screenshots ---")
    val example = med17ScreenshotExample()
    if (!onlyFuelTrim && !onlyTorqueTiming && !onlyBoostControl) {
        captureMed17NewCar("med17/new_car_med17.png", example)
    }
    openMed17ScreenshotCar(example)
    if (onlyBoostControl) {
        openDraft()
        useLogs(example.logs)
        captureMed17BoostControl(includeViewports = System.getenv("MXT_BOOST_CONTROL_VIEWPORTS") == "1")
        return
    }
    if (onlyFuelTrim) {
        openDraft()
        captureFuelTrimAxes(example.logs)
        return
    }

    if (onlyTorqueTiming) {
        openDraft()
        captureMed17TorqueTiming(layoutEvidence = true)
        return
    }

    captureSetup("med17/configuration_med17.png")

    openDraft()
    useLogs(example.logs)

    captureMed17TorqueTiming(layoutEvidence = true)
    captureInteractive("med17/fueling_med17.png", readyTags = setOf("med17-direct-write-band")) {
        AppBehindDialog(CalibrationStepId.INJECTORS)
    }

    // Injectors: the port injector view (tab 1; tab 0 is Direct Injector)
    captureInteractive("med17/dual_injection_port.png", readyTags = setOf("med17-port-write-band")) {
        val navState = carNavState()
        navState.dualInjectionTab = 1
        navState.openStep(CalibrationStepId.INJECTORS)
        MxTApp(navState)
    }

    val car = checkNotNull(harnessController.openCar.value)
    val revision = checkNotNull(harnessLogs.defaultRevision(car)).number
    val shareLog = harnessLogs.list(car.id, revision).single { it.name == example.logs.first().name }
    captureInteractive(
        "med17/dual_injection.png",
        height = 1220,
        readyTags = setOf("pfi-di-ontime-chart", "tool-logs-change"),
        interact = { scene, frame ->
            // This page takes one log. Use its picker so the bar and the plotted on-time refer to the same file.
            scene.clickTag("tool-logs-change", frame)
            scene.awaitTag("change-logs-check-${shareLog.id}", frame)
            scene.clickTag("change-logs-check-${shareLog.id}", frame)
            scene.clickTag("change-logs-apply", frame)
            scene.awaitCondition(frame, "PFI Share did not show the selected example log's on-time") { nodes ->
                "pfi-share-progress" !in nodes && "pfi-empty-log-notice" !in nodes &&
                    "pfi-log-error" !in nodes && "pfi-share-suggested-root" in nodes &&
                    scene.allNodes().any { "Logged" in it.nodeTexts() }
            }
        },
    ) { AppBehindDialog(CalibrationStepId.PFI_SHARE) }
    captureScreenWithLogData("med17/intake_temp_med17.png", readyTags = setOf("iat-boost-chart")) {
        AppBehindDialog(CalibrationStepId.INTAKE_TEMP)
    }
    captureMed17BoostControl(includeViewports = true)
    captureLdrpidPid("draft/ldrpid_pid_med17_example.png", example.logs)

    captureScreenWithLogData(
        "med17/fuel_trim_med17.png",
        readyTags = setOf("fuel-trim-grid", "fuel-trim-status"),
    ) { AppBehindDialog(CalibrationStepId.FUEL_TRIM) }
    captureInteractive("med17/pressure_sensors_med17.png", readyTags = setOf("pressure-sensors-write-band")) {
        AppBehindDialog(CalibrationStepId.PRESSURE_SENSORS)
    }
    captureScreenWithLogData("med17/knock_med17.png", readyTags = setOf("kfzw-knock-summary")) {
        AppBehindDialog(CalibrationStepId.TORQUE_TIMING, "Knock")
    }
    val chartTitles = listOf(
        "" to "Boost limit",
        "_airflow" to "Airflow of the limit",
        "_power" to "Power of the limit",
    )
    for ((tab, entry) in chartTitles.withIndex()) {
        val (suffix, title) = entry
        val chart = "plsol-limit-chart"
        captureInteractive(
            "med17/plsol${suffix}_med17.png",
            readyTags = setOf(chart, "plsol-view-pills"),
            interact = { scene, frame ->
                scene.awaitCondition(frame, "MED17 Boost Request did not load $title") {
                    scene.allNodes().any { title in it.nodeTexts() } &&
                        scene.allNodes().any { "Logged (WOT)" in it.nodeTexts() }
                }
                val node = scene.taggedNodes().getValue(chart)
                val scroll = generateSequence(node.parent) { it.parent }
                    .firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }
                val offset = node.positionInRoot.y - 160f
                if (offset > 0f) check(scroll(0f, offset))
                scene.awaitCondition(frame, "$title did not scroll into view") { nodes ->
                    (nodes[chart]?.boundsInRoot?.height ?: 0f) >= 330f
                }
            },
        ) {
            MxTApp(carNavState().also {
                it.plsolTab = tab
                it.openStep(CalibrationStepId.BOOST_REQUEST)
            })
        }
    }
    captureLambdaTarget("med17/lambda_target_med17.png", "med17")
    captureScreenWithLogData("draft/fuel_trim_med17_draft.png", height = 1800) {
        AppBehindDialog(CalibrationStepId.FUEL_TRIM)
    }
    for ((name, size, scale) in listOf(
        Triple("1440x1000", 1440 to 1000, 1f),
        Triple("1280x800", 1280 to 800, 1f),
        Triple("1280x800_font1.5", 1280 to 800, 1.5f),
    )) {
        captureScreenWithLogData(
            filename = "narrow/med17_fuel_trim_$name.png",
            width = size.first,
            height = size.second,
            fontScale = scale,
        ) {
            AppBehindDialog(CalibrationStepId.FUEL_TRIM)
        }
    }
    captureFuelTrimGrid(example.logs.first())
    captureDs1LogDetail(example.logs.first())
}

private fun captureLambdaTarget(filename: String, family: String) {
    val field = "lambda-target-input"
    val populatedSeries = if (family == "med17") "Logged" else "Proposed"
    for ((width, height) in listOf(1480 to 1080, 1100 to 800, 1440 to 1000, 2000 to 1100)) {
        captureInteractive(
            filename = if (width == 1480) filename else "narrow/${family}_lambda_target_$width.png",
            width = width,
            height = height,
            readyTags = setOf("lambda-target-page", "lambda-target-chart", "lambda-target-write-band", field),
            interact = { scene, frame ->
                scene.setTagText(field, "0.86", frame)
                scene.awaitCondition(frame, "Lambda Target did not show the populated $family chart") {
                    val labels = scene.allNodes().flatMap { it.nodeTexts() }
                    "Reading logs…" !in labels && populatedSeries in labels
                }
                if (width != 1480) scene.requestFocus(field, frame)
            },
        ) { AppBehindDialog(CalibrationStepId.LAMBDA_TARGET) }
    }
}

/** Select the made-up input in the real New car flow. */
private fun captureMed17NewCar(filename: String, example: Med17ScreenshotExample) {
    print("Capturing $filename (New car)...")
    val customer = projectStore.customers.value.first { it.name == ProjectMigration.CUSTOMER_NAME }
    harnessController.openCustomer(customer.id)
    val folder = File(ProjectStore.appDataDir(), "med17-user-folder").also { it.mkdirs() }
    val binCopy = example.bin.copyTo(File(folder, example.bin.name), overwrite = true)
    example.xdf.copyTo(File(folder, example.xdf.name), overwrite = true)
    val chooser = object : FileChooser {
        override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = binCopy
        override fun save(title: String, suggestedName: String?): File? = null
    }
    val navState = NavigationState().also { it.navigateToNewCar() }
    val scene = Scene(1480, 1080, density = Density(1f)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) {
                CompositionLocalProvider(LocalFileChooser provides chooser) { MxTApp(navState) }
            }
        }
    }
    val frame = intArrayOf(0)
    repeat(15) { scene.render((frame[0]++) * 16_000_000L) }
    scene.clickTag("new-car-choose-bin", frame)
    check(waitFor(timeoutMs = 15_000) {
        scene.render((frame[0]++) * 16_000_000L)
        "new-car-detection" in scene.taggedNodes()
    }) { "$filename did not finish scanning the example BIN" }
    scene.clickTag("new-car-change", frame)
    scene.clickTag("new-car-family-MED17", frame)
    scene.clickTag("new-car-profile-none", frame)
    scene.clickTag("new-car-change", frame)
    scene.setTagText("new-car-name", MED17_EXAMPLE_NAME, frame)
    check(example.xdf.name in scene.taggedNodes().getValue("new-car-definitions-line").nodeTexts().joinToString())
    renderFor(scene, 400) { frame[0]++ }
    val image = scene.render(800_000_000L + frame[0] * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode $filename")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

/** Each Throttle Handoff view in Rev. 1 before its write, and the window field with keyboard focus, per width. */
private fun captureThrottleHandoffLayouts() {
    val window = "kfvpdksd-window-input"
    for ((width, height) in listOf(1100 to 800, 1440 to 900, 2000 to 1100)) {
        for (view in listOf("chart", "primary", "sibling", "focus")) {
            val file = "throttle/${view}_${width}x$height.png"
            captureInteractive(
                filename = file,
                width = width,
                height = height,
                readyTags = setOf(window, "kfvpdksd-write-band"),
                interact = { scene, frame ->
                    check(waitFor(timeoutMs = 15_000) {
                        scene.render((frame[0]++) * 16_000_000L)
                        scene.allNodes().any { "Write 2 maps to Rev. 1" in it.nodeTexts() }
                    }) { "$file has no suggestion for both maps" }
                    if (view == "primary" || view == "sibling") scene.clickTag("kfvpdksd-pill-$view", frame)
                    if (view == "focus") scene.requestFocus(window, frame)
                },
            ) {
                AppBehindDialog(CalibrationStepId.THROTTLE_HANDOFF)
            }
        }
    }
}

/** Each injector view in Rev. 1, before its own write. Light captures include keyboard focus at each supported width. */
private fun captureInjectorsDocumentation() {
    val viewports = if (darkTheme) listOf(1480 to 1080) else listOf(1100 to 800, 1440 to 900, 2000 to 1080)
    val views = listOf("krkte", "tvub", "temin", "fkkvs")
    for ((width, height) in viewports) for (view in views) {
        val file = if (darkTheme) "$view.png" else "injectors/${view}_${width}x$height.png"
        val tab = "fueling-tab-$view"
        captureInteractive(
            filename = file,
            width = width,
            height = height,
            readyTags = setOf(tab, "krkte-write-band"),
            interact = { scene, frame ->
                if (view != "krkte") scene.clickTag(tab, frame)
                when (view) {
                    "krkte" -> scene.setEditableFieldByLabel("Injector Size", "585", frame)
                    "tvub" -> scene.setTagText("fueling-tvub-input", "0.700", frame)
                    "temin" -> scene.setTagText("fueling-temin-input", "0.350", frame)
                    "fkkvs" -> check(waitFor(timeoutMs = 15_000) {
                        scene.render((frame[0]++) * 16_000_000L)
                        "fkkvs-summary" in scene.taggedNodes()
                    }) { "$file did not populate fkkvs-summary" }
                }
                if (!darkTheme) {
                    val action = scene.taggedNodes().getValue(tab).config[SemanticsActions.RequestFocus].action
                    check(action?.invoke() == true) { "$file could not focus $tab" }
                    scene.render((frame[0]++) * 16_000_000L)
                    check(scene.taggedNodes().getValue(tab).config.getOrNull(SemanticsProperties.Focused) == true) {
                        "$file did not retain focus on $tab"
                    }
                }
            },
        ) {
            AppBehindDialog(CalibrationStepId.INJECTORS)
        }
    }
}

private fun awaitWorkflowBin(bin: File) = runBlocking {
    withTimeout(15_000) {
        harnessCalibration.state.first { it.mapSource == bin.absoluteFile && it.tables.isNotEmpty() }
    }
}

private fun applyProfile(profileName: String) {
    val profile = ProfileCatalog.loadBundledProfiles().firstOrNull { it.name == profileName }
        ?: error("Bundled profile not found: $profileName")
    val refusal = harnessWorkspace.applyProfileToCar(profile)
    check(refusal == null) { "Profile '$profileName' refused: $refusal" }
}

// --- Semantics interaction helpers ---

private fun Scene.allNodes(): List<SemanticsNode> =
    semanticsOwners.flatMap { it.getAllSemanticsNodes(mergingEnabled = false) }

private fun Scene.taggedNodes(): Map<String, SemanticsNode> =
    allNodes().mapNotNull { node -> node.config.getOrNull(SemanticsProperties.TestTag)?.let { it to node } }.toMap()

private fun SemanticsNode.nodeTexts(): List<String> = buildList {
    config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
    config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { add(it) }
}

private fun Scene.invokeClick(node: SemanticsNode, frame: IntArray) {
    val onClick = node.config.getOrNull(SemanticsActions.OnClick)?.action
    if (onClick != null) {
        onClick()
        repeat(15) { render((frame[0]++) * 16_000_000L); Thread.sleep(16) }
    } else {
        val center = node.boundsInRoot.center
        tap(this, center.x, center.y, frame)
    }
}

private fun Scene.clickTag(tag: String, frame: IntArray) {
    val node = taggedNodes()[tag]
        ?: error("No semantics node with tag '$tag' (available: ${taggedNodes().keys.sorted().take(30)})")
    invokeClick(node, frame)
}

private fun SemanticsNode.descendants(): List<SemanticsNode> = buildList {
    fun walk(n: SemanticsNode) {
        add(n)
        n.children.forEach(::walk)
    }
    walk(this@descendants)
}

private fun Scene.clickTextInTag(containerTag: String, label: String, frame: IntArray, exact: Boolean = true) {
    val root = taggedNodes()[containerTag]
        ?: error("No container node with tag '$containerTag'")
    val match = root.descendants().firstOrNull { node ->
        node.nodeTexts().any { t ->
            if (exact) t.equals(label, ignoreCase = false) else t.contains(label, ignoreCase = true)
        }
    } ?: error("No text '$label' inside '$containerTag'")
    var target: SemanticsNode? = match
    while (target != null && target.config.getOrNull(SemanticsActions.OnClick) == null) {
        target = target.parent
    }
    invokeClick(target ?: match, frame)
}

private fun Scene.clickText(label: String, frame: IntArray, exact: Boolean = true, occurrence: Int = 0) {
    val matches = allNodes().filter { node ->
        node.nodeTexts().any { t ->
            if (exact) t.equals(label, ignoreCase = false) else t.contains(label, ignoreCase = true)
        }
    }
    check(matches.size > occurrence) {
        "No semantics node matching text '$label' (exact=$exact, occurrence=$occurrence)"
    }
    var target: SemanticsNode? = matches[occurrence]
    while (target != null && target.config.getOrNull(SemanticsActions.OnClick) == null) {
        target = target.parent
    }
    invokeClick(target ?: matches[occurrence], frame)
}

private fun Scene.setTagText(tag: String, text: String, frame: IntArray) {
    val node = taggedNodes()[tag] ?: error("No semantics node with tag '$tag'")
    val setText = checkNotNull(node.config.getOrNull(SemanticsActions.SetText)?.action) {
        "Node '$tag' has no SetText semantics action"
    }
    check(setText(AnnotatedString(text))) { "SetText failed for '$tag'" }
    repeat(10) { render((frame[0]++) * 16_000_000L) }
}

private fun Scene.editableFieldsInOrder(): List<SemanticsNode> =
    allNodes()
        .filter { it.config.getOrNull(SemanticsActions.SetText) != null }
        .sortedWith(compareBy({ (it.boundsInRoot.top / 20f).toInt() }, { it.boundsInRoot.left }))

private fun Scene.setEditableField(index: Int, text: String, frame: IntArray) {
    val fields = editableFieldsInOrder()
    check(index in fields.indices) { "Editable field index $index out of range (${fields.size} fields)" }
    val setText = checkNotNull(fields[index].config.getOrNull(SemanticsActions.SetText)?.action)
    check(setText(AnnotatedString(text))) { "SetText failed at editable field #$index" }
    repeat(8) { render((frame[0]++) * 16_000_000L) }
}

private fun Scene.setEditableFieldByLabel(label: String, text: String, frame: IntArray) {
    val field = editableFieldsInOrder().firstOrNull { node ->
        node.nodeTexts().any { it.contains(label, ignoreCase = true) } ||
            node.children.any { ch -> ch.nodeTexts().any { it.contains(label, ignoreCase = true) } } ||
            (node.parent?.let { p -> p.children.any { ch -> ch.nodeTexts().any { it.contains(label, ignoreCase = true) } } } == true)
    } ?: error("No editable field found near label '$label'")
    val setText = checkNotNull(field.config.getOrNull(SemanticsActions.SetText)?.action)
    check(setText(AnnotatedString(text))) { "SetText failed for label '$label'" }
    repeat(10) { render((frame[0]++) * 16_000_000L) }
}

/** A pointer press and release at ([x], [y]) of a [Scene] drawn at density 1 (px = dp). */
private fun tap(scene: Scene, x: Float, y: Float, frame: IntArray) {
    val at = Offset(x, y)
    scene.sendPointerEvent(PointerEventType.Move, at)
    scene.sendPointerEvent(PointerEventType.Press, at)
    scene.sendPointerEvent(PointerEventType.Release, at)
    repeat(12) { scene.render((frame[0]++) * 16_000_000L); Thread.sleep(16) }
}

/** Renders [content], waits for [readyTags] or [waitMs], runs [interact], settles, and writes [filename]. */
private fun captureInteractive(
    filename: String,
    width: Int = 1480,
    height: Int = 1080,
    waitMs: Long = 2000,
    readyTags: Set<String> = emptySet(),
    loadData: () -> Unit = {},
    interact: (Scene, IntArray) -> Unit = { _, _ -> },
    content: @Composable () -> Unit,
) {
    print("Capturing $filename...")
    loadData()
    val scene = Scene(width, height, density = Density(1f)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) { content() }
        }
    }
    val frame = intArrayOf(0)
    if (readyTags.isNotEmpty()) {
        check(waitFor(timeoutMs = 15_000) {
            scene.render((frame[0]++) * 16_000_000L)
            scene.taggedNodes().keys.containsAll(readyTags)
        }) { "$filename is missing ${readyTags - scene.taggedNodes().keys}" }
    } else {
        renderFor(scene, waitMs) { frame[0]++ }
    }
    interact(scene, frame)
    repeat(30) { scene.render((frame[0]++) * 16_000_000L) }
    val image = scene.render(800_000_000L + frame[0] * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

private fun captureAfterClicks(
    filename: String,
    width: Int,
    height: Int,
    fontScale: Float,
    loadData: () -> Unit,
    interact: (Scene, IntArray) -> Unit,
    content: @Composable () -> Unit
) {
    print("Capturing $filename...")
    loadData()
    val scene = Scene(width, height, density = Density(1f, fontScale)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) { content() }
        }
    }
    val frame = intArrayOf(0)
    renderFor(scene, 6000) { frame[0]++ }
    interact(scene, frame)
    repeat(30) { scene.render((frame[0]++) * 16_000_000L) }
    val image = scene.render(800_000_000L + frame[0] * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

/** The MED17 example draft with a pending Max Load proposal. */
private fun captureMed17TorqueTiming(layoutEvidence: Boolean) {
    val step = CalibrationStepId.TORQUE_TIMING
    val calibration = harnessCalibration.state.value
    val iop = checkNotNull(harnessCalibration.findMap(CalibrationMapSlot.KFMIOP)) {
        "The MED17 example's KFMIOP assignment did not survive opening its draft"
    }
    val source = ecu.registry.EcuModules.forPlatform(EcuPlatform.MED17).physics.normalizeKfmiop(iop.second, iop.first)
    val norms = domain.model.kfmiop.Kfmiop.findAllMdnormMaps(calibration.tables)
    val (definition, norm) = norms.first()
    val nm = norm.zAxis.single().single()
    val count = domain.model.range.RangeCodec.of(definition.zAxis).step
    // Raise by a whole number of normalization counts so the stored torque map stays inside its encoding.
    val requested = source.xAxis.last() * (nm + kotlin.math.ceil(nm * 0.15 / count) * count) / nm - 0.10
    val targetText = String.format(java.util.Locale.ROOT, "%.2f", requested)
    val input = "med17-max-load"
    val tick = "med17-ignition-axis-tick"
    fun capture(filename: String, view: String, width: Int = 1440, height: Int = 1050, focus: String? = null) {
        captureInteractive(
            filename = filename, width = width, height = height,
            readyTags = setOf(input, "torque-timing-write-band"),
            interact = { scene, frame ->
                scene.setTagText(input, targetText, frame)
                scene.awaitTag("med17-monitor-tick", frame)
                val pill = "torque-timing-pill-${view.lowercase()}"
                scene.clickTag(pill, frame)
                check(scene.taggedNodes()[pill]?.config?.getOrNull(SemanticsProperties.Selected) == true) {
                    "$filename did not select $view"
                }
                if (view == "KFZW") {
                    check(waitFor(timeoutMs = 15_000) {
                        scene.render((frame[0]++) * 16_000_000L)
                        listOf("kfzw-input-x_root", "kfzw-switch-x_root").any { it in scene.taggedNodes() }
                    }) {
                        val tags = scene.taggedNodes().keys.filter { it.endsWith("-root") || it.endsWith("_root") || it.startsWith("torque-timing-pill-") }
                        "KFZW ignition load axis row is missing; visible controls: $tags"
                    }
                    val state = scene.taggedNodes().getValue(tick).config.getOrNull(SemanticsProperties.ToggleableState)
                    if (state == androidx.compose.ui.state.ToggleableState.Off) scene.clickTag(tick, frame)
                }
                focus?.let {
                    val tag = if (it == "kfzw-input-x_root" && it !in scene.taggedNodes()) "kfzw-switch-x_root" else it
                    scene.requestFocus(tag, frame)
                }
            },
        ) { AppBehindDialog(step, view) }
    }
    capture("workflow/med17-calibration.png", "KFMIOP")
    capture("med17/kfmirl_med17.png", "KFMIRL")
    capture("med17/kfzw_med17.png", "KFZW")
    capturePedal("med17/pedal_med17.png", "narrow/med17_pedal".takeIf { layoutEvidence })
    if (layoutEvidence) {
        for (width in listOf(1100, 1440, 2000)) {
            capture("narrow/med17_torque_timing_${width}_tick.png", "KFMIOP", width, 1050, tick)
            capture("narrow/med17_torque_timing_${width}_axis.png", "KFZW", width, 1050, "kfzw-input-x_root")
        }
    }
}

private fun captureFuelTrimAxes(logs: List<File>) {
    captureScreenWithLogData(
        "narrow/med17_fuel_trim_axes_no_logs.png", width = 1440, height = 1000,
        readyTags = setOf("fuel-trim-axes", "fuel-trim-view-write-tables"),
    ) { AppBehindDialog(CalibrationStepId.FUEL_TRIM) }

    useLogs(logs)
    val ready = setOf("fuel-trim-axes", "fuel-trim-grid", "fuel-trim-status", "fuel-trim-changed-cells")
    for ((width, height) in listOf(1100 to 850, 1440 to 1000, 2000 to 1100)) {
        val name = if (width == 1440) "med17/fuel_trim_med17.png" else "narrow/med17_fuel_trim_$width.png"
        captureScreenWithLogData(name, width = width, height = height, readyTags = ready) {
            AppBehindDialog(CalibrationStepId.FUEL_TRIM)
        }
    }
    captureInteractive(
        "narrow/med17_fuel_trim_axis_keyboard.png", width = 1100, height = 850, readyTags = ready,
        interact = { scene, frame ->
            val tag = "fuel-trim-axis-load-root"
            val row = checkNotNull(scene.taggedNodes()[tag]) { "$tag is missing" }
            check(row.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true) {
                "The load axis has no focus action"
            }
            repeat(10) { scene.render((frame[0]++) * 16_000_000L) }
            check(scene.taggedNodes()[tag]?.config?.getOrNull(SemanticsProperties.Focused) == true) {
                "The load axis did not take keyboard focus"
            }
        },
    ) { AppBehindDialog(CalibrationStepId.FUEL_TRIM) }

}

/** Fuel Trim grid evidence for the MED17 example draft. */
private fun captureFuelTrimGrid(log: File) {
    println("\n--- Fuel trim grid (narrow/ test captures) ---")
    fun scene(name: String, width: Int, height: Int, fontScale: Float, view: String, cell: Pair<Int, Int>? = null) =
        captureAfterClicks(
            filename = "narrow/med17_fuel_trim_$name.png",
            width = width,
            height = height,
            fontScale = fontScale,
            loadData = { useLogs(listOf(log)) },
            interact = { scene, frame ->
                scene.clickTextInTag("fuel-trim-views", view, frame, exact = false)
                cell?.let { (row, col) -> scene.clickTag("fuel-trim-grid-cell-$row-$col", frame) }
            },
        ) {
            val navState = carNavState()
            navState.openStep(CalibrationStepId.FUEL_TRIM)
            MxTApp(navState)
        }
    for ((name, view) in listOf("r0" to "In Rev", "draft" to "Proposed", "change" to "Change")) {
        scene("grid_${name}_corrected", 1440, 1000, 1f, view, 5 to 5)
    }
    scene("grid_change_too_few", 1440, 1000, 1f, "Change", 5 to 6)
    scene("grid_1280x800", 1280, 800, 1f, "Change")
    scene("inspector_1280_font1.5", 1280, 1250, 1.5f, "Change", 5 to 6)
}

private object Ldrpid {
    val me7Logs = listOf(
        File("example/me7/logs/me7/log_typical_20180722_131032.csv"),
        File("example/me7/logs/me7/log_typical_20200922_105012.csv"),
    )

}

/** LDRPID on the open car's draft with [logs]: clicks "PID gains". */
private fun captureLdrpidPid(filename: String, logs: List<File>) {
    captureInteractive(
        filename = filename,
        width = 1440,
        height = 1400,
        waitMs = 4500,
        loadData = { useLogs(logs) },
        interact = { scene, frame ->
            scene.clickTextInTag("ldrpid-views", "PID gains", frame)
            renderFor(scene, 600) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
    }
}

private fun captureMe7BoostControl(includeViewports: Boolean) {
    captureScreenWithLogData("ldrpid.png") { AppBehindDialog(CalibrationStepId.BOOST_CONTROL) }
    for ((view, filename) in listOf("PID gains" to "ldrpid_pid_gains.png", "Faults" to "ldrpid_faults.png")) {
        captureInteractive(
            filename = filename,
            waitMs = 3500,
            interact = { scene, frame ->
                scene.clickTextInTag("ldrpid-views", view, frame)
                renderFor(scene, 600) { frame[0]++ }
            },
        ) {
            AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
        }
    }
    if (includeViewports) {
        val viewports = listOf(1100 to 800, 1440 to 900, 2000 to 1100)
        for ((w, h) in viewports) {
            captureScreenWithLogData("boost/me7_linearization_${w}x$h.png", width = w, height = h) {
                AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
            }
            for ((view, slug) in listOf("PID gains" to "pid_gains", "Faults" to "faults")) {
                captureInteractive(
                    filename = "boost/me7_${slug}_${w}x$h.png",
                    width = w,
                    height = h,
                    waitMs = 3500,
                    interact = { scene, frame ->
                        scene.clickTextInTag("ldrpid-views", view, frame)
                        renderFor(scene, 600) { frame[0]++ }
                    },
                ) {
                    AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
                }
            }
        }
    }
}

private fun captureMed17BoostControl(includeViewports: Boolean) {
    captureScreenWithLogData("med17/ldrpid_med17.png", readyTags = setOf("ldrpid-chart")) {
        AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
    }
    captureInteractive(
        filename = "med17/ldrpid_pid_gains_med17.png",
        waitMs = 4500,
        interact = { scene, frame ->
            scene.clickTextInTag("ldrpid-views", "PID gains", frame)
            scene.awaitTag("ldrpid-pid-chart", frame)
        },
    ) {
        AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
    }
    if (includeViewports) {
        val viewports = listOf(1100 to 800, 1440 to 900, 2000 to 1100)
        for ((w, h) in viewports) {
            captureScreenWithLogData("boost/med17_linearization_${w}x$h.png", width = w, height = h) {
                AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
            }
            captureInteractive(
                filename = "boost/med17_pid_gains_${w}x$h.png",
                width = w,
                height = h,
                waitMs = 4500,
                interact = { scene, frame ->
                    scene.clickTextInTag("ldrpid-views", "PID gains", frame)
                    renderFor(scene, 600) { frame[0]++ }
                },
            ) {
                AppBehindDialog(CalibrationStepId.BOOST_CONTROL)
            }
        }
    }
}

private fun captureBoostControlOnly() {
    val includeViewports = System.getenv("MXT_BOOST_CONTROL_VIEWPORTS") == "1"
    initProjectStore(File(ProjectStore.appDataDir(), "boost-me7"))
    try {
        captureMe7Documentation(onlyBoostControl = true)
    } finally {
        harnessController.closeCar()
        harnessKoinApp.close()
    }
    if (!includeViewports) {
        initProjectStore(File(ProjectStore.appDataDir(), "boost-med9"))
        try {
            captureOtherPlatform(
                platform = EcuPlatform.MED9,
                dir = "med9",
                carName = "Golf V GTI 2.0 TFSI",
                xdf = File("example/med9/1K090711S.xdf"),
                bin = File("example/med9/MED9_STOCK.bin"),
                profileName = "VW Golf V GTI 2.0 TFSI — MED9.1",
                calibrationSteps = listOf(Triple("ldrpid", CalibrationStepId.BOOST_CONTROL, null)),
                toolsTabs = emptyList(),
            )
        } finally {
            harnessController.closeCar()
            harnessKoinApp.close()
        }

    }
    initProjectStore(File(ProjectStore.appDataDir(), "boost-med17"))
    try {
        captureMed17Documentation(onlyBoostControl = true)
    } finally {
        harnessController.closeCar()
        harnessKoinApp.close()
    }
}

private lateinit var projectStore: ProjectStore
private lateinit var harnessController: AppProjectController
private lateinit var harnessKoinApp: KoinApplication
private lateinit var harnessCalibration: CalibrationRepository
private lateinit var harnessDrafts: DraftRepository
private lateinit var harnessLogs: CarLogLibraryRepository
private lateinit var harnessWorkspace: ProjectWorkspaceRepository
private lateinit var harnessRecorder: RecordingCoordinator
private var harnessSharedAxis = CarSharedAxisWorkspace()

private val logViewports = listOf(1440 to 900, 1280 to 800)

private fun captureLogsAndLogger() {
    println("\n--- Logs and Logger Screenshots (logs/ test captures) ---")
    val car = harnessController.openCar.value ?: error("A car must be open")
    val revision = harnessLogs.defaultRevision(car)?.number ?: error("The car has no revision")
    projectStore.setOnTheCar(car.id, revision)
    check(waitFor { harnessController.openCar.value?.let { harnessLogs.onTheCar(it) } != null })
    useLogs(emptyList())
    projectStore.updateCar(car.id) { it.copy(partNumber = "8D0907551M") }
    check(waitFor { harnessController.openCar.value?.partNumber == "8D0907551M" })

    for ((w, h) in logViewports) {
        captureScreen("logs/logger_before_recording_${w}x$h.png", w, h) {
            MxTApp(NavigationState().also { it.openCarSection(CarSection.Logger) })
        }
    }

    val files = listOf("log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv", "log_typical_20200906_111205.csv")
        .map { File("example/me7/logs/me7/$it") }
    val med9Log = File("example/med9/logs/ldrpid_log.csv")
    harnessLogs.import(car, revision, files + med9Log)
    val first = harnessLogs.list(car.id, revision).first { it.name == files[0].name }
    val otherEcu = harnessLogs.list(car.id, revision).first { it.name == med9Log.name }

    for ((w, h) in logViewports) {
        val size = "${w}x$h"
        captureScreen("logs/revision_logs_$size.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.RevisionLogs(revision)) }) }
        captureScreen("logs/log_detail_$size.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(first.id)) }) }
        captureScreen("logs/log_detail_other_ecu_$size.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(otherEcu.id)) }) }
        captureScreen("logs/revisions_with_logs_$size.png", w, h) { MxTApp(NavigationState().also { it.navigateToCar(CarSection.Revisions) }) }
        for ((name, step) in listOf("ldrpid" to CalibrationStepId.BOOST_CONTROL, "maf" to CalibrationStepId.MAF, "plsol" to CalibrationStepId.BOOST_REQUEST)) {
            captureScreenWithLogData("logs/${name}_logs_$size.png", w, h, loadData = { Thread.sleep(500) }) {
                MxTApp(carNavState().also { it.openStep(step) })
            }
        }
        captureScreen("logs/change_logs_dialog_$size.png", w, h) {
            MxTApp(carNavState().also { it.openStep(CalibrationStepId.BOOST_CONTROL) })
            CompositionLocalProvider(ui.navigation.LocalNavigationState provides null) {
                ui.screens.logs.ChangeLogsDialog(ui.screens.logs.resolveToolLogs(harnessController.openCar.value!!, ui.screens.logs.LogTool.LDRPID, harnessLogs)) {}
            }
        }
    }

    val log = pullsLog(File("example/me7/logs/me7/log_typical_20201016_211141.csv"))
    for ((w, h) in logViewports) {
        val size = "${w}x$h"
        val mock = MockLoggerProcess(replayDelayMs = 40)
        runBlocking { mock.connectWithFile(log) }
        val scene = Scene(w, h, density = Density(1f)) {
            CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
                MxTTheme(darkTheme = darkTheme) {
                    CompositionLocalProvider(ui.screens.logger.LocalLoggerManager provides mock) {
                        MxTApp(NavigationState().also { it.openCarSection(CarSection.Logger) })
                    }
                }
            }
        }
        fun shot(filename: String) {
            repeat(20) { scene.render(it * 16_000_000L) }
            val data = scene.render(320_000_000L).encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode $filename")
            writeImage(filename, data.bytes)
            println("Captured $filename")
        }
        shot("logs/logger_connected_$size.png")
        runBlocking { mock.startLogging() }
        Thread.sleep(1300)
        shot("logs/logger_recording_$size.png")
        Thread.sleep(2500)
        shot("logs/logger_saved_$size.png")
        scene.close()
        endRecording(mock)
    }

    val recorded = harnessLogs.list(car.id, revision).last { it.origin == data.logs.LogOrigin.RECORDED }
    for ((w, h) in logViewports) {
        captureScreen("logs/log_detail_recording_${w}x$h.png", w, h) {
            MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(recorded.id)) })
        }
    }
    captureLogRefresh(files + med9Log, revision)
}

private fun captureLogRefresh(ordinaryLogs: List<File>, revision: Int) {
    val car = checkNotNull(harnessController.openCar.value)
    val folder = File(ProjectStore.appDataDir(), "log-refresh").apply { mkdirs() }
    val wrong = File(folder, "wrong-ecu.csv").apply {
        writeText(buildString {
            appendLine("; MxT Logger Export")
            appendLine("; Log started at: 2020-09-06 09:10:00")
            appendLine("TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,gangi,tans")
            repeat(24) { appendLine("$it,${2500 + 100 * it},95,55,3000,2000,3,22") }
        })
    }
    useLogs(listOf(wrong), replace = false)
    val imported = harnessLogs.list(car.id, revision).single { it.name == wrong.name }
    check(waitFor {
        val current = checkNotNull(harnessController.openCar.value)
        val result = ui.screens.logs.resolveToolLogs(current, ui.screens.logs.LogTool.LDRPID, harnessLogs)
        imported.id in result.otherPlatform
    }) { "The example log's pressure did not produce a platform warning" }

    val ecu = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.ecu")
    for ((width, height) in listOf(1100 to 800, 1440 to 900, 2000 to 1080)) {
        val viewport = "${width}x$height"
        captureScreen("logs/pool_date_picker_$viewport.png", width, height, focusTag = "change-logs-date-from") {
            MxTApp(carNavState().also { it.openStep(CalibrationStepId.BOOST_REQUEST) })
            CompositionLocalProvider(ui.navigation.LocalNavigationState provides null) {
                val current = checkNotNull(harnessController.openCar.value)
                ui.screens.logs.ChangeLogsDialog(
                    ui.screens.logs.resolveToolLogs(current, ui.screens.logs.LogTool.PLSOL, harnessLogs),
                ) {}
            }
        }
        captureScreen("logs/platform_revision_$viewport.png", width, height) {
            MxTApp(NavigationState().also { it.navigateToCar(CarSection.Revisions) })
        }
        captureLoggerTab(
            "logs/logger_step_channels_$viewport.png", "logger-edit-signals", "logger-ecu-choose",
            width = width, height = height, ecu = ecu,
        )
    }
    useLogs(ordinaryLogs)
}

private fun pullsLog(log: File): File {
    val lines = log.readLines(Charsets.ISO_8859_1)
    val namesAt = lines.indexOfFirst { it.startsWith("TimeStamp") }
    val names = lines[namesAt].split(",").map { it.trim() }
    val template = lines.last { it.isNotBlank() }.split(",")
    val runs = listOf(listOf(20, 2000, 150, 90), listOf(5, 4000, 0, 0), listOf(20, 2500, 150, 85), listOf(12, 3000, 50, 100), listOf(15, 2000, 60, 80), listOf(8, 2000, 60, 95))
    val out = lines.take(namesAt + 3).toMutableList()
    var i = 0
    for ((rows, start, step, throttle) in runs) for (k in 0 until rows) {
        val cells = template.toMutableList()
        cells[0] = "%.3f".format(Locale.ROOT, i++ * 0.05)
        cells[names.indexOf("nmot")] = (start + k * step).toString()
        cells[names.indexOf("wdkba")] = throttle.toString()
        cells[names.indexOf("gangi")] = "3"
        out += cells.joinToString(",")
    }
    return File.createTempFile("pulls", ".csv").also { it.deleteOnExit(); it.writeText(out.joinToString("\n") + "\n", Charsets.ISO_8859_1) }
}

private fun captureDs1LogDetail(ds1: File) {
    println("\n--- DS1 Log detail (logs/ test captures) ---")
    val car = harnessController.openCar.value ?: error("A car must be open")
    val revision = harnessLogs.defaultRevision(car)?.number ?: error("The car has no revision")
    projectStore.setOnTheCar(car.id, revision)
    check(waitFor { harnessController.openCar.value?.let { harnessLogs.onTheCar(it) } != null })
    useLogs(listOf(ds1))
    val log = harnessLogs.list(car.id, revision).single()
    val fields = ds1.readLines(Charsets.ISO_8859_1).first().split(",")
    val rawVin = fields[1].trim()
    val flashName = fields[4].trim().removePrefix("Last flash:").trim().replace('\\', '/').substringAfterLast('/')
    ui.screens.logs.LogPrivacy.maskPrivateValues = true
    try {
        for ((w, h) in logViewports) {
            captureScreen("logs/log_detail_ds1_masked_${w}x$h.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(log.id)) }) }
        }
        projectStore.updateCar(car.id) { c ->
            c.copy(
                vin = Car.normalizeVin(rawVin),
                revisions = c.revisions.map { if (it.number == revision) it.copy(sourceFileName = flashName) else it },
            )
        }
        check(waitFor { harnessController.openCar.value?.vin == Car.normalizeVin(rawVin) })
        for ((w, h) in logViewports) {
            captureScreen("logs/log_detail_ds1_matched_${w}x$h.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(log.id)) }) }
        }
    } finally {
        ui.screens.logs.LogPrivacy.maskPrivateValues = false
    }
}

private fun waitFor(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (condition()) return true
        Thread.sleep(50)
    }
    return condition()
}

private fun deleteFileWindowsSafe(file: File): Boolean {
    if (!file.exists()) return true
    file.setWritable(true)
    repeat(30) { attempt ->
        try {
            if (java.nio.file.Files.deleteIfExists(file.toPath()) || !file.exists()) return true
        } catch (_: Exception) {
        }
        if (attempt == 2) System.gc()
        Thread.sleep(200)
    }
    file.delete()
    return !file.exists()
}

private fun deleteTreeWindowsSafe(root: File) {
    if (!root.exists()) return
    root.walkBottomUp().forEach { f ->
        f.setWritable(true)
        deleteFileWindowsSafe(f)
    }
}

private fun useLogs(files: List<File>, replace: Boolean = true) {
    val car = harnessController.openCar.value ?: error("A car must be open")
    val revision = harnessLogs.defaultRevision(car)?.number ?: error("The car has no revision")
    if (replace) {
        projectStore.revisionLogDir(car.id, revision).listFiles()?.forEach { deleteFileWindowsSafe(it) }
    }
    harnessLogs.import(car, revision, files).forEach {
        check(it is data.logs.ImportResult.Imported || (it is data.logs.ImportResult.AlreadyIn && it.revision == revision)) {
            "The car ${car.name} (${car.family}) did not take a log for its screenshots: $it"
        }
    }
}

private fun logFiles(dir: String): List<File> =
    File(dir).listFiles()?.filter { it.isFile && it.name.endsWith(".csv", ignoreCase = true) }?.sortedBy { it.name }.orEmpty()

private fun openDraft(): DraftCar {
    val car = harnessController.openCar.value ?: error("No car is open for the draft scenes")
    val draftCar = DraftCar(car.id, projectStore.carDir(car.id))
    val draft = harnessDrafts.create(draftCar)
    harnessDrafts.open(draftCar)
    val deadline = System.currentTimeMillis() + 60_000
    while (System.currentTimeMillis() < deadline &&
        !(harnessCalibration.state.value.mapSource == draft.binFile && harnessCalibration.state.value.tables.isNotEmpty())
    ) Thread.sleep(100)
    check(harnessCalibration.state.value.mapSource == draft.binFile) { "The draft's BIN was not parsed" }
    return draftCar
}

private fun initProjectStore(root: File = ProjectStore.appDataDir()) {
    deleteTreeWindowsSafe(root)
    projectStore = ProjectStore(root)
    harnessController = AppProjectController(projectStore)
    harnessSharedAxis = CarSharedAxisWorkspace()
    val sharedAxisOverride = module {
        scope<CarScopeOwner> {
            scoped<SharedAxisWorkspace> { harnessSharedAxis }
        }
    }
    harnessKoinApp = MxTKoin.createApplication(
        modules = listOf(
            mxTStoreAppModule(controller = harnessController, uiPreferences = InMemoryUiPreferencesStore()),
            sharedAxisOverride,
        ),
        allowOverride = true,
    )
    harnessCalibration = harnessKoinApp.koin.get()
    harnessDrafts = harnessKoinApp.koin.get()
    harnessLogs = harnessKoinApp.koin.get()
    harnessWorkspace = harnessKoinApp.koin.get()
    harnessRecorder = harnessKoinApp.koin.get()
    harnessController.addCustomer(ProjectMigration.CUSTOMER_NAME)
    harnessController.addCustomer("Customer B")
}

private fun openCarWithFiles(
    customerName: String,
    carName: String,
    family: EcuPlatform,
    bin: File?,
    xdf: File?,
    importTune: Boolean = false,
    partNumber: String? = null,
    setup: CarSetup = CarSetup(),
    profileName: String? = null,
) {
    val customer = projectStore.customers.value.first { it.name == customerName }
    val defs = CarDefinitions(xdf = xdf?.absolutePath)
    val car = if (bin != null && bin.isFile) {
        harnessController.createCar(
            customerId = customer.id,
            name = carName,
            family = family,
            stockBin = bin,
            definitions = defs,
            profileName = profileName,
            partNumber = partNumber,
            workingBin = bin,
            setup = setup,
        )
    } else {
        harnessController.createCarWithoutBin(
            customerId = customer.id,
            name = carName,
            family = family,
            workingBin = null,
            definitions = defs,
            profileName = profileName,
            partNumber = null,
            setup = setup,
        )
    }
    if (importTune) {
        projectStore.importRevision(
            car.id, File("example/me7/bin/8D0907551M-0002.bin"), "Test tune", java.time.LocalDate.of(2026, 1, 2), onTheCar = true,
        )
    }
    harnessController.openCustomer(customer.id)
    harnessController.openCar(car.id)
}

private fun captureNewCarDetected(filename: String, carName: String? = null) {
    print("Capturing $filename (BIN chosen)...")
    val folder = File(ProjectStore.appDataDir(), "user-folder").also { it.mkdirs() }
    val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(folder, "8D0907551M-0002.bin"), overwrite = true)
    File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(folder, "8D0907551M-20190711.xdf"), overwrite = true)
    val chooser = object : FileChooser {
        override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = bin
        override fun save(title: String, suggestedName: String?): File? = null
    }
    val navState = NavigationState().also { it.navigateToNewCar() }
    val scene = Scene(1480, 1080, density = Density(1f)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) { CompositionLocalProvider(LocalFileChooser provides chooser) { MxTApp(navState) } }
        }
    }
    val frame = intArrayOf(0)
    repeat(15) { scene.render((frame[0]++) * 16_000_000L) }
    scene.clickTag("new-car-choose-bin", frame)
    check(waitFor(timeoutMs = 15_000) {
        scene.render((frame[0]++) * 16_000_000L)
        "new-car-detection" in scene.taggedNodes() && "new-car-name" in scene.taggedNodes()
    }) { "$filename did not finish BIN detection" }
    renderFor(scene, 500) { frame[0]++ }
    if (carName != null) {
        scene.setTagText("new-car-name", carName, frame)
    }
    val image = scene.render(600_000_000L + frame[0] * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

private fun autoSelectMap(slot: CalibrationMapSlot, keyword: String) {
    val match = harnessCalibration.state.value.tables.firstOrNull {
        val name = it.first.tableName
        val desc = it.first.tableDescription
        !name.startsWith("Axis:", ignoreCase = true) &&
            (name.contains(keyword, ignoreCase = true) || desc.contains(keyword, ignoreCase = true))
    }
    if (match != null) {
        harnessCalibration.selectMap(slot, match.first)
        println("  Selected map: ${match.first.tableName}")
    } else {
        println("  WARNING: No map found for keyword '$keyword'")
    }
}

private fun captureScreen(
    filename: String,
    width: Int = 1480,
    height: Int = 1080,
    focusTag: String? = null,
    content: @Composable () -> Unit
) {
    print("Capturing $filename...")
    val scene = Scene(width, height, density = Density(1f)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) { content() }
        }
    }
    repeat(20) { scene.render(it * 16_000_000L) }
    val image = if (focusTag == null) scene.render(320_000_000L) else {
        val frame = intArrayOf(20)
        scene.clickTag(focusTag, frame)
        scene.render(frame[0] * 16_000_000L)
    }
    val data = image.encodeToData(EncodedImageFormat.PNG)
        ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

private fun captureScreenWithLogData(
    filename: String,
    width: Int = 1480,
    height: Int = 1080,
    fontScale: Float = 1f,
    loadData: () -> Unit = {},
    readyTags: Set<String> = emptySet(),
    content: @Composable () -> Unit
) {
    print("Capturing $filename (with log data)...")
    loadData()
    val scene = Scene(width, height, density = Density(1f, fontScale)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) { content() }
        }
    }
    var frame = 0
    if (readyTags.isEmpty()) {
        renderFor(scene, 4500) { frame++ }
    } else {
        check(waitFor(timeoutMs = 15_000) {
            scene.render((frame++) * 16_000_000L)
            scene.taggedNodes().keys.containsAll(readyTags)
        }) { "$filename is missing ${readyTags - scene.taggedNodes().keys}" }
    }
    repeat(40) { scene.render((frame++) * 16_000_000L) }
    val image = scene.render(800_000_000L + frame * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG)
        ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

private fun renderFor(scene: Scene, millis: Long, next: () -> Int) {
    val end = System.currentTimeMillis() + millis
    while (System.currentTimeMillis() < end) {
        scene.render(next() * 16_000_000L)
        Thread.sleep(16)
    }
}

private fun captureScreenWithTwoPhaseLogData(
    filename: String,
    width: Int = 1480,
    height: Int = 1080,
    loadPhase1: () -> Unit,
    loadPhase2: () -> Unit,
    content: @Composable () -> Unit
) {
    print("Capturing $filename (with log data)...")
    loadPhase1()
    val scene = Scene(width, height, density = Density(1f)) {
        CompositionLocalProvider(LocalMxTKoin provides harnessKoinApp.koin) {
            MxTTheme(darkTheme = darkTheme) { content() }
        }
    }
    var frame = 0
    renderFor(scene, 2500) { frame++ }
    loadPhase2()
    renderFor(scene, 3500) { frame++ }
    val image = scene.render(720_000_000L + frame * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG)
        ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

private fun awaitParsed() {
    runBlocking { harnessCalibration.state.first { it.tables.isNotEmpty() } }
    var size = -1
    var stable = 0
    while (stable < 3) {
        Thread.sleep(500)
        val now = harnessCalibration.state.value.tables.size
        stable = if (now == size) stable + 1 else 0
        size = now
    }
}

private fun captureOtherPlatform(
    platform: EcuPlatform,
    dir: String,
    carName: String,
    xdf: File,
    bin: File,
    profileName: String,
    calibrationSteps: List<Triple<String, CalibrationStepId, String?>>,
    toolsTabs: List<ToolsTab>,
) {
    println("\n--- ${platform.name} Screenshots ---")
    check(xdf.isFile && bin.isFile) { "Example files for ${platform.name} are missing: $xdf, $bin" }
    harnessController.closeCar()
    openCarWithFiles(
        customerName = ProjectMigration.CUSTOMER_NAME,
        carName = carName,
        family = platform,
        bin = bin,
        xdf = xdf,
    )
    awaitParsed()
    println("${platform.name} BIN parsed: ${harnessCalibration.state.value.tables.size} maps loaded")
    applyProfile(profileName)

    captureSetup("$dir/configuration_$dir.png")
    val logs = when (platform) {
        EcuPlatform.MED9 -> logFiles("example/med9/logs").also { check(it.isNotEmpty()) }
        EcuPlatform.MOTRONIC -> listOf(writeMotronicIllustrativeLog())
        else -> error("No public log inputs for $platform")
    }
    openDraft()
    useLogs(logs)
    if (platform == EcuPlatform.MED9 && calibrationSteps.any { it.second == CalibrationStepId.ALPHA_N }) {
        // The public definition has neither KFURL nor KFPRG. Setup shows what is needed for the VE step.
        captureSetup("med9/ve_model_med9.png", showInventory = true)
    }
    calibrationSteps.forEach { (name, step, view) ->
        val filename = "$dir/${name}_$dir.png"
        if (step == CalibrationStepId.BOOST_CONTROL && view == "PID gains") {
            captureInteractive(filename, readyTags = setOf("ldrpid-views"), interact = { scene, frame ->
                scene.clickTextInTag("ldrpid-views", view, frame)
                scene.awaitTag("ldrpid-pid-chart", frame)
            }) { AppBehindDialog(step) }
        } else if (platform == EcuPlatform.MOTRONIC && step == CalibrationStepId.MAF) {
            captureScreenWithLogData(filename) {
                MxTApp(carNavState().also {
                    it.mafTab = 1
                    it.openStep(CalibrationStepId.MAF)
                })
            }
        } else {
            captureScreenWithLogData(filename) { AppBehindDialog(step, view) }
        }
    }
    toolsTabs.forEach { tab ->
        captureScreen("$dir/tools_${tab.name.lowercase()}_$dir.png") {
            MxTApp(NavigationState().also { it.navigateToTools(tab) })
        }
    }
}

private fun captureSetup(filename: String, showInventory: Boolean = false) {
    captureInteractive(
        filename,
        readyTags = setOf("config-map-count", "setup-car-name"),
        interact = { scene, frame ->
            scene.awaitCondition(frame, "Setup did not show its BIN check") { nodes ->
                nodes["config-map-count"]?.nodeTexts().orEmpty().any { it.endsWith("read and written back") } ||
                    "config-map-check-unavailable" in nodes
            }
            if (showInventory) {
                val plate = scene.taggedNodes().getValue("config-maps-in-definition")
                val scroll = generateSequence(plate.parent) { it.parent }
                    .firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }
                check(scroll(0f, (plate.positionInRoot.y - 40f).coerceAtLeast(0f)))
            }
        },
    ) { MxTApp(NavigationState().also { it.navigateToCar(CarSection.Setup) }) }
}

/** The public AGU example has no paired logs. These rows illustrate the closed-loop and airflow views. */
private fun writeMotronicIllustrativeLog(): File =
    File(ProjectStore.appDataDir(), "motronic-illustrative.csv").apply {
        bufferedWriter().use { csv ->
            csv.appendLine("Logfile created by ME7-Logger format (MxT illustrative example)")
            csv.appendLine("TIME,nmot,fr_w,fra_w,uhfm_w,mshfm_w,msdk_w,wdkba,B_lr,lamsbg_w,ti_w,rl_w")
            for (i in 0 until 360) {
                val band = i / 60
                val maf = 12.0 + band * 7.0 + i % 60 * 0.01
                csv.appendLine(
                    listOf(i / 20.0, 1650 + band * 390 + i % 60, 1.035, 1.009, 1.2 + band * 0.28,
                        maf, maf * 0.96, 12 + band * 3, 1, 1.0, 2.2 + band * 0.4, 2.9 + band * 0.4)
                        .joinToString(","),
                )
            }
        }
    }

/** Dialogs and status-line test captures (dialogs/write_confirmation.png is captured live from KFMIOP on draft R1). */
private fun captureTestDialogs() {
    val defs = harnessCalibration.state.value.tables.map { it.first }
        .filter { !it.tableName.startsWith("Axis:", ignoreCase = true) }
    check(defs.isNotEmpty()) { "ME7 definitions are not loaded" }
    val krkte = defs.firstOrNull { it.tableName.contains("KRKTE", ignoreCase = true) }

    captureScreen("dialogs/map_picker.png") {
        AppBehindDialog(CalibrationStepId.INJECTORS)
        MapPickerDialog(
            title = "Select KRKTE",
            tableDefinitions = defs,
            initialValue = krkte,
            onSelected = {},
            onDismiss = {}
        )
    }
    captureScreen("dialogs/write_confirmation_plain.png") {
        AppBehindDialog(CalibrationStepId.TORQUE_TIMING, "KFZW")
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Write KFZW") },
            text = { SharedAxisConfirmationText("Write KFZW to the binary?", emptyList(), false) },
            confirmButton = { TextButton(onClick = {}) { Text("Yes") } },
            dismissButton = { TextButton(onClick = {}) { Text("No") } }
        )
    }
    captureScreen("dialogs/write_status.png", width = 900, height = 420) {
        Column(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            WriteStatusLine(BinWriteStatus.Success)
            WriteStatusLine(
                BinWriteStatus.Error(
                    "the new breakpoints would overwrite an axis that is shared with other maps; " +
                        "write them together or leave the axis alone, and confirm each affected map " +
                        "before the file is touched again"
                )
            )
            BoundedWriteStatusLine(
                BinWriteStatus.Error(defs.take(12).joinToString("; ") { "cell in ${it.tableName} is above its maximum" }),
                maxHeight = 80.dp
            )
        }
    }
}

private fun carNavState(): NavigationState =
    NavigationState(initialEcuPlatform = harnessController.openCar.value?.family)

/** The timing page with KFZW on it. */
private fun timingState() = carNavState().also {
    it.openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
}

/**
 * The Pedal tab with its line moved: the capture's picture, and the same page at the three widths with a knob focused.
 */
private fun capturePedal(filename: String, layoutPrefix: String?) {
    val step = CalibrationStepId.TORQUE_TIMING
    fun capture(file: String, width: Int, height: Int, focus: String? = null) = captureInteractive(
        filename = file, width = width, height = height,
        readyTags = setOf("pedal-view", "pedal-write-band"),
        interact = { scene, frame ->
            scene.awaitTag("pedal-response", frame)
            val speeds = scene.taggedNodes().keys.filter { it.startsWith("pedal-boost-from-") }
                .sortedBy { it.removePrefix("pedal-boost-from-").toDouble() }
            for (tag in speeds.drop(1).take(3)) scene.setTagText(tag, "30", frame)
            scene.setTagText("pedal-response", "20", frame)
            // Where it is offered off, as on ME7, the picture shows it ticked; on MED17 it comes on by itself.
            scene.taggedNodes()["pedal-monitor-tick"]
                ?.takeIf { it.config.getOrNull(SemanticsProperties.ToggleableState) == androidx.compose.ui.state.ToggleableState.Off }
                ?.let { scene.clickTag("pedal-monitor-tick", frame) }
            focus?.let { scene.requestFocus(it, frame) }
        },
    ) { AppBehindDialog(step, "Pedal") }
    capture(filename, 1480, 1080)
    if (layoutPrefix != null) for (width in listOf(1100, 1440, 2000)) {
        capture("${layoutPrefix}_$width.png", width, if (width == 1100) 800 else 1080, "pedal-response")
    }
}

private fun captureTorqueTimingTables(layoutEvidence: Boolean = false) {
    val car = checkNotNull(harnessController.openCar.value)
    val step = CalibrationStepId.TORQUE_TIMING
    val field = "kfmiop-target-boost-pressure"
    fun capture(file: String, view: String, tag: String) = captureInteractive(
        filename = file, readyTags = setOf(tag),
    ) { AppBehindDialog(step, view) }
    try {
        harnessController.updateCarSetup(car.id) { setup ->
            setup.copy(hardware = setup.hardware.copy(mapSensorRangeMbar = 3000.0, mapSensor = mapSensorPointsForRange(3000.0)))
        }
        capture("workflow/me7-calibration.png", "KFMIOP", "kfmiop-output-root")
        capture("kfmirl.png", "KFMIRL", "kfmirl-calculated-root")
        capture("kfzwop.png", "KFZWOP", "kfzwop-calculated-root")
        capture("kfzw.png", "KFZW", "kfzw-calculated-root")
        capturePedal("pedal.png", "narrow/pedal".takeIf { layoutEvidence })
        captureInteractive(
            filename = "dialogs/write_confirmation.png",
            readyTags = setOf("kfmiop-output-root"),
            interact = { scene, frame ->
                scene.clickTextInTag("torque-timing-write-band", "to Rev.", frame, exact = false)
                scene.awaitTag("write-confirm-yes", frame)
            },
        ) { AppBehindDialog(step, "KFMIOP") }
        captureInteractive(
            filename = "kfmiop_monitor_follower.png",
            readyTags = setOf("torque-monitor-include-offset"),
            interact = { scene, frame ->
                scene.clickTag("torque-monitor-include-offset", frame)
                val tag = "torque-monitor-kfmi_um-calculated-root"
                scene.awaitTag(tag, frame)
                val table = scene.taggedNodes().getValue(tag)
                val scroll = generateSequence(table.parent) { it.parent }
                    .firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }
                check(scroll(0f, table.positionInRoot.y - 185f))
            },
        ) { AppBehindDialog(step, "KFMIOP") }
        if (layoutEvidence) {
            for (width in listOf(1100, 1440, 2000)) {
                captureInteractive(
                    filename = "narrow/torque_timing_${width}.png", width = width, height = if (width == 1100) 800 else 1080,
                    readyTags = setOf(field, "kfmiop-output-root"),
                    interact = { scene, frame -> scene.requestFocus(field, frame) },
                ) { AppBehindDialog(step, "KFMIOP") }
            }
        }
    } finally {
        harnessController.updateCarSetup(car.id) { it.copy(hardware = car.setup.hardware, settings = car.setup.settings) }
    }
}

@Composable
private fun AppBehindDialog(step: CalibrationStepId, view: String? = null) {
    val navState = carNavState()
    navState.openStep(step, view)
    MxTApp(navState)
}

private fun captureVeModelAndAlphaN() {
    // VE Model (the measured heatmap and a calculated map, with R0's logs)
    captureScreenWithLogData("ve_model.png") { AppBehindDialog(CalibrationStepId.VE_MODEL) }
    captureInteractive(
        filename = "ve_model_kfurl.png",
        waitMs = 3500,
        interact = { scene, frame ->
            scene.clickTag("vemodel-view-kfurl", frame)
            renderFor(scene, 600) { frame[0]++ }
        },
    ) {
        AppBehindDialog(CalibrationStepId.VE_MODEL)
    }

    // Alpha-N: WDKUGDN beside the file's, and below it MAF vs throttle model (with R0's logs)
    captureScreenWithLogData("wdkugdn.png", readyTags = setOf("alphan-diagnostic-result")) {
        AppBehindDialog(CalibrationStepId.ALPHA_N)
    }
    captureScreenWithLogData("alpha_n.png", height = 1700, readyTags = setOf("alphan-diagnostic-result")) {
        AppBehindDialog(CalibrationStepId.ALPHA_N)
    }
    captureDisplacement("displacement.png", 1480)
}

private fun captureAirModelFocus(name: String, step: CalibrationStepId, tag: String, width: Int) {
    val ready = if (step == CalibrationStepId.VE_MODEL) "vemodel-view-kfurl" else "alphan-diagnostic-result"
    captureInteractive(
        filename = "narrow/${name}_$width.png",
        width = width,
        readyTags = setOf(tag, ready),
        interact = { scene, frame ->
            if (step == CalibrationStepId.VE_MODEL) {
                scene.clickTag(tag, frame)
                scene.awaitTag("vemodel-kfurl-calculated-root", frame)
            }
            scene.requestFocus(tag, frame)
        },
    ) { AppBehindDialog(step) }
}

private fun captureDisplacement(filename: String, width: Int, focus: Boolean = false) {
    val car = checkNotNull(harnessController.openCar.value)
    val field = "displacement-litres"
    try {
        captureInteractive(
            filename = filename,
            width = width,
            readyTags = setOf(field, "displacement-kumsrl", "displacement-kisrm"),
            interact = { scene, frame ->
                scene.setTagText(field, "3.0", frame)
                check(waitFor(timeoutMs = 15_000) {
                    scene.render((frame[0]++) * 16_000_000L)
                    scene.allNodes().any { "Write 2 maps to Rev. 1" in it.nodeTexts() }
                }) { "Displacement did not offer both constants" }
                if (focus) scene.requestFocus(field, frame)
            },
        ) { AppBehindDialog(CalibrationStepId.DISPLACEMENT) }
    } finally {
        harnessController.updateCarSetup(car.id) { it.copy(settings = car.setup.settings, hardware = car.setup.hardware) }
    }
}

private fun Scene.awaitTag(tag: String, frame: IntArray) {
    check(waitFor(timeoutMs = 15_000) {
        render((frame[0]++) * 16_000_000L)
        tag in taggedNodes()
    }) { "Missing $tag" }
}

private fun Scene.awaitCondition(
    frame: IntArray,
    problem: String,
    condition: (Map<String, SemanticsNode>) -> Boolean,
) {
    check(waitFor(timeoutMs = 15_000) {
        render((frame[0]++) * 16_000_000L)
        condition(taggedNodes())
    }) { problem }
}

private fun Scene.requestFocus(tag: String, frame: IntArray) {
    val request = taggedNodes().getValue(tag).config.getOrNull(SemanticsActions.RequestFocus)?.action
    check(request?.invoke() == true) { "Could not focus $tag" }
    check(waitFor(timeoutMs = 15_000) {
        render((frame[0]++) * 16_000_000L)
        taggedNodes().getValue(tag).config.getOrNull(SemanticsProperties.Focused) == true
    }) { "$tag did not take focus" }
}

private fun captureIntakeTemp() {
    // Intake Temp: the two charts, the five tables and the one write band
    captureScreenWithLogData("me7_intake_temp.png") { AppBehindDialog(CalibrationStepId.INTAKE_TEMP) }
    captureInteractive(
        filename = "me7_intake_temp_kftarx.png",
        readyTags = setOf("iat-KFTARX-root"),
        interact = { scene, frame ->
            val panel = scene.taggedNodes().getValue("iat-panel-KFTARX")
            val scroll = generateSequence(panel.parent) { it.parent }
                .firstNotNullOf { it.config.getOrNull(SemanticsActions.ScrollBy)?.action }
            val distance = (panel.positionInRoot.y - 180f).coerceAtLeast(0f)
            if (distance > 0f) check(scroll(0f, distance))
            renderFor(scene, 600) { frame[0]++ }
            val result = scene.taggedNodes().getValue("iat-KFTARX-root")
            check(result.boundsInRoot.height > 0f) { "KFTARX proposal is outside the capture" }
        },
    ) { AppBehindDialog(CalibrationStepId.INTAKE_TEMP) }
}

private fun captureKitGallery() {
    captureScreen("components/gallery.png", width = 1180, height = 1180) { ComponentGallery() }
    for (width in listOf(1100, 1440, 2000)) {
        captureScreen("components/kit_${width}.png", width = width, height = 540) {
            ScreenGround(Modifier.fillMaxSize()) { KitGallery(focusSwitch = true) }
        }
    }
}

@Composable
private fun ComponentGallery() {
    var tab by remember { mutableStateOf(0) }
    var segment by remember { mutableStateOf("Option A") }
    var text by remember { mutableStateOf("") }
    ScreenGround(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Kicker("Kicker", trailing = { TqChip("Tier", ChipKind.Warn, small = true) })
            Text("Display small", style = TqTheme.typography.displaySmall, color = TqTheme.colors.text)
            Text("Headline large", style = TqTheme.typography.headlineLarge, color = TqTheme.colors.text)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ChipKind.entries.forEach { TqChip("Label", it) }
                ChipKind.entries.forEach { TqChip("Label", it, small = true) }
                StatusKind.entries.forEach { StatusDot(it) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                PlateVariant.entries.forEach { variant ->
                    Plate(modifier = Modifier.weight(1f), variant = variant) {
                        Kicker(variant.name)
                        Text("Plate heading", style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
                        Text("Body text on a plate.", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                TqPrimaryButton("Label", onClick = {})
                TqPrimaryButton("Label", onClick = {}, small = true)
                TqPrimaryButton("Disabled", onClick = {}, enabled = false)
                TqOutlineButton("Label", onClick = {})
                TqOutlineButton("Label", onClick = {}, small = true)
                TqOutlineButton("Disabled", onClick = {}, enabled = false)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                TqPillField(text, { text = it }, modifier = Modifier.weight(1f), placeholder = "Placeholder")
                TqSearchField(text, { text = it }, modifier = Modifier.weight(1f), placeholder = "Search")
            }
            TqTabStrip {
                listOf("Tab one", "Tab two", "Tab three").forEachIndexed { i, label ->
                    TqTab(label, tab == i, onClick = { tab = i }, trailing = if (i == 2) ({ TqChip("Tag", ChipKind.Bad, small = true) }) else null)
                }
            }
            TqSegmented(listOf("Option A", "Option B", "Option C"), segment, { segment = it }, { it })
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(modifier = Modifier.width(TqNavDefaults.Width).background(TqTheme.colors.nav.copy(alpha = 0.92f)).padding(8.dp)) {
                    NavRailItem("Item selected", selected = true, onClick = {})
                    NavRailItem("Item", selected = false, onClick = {})
                    NavRailSubItem("Sub-item selected", selected = true, onClick = {})
                    NavRailSubItem("Sub-item", selected = false, onClick = {})
                }
                Plate(modifier = Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) {
                    Row {
                        TqTableHeaderCell("Name", Modifier.weight(1f))
                        TqTableHeaderCell("Value", Modifier.weight(1f), numeric = true)
                    }
                    TqTableRowDivider()
                    Row {
                        TqTableCell("Row one", Modifier.weight(1f))
                        TqTableCell("12.34", Modifier.weight(1f), numeric = true)
                    }
                    TqTableRowDivider()
                    Row {
                        TqTableCell("Row two", Modifier.weight(1f))
                        TqTableCell("0.50", Modifier.weight(1f), numeric = true)
                    }
                }
            }
            KitGallery()

        }
    }
}

@Composable
private fun KitGallery(focusSwitch: Boolean = false) {
    val baseline = remember {
        Map3d(arrayOf(2000.0, 3000.0, 4000.0), arrayOf(60.0, 100.0),
            arrayOf(arrayOf(12.0, 15.0, 18.0), arrayOf(24.0, 28.0, 33.0)))
    }
    var proposed by remember { mutableStateOf(Map3d(baseline).apply {
        zAxis[0][0] = 14.0
        zAxis[0][2] = 19.0
        zAxis[1][1] = 30.0
    }) }
    val focus = remember { FocusRequester() }
    var enabled by remember { mutableStateOf(true) }
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Plate(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Speed limit", color = TqTheme.colors.text)
                TqSwitch(enabled, { enabled = it }, Modifier.focusRequester(focus), changed = true)
                TqSwitch(false, {}, enabled = false)
            }
            OriginalAndCalculated(
                "KFMIRL", baseline, proposed,
                onEdited = { proposed = it },
                onReset = { proposed = baseline },
                tag = "gallery-map",
                modifier = Modifier.fillMaxWidth().height(120.dp),
                edits = CellEdits.between(baseline, proposed),
            )
        }
        TqEmptyState("KFWDKMSN is not in this definition", actionLabel = "Open Setup", onAction = {})
    }
    LaunchedEffect(focusSwitch) { if (focusSwitch) focus.requestFocus() }
}
