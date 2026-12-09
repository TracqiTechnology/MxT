package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.preferences.ldrpid.LdrpidPreferences
import org.junit.jupiter.api.Tag
import replay.LdrpidW4Interactions.applyProfile
import replay.LdrpidW4Interactions.loadLogs
import replay.LdrpidW4Interactions.openLdrpid
import replay.LdrpidW4Interactions.openTab
import replay.LdrpidW4Interactions.showApp
import replay.LdrpidW4Interactions.textUnder
import support.GlobalTestStateSnapshot
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #173: the 551M XDFs define 0x12B26 twice, as KFLDIMX's load axis (0.039063 * X) and as the table SPL08LDUW
 * (0.078126 * X). The Funktionsrahmen fixes what the axis is, the relative boost setpoint in hPa
 * (me7-internal/me7/me7-raw.txt :6008-6010 SPL08LDUW feeds KFLDIMX; :143594-143611 block diagram
 * plsolr_w -> SPL08LDUW -> KFLDIMX (SNM16LDUW, SPL08LDUW)), not the sensor scale, so neither definition decides.
 *
 * The words at 0x12B26, read from the BINs with xxd:
 *   8D0907551M-0002.bin                       6400 7680 8960 10240 14080 17920 21760 25600
 *   8D0907551M-0002 (stock MAP 5120).bin      3200 3840 4480  5120  7040  8960 10880 12800   (exactly half)
 * Hand: 3200 * 0.039063 = 125.0, 12800 * 0.039063 = 500.0; 3200 * 0.078126 = 250.0, 12800 * 0.078126 = 1000.0;
 * 6400 * 0.039063 = 250.0, 25600 * 0.039063 = 1000.0, 25600 * 0.078126 = 2000.0.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class LdrpidKfldimxScaleReplayTest {

    @Test
    fun `KFLDIMX tab on the 5120 BIN says the second definition of its load axis reads it twice as large`() {
        val pair = LdrpidW4.me7Pair("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin", "551M stock MAP 5120")
        withSession(pair) {
            openTab("KFLDIMX")
            val notice = textUnder(NOTICE)
            assertTrue(notice != null, "the KFLDIMX tab must say that SPL08LDUW reads the same words at another scale")
            for (part in listOf("0x12B26", "'SPL08LDUW'", "125–500 hPa", "250–1000 hPa")) {
                assertTrue(part in notice, "the notice must contain $part, it reads: $notice")
            }
        }
    }

    private fun withSession(pair: LdrpidW4.Pair, body: ComposeUiTest.() -> Unit) {
        val globalState = GlobalTestStateSnapshot.capture()
        val lastDirectory = LdrpidPreferences.lastDirectory
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            val xdf = ReplayFixtures.file(pair.platform.xdf)
            session = DraftSessions.open(xdf, ReplayFixtures.file(pair.bin), family = pair.platform.ecu)
            assertTrue(session.xdfLoaded, "the app must load ${xdf.name}")
            applyProfile(pair)
            val directory = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(ReplayFixtures::file)).also { logs = it }
            LdrpidPreferences.lastDirectory = ""
            val chooser = FakeFileChooser()
            runSkikoComposeUiTest(size = WINDOW, testTimeout = 15.minutes) {
                showApp(chooser, mutableStateOf(0))
                openLdrpid()
                loadLogs(chooser, directory, pair.platform.loadButton)
                body()
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                LdrpidPreferences.lastDirectory = lastDirectory
                globalState.restore()
            }
        }
    }

    private companion object {
        val WINDOW = Size(2200f, 1500f)
        const val NOTICE = "ldrpid-kfldimx-axis-notice"
    }
}
