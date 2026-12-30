package ui.screens.replay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import domain.port.CalibrationMapSlot
import replay.OptimizerW9Interactions
import replay.ComposeInteractions.bandWriteButton
import replay.LdrpidW4Interactions
import replay.OptimizerW9
import replay.RawXdf
import replay.openView
import support.runDesktopComposeUiTest
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.screens.signalchain.SignalChainScreen
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.vemodel.VeModelScreen
import org.junit.jupiter.api.Tag
import support.Me7RealWiringTestBase
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bug #15 follow-up: a map write button that the writer refuses must show the writer's reason and leave the BIN
 * byte-identical. Real wiring on ME7 551M, a real committed ME7 log in the car, the Boost Control and VE Model
 * pages' own write bands.
 *
 * Refusals: the draft BIN is cut after the analysis, so the maps to write lie outside the file: to 4096 bytes for the VE maps, and for the
 * boost maps right before KFLDIMX, because Boost Control reads KFVPLGU (up to 0x156BE) from the file first and says so where it cannot.
 * With "KFLDIMX from steady duty" ticked KFLDRL is not offered: its x axis is the controller duty (x units "%" in
 * 8D0907551M-20190711.xdf), which WOT logs cannot calibrate that way (ME7 FR, me7-raw.txt :144430-144442). Without
 * the tick Boost Control linearizes and offers it.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayOptimizerWriteReasonTest : Me7RealWiringTestBase() {

    private companion object {
        /** 8D0907551M-20190711.xdf: KFLDIMX's cells begin at 0x1D65C and KFLDRL's at 0x1D7AE; KFVPLGU and its axes end below 0x156C0. */
        const val BEFORE_BOOST_MAPS = 0x1D000L
    }

    private lateinit var logDir: File

    @BeforeTest
    fun prepareLog() {
        val log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
        assertTrue(log.isFile, "ME7 log fixture missing: ${log.absolutePath}")
        logDir = kotlin.io.path.createTempDirectory("mxt-optimizer-logs").toFile()
        log.copyTo(File(logDir, log.name))
        // This log has too few samples within the default 30 mbar of requested
        // boost for a KFPBRK suggestion (and its write button) to exist.
        fixture.settings.saveOptimizerSettings(
            fixture.settings.loadOptimizerSettings().copy(mapToleranceMbar = 500.0)
        )
        // #253: the 551M XDF holds KFURL twice; with none assigned the Optimizer withholds KFPBRK. The stock BIN
        // (not the 5120 hPa one) takes the table that is not the "2x value" one.
        selectMap(
            CalibrationMapSlot.KFURL,
            fixture.tables.map { it.first }
                .single { it.tableName == "KFURL" && "2x value" !in it.tableDescription }
        )
    }

    @AfterTest
    fun restore() {
        if (::logDir.isInitialized) logDir.deleteRecursively()
    }

    @Test
    fun refusedKfldimxWriteShowsTheWritersReason() = onPage({ LdrpidScreen() }) {
        with(LdrpidW4Interactions) {
            awaitMapOffered("KFLDIMX")
            RandomAccessFile(tempBinFile, "rw").use { it.setLength(BEFORE_BOOST_MAPS) }
            val truncated = sha256(tempBinFile)
            // Without the fix the writer's exception escapes the click; swallow it so the failure reported is the
            // missing reason on screen.
            runCatching {
                pressWrite("KFLDIMX")
                onNodeWithText("Yes").performClick()
                waitForIdle()
            }
            assertReason("Refusing to write 'KFLDIMX'", "outside the $BEFORE_BOOST_MAPS-byte BIN")
            assertEquals(truncated, sha256(tempBinFile), "a refused write must not touch the file")
        }
    }

    @Test
    fun noKfldrlWriteIsOfferedForADutyAxis() = onPage({ LdrpidScreen() }) {
        with(LdrpidW4Interactions) {
            awaitMapOffered("KFLDIMX")
            with(OptimizerW9Interactions) { steadyDutyOnBoostControl() }
            awaitMapOffered("KFLDIMX")
            assertTrue(!exists("ldrpid-write-kfldrl-tick"), "a KFLDRL write is offered although KFLDRL's x axis is the controller duty")
            openView("KFLDRL")
            waitForIdle()
            assertEquals(OptimizerW9.NO_KFLDRL_SUGGESTION, textUnder("ldrpid-kfldrl-note"))
        }
    }

    @Test
    fun signalChainWritesBoostControlsKfldrlWithoutTheTick() {
        val signalChain = mutableStateOf(false)
        val kfldrl = RawXdf(File(PROJECT_ROOT, ME7_XDF)).tables.single { it.name == "KFLDRL" }
        onPage({
            if (signalChain.value) {
                CompositionLocalProvider(LocalNavigationState provides remember { NavigationState() }) { SignalChainScreen() }
            } else LdrpidScreen()
        }) {
            with(LdrpidW4Interactions) {
                awaitMapOffered("KFLDRL")
                openView("KFLDRL")
                waitForIdle()
                val size = checkNotNull(selectedMap(CalibrationMapSlot.KFLDRL)).second
                val shown = cells("ldrpid-kfldrl-calculated", size.yAxis.size, size.xAxis.size)
                val before = tempBinFile.readBytes()

                signalChain.value = true
                waitUntil(timeoutMillis = 120_000) { textUnder("sc-maps-BOOST")?.contains("KFLDRL") == true }
                for (step in listOf("TORQUE", "VE")) {
                    if (exists("sc-tick-$step")) onNodeWithTag("sc-tick-$step").performClick()
                    waitForIdle()
                }
                onNode(bandWriteButton("sc-write-band")).performClick()
                waitForIdle()
                onNodeWithTag("write-confirm-yes").performClick()
                waitUntil(timeoutMillis = 30_000) { !tempBinFile.readBytes().contentEquals(before) }

                val written = kfldrl.z.values(tempBinFile.readBytes())
                for (r in shown.indices) for (c in shown[r].indices) {
                    assertEquals(shown[r][c].toDouble(), written[r][c], kfldrl.z.oneCount(before) + 0.005, "KFLDRL[$r][$c]")
                }
                assertTrue(written != kfldrl.z.values(before), "the linearization moves KFLDRL")
            }
        }
    }

    @Test
    fun refusedKfldrlWriteShowsTheWritersReason() = onPage({ LdrpidScreen() }) {
        with(LdrpidW4Interactions) {
            awaitMapOffered("KFLDRL")
            RandomAccessFile(tempBinFile, "rw").use { it.setLength(BEFORE_BOOST_MAPS) }
            val truncated = sha256(tempBinFile)
            runCatching {
                pressWrite("KFLDRL")
                onNodeWithText("Yes").performClick()
                waitForIdle()
            }
            assertReason("Refusing to write 'KFLDRL'", "outside the $BEFORE_BOOST_MAPS-byte BIN")
            assertEquals(truncated, sha256(tempBinFile), "a refused write must not touch the file")
        }
    }

    @Test
    fun refusedKfpbrkWriteShowsTheWritersReason() = onPage({ VeModelScreen() }) {
        val write = bandWriteButton("vemodel-write-band") and isEnabled()
        waitUntil(timeoutMillis = 45_000) { onAllNodes(write).fetchSemanticsNodes().isNotEmpty() }
        RandomAccessFile(tempBinFile, "rw").use { it.setLength(4096) }
        val truncated = sha256(tempBinFile)
        runCatching {
            onNode(write).performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
        }
        // KFURL and KFPBRK go in one batch, which is refused as a whole: the writer names its first table, and
        // neither map is written.
        assertReason("Refusing to write 'KFURL'", "outside the 4096-byte BIN")
        assertEquals(truncated, sha256(tempBinFile), "a refused write must not touch the file")
    }

    private fun onPage(page: @Composable () -> Unit, block: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 1600, height = 1600) {
            replay.CarLogs.open(logDir.listFiles()!!.filter { it.isFile }.sortedBy { it.name }, fixture = fixture)
            setFixtureContent(page)
            block()
        }

    /** The band shows the writer's reason once. */
    private fun ComposeUiTest.assertReason(vararg reason: String) {
        runCatching {
            waitUntil(timeoutMillis = 30_000) {
                onAllNodes(hasText(reason.first(), substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        val shown = onAllNodes(hasText(reason.first(), substring = true), useUnmergedTree = true).fetchSemanticsNodes()
        val said = onAllNodes(hasText("rite", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString(" | ") { it.text }
        assertEquals(1, shown.size, "the screen must show the reason \"${reason.first()}\", and says: $said")
        for (part in reason) {
            onAllNodes(hasText(part, substring = true), useUnmergedTree = true).fetchSemanticsNodes()
                .let { assertTrue(it.isNotEmpty(), "reason must contain \"$part\"") }
        }
    }
}
