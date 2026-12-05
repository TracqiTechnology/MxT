package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.model.EcuPlatform
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.platform.EcuPlatformPreference
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.openTab
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A definition can give KFZWOP breakpoints that no ECU map has. The screen then has nothing to calculate: it must
 * say so and offer no write. It used to throw out of composition and take the app down.
 *
 * The XDF and BIN are written here, so this holds whatever the definition readers make of any real file. The
 * session on the real KP that hits this is in [KpOnlyCalibrationScreensReplayTest].
 */
@OptIn(ExperimentalTestApi::class)
class KfzwopUnusableAxisReplayTest : ReplayTestBase() {

    private companion object {
        fun axis(id: String, address: String, count: Int) = """
            <XDFAXIS id="$id" uniqueid="0x0">
              <EMBEDDEDDATA mmedaddress="$address" mmedelementsizebits="8" mmedmajorstridebits="8" />
              <indexcount>$count</indexcount>
              <embedinfo type="1" />
              <MATH equation="X"><VAR id="X" /></MATH>
            </XDFAXIS>"""

        val XDF = """<XDFFORMAT version="1.50">
          <XDFHEADER>
            <deftitle>KFZWOP axis that does not rise</deftitle>
            <baseoffset>0</baseoffset>
            <DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
            <REGION type="0xFFFFFFFF" startaddress="0x0" size="0x1000" regionflags="0x0" name="Binary File" desc="" />
          </XDFHEADER>
          <XDFTABLE uniqueid="0x0" flags="0x0">
            <title>KFZWOP</title>
            ${axis("x", "0x100", 3)}
            ${axis("y", "0x110", 2)}
            <XDFAXIS id="z">
              <EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="3" />
              <MATH equation="X"><VAR id="X" /></MATH>
            </XDFAXIS>
          </XDFTABLE>
        </XDFFORMAT>"""

        /** With every equation "X": load 10, 3, 3 (falls, then repeats); rpm 11, 20; six cells. */
        fun bin() = ByteArray(0x1000).also {
            byteArrayOf(10, 3, 3).copyInto(it, 0x100)
            byteArrayOf(11, 20).copyInto(it, 0x110)
            byteArrayOf(20, 18, 16, 22, 20, 18).copyInto(it, 0x120)
        }
    }

    @Test
    fun `KFZWOP with a load axis that does not rise is refused with a reason instead of crashing`() =
        ConfigurationW6.withOwnPreferences {
            EcuPlatformPreference.platform = EcuPlatform.ME7
            val dir = Files.createTempDirectory("mxt-kfzwop-axis").toFile().also { it.deleteOnExit() }
            val xdf = dir.resolve("unusable-axis.xdf").apply { writeText(XDF); deleteOnExit() }
            val bin = dir.resolve("unusable-axis.bin").apply { writeBytes(bin()); deleteOnExit() }
            // Asserted here: the harness would skip, not fail, on a missing file outside strict mode
            assertTrue(xdf.isFile, "the hand-written XDF was not created: $xdf")
            assertTrue(bin.isFile, "the hand-written BIN was not created: $bin")
            // The harness points the file preferences at its own temp copies of both
            ReplayHarness.open(xdf, bin).use { s ->
                assertTrue(s.xdfLoaded, "the app never loaded the hand-written XDF")
                KfzwopPreferences.setSelectedMap(s.shown("KFZWOP").first)
                val navState = NavigationState().also { it.navigateToCalibration() }
                runSkikoComposeUiTest(size = Size(1800f, 2000f), testTimeout = 10.minutes) {
                    setContent {
                        CompositionLocalProvider(
                            LocalClipboardManager provides InMemoryClipboard(),
                            LocalFileChooser provides FakeFileChooser()
                        ) { MxTApp(navState) }
                    }
                    waitForIdle()
                    openRail("Calibration")
                    openTab("KFZWOP")
                    onNodeWithText("axes are not strictly increasing", substring = true).assertExists()
                    onNodeWithTag("kfzwop-write-button").assertIsNotEnabled()
                }
                assertContentEquals(bin(), s.bytes())
            }
        }
}
