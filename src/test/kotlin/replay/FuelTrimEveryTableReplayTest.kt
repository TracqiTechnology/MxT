package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import domain.model.fueltrim.FuelTrimBulkApply
import org.junit.jupiter.api.Tag
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * The words one Fuel Trim write leaves in every rk_w table it covers, and that it changes nothing else.
 *
 * Every table is 16 x 16, 16-bit LSB first, value = word * 2^-15. The stock tables all hold the same words, so
 * the temporary copy that becomes Rev. 0 gets its own two words in table number i: (5,5) = 30000 + 10 i and
 * (6,3) = 31000 + 10 i. The synthetic log asks for exactly -10 % at (5,5) and +20 % at (6,3), so a write leaves
 * (5,5) = (30000 + 10 i) * 0.9 = 27000 + 9 i and (6,3) = (31000 + 10 i) * 1.2 = 37200 + 12 i.
 *
 * Table offsets are from the XDF: z address minus its BASEOFFSET 0x980000.
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimEveryTableReplayTest {

    /** (5,5) and (6,3) of a table, as byte offsets from its z offset. */
    private val at55 = (5 * 16 + 5) * 2
    private val at63 = (6 * 16 + 3) * 2

    /** 404E: HO1..HO3 native, then per HO the switch copies, gasoline then ethanol for switches 0..9. */
    private val tables404E: List<Int> =
        listOf(0x47446, 0x4768a, 0x478ce) +
            listOf(0x67980, 0x6a180, 0x6c980).flatMap { first -> (0 until 20).map { first + it * 0x200 } }

    /** 404E: the six tables of map switch 2 (HO1..HO3, gasoline and ethanol). */
    private val switch2 = listOf(0x68180, 0x68380, 0x6a980, 0x6ab80, 0x6d180, 0x6d380)

    /** 404H: no switch copies, only HO1..HO3. */
    private val tables404H = listOf(0x4f57a, 0x4f7be, 0x4fa02)

    private fun stock55(i: Int) = 30000 + 10 * i
    private fun stock63(i: Int) = 31000 + 10 * i
    private fun trimmed55(i: Int) = 27000 + 9 * i
    private fun trimmed63(i: Int) = 37200 + 12 * i

    @Test
    fun `one map switch writes its six tables, and a kept cell stays at Rev 0 in all of them`() =
        onBin("404E", tables404E) { open, before ->
            pickMapSwitch(2)
            write("✓ Applied corrections to 6 table(s)", "Write 6 tables to Rev. 1")
            val indices = switch2.map { tables404E.indexOf(it) }
            assertOnlyWords(before, open.bytes(), indices.flatMap { i ->
                listOf(tables404E[i] + at55 to trimmed55(i), tables404E[i] + at63 to trimmed63(i))
            })

            selectGridCell(5, 5)
            onNodeWithTag("fuel-trim-keep").performScrollTo().performClick()
            awaitFuelTrimWrite()
            write("✓ Applied corrections to 6 table(s)", "Write 6 tables to Rev. 1")
            assertOnlyWords(before, open.bytes(), indices.map { i -> tables404E[i] + at63 to trimmed63(i) })
        }

    @Test
    fun `All 63 tables writes each table's own words`() =
        onBin("404E", tables404E) { open, before ->
            onNodeWithTag("map-switch-all").performClick()
            waitForIdle()
            write("✓ Applied corrections to 63 table(s)", "Write 63 tables to Rev. 1")
            assertOnlyWords(before, open.bytes(), tables404E.indices.flatMap { i ->
                listOf(tables404E[i] + at55 to trimmed55(i), tables404E[i] + at63 to trimmed63(i))
            })
        }

    @Test
    fun `an erased table is skipped, named and left as it was`() =
        onBin("404E", tables404E, erased = 62) { open, before ->
            onNodeWithTag("map-switch-all").performClick()
            waitForIdle()
            awaitFuelTrimWrite()
            onNode(fuelTrimWriteButton("Write 62 tables to Rev. 1")).performClick()
            awaitTag("fuel-trim-bulk-status", 300_000) {
                it.startsWith("✓ Applied corrections to 62 table(s) (skipped 1 uninitialized 0xFFFF slot(s): Ethanol 9")
            }
            assertOnlyWords(before, open.bytes(), (0 until 62).flatMap { i ->
                listOf(tables404E[i] + at55 to trimmed55(i), tables404E[i] + at63 to trimmed63(i))
            })
        }

    @Test
    fun `a word that does not fit in one table refuses the whole write`() =
        // 60000 * 1.2 = 72000 does not fit 16 bits
        onBin("404E", tables404E, overflowingAt63 = tables404E.indexOf(0x6ab80)) { open, before ->
            pickMapSwitch(2)
            awaitFuelTrimWrite()
            onNode(fuelTrimWriteButton("Write 6 tables to Rev. 1")).performClick()
            awaitTag("fuel-trim-bulk-status", 300_000) { it.startsWith("⚠ 0 succeeded, 1 failed") }
            assertContentEquals(before, open.bytes(), "a refused write must change no byte")
        }

    @Test
    fun `404H has no switch copies and writes its three tables`() =
        onBin("404H", tables404H) { open, before ->
            onAllNodesWithTag("map-switch-picker").fetchSemanticsNodes().let { assertEquals(0, it.size) }
            write("✓ Applied corrections to 3 table(s)", "Write 3 tables to Rev. 1")
            assertOnlyWords(before, open.bytes(), tables404H.indices.flatMap { i ->
                listOf(tables404H[i] + at55 to trimmed55(i), tables404H[i] + at63 to trimmed63(i))
            })
        }

    private fun ComposeUiTest.write(status: String, button: String) {
        awaitFuelTrimWrite()
        onNode(fuelTrimWriteButton(button)).performClick()
        awaitTag("fuel-trim-bulk-status", 300_000) { it == status }
    }

    /** [after] is [before] with exactly [words] (offset to word) replaced. */
    private fun assertOnlyWords(before: ByteArray, after: ByteArray, words: List<Pair<Int, Int>>) {
        val expected = before.copyOf()
        for ((offset, word) in words) put(expected, offset, word)
        for ((offset, word) in words) {
            assertEquals(word, FuelTrimW3.u16(after, offset), "word at 0x${offset.toString(16)}")
        }
        assertContentEquals(expected, after, "no byte outside the written words may change")
    }

    private fun put(bytes: ByteArray, offset: Int, word: Int) {
        bytes[offset] = (word and 0xFF).toByte()
        bytes[offset + 1] = (word shr 8).toByte()
    }

    private fun onBin(
        variant: String,
        offsets: List<Int>,
        erased: Int? = null,
        overflowingAt63: Int? = null,
        steps: ComposeUiTest.(ReplaySession, ByteArray) -> Unit,
    ) {
        val stock = FuelTrimW3.file("example/med17/$variant/MED17_1_62_STOCK.bin").readBytes()
        offsets.forEachIndexed { i, offset ->
            put(stock, offset + at55, stock55(i))
            put(stock, offset + at63, stock63(i))
        }
        overflowingAt63?.let { put(stock, offsets[it] + at63, 60000) }
        erased?.let { stock.fill(0xFF.toByte(), offsets[it], offsets[it] + 512) }

        val bin = File.createTempFile("mxt-every-table-", ".bin").apply { writeBytes(stock) }
        val log = File.createTempFile("mxt-every-table-", ".csv")
        var session: ReplaySession? = null
        try {
            val open = DraftSessions.open(
                FuelTrimW3.file("example/med17/$variant/${variant}_normal.xdf"), bin, family = EcuPlatform.MED17
            ).also { session = it }
            FuelTrimW3.applyProfile()
            val input = FuelTrimBulkApply.enumerateRkwTables(open.shown)
                .first { it.tableDefinition.zAxis.address == if (variant == "404E") 0x67980 else offsets[0] }
                .map
            log.writeText(trimLog(input.yAxis[5] to input.xAxis[5], input.yAxis[6] to input.xAxis[3]))
            val before = open.bytes()
            CarLogs.open(listOf(log))
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent { open.fixture.ProvideKoin { FuelTrimScreen() } }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
                steps(open, before)
            }
        } finally {
            session?.close()
            bin.delete()
            log.delete()
        }
    }

    /** Ten seconds of closed loop at each point: -10 % at [lean], +20 % at [rich]. */
    private fun trimLog(lean: Pair<Double, Double>, rich: Pair<Double, Double>): String = buildString {
        appendLine("DS1 firmware:test,MED17")
        appendLine(
            "Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%)," +
                "STFT(frm_w) (-),LTFT(fra_w) (-),Closed loop(B_lr) (-),Lambda request(lamsbg_w) (-)"
        )
        for ((start, point, stft) in listOf(Triple(0, lean, "0.90"), Triple(100, rich, "1.20"))) {
            repeat(100) { sample ->
                appendLine("${start + sample / 10.0},${point.first},${point.second},$stft,1.00,1,1.0")
            }
        }
    }
}
