@file:OptIn(ExperimentalComposeUiApi::class)

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.parser.afrlog.AfrLogParser
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.me7log.*
import data.parser.xdf.XdfParser
import data.preferences.MapPreference
import data.preferences.bin.BinFilePreferences
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfpbrk.KfpbrkPreferences
import data.preferences.kfpbrknw.KfpbrknwPreferences
import data.preferences.kfvpdksd.KfvpdksdPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.krkte.KrktePreferences
import data.preferences.rkw.RkwPreferences
import data.contract.Me7LogFileContract
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.wdkugdn.WdkugdnPreferences
import data.preferences.xdf.XdfFilePreferences
import data.logger.MockLoggerProcess
import data.logs.ProjectAccess
import data.project.Car
import data.project.CurrentProject
import data.project.ProjectMigration
import data.project.ProjectStore
import data.project.draft.DraftCar
import data.project.draft.Drafts
import ui.screens.draft.FinishDraftDialog
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import ui.components.FileChooser
import ui.components.LocalFileChooser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import data.model.StabilityLevel
import data.parser.xdf.SharedAxisQuery
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import ui.components.tq.TqNavDefaults
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSearchField
import ui.components.tq.TqSegmented
import ui.components.tq.TqTab
import ui.components.tq.TqTabStrip
import ui.components.tq.TqTableCell
import ui.components.tq.TqTableHeaderCell
import ui.components.tq.TqTableRowDivider
import ui.theme.TqTheme
import ui.components.AlphaBetaDisclaimer
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.components.EulaDialog
import ui.components.MapPickerDialog
import ui.components.SharedAxisConfirmationText
import ui.components.StabilityBadge
import ui.components.WriteStatusLine
import ui.navigation.CalibrationTab
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.navigation.CarSection
import ui.navigation.ToolsTab
import ui.theme.MxTTheme
import java.io.File
import java.util.Locale

/** Output root; `./gradlew screenshots -Pscreenshots.out=<dir>` (default: documentation/images). */
private val outputRoot = File(System.getProperty("screenshots.out") ?: "documentation/images")

/** `-Pscreenshots.theme=dark|light` (default dark). */
private val darkTheme = (System.getProperty("screenshots.theme") ?: "dark").lowercase() != "light"

private fun writeImage(filename: String, bytes: ByteArray) {
    val target = File(outputRoot, filename)
    target.parentFile.mkdirs()
    target.writeBytes(bytes)
}

