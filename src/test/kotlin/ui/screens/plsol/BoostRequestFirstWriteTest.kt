package ui.screens.plsol

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.draft.Draft
import data.project.draft.DraftCar
import org.junit.jupiter.api.io.TempDir
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.runSkikoComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import java.io.FileInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Boost Request with no draft open: the first write makes the next revision from the BIN that is open, on the
 * real store. Expected bytes are worked by hand from the typed value and the definition's scaling.
 */
@OptIn(ExperimentalTestApi::class)
class BoostRequestFirstWriteTest {

    @TempDir
    lateinit var root: File

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    private val draftChanged = "The draft changed while the question was open. Nothing was written."

    private class Opened(val fixture: TestCarFixture, val car: DraftCar, val picked: File, val r0: File) {
        fun draft(): Draft? = fixture.drafts.draftOf(car)
    }

    /** Boost Request on a copy of [bin], open at Rev. 0 with no draft. */
    private fun onRevisionZero(
        family: EcuPlatform,
        bin: File,
        xdf: File,
        test: SkikoComposeUiTest.(Opened) -> Unit,
    ) {
        val picked = bin.copyTo(File(root, "picked.bin"))
        val definition = xdf.copyTo(File(root, "definition.xdf"))
        TestCarFixture.unconfined(File(root, "store")).use { fixture ->
            val opened = fixture.openCar(family = family, bin = picked, xdf = definition)
            fixture.controller.openRevision(0)
            val r0 = requireNotNull(opened.r0Bin)
            fixture.awaitCalibrationState { it.mapSource == r0 && it.tables.isNotEmpty() }
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { fixture.ProvideKoin { PlsolScreen() } } }
                waitForIdle()
                test(Opened(fixture, car, picked, r0))
            }
        }
    }

    private fun SkikoComposeUiTest.awaitReread(opened: Opened, draft: File) {
        opened.fixture.awaitCalibrationState { it.mapSource == draft && !it.isReading && !it.isRereadPending }
        waitForIdle()
    }

    private fun File.bytesAt(offset: Int, count: Int): ByteArray = readBytes().copyOfRange(offset, offset + count)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `the first write on ME7 makes Rev 1 with LDRXN and its knock limit`() =
        onRevisionZero(EcuPlatform.ME7, me7Bin, me7Xdf) { opened ->
            val stock = opened.r0.readBytes()
            val commits = opened.fixture.binWriter.commitCount.value
            assertNull(opened.draft())
            click("plsol-unit-mbar")
            editCell("plsol-boost-cell-0-7", "987")

            onNodeWithText("Write 2 maps to Rev. 1").assertIsEnabled()
            clickBandWrite("plsol-write-band")
            onNodeWithText("Write 2 maps to Rev. 1?").assertExists()
            assertNull(opened.draft(), "asking makes no draft")
            confirm()

            val draft = requireNotNull(opened.draft()) { bandText() }
            assertEquals(1, draft.number)
            assertEquals(0, draft.parent)
            assertEquals(commits + 1, opened.fixture.binWriter.commitCount.value)
            // Raw 7114 and 6047, least significant byte first, at the eighth cell of each curve.
            assertContentEquals(bytes(0xCA, 0x1B), draft.binFile.bytesAt(0x1DD02, 2))
            assertContentEquals(bytes(0x9F, 0x17), draft.binFile.bytesAt(0x1DD44, 2))
            assertContentEquals(stock, opened.r0.readBytes())
            assertContentEquals(me7Bin.readBytes(), opened.picked.readBytes())
            awaitReread(opened, draft.binFile)
            onNodeWithText("Written successfully").assertExists()

            // 150 % is raw 6400 (150 / 0.023438 = 6399.86 -> 6400), at the ninth cell.
            editCell("plsol-ldrxn-cell-0-8", "150")
            clickBandWrite("plsol-write-band")
            confirm()

            assertEquals(1, requireNotNull(opened.draft()).number)
            assertContentEquals(bytes(0xCA, 0x1B, 0x00, 0x19), draft.binFile.bytesAt(0x1DD02, 4))
            assertContentEquals(stock, opened.r0.readBytes())
        }

    @Test
    @RequiresPrivateTestData
    fun `the first write on DS1 puts all ten switches and the typed ceiling into Rev 1`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
        val tables = FileInputStream(stockBin).use { BinParser.parseToList(it, definitions) }
        onRevisionZero(EcuPlatform.MED17, stockBin, xdf) { opened ->
            val stock = opened.r0.readBytes()
            val commits = opened.fixture.binWriter.commitCount.value
            click("plsol-all-switches")
            onNodeWithTag("plsol-ds1-boost").performScrollTo()
            onNodeWithTag("plsol-ds1-boost").performTextReplacement("1500")
            onNodeWithTag("plsol-ds1-ceiling").performScrollTo()
            onNodeWithTag("plsol-ds1-ceiling").performTextReplacement("3125")
            waitForIdle()

            onNodeWithText("Write 21 maps to Rev. 1").assertIsEnabled()
            clickBandWrite("plsol-write-band")
            onNodeWithText("Write 21 maps to Rev. 1?").assertExists()
            confirm()

            val draft = requireNotNull(opened.draft()) { bandText() }
            assertEquals(1, draft.number)
            assertEquals(0, draft.parent)
            assertEquals(commits + 1, opened.fixture.binWriter.commitCount.value)
            val written = draft.binFile.readBytes()
            // A number under what the file asks lifts nothing: every ratio, raw in 1/8192 with the least significant
            // byte first, is the file's by the one factor that brings its highest value at 1013 mbar to 1500.
            for (fuel in listOf("Gasoline", "Ethanol")) for (switch in 0..9) {
                val (definition, map) = tables.single { it.first.tableDescription.startsWith("KFVNTUXS $fuel $switch ") }
                val ambient = map.xAxis
                fun raw(bytes: ByteArray, row: Int, column: Int): Int {
                    val at = definition.zAxis.address + (row * ambient.size + column) * 2
                    return (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
                }
                // At 1013 mbar, between the two ambient pressures around it; past the axis, its last column.
                val above = ambient.indexOfFirst { it >= 1013.0 }.let { if (it < 0) ambient.lastIndex else it }
                val below = maxOf(above - 1, 0)
                val share = if (above == below) 0.0 else
                    ((1013.0 - ambient[below]) / (ambient[above] - ambient[below])).coerceIn(0.0, 1.0)
                val peak = map.yAxis.indices.maxOf { r ->
                    (raw(stock, r, below) + share * (raw(stock, r, above) - raw(stock, r, below))) / 8192.0
                }
                val factor = 1500.0 / 1013.0 / peak
                for (r in map.yAxis.indices) for (c in ambient.indices) {
                    assertEquals(
                        raw(stock, r, c) * factor, raw(written, r, c).toDouble(), 0.5 + 1e-6, "$fuel $switch cell $r $c"
                    )
                }
            }
            // 3125 mbar is raw 40000 = 0x9C40 of 5/64 mbar.
            val ceiling = tables.single { it.first.tableDescription.startsWith("PVDSRXABS") }.first.zAxis.address
            assertContentEquals(bytes(0x40, 0x9C), written.copyOfRange(ceiling, ceiling + 2))
            assertContentEquals(stock, opened.r0.readBytes())
            awaitReread(opened, draft.binFile)
            onNodeWithText("Written successfully").assertExists()
        }
    }

    @Test
    fun `a draft opened while the question is up is not written`() =
        onRevisionZero(EcuPlatform.ME7, me7Bin, me7Xdf) { opened ->
            val stock = opened.r0.readBytes()
            editCell("plsol-ldrxn-cell-0-7", "150")
            clickBandWrite("plsol-write-band")

            val competing = opened.fixture.openDraft()
            waitForIdle()
            confirm()

            onNodeWithText(draftChanged, substring = true).assertExists()
            assertContentEquals(stock, competing.binFile.readBytes())
            assertContentEquals(stock, opened.r0.readBytes())
        }

    @Test
    fun `a draft made again under the same number while the question is up is not written`() {
        TestCarFixture.unconfined(File(root, "store")).use { fixture ->
            val bin = me7Bin.copyTo(File(root, "picked.bin"))
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = me7Xdf, openDraft = true)
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
            fixture.drafts.finish(car, "Rev 1")
            val fromOne = fixture.openDraft()
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { fixture.ProvideKoin { PlsolScreen() } } }
                waitForIdle()
                editCell("plsol-ldrxn-cell-0-7", "150")
                clickBandWrite("plsol-write-band")

                fixture.drafts.discard(car)
                val fromZero = fixture.openDraft(fromParent = 0)
                assertEquals(fromOne.number, fromZero.number)
                waitForIdle()
                val before = fromZero.binFile.readBytes()
                val rev0 = fixture.store.revisionBin(opened.car.id, 0).readBytes()
                confirm()

                onNodeWithText(draftChanged, substring = true).assertExists()
                assertContentEquals(before, fromZero.binFile.readBytes())
                assertContentEquals(rev0, fixture.store.revisionBin(opened.car.id, 0).readBytes())
            }
        }
    }

    @Test
    fun `a revision that is not the open draft is refused`() {
        TestCarFixture.unconfined(File(root, "store")).use { fixture ->
            val bin = me7Bin.copyTo(File(root, "picked.bin"))
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = me7Xdf, openDraft = true)
            val draft = requireNotNull(opened.draft).binFile
            val stock = draft.readBytes()
            fixture.controller.openRevision(0)
            fixture.awaitCalibrationState { it.mapSource == opened.r0Bin && it.tables.isNotEmpty() }
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { fixture.ProvideKoin { PlsolScreen() } } }
                waitForIdle()
                editCell("plsol-ldrxn-cell-0-7", "150")

                writeButton().assertIsNotEnabled()
                assertTrue("Open the draft Rev. 1 to write" in bandText(), bandText())
                assertContentEquals(stock, draft.readBytes())
            }
        }
    }
}
