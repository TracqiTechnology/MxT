package ui.screens.configuration

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import data.model.EcuPlatform
import support.TestCarFixture
import support.onAllNodesWithTagExists
import support.runDesktopComposeUiTest
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Setup names the settings pages' constants a definition lacks, for the car that is open. */
@OptIn(ExperimentalTestApi::class)
class SettingsNotFoundTest {

    private lateinit var fixture: TestCarFixture

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    private fun open(name: String, xdf: File? = null, csv: File? = null) = fixture.openCar(
        family = EcuPlatform.ME7,
        bin = File("binaries/me7/8D0907551M-0002.bin").copyTo(File(fixture.root, "$name.bin")),
        xdf = xdf,
        winOlsCsv = csv,
        carName = name,
    )

    private fun ComposeUiTest.listed(name: String): Boolean =
        onAllNodes(hasText(name) and hasAnyAncestor(hasTestTag("config-settings-not-found")))
            .fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.listedWithDetail(name: String, detail: String): Boolean =
        onAllNodes(hasText(detail) and hasAnyAncestor(hasTestTag("config-not-found-row-$name")))
            .fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `the list follows the open car's definition`() = runDesktopComposeUiTest(width = 1200, height = 1600, testTimeout = 5.minutes) {
        // The WinOLS export lacks CWNMAXMD, CWGGVFZG, and NVQUOT1O..6U, and withholds maps whose temperature axis
        // offset is absent from the CSV (NLLM, NFSM, KFNLLNST, ...), naming them with the reason.
        open("export", csv = File("example/me7/kp/8D0907551M-20190711.csv"))
        setContent { MxTTheme { fixture.ProvideKoin { ConfigurationScreen(NavigationState()) } } }
        waitUntil(timeoutMillis = 30_000) { listed("CWNMAXMD") && listed("NVQUOT1O") && listed("CWGGVFZG") && listed("NLLM") }
        assertTrue(listedWithDetail("NLLM", "no CSV temperature axis offset"))
        assertTrue(listedWithDetail("NFSM", "no CSV temperature axis offset"))
        assertTrue(listedWithDetail("KFNLLNST", "no CSV temperature axis offset"))
        assertFalse(listed("NMAXOG"))
        assertFalse(listed("VMAXNB"))

        // The KP alone now offers NMAXOG's first word and has counted temperature axes for NLLM/NFSM.
        open("kp-only", xdf = null, csv = null)
        fixture.workspace.selectKpFile(File("example/me7/kp/8D0907551M-20190711.kp"))
        waitUntil(timeoutMillis = 30_000) { listed("CWNMAXMD") && listed("NVQUOT1O") && !listed("NLLM") }
        assertFalse(listed("NMAXOG"))
        assertTrue(listed("CWNMAXMD"))
        assertTrue(listed("NVQUOT1O"))

        // A definition that holds them all lists nothing.
        // The bundled 20170411 XDF holds NVQUOT1O..6U; add CWNMAXMD and CWGGVFZG.
        val complete = File(fixture.root, "complete.xdf")
        complete.writeText(
            File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf").readText(Charsets.ISO_8859_1).replaceFirst(
                "<XDFCONSTANT",
                """<XDFCONSTANT uniqueid="0x0"><title>CWNMAXMD</title><EMBEDDEDDATA mmedaddress="0xF0000" mmedelementsizebits="8" /><MATH equation="X"><VAR id="X" /></MATH></XDFCONSTANT>""" +
                    """<XDFCONSTANT uniqueid="0x1"><title>CWGGVFZG</title><EMBEDDEDDATA mmedaddress="0xF0001" mmedelementsizebits="8" /><MATH equation="X"><VAR id="X" /></MATH></XDFCONSTANT><XDFCONSTANT""",
            ),
            Charsets.ISO_8859_1,
        )
        open("complete", xdf = complete)
        waitUntil(timeoutMillis = 30_000) { !onAllNodesWithTagExists("config-settings-not-found") }

        // A car without a definition has nothing to say about them.
        open("bare")
        waitUntil(timeoutMillis = 30_000) { !onAllNodesWithTagExists("config-settings-not-found") }
    }

    @Test
    fun `definitions without a BIN still list the constants they lack`() =
        runDesktopComposeUiTest(width = 1200, height = 1600, testTimeout = 5.minutes) {
            fixture.openCar(
                family = EcuPlatform.ME7,
                bin = null,
                kp = File("example/me7/kp/8D0907551M-20190711.kp"),
                carName = "before-bin",
            )
            setContent { MxTTheme { fixture.ProvideKoin { ConfigurationScreen(NavigationState()) } } }
            waitUntil(timeoutMillis = 30_000) { listed("CWNMAXMD") }
            assertFalse(listed("NMAXOG"))
            assertFalse(listed("NMAX"))
            assertFalse(listed("NLLM"))
        }
}
