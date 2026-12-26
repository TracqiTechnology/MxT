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
 * The MED17 Injectors page on a 404E with map switch copies: what a write to one switch changes, and the two
 * ways a write of several words is refused as a whole. Offsets and hand values are [Med17Injectors]'s and
 * [InjectionW7ReplayTest]'s: KRKATE = 1.2929 x 0.496 / (100 x (1/60000) x AFR x cc/min x density), stored as the
 * whole part of x 96000; gasoline 14.7 / 0.755, ethanol 9.0 / 0.785.
 *
 *   290 cc/min:    E0 11476.43 -> 11476, E100 18028.47 -> 18028
 *   1615.5 cc/min: E0  2060.15 ->  2060, E100  3236.31 ->  3236
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class Med17InjectorSwitchReplayTest {

    @Test
    fun `a port injector write to one map switch changes its two words`() = onStock404E { open ->
        val stock = open.bytes()
        pickMapSwitch(3)
        typeInjectorField("med17-injector-flow", "290")
        writeInjectorBand("KRKATE_PFI")
        Med17Injectors.assertOneSwitchWritten(stock, open.bytes(), Med17Injectors.PORT, 3, e0 = 11476, e100 = 18028)
    }

    @Test
    fun `a direct injector write to one map switch changes its two words`() = onStock404E { open ->
        val stock = open.bytes()
        showInjectorsView("direct")
        pickMapSwitch(7)
        typeInjectorField("med17-injector-flow", "1615.5")
        writeInjectorBand("KRKATE_GDI")
        Med17Injectors.assertOneSwitchWritten(stock, open.bytes(), Med17Injectors.DIRECT, 7, e0 = 2060, e100 = 3236)
    }

    @Test
    fun `a value that does not fit 16 bits refuses all ten switches and the native constant`() = onStock404E { open ->
        val stock = open.bytes()
        tickAllMapSwitches()
        // 30 cc/min asks for about 1.16 ms/%; a word holds 65535 / 96000 = 0.683.
        typeInjectorField("med17-injector-flow", "30")
        pressRefused("KRKATE_PFI")
        assertContentEquals(stock, open.bytes(), "a refused write must change no byte")
    }

    @Test
    fun `a map switch slot that overlaps the native constant refuses the whole write`() {
        // A copy of the definition in which Gasoline 0 sits on the native constant's word.
        val xdf = FuelTrimW3.file(FuelTrimW3.XDF).readText()
        val gasoline0 = "0x9F0F80"
        assertEquals(1, Regex(gasoline0, RegexOption.IGNORE_CASE).findAll(xdf).count(), "PFI Gasoline 0 in the XDF")
        val copy = File.createTempFile("mxt-overlap-", ".xdf").apply {
            writeText(xdf.replace(gasoline0, "0x9D16C2", ignoreCase = true))
        }
        try {
            onStock404E(copy) { open ->
                val stock = open.bytes()
                tickAllMapSwitches()
                typeInjectorField("med17-injector-flow", "290")
                pressRefused("KRKATE_PFI")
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
            showInjectorsView("direct")
            typeInjectorField("med17-injector-flow", "1700")
            writeInjectorBand("KRKATE_GDI")
            open(share = true)
            assertEquals("6.0", limit())

            onNodeWithTag("pfi-target-di-ms").performTextReplacement("4.5")
            waitForIdle()
            writeInjectorBand("PFI share") // the write reads the BIN again
            assertEquals("4.5", limit(), "a limit the tuner typed stays")
        }
    }

    @Test
    fun `all map switches on PFI Share write the 20 warm tables and the 20 average-temperature ones only when ticked`() {
        val xdf = FuelTrimW3.file(FuelTrimW3.XDF).readText()
        val warm = pfiShareOffsets(xdf, "warm")
        val average = pfiShareOffsets(xdf, "avg temp")
        assertEquals(40, (warm + average).distinct().size, "PFI share tables in the XDF")
        var pfiShare by mutableStateOf(false)
        onStock404E(content = { if (pfiShare) Med17PfiShareScreen() else Med17InjectorsScreen() }) { open ->
            pfiShare = true
            waitForIdle()
            val stock = open.bytes()
            tickAllMapSwitches()

            // The XDF's equation is X / 256: 50 % is stored as 128, 25 % as 64.
            editCell("pfi-share-suggested-cell-0-0", "50")
            writeInjectorBand("PFI share")
            assertOneShareInEach(stock, open.bytes(), warm, first = 128)

            onNodeWithTag("pfi-average-tables").performClick()
            editCell("pfi-share-suggested-cell-0-0", "25")
            writeInjectorBand("PFI share")
            assertOneShareInEach(stock, open.bytes(), warm + average, first = 64)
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

    /**
     * Each of [tables], 12 x 20 cells of one byte on the same axes, holds the same new share with [first] in its first
     * cell, and every other byte of the file is as [before].
     */
    private fun assertOneShareInEach(before: ByteArray, after: ByteArray, tables: List<Int>, first: Int) {
        val share = after.copyOfRange(tables.first(), tables.first() + 240)
        assertEquals(first, share[0].toInt() and 0xFF, "the typed cell")
        val expected = before.copyOf()
        for (offset in tables) share.copyInto(expected, offset)
        assertContentEquals(expected, after, "${tables.size} tables hold the share and nothing else changes")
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
                waitUntil(timeoutMillis = 120_000) { writeBandBefore("med17-port-write-band").firstOrNull() == "0.238396" }
                typeInjectorField("med17-e100-density", "0.785")
                steps(open)
            }
        } finally {
            session?.close()
        }
    }
}
