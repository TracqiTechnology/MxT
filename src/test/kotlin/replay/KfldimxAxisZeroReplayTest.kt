package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.preferences.ldrpid.LdrpidPreferences
import org.junit.jupiter.api.Tag
import replay.LdrpidW4Interactions.applyProfile
import replay.LdrpidW4Interactions.loadLogs
import replay.LdrpidW4Interactions.openLdrpid
import replay.LdrpidW4Interactions.openTab
import replay.LdrpidW4Interactions.showApp
import replay.LdrpidW4Interactions.texts
import support.GlobalTestStateSnapshot
import support.PrivateTestData
import support.RequiresPrivateTestData
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #187: the KFLDIMX load axis is formatted with a pattern that drops a zero integer part, so the 404E's
 * 0 hPa breakpoint read ".00".
 *
 * Hand derivation, not MxT code: the 404E stock BIN holds the KFLDIMX x words at file 0x4EBBC as
 * 0 2560 10240 15360 20480 25600 33280 40960 (see OptimizerW9.STOCK_404E_X), the definition scales them by
 * 0.0390625 hPa per word: 0, 100, 400, 600, 800, 1000, 1300, 1600 hPa.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class KfldimxAxisZeroReplayTest {

    @Test
    @RequiresPrivateTestData
    fun `404E KFLDIMX load axis shows its zero breakpoint as 0 point 00`() {
        val pair = LdrpidW4.med17Pairs().first()
        val globalState = GlobalTestStateSnapshot.capture()
        val lastDirectory = LdrpidPreferences.lastDirectory
        var session: ReplaySession? = null
        var logs: java.io.File? = null
        try {
            val xdf = PrivateTestData.file(pair.platform.xdf)
            session = DraftSessions.open(xdf, PrivateTestData.file(pair.bin), family = pair.platform.ecu)
            assertTrue(session.xdfLoaded, "the app must load ${xdf.name}")
            applyProfile(pair)
            logs = LdrpidW4Interactions.logDirectory(pair.platform.logs.map(PrivateTestData::file))
            LdrpidPreferences.lastDirectory = ""
            val chooser = FakeFileChooser()
            runSkikoComposeUiTest(size = Size(2200f, 1500f), testTimeout = 15.minutes) {
                showApp(chooser, mutableStateOf(0))
                openLdrpid()
                loadLogs(chooser, logs!!, pair.platform.loadButton)
                openTab("KFLDIMX")
                assertEquals(
                    listOf("0.00", "100.00", "400.00", "600.00", "800.00", "1000.00", "1300.00", "1600.00"),
                    texts("ldrpid-kfldimx-x_cell_0_", 8),
                    "KFLDIMX load axis (hPa) on the 404E stock BIN"
                )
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
}
