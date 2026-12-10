package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.parser.xdf.XdfParser
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import data.project.CaptureTestSupport
import data.project.Car
import data.project.CarDefinitions
import data.project.CurrentProject
import data.project.ProjectStore
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.AxisRescalerKfzwSession.textsByTag
import support.RequiresPrivateTestData
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #206: on 404H the bundled MED17 profile leaves KFZW Undefined (the XDF has no "GDI (MAIN)" table), and the
 * Configuration screen says why. The reason was held in memory only, so after a restart the row read `Undefined`
 * with no reason although nothing had changed. Expected texts are the hand-derived ones of [ConfigurationW6.plan].
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class ProfileReasonAfterRestartReplayTest : ReplayTestBase() {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val ITEM = "map-picker-item-"
        const val ROW_NAME = "config-map-row-name-"
        const val KFZW_REASON = "config-map-row-reason-KFZW"
        const val SWITCH_REASON = "config-map-switch-reason"
    }

    private class Files404H(val xdf: File, val bin: File, val session: ReplaySession)

    private fun pair() = BinSweepPairs.all.single { it.label == "404H stock" }

    /** The car of a 404H session (profile as the car record says), then [block]. */
    private fun withCar(noProfile: Boolean, block: (Files404H, ConfigurationW6.Plan) -> Unit) =
        ConfigurationW6.withOwnPreferences {
            val pair = pair()
            val plan = ConfigurationW6.plan(pair)
            ReplayFixtures.require(pair.xdf)
            ReplayFixtures.require(pair.bin)
            val dir = Files.createTempDirectory("mxt-reason-restart").toFile()
            val xdf = pair.xdf.copyTo(File(dir, pair.xdf.name))
            val binCopy = pair.bin.copyTo(File(dir, pair.bin.name))
            val names = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes())).second.map { it.tableName }
            val origin = DraftSessions.startCar(dir, binCopy, CarDefinitions(), plan.platform)
            if (noProfile) CurrentProject.setProfileName(Car.NO_PROFILE)
            DraftSessions.adopt(
                ReplaySession(dir, xdf, origin.draft.binFile, names, ReplayHarness.DEFAULT_TIMEOUT_MS), origin
            ).use { session -> block(Files404H(xdf, origin.draft.binFile, session), plan) }
        }

    /** The app; [answers] are the files the file dialog returns, in order (the XDF card, then the BIN card). */
    private fun app(answers: List<File> = emptyList(), test: SkikoComposeUiTest.() -> Unit) {
        val navState = NavigationState()
        val chooser = FakeFileChooser(openAnswers = answers)
        runSkikoComposeUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides chooser
                ) { MxTAppWithCar(navState) }
            }
            waitForIdle()
            test()
        }
    }

    /**
     * The app closed and started again in a new process: the car's record is what is left. A new JVM holds no
     * result of an earlier profile apply; the empty profile clears this one's, with no car open so that nothing
     * is captured into the record (the record is what the restart is meant to read).
     */
    private fun restart(files: Files404H) {
        CurrentProject.captureNow()
        CaptureTestSupport.awaitCapturesSettled()
        CurrentProject.useStore(ProjectStore(DraftSessions.originOf(files.session).store.root))
        ProfileManager.applyProfile(ConfigurationProfile())
        DraftSessions.reopenSameCar(files.session)
    }

    private fun ComposeUiTest.openCard(kind: String, file: File) {
        onNodeWithTag("config-file-open-$kind").performScrollTo().performClick()
        waitForIdle()
        assertEquals(file.name, tagText("config-file-name-$kind"), "the $kind card after opening")
    }

    private fun ComposeUiTest.rowNames() = textsByTag(ROW_NAME)

    private fun ComposeUiTest.waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            if (condition()) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun ComposeUiTest.assertReasons(reason: String?, switchMaps: List<String>) {
        if (reason == null) {
            onNodeWithTag(KFZW_REASON).assertDoesNotExist()
        } else {
            onNodeWithTag(KFZW_REASON).performScrollTo().assertIsDisplayed()
            assertEquals(reason, tagText(KFZW_REASON), "why the KFZW row is Undefined")
        }
        if (switchMaps.isEmpty()) {
            onNodeWithTag(SWITCH_REASON).assertDoesNotExist()
        } else {
            onNodeWithTag(SWITCH_REASON).performScrollTo().assertIsDisplayed()
            val said = tagText(SWITCH_REASON)
            assertEquals(
                switchMaps, Regex("\"([^\"]*)\"").findAll(said).map { it.groupValues[1] }.toList(),
                "the switch-map tables named"
            )
        }
    }

    private fun ComposeUiTest.pickKfzw(table: String) {
        onNodeWithTag("config-map-select-KFZW").performScrollTo().performClick()
        waitForIdle()
        onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(table)
        waitForIdle()
        onAllNodes(hasTestTag("$ITEM$table"))[0].performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
        assertTrue(waitFor(10_000) { tagText("${ROW_NAME}KFZW") == table }, "KFZW row after the pick: ${tagText("${ROW_NAME}KFZW")}")
    }

    @Test
    fun `404H - the reason KFZW is Undefined survives a restart, and goes once the map is picked`() =
        withCar(noProfile = false) { files, plan ->
            val reason = checkNotNull(plan.reason)
            var configured = emptyMap<String, String>()
            app(listOf(files.xdf, files.bin)) {
                openRail("Setup")
                openCard("xdf", files.xdf)
                openCard("bin", files.bin)
                files.session.awaitShownMatchesDisk()
                assertTrue(waitFor(60_000) { rowNames().values.any { it != "Undefined" } }, "the default profile never applied")
                assertEquals("Undefined", tagText("${ROW_NAME}KFZW"))
                assertReasons(reason, plan.missingSwitchMaps)
                configured = rowNames()
            }

            restart(files)
            app {
                openRail("Setup")
                assertTrue(waitFor(30_000) { rowNames() == configured }, "the map rows after the restart: ${rowNames()}")
                // Every slot but KFZW was kept, so nothing re-applied the profile.
                assertEquals("Undefined", tagText("${ROW_NAME}KFZW"))
                assertReasons(reason, plan.missingSwitchMaps)
                pickKfzw(checkNotNull(plan.pick))
                assertReasons(null, plan.missingSwitchMaps)
                configured = rowNames()
            }

            restart(files)
            app {
                openRail("Setup")
                assertTrue(waitFor(30_000) { rowNames() == configured }, "the map rows after the second restart: ${rowNames()}")
                assertEquals(plan.pick, tagText("${ROW_NAME}KFZW"))
                assertReasons(null, plan.missingSwitchMaps)
            }
        }

    @Test
    fun `404H - a car with No profile shows no reason after a restart (Verify-Guard control)`() =
        withCar(noProfile = true) { files, _ ->
            app(listOf(files.xdf, files.bin)) {
                openRail("Setup")
                openCard("xdf", files.xdf)
                openCard("bin", files.bin)
                files.session.awaitShownMatchesDisk()
                assertEquals("Undefined", tagText("${ROW_NAME}KFZW"))
            }

            restart(files)
            app {
                openRail("Setup")
                waitForIdle()
                assertEquals("Undefined", tagText("${ROW_NAME}KFZW"))
                assertReasons(null, emptyList())
            }
        }
}
