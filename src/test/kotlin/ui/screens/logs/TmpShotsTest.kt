package ui.screens.logs

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import data.logs.CarLogAnalysisSnapshot
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.LogScope
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.Revision
import di.FakeCarLogLibraryRepository
import di.LocalMxTKoin
import di.fakeMxTModule
import domain.port.CarLogLibraryRepository
import domain.port.DefaultDispatcherProvider
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Test
import org.koin.dsl.koinApplication
import androidx.compose.foundation.background
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TmpShotsTest {

    private fun rev(n: Int, name: String, onTheCar: Boolean = false) = Revision(
        number = n,
        name = name,
        parent = if (n > 0) n - 1 else null,
        binFileName = "R$n.bin",
        sourceFileName = "R$n.bin",
        flashedOn = null,
        onTheCar = onTheCar,
        createdAt = "2026-11-01T00:00:00Z",
    )

    private fun me7Log(carId: String, revNum: Int, name: String, hasTans: Boolean = true): StoredLog {
        val signals = buildList {
            add("TIME"); add("nmot"); add("wdkba"); add("ldtvm"); add("pvdks_w"); add("pus_w"); add("rl_w")
            if (hasTans) add("tans")
        }
        return StoredLog(
            carId = carId,
            revision = revNum,
            file = File("R$revNum/$name"),
            origin = LogOrigin.IMPORTED,
            originalName = name,
            addedAt = "2026-11-02T13:10:00Z",
            sha256 = "$revNum-$name",
            facts = LogFacts(
                kind = LogKind.ME7LOGGER_CSV,
                startedAt = "2026-11-02T13:10:00",
                durationSeconds = 360.0,
                rows = 1200,
                signals = signals,
            ),
        )
    }

    private fun ds1Log(carId: String, revNum: Int, name: String): StoredLog = StoredLog(
        carId = carId,
        revision = revNum,
        file = File("R$revNum/$name"),
        origin = LogOrigin.IMPORTED,
        originalName = name,
        addedAt = "2026-11-02T13:10:00Z",
        sha256 = "$revNum-$name",
        facts = LogFacts(
            kind = LogKind.DS1_CSV,
            startedAt = "2026-11-02T13:10:00",
            durationSeconds = 60.0,
            rows = 400,
            signals = listOf("Time(s)", "Eng spd(nmot_w)", "Throttle(wdkba)", "Load(rl_w)", "PFI(InjSys_facPrtnPfiTar)"),
        ),
    )


    private val out = File("/Volumes/dev-storage/Developer/Temp/agents/claude-501/s/568503884312/scratchpad/shots")

    private fun ComposeUiTest.save(tag: String, name: String) {
        waitForIdle()
        val image = onNodeWithTag(tag).captureToImage().toAwtImage()
        javax.imageio.ImageIO.write(image, "png", File(out, name))
    }

    @Test
    fun shots() {
        val car = Car(
            id = "s4", customerId = "u1", name = "2001 Audi S4", family = EcuPlatform.ME7, partNumber = "8D0907551M",
            revisions = listOf(rev(310, "Stock flash"), rev(312, "Big turbo test"), rev(322, "Load ceiling"), rev(323, "Boost trim", onTheCar = true)),
            createdAt = "2026-11-01T00:00:00Z",
        )
        val lib = FakeCarLogLibraryRepository().apply {
            putLogs(car.id, 323, listOf(me7Log(car.id, 323, "log_wot_3rd_gear_20261102_131000.csv"), me7Log(car.id, 323, "log_wot_4th_gear_20261102_132200.csv"), me7Log(car.id, 323, "highway_cruise_and_two_long_pulls_20261102.csv", hasTans = false)))
            putLogs(car.id, 322, (1..4).map { me7Log(car.id, 322, "r322_$it.csv") })
            putLogs(car.id, 312, listOf(me7Log(car.id, 312, "old_1.csv"), me7Log(car.id, 312, "old_2.csv")))
            snapshotProvider = { CarLogAnalysisSnapshot(ready = true, boostDiffersRevisions = setOf(312)) }
        }
        val koinApp = koinApplication { modules(fakeMxTModule(dispatchers = DefaultDispatcherProvider, logLibrary = lib)) }
        try {
            for (dark in listOf(true, false)) {
                val theme = if (dark) "dark" else "light"
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    setContent {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            MxTTheme(darkTheme = dark) {
                                Box(Modifier.fillMaxSize().background(ui.theme.TqTheme.colors.bg).testTag("page").padding(16.dp)) {
                                    ToolLogsBar(resolveToolLogs(car, LogTool.LDRPID, lib), facts = "1,488 WOT rows")
                                }
                            }
                        }
                    }
                    save("page", "bar-$theme-1100.png")
                    onNodeWithTag("tool-logs-change").performClick()
                    save("change-logs-dialog", "dialog-collapsed-$theme-1100.png")
                    onNodeWithTag("change-logs-expand-323").performClick()
                    waitForIdle()
                    onNodeWithTag("change-logs-check-R323/log_wot_4th_gear_20261102_132200.csv").performClick()
                    save("change-logs-dialog", "dialog-expanded-$theme-1100.png")
                }
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    val waiting = FakeCarLogLibraryRepository().apply {
                        putLogs(car.id, 323, listOf(me7Log(car.id, 323, "r323.csv")))
                        putLogs(car.id, 322, listOf(me7Log(car.id, 322, "r322.csv")))
                        snapshotProvider = { CarLogAnalysisSnapshot(ready = false) }
                    }
                    setContent {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            MxTTheme(darkTheme = dark) {
                                Box(Modifier.fillMaxSize().background(ui.theme.TqTheme.colors.bg).testTag("page").padding(16.dp)) {
                                    ToolLogsBar(resolveToolLogs(car, LogTool.LDRPID, waiting))
                                }
                            }
                        }
                    }
                    save("page", "pending-$theme-1100.png")
                }
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    lib.setChoice(car.id, LogTool.LDRPID.key, domain.port.CarLogLibraryRepository.ToolLogChoice(323, setOf("R322/r322_1.csv")))
                    setContent {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            MxTTheme(darkTheme = dark) {
                                Box(Modifier.fillMaxSize().background(ui.theme.TqTheme.colors.bg).testTag("page").padding(16.dp)) {
                                    ToolLogsBar(resolveToolLogs(car, LogTool.LDRPID, lib))
                                }
                            }
                        }
                    }
                    onNodeWithTag("tool-logs-change").performClick()
                    save("change-logs-dialog", "dialog-reset-$theme-1100.png")
                    lib.resetChoice(car.id, LogTool.LDRPID.key)
                }
            }
        } finally {
            koinApp.close()
        }
    }
}