fun main() {
    Locale.setDefault(Locale.ENGLISH)

    // Initialize data layer
    XdfParser.init()
    BinParser.init()
    LogHeaderPreference.loadHeaders()
    if (System.getProperty("screenshots.only") == "fuel-trim-ldrpid") {
        onlyFuelTrimAndLdrpid()
        return
    }
    // The example ME7 logs name the injector time ti_b1; the profile asks for ti_w (Configuration → Log Headers).
    LogHeaderPreference.setHeader(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER, "ti_b1")

    // A store of its own (never the user's); "Customer B" holds the car without files for the placeholder.
    initProjectStore()
    // The preferences outlive a run: start from the ME7 the first scenes are of, not from whatever ran last.
    EcuPlatformPreference.platform = EcuPlatform.ME7

    // "Configuration Required" placeholder: a car whose files are not there.
    XdfFilePreferences.setFile(File("example/not-loaded.xdf"))
    BinFilePreferences.setFile(File("example/not-loaded.bin"))
    openAdoptedCar("Customer B", "Test car (no files)")
    captureScreen("configuration_required.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.FUELING)
        MxTApp(navState)
    }
    CurrentProject.closeCar()

    // Load example files
    XdfFilePreferences.setFile(File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"))
    BinFilePreferences.setFile(File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"))

    // Wait for BIN parsing to complete
    println("Waiting for BIN parsing...")
    runBlocking {
        BinParser.mapList.first { it.isNotEmpty() }
    }
    println("BIN parsed: ${BinParser.mapList.value.size} maps loaded")

    // Auto-select maps
    autoSelectMap(KrktePreferences, "KRKTE")
    autoSelectMap(MlhfmPreferences, "MLHFM")
    autoSelectMap(KfmiopPreferences, "KFMIOP")
    autoSelectMap(KfmirlPreferences, "KFMIRL")
    autoSelectMap(KfzwopPreferences, "KFZWOP")
    autoSelectMap(KfzwPreferences, "KFZW")
    autoSelectMap(KfvpdksdPreferences, "KFVPDKSD")
    autoSelectMap(WdkugdnPreferences, "WDKUGDN")
    autoSelectMap(KfldrlPreferences, "KFLDRL")
    autoSelectMap(KfldimxPreferences, "KFLDIMX")
    autoSelectMap(KfpbrkPreferences, "KFPBRK")
    autoSelectMap(KfpbrknwPreferences, "KFPBRKNW")

    outputRoot.mkdirs()
    openAdoptedCar(ProjectMigration.CUSTOMER_NAME, "Test car 551M", importTune = true)

    // --- Brand banner ---
    @Suppress("DEPRECATION")
    captureScreen("banner.png", width = 420, height = 100) {
        Box(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Image(
                    painter = painterResource("pistons_0.png"),
                    contentDescription = null,
                    modifier = Modifier.size(56.dp),
                    colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primaryContainer)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "TracQi",
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 28.sp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    )
                    Text(
                        text = "MxT",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 16.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    // --- Customer, car and revision screens ---
    captureScreen("project-choose-customer.png") { MxTApp(NavigationState().also { it.navigateToChooseCustomer() }) }
    captureScreen("project-customer-home.png") { MxTApp(NavigationState().also { it.navigateToCustomerHome() }) }
    captureScreen("project-revisions.png") { MxTApp(NavigationState().also { it.navigateToCar(CarSection.Revisions) }) }
    captureScreen("project-new-car.png") { MxTApp(NavigationState().also { it.navigateToNewCar() }) }
    captureNewCarDetected("project-new-car-detected.png")

    // --- Static screens (no log data needed) ---

    // Hero shot / KRKTE
    captureScreen("me7Tuner.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.FUELING)
        MxTApp(navState)
    }

    captureScreen("krkte.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.FUELING)
        MxTApp(navState)
    }

    // Configuration
    captureScreen("configuration.png") {
        val navState = NavigationState()
        navState.navigateToCar(CarSection.Setup)
        MxTApp(navState)
    }

    // PLSOL
    captureScreen("plsol.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.PLSOL)
        MxTApp(navState)
    }

    // KFMIOP
    captureScreen("kfmiop.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFMIOP)
        MxTApp(navState)
    }

    // KFMIRL
    captureScreen("kfmirl.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFMIRL)
        MxTApp(navState)
    }

    // KFZWOP
    captureScreen("kfzwop.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFZWOP)
        MxTApp(navState)
    }

    // KFZW
    captureScreen("kfzw.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFZW)
        MxTApp(navState)
    }

    // WDKUGDN
    captureScreen("wdkugdn.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.WDKUGDN)
        MxTApp(navState)
    }

    // LDRPID (no log data — renders in ready state)
    captureScreen("ldrpid.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.LDRPID)
        MxTApp(navState)
    }

    // --- Log-dependent screens ---

    // Closed Loop: empty state (no log data)
    captureScreen("closed_loop_mlhfm.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.CLOSED_LOOP)
        MxTApp(navState)
    }

    // Open Loop: empty state (no log data)
    captureScreen("open_loop_mlhfm.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.OPEN_LOOP)
        MxTApp(navState)
    }

    // KFVPDKSD: load logs
    captureScreenWithLogData(
        filename = "kfvpdksd.png",
        loadData = {
            useLogs(logFiles("example/me7/logs/me7"))
        }
    ) {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFVPDKSD)
        MxTApp(navState)
    }

    // --- Closed Loop sub-tab screenshots (all need log data) ---

    captureScreenWithLogData(
        filename = "closed_loop_mlhfm_filter.png",
        loadData = { useLogs(logFiles("example/me7/logs/me7")) }
    ) {
        val navState = NavigationState()
        navState.closedLoopTab = 0
        navState.navigateToCalibration(CalibrationTab.CLOSED_LOOP)
        MxTApp(navState)
    }

    captureScreenWithLogData(
        filename = "closed_loop_mlhfm_corrected_percentage.png",
        loadData = { useLogs(logFiles("example/me7/logs/me7")) }
    ) {
        val navState = NavigationState()
        navState.closedLoopTab = 2
        navState.closedLoopCorrectionSubTab = 0
        navState.navigateToCalibration(CalibrationTab.CLOSED_LOOP)
        MxTApp(navState)
    }

    captureScreenWithLogData(
        filename = "closed_loop_mlhfm_derivative.png",
        loadData = { useLogs(logFiles("example/me7/logs/me7")) }
    ) {
        val navState = NavigationState()
        navState.closedLoopTab = 2
        navState.closedLoopCorrectionSubTab = 1
        navState.navigateToCalibration(CalibrationTab.CLOSED_LOOP)
        MxTApp(navState)
    }

    captureScreenWithLogData(
        filename = "closed_loop_mlhfm_corrected.png",
        loadData = { useLogs(logFiles("example/me7/logs/me7")) }
    ) {
        val navState = NavigationState()
        navState.closedLoopTab = 2
        navState.closedLoopCorrectionSubTab = 2
        navState.navigateToCalibration(CalibrationTab.CLOSED_LOOP)
        MxTApp(navState)
    }

    captureScreenWithLogData(
        filename = "closed_loop_mlhfm_corrected_best_fit.png",
        loadData = { useLogs(logFiles("example/me7/logs/me7")) }
    ) {
        val navState = NavigationState()
        navState.closedLoopTab = 2
        navState.closedLoopCorrectionSubTab = 2
        navState.autoFitDegree = 6
        navState.navigateToCalibration(CalibrationTab.CLOSED_LOOP)
        MxTApp(navState)
    }

    // --- Open Loop sub-tab screenshots (all need log data) ---

    captureScreenWithLogData(
        filename = "open_loop_mlhfm_logs.png",
        loadData = {
            useLogs(listOf(File("example/me7/logs/me7/log_typical_20190105_094614.csv"), File("example/me7/logs/ziet/zeitronix.csv")))
        }
    ) {
        val navState = NavigationState()
        navState.openLoopTab = 0
        navState.openLoopLogSubTab = 0
        navState.navigateToCalibration(CalibrationTab.OPEN_LOOP)
        MxTApp(navState)
    }

    captureScreenWithLogData(
        filename = "open_loop_mlhfm_airflow.png",
        loadData = {
            useLogs(listOf(File("example/me7/logs/me7/log_typical_20190105_094614.csv"), File("example/me7/logs/ziet/zeitronix.csv")))
        }
    ) {
        val navState = NavigationState()
        navState.openLoopTab = 0
        navState.openLoopLogSubTab = 1
        navState.navigateToCalibration(CalibrationTab.OPEN_LOOP)
        MxTApp(navState)
    }

    captureScreenWithTwoPhaseLogData(
        filename = "open_loop_mlhfm_correction.png",
        loadPhase1 = { useLogs(listOf(File("example/me7/logs/me7/log_typical_20190105_094614.csv"), File("example/me7/logs/ziet/zeitronix.csv"))) },
        loadPhase2 = { }
    ) {
        val navState = NavigationState()
        navState.openLoopTab = 2
        navState.openLoopCorrectionSubTab = 0
        navState.navigateToCalibration(CalibrationTab.OPEN_LOOP)
        MxTApp(navState)
    }

    captureScreenWithTwoPhaseLogData(
        filename = "open_loop_mlhfm_correction_percentage.png",
        loadPhase1 = { useLogs(listOf(File("example/me7/logs/me7/log_typical_20190105_094614.csv"), File("example/me7/logs/ziet/zeitronix.csv"))) },
        loadPhase2 = { }
    ) {
        val navState = NavigationState()
        navState.openLoopTab = 2
        navState.openLoopCorrectionSubTab = 1
        navState.navigateToCalibration(CalibrationTab.OPEN_LOOP)
        MxTApp(navState)
    }

    captureScreenWithTwoPhaseLogData(
        filename = "open_loop_mlhfm_correction_best_fit.png",
        loadPhase1 = { useLogs(listOf(File("example/me7/logs/me7/log_typical_20190105_094614.csv"), File("example/me7/logs/ziet/zeitronix.csv"))) },
        loadPhase2 = { }
    ) {
        val navState = NavigationState()
        navState.openLoopTab = 2
        navState.openLoopCorrectionSubTab = 0
        navState.autoFitDegree = 6
        navState.navigateToCalibration(CalibrationTab.OPEN_LOOP)
        MxTApp(navState)
    }

    // --- PLSOL sub-tab screenshots (no log data needed) ---

    captureScreen("plsol_airflow.png") {
        val navState = NavigationState()
        navState.plsolTab = 1
        navState.navigateToCalibration(CalibrationTab.PLSOL)
        MxTApp(navState)
    }

    captureScreen("plsol_power.png") {
        val navState = NavigationState()
        navState.plsolTab = 2
        navState.navigateToCalibration(CalibrationTab.PLSOL)
        MxTApp(navState)
    }

    // --- ME7 optimizer, dialogs, status lines, narrow window ---

    captureScreenWithLogData(
        filename = "optimizer_me7.png",
        height = 1400,
        loadData = { useLogs(logFiles("example/me7/logs/me7")) }
    ) {
        val navState = NavigationState()
        navState.navigateToOptimizer()
        MxTApp(navState)
    }

    captureScreen("dialogs/eula.png") { EulaDialog(onAccept = {}, onDecline = {}) }
    captureScreen("dialogs/alpha_beta_disclaimer.png") {
        AlphaBetaDisclaimer(onAccept = {}, onStickToME7 = {})
    }
    captureDialogs()
    captureScreen("components/gallery.png", width = 1180, height = 1180) { ComponentGallery() }

    captureScreen("narrow/configuration_1100x800.png", width = 1100, height = 800) {
        val navState = NavigationState()
        navState.navigateToCar(CarSection.Setup)
        MxTApp(navState)
    }
    captureScreen("narrow/kfzw_1100x800.png", width = 1100, height = 800) {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFZW)
        MxTApp(navState)
    }

    // The same window with the calculator's "Apply to KFZW" bar showing (a KFMIOP axis edit) and no draft
    // open: the table must still show its first data row.
    val kfmiopForApplyBar = BinParser.mapList.value.firstOrNull { it.first.tableName == "KFMIOP" }?.second
    if (kfmiopForApplyBar != null) {
        captureScreenWithLogData(
            filename = "narrow/kfzw_no_draft_apply_1100x800.png",
            width = 1100,
            height = 800,
            loadData = {
                data.preferences.SharedAxisPreferences.setKfmiopEditedXAxis(
                    kfmiopForApplyBar.xAxis.copyOf().also { it[it.lastIndex] += 5.0 }
                )
            }
        ) {
            val navState = NavigationState()
            navState.navigateToCalibration(CalibrationTab.KFZW)
            MxTApp(navState)
        }
        data.preferences.SharedAxisPreferences.setKfmiopEditedXAxis(null)
    }

    println("All ME7 screenshots generated.\n")

    // --- Tools Screenshots (platform-independent) ---
    println("\n--- Tools Screenshots ---")

    // A2L → ECU Generator (empty state — shows UI layout)
    captureScreen("tools/a2l_generator.png") {
        val navState = NavigationState()
        navState.navigateToTools(ToolsTab.A2L_GENERATOR)
        MxTApp(navState)
    }

    // Data Logger — Connection tab (empty state)
    captureScreen("tools/logger_connection.png") {
        val navState = NavigationState()
        navState.navigateToTools(ToolsTab.LOGGER)
        MxTApp(navState)
    }

    captureScreen("tools/ram_sniffer.png") {
        val navState = NavigationState()
        navState.navigateToTools(ToolsTab.RAM_SNIFFER)
        MxTApp(navState)
    }

    // Axis Rescaler — preload with KFLDRL map data from BIN (2D with proper axes)
    val rescalerMap = BinParser.mapList.value.firstOrNull {
        it.first.tableName.contains("KFLDRL", ignoreCase = true) ||
            it.first.tableDescription.contains("KFLDRL", ignoreCase = true)
    }?.second
    captureScreen("tools/axis_rescaler.png", height = 1400) {
        val navState = NavigationState()
        navState.axisRescalerPreloadMap = rescalerMap
        navState.navigateToTools(ToolsTab.AXIS_RESCALER)
        MxTApp(navState)
    }

    println("All Tools screenshots generated.\n")

    captureLogsAndLogger()

    // --- Draft workflow on the 551M car: the bar with no draft, then the draft's banner, Finish ---
    captureScreen("draft/kfzw_no_draft.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFZW)
        MxTApp(navState)
    }
    val me7Draft = openDraft()
    captureLdrpidPid("draft/ldrpid_pid_551m.png", Ldrpid.me7Logs, Ldrpid.pidPill)
    captureScreen("draft/ldrpid_draft.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.LDRPID)
        MxTApp(navState)
    }
    captureScreenWithLogData(
        filename = "draft/optimizer_me7_draft.png",
        height = 1400,
        loadData = { useLogs(logFiles("example/me7/logs/me7")) }
    ) {
        val navState = NavigationState()
        navState.navigateToOptimizer()
        MxTApp(navState)
    }
    captureScreen("draft/finish_dialog.png") {
        AppBehindDialog(CalibrationTab.LDRPID)
        FinishDraftDialog(me7Draft, onFinished = {}, onDismiss = {})
    }

    // A 1280 px window, the draft started from a revision with a 60+ character name: the banner still holds
    // "R3 DRAFT · From R2", View R2 and Finish R3 on one line
    Drafts.finish(me7Draft, "Finished after the road test, with every change the customer asked for in place")
    openDraft()
    captureScreen("draft/ldrpid_draft_1280.png", width = 1280) {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.LDRPID)
        MxTApp(navState)
    }

    // --- MED9 and Motronic (public example files) ---
    captureOtherPlatform(
        EcuPlatform.MED9, "med9",
        xdf = File("example/med9/1K090711S.xdf"), bin = File("example/med9/MED9_STOCK.bin"),
        extraTools = listOf(ToolsTab.XDF_GENERATOR)
    )
    captureOtherPlatform(
        EcuPlatform.MOTRONIC, "motronic",
        xdf = File("example/motronic/06A906018CG.xdf"), bin = File("example/motronic/06A906018CG.bin"),
        extraTools = emptyList()
    )
    CurrentProject.closeCar()
    EcuPlatformPreference.platform = EcuPlatform.ME7

    // --- MED17 Screenshots ---
    println("\n--- MED17 Screenshots ---")
    EcuPlatformPreference.platform = EcuPlatform.MED17

    // Load MED17 XDF+BIN (404E has proper map descriptions for auto-select).
    // These files are private; `./gradlew screenshots` installs them from me7-internal.
    check(File("example/med17/404E/404E_normal.xdf").isFile) {
        "MED17 screenshots need the private test data in example/med17. Clone " +
            "TracqiTechnology/me7-internal next to mxt and run ./gradlew screenshots."
    }
    XdfFilePreferences.setFile(File("example/med17/404E/404E_normal.xdf"))
    BinFilePreferences.setFile(File("example/med17/404E/MED17_1_62_STOCK.bin"))

    // Wait for 404E XDF to parse and BIN to re-parse (look for a 404E-specific table title)
    println("Waiting for MED17 BIN parsing...")
    runBlocking {
        BinParser.mapList.first { maps ->
            maps.any { it.first.tableName == "Opt eng tq" }
        }
    }
    println("MED17 BIN parsed: ${BinParser.mapList.value.size} maps loaded")

    // Auto-select MED17 maps (searches tableName + tableDescription)
    autoSelectMap(KrktePreferences, "KRKTE")
    autoSelectMap(KfmiopPreferences, "KFMIOP")
    autoSelectMap(KfmirlPreferences, "KFMIRL")
    autoSelectMap(KfzwopPreferences, "KFZWOP")
    autoSelectMap(KfzwPreferences, "KFZW")
    autoSelectMap(KfldrlPreferences, "KFLDRL")
    autoSelectMap(KfldimxPreferences, "KFLDIMX plsolr")
    autoSelectMap(RkwPreferences, "InjSys_RelMCorHom1_MAP Gasoline 0")

    File(outputRoot, "med17").mkdirs()
    openAdoptedCar("Customer B", "Test car 404E")

    val med17LogDir = File("example/med17/logs/aggressive-tune")
    captureDs1LogDetail(med17LogDir)

    // MED17 hero shot / overview
    captureScreen("med17/me7Tuner_med17.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.FUELING)
        MxTApp(navState)
    }

    // MED17 Configuration
    captureScreen("med17/configuration_med17.png") {
        val navState = NavigationState()
        navState.navigateToCar(CarSection.Setup)
        MxTApp(navState)
    }

    // Dual Injection — Split Calculator tab with RPM sweep computed
    captureScreen("med17/dual_injection.png", height = 1400) {
        val navState = NavigationState()
        navState.dualInjectionTab = 2
        navState.dualInjectionKrktePfi = "0.066"
        navState.dualInjectionKrkteGdi = "0.045"
        navState.navigateToCalibration(CalibrationTab.DUAL_INJECTION)
        MxTApp(navState)
    }

    // KFMIOP in MED17 mode
    captureScreen("med17/kfmiop_med17.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFMIOP)
        MxTApp(navState)
    }

    // KFMIRL in MED17 mode
    captureScreen("med17/kfmirl_med17.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFMIRL)
        MxTApp(navState)
    }

    // LDRPID in MED17 mode — with WOT log data loaded
    captureScreenWithLogData(
        filename = "med17/ldrpid_med17.png",
        height = 1200,
        // None of the example MED17 logs carries the LDRPID headers (nmot, pus_w): the car's R0 stays empty.
        loadData = { useLogs(emptyList()) }
    ) {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.LDRPID)
        MxTApp(navState)
    }

    // PLSOL in MED17 mode
    captureScreen("med17/plsol_med17.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.PLSOL)
        MxTApp(navState)
    }

    // Optimizer in MED17 mode — with WOT log data loaded
    captureScreenWithLogData(
        filename = "med17/optimizer_med17.png",
        height = 1400,
        loadData = { useLogs(logFiles(med17LogDir.path)) }
    ) {
        val navState = NavigationState()
        navState.navigateToOptimizer()
        MxTApp(navState)
    }

    // Fuel Trim (MED17-only) — with fuel trim log data loaded
    val fuelTrimLogs = File("example/med17/logs").listFiles()
        ?.filter { it.isFile && it.name.endsWith(".csv", ignoreCase = true) }
        ?.take(3)
        ?: emptyList()
    captureScreenWithLogData(
        filename = "med17/fuel_trim_med17.png",
        height = 1800,
        loadData = { useLogs(fuelTrimLogs) }
    ) {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.FUEL_TRIM)
        MxTApp(navState)
    }

    // Fuel trim grid at the sizes the redesign is checked at: 1440 x 1000, 1280 x 800, and 1280 x 800 at a 1.5x font
    for ((name, size, scale) in listOf(
        Triple("1440x1000", 1440 to 1000, 1f),
        Triple("1280x800", 1280 to 800, 1f),
        Triple("1280x800_font1.5", 1280 to 800, 1.5f),
    )) {
        captureScreenWithLogData(
            filename = "med17/fuel_trim_$name.png",
            width = size.first,
            height = size.second,
            fontScale = scale,
            loadData = { useLogs(fuelTrimLogs) }
        ) {
            val navState = NavigationState()
            navState.navigateToCalibration(CalibrationTab.FUEL_TRIM)
            MxTApp(navState)
        }
    }

    // KFZWOP in MED17 mode
    captureScreen("med17/kfzwop_med17.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFZWOP)
        MxTApp(navState)
    }

    // KFZW in MED17 mode
    captureScreen("med17/kfzw_med17.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.KFZW)
        MxTApp(navState)
    }

    // Fueling in MED17 mode (KRKTE with dual presets)
    captureScreen("med17/fueling_med17.png") {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.FUELING)
        MxTApp(navState)
    }

    // --- Draft workflow on the 404E car: Fuel trim and Optimizer with the draft's banner ---
    openDraft()
    LogHeaderPreference.loadHeaders()   // the fuel trim scenes before this one map other headers
    captureScreenWithLogData(
        filename = "draft/optimizer_med17_draft.png",
        height = 1400,
        loadData = { useLogs(logFiles(med17LogDir.path)) }
    ) {
        val navState = NavigationState()
        navState.navigateToOptimizer()
        MxTApp(navState)
    }

    captureScreenWithLogData(
        filename = "draft/fuel_trim_med17_draft.png",
        height = 1800,
        loadData = { useLogs(fuelTrimLogs) }
    ) {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.FUEL_TRIM)
        MxTApp(navState)
    }
    captureFuelTrimGrid()
    captureLdrpidPid("med17/ldrpid_pid_404e.png", Ldrpid.med17Logs, Ldrpid.pidPill)
    // Restore ME7 platform
    CurrentProject.closeCar()
    EcuPlatformPreference.platform = EcuPlatform.ME7

    println("All screenshots generated in $outputRoot/")
}


