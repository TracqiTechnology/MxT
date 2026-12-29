package replay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.screens.dualinjection.Med17InjectorsScreen
import ui.screens.dualinjection.Med17PfiShareScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The MED17 Injectors and PFI Share pages on a 404E with DS1 map switch copies:
 * - Injectors writes all 20 switch slots (never native).
 * - Refusal on 16-bit overflow or overlapping switch slots leaves every byte untouched.
 * - PFI Share writes all 40 tables (20 warm + 20 avg temp, avg raised only) by default.
 *
 * Hand values (0.7135 g/cc E0, 0.785 g/cc E100 typed):
 *   290 cc/min:    E0 12143.70 -> 12144, E100 18028.11 -> 18028
 *   1615.5 cc/min: E0  2179.93 ->  2180, E100  3236.24 ->  3236
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class Med17InjectorSwitchReplayTest {

    @Test
    fun `a port injector write changes all 20 DS1 switch words and never native`() = onStock404E { open ->
        val stock = open.bytes()
        showInjectorsView("port")
        typeInjectorField("med17-injector-flow", "290")
        writeInjectorBand("KRKATE_PFI × 20")
        Med17Injectors.assertAllSwitchesWritten(stock, open.bytes(), Med17Injectors.PORT, e0 = 12144, e100 = 18028)
    }

    @Test
    fun `a direct injector write changes all 20 DS1 switch words and never native`() = onStock404E { open ->
        val stock = open.bytes()
        typeInjectorField("med17-injector-flow", "1615.5")
        writeInjectorBand("KRKATE × 20")
        Med17Injectors.assertAllSwitchesWritten(stock, open.bytes(), Med17Injectors.DIRECT, e0 = 2180, e100 = 3236)
    }

    @Test
    fun `a value that does not fit 16 bits refuses all twenty switch slots`() = onStock404E { open ->
        val stock = open.bytes()
        showInjectorsView("port")
        // 30 cc/min asks for about 1.22 ms/%; a word holds 65535 / 96000 = 0.683.
        typeInjectorField("med17-injector-flow", "30")
        pressRefused("KRKATE_PFI × 20")
        assertContentEquals(stock, open.bytes(), "a refused write must change no byte")
    }

    @Test
    fun `two map switch slots that overlap refuse the whole write`() {
        // A copy of the definition in which Gasoline 0 overlaps Ethanol 0 by one byte (distinct zAddress, overlapping bytes).
        val xdf = FuelTrimW3.file(FuelTrimW3.XDF).readText()
        val gasoline0 = "0x9F0F80"
        val overlapEthanol0 = "0x9F0F81"
        assertEquals(1, Regex(gasoline0, RegexOption.IGNORE_CASE).findAll(xdf).count(), "PFI Gasoline 0 in the XDF")
        val copy = File.createTempFile("mxt-overlap-", ".xdf").apply {
            writeText(xdf.replace(gasoline0, overlapEthanol0, ignoreCase = true))
        }
        try {
            onStock404E(copy) { open ->
                val stock = open.bytes()
                showInjectorsView("port")
                typeInjectorField("med17-injector-flow", "290")
                pressRefused("KRKATE_PFI × 20")
                assertContentEquals(stock, open.bytes(), "a refused write must change no byte")
            }
        } finally {
            copy.delete()
        }
    }

    @Test
    fun `a bigger direct injector keeps the 404E limit on PFI Share`() {
        var pfiShare by mutableStateOf(false)
        onStock404E(content = { if (pfiShare) Med17PfiShareScreen() else Med17InjectorsScreen() }) { _ ->
            fun limit() = onNodeWithTag("pfi-target-di-ms").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            fun open(share: Boolean) {
                pfiShare = share
                waitForIdle()
            }
            typeInjectorField("med17-injector-flow", "1700")
            writeInjectorBand("KRKATE × 20")
            open(share = true)
            assertEquals("6.0", limit())

            onNodeWithTag("pfi-target-di-ms").performTextReplacement("4.5")
            waitForIdle()
            editCell("pfi-share-suggested-cell-0-0", "50")
            writeInjectorBand("PFI share × 40") // the write reads the BIN again
            assertEquals("4.5", limit(), "a limit the tuner typed stays")
        }
    }

    @Test
    fun `all map switches on PFI Share write all 40 tables with avg-temp raised only`() {
        val xdf = FuelTrimW3.file(FuelTrimW3.XDF).readText()
        val warm = pfiShareOffsets(xdf, "warm")
        val average = pfiShareOffsets(xdf, "avg temp")
        assertEquals(40, (warm + average).distinct().size, "PFI share tables in the XDF")
        var pfiShare by mutableStateOf(false)
        onStock404E(content = { if (pfiShare) Med17PfiShareScreen() else Med17InjectorsScreen() }) { open ->
            pfiShare = true
            waitForIdle()
            val stock = open.bytes()

            // The XDF's equation is X / 256: 50 % is stored as 128, 25 % as 64.
            editCell("pfi-share-suggested-cell-0-0", "50")
            writeInjectorBand("PFI share × 40")
            val after50 = open.bytes()
            for (offset in warm + average) {
                assertEquals(128, after50[offset].toInt() and 0xFF, "cell 0-0 at 0x${offset.toString(16)} raised to 50 %")
            }

            // Lowering cell 0-0 to 25 % lowers warm tables to 64, while avg-temp tables keep 128 (raised only).
            editCell("pfi-share-suggested-cell-0-0", "25")
            writeInjectorBand("PFI share × 20")
            val after25 = open.bytes()
            for (offset in warm) {
                assertEquals(64, after25[offset].toInt() and 0xFF, "warm cell 0-0 at 0x${offset.toString(16)} lowered to 25 %")
            }
            for (offset in average) {
                assertEquals(128, after25[offset].toInt() and 0xFF, "avg-temp cell 0-0 at 0x${offset.toString(16)} preserved at 50 %")
            }
            // No byte outside the 40 tables changed
            val maskedBefore = stock.copyOf()
            val maskedAfter = after25.copyOf()
            for (offset in warm + average) {
                for (i in 0 until 240) {
                    maskedBefore[offset + i] = 0
                    maskedAfter[offset + i] = 0
                }
            }
            assertContentEquals(maskedBefore, maskedAfter, "no byte outside the 40 PFI share tables may change")
        }
    }

    /** Where the PFI share tables of the ten switches start in the file: XDF address minus its BASEOFFSET 0x980000. */
    private fun pfiShareOffsets(xdf: String, temperature: String): List<Int> =
        listOf("Gasoline", "Ethanol").flatMap { fuel -> (0..9).map { "PFI share normal op HOM $temperature $fuel $it" } }.map { title ->
            val table = xdf.substringAfter("<title>$title</title>", "").substringBefore("</XDFTABLE>")
            val z = table.substringAfter("<XDFAXIS id=\"z\"", "").substringAfter("mmedaddress=\"0x", "").substringBefore('"')
            assertTrue(z.isNotEmpty(), "'$title' in the XDF")
            z.toInt(16) - 0x980000
        }

    private fun ComposeUiTest.pressRefused(map: String) {
        onNode(hasClickAction() and hasText("Write $map to Rev. 1")).performClick()
        waitUntil(timeoutMillis = 120_000) {
            onAllNodes(hasText("Write failed", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun onStock404E(
        xdf: File = FuelTrimW3.file(FuelTrimW3.XDF),
        content: @Composable () -> Unit = { Med17InjectorsScreen() },
        steps: ComposeUiTest.(ReplaySession) -> Unit,
    ) {
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                xdf, FuelTrimW3.file("example/med17/404E/MED17_1_62_STOCK.bin"), family = EcuPlatform.MED17
            ).also { session = it }
            FuelTrimW3.applyProfile()
            runReplayUiTest(testTimeout = 5.minutes) {
                setContent { open.fixture.ProvideKoin { content() } }
                waitUntil(timeoutMillis = 120_000) { writeBandBefore("med17-direct-write-band").firstOrNull() == "0.032156" }
                typeInjectorField("med17-e100-density", "0.785")
                steps(open)
            }
        } finally {
            session?.close()
        }
    }
}
