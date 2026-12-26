package replay

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * How the replay tests reach the MED17 Injectors page, and where its constants are in the 404E.
 *
 * Offsets are from 404E_normal.xdf and, for the `_404H` constants, 404H_normal.xdf: mmedaddress minus its BASEOFFSET 0x980000. Each KRKATE is one 16-bit word,
 * LSB first, value = word / 96000. The DS1 copies for map switch n sit at first + 4 n (gasoline) and
 * first + 4 n + 2 (ethanol).
 */
@OptIn(ExperimentalTestApi::class)
object Med17Injectors {
    const val PFI_NATIVE = 0x516C2
    const val GDI_NATIVE = 0x51A7A
    private const val PFI_SWITCH_0 = 0x70F80
    private const val GDI_SWITCH_0 = 0x70FF8

    class Slots(val native: Int, private val first: Int) {
        fun gasoline(switch: Int) = first + 4 * switch
        fun ethanol(switch: Int) = first + 4 * switch + 2
    }

    val PORT = Slots(PFI_NATIVE, PFI_SWITCH_0)
    val DIRECT = Slots(GDI_NATIVE, GDI_SWITCH_0)
    val PORT_404H = Slots(0x59194, 0x6CEF8)

    /** A write to all ten switches: the native and gasoline words hold [e0], the ethanol words [e100]. */
    fun assertAllSwitchesWritten(before: ByteArray, after: ByteArray, slots: Slots, e0: Int, e100: Int) =
        assertOnlyWords(before, after, (0..9).flatMap {
            listOf(slots.gasoline(it) to e0, slots.ethanol(it) to e100)
        } + (slots.native to e0))

    /** A write to one switch: exactly its two words change. */
    fun assertOneSwitchWritten(before: ByteArray, after: ByteArray, slots: Slots, switch: Int, e0: Int, e100: Int) =
        assertOnlyWords(before, after, listOf(slots.gasoline(switch) to e0, slots.ethanol(switch) to e100))

    private fun assertOnlyWords(before: ByteArray, after: ByteArray, words: List<Pair<Int, Int>>) {
        val expected = before.copyOf()
        for ((offset, word) in words) {
            expected[offset] = (word and 0xFF).toByte()
            expected[offset + 1] = (word shr 8).toByte()
        }
        for ((offset, word) in words) {
            assertEquals(word, FuelTrimW3.u16(after, offset), "word at 0x${offset.toString(16)}")
        }
        assertContentEquals(expected, after, "no byte outside the written words may change")
    }
}

/** The switch 0 gasoline constant as the band shows it, decoded from the file's own word. */
fun switch0Shown(bin: ByteArray, slots: Med17Injectors.Slots): String =
    String.format(java.util.Locale.ROOT, "%.6f", FuelTrimW3.u16(bin, slots.gasoline(0)) / 96000.0)

/** "port", "direct" or "dead-time". */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.showInjectorsView(view: String) {
    onNodeWithTag("med17-injectors-view-$view").performScrollTo().performClick()
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeInjectorField(tag: String, value: String) {
    onNodeWithTag(tag).performScrollTo().performTextReplacement(value)
    waitForIdle()
}

/** Injector size in cc/min and the pressure it is rated at. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeInjector(flowCcPerMin: String, ratedBar: String) {
    typeInjectorField("med17-injector-flow", flowCcPerMin)
    typeInjectorField("med17-injector-rated-pressure", ratedBar)
}

/** The texts the write band [bandTag] shows. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.writeBandTexts(bandTag: String): List<String> =
    onAllNodes(hasAnyAncestor(hasTestTag(bandTag)), useUnmergedTree = true).fetchSemanticsNodes()
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
        .map { it.text }

/** The new values the band [bandTag] shows: what stands after each arrow. E0 first, then E100. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.writeBandAfter(bandTag: String): List<String> =
    writeBandTexts(bandTag).let { texts -> texts.indices.filter { texts[it] == "→" }.map { texts[it + 1] } }

/** The values the revision holds, as the band shows them before each arrow. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.writeBandBefore(bandTag: String): List<String> =
    writeBandTexts(bandTag).let { texts -> texts.indices.filter { texts[it] == "→" }.map { texts[it - 1] } }

/** Ticks "All 10 map switches" on whichever KRKATE band is shown. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.tickAllMapSwitches() {
    waitUntil(timeoutMillis = 120_000) { onAllNodesWithTag("map-switch-all").fetchSemanticsNodes().size == 1 }
    val state = onNodeWithTag("map-switch-all").fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState)
    if (state != ToggleableState.On) {
        onNodeWithTag("map-switch-all").performClick()
        waitForIdle()
    }
}

/** Sets the injector offset in the "Blend & offset..." dialog and closes it. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.setInjectorOffset(percent: Float) {
    onNodeWithTag("med17-injector-adjustments").performScrollTo().performClick()
    waitForIdle()
    onNodeWithTag("med17-offset-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(percent) }
    waitForIdle()
    onNodeWithTag("med17-adjustments-dialog-done").performClick()
    waitForIdle()
}

/** Presses "Write [map] to [revision]" and waits for the band to say it was written. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.writeInjectorBand(map: String, revision: String = "Rev. 1") {
    mainClock.advanceTimeBy(3500) // an earlier write's success text clears itself after 3 s
    waitForIdle()
    val button = hasClickAction() and hasText("Write $map to $revision")
    waitUntil(timeoutMillis = 120_000) {
        onAllNodes(button).fetchSemanticsNodes().singleOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
    }
    onNode(button).performClick()
    waitUntil(timeoutMillis = 120_000) {
        onAllNodes(hasText("Written successfully"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }
    waitForIdle()
}