/** A pointer press and release at ([x], [y]) of an [ImageComposeScene] drawn at density 1 (px = dp). */
private fun tap(scene: ImageComposeScene, x: Float, y: Float, frame: IntArray) {
    val at = Offset(x, y)
    scene.sendPointerEvent(PointerEventType.Move, at)
    scene.sendPointerEvent(PointerEventType.Press, at)
    scene.sendPointerEvent(PointerEventType.Release, at)
    repeat(12) { scene.render((frame[0]++) * 16_000_000L); Thread.sleep(16) }
}

/**
 * A scene the harness clicks through: the screen settles with the logs read, then each of [taps] is pressed in
 * order (a cell, a view, a pill), then the picture is taken. The positions are those of the layout at this size.
 */
private fun captureAfterTaps(
    filename: String,
    width: Int,
    height: Int,
    taps: List<Pair<Float, Float>>,
    fontScale: Float = 1f,
    loadData: () -> Unit,
    content: @Composable () -> Unit
) {
    print("Capturing $filename (${taps.size} taps)...")
    loadData()
    val scene = ImageComposeScene(width, height, density = Density(1f, fontScale)) {
        MxTTheme(darkTheme = darkTheme) { content() }
    }
    val frame = intArrayOf(0)
    renderFor(scene, 6000) { frame[0]++ }
    for ((x, y) in taps) tap(scene, x, y, frame)
    repeat(30) { scene.render((frame[0]++) * 16_000_000L) }
    val image = scene.render(800_000_000L + frame[0] * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

/** The 404E car with a draft open: Fuel trim on the 2024-10-25 log in each view, with the inspector on two cells. */
private fun captureFuelTrimGrid() {
    println("\n--- Fuel trim grid ---")
    val log = File("example/med17/logs/2024-10-25_17.50.39_log.csv")
    LogHeaderPreference.loadHeaders()
    fun scene(name: String, width: Int, height: Int, fontScale: Float, vararg taps: Pair<Float, Float>) =
        captureAfterTaps("med17/fuel_trim_$name.png", width, height, taps.toList(), fontScale, loadData = { useLogs(listOf(log)) }) {
            val navState = NavigationState()
            navState.navigateToCalibration(CalibrationTab.FUEL_TRIM)
            MxTApp(navState)
        }
    with(FuelTrimTaps) {
        // (5,5): corrected from 23 samples; the inspector sits under the grid
        for ((view, tapView) in listOf("r0" to normal.r0, "draft" to normal.draft, "change" to normal.change)) {
            scene("grid_${view}_corrected", 1440, 1000, 1f, tapView, normal.cell(5, 5))
        }
        // (5,6): 13 rows reach it with 1.05 of weight: too few consistent samples
        scene("grid_change_too_few", 1440, 1000, 1f, normal.change, normal.cell(5, 6))
        // The smallest desktop, and its inspector at a 1.5x font where the reason wraps (a taller window shows it)
        scene("grid_1280x800", 1280, 800, 1f, normal.change)
        scene("inspector_1280_font1.5", 1280, 1250, 1.5f, font15.change, font15.cell(5, 6))
    }
}

/** The logs of the LDRPID pairs the replay tests derive by hand (W4), and the "PID analysis" pill. */
private object Ldrpid {
    val me7Logs = listOf(
        File("example/me7/logs/me7/log_typical_20180722_131032.csv"), File("example/me7/logs/me7/log_typical_20200922_105012.csv")
    )
    val med17Logs = listOf(
        File("example/med17/logs/2023-05-19_21.31.12_log.csv"), File("example/med17/logs/2024-10-25_17.50.39_log.csv")
    )
    val pidPill = 598f to 262f
}

/** Pixel positions in the Fuel trim grid scenes (calibrated on a capture of this layout at 1440 and 1280 wide). */
private object FuelTrimTaps {
    class Layout(val r0: Pair<Float, Float>, val draft: Pair<Float, Float>, val change: Pair<Float, Float>, val firstCell: Pair<Float, Float>)

    val normal = Layout(272f to 222f, 334f to 222f, 409f to 222f, 340f to 312f)
    val font15 = Layout(276f to 264f, 350f to 264f, 446f to 264f, 338f to 369f)

    fun Layout.cell(row: Int, col: Int): Pair<Float, Float> = (firstCell.first + 56f * col) to (firstCell.second + 32f * row)
}

/** LDRPID on the open car's draft with the logs of [logs]: the result pills with "PID analysis" pressed. */
private fun captureLdrpidPid(filename: String, logs: List<File>, pill: Pair<Float, Float>) {
    captureAfterTaps(filename, 1440, 1400, listOf(pill), loadData = { useLogs(logs) }) {
        val navState = NavigationState()
        navState.navigateToCalibration(CalibrationTab.LDRPID)
        MxTApp(navState)
    }
}


/**
 * `-Pscreenshots.only=fuel-trim-ldrpid`: just the fuel trim grid and PID analysis scenes, on the same cars the
 * full run builds (the 551M for LDRPID, the 404E for both), so a layout can be checked without the whole run.
 */
private fun onlyFuelTrimAndLdrpid() {
    initProjectStore()
    outputRoot.mkdirs()
    File(outputRoot, "draft").mkdirs()
    File(outputRoot, "med17").mkdirs()
    LogHeaderPreference.setHeader(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER, "ti_b1")
    EcuPlatformPreference.platform = EcuPlatform.ME7
    XdfFilePreferences.setFile(File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"))
    BinFilePreferences.setFile(File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"))
    runBlocking { BinParser.mapList.first { it.isNotEmpty() } }
    awaitParsed()
    autoSelectMap(KfldrlPreferences, "KFLDRL")
    autoSelectMap(KfldimxPreferences, "KFLDIMX")
    openAdoptedCar(ProjectMigration.CUSTOMER_NAME, "Test car 551M", importTune = true)
    openDraft()
    captureLdrpidPid("draft/ldrpid_pid_551m.png", Ldrpid.me7Logs, Ldrpid.pidPill)
    CurrentProject.closeCar()

    EcuPlatformPreference.platform = EcuPlatform.MED17
    XdfFilePreferences.setFile(File("example/med17/404E/404E_normal.xdf"))
    BinFilePreferences.setFile(File("example/med17/404E/MED17_1_62_STOCK.bin"))
    runBlocking { BinParser.mapList.first { maps -> maps.any { it.first.tableName == "Opt eng tq" } } }
    autoSelectMap(KfldrlPreferences, "KFLDRL")
    autoSelectMap(KfldimxPreferences, "KFLDIMX plsolr")
    autoSelectMap(RkwPreferences, "InjSys_RelMCorHom1_MAP Gasoline 0")
    openAdoptedCar("Customer B", "Test car 404E")
    openDraft()
    captureFuelTrimGrid()
    captureLdrpidPid("med17/ldrpid_pid_404e.png", Ldrpid.med17Logs, Ldrpid.pidPill)
    CurrentProject.closeCar()
    EcuPlatformPreference.platform = EcuPlatform.ME7
}

private lateinit var projectStore: ProjectStore

/** The two window sizes the log screens are checked at (width x height). */
private val logViewports = listOf(1440 to 900, 1280 to 800)

/**
 * The logs of the open car's revision and the Logger, at both [logViewports]: the revision's log list, Log
 * detail of an imported log and of the Logger's own recording, the tools reading "3 logs from R1", the Change
 * logs dialog and the Logger recording and saving. The logs are the public ME7 logs of 8D0907551M cars; the
 * DS1 Log detail (which has a VIN and a flash file name) is [captureDs1LogDetail].
 */
private fun captureLogsAndLogger() {
    println("\n--- Logs and Logger Screenshots ---")
    val car = CurrentProject.car.value ?: error("A car must be open")
    val revision = ProjectAccess.defaultRevision(car)?.number ?: error("The car has no revision")
    val store = ProjectAccess.logs()
    File(outputRoot, "logs").mkdirs()
    // Recordings go to the revision on the car: this revision.
    projectStore.setOnTheCar(car.id, revision)
    check(waitFor { CurrentProject.car.value?.let { ProjectAccess.onTheCar(it) } != null }) { "The car did not take the revision on the car" }
    useLogs(emptyList())
    // The car's part number is on record, so the Car row of Log detail and the Logger's ECU line check against it.
    projectStore.updateCar(car.id) { it.copy(partNumber = "8D0907551M") }
    check(waitFor { CurrentProject.car.value?.partNumber == "8D0907551M" }) { "The car did not take its part number" }

    for ((w, h) in logViewports) {
        captureScreen("logs/logger_before_recording_${w}x$h.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.Logger) }) }
    }

    val files = listOf("log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv", "log_typical_20200906_111205.csv")
        .map { File("example/me7/logs/me7/$it") }
    // A MED9 ME7Logger log (1K0907115S) is the same kind as the 551M logs: imported, coral, and not read by default.
    val med9Log = File("example/med9/logs/ldrpid_log.csv")
    store.import(car, revision, files + med9Log)
    val first = store.list(car.id, revision).first { it.name == files[0].name }
    val otherEcu = store.list(car.id, revision).first { it.name == med9Log.name }

    for ((w, h) in logViewports) {
        val size = "${w}x$h"
        captureScreen("logs/revision_logs_$size.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.RevisionLogs(revision)) }) }
        captureScreen("logs/log_detail_$size.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(first.id)) }) }
        captureScreen("logs/log_detail_other_ecu_$size.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(otherEcu.id)) }) }
        captureScreen("logs/revisions_with_logs_$size.png", w, h) { MxTApp(NavigationState().also { it.navigateToCar(CarSection.Revisions) }) }
        for ((name, tab) in listOf("ldrpid" to CalibrationTab.LDRPID, "closed_loop" to CalibrationTab.CLOSED_LOOP, "plsol" to CalibrationTab.PLSOL)) {
            captureScreenWithLogData("logs/${name}_logs_$size.png", w, h, loadData = { Thread.sleep(500) }) {
                MxTApp(NavigationState().also { it.navigateToCalibration(tab) })
            }
        }
        captureScreenWithLogData("logs/optimizer_logs_$size.png", w, h, loadData = { Thread.sleep(500) }) {
            MxTApp(NavigationState().also { it.navigateToOptimizer() })
        }
        captureScreen("logs/change_logs_dialog_$size.png", w, h) {
            MxTApp(NavigationState().also { it.navigateToOptimizer() })
            androidx.compose.runtime.CompositionLocalProvider(
                ui.navigation.LocalNavigationState provides null
            ) {
                ui.screens.logs.ChangeLogsDialog(ui.screens.logs.resolveToolLogs(CurrentProject.car.value!!, ui.screens.logs.LogTool.OPTIMIZER)) {}
            }
        }
    }

    // The Logger replaying a public log: connected, mid-recording, then saved into the revision.
    // The log is the public one with its rows replaced by four WOT pulls (two good, one short, one incomplete).
    val log = pullsLog(File("example/me7/logs/me7/log_typical_20201016_211141.csv"))
    for ((w, h) in logViewports) {
        val size = "${w}x$h"
        val mock = MockLoggerProcess(replayDelayMs = 40)
        runBlocking { mock.connectWithFile(log) }
        val scene = ImageComposeScene(w, h, density = Density(1f)) {
            MxTTheme(darkTheme = darkTheme) {
                androidx.compose.runtime.CompositionLocalProvider(ui.screens.logger.LocalLoggerManager provides mock) {
                    MxTApp(NavigationState().also { it.openCarSection(CarSection.Logger) })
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
        runBlocking { mock.disconnect() }
        ui.screens.logger.LoggerRecorder.reset()
    }

    // Log detail of the Logger's own recording: MxT made the facts, so they carry a dot.
    val recorded = store.list(car.id, revision).last { it.origin == data.logs.LogOrigin.RECORDED }
    for ((w, h) in logViewports) {
        captureScreen("logs/log_detail_recording_${w}x$h.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(recorded.id)) }) }
    }
}

/** [log] with 80 rows of its last row, `nmot`, `wdkba` and `gangi` set to four WOT pulls: 2 good, 1 short, 1 incomplete. */
private fun pullsLog(log: File): File {
    val lines = log.readLines(Charsets.ISO_8859_1)
    val namesAt = lines.indexOfFirst { it.startsWith("TimeStamp") }
    val names = lines[namesAt].split(",").map { it.trim() }
    val template = lines.last { it.isNotBlank() }.split(",")
    // rows, first rpm, rpm step, throttle %
    val runs = listOf(listOf(20, 2000, 150, 90), listOf(5, 4000, 0, 0), listOf(20, 2500, 150, 85), listOf(12, 3000, 50, 100), listOf(15, 2000, 60, 80), listOf(8, 2000, 60, 95))
    val out = lines.take(namesAt + 3).toMutableList()
    var i = 0
    for ((rows, start, step, throttle) in runs) for (k in 0 until rows) {
        val cells = template.toMutableList()
        cells[0] = "%.3f".format(i++ * 0.05)
        cells[names.indexOf("nmot")] = (start + k * step).toString()
        cells[names.indexOf("wdkba")] = throttle.toString()
        cells[names.indexOf("gangi")] = "3"
        out += cells.joinToString(",")
    }
    return File.createTempFile("pulls", ".csv").also { it.deleteOnExit(); it.writeText(out.joinToString("\n") + "\n", Charsets.ISO_8859_1) }
}

/** Log detail of a DS1 log in the 404E car, with its VIN and last-flash file name masked (both are private). */
private fun captureDs1LogDetail(dir: File) {
    println("\n--- DS1 Log detail ---")
    val car = CurrentProject.car.value ?: error("A car must be open")
    val revision = ProjectAccess.defaultRevision(car)?.number ?: error("The car has no revision")
    projectStore.setOnTheCar(car.id, revision)
    check(waitFor { CurrentProject.car.value?.let { ProjectAccess.onTheCar(it) } != null }) { "The car did not take the revision on the car" }
    val ds1 = logFiles(dir.path).firstOrNull() ?: error("No DS1 log in ${dir.path}")
    useLogs(listOf(ds1))
    val log = ProjectAccess.logs().list(car.id, revision).single()
    val fields = ds1.readLines(Charsets.ISO_8859_1).first().split(",")
    val rawVin = fields[1].trim()
    val flashName = fields[4].trim().removePrefix("Last flash:").trim().replace('\\', '/').substringAfterLast('/')
    ui.screens.logs.LogPrivacy.maskPrivateValues = true
    try {
        // No VIN on the car and no revision of that file name: amber "not checked", and "Unknown" with the banner.
        for ((w, h) in logViewports) {
            captureScreen("logs/log_detail_ds1_masked_${w}x$h.png", w, h) { MxTApp(NavigationState().also { it.openCarSection(CarSection.LogDetail(log.id)) }) }
        }
        // The car's VIN is the log's and R-revision's file has the name of the last-flashed file: lime and lime.
        projectStore.updateCar(car.id) { c ->
            c.copy(
                vin = Car.normalizeVin(rawVin),
                revisions = c.revisions.map { if (it.number == revision) it.copy(sourceFileName = flashName) else it },
            )
        }
        check(waitFor { CurrentProject.car.value?.vin == Car.normalizeVin(rawVin) }) { "The car did not take its VIN" }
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

/**
 * Puts [files] into the logs of the open car's default revision (the one its tools read), first emptying that
 * folder unless [replace] is false, and fails on a file the car refuses: the tools then read them with no dialog.
 */
private fun useLogs(files: List<File>, replace: Boolean = true) {
    val car = CurrentProject.car.value ?: error("A car must be open")
    val revision = ProjectAccess.defaultRevision(car)?.number ?: error("The car has no revision")
    if (replace) projectStore.revisionLogDir(car.id, revision).listFiles()?.forEach { it.delete() }
    ProjectAccess.logs().import(car, revision, files).forEach {
        check(it is data.logs.ImportResult.Imported) { "The car ${car.name} (${car.family}) did not take a log for its screenshots: $it" }
    }
}

private fun logFiles(dir: String): List<File> =
    File(dir).listFiles()?.filter { it.isFile && it.name.endsWith(".csv", ignoreCase = true) }?.sortedBy { it.name }.orEmpty()

/** Creates and opens the draft of the open car (from its latest revision) and waits until its BIN is what the screens show. */
private fun openDraft(): DraftCar {
    val car = CurrentProject.car.value ?: error("No car is open for the draft scenes")
    val draftCar = DraftCar(car.id, projectStore.carDir(car.id))
    val draft = Drafts.create(draftCar)
    Drafts.open(draftCar)
    val deadline = System.currentTimeMillis() + 60_000
    while (System.currentTimeMillis() < deadline &&
        !(BinParser.mapSource.value == draft.binFile && BinParser.mapList.value.isNotEmpty())
    ) Thread.sleep(100)
    check(BinParser.mapSource.value == draft.binFile) { "The draft's BIN was not parsed" }
    return draftCar
}

/** A store of its own under `mxt.appDataDir`, with customer "You" and "Customer B". */
private fun initProjectStore() {
    val root = ProjectStore.appDataDir().also { it.deleteRecursively() }
    projectStore = ProjectStore(root)
    CurrentProject.useStore(projectStore)
    projectStore.addCustomer(ProjectMigration.CUSTOMER_NAME)
    projectStore.addCustomer("Customer B")
}

/** The car the loaded files make, under [customerName]; it is open afterwards. */
private fun openAdoptedCar(customerName: String, carName: String, importTune: Boolean = false) {
    val customer = projectStore.customers.value.first { it.name == customerName }
    val car = ProjectMigration.adoptPreferences(projectStore, customer) ?: error("No files are loaded for $carName")
    projectStore.updateCar(car.id) { it.copy(name = carName) }
    if (importTune) {
        projectStore.importRevision(
            car.id, File("example/me7/bin/8D0907551M-0002.bin"), "Test tune", java.time.LocalDate.of(2026, 1, 2), onTheCar = true,
        )
    }
    CurrentProject.openCustomer(customer.id)
    CurrentProject.openCar(car.id)
}

/**
 * New car after a BIN is chosen: the scene's own file chooser answers with a stock BIN beside its XDF and
 * the "Choose BIN" button is pressed, so what the image shows is what the detection concluded.
 */
private fun captureNewCarDetected(filename: String) {
    print("Capturing $filename (BIN chosen)...")
    val folder = File(ProjectStore.appDataDir(), "user-folder").also { it.mkdirs() }
    val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(folder, "8D0907551M-0002.bin"), overwrite = true)
    File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(folder, "8D0907551M-20190711.xdf"), overwrite = true)
    val chooser = object : FileChooser {
        override fun open(title: String, filter: ((name: String) -> Boolean)?): File? = bin
        override fun save(title: String, suggestedName: String?): File? = null
    }
    val navState = NavigationState().also { it.navigateToNewCar() }
    val scene = ImageComposeScene(1480, 1080, density = Density(1f)) {
        MxTTheme(darkTheme = darkTheme) { CompositionLocalProvider(LocalFileChooser provides chooser) { MxTApp(navState) } }
    }
    repeat(10) { scene.render(it * 16_000_000L) }
    val press = Offset(975f, 217f)
    scene.sendPointerEvent(PointerEventType.Press, press)
    scene.sendPointerEvent(PointerEventType.Release, press)
    Thread.sleep(2500)   // the detection reads the BIN off the UI thread
    repeat(30) { scene.render((it + 10) * 16_000_000L) }
    val image = scene.render(600_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

private fun autoSelectMap(preference: MapPreference, keyword: String) {
    val match = BinParser.mapList.value.firstOrNull {
        val name = it.first.tableName
        val desc = it.first.tableDescription
        !name.startsWith("Axis:", ignoreCase = true) &&
            (name.contains(keyword, ignoreCase = true) || desc.contains(keyword, ignoreCase = true))
    }
    if (match != null) {
        preference.setSelectedMap(match.first)
        println("  Selected map: ${match.first.tableName}")
    } else {
        println("  WARNING: No map found for keyword '$keyword'")
    }
}

private fun captureScreen(
    filename: String,
    width: Int = 1480,
    height: Int = 1080,
    content: @Composable () -> Unit
) {
    print("Capturing $filename...")
    val scene = ImageComposeScene(width, height, density = Density(1f)) {
        MxTTheme(darkTheme = darkTheme) { content() }
    }
    // Render multiple frames to settle LaunchedEffects and collectAsState
    repeat(20) { scene.render(it * 16_000_000L) }
    val image = scene.render(320_000_000L)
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
    loadData: () -> Unit,
    content: @Composable () -> Unit
) {
    print("Capturing $filename (with log data)...")
    // The logs are the open car's: put there before the screen shows, it reads them as it opens.
    loadData()
    val scene = ImageComposeScene(width, height, density = Density(1f, fontScale)) {
        MxTTheme(darkTheme = darkTheme) { content() }
    }
    // Frames are drawn while the logs are parsed in the background, so state reaches the compose tree.
    var frame = 0
    renderFor(scene, 4500) { frame++ }
    repeat(40) { scene.render((frame++) * 16_000_000L) }
    val image = scene.render(800_000_000L + frame * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG)
        ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

/** Draws frames for [millis] of wall time; [next] gives the frame counter. */
private fun renderFor(scene: ImageComposeScene, millis: Long, next: () -> Int) {
    val end = System.currentTimeMillis() + millis
    while (System.currentTimeMillis() < end) {
        scene.render(next() * 16_000_000L)
        Thread.sleep(16)
    }
}

/**
 * Two-phase variant for screens where correction depends on ME7 logs being
 * collected before AFR logs emit (e.g. OpenLoopScreen).
 */
private fun captureScreenWithTwoPhaseLogData(
    filename: String,
    width: Int = 1480,
    height: Int = 1080,
    loadPhase1: () -> Unit,
    loadPhase2: () -> Unit,
    content: @Composable () -> Unit
) {
    print("Capturing $filename (with log data)...")
    // Phase 1: the ME7 log is the car's before the screen shows
    loadPhase1()
    val scene = ImageComposeScene(width, height, density = Density(1f)) {
        MxTTheme(darkTheme = darkTheme) { content() }
    }
    var frame = 0
    renderFor(scene, 2500) { frame++ }

    // Phase 2: the Zeitronix log joins it; me7LogMap is set, so the correction is computed
    loadPhase2()
    renderFor(scene, 3500) { frame++ }

    val image = scene.render(720_000_000L + frame * 16_000_000L)
    val data = image.encodeToData(EncodedImageFormat.PNG)
        ?: error("Failed to encode $filename to PNG")
    writeImage(filename, data.bytes)
    scene.close()
    println(" done")
}

/** Blocks until the BIN parser has produced a map list that stops changing. */
private fun awaitParsed() {
    runBlocking { BinParser.mapList.first { it.isNotEmpty() } }
    var size = -1
    var stable = 0
    while (stable < 3) {
        Thread.sleep(500)
        val now = BinParser.mapList.value.size
        stable = if (now == size) stable + 1 else 0
        size = now
    }
}

private fun captureOtherPlatform(
    platform: EcuPlatform,
    dir: String,
    xdf: File,
    bin: File,
    extraTools: List<ToolsTab>,
) {
    println("\n--- ${platform.name} Screenshots ---")
    check(xdf.isFile && bin.isFile) { "Example files for ${platform.name} are missing: $xdf, $bin" }
    CurrentProject.closeCar()   // the open car keeps its own files while the preferences change
    EcuPlatformPreference.platform = platform
    XdfFilePreferences.setFile(xdf)
    BinFilePreferences.setFile(bin)
    awaitParsed()
    println("${platform.name} BIN parsed: ${BinParser.mapList.value.size} maps loaded")
    openAdoptedCar("Customer B", "Test car ${platform.name}")

    captureScreen("$dir/configuration_$dir.png") {
        val navState = NavigationState()
        navState.navigateToCar(CarSection.Setup)
        MxTApp(navState)
    }
    CalibrationTab.entries.filter { platform in it.platforms }.forEach { tab ->
        captureScreen("$dir/${tab.name.lowercase()}_$dir.png") {
            val navState = NavigationState()
            navState.navigateToCalibration(tab)
            MxTApp(navState)
        }
    }
    (ToolsTab.entries.filter { platform in it.platforms } + extraTools).distinct().forEach { tab ->
        captureScreen("$dir/tools_${tab.name.lowercase()}_$dir.png") {
            val navState = NavigationState()
            navState.navigateToTools(tab)
            MxTApp(navState)
        }
    }
}

/** Dialogs and status lines, composed from the real components over the loaded ME7 maps. */
private fun captureDialogs() {
    val defs = BinParser.mapList.value.map { it.first }
        .filter { !it.tableName.startsWith("Axis:", ignoreCase = true) }
    check(defs.isNotEmpty()) { "ME7 definitions are not loaded" }
    val krkte = defs.firstOrNull { it.tableName.contains("KRKTE", ignoreCase = true) }

    captureScreen("dialogs/map_picker.png") {
        AppBehindDialog(CalibrationTab.FUELING)
        MapPickerDialog(
            title = "Select KRKTE",
            tableDefinitions = defs,
            initialValue = krkte,
            onSelected = {},
            onDismiss = {}
        )
    }

    val impacts = listOf(
        SharedAxisQuery.SharedAxisImpact(
            axisLabel = "x",
            address = krkte?.xAxis?.address ?: 0,
            affectedTables = defs.map { it.tableName }.filter { it != krkte?.tableName }.take(6)
        )
    )
    captureScreen("dialogs/write_confirmation.png") {
        AppBehindDialog(CalibrationTab.KFZW)
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Write KFZW Switch Maps") },
            text = {
                SharedAxisConfirmationText(
                    baseText = "Write 2 switch map(s) to the binary?",
                    impacts = impacts,
                    listedMapsResampled = true
                )
            },
            confirmButton = { TextButton(onClick = {}) { Text("Write anyway") } },
            dismissButton = { TextButton(onClick = {}) { Text("No") } }
        )
    }
    captureScreen("dialogs/write_confirmation_plain.png") {
        AppBehindDialog(CalibrationTab.KFZW)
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                StabilityBadge(StabilityLevel.BETA)
                StabilityBadge(StabilityLevel.ALPHA)
                StabilityBadge(StabilityLevel.BETA, compact = true)
                StabilityBadge(StabilityLevel.ALPHA, compact = true)
            }
        }
    }
}

/** The real app on [tab], so a dialog composed over it shows the scrim over real content. */
@Composable
private fun AppBehindDialog(tab: CalibrationTab) {
    val navState = NavigationState()
    navState.navigateToCalibration(tab)
    MxTApp(navState)
}

/** Every TracQi component and variant with placeholder labels, for the people building on them. */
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
        }
    }
}
